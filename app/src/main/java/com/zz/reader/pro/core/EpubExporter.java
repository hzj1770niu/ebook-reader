package com.zz.reader.pro.core;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 把已识别的一本 PDF 导出成 EPUB 3：每页一章，正文按识别出来的阅读顺序排，
 * 页上判定为插图的区块裁下来插到对应段落后面。
 */
public class EpubExporter {

    public interface Progress {
        /** 开始识别第 pageNo 页（从 1 数）；返回 true 表示用户取消 */
        boolean onStart(int pageNo, int total);

        /** 第 pageDone 页认完 */
        void onDone(int pageDone, int total);
    }

    public static class Result {
        public int pages;
        public int images;
        public int errors;
        public boolean cancelled;
        /** 这本 PDF 的总页数 */
        public int totalPages;
        /** 渲染失败、整页解析失败、因而没有写进 EPUB 的页码 */
        public final List<Integer> skipped = new ArrayList<>();
        /** 写进去了、但一个字也没识别出来的页码 */
        public final List<Integer> emptyPages = new ArrayList<>();
    }

    private static final String END = "。！？…?!";
    private static final String CLAUSE = "，、；：,;:";

    private static final String CSS =
            "body{font-family:serif;line-height:1.75;margin:1em;}"
            + ".pg{text-align:center;color:#888;font-size:0.82em;text-indent:0;margin:0 0 1em 0;}"
            + "h3{font-size:1.05em;margin:1.1em 0 0.5em;}"
            + "p{text-indent:2em;margin:0.35em 0;}"
            + ".pic{text-align:center;margin:1em 0;}"
            + "img{max-width:100%;}";

    public static Result export(Context ctx, OcrEngine ocr, File pdf, String title,
                                File wmDir, boolean fast, OutputStream out, Progress cb) throws Exception {
        return export(ctx, ocr, pdf, title, wmDir, fast, null, out, cb);
    }

    public static Result export(Context ctx, OcrEngine ocr, File pdf, String title,
                                File wmDir, boolean fast, File cacheDir, OutputStream out,
                                Progress cb) throws Exception {
        return export(ctx, ocr, pdf, title, wmDir, fast, cacheDir, true, out, cb);
    }

