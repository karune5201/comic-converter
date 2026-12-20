package com.manga.comicconv;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/** 单张图片当成一本书（一页）。webp / jpg / png 等格式都走这里。 */
public class ImageFileSource implements ComicSource {

    private final File file;

    public ImageFileSource(File file) {
        this.file = file;
    }

    @Override
    public void open() throws Exception {
        if (!file.isFile() || file.length() == 0) {
            throw new java.io.IOException("图片文件读不到：" + file.getName());
        }
    }

    @Override
    public int pageCount() { return 1; }

    @Override
    public String pageName(int i) { return file.getName(); }

    @Override
    public byte[] readPage(int i) throws Exception {
        InputStream in = new FileInputStream(file);
        try {
            return Io.readAll(in, file.length());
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
    public void close() {}
}
