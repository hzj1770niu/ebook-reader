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
        /** 直接复用云端整本解析结果的页数，这些页没有再做本地识别 */
        public int cloudPages;
        /** 导出成一章一章的时候，最后落成的章数 */
        public int chapters;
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

            // 按章节攒正文：翻到章节标题就从这里另起一章，目录按章名排，不再一页一个文件
            List<Chap> chaps = new ArrayList<>();
            Chap cur = newChap(chaps);
            for (int i = 0; i < total; i++) {
                if (cb != null && cb.onStart(i + 1, total)) {
                    res.cancelled = true;
                    break;
                }
                Bitmap bmp = null;
                try {
                    List<Object[]> items = new ArrayList<>();   // {y, html, 原文字}
                    // 云端整本解析已经认过的页：直接拿结果，跳过本地版面分析与识别
                    String ct = readCloudText(cacheDir, i + 1);
                    if (ct != null) {
                        if (ct.isEmpty()) {
                            // 云端判为整页图片：带插图时把整页画出来挂上，纯文字导出就留空页
                            if (withImages) {
                                bmp = ocr.renderPage(pdf, i, 1500);
                                byte[] jpg = bmp == null ? null : jpegBytes(bmp);
                                if (jpg != null) {
                                    String nm = String.format(Locale.US, "p%03d_%d.jpg", i + 1, res.images);
                                    putBytes(zos, "OEBPS/img/" + nm, jpg);
                                    images.add(nm);
                                    res.images++;
                                    items.add(new Object[]{0f,
                                            "<div class=\"pic\"><img src=\"img/" + nm
                                                    + "\" alt=\"整页图片\"/></div>", null});
                                }
                            }
                            res.emptyPages.add(i + 1);
                        } else {
                            float y = 0f;
                            for (String line : ct.split("\n")) {
                                String t2 = line.trim();
                                if (t2.isEmpty()) continue;
                                items.add(new Object[]{y, paraHtml(t2), t2});
                                y += 10f;
                            }
                        }
                        res.cloudPages++;
                    } else {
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
                        for (Object[] o : paragraphs(ps)) items.add(o);
                        for (int k = 0; withImages && k < pc.pics.size(); k++) {
                            String nm = String.format(Locale.US, "p%03d_%d.jpg", i + 1, res.images);
                            putBytes(zos, "OEBPS/img/" + nm, pc.jpgs.get(k));
                            images.add(nm);
                            res.images++;
                            items.add(new Object[]{pc.pics.get(k).y0,
                                    "<div class=\"pic\"><img src=\"img/" + nm + "\" alt=\"插图\"/></div>",
                                    null});
                        }
                        Collections.sort(items, new Comparator<Object[]>() {
                            @Override
                            public int compare(Object[] a, Object[] b) {
                                float ya = (Float) a[0], yb = (Float) b[0];
                                return ya < yb ? -1 : (ya == yb ? 0 : 1);
                            }
                        });
                        if (ps.lines.isEmpty()) res.emptyPages.add(i + 1);
                        if (fresh && withImages && cache != null) cache.save(i + 1, ps, pc.pics, pc.jpgs);
                    }

                    res.pages++;
                    // 本页从哪一条起算新章：第一条章节标题的位置；找不到就整页接在上一章后面
                    int splitAt = -1;
                    for (int k = 0; k < items.size(); k++) {
                        String raw = (String) items.get(k)[2];
                        if (raw != null && TextUtil.isChapterTitle(raw)) {
                            splitAt = k;
                            break;
                        }
                    }
                    if (splitAt != 0) cur.body.append(pageMark(i + 1));
                    for (int k = 0; k < items.size(); k++) {
                        if (k == splitAt) {
                            String raw = TextUtil.cleanTitle((String) items.get(k)[2]);
                            if (cur.body.length() == 0 && cur.title.isEmpty()) {
                                // 上一章还没落下任何字，标题就记在这一章上，不另起一个空章
                                cur.title = raw;
                                cur.startPage = i + 1;
                            } else {
                                cur = newChap(chaps);
                                cur.title = raw;
                                cur.startPage = i + 1;
                            }
                        }
                        cur.body.append((String) items.get(k)[1]);
                        if (k == splitAt && splitAt == 0) cur.body.append(pageMark(i + 1));
                    }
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

            // 不夹任何内容的章丢掉（第一页直接是章节标题时会留下一个空占位）
            List<Chap> real = new ArrayList<>();
            for (Chap c : chaps) if (c.body.length() > 0) real.add(c);
            if (real.isEmpty()) {
                Chap only = newChap(chaps);
                only.body.append("<p>（这本书没有识别出正文）</p>");
                real.add(only);
            }

            StringBuilder manifest = new StringBuilder();
            StringBuilder spine = new StringBuilder();

            // 封面直接拿原书第一页画一张，排在目录和正文最前
            if (withImages) {
                Bitmap cbmp = null;
                try {
                    cbmp = ocr.renderPage(pdf, 0, 1200);
                    byte[] cjpg = cbmp == null ? null : jpegBytes(cbmp);
                    if (cjpg != null) {
                        putBytes(zos, "OEBPS/img/cover.jpg", cjpg);
                        put(zos, "OEBPS/cover.xhtml",
                                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                                + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>封面</title>"
                                + "<style>body{margin:0;padding:0;text-align:center;}"
                                + "img{max-width:100%;max-height:100%;}</style></head>"
                                + "<body><img src=\"img/cover.jpg\" alt=\"封面\"/></body></html>");
                        manifest.append("<item id=\"cover-img\" href=\"img/cover.jpg\" "
                                + "media-type=\"image/jpeg\" properties=\"cover-image\"/>");
                        manifest.append("<item id=\"cover\" href=\"cover.xhtml\" "
                                + "media-type=\"application/xhtml+xml\"/>");
                        spine.append("<itemref idref=\"cover\"/>");
                    }
                } catch (Throwable ignore) {
                } finally {
                    if (cbmp != null && !cbmp.isRecycled()) cbmp.recycle();
                }
            }

            StringBuilder nav = new StringBuilder();
            nav.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
               .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" ")
               .append("xmlns:epub=\"http://www.idpf.org/2007/ops\"><head><title>目录</title></head>")
               .append("<body><nav epub:type=\"toc\"><h1>目录</h1><ol>");
            List<String> chapFiles = new ArrayList<>();
            List<String> chapNames = new ArrayList<>();
            for (int k = 0; k < real.size(); k++) {
                Chap c = real.get(k);
                String nm = String.format(Locale.US, "ch%03d.xhtml", k + 1);
                String id = String.format(Locale.US, "%03d", k + 1);
                String head = c.title.isEmpty()
                        ? (k == 0 ? "开篇" : "第 " + c.startPage + " 页起") : c.title;
                put(zos, "OEBPS/" + nm,
                        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>"
                        + esc(head) + "</title><style>" + CSS
                        + "</style></head><body>" + c.body + "</body></html>");
                chapFiles.add(nm);
                chapNames.add(head);
                manifest.append("<item id=\"c").append(id).append("\" href=\"").append(nm)
                        .append("\" media-type=\"application/xhtml+xml\"/>");
                spine.append("<itemref idref=\"c").append(id).append("\"/>");
                nav.append("<li><a href=\"").append(nm).append("\">")
                   .append(esc(head)).append("</a></li>");
            }
            nav.append("</ol></nav>");
            if (chapFiles.size() > 0) {
                nav.append("<nav epub:type=\"landmarks\" hidden=\"\"><ol>")
                   .append("<li><a epub:type=\"toc\" href=\"nav.xhtml\">目录</a></li>")
                   .append("<li><a epub:type=\"bodymatter\" href=\"").append(chapFiles.get(0))
                   .append("\">正文</a></li></ol></nav>");
            }
            nav.append("</body></html>");
            put(zos, "OEBPS/nav.xhtml", nav.toString());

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
                    + "<meta property=\"dcterms:modified\">" + modified + "</meta>"
                    + (spine.indexOf("idref=\"cover\"") >= 0
                        ? "<meta name=\"cover\" content=\"cover-img\"/>" : "")
                    + "</metadata>"
                    + "<manifest><item id=\"nav\" href=\"nav.xhtml\" "
                    + "media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                    + manifest + "</manifest><spine>" + spine + "</spine></package>");
            zos.finish();
            res.chapters = real.size();
            return res;
        } finally {
            try { zos.close(); } catch (Throwable ignore) {}
        }
    }

    /**
     * 读云端整本解析写下的正文：p数字.txt 存在就说明这一页云端认过。
     * 返回 null 表示没有云端结果（照旧本地识别）；返回空串表示整页图片。
     */
    private static String readCloudText(File ocrDir, int pageNo) {
        if (ocrDir == null) return null;
        File f = new File(ocrDir, "p" + pageNo + ".txt");
        if (!f.isFile() || f.length() == 0) return null;
        String t = null;
        try {
            t = CacheIO.read(f);
        } catch (Throwable e) {
            return null;
        }
        if (t == null) return null;
        String s = t.trim();
        if (s.isEmpty() || "[[PAGE_IMAGE]]".equals(s)
                || PdfBookParser.EMPTY_PAGE_MARK.equals(s)) return "";
        return t;
    }

    private static byte[] jpegBytes(Bitmap b) {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        try {
            b.compress(Bitmap.CompressFormat.JPEG, 85, bos);
            return bos.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 章节

    /** 一章攒着的正文；章名取自识别出的章节标题 */
    private static final class Chap {
        String title = "";
        int startPage = 1;
        final StringBuilder body = new StringBuilder();
    }

    private static Chap newChap(List<Chap> list) {
        Chap c = new Chap();
        list.add(c);
        return c;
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
        out.add(new Object[]{y, paraHtml(t), t});
    }

    /** 一行文字怎么摆：短行、不带标点的当小标题，其余成段 */
    private static String paraHtml(String txt) {
        String t = txt.trim();
        boolean head = t.length() <= 18 && !hasPunct(t);
        return head ? "<h3>" + esc(t) + "</h3>" : "<p>" + esc(t) + "</p>";
    }

    /** 一页的定位标记，保留页码方便对照原书 */
    private static String pageMark(int pageNo) {
        return "<p class=\"pg\">第 " + pageNo + " 页</p>";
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
