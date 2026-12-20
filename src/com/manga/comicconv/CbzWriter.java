package com.manga.comicconv;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * CBZ 输出：原始字节原样打包，字节级无损。
 * 图片本身已是压缩格式，默认用 STORED（不再 deflate），速度快且无收益损失。
 *
 * 加密（opt.cbzPassword 非空）：用 WinZip AES-256（AE-2，method 99）加密每个条目，
 * 与 7-Zip / WinRAR / pyzipper 兼容；条目本身仍是 STORED。
 * 因为 Commons Compress 的 ZipArchiveOutputStream 拒绝写入加密条目，
 * 加密时这里直接手写 ZIP 的本地头 / 中央目录，结构很简单。
 */
public class CbzWriter implements ComicWriter {

    public static class Options {
        /** true = STORED 不压缩 */
        public boolean store = true;
        /** 写 ComicInfo.xml 元数据 */
        public boolean comicInfo = true;
        /** 非空 = 用 WinZip AES-256 加密整个 CBZ */
        public String cbzPassword;
    }

    private final File outFile;
    private final Options opt;
    private final Report rep = new Report();

    /** 未加密时用 JDK 的 ZipOutputStream */
    private ZipOutputStream zos;
    /** 加密时手写：数据写到 bos，中央目录信息攒在 cd 里 */
    private OutputStream encOut;
    private ByteArrayOutputStream encBuf;
    private final ByteArrayOutputStream cd = new ByteArrayOutputStream();
    private long encOffset;
    private int encCount;
    private Meta meta;
    private boolean closed, finished;

    /** 收集每页宽高，finish 时写进 ComicInfo.xml */
    private final ArrayList<int[]> dims = new ArrayList<>();

    public CbzWriter(File outFile, Options opt) {
        this.outFile = outFile;
        this.opt = opt != null ? opt : new Options();
    }

    private boolean encrypted() {
        return opt.cbzPassword != null && !opt.cbzPassword.isEmpty();
    }

