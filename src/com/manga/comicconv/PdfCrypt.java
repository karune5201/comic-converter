package com.manga.comicconv;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * PDF 标准安全处理器（Standard Security Handler）。
 *
 * 读：支持 V1/V2（RC4 40/128）、V4（RC4 或 AESV2）、V5（AESV3，R5/R6）。
 * 写：只生成 V5 / R6（AES-256），这是目前 Acrobat、pdfium 都认的现代方案。
 *
 * 这个类不依赖 android.*，方便在桌面上直接跑测试。
 */
public final class PdfCrypt {

    public static final int RC4 = 0;
    public static final int AESV2 = 1;
    public static final int AESV3 = 2;
    /** /StmF /Identity：流不加密（V4 里偶尔能见到） */
    public static final int NONE = 3;

    private static final byte[] PAD = {
            (byte) 0x28, (byte) 0xBF, (byte) 0x4E, (byte) 0x5E, (byte) 0x4E, (byte) 0x75, (byte) 0x8A, (byte) 0x41,
            (byte) 0x64, (byte) 0x00, (byte) 0x4E, (byte) 0x56, (byte) 0xFF, (byte) 0xFA, (byte) 0x01, (byte) 0x08,
            (byte) 0x2E, (byte) 0x2E, (byte) 0x00, (byte) 0xB6, (byte) 0xD0, (byte) 0x68, (byte) 0x3E, (byte) 0x80,
            (byte) 0x2F, (byte) 0x0C, (byte) 0xA9, (byte) 0xFE, (byte) 0x64, (byte) 0x53, (byte) 0x69, (byte) 0x7A};

    private final int v;
    private final int r;
    private final int keyLen;
    private final int mode;
    private final int p;
    private final boolean encryptMetadata;
    private final byte[] o, u, oe, ue, perms;
    private final byte[] id0;

    private byte[] fileKey;
    private byte[] objKeyCache;
    private int objKeyNum = -1;
    private int objKeyGen = -1;

    private PdfCrypt(int v, int r, int keyLen, int mode, int p, boolean encryptMetadata,
                     byte[] o, byte[] u, byte[] oe, byte[] ue, byte[] perms, byte[] id0) {
        this.v = v;
        this.r = r;
        this.keyLen = keyLen;
        this.mode = mode;
        this.p = p;
        this.encryptMetadata = encryptMetadata;
        this.o = o == null ? new byte[0] : o;
        this.u = u == null ? new byte[0] : u;
        this.oe = oe == null ? new byte[0] : oe;
        this.ue = ue == null ? new byte[0] : ue;
        this.perms = perms == null ? new byte[0] : perms;
        this.id0 = id0 == null ? new byte[0] : id0;
    }

    // ======================= 读：构造与认证 =======================

    public static PdfCrypt forReading(int v, int r, int lengthBits, int cfm,
                                      boolean encryptMetadata, int p,
                                      byte[] o, byte[] u, byte[] oe, byte[] ue, byte[] perms,
                                      byte[] id0) {
        int mode;
        int keyLen;
        if (cfm == -1) {
            mode = NONE;
            keyLen = 16;
        } else if (v == 5) {
            mode = AESV3;
            keyLen = 32;
        } else if (cfm == 1) {
            mode = AESV2;
            keyLen = lengthBits > 0 ? lengthBits / 8 : 16;
        } else {
            mode = RC4;
            keyLen = lengthBits > 0 ? lengthBits / 8 : (v == 1 ? 5 : 16);
        }
        if (keyLen <= 0 || keyLen > 16 && mode != AESV3) keyLen = mode == AESV3 ? 32 : 16;
        return new PdfCrypt(v, r, keyLen, mode, p, encryptMetadata, o, u, oe, ue, perms, id0);
    }

    /**
     * 用密码认证。先当用户密码试，不行再当所有者密码试。
     * 成功返回 true，fileKey 就绪。
     */
    public boolean auth(String password) {
        byte[] pwd = utf8(password == null ? "" : password);
        if (v == 5) return authV5(pwd);
        return authLegacy(pwd);
    }

