package com.zz.reader.pro.core;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * ODT（OpenDocument 文字文档）解析：与电脑端转换工坊一致地支持 .odt。
 * ODT 就是 zip 包，正文在 content.xml 里，段落是 text:p、标题是 text:h，
 * 空格用 text:s 表示、制表用 text:tab 表示，这里逐个还原成普通文字。
 * 章节切分沿用 TXT 那套规则，目录结构与 TXT 一致。
 */
public class OdtParser implements BookParser {

    private static final long MAX_SIZE = 60L * 1024 * 1024;

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        if (file == null || !file.exists()) throw new ParseException("文件不存在或无法读取");
        if (file.length() > MAX_SIZE) throw new ParseException("这个 ODT 文件太大，暂不支持");
        ZipFile zf;
        try {
            zf = new ZipFile(file);
        } catch (Exception e) {
            throw new ParseException("这个 ODT 打不开，可能文件已损坏", e);
        }
        byte[] content;
        try {
            java.util.zip.ZipEntry e = zf.getEntry("content.xml");
            if (e == null) throw new ParseException("这不是有效的 ODT 文档（找不到正文部分）");
            try (java.io.InputStream in = zf.getInputStream(e)) {
                content = EncodingDetector.readAll(in);
            }
        } finally {
            try {
                zf.close();
            } catch (IOException ignored) {
            }
        }

        List<String> paras = extract(content);
        if (paras.isEmpty()) throw new ParseException("这个 ODT 文档里没有可读文字");

        Book book = new Book();
        book.format = "ODT";
        book.encoding = "UTF-8";
        book.title = TxtParser.stripExtension(file.getName());
        book.author = "";
        TxtParser.buildChapters(book, paras);
        if (book.chapters.isEmpty()) {
            Chapter c = new Chapter("正文", true);
            for (String p : paras) c.addText(p);
            book.addChapter(c);
        }
        if (images != null && mediaDir != null) {
            book.coverPath = images.generateCover(book.title, book.author, mediaDir);
        }
        return book;
    }

    /** 只取正文段落：office:text 下的 text:p / text:h，其它表格与图形内部文字不当作正文 */
    private List<String> extract(byte[] xml) throws ParseException {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inPara = false;
        try {
            XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
            p.setInput(new ByteArrayInputStream(xml), "UTF-8");
            int ev = p.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (name == null) name = "";
                    int colon = name.indexOf(':');
                    String local = colon >= 0 ? name.substring(colon + 1) : name;
                    if (local.equals("p") || local.equals("h")) {
                        if (inPara) flush(out, cur);
                        inPara = true;
                    } else if (inPara && local.equals("s")) {
                        // text:s 的 c 属性是空格个数，缺省为一个
                        int n = 1;
                        String c = p.getAttributeValue(null, "c");
                        if (c != null) {
                            try {
                                n = Math.max(1, Integer.parseInt(c));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        for (int i = 0; i < n; i++) cur.append(' ');
                    } else if (inPara && local.equals("tab")) {
                        cur.append('\t');
                    } else if (inPara && (local.equals("br") || local.equals("line-break"))) {
                        cur.append('\n');
                    }
                } else if (ev == XmlPullParser.TEXT) {
                    if (inPara && p.getText() != null) cur.append(p.getText());
                } else if (ev == XmlPullParser.END_TAG) {
                    String name = p.getName();
                    if (name == null) name = "";
                    int colon = name.indexOf(':');
                    String local = colon >= 0 ? name.substring(colon + 1) : name;
                    if (inPara && (local.equals("p") || local.equals("h"))) {
                        flush(out, cur);
                        inPara = false;
                    }
                }
                ev = p.next();
            }
            if (inPara) flush(out, cur);
        } catch (Exception e) {
            throw new ParseException("这个 ODT 的正文没法解析，可能文件已损坏", e);
        }
        return out;
    }

    private void flush(List<String> out, StringBuilder cur) {
        String s = cur.toString().replace('\u00a0', ' ').trim();
        cur.setLength(0);
        if (!s.isEmpty()) out.add(s);
    }
}
