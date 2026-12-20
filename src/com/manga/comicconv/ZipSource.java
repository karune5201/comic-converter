package com.manga.comicconv;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * ZIP / CBZ 输入。
 * 重点处理中文条目名：很多老压缩包用 GBK 或 Shift_JIS 存名字且没打 UTF-8 标志位，
 * 这里会用三种编码各试一遍，挑乱码最少的那个。
 *
 * 加密支持：WinZip AES（method 99，AE-1/AE-2）和传统 ZipCrypto，见 WinZipAes。
 * 这里换成 Commons Compress 的 ZipFile，是因为 JDK 的 java.util.zip 读不了 method 99。
 */
public class ZipSource implements ComicSource {

    private final File file;
    /** 压缩包密码；null/空 = 没给 */
    private final String password;
    private ZipFile zf;
    private final List<String> names = new ArrayList<>();
    private boolean closed;

    public ZipSource(File file) {
        this(file, null);
    }

    public ZipSource(File file, String password) {
        this.file = file;
        this.password = password == null || password.isEmpty() ? null : password;
    }

    @Override
    public void open() throws Exception {
        String[] candidates = {
                "UTF-8",
                charsetName("GBK"),
                charsetName("Shift_JIS"),
                charsetName("Big5"),
        };

        String best = null;
        int bestScore = Integer.MAX_VALUE;
        List<String> bestNames = null;

        for (String enc : candidates) {
            if (enc == null) continue;
            ZipFile probe = null;
            try {
                probe = new ZipFile(file, enc);
                List<String> got = new ArrayList<>();
                Enumeration<ZipArchiveEntry> en = probe.getEntries();
                while (en.hasMoreElements()) {
                    ZipArchiveEntry e = en.nextElement();
                    if (e.isDirectory()) continue;
                    if (!ComicSource.isImageName(e.getName())) continue;
                    got.add(e.getName());
                }
                if (got.isEmpty()) continue;
                int score = Io.garbageScore(got);
                if (score < bestScore) {
                    bestScore = score;
                    best = enc;
                    bestNames = got;
                }
                if (score == 0) break;   // 完全干净，不用再试了
            } catch (Exception ignore) {
                // 这个编码打不开就换下一个
            } finally {
                if (probe != null) try { probe.close(); } catch (IOException ignore) {}
            }
        }

        if (best == null || bestNames == null || bestNames.isEmpty()) {
            throw new IOException("压缩包里没找到图：" + file.getName());
        }

        zf = new ZipFile(file, best);
        names.clear();
        names.addAll(bestNames);
        Collections.sort(names, ComicSource.NATURAL);
    }

    private static String charsetName(String name) {
        try {
            Charset.forName(name);
            return name;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public int pageCount() { return names.size(); }

    @Override
    public String pageName(int i) { return names.get(i); }

    @Override
    public byte[] readPage(int i) throws Exception {
        String name = names.get(i);
        ZipArchiveEntry e = zf.getEntry(name);
        if (e == null) throw new IOException("找不到这个文件：" + name);

        if (WinZipAes.isEncrypted(e)) {
            if (password == null) {
                throw new IOException("这个压缩包有密码，先在「压缩包密码」里填上：" + file.getName());
            }
            InputStream raw = zf.getRawInputStream(e);
            byte[] data;
            try {
                data = Io.readAll(raw, e.getCompressedSize());
            } finally {
                raw.close();
            }
            return WinZipAes.decodeEntry(e, data, password);
        }

        InputStream in = zf.getInputStream(e);
        try {
            return Io.readAll(in, e.getSize());
        } finally {
            in.close();
        }
    }

    @Override
    public String title() { return ComicSource.stripExt(file.getName()); }

    @Override
    public boolean lossless() { return true; }

    @Override
    public String lossyReason() { return null; }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (zf != null) try { zf.close(); } catch (IOException ignore) {}
    }
}
