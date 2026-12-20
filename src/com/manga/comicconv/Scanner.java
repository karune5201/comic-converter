package com.manga.comicconv;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 扫目录，找出里面有哪些"书"（压缩包 / PDF / EPUB / 图片目录）。 */
public final class Scanner {

    /** 上一次 scan() 是否因为书太多（超过 5000 本）被截断 */
    public static volatile boolean truncated;

    /** 一本书 */
    public static class Item {
        public File file;
        /** 目录型（里面直接放图片） */
        public boolean isFolder;
        public String kind = "";
        public long size;
        /** UI 上是否勾选 */
        public boolean selected = true;

        public String name() {
            return file.getName();
        }

        public String sizeText() {
            if (isFolder) return "目录";
            double mb = size / 1024.0 / 1024.0;
            if (mb >= 1024) return String.format("%.1f GB", mb / 1024);
            if (mb >= 1) return String.format("%.0f MB", mb);
            return String.format("%.0f KB", size / 1024.0);
        }
    }

    private Scanner() {}

    /** 按扩展名判断能不能当输入 */
    public static String kindOf(File f) {
        String n = f.getName().toLowerCase();
        if (n.endsWith(".cbz") || n.endsWith(".zip")) return "CBZ/ZIP";
        if (n.endsWith(".cbr") || n.endsWith(".rar")) return "CBR/RAR";
        if (n.endsWith(".cb7") || n.endsWith(".7z")) return "CB7/7z";
        if (n.endsWith(".cbt") || n.endsWith(".tar") || n.endsWith(".tar.gz")
                || n.endsWith(".tgz") || n.endsWith(".tar.bz2") || n.endsWith(".tar.xz")) {
            return "CBT/TAR";
        }
        if (n.endsWith(".pdf")) return "PDF";
        if (n.endsWith(".epub")) return "EPUB";
        if (n.endsWith(".mobi") || n.endsWith(".azw3") || n.endsWith(".azw")
                || n.endsWith(".prc")) {
            return "MOBI/AZW3";
        }
        if (ComicSource.isImageName(f.getName())) return "图片";
        return null;
    }

    /**
     * 扫目录。
     * recursive 为 true 时递归子目录；子目录里直接放图片的会被当成一本书。
     */
    public static List<Item> scan(File dir, boolean recursive) {
        return scan(dir, recursive, null);
    }

    /**
     * 扫目录，exclude 里的目录整个跳过（一般是输出目录）。
     * 输出目录放在漫画目录里面时，不跳过就会把上一轮转出来的 PDF/CBZ 当成新书再扫一遍。
     */
    public static List<Item> scan(File dir, boolean recursive, File exclude) {
        truncated = false;
        // 输出目录就是扫描根目录时不能跳过：那样会把整棵目录树都排除掉，
        // 结果一本都扫不到。只有输出目录在扫描目录「里面」时才需要排除。
        if (exclude != null && samePath(dir, exclude)) exclude = null;
        List<Item> out = new ArrayList<>();
        // 输入也可以直接是一张图片文件
        if (dir != null && dir.isFile()) {
            String k = kindOf(dir);
            if (k != null) {
                Item it = new Item();
                it.file = dir;
                it.kind = k;
                it.size = dir.length();
                out.add(it);
            }
            return out;
        }
        scanInto(dir, recursive, out, 0, exclude);
        Collections.sort(out, new java.util.Comparator<Item>() {
            @Override public int compare(Item a, Item b) {
                return ComicSource.Comparator.natural(a.file.getPath(), b.file.getPath());
            }
        });
        return out;
    }

    private static void scanInto(File dir, boolean recursive, List<Item> out, int depth, File exclude) {
        if (dir == null || !dir.isDirectory() || depth > 12) return;
        if (out.size() > 5000) {
            truncated = true;
            return;
        }
        if (exclude != null && samePath(dir, exclude)) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;

        boolean hasLooseImages = false;
        for (File f : fs) {
            if (f.isFile() && ComicSource.isImageName(f.getName())) {
                hasLooseImages = true;
                break;
            }
        }
        if (hasLooseImages) {
            Item it = new Item();
            it.file = dir;
            it.isFolder = true;
            it.kind = "图片目录";
            out.add(it);
        }

        for (File f : fs) {
            if (f.isFile()) {
                String k = kindOf(f);
                // 这一层有散图时，目录本身已经作为一本「图片目录」加进来了，
                // 单张图片不再各算一本，免得同一批图被转两遍
                if (hasLooseImages && "图片".equals(k)) continue;
                if (k != null) {
                    Item it = new Item();
                    it.file = f;
                    it.kind = k;
                    it.size = f.length();
                    out.add(it);
                }
            } else if (f.isDirectory() && recursive) {
                scanInto(f, true, out, depth + 1, exclude);
            }
        }
    }

    /** 路径是不是同一个目录（比较规范化后的绝对路径） */
    private static boolean samePath(File a, File b) {
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (Throwable t) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    /** 按文件内容/扩展名建对应的输入实现 */
    public static ComicSource openSource(Item item, int pdfRasterDpi) {
        return openSource(item, pdfRasterDpi, null);
    }

    public static ComicSource openSource(Item item, int pdfRasterDpi, String pdfPassword) {
        return openSource(item, pdfRasterDpi, pdfPassword, null);
    }

    public static ComicSource openSource(Item item, int pdfRasterDpi, String pdfPassword,
                                         String zipPassword) {
        if (item.isFolder) return new FolderSource(item.file);
        File f = item.file;
        byte[] h = Io.head(f, 16);
        // 魔数优先：扩展名写错的文件也能认出来
        if (Io.isZip(h)) {
            String n = f.getName().toLowerCase();
            return n.endsWith(".epub") ? new EpubSource(f) : new ZipSource(f, zipPassword);
        }
        if (Io.isRar4(h) || Io.isRar5(h)) return new RarSource(f);
        if (Io.is7z(h)) return new SevenZSource(f, zipPassword);
        if (Io.isPdf(h)) return new PdfSource(f, pdfRasterDpi, pdfPassword);
        if (Io.isMobi(h)) return new MobiSource(f);
        if (Io.isGzip(h) || Io.isBzip2(h) || Io.isXz(h)) return new TarSource(f);
        // 单张图片：先按扩展名认，扩展名不对时再看图片魔数
        if (ComicSource.isImageName(f.getName()) || ImageInfo.parse(Io.head(f, 64)).type != ImageInfo.T_UNKNOWN) {
            return new ImageFileSource(f);
        }
        // 魔数认不出来，按扩展名猜
        String n = f.getName().toLowerCase();
        if (n.endsWith(".cbt") || n.endsWith(".tar")) return new TarSource(f);
        if (n.endsWith(".epub")) return new EpubSource(f);
        if (n.endsWith(".mobi") || n.endsWith(".azw3") || n.endsWith(".azw")
                || n.endsWith(".prc")) {
            return new MobiSource(f);
        }
        return new ZipSource(f, zipPassword);
    }
}