    @Override
    public void begin(Meta meta) throws Exception {
        this.meta = meta != null ? meta : new Meta();
        if (encrypted()) {
            encOut = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 16);
            encOffset = 0;
            encCount = 0;
            cd.reset();
        } else {
            zos = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(outFile), 1 << 16));
            zos.setComment("ComicConv");
            if (!opt.store) {
                zos.setLevel(1);   // 图片再压也几乎没收益，用最低级别
            }
        }
    }

    @Override
    public void addPage(Page page) throws Exception {
        if (page == null || page.data == null || page.data.length == 0) {
            rep.failedPages++;
            rep.note("第 " + (page == null ? -1 : page.index + 1) + " 页是空的，跳过");
            return;
        }
        writeEntry(page.outName(), page.data);

        int w = page.info != null ? page.info.width : 0;
        int h = page.info != null ? page.info.height : 0;
        dims.add(new int[]{w, h});
        rep.exactPages++;
    }

    /** 写一个条目（加密或明文） */
    private void writeEntry(String name, byte[] data) throws Exception {
        if (encrypted()) {
            writeAesEntry(name, data);
            return;
        }

        ZipEntry e = new ZipEntry(name);
        if (opt.store) {
            // STORED 必须自己算 CRC 和长度
            CRC32 crc = new CRC32();
            crc.update(data, 0, data.length);
            e.setMethod(ZipEntry.STORED);
            e.setSize(data.length);
            e.setCompressedSize(data.length);
            e.setCrc(crc.getValue());
        } else {
            e.setMethod(ZipEntry.DEFLATED);
        }
        e.setTime(System.currentTimeMillis());
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    // ================= 加密条目：手写 ZIP =================

    private void writeAesEntry(String name, byte[] data) throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] extra = aesExtraField();
        byte[] enc = WinZipAes.encryptAes256(data, opt.cbzPassword);

        int flags = 0x0001 | 0x0800;       // 加密 + UTF-8 文件名
        int method = WinZipAes.METHOD_AES;
        int version = 51;                  // 5.1 = AES
        byte[] dos = dosTime(System.currentTimeMillis());

        long localOffset = encOffset;

        // 本地文件头
        ByteArrayOutputStream lh = new ByteArrayOutputStream(30 + nameBytes.length + extra.length);
        le32(lh, 0x04034b50);
        le16(lh, version);
        le16(lh, flags);
        le16(lh, method);
        le16(lh, u16(dos, 0));             // 时间
        le16(lh, u16(dos, 2));             // 日期
        le32(lh, 0);                       // CRC：AE-2 填 0
        le32(lh, enc.length);
        le32(lh, data.length);
        le16(lh, nameBytes.length);
        le16(lh, extra.length);
        lh.write(nameBytes);
        lh.write(extra);
        encOut.write(lh.toByteArray());
        encOut.write(enc);
        encOffset += lh.size() + enc.length;

        // 中央目录
        le32(cd, 0x02014b50);
        le16(cd, version);                 // version made by
        le16(cd, version);                 // version needed
        le16(cd, flags);
        le16(cd, method);
        le16(cd, u16(dos, 0));
        le16(cd, u16(dos, 2));
        le32(cd, 0);                       // CRC
        le32(cd, enc.length);
        le32(cd, data.length);
        le16(cd, nameBytes.length);
        le16(cd, extra.length);
        le16(cd, 0);                       // comment length
        le16(cd, 0);                       // disk number
        le16(cd, 0);                       // internal attrs
        le32(cd, 0);                       // external attrs
        le32(cd, (int) localOffset);
        cd.write(nameBytes);
        cd.write(extra);
        encCount++;
    }

    private static byte[] aesExtraField() {
        // 0x9901 扩展：version(2) + "AE" + strength(1=256) + 实际方法(2=STORED)
        byte[] data = WinZipAes.aesExtraData(2, 3, ZipEntry.STORED);
        byte[] out = new byte[4 + data.length];
        out[0] = 0x01;
        out[1] = (byte) 0x99;
        out[2] = (byte) data.length;
        out[3] = 0;
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    private static void le16(OutputStream o, int v) throws IOException {
        o.write(v & 0xff);
        o.write((v >>> 8) & 0xff);
    }

    private static void le32(OutputStream o, int v) throws IOException {
        o.write(v & 0xff);
        o.write((v >>> 8) & 0xff);
        o.write((v >>> 16) & 0xff);
        o.write((v >>> 24) & 0xff);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    /** 当前时间 → DOS 时间日期（date 在前，time 在后，跟本地头里的顺序相反） */
    private static byte[] dosTime(long millis) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(millis);
        int year = c.get(java.util.Calendar.YEAR);
        int month = c.get(java.util.Calendar.MONTH) + 1;
        int day = c.get(java.util.Calendar.DAY_OF_MONTH);
        int hour = c.get(java.util.Calendar.HOUR_OF_DAY);
        int minute = c.get(java.util.Calendar.MINUTE);
        int second = c.get(java.util.Calendar.SECOND);
        int time = (hour << 11) | (minute << 5) | (second / 2);
        int date = ((year - 1980) << 9) | (month << 5) | day;
        return new byte[]{
                (byte) (time & 0xff), (byte) ((time >>> 8) & 0xff),
                (byte) (date & 0xff), (byte) ((date >>> 8) & 0xff),
        };
    }

    private void finishEncrypted() throws IOException {
        // 中央目录
        byte[] cdBytes = cd.toByteArray();
        long cdOffset = encOffset;
        encOut.write(cdBytes);
        // 结束记录
        ByteArrayOutputStream eocd = new ByteArrayOutputStream(22 + 8);
        le32(eocd, 0x06054b50);
        le16(eocd, 0);
        le16(eocd, 0);
        le16(eocd, encCount);
        le16(eocd, encCount);
        le32(eocd, cdBytes.length);
        le32(eocd, (int) cdOffset);
        byte[] comment = "ComicConv".getBytes(StandardCharsets.UTF_8);
        le16(eocd, comment.length);
        eocd.write(comment);
        encOut.write(eocd.toByteArray());
        encOut.flush();
    }

    @Override
    public void finish() throws Exception {
        if (finished) return;
        finished = true;
        if (opt.comicInfo) {
            byte[] xml = buildComicInfo();
            writeEntry("ComicInfo.xml", xml);
        }
        if (encrypted()) {
            finishEncrypted();
        } else {
            zos.finish();
            zos.flush();
        }
    }

    private byte[] buildComicInfo() {
        StringBuilder b = new StringBuilder(256 + dims.size() * 64);
        b.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        b.append("<ComicInfo xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\"")
         .append(" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\n");
        b.append("  <Title>").append(xmlEsc(meta.title)).append("</Title>\n");
        if (meta.author != null && !meta.author.isEmpty()) {
            b.append("  <Writer>").append(xmlEsc(meta.author)).append("</Writer>\n");
        }
        b.append("  <PageCount>").append(dims.size()).append("</PageCount>\n");
        b.append("  <LanguageISO>").append(xmlEsc(meta.language)).append("</LanguageISO>\n");
        b.append("  <Manga>YesAndRightToLeft</Manga>\n");
        b.append("  <Pages>\n");
        for (int i = 0; i < dims.size(); i++) {
            int[] d = dims.get(i);
            b.append("    <Page Image=\"").append(i).append('"');
            if (d[0] > 0) b.append(" ImageWidth=\"").append(d[0]).append('"');
            if (d[1] > 0) b.append(" ImageHeight=\"").append(d[1]).append('"');
            if (i == 0) b.append(" Type=\"FrontCover\"");
            b.append("/>\n");
        }
        b.append("  </Pages>\n</ComicInfo>\n");
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String xmlEsc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default:
                    // 过滤 XML 1.0 不允许的控制字符
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') b.append(' ');
                    else b.append(c);
            }
        }
        return b.toString();
    }

    @Override
    public Report report() { return rep; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (encOut != null) {
            try { encOut.close(); } catch (Exception ignore) {}
        }
        if (zos != null) {
            try { zos.close(); } catch (Exception ignore) {}
        }
    }
}
