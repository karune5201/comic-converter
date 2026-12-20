package com.manga.comicconv;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ZIP 加密：WinZip AES（method 99，AE-1 / AE-2）和传统 ZipCrypto（flag bit 0）。
 *
 * Commons Compress 1.11 不会解 method 99，所以这里自己按规范来：
 *  - 读取：从 getRawInputStream 拿到「加密头 + 密文 + 10 字节 HMAC」再处理；
 *  - 写入：AES-256，PBKDF2-HMAC-SHA1 1000 轮，密钥 = 加密密钥 || HMAC 密钥 || 2 字节校验值；
 *  - WinZip AES 的 CTR 计数器是小端递增，JCA 的 AES/CTR 是大端，所以用 ECB 手工搭 CTR。
 */
public final class WinZipAes {

    private WinZipAes() {}

    public static final int METHOD_AES = 99;
    private static final int AES_HMAC_LEN = 10;
    private static final int PBKDF2_ROUNDS = 1000;

    /** 0x9901 扩展字段的内容 */
    public static class AesInfo {
        public int version;     // 1 = AE-1, 2 = AE-2
        public int strength;    // 1 = 128, 2 = 192, 3 = 256
        public int method;      // 实际的压缩方法：0 stored / 8 deflate
    }

    /** 在扩展字段里找 0x9901（WinZip AES）。找不到返回 null。 */
    public static AesInfo parseAesExtra(byte[] extra) {
        if (extra == null) return null;
        int p = 0;
        while (p + 4 <= extra.length) {
            int id = (extra[p] & 0xff) | ((extra[p + 1] & 0xff) << 8);
            int len = (extra[p + 2] & 0xff) | ((extra[p + 3] & 0xff) << 8);
            int start = p + 4;
            if (start + len > extra.length) break;
            if (id == 0x9901 && len >= 7) {
                AesInfo info = new AesInfo();
                info.version = (extra[start] & 0xff) | ((extra[start + 1] & 0xff) << 8);
                // start+2, start+3 是厂商 ID "AE"
                info.strength = extra[start + 4] & 0xff;
                info.method = (extra[start + 5] & 0xff) | ((extra[start + 6] & 0xff) << 8);
                return info;
            }
            p = start + len;
        }
        return null;
    }

    /** 条目是否加密（通用位 bit 0） */
    public static boolean isEncrypted(ZipArchiveEntry e) {
        return (e.getRawFlag() & 1) != 0;
    }

    /**
     * 把一个条目的原始流字节解成「解压后的明文」。
     * raw 是 getRawInputStream 读出来的完整数据（含加密头和 HMAC）。
     * 密码为空或不对时抛 IOException，消息是给用户看的中文。
     */
    public static byte[] decodeEntry(ZipArchiveEntry e, byte[] raw, String password)
            throws IOException {
        boolean enc = isEncrypted(e);
        int method = e.getMethod();
        AesInfo aes = parseAesExtra(e.getLocalFileDataExtra());
        if (aes == null) aes = parseAesExtra(e.getCentralDirectoryExtra());

        if (!enc) {
            return decompress(raw, method, e.getSize(), e.getName());
        }

        if (password == null || password.isEmpty()) {
            throw new IOException("这个压缩包有密码，先在「压缩包密码」里填上：" + e.getName());
        }

        if (method == METHOD_AES || aes != null) {
            if (aes == null) throw new IOException("加密条目缺少 AES 信息：" + e.getName());
            byte[] plain = decryptAes(raw, aes, password, e.getName());
            return decompress(plain, aes.method, e.getSize(), e.getName());
        }

        // 传统 ZipCrypto（decryptZipCrypto 内部已经解压并校验过 CRC）
        boolean descriptor = (e.getRawFlag() & 8) != 0;
        return decryptZipCrypto(raw, e, descriptor, password);
    }

    // ================= 读取：WinZip AES =================

