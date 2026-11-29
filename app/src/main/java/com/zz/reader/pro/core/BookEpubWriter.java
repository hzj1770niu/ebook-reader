package com.zz.reader.pro.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 直接拿“已经识别完的书”写 EPUB，不再重新渲染页面、不再跑一遍识别。
 *
 * 只在全书都识别完成时使用：这时书里每一页的文字、插图都已经在内存里，
 * 导出要做的事只是把它们按 EPUB 的结构拼起来。
 */
public class BookEpubWriter {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** 返回写出的章数；失败抛异常 */
    public static int write(Book book, OutputStream out, String title, boolean withImages) throws Exception {
        if (book == null || book.chapters == null || book.chapters.isEmpty()) {
            throw new IOException("这本书没有可导出的内容");
        }
        String bookTitle = title == null || title.trim().isEmpty()
                ? (book.title == null || book.title.trim().isEmpty() ? "电子书" : book.title.trim())
                : title.trim();

        // 先收集要写的章：跳过空章，跳过占位文字
        List<int[]> keep = new ArrayList<>();   // {chapterIndex, 是否有内容}
        List<String> names = new ArrayList<>();
        List<byte[]> images = new ArrayList<>();
        List<String> imageNames = new ArrayList<>();
        java.util.IdentityHashMap<Chapter.Item, String> imgOf = new java.util.IdentityHashMap<>();
        for (int ci = 0; ci < book.chapters.size(); ci++) {
            Chapter c = book.chapters.get(ci);
            if (c == null || c.pendingOcr) continue;
            int bodyChars = 0;
            for (Chapter.Item it : c.items) {
                if (it == null) continue;
                if (it.isImage) {
                    if (!withImages || it.imagePath == null) continue;
                    byte[] data = readAll(new File(it.imagePath));
                    if (data == null || data.length < 64) continue;
                    String imgNm = String.format(Locale.US, "p%04d_%d.jpg", ci + 1, images.size());
                    images.add(data);
                    imageNames.add(imgNm);
                    imgOf.put(it, imgNm);
                    bodyChars++;
                    continue;
                }
                String tx = it.text == null ? "" : it.text.trim();
                if (tx.isEmpty()) continue;
                if (tx.contains("（该页正在排队识别")) continue;
                if (tx.startsWith("（第 ") && tx.contains("页是整页图片")) continue;
                bodyChars += tx.length();
            }
            if (bodyChars == 0) continue;
            keep.add(new int[]{ci, 0});
            names.add(c.title == null ? "" : c.title.trim());
        }
        if (keep.isEmpty()) throw new IOException("这本书没有可导出的文字");


        ZipOutputStream zos = new ZipOutputStream(out, UTF8);
        try {
            // mimetype 必须第一个且不压缩
            ZipEntry me = new ZipEntry("mimetype");
            byte[] mt = "application/epub+zip".getBytes(UTF8);
            me.setMethod(ZipEntry.STORED);
            me.setSize(mt.length);
            CRC32 crc = new CRC32();
            crc.update(mt);
            me.setCrc(crc.getValue());
            zos.putNextEntry(me);
            zos.write(mt);
            zos.closeEntry();

            put(zos, "META-INF/container.xml",
                    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                            + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">\n"
                            + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" "
                            + "media-type=\"application/oebps-package+xml\"/></rootfiles></container>\n");

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            StringBuilder ncxPoints = new StringBuilder();
            List<String> files = new ArrayList<>();
            for (int i = 0; i < keep.size(); i++) {
                int ci = keep.get(i)[0];
                Chapter c = book.chapters.get(ci);
                String nm = "chap" + (i + 1) + ".xhtml";
                files.add(nm);
                StringBuilder body = new StringBuilder();
                String ct = c.title == null ? "" : c.title.trim();
                if (!ct.isEmpty() && !c.autoTitle) {
                    body.append("<h2>").append(esc(ct)).append("</h2>\n");
                }
                for (Chapter.Item it : c.items) {
                    if (it == null) continue;
                    if (it.isImage) {
                        String imgNm = imgOf.get(it);
                        if (imgNm == null) continue;
                        body.append("<div class=\"pic\"><img src=\"../img/").append(imgNm)
                                .append("\" alt=\"插图\"/></div>\n");
                        continue;
                    }
                    String tx = it.text == null ? "" : it.text.trim();
                    if (tx.isEmpty()) continue;
                    if (tx.contains("（该页正在排队识别")) continue;
                    if (tx.startsWith("（第 ") && tx.contains("页是整页图片")) continue;
                    for (String para : tx.split("\n")) {
                        String p = para.trim();
                        if (p.isEmpty()) continue;
                        body.append("<p>").append(esc(p)).append("</p>\n");
                    }
                }
                String xhtml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<!DOCTYPE html>\n"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head>"
                        + "<meta charset=\"UTF-8\"/><title>" + esc(bookTitle)
                        + "</title><style>p{margin:0 0 .6em 0;text-indent:2em;line-height:1.6}"
                        + "h2{font-size:1.1em;margin:1em 0 .5em}.pic{text-align:center}"
                        + "img{max-width:100%}</style></head><body>\n" + body + "</body></html>\n";
                put(zos, "OEBPS/" + nm, xhtml);
                manifest.append("<item id=\"c").append(i + 1).append("\" href=\"")
                        .append(nm).append("\" media-type=\"application/xhtml+xml\"/>\n");
                spine.append("<itemref idref=\"c").append(i + 1).append("\"/>\n");
                ncxPoints.append("<navPoint id=\"n").append(i + 1).append("\" playOrder=\"")
                        .append(i + 1).append("\"><navLabel><text>")
                        .append(esc(ct.isEmpty() ? ("第 " + (ci + 1) + " 页") : ct))
                        .append("</text></navLabel><content src=\"")
                        .append(nm).append("\"/></navPoint>\n");
            }

            for (int i = 0; i < imageNames.size(); i++) {
                ZipEntry e = new ZipEntry("OEBPS/img/" + imageNames.get(i));
                zos.putNextEntry(e);
                zos.write(images.get(i));
                zos.closeEntry();
                manifest.append("<item id=\"i").append(i + 1).append("\" href=\"img/")
                        .append(imageNames.get(i)).append("\" media-type=\"image/jpeg\"/>\n");
            }

            put(zos, "OEBPS/toc.ncx", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\">"
                    + "<head><meta name=\"dtb:uid\" content=\"zz-reader\"/></head>"
                    + "<docTitle><text>" + esc(bookTitle) + "</text></docTitle>"
                    + "<navMap>\n" + ncxPoints + "</navMap></ncx>\n");

            put(zos, "OEBPS/content.opf", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"bookid\" version=\"2.0\">"
                    + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                    + "<dc:title>" + esc(bookTitle) + "</dc:title>"
                    + "<dc:language>zh</dc:language><dc:identifier id=\"bookid\">zz-reader-"
                    + Math.abs(bookTitle.hashCode()) + "</dc:identifier></metadata>"
                    + "<manifest><item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>\n"
                    + manifest + "</manifest>"
                    + "<spine toc=\"ncx\">\n" + spine + "</spine></package>\n");
        } finally {
            zos.finish();
            zos.flush();
        }
        return keep.size();
    }

    private static String altOf(Chapter.Item it) {
        return it.alt == null ? "插图" : it.alt;
    }



    private static void put(ZipOutputStream zos, String name, String text) throws IOException {
        ZipEntry e = new ZipEntry(name);
        zos.putNextEntry(e);
        zos.write(text.getBytes(UTF8));
        zos.closeEntry();
    }

    private static byte[] readAll(File f) {
        if (f == null || !f.isFile()) return null;
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), Integer.MAX_VALUE)];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            if (off == buf.length) return buf;
            byte[] cut = new byte[off];
            System.arraycopy(buf, 0, cut, 0, off);
            return cut;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignore) {}
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                default:
                    if (c < 0x20 && c != '\n' && c != '\t') break;
                    sb.append(c);
            }
        }
        return sb.toString();
    }
}
