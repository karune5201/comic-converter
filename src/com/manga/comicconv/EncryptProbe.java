package com.manga.comicconv;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.File;
import java.io.IOException;
import java.util.Enumeration;

/**
 * 转换前探测输入文件是不是要打开密码。
 * 只读文件头/目录，不真的解密内容，所以很快；发现需要密码时 UI 再弹框。
 */
public final class EncryptProbe {

    private EncryptProbe() {}

    /** true 表示需要用户输入密码才能转换（PDF / ZIP / 7z）。 */
    public static boolean needsPassword(File f) {
        if (f == null || !f.isFile()) return false;
        byte[] h = Io.head(f, 16);
        try {
            if (Io.isPdf(h)) return PdfSource.needsPassword(f);
            if (Io.isZip(h)) {
                String n = f.getName().toLowerCase();
                if (n.endsWith(".epub")) return false; // EPUB 用的 java.util.zip 不支持加密
                return zipNeedsPassword(f);
            }
            if (Io.is7z(h)) return sevenZNeedsPassword(f);
        } catch (Throwable ignore) {
        }
        // RAR 加密 junrar 解不了，交给转换时报明确错误，不弹无用的密码框
        return false;
    }

    private static boolean zipNeedsPassword(File f) {
        ZipFile zf = null;
        try {
            zf = new ZipFile(f, "UTF-8");
            Enumeration<ZipArchiveEntry> en = zf.getEntries();
            while (en.hasMoreElements()) {
                ZipArchiveEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                if ((e.getRawFlag() & 1) != 0) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (zf != null) try { zf.close(); } catch (IOException ignore) {}
        }
    }

    private static boolean sevenZNeedsPassword(File f) {
        SevenZFile z = null;
        try {
            z = new SevenZFile(f);
            SevenZArchiveEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                Iterable<? extends SevenZMethodConfiguration> ms = e.getContentMethods();
                if (ms != null) {
                    for (SevenZMethodConfiguration m : ms) {
                        if (m.getMethod() == SevenZMethod.AES256SHA256) return true;
                    }
                }
            }
            return false;
        } catch (org.apache.commons.compress.PasswordRequiredException e) {
            // 文件名加密（-mhe=on）在打开时就会抛这个
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (z != null) try { z.close(); } catch (IOException ignore) {}
        }
    }
}