    private static byte[] decryptAes(byte[] raw, AesInfo info, String password, String name)
            throws IOException {
        int keyLen, saltLen;
        switch (info.strength) {
            case 1: keyLen = 16; saltLen = 8; break;
            case 2: keyLen = 24; saltLen = 12; break;
            case 3: keyLen = 32; saltLen = 16; break;
            default:
                throw new IOException("不认识的 AES 强度（" + info.strength + "）：" + name);
        }
        int headerLen = saltLen + 2;
        if (raw.length < headerLen + AES_HMAC_LEN) {
            throw new IOException("加密数据不完整：" + name);
        }
        byte[] salt = Arrays.copyOfRange(raw, 0, saltLen);
        byte[] verifier = Arrays.copyOfRange(raw, saltLen, saltLen + 2);
        byte[] cipherText = Arrays.copyOfRange(raw, headerLen, raw.length - AES_HMAC_LEN);
        byte[] mac = Arrays.copyOfRange(raw, raw.length - AES_HMAC_LEN, raw.length);

        // 密码编码：先按 UTF-8，不行再试 UTF-16LE / GBK（不同压缩软件不一样）
        String[] encodings = {"UTF-8", "UTF-16LE", "GBK"};
        for (String encName : encodings) {
            byte[] pwd;
            try {
                pwd = password.getBytes(encName);
            } catch (Exception ex) {
                continue;
            }
            byte[] km = pbkdf2HmacSha1(pwd, salt, PBKDF2_ROUNDS, keyLen * 2 + 2);
            byte[] v = Arrays.copyOfRange(km, keyLen * 2, keyLen * 2 + 2);
            if (!Arrays.equals(v, verifier)) continue;

            byte[] encKey = Arrays.copyOfRange(km, 0, keyLen);
            byte[] macKey = Arrays.copyOfRange(km, keyLen, keyLen * 2);
            byte[] wantMac = hmacSha1(macKey, cipherText);
            boolean macOk = true;
            for (int i = 0; i < AES_HMAC_LEN; i++) {
                if (wantMac[i] != mac[i]) { macOk = false; break; }
            }
            if (!macOk) {
                throw new IOException("压缩包密码不对，或者数据坏了：" + name);
            }
            return aesCtr(encKey, cipherText);
        }
        throw new IOException("压缩包密码不对：" + name);
    }

    // ================= 读取：ZipCrypto =================