    private boolean authV5(byte[] pwd) {
        if (u.length < 48 || o.length < 48) return false;
        // 用户密码
        byte[] vs = Arrays.copyOfRange(u, 32, 40);
        byte[] ks = Arrays.copyOfRange(u, 40, 48);
        try {
            byte[] h = hashV5(pwd, vs, new byte[0], r);
            if (eq(h, u, 0, 32)) {
                fileKey = aesCbcNoPad(hashV5(pwd, ks, new byte[0], r), new byte[16], ue, false);
                return fileKey != null && fileKey.length == 32;
            }
            // 所有者密码
            vs = Arrays.copyOfRange(o, 32, 40);
            ks = Arrays.copyOfRange(o, 40, 48);
            h = hashV5(pwd, vs, Arrays.copyOf(u, 48), r);
            if (eq(h, o, 0, 32)) {
                fileKey = aesCbcNoPad(hashV5(pwd, ks, Arrays.copyOf(u, 48), r), new byte[16], oe, false);
                return fileKey != null && fileKey.length == 32;
            }
        } catch (Exception ignore) {
        }
        return false;
    }

    private boolean authLegacy(byte[] pwd) {
        try {
            if (checkLegacyUser(padPassword(pwd))) {
                fileKey = legacyKey(padPassword(pwd));
                return true;
            }
            byte[] opad = padPassword(pwd);
            byte[] up = decryptO(opad);
            if (up != null && checkLegacyUser(up)) {
                fileKey = legacyKey(up);
                return true;
            }
        } catch (Exception ignore) {
        }
        return false;
    }

    private boolean checkLegacyUser(byte[] userPad) throws Exception {
        byte[] key = legacyKey(userPad);
        byte[] calc;
        if (r == 2) {
            calc = rc4(key, PAD);
        } else {
            byte[] h = md5(concat(PAD, id0));
            calc = rc4(key, h);
            for (int i = 1; i <= 19; i++) {
                calc = rc4(xorKey(key, i), calc);
            }
        }
        return eq(calc, u, 0, 16);
    }

