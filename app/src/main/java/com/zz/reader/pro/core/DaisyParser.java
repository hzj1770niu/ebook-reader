package com.zz.reader.pro.core;

import com.zz.reader.pro.core.Book;
import com.zz.reader.pro.core.Chapter;
import com.zz.reader.pro.core.EncodingDetector;
import com.zz.reader.pro.core.HtmlParser;
import com.zz.reader.pro.core.ImageStore;
import com.zz.reader.pro.core.ParseException;
import com.zz.reader.pro.core.TxtParser;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * DAISY 盲用电子书：取其中的文字部分。
 * 2.02 版读 ncc.html（导航与正文常在同一文件）；3.0 版读其中的 xhtml/html 正文文件。
 * 只带音频、没有正文的 DAISY 会明确提示，不当作损坏文件。
 */
public class DaisyParser implements BookParser {

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        if (file == null || !file.exists()) throw new ParseException("文件不存在或无法读取");
        ZipFile zf = null;
        try {
            zf = new ZipFile(file);
            String ncc = null;
            java.util.List<String> pages = new java.util.ArrayList<>();
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                String low = name.toLowerCase();
                if (low.endsWith("ncc.html") || low.endsWith("ncc.htm")) {
                    if (ncc == null || name.length() < ncc.length()) ncc = name;
                } else if (low.endsWith(".html") || low.endsWith(".htm") || low.endsWith(".xhtml")) {
                    pages.add(name);
                }
            }
            java.util.Collections.sort(pages);

            if (ncc != null) {
                Book book = parseOne(zf, ncc, mediaDir, images, forcedEncoding);
                book.format = "DAISY";
                book.title = TextUtil.cleanTitle(TxtParser.stripExtension(file.getName()));
                return book;
            }
            if (!pages.isEmpty()) {
                Book book = null;
                for (String p : pages) {
                    try {
                        Book one = parseOne(zf, p, mediaDir, images, forcedEncoding);
                        if (book == null) {
                            book = one;
                        } else {
                            for (Chapter c : one.chapters) book.addChapter(c);
                        }
                    } catch (Throwable ignore) {
                    }
                }
                if (book != null) {
                    book.format = "DAISY";
                    book.title = TextUtil.cleanTitle(TxtParser.stripExtension(file.getName()));
                    return book;
                }
            }
            throw new ParseException("这套 DAISY 以音频为主，没有可供朗读的正文文本");
        } finally {
            if (zf != null) try { zf.close(); } catch (Throwable ignore) {}
        }
    }

    private Book parseOne(ZipFile zf, String entry, File mediaDir, ImageStore images,
                          String forcedEncoding) throws IOException, ParseException {
        ZipEntry e = zf.getEntry(entry);
        if (e == null) throw new ParseException("压缩包内缺少正文文件");
        byte[] data = EncodingDetector.readAll(zf.getInputStream(e));
        File dir = mediaDir == null ? new File(System.getProperty("java.io.tmpdir", ".")) : mediaDir;
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, "daisy_" + Integer.toHexString(entry.hashCode())
                + (entry.toLowerCase().endsWith(".xml") ? ".xml" : ".html"));
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
        }
        try {
            Book b = new HtmlParser().parse(tmp, forcedEncoding, images, mediaDir);
            if (b.chapters.isEmpty()) throw new ParseException("这一页没有文字");
            return b;
        } finally {
            tmp.delete();
        }
    }
}
