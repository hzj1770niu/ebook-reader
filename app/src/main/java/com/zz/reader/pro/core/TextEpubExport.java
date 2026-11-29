package com.zz.reader.pro.core;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 纯文本 EPUB：只把章节与正文按原有顺序写出去，不放插图。
 * 适合已经解析好的书（EPUB、MOBI、AZW、FB2、HTML、MHT、DAISY、RTF、DOCX 等），
 * 数秒内完成，不需要重新识别页面。
 */
public class TextEpubExport {

    public static int write(Book book, OutputStream out, String title, String author)
            throws IOException {
        String t = title == null ? "" : title.trim();
        String a = author == null ? "" : author.trim();
        ZipOutputStream zos = new ZipOutputStream(out);
        List<String> files = new ArrayList<>();
        int paras = 0;
        try {
            writeMimetype(zos);
            put(zos, "META-INF/container.xml",
                    "<?xml version=\"1.0\"?><container version=\"1.0\" "
                    + "xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\"><rootfiles>"
                    + "<rootfile full-path=\"OEBPS/content.opf\" "
                    + "media-type=\"application/oebps-package+xml\"/></rootfiles></container>");

            for (Chapter c : book.chapters) {
                if (c == null) continue;
                StringBuilder body = new StringBuilder();
                if (!c.autoTitle && c.title != null && !c.title.trim().isEmpty()) {
                    body.append("<h2>").append(esc(c.title.trim())).append("</h2>");
                }
                for (Chapter.Item it : c.items) {
                    if (it == null || it.isImage) continue;
                    String tx = it.text == null ? "" : it.text.trim();
                    if (tx.isEmpty()) continue;
                    body.append("<p>").append(esc(tx)).append("</p>");
                    paras++;
                }
                if (body.length() == 0) continue;
                String name = String.format(Locale.US, "OEBPS/ch%03d.xhtml", files.size() + 1);
                files.add(name);
                put(zos, name, "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>"
                        + esc(t.isEmpty() ? "正文" : t) + "</title><style>" + CSS
                        + "</style></head><body>" + body + "</body></html>");
            }
            if (files.isEmpty()) throw new IOException("这本书没有可导出的文字");

            StringBuilder nav = new StringBuilder();
            nav.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
               .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" ")
               .append("xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>目录</title></head>")
               .append("<body><nav epub:type=\"toc\"><h1>目录</h1><ol>");
            for (int i = 0; i < files.size(); i++) {
                nav.append("<li><a href=\"ch").append(String.format(Locale.US, "%03d", i + 1))
                   .append(".xhtml\">").append(esc(chapterTitle(book, i, i + 1)))
                   .append("</a></li>");
            }
            nav.append("</ol></nav></body></html>");
            put(zos, "OEBPS/nav.xhtml", nav.toString());

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            for (int i = 0; i < files.size(); i++) {
                String id = String.format(Locale.US, "%03d", i + 1);
                manifest.append("<item id=\"c").append(id).append("\" href=\"ch").append(id)
                        .append(".xhtml\" media-type=\"application/xhtml+xml\"/>");
                spine.append("<itemref idref=\"c").append(id).append("\"/>");
            }
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            df.setTimeZone(TimeZone.getTimeZone("UTC"));
            StringBuilder meta = new StringBuilder();
            meta.append("<dc:title>").append(esc(t.isEmpty() ? "未命名" : t)).append("</dc:title>")
                .append("<dc:language>zh</dc:language>");
            if (!a.isEmpty()) meta.append("<dc:creator>").append(esc(a)).append("</dc:creator>");
            put(zos, "OEBPS/content.opf", "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" "
                    + "unique-identifier=\"uid\"><metadata "
                    + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                    + "<dc:identifier id=\"uid\">zz-text-"
                    + Integer.toHexString((t + files.size()).hashCode()) + "</dc:identifier>"
                    + meta
                    + "<meta property=\"dcterms:modified\">" + df.format(new Date())
                    + "</meta></metadata>"
                    + "<manifest><item id=\"nav\" href=\"nav.xhtml\" "
                    + "media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                    + manifest + "</manifest><spine>" + spine + "</spine></package>");
            zos.finish();
            return paras;
        } finally {
            try { zos.close(); } catch (Throwable ignore) {}
        }
    }

    private static String chapterTitle(Book book, int index, int fallbackNo) {
        int k = -1;
        for (Chapter c : book.chapters) {
            if (c == null) continue;
            boolean has = false;
            for (Chapter.Item it : c.items) {
                if (it != null && !it.isImage && it.text != null && !it.text.trim().isEmpty()) {
                    has = true;
                    break;
                }
            }
            if (!has) continue;
            k++;
            if (k == index) {
                if (!c.autoTitle && c.title != null && !c.title.trim().isEmpty()) {
                    return c.title.trim();
                }
                break;
            }
        }
        return "第 " + fallbackNo + " 节";
    }

    private static final String CSS =
            "body{font-family:serif;line-height:1.75;margin:1em;}"
            + "h2{font-size:1.15em;margin:1.2em 0 0.6em;}"
            + "p{text-indent:2em;margin:0.35em 0;}";

    private static void writeMimetype(ZipOutputStream zos) throws IOException {
        byte[] m = "application/epub+zip".getBytes("UTF-8");
        ZipEntry e = new ZipEntry("mimetype");
        e.setMethod(ZipEntry.STORED);
        e.setSize(m.length);
        CRC32 crc = new CRC32();
        crc.update(m, 0, m.length);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(m);
        zos.closeEntry();
    }

    private static void put(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes("UTF-8"));
        zos.closeEntry();
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }
}