    /** Algorithm 2：从用户填充口令算文件密钥 */
    private byte[] legacyKey(byte[] userPad) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(userPad);
        b.write(o);
        b.write(le32(p));
        b.write(id0);
        if (r >= 4 && !encryptMetadata) b.write(new byte[]{-1, -1, -1, -1});
        byte[] h = md5(b.toByteArray());
        if (r >= 3) {
            for (int i = 0; i < 50; i++) h = md5(Arrays.copyOf(h, keyLen));
        }
        return Arrays.copyOf(h, keyLen);
    }

    /** Algorithm 7：用所有者口令解出 32 字节用户填充口令 */
    private byte[] decryptO(byte[] ownerPad) throws Exception {
        byte[] key = md5(ownerPad);
        if (r >= 3) {
            for (int i = 0; i < 50; i++) key = md5(key);
        }
        if (r == 2) {
            return rc4(key, o);
        }
        byte[] out = rc4(key, o);
        for (int i = 1; i <= 19; i++) {
            out = rc4(xorKey(key, i), out);
        }
        return out;
    }

    // ======================= 读：解密 =======================

    /** 解密一条流（或字符串）。objNum 是它所在对象的对象号。 */
    public byte[] decryptStream(int objNum, int gen, byte[] data) {
        if (data == null || data.length == 0) return data;
        if (mode == NONE) return data;
        try {
            if (mode == AESV3) {
                return aesCbc(sha256key(fileKey), data, false);
            }
            byte[] key = objKey(objNum, gen, mode == AESV2);
            if (mode == AESV2) return aesCbc(new SecretKeySpec(key, "AES"), data, false);
            return rc4(key, data);
        } catch (Exception e) {
            return data;
        }
    }

    private SecretKeySpec sha256key(byte[] k) {
        return new SecretKeySpec(k, "AES");
    }

    private byte[] objKey(int objNum, int gen, boolean aes) throws Exception {
        if (objKeyCache != null && objKeyNum == objNum && objKeyGen == gen) return objKeyCache;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(fileKey);
        b.write(new byte[]{(byte) (objNum & 0xff), (byte) ((objNum >> 8) & 0xff),
                (byte) ((objNum >> 16) & 0xff), (byte) (gen & 0xff), (byte) ((gen >> 8) & 0xff)});
        if (aes) b.write(new byte[]{'s', 'A', 'l', 'T'});
        byte[] h = md5(b.toByteArray());
        int n = Math.min(fileKey.length + 5, 16);
        byte[] k = Arrays.copyOf(h, n);
        objKeyCache = k;
        objKeyNum = objNum;
        objKeyGen = gen;
        return k;
    }

    // ======================= 写：AES-256 / R6 =======================

    private static final SecureRandom RND = new SecureRandom();

    /** 生成一个 R6（AES-256）加密器。ownerPwd 为空时用 userPwd 代替。 */
    public static PdfCrypt forWriting(String userPwd, String ownerPwd) {
        String up = userPwd == null ? "" : userPwd;
        String op = ownerPwd == null || ownerPwd.isEmpty() ? up : ownerPwd;
        byte[] fileKey = new byte[32];
        RND.nextBytes(fileKey);
        try {
            byte[] uvs = new byte[8], uks = new byte[8], ovs = new byte[8], oks = new byte[8];
            RND.nextBytes(uvs);
            RND.nextBytes(uks);
            RND.nextBytes(ovs);
            RND.nextBytes(oks);
            byte[] upb = utf8(up);
            byte[] opb = utf8(op);
            byte[] u = concat(hashV5(upb, uvs, new byte[0], 6), uvs, uks);
            byte[] ue = aesCbcNoPad(hashV5(upb, uks, new byte[0], 6), new byte[16], fileKey, true);
            byte[] o = concat(hashV5(opb, ovs, u, 6), ovs, oks);
            byte[] oe = aesCbcNoPad(hashV5(opb, oks, u, 6), new byte[16], fileKey, true);
            int perm = -4;
            byte[] permsPlain = new byte[16];
            permsPlain[0] = (byte) (perm & 0xff);
            permsPlain[1] = (byte) ((perm >> 8) & 0xff);
            permsPlain[2] = (byte) ((perm >> 16) & 0xff);
            permsPlain[3] = (byte) ((perm >> 24) & 0xff);
            permsPlain[4] = permsPlain[5] = permsPlain[6] = permsPlain[7] = (byte) 0xff;
            permsPlain[8] = 'T';
            permsPlain[9] = 'a';
            permsPlain[10] = 'd';
            permsPlain[11] = 'b';
            RND.nextBytes(new byte[]{0});   // 只为了保持随机源热身
            byte[] tail = new byte[4];
            RND.nextBytes(tail);
            System.arraycopy(tail, 0, permsPlain, 12, 4);
            byte[] perms = aesEcb(fileKey, permsPlain, true);

            PdfCrypt c = new PdfCrypt(5, 6, 32, AESV3, perm, true, o, u, oe, ue, perms, new byte[16]);
            c.fileKey = fileKey;
            return c;
        } catch (Exception e) {
            throw new IllegalStateException("生成 PDF 加密参数失败：" + e.getMessage());
        }
    }

    public byte[] getO() { return o; }
    public byte[] getU() { return u; }
    public byte[] getOE() { return oe; }
    public byte[] getUE() { return ue; }
    public byte[] getPerms() { return perms; }
    public int getP() { return p; }
    public int getMode() { return mode; }
    public boolean isEncryptMetadata() { return encryptMetadata; }
    public int getR() { return r; }
    public int getV() { return v; }

    /** 加密一个 PDF 字符串（规则与流相同：V5 用文件密钥 + 随机 IV） */
    public byte[] encryptString(int objNum, int gen, byte[] data) {
        return encryptStream(objNum, gen, data);
    }

    /** 加密一条流/字符串：随机 16 字节 IV 前缀 + AES-256-CBC（PKCS#5 填充） */
    public byte[] encryptStream(int objNum, int gen, byte[] data) {
        try {
            byte[] iv = new byte[16];
            RND.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(fileKey, "AES"), new IvParameterSpec(iv));
            byte[] enc = c.doFinal(data);
            return concat(iv, enc);
        } catch (Exception e) {
            throw new IllegalStateException("PDF 加密失败：" + e.getMessage());
        }
    }

    // ======================= 算法工具 =======================

    private static byte[] hashV5(byte[] pwd, byte[] salt, byte[] udata, int r) throws Exception {
        // 口令最长 127 字节（ISO 32000-2）
        if (pwd.length > 127) pwd = Arrays.copyOf(pwd, 127);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(pwd);
        md.update(salt);
        md.update(udata);
        byte[] k = md.digest();
        if (r == 5) return k;   // R5 只做一次 SHA-256，R6 才走下面的迭代
        int round = 0;
        byte[] e;
        while (true) {
            ByteArrayOutputStream k1 = new ByteArrayOutputStream(64 * (pwd.length + 32 + udata.length));
            for (int i = 0; i < 64; i++) {
                k1.write(pwd);
                k1.write(k);
                k1.write(udata);
            }
            byte[] k1b = k1.toByteArray();
            e = aesCbcNoPad(new SecretKeySpec(Arrays.copyOfRange(k, 0, 16), "AES"),
                    Arrays.copyOfRange(k, 16, 32), k1b, true);
            int mod = 0;
            for (int i = 0; i < 16; i++) mod += (e[i] & 0xff);
            mod %= 3;
            MessageDigest m2 = MessageDigest.getInstance(
                    mod == 0 ? "SHA-256" : mod == 1 ? "SHA-384" : "SHA-512");
            // 注意：每轮 K 必须保留完整摘要（SHA-384/512 是 48/64 字节），
            // 下一轮的 K1 用完整 K；只有最终返回值才截成 32 字节。
            k = m2.digest(e);
            round++;
            if (round >= 64 && (e[e.length - 1] & 0xff) <= round - 32) break;
        }
        return Arrays.copyOf(k, 32);
    }

    static byte[] rc4(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xff)) & 255;
            int t = s[i]; s[i] = s[j]; s[j] = t;
        }
        byte[] out = new byte[data.length];
        int i = 0;
        j = 0;
        for (int k = 0; k < data.length; k++) {
            i = (i + 1) & 255;
            j = (j + s[i]) & 255;
            int t = s[i]; s[i] = s[j]; s[j] = t;
            out[k] = (byte) (data[k] ^ s[(s[i] + s[j]) & 255]);
        }
        return out;
    }

    static byte[] xorKey(byte[] key, int x) {
        byte[] k = new byte[key.length];
        for (int i = 0; i < key.length; i++) k[i] = (byte) (key[i] ^ x);
        return k;
    }

    private static byte[] aesCbc(SecretKeySpec key, byte[] data, boolean encrypt) throws Exception {
        if (data.length < 16) return new byte[0];
        byte[] iv = Arrays.copyOfRange(data, 0, 16);
        byte[] body = Arrays.copyOfRange(data, 16, data.length);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new IvParameterSpec(iv));
        return c.doFinal(body);
    }

    /** 不带填充的 AES-CBC（R6 的 UE/OE/2.B 都用它） */
    static byte[] aesCbcNoPad(byte[] key, byte[] iv, byte[] data, boolean encrypt) throws Exception {
        return aesCbcNoPad(new SecretKeySpec(key, "AES"), iv, data, encrypt);
    }

    private static byte[] aesCbcNoPad(SecretKeySpec key, byte[] iv, byte[] data, boolean encrypt)
            throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key, new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    private static byte[] aesEcb(byte[] key, byte[] data, boolean encrypt) throws Exception {
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        return c.doFinal(data);
    }

    private static byte[] padPassword(byte[] pwd) {
        byte[] out = new byte[32];
        int n = Math.min(pwd.length, 32);
        System.arraycopy(pwd, 0, out, 0, n);
        for (int i = n; i < 32; i++) out[i] = PAD[i - n];
        return out;
    }

    /** 给桌面测试用：算出某个对象的密钥 */
    byte[] debugObjectKey(int objNum, int gen) throws Exception {
        return objKey(objNum, gen, mode == AESV2);
    }

    static byte[] md5(byte[] data) throws Exception {
        return MessageDigest.getInstance("MD5").digest(data);
    }

    static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    static boolean eq(byte[] a, byte[] b, int bOff, int n) {
        if (a.length < n || b.length < bOff + n) return false;
        for (int i = 0; i < n; i++) if (a[i] != b[bOff + i]) return false;
        return true;
    }

    static byte[] le32(int v) {
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) if (p != null) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            if (p == null) continue;
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02X", x & 0xff));
        return s.toString();
    }

    static byte[] unhex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