    private static final int[] CRC_TABLE = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            int c = i;
            for (int k = 0; k < 8; k++) {
                c = (c & 1) != 0 ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
            }
            CRC_TABLE[i] = c;
        }
    }

    private static final class ZipCryptoKeys {
        int k0 = 0x12345678;
        int k1 = 0x23456789;
        int k2 = 0x34567890;

        void update(int b) {
            k0 = (k0 >>> 8) ^ CRC_TABLE[(k0 ^ b) & 0xff];
            k1 = (k1 + (k0 & 0xff)) * 134775813 + 1;
            k2 = (k2 >>> 8) ^ CRC_TABLE[(k2 ^ (k1 >>> 24)) & 0xff];
        }

        int decryptByte() {
            int t = (k2 | 2) & 0xffff;
            return ((t * (t ^ 1)) >>> 8) & 0xff;
        }
    }

    private static byte[] decryptZipCrypto(byte[] raw, ZipArchiveEntry e,
                                           boolean descriptor, String password)
            throws IOException {
        if (raw.length < 12) throw new IOException("加密数据不完整：" + e.getName());
        byte[] pwd;
        try {
            pwd = password.getBytes("UTF-8");
        } catch (Exception ex) {
            pwd = password.getBytes(StandardCharsets.UTF_8);
        }
        // 7-Zip / 老 WinZip 可能用本地编码或 UTF-16LE，几个都试
        byte[][] candidates = new byte[][]{
                pwd,
                password.getBytes(StandardCharsets.UTF_16LE),
                charsetBytes(password, "GBK"),
        };
        // 有数据描述符（flag bit 3）时校验字节是 DOS 时间的高字节，否则是 CRC 的高字节
        int check;
        if (descriptor) {
            byte[] dos = ZipUtil.toDosTime(e.getTime());
            check = dos[3] & 0xff;
        } else {
            check = (int) ((e.getCrc() >>> 24) & 0xff);
        }
        // 如果 CRC 未知（-1），退化成只靠解压校验
        boolean haveCheck = !descriptor && e.getCrc() >= 0;

        for (byte[] pb : candidates) {
            if (pb == null) continue;
            ZipCryptoKeys keys = new ZipCryptoKeys();
            for (byte b : pb) keys.update(b & 0xff);
            byte[] out = new byte[raw.length];
            for (int i = 0; i < raw.length; i++) {
                int c = (raw[i] & 0xff) ^ keys.decryptByte();
                keys.update(c);            // 传统 ZipCrypto 用明文更新密钥
                out[i] = (byte) c;
            }
            int got = out[11] & 0xff;
            if (haveCheck && got != check) continue;
            if (descriptor && !haveCheck && got != check) continue;
            byte[] plain = Arrays.copyOfRange(out, 12, out.length);
            try {
                byte[] data = decompress(plain, e.getMethod(), e.getSize(), e.getName());
                if (e.getCrc() >= 0 && e.getMethod() != METHOD_AES) {
                    CRC32 crc = new CRC32();
                    crc.update(data, 0, data.length);
                    if (e.getCrc() != crc.getValue()) continue;
                }
                return data;
            } catch (IOException ignore) {
                // 这个编码不对，试下一个
            }
        }
        throw new IOException("压缩包密码不对：" + e.getName());
    }

    private static byte[] charsetBytes(String s, String charset) {
        try {
            return s.getBytes(charset);
        } catch (Exception e) {
            return null;
        }
    }

    // ================= 解压 =================

    private static byte[] decompress(byte[] data, int method, long expected, String name)
            throws IOException {
        if (method == 0) return data;
        if (method == 8) {
            Inflater inf = new Inflater(true);
            try {
                InputStream in = new InflaterInputStream(new ByteArrayInputStream(data), inf);
                byte[] out = Io.readAll(in, expected);
                return out;
            } catch (Exception ex) {
                throw new IOException("解压失败（" + name + "）：" + ex.getMessage(), ex);
            } finally {
                inf.end();
            }
        }
        throw new IOException("这个压缩包用了不支持的压缩方法（" + method + "）：" + name);
    }

    // ================= 写入：WinZip AES-256 AE-2 =================

    /** 把明文加密成 WinZip AES-256 数据：salt(16) + verifier(2) + 密文 + HMAC(10) */
    public static byte[] encryptAes256(byte[] plain, String password) throws IOException {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        byte[] pwd = password.getBytes(StandardCharsets.UTF_8);
        byte[] km = pbkdf2HmacSha1(pwd, salt, PBKDF2_ROUNDS, 32 * 2 + 2);
        byte[] encKey = Arrays.copyOfRange(km, 0, 32);
        byte[] macKey = Arrays.copyOfRange(km, 32, 64);
        byte[] verifier = Arrays.copyOfRange(km, 64, 66);

        byte[] cipherText = aesCtr(encKey, plain);
        byte[] mac = hmacSha1(macKey, cipherText);

        ByteArrayOutputStream out = new ByteArrayOutputStream(
                16 + 2 + cipherText.length + AES_HMAC_LEN);
        out.write(salt);
        out.write(verifier);
        out.write(cipherText);
        out.write(mac, 0, AES_HMAC_LEN);
        return out.toByteArray();
    }

    /**
     * 0x9901 扩展字段的内容（7 字节，不含 4 字节的头）。
     * 头（id + 长度）由 ZipArchiveOutputStream 根据 headerId 自己写。
     */
    public static byte[] aesExtraData(int version, int strength, int method) {
        return new byte[]{
                (byte) (version & 0xff), (byte) ((version >>> 8) & 0xff),
                'A', 'E',
                (byte) strength,
                (byte) (method & 0xff), (byte) ((method >>> 8) & 0xff),
        };
    }

    // ================= 密码学小工具 =================

    /** PBKDF2-HMAC-SHA1（只用一把盐、一个输出块长度，够 ZIP 用） */
    private static byte[] pbkdf2HmacSha1(byte[] password, byte[] salt, int rounds, int dkLen)
            throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            // HMAC 的 key 长度超过块大小时 Java 会自己先哈希，这里不用管
            mac.init(new SecretKeySpec(password, "HmacSHA1"));
            int hLen = mac.getMacLength();
            int blocks = (dkLen + hLen - 1) / hLen;
            byte[] out = new byte[dkLen];
            for (int i = 1; i <= blocks; i++) {
                mac.reset();
                mac.update(salt);
                mac.update((byte) (i >>> 24));
                mac.update((byte) (i >>> 16));
                mac.update((byte) (i >>> 8));
                mac.update((byte) i);
                byte[] u = mac.doFinal();
                byte[] t = u.clone();
                for (int r = 1; r < rounds; r++) {
                    u = mac.doFinal(u);
                    for (int k = 0; k < t.length; k++) t[k] ^= u[k];
                }
                int off = (i - 1) * hLen;
                int n = Math.min(hLen, dkLen - off);
                System.arraycopy(t, 0, out, off, n);
            }
            return out;
        } catch (Exception e) {
            throw new IOException("密码派生失败：" + e.getMessage(), e);
        }
    }

    private static byte[] hmacSha1(byte[] key, byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IOException("HMAC 失败：" + e.getMessage(), e);
        }
    }

    /**
     * WinZip AES 用的 AES-CTR：计数器 128 位小端，从全 0 开始。
     * JCA 的 CTR 是大端计数器，所以用 ECB 一块块搭。
     */
    private static byte[] aesCtr(byte[] key, byte[] data) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] out = new byte[data.length];
            // WinZip AES 的计数器从 1 开始（不是 0）
            byte[] counter = new byte[16];
            counter[0] = 1;
            final int BLOCKS = 64;
            byte[] buf = new byte[16 * BLOCKS];
            int pos = 0;
            while (pos < data.length) {
                int blocks = Math.min(BLOCKS, (data.length - pos + 15) / 16);
                for (int i = 0; i < blocks; i++) {
                    System.arraycopy(counter, 0, buf, i * 16, 16);
                    incLittle(counter);
                }
                byte[] ks = cipher.doFinal(buf, 0, blocks * 16);
                int n = Math.min(blocks * 16, data.length - pos);
                for (int i = 0; i < n; i++) {
                    out[pos + i] = (byte) (data[pos + i] ^ ks[i]);
                }
                pos += n;
            }
            return out;
        } catch (Exception e) {
            throw new IOException("AES 失败：" + e.getMessage(), e);
        }
    }

    private static void incLittle(byte[] c) {
        for (int i = 0; i < 16; i++) {
            c[i]++;
            if (c[i] != 0) break;
        }
    }
}