    /**
     * withImages 为 false 时只导出文字：不裁插图、不往页面里插图，
     * 页数、阅读顺序、段落切分与带插图的导出一致。
     */
    public static Result export(Context ctx, OcrEngine ocr, File pdf, String title,
                                File wmDir, boolean fast, File cacheDir, boolean withImages,
                                OutputStream out, Progress cb) throws Exception {
        Result res = new Result();
        int total = pageCount(ocr, pdf);
        if (total <= 0) throw new Exception("这本 PDF 没有页");
        res.totalPages = total;
        EpubPageCache cache = cacheDir == null ? null
                : new EpubPageCache(cacheDir, ocr.modelTag(fast), 1500);
        ZipOutputStream zos = new ZipOutputStream(out);
        List<String> images = new ArrayList<>();
        try {
            writeMimetype(zos);
            put(zos, "META-INF/container.xml",
                    "<?xml version=\"1.0\"?><container version=\"1.0\" "
                    + "xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\"><rootfiles>"
                    + "<rootfile full-path=\"OEBPS/content.opf\" "
                    + "media-type=\"application/oebps-package+xml\"/></rootfiles></container>");

            List<Integer> chapterPages = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                if (cb != null && cb.onStart(i + 1, total)) {
                    res.cancelled = true;
                    break;
                }
                Bitmap bmp = null;
                try {
                    EpubPageCache.Page pc = cache == null ? null : cache.load(i + 1);
                    boolean fresh = false;
                    if (pc == null) {
                        bmp = ocr.renderPage(pdf, i, 1500);
                        if (bmp == null) {
                            res.skipped.add(i + 1);
                            if (cb != null) cb.onDone(i + 1, total);
                            continue;
                        }
                        PageStruct ps = ocr.analyzePage(bmp, wmDir, i + 1, fast);
                        pc = new EpubPageCache.Page();
                        pc.ps = ps;
                        if (withImages) {
                            for (PageStruct.Rect r : ps.pics) {
                                byte[] jpg = cropJpeg(bmp, r, 1200);
                                if (jpg == null) continue;
                                pc.pics.add(r);
                                pc.jpgs.add(jpg);
                            }
                        }
                        fresh = true;
                    }
                    PageStruct ps = pc.ps;
                    StringBuilder body = new StringBuilder();
                    body.append("<p class=\"pg\">第 ").append(i + 1).append(" 页</p>");
                    List<Object[]> items = new ArrayList<>();   // {y, html}
                    for (Object[] o : paragraphs(ps)) items.add(o);
                    for (int k = 0; withImages && k < pc.pics.size(); k++) {
                        String nm = String.format(Locale.US, "p%03d_%d.jpg", i + 1, res.images);
                        putBytes(zos, "OEBPS/img/" + nm, pc.jpgs.get(k));
                        images.add(nm);
                        res.images++;
                        items.add(new Object[]{pc.pics.get(k).y0,
                                "<div class=\"pic\"><img src=\"../img/" + nm + "\" alt=\"插图\"/></div>"});
                    }
                    Collections.sort(items, new Comparator<Object[]>() {
                        @Override
                        public int compare(Object[] a, Object[] b) {
                            float ya = (Float) a[0], yb = (Float) b[0];
                            return ya < yb ? -1 : (ya == yb ? 0 : 1);
                        }
                    });
                    for (Object[] o : items) body.append((String) o[1]);

                    String name = String.format(Locale.US, "OEBPS/ch%03d.xhtml", i + 1);
                    put(zos, name, "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                            + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>"
                            + esc(title) + " 第" + (i + 1) + "页</title><style>" + CSS
                            + "</style></head><body>" + body + "</body></html>");
                    chapterPages.add(i + 1);
                    if (ps.lines.isEmpty()) res.emptyPages.add(i + 1);
                    if (fresh && withImages && cache != null) cache.save(i + 1, ps, pc.pics, pc.jpgs);
                    if (cb != null) cb.onDone(i + 1, total);
                } catch (Throwable e) {
                    // 单页出事不整本作废，记下来接着往下导
                    res.errors++;
                    if (cb != null) cb.onDone(i + 1, total);
                } finally {
                    if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                }
            }
            if (res.cancelled) {
                zos.finish();
                return res;
            }

            StringBuilder nav = new StringBuilder();
            nav.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
               .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" ")
               .append("xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>目录</title></head>")
               .append("<body><nav epub:type=\"toc\"><h1>目录</h1><ol>");
            for (int pg : chapterPages) {
                nav.append("<li><a href=\"ch").append(String.format(Locale.US, "%03d", pg))
                   .append(".xhtml\">第 ").append(pg).append(" 页</a></li>");
            }
            nav.append("</ol></nav></body></html>");
            put(zos, "OEBPS/nav.xhtml", nav.toString());

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();
            for (int pg : chapterPages) {
                String id = String.format(Locale.US, "%03d", pg);
                manifest.append("<item id=\"c").append(id).append("\" href=\"ch").append(id)
                        .append(".xhtml\" media-type=\"application/xhtml+xml\"/>");
                spine.append("<itemref idref=\"c").append(id).append("\"/>");
            }
            for (String nm : images) {
                manifest.append("<item id=\"i_").append(nm).append("\" href=\"img/").append(nm)
                        .append("\" media-type=\"image/jpeg\"/>");
            }
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            df.setTimeZone(TimeZone.getTimeZone("UTC"));
            String modified = df.format(new Date());
            put(zos, "OEBPS/content.opf", "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                    + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" "
                    + "unique-identifier=\"uid\"><metadata "
                    + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                    + "<dc:identifier id=\"uid\">zz-" + md5(pdf.getName()) + "</dc:identifier>"
                    + "<dc:title>" + esc(title) + "</dc:title><dc:language>zh</dc:language>"
                    + "<meta property=\"dcterms:modified\">" + modified + "</meta></metadata>"
                    + "<manifest><item id=\"nav\" href=\"nav.xhtml\" "
                    + "media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                    + manifest + "</manifest><spine>" + spine + "</spine></package>");
            zos.finish();
            res.pages = chapterPages.size();
            return res;
        } finally {
            try { zos.close(); } catch (Throwable ignore) {}
        }
    }

    // ---------------------------------------------------------------- 段落

    /** 按区块成段：一个区块里的行攒成一段，句号收尾且这行没写满才断开 */
    private static List<Object[]> paragraphs(PageStruct ps) {
        List<Object[]> out = new ArrayList<>();
        for (int bi = 0; bi < ps.blocks.size(); bi++) {
            PageStruct.Rect bk = ps.blocks.get(bi);
            List<PageStruct.Line> ls = new ArrayList<>();
            for (PageStruct.Line ln : ps.lines) if (ln.block == bi) ls.add(ln);
            if (ls.isEmpty()) continue;
            Collections.sort(ls, new Comparator<PageStruct.Line>() {
                @Override
                public int compare(PageStruct.Line a, PageStruct.Line b) {
                    if (a.y0 != b.y0) return a.y0 < b.y0 ? -1 : 1;
                    return a.x0 < b.x0 ? -1 : (a.x0 == b.x0 ? 0 : 1);
                }
            });
            float bw = Math.max(1f, bk.w());
            StringBuilder buf = new StringBuilder();
            float y0 = ls.get(0).y0;
            for (int i = 0; i < ls.size(); i++) {
                PageStruct.Line ln = ls.get(i);
                if (buf.length() == 0) y0 = ln.y0;
                buf.append(ln.text);
                boolean end = endsStrict(buf.toString());
                float lw = ln.x1 - ln.x0;
                if (end && (lw < bw * 0.86f || i == ls.size() - 1)) {
                    addPara(out, y0, buf.toString());
                    buf.setLength(0);
                }
            }
            if (buf.length() > 0) addPara(out, y0, buf.toString());
        }
        return out;
    }

    private static void addPara(List<Object[]> out, float y, String txt) {
        String t = txt.trim();
        if (t.isEmpty()) return;
        boolean head = t.length() <= 18 && !hasPunct(t);
        if (head) out.add(new Object[]{y, "<h3>" + esc(t) + "</h3>"});
        else out.add(new Object[]{y, "<p>" + esc(t) + "</p>"});
    }

    private static boolean endsStrict(String s) {
        if (s.isEmpty()) return false;
        char c = s.charAt(s.length() - 1);
        return "。！？…".indexOf(c) >= 0;
    }

    private static boolean hasPunct(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (CLAUSE.indexOf(s.charAt(i)) >= 0 || END.indexOf(s.charAt(i)) >= 0) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- 图

    private static byte[] cropJpeg(Bitmap src, PageStruct.Rect r, int maxW) {
        int x0 = Math.max(0, (int) r.x0 - 2);
        int y0 = Math.max(0, (int) r.y0 - 2);
        int x1 = Math.min(src.getWidth(), (int) r.x1 + 2);
        int y1 = Math.min(src.getHeight(), (int) r.y1 + 2);
        int w = x1 - x0, h = y1 - y0;
        if (w < 10 || h < 10) return null;
        Bitmap crop = null, scaled = null;
        try {
            crop = Bitmap.createBitmap(src, x0, y0, w, h);
            if (w > maxW) {
                int nw = maxW, nh = Math.max(1, (int) (h * (float) maxW / w));
                scaled = Bitmap.createScaledBitmap(crop, nw, nh, true);
            }
            Bitmap use = scaled != null ? scaled : crop;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            use.compress(Bitmap.CompressFormat.JPEG, 80, bo);
            return bo.toByteArray();
        } catch (Throwable e) {
            return null;
        } finally {
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (crop != null && !crop.isRecycled()) crop.recycle();
        }
    }

    // ---------------------------------------------------------------- zip

    private static void writeMimetype(ZipOutputStream zos) throws Exception {
        byte[] b = "application/epub+zip".getBytes("UTF-8");
        ZipEntry e = new ZipEntry("mimetype");
        e.setMethod(ZipEntry.STORED);
        e.setSize(b.length);
        e.setCompressedSize(b.length);
        CRC32 crc = new CRC32();
        crc.update(b);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(b);
        zos.closeEntry();
    }

    private static void put(ZipOutputStream zos, String path, String text) throws Exception {
        putBytes(zos, path, text.getBytes("UTF-8"));
    }

    private static void putBytes(ZipOutputStream zos, String path, byte[] data) throws Exception {
        ZipEntry e = new ZipEntry(path);
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') b.append("&amp;");
            else if (c == '<') b.append("&lt;");
            else if (c == '>') b.append("&gt;");
            else if (c == '"') b.append("&quot;");
            else b.append(c);
        }
        return b.toString();
    }

    private static String md5(String s) {
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("MD5");
            byte[] h = d.digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder();
            for (byte x : h) b.append(String.format(Locale.US, "%02x", x));
            return b.substring(0, 12);
        } catch (Throwable e) {
            return "zzreader";
        }
    }

    private static int pageCount(OcrEngine ocr, File pdf) {
        try {
            return ocr.pageCountOf(pdf);
        } catch (Throwable e) {
            return 0;
        }
    }
}
