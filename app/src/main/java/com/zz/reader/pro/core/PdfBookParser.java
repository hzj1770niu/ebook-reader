package com.zz.reader.pro.core;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.cos.COSNumber;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.graphics.PDXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;

import com.zz.reader.pro.Prefs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * PDF：立刻交书，识别绝不占着打开流程。
 * 文字层好用的页直接用文字层，一页一章；扫描页、文字层坏掉的页先放一句占位文字，
 * 由阅读界面在书打开之后一页一页在后台识别，识别完就地替换进正文。
 * 每页按横坐标判断栏，两栏三栏按"左栏读完再读右栏"输出。
 */
public class PdfBookParser implements BookParser {

    /** 一页文字少于这个字数，就当没有文字层 */
    /** 文字层少于这么多字，基本等于这页没有可读文字（整页图、水印） */
    private static final int MIN_TEXT_LAYER_CHARS = 12;
    /** 文字层里认不出的字符占到这么多，这一页就改用识别结果 */
    private static final float BROKEN_RATIO = 0.08f;
    /** 缓存文件里写这个，表示"这页是整页图片"，不是正文 */
    private static final String PAGE_IMAGE_MARK = "[[PAGE_IMAGE]]";
    /** 认过、确实没字的页：留个标记，免得每次打开都被当成待认再跑一遍 */
    public static final String EMPTY_PAGE_MARK = "[[EMPTY_PAGE]]";
    /** 打开时同步读出来的页数：先让界面立刻有字，剩下的后台继续读 */
    public static final int FAST_PAGES = 3;
    /** 后台补读一次的页数 */
    private static final int FILL_BATCH = 16;
    /** 还没轮到读取的页占位句 */
    private static final String FILL_PLACEHOLDER = "（该页正在读取，稍后自动显示）";

    interface Progress {
        void onProgress(String message);
    }

    private static Progress progress;

    public static void setProgress(Progress p) {
        progress = p;
    }

    /** 一行文字：属于第几页、起点坐标、宽度、行高、内容 */
    static class Line {
        int page;
        float x;
        float y;
        float width;
        float h;
        boolean wide;
        String text;
    }

    /** 单个字的位置，PDF 里每个字都有 */
    static class Glyph {
        int page;
        float x;
        float y;
        float w;
        float h;
        String ch;
    }

    /**
     * 逐字收集。以前用 PDFTextStripper 的行回调，它给的是内容流顺序的"行"：
     * 同一视觉行被不同字体、字距切成几段就成了几行，两栏会交织，页眉混进正文。
     * 现在只拿每个字的坐标，行、栏都自己算。
     */
    static class GlyphStripper extends PDFTextStripper {
        final List<Glyph> glyphs = new ArrayList<>();
        final List<Line> lines = new ArrayList<>();
        private final java.util.HashMap<Object, Integer> pageIndex = new java.util.HashMap<>();
        private final java.util.HashMap<Integer, Float> pageHeight = new java.util.HashMap<>();
        private PDPage lastPage;
        private int curPage = 1;

        GlyphStripper(PDDocument doc) throws IOException {
            super();
            setSortByPosition(true);
            for (int i = 0; i < doc.getNumberOfPages(); i++) {
                PDPage p = doc.getPage(i);
                if (p != null) pageIndex.put(p.getCOSObject(), i + 1);
            }
        }

        @Override
        protected void processTextPosition(TextPosition t) {
            try {
                PDPage p = getCurrentPage();
                if (p != null && p != lastPage) {
                    // 换页先把上一页收尾聚成行，页面大、字多的书不会越攒越多
                    flushPage();
                    lastPage = p;
                    Integer idx = pageIndex.get(p.getCOSObject());
                    if (idx != null) curPage = idx;
                    try {
                        pageHeight.put(curPage, p.getMediaBox().getHeight());
                    } catch (Throwable ignore) {
                    }
                }
                String u = t.getUnicode();
                if (u == null || u.isEmpty()) return;
                char c0 = u.charAt(0);
                if (c0 < 0x20 && c0 != '\t') return;
                Glyph g = new Glyph();
                g.page = curPage;
                g.x = t.getXDirAdj();
                g.y = t.getYDirAdj();
                g.w = Math.max(0.1f, t.getWidthDirAdj());
                g.h = t.getHeightDir() > 0.5f ? t.getHeightDir() : Math.max(1f, t.getFontSizeInPt());
                g.ch = u;
                glyphs.add(g);
            } catch (Throwable ignore) {
            }
        }

        /** 把已收集的字聚成这一页的行，然后清掉 */
        void flushPage() {
            if (glyphs.isEmpty()) return;
            lines.addAll(buildLines(glyphs, curPage));
            glyphs.clear();
        }

        float height(int page) {
            Float h = pageHeight.get(page);
            return h == null ? 0f : h;
        }
    }

    /** 把一页的逐字坐标聚成视觉行：同一基线上的字归一行，行内按横坐标排 */
    static List<Line> buildLines(List<Glyph> glyphs, int page) {
        List<Line> out = new ArrayList<>();
        if (glyphs == null || glyphs.isEmpty()) return out;
        Collections.sort(glyphs, new Comparator<Glyph>() {
            @Override
            public int compare(Glyph a, Glyph b) {
                if (Math.abs(a.y - b.y) > 0.5f) return a.y < b.y ? -1 : 1;
                return a.x < b.x ? -1 : (a.x == b.x ? 0 : 1);
            }
        });
        List<Glyph> row = new ArrayList<>();
        float rowY = 0, rowH = 0, rowMin = 0, rowMax = 0;
        for (Glyph g : glyphs) {
            if (row.isEmpty()) {
                row.add(g);
                rowY = g.y;
                rowH = g.h;
                rowMin = g.x;
                rowMax = g.x + g.w;
                continue;
            }
            // 基线差小于半个字高才算同一行；同时横向不能断得太远，
            // 两栏的文字常常基线一样，只按高度聚就把左右栏并成一行了
            float tol = Math.max(2.5f, Math.min(rowH, g.h) * 0.55f);
            float gapTol = Math.max(6f, rowH * 1.8f);
            boolean sameRow = Math.abs(g.y - rowY) <= tol
                    && g.x >= rowMin - gapTol
                    && g.x <= rowMax + gapTol;
            if (sameRow) {
                row.add(g);
                rowY = (rowY * (row.size() - 1) + g.y) / row.size();
                if (g.h > rowH) rowH = g.h;
                if (g.x < rowMin) rowMin = g.x;
                if (g.x + g.w > rowMax) rowMax = g.x + g.w;
            } else {
                out.add(toLine(page, row));
                row = new ArrayList<>();
                row.add(g);
                rowY = g.y;
                rowH = g.h;
                rowMin = g.x;
                rowMax = g.x + g.w;
            }
        }
        if (!row.isEmpty()) out.add(toLine(page, row));
        return out;
    }

    /** 一行里的字按横坐标拼起来，字与字之间空得明显才补空格（英文词间） */
    private static Line toLine(int page, List<Glyph> row) {
        Collections.sort(row, new Comparator<Glyph>() {
            @Override
            public int compare(Glyph a, Glyph b) {
                return a.x < b.x ? -1 : (a.x == b.x ? 0 : 1);
            }
        });
        StringBuilder sb = new StringBuilder();
        float prevEnd = 0;
        boolean first = true;
        float x0 = 0, x1 = 0;
        float hMax = 0;
        for (Glyph g : row) {
            if (first) {
                x0 = g.x;
                first = false;
            } else {
                float gap = g.x - prevEnd;
                // 只有两边都是西文字符才用空格补；中文本来就不空格
                if (gap > Math.max(1.2f, g.h * 0.16f) && sb.length() > 0
                        && isLatin(sb.charAt(sb.length() - 1)) && isLatin(g.ch.charAt(0))
                        && !(Character.isDigit(sb.charAt(sb.length() - 1)) && Character.isDigit(g.ch.charAt(0)))) {
                    sb.append(' ');
                }
            }
            sb.append(g.ch);
            prevEnd = Math.max(prevEnd, g.x + g.w);
            x1 = prevEnd;
            if (g.h > hMax) hMax = g.h;
        }
        Line ln = new Line();
        ln.page = page;
        ln.x = x0;
        ln.y = row.get(0).y;
        ln.width = Math.max(1f, x1 - x0);
        ln.h = hMax > 0.5f ? hMax : 10f;
        ln.text = sb.toString().trim();
        return ln;
    }

    private static boolean isLatin(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '/';
    }

    /**
     * 识别结果的文件名以前有两种：解析这边按"页号从零开始"存 p0.txt 当第一页，
     * 识别那边按"页号从一开始"存 p1.txt 当第一页。两边差一个，结果每次打开书都读不到
     * 上次识别的东西，全部页重识别一遍。现在统一成从一开始，旧文件在打开时改名对齐。
     */
    private static void migrateOcrNames(File ocrDir) {
        if (ocrDir == null || !ocrDir.isDirectory()) return;
        File zero = new File(ocrDir, "p0.txt");
        File one = new File(ocrDir, "p1.txt");
        // 只有确定是旧格式才动：p0 存在、p1 不存在。混在一起的不动，宁可让它重识别
        if (!zero.isFile() || zero.length() <= 0 || one.isFile()) return;
        File[] fs = ocrDir.listFiles();
        if (fs == null) return;
        int[] idx = new int[fs.length];
        int n = 0;
        for (File f : fs) {
            int v = pageOf(f.getName());
            if (v >= 0) idx[n++] = v;
        }
        java.util.Arrays.sort(idx, 0, n);
        // 从大往小改，避免改一个盖掉另一个
        for (int k = n - 1; k >= 0; k--) {
            File src = new File(ocrDir, "p" + idx[k] + ".txt");
            File dst = new File(ocrDir, "p" + (idx[k] + 1) + ".txt");
            try {
                if (src.isFile()) {
                    if (!src.renameTo(dst)) {
                        // 同分区改名失败很少见，直接删掉这个旧的，让它重识别
                        src.delete();
                    }
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private static int pageOf(String name) {
        if (name == null || !name.startsWith("p") || !name.endsWith(".txt")) return -1;
        try {
            return Integer.parseInt(name.substring(1, name.length() - 4));
        } catch (Throwable e) {
            return -1;
        }
    }

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        return parse(file, forcedEncoding, images, mediaDir, -1);
    }

    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir, int resumePage)
            throws IOException, ParseException {
        PDFBoxResourceLoader.init(AppCtx.get());
        PDDocument doc = null;
        try {
            doc = PDDocument.load(file);
            int pageCount = doc.getNumberOfPages();
            if (pageCount <= 0) throw new ParseException("这个 PDF 没有页面");

            boolean proof = false;
            try {
                proof = new Prefs(AppCtx.get()).proofOcr();
            } catch (Throwable ignore) {
            }

            Book book = new Book();
            book.format = "PDF";
            book.sourcePath = file.getAbsolutePath();
            book.title = pdfTitle(doc, file);
            book.pdfPath = file.getAbsolutePath();
            book.pdfPageCount = pageCount;
            book.mediaDir = mediaDir;

            // 1) 打开只同步读开头几页，整本一次读完是"打开卡很久才出字"的根源。
            //    剩下的页交给后台一页页补读，读到哪页，那一页就有正文。
            int fast = Math.min(pageCount, FAST_PAGES);
            // 回位页附近也同步读出来：只读开头几页时，回位的那页只有占位句，
            // 打开便落在“正在读取”的页上，看着就像位置丢了。
            int rFrom = -1, rTo = -1;
            if (resumePage >= fast && resumePage < pageCount) {
                rFrom = Math.max(fast + 1, resumePage);      // 1 起
                rTo = Math.min(pageCount, resumePage + 2);    // 含回位页后一页
            }
            List<Line> allLines = collectLinesRange(doc, 1, fast);
            java.util.HashMap<Integer, Float> heights = pageHeightsRange(doc, 1, fast);
            List<Line> resumeLines = null;
            java.util.HashMap<Integer, Float> resumeHeights = null;
            if (rFrom > 0) {
                resumeLines = collectLinesRange(doc, rFrom, rTo);
                resumeHeights = pageHeightsRange(doc, rFrom, rTo);
            }

            // 1.5) 开头几页判一次：老排版软件（PageMaker 之类）导出的 PDF，字体没带 Unicode 映射，
            // 中文那部分是对的，英文和数字全变成 ’()、0+9<7 这种符号串。
            // 这种书不能信文字层，整本按扫描件走识别，否则读出来是一串乱符号。
            boolean fontBroken = fontEncodingBroken(allLines);

            // 2) 书签目录
            List<int[]> chapterPages = new ArrayList<>();
            List<String> chapterTitles = new ArrayList<>();
            readOutline(doc, chapterPages, chapterTitles);
            book.pdfOutlinePages.addAll(chapterPages);
            book.pdfOutlineTitles.addAll(chapterTitles);

            // 3) 逐页定内容：能直接用文字层的先用，其余先放占位，识别交给打开之后做
            File ocrDir = new File(mediaDir, "ocr");
            if (!ocrDir.exists()) ocrDir.mkdirs();
            migrateOcrNames(ocrDir);
            book.ocrDir = ocrDir;

            int pending = 0;
            for (int i = 0; i < pageCount; i++) {
                boolean inFast = i < fast;
                boolean inResume = rFrom > 0 && (i + 1) >= rFrom && (i + 1) <= rTo;
                if (inFast || inResume) {
                    String ot = outlineTitle(i, chapterPages, chapterTitles);
                    List<Line> lines = inFast
                            ? pageLinesOf(allLines, i + 1)
                            : pageLinesOf(resumeLines, i + 1);
                    Float hh = inFast
                            ? heights.get(i + 1)
                            : (resumeHeights == null ? null : resumeHeights.get(i + 1));
                    Chapter c = makePage(doc, i, ot == null ? book.title : ot, ot == null,
                            lines, hh == null ? 0f : hh,
                            images, mediaDir, ocrDir, proof, fontBroken);
                    book.pdfPages.put(i + 1, c);
                    book.addChapter(c);
                    if (c.pendingOcr) pending++;
                    continue;
                }
                String ot = outlineTitle(i, chapterPages, chapterTitles);
                Chapter c = new Chapter(ot == null ? book.title : ot, ot == null);
                c.pendingFill = true;
                c.addText(FILL_PLACEHOLDER);
                book.pdfPages.put(i + 1, c);
                book.addChapter(c);
            }
            book.pdfFillFrom = fast < pageCount ? fast + 1 : 0;
            book.needsOcr = pending > 0;

            // 4) 封面不在这里画：画一张要开一次渲染器，首屏会被它拖慢，交给后台补读时再画
            book.sourceSize = file.length();
            return book;
        } catch (ParseException e) {
            throw e;
        } catch (Throwable e) {
            throw new ParseException("PDF 解析失败：" + (e.getMessage() == null ? "文件可能已损坏" : e.getMessage()));
        } finally {
            if (doc != null) try { doc.close(); } catch (IOException ignore) {}
        }
    }

    // ---------------- 页内排版 ----------------

    /**
     * 这一页的文字层能不能用。
     * 以前只要字数少于 25 就当扫描页丢掉——图文混排的页（一段文字配一张大图）
     * 就这么被整页扔给识别，识别再漏几句，就成了漏字。
     * 现在只按"几乎没有文字"和"乱码比例"判断。
     */
    /**
     * 全书统计一次：符号串（连续两个以上 ASCII 标点，如 ’()、!""!#）和英文词（连续两个以上字母）的数量。
     * 字体编码坏的书，符号串会比英文词多得多；正常的中文书符号串个位数，正常英文书英文词是符号串的几倍。
     */
    private static boolean fontEncodingBroken(List<Line> lines) {
        int punct = 0, words = 0;
        int run = 0, wrun = 0;
        for (Line l : lines) {
            if (l == null || l.text == null) continue;
            String t = l.text;
            for (int i = 0; i < t.length(); i++) {
                char ch = t.charAt(i);
                if (ch < 0x80 && !Character.isLetterOrDigit(ch) && ch != ' ' && ch != '\t') {
                    run++;
                } else {
                    if (run >= 2) punct++;
                    run = 0;
                }
                if (ch < 0x80 && Character.isLetter(ch)) {
                    wrun++;
                } else {
                    if (wrun >= 2) words++;
                    wrun = 0;
                }
            }
            if (run >= 2) punct++;
            run = 0;
            if (wrun >= 2) words++;
            wrun = 0;
        }
        return punct >= 40 && punct > words * 2;
    }

    private static boolean looksBroken(String text, boolean hasFullPageImage) {
        if (text == null) return true;
        String t = text.trim();
        if (t.isEmpty()) return true;
        // 字体缺映射表时，PDF 库会直接把 CID 编号写成人能看的占位
        if (t.contains("(cid:")) return true;
        int rough = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '\n' || ch == ' ' || ch == '\t') continue;
            rough++;
        }
        if (rough < MIN_TEXT_LAYER_CHARS) return true;
        // 整页图 + 少量字，多半是扫描件上压了一行假文字；但字够多就是真正文，别丢
        if (hasFullPageImage && rough < 40) return true;
        // 大片空白、只有零星几个字，说明这一层没真文字
        if (t.length() > 40 && rough / (float) t.length() < 0.30f) return true;
        int bad = 0, total = 0;
        java.util.HashMap<Character, Integer> freq = new java.util.HashMap<>();
        char maxCh = 0;
        int maxCount = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == ' ' || ch == '\t' || ch == '\r') continue;
            total++;
            if (ch >= 0xE000 && ch <= 0xF8FF) bad++;
            else if (ch == '\uFFFD') bad++;
            else if (ch < 0x20) bad++;
            Integer c = freq.get(ch);
            int now = c == null ? 1 : c + 1;
            freq.put(ch, now);
            if (now > maxCount) {
                maxCount = now;
                maxCh = ch;
            }
        }
        if (total > 0 && (bad / (float) total) > BROKEN_RATIO) return true;
        // CID 全映射到同一个符号时，整页就剩一个字符反复出现
        if (total >= 20 && maxCount / (float) total > 0.35f) return true;
        return false;
    }


    /** 只读 from..to 这几页的逐字坐标；打开时先读开头，后台补读后面的页都用它 */
    private static List<Line> collectLinesRange(PDDocument doc, int fromPage, int toPage) {
        List<Line> all = new ArrayList<>();
        if (fromPage < 1) fromPage = 1;
        if (toPage < fromPage) return all;
        int from = fromPage;
        int guard = 0;
        int span = toPage - fromPage + 1;
        while (from <= toPage && guard++ <= span + 2) {
            GlyphStripper gs;
            try {
                gs = new GlyphStripper(doc);
            } catch (Throwable e) {
                break;
            }
            gs.setStartPage(from);
            gs.setEndPage(toPage);
            try {
                gs.getText(doc);
            } catch (Throwable ignore) {
            }
            gs.flushPage();
            List<Line> got = gs.lines;
            int maxPg = from - 1;
            for (Line l : got) {
                if (l.page < from) continue;
                all.add(l);
                if (l.page > maxPg) maxPg = l.page;
            }
            if (maxPg >= toPage) break;
            from = Math.max(from + 1, maxPg + 1);
        }
        try {
            dropHeadersAndFooters(all, pageHeightsRange(doc, fromPage, toPage), span);
        } catch (Throwable ignore) {
        }
        return all;
    }


    private static java.util.HashMap<Integer, Float> pageHeightsRange(PDDocument doc, int fromPage, int toPage) {
        java.util.HashMap<Integer, Float> m = new java.util.HashMap<>();
        int last = Math.min(doc.getNumberOfPages(), toPage);
        for (int i = Math.max(1, fromPage) - 1; i < last; i++) {
            try {
                PDPage p = doc.getPage(i);
                // 坐标是按裁切框算的，页高也跟着用裁切框，页眉判断才准
                float h;
                try {
                    h = p.getCropBox().getHeight();
                } catch (Throwable e) {
                    h = p.getMediaBox().getHeight();
                }
                m.put(i + 1, h);
            } catch (Throwable ignore) {
            }
        }
        return m;
    }

    /**
     * 页眉页脚：多数页面都重复、位置贴页顶或页底、又是短句的，才当页眉页脚丢掉。
     * 章节标题只在自己那一页出现，不会被误删；书眉、页码每页都有，会被清掉。
     */
    private static void dropHeadersAndFooters(List<Line> lines, java.util.HashMap<Integer, Float> heights, int pageCount) {
        if (lines.size() < 30) return;
        int need = Math.max(3, (int) (pageCount * 0.5f));
        java.util.HashMap<String, java.util.HashSet<Integer>> pages = new java.util.HashMap<>();
        for (Line l : lines) {
            Float ph = heights.get(l.page);
            if (ph == null || ph <= 0) continue;
            if (l.y > ph * 0.12f && l.y < ph * 0.88f) continue;
            String key = normLabel(l.text);
            if (key.isEmpty() || key.length() > 24) continue;
            java.util.HashSet<Integer> s = pages.get(key);
            if (s == null) {
                s = new java.util.HashSet<>();
                pages.put(key, s);
            }
            s.add(l.page);
        }
        java.util.HashSet<String> kill = new java.util.HashSet<>();
        for (java.util.Map.Entry<String, java.util.HashSet<Integer>> e : pages.entrySet()) {
            if (e.getValue().size() >= need) kill.add(e.getKey());
        }
        if (kill.isEmpty()) return;
        List<Line> keep = new ArrayList<>();
        for (Line l : lines) {
            if (!kill.contains(normLabel(l.text))) keep.add(l);
        }
        lines.clear();
        lines.addAll(keep);
    }

    /** 去掉数字和空白后的样子，用来判断"页眉""第 3 页"这种只在数字上变化的行 */
    private static String normLabel(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c) || Character.isWhitespace(c)) continue;
            sb.append(c);
        }
        return sb.toString();
    }

    private static String joinRaw(List<Line> lines) {
        StringBuilder sb = new StringBuilder();
        for (Line l : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(l.text);
        }
        return sb.toString();
    }

    /**
     * 页内排版：先按通栏行把页面切成若干横带，每一带内部再按横向投影分栏，
     * 栏内自上而下。这样通栏标题不会再被塞进某一栏的中间，两栏三栏也不会交织。
     */
    private static String orderPage(List<Line> lines, float pageH) {
        List<Line> ord = orderLines(lines, pageH);
        StringBuilder sb = new StringBuilder();
        for (Line l : ord) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(l.text);
        }
        return sb.toString();
    }

    /** 按阅读顺序排好的行：通栏单独一行，其余按栏分组，组内先栏后行 */
    private static List<Line> orderLines(List<Line> lines, float pageH) {
        List<Line> out = new ArrayList<>();
        if (lines.isEmpty()) return out;
        float pageW = 1f;
        float maxRight = 1f;
        for (Line l : lines) {
            if (l.x + l.width > maxRight) maxRight = l.x + l.width;
        }
        // 取右端坐标的 95 分位当页宽：偶尔一行超宽（装饰线、通栏页眉）
        // 不能把整页宽度撑大，否则正常的双栏就判不成通栏以外的窄栏
        float[] rights = new float[lines.size()];
        for (int i = 0; i < lines.size(); i++) rights[i] = lines.get(i).x + lines.get(i).width;
        java.util.Arrays.sort(rights);
        pageW = rights[(int) ((rights.length - 1) * 0.95f)];
        if (pageW < maxRight * 0.85f) pageW = maxRight;
        if (pageW <= 1f) pageW = maxRight;
        for (Line l : lines) {
            // 横贯页面、又从左边起排的，才算通栏（标题、栏间大标题）
            l.wide = l.width > pageW * 0.55f && l.x < pageW * 0.18f;
        }
        Collections.sort(lines, new Comparator<Line>() {
            @Override
            public int compare(Line a, Line b) {
                if (Math.abs(a.y - b.y) > 0.5f) return a.y < b.y ? -1 : 1;
                return a.x < b.x ? -1 : (a.x == b.x ? 0 : 1);
            }
        });

        List<Line> band = new ArrayList<>();
        for (Line l : lines) {
            if (l.wide) {
                flushBandLines(band, pageW, out);
                band.clear();
                out.add(l);
            } else {
                band.add(l);
            }
        }
        flushBandLines(band, pageW, out);
        return out;
    }

    /** 一栏的行按栏分组排好，追加进 out（供 orderPage 与插图原位共用） */
    private static void flushBandLines(List<Line> band, float pageW, List<Line> out) {
        if (band.isEmpty()) return;
        int n = band.size();
        float[] left = new float[n];
        float[] right = new float[n];
        for (int i = 0; i < n; i++) {
            Line l = band.get(i);
            left[i] = l.x;
            right[i] = Math.max(l.x + 1f, l.x + l.width);
        }
        final int[] col = ColumnSplit.group(left, right, pageW, 4);
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        final List<Line> src = band;
        java.util.Arrays.sort(idx, new Comparator<Integer>() {
            @Override
            public int compare(Integer ia, Integer ib) {
                if (col[ia] != col[ib]) return col[ia] < col[ib] ? -1 : 1;
                Line a = src.get(ia);
                Line b = src.get(ib);
                if (Math.abs(a.y - b.y) > 0.5f) return a.y < b.y ? -1 : 1;
                return a.x < b.x ? -1 : (a.x == b.x ? 0 : 1);
            }
        });
        for (Integer i : idx) out.add(src.get(i));
    }

    private static void flushBand(List<Line> band, float pageW, StringBuilder sb) {
        if (band.isEmpty()) return;
        int n = band.size();
        float[] left = new float[n];
        float[] right = new float[n];
        for (int i = 0; i < n; i++) {
            Line l = band.get(i);
            left[i] = l.x;
            right[i] = Math.max(l.x + 1f, l.x + l.width);
        }
        final int[] col = ColumnSplit.group(left, right, pageW, 4);
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        final List<Line> src = band;
        java.util.Arrays.sort(idx, new Comparator<Integer>() {
            @Override
            public int compare(Integer ia, Integer ib) {
                if (col[ia] != col[ib]) return col[ia] < col[ib] ? -1 : 1;
                Line a = src.get(ia);
                Line b = src.get(ib);
                if (Math.abs(a.y - b.y) > 0.5f) return a.y < b.y ? -1 : 1;
                return a.x < b.x ? -1 : (a.x == b.x ? 0 : 1);
            }
        });
        for (Integer i : idx) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(src.get(i).text);
        }
    }

    /** 读 PDF 书签，算出每章起始页 */
    private void readOutline(PDDocument doc, List<int[]> ranges, List<String> titles) {
        try {
            PDDocumentOutline outline = doc.getDocumentCatalog().getDocumentOutline();
            if (outline == null) return;
            collect(outline.getFirstChild(), 0, doc, ranges, titles);
        } catch (Throwable ignore) {
        }
    }

    private void collect(PDOutlineItem item, int depth, PDDocument doc, List<int[]> ranges, List<String> titles) {
        if (item == null || depth > 4 || ranges.size() > 600) return;
        int page = -1;
        try {
            PDPage p = item.findDestinationPage(doc);
            if (p != null) page = doc.getPages().indexOf(p);
        } catch (Throwable ignore) {
        }
        if (page >= 0) {
            String title = item.getTitle();
            if (title == null || title.trim().isEmpty()) title = "第 " + (ranges.size() + 1) + " 章";
            if (ranges.isEmpty() || ranges.get(ranges.size() - 1)[0] != page) {
                ranges.add(new int[]{page, page});
                titles.add(title.trim());
            }
        }
        collect(item.getFirstChild(), depth + 1, doc, ranges, titles);
        collect(item.getNextSibling(), depth, doc, ranges, titles);
    }

    static String renderCover(File pdf, File mediaDir) {
        if (mediaDir == null) return null;
        ParcelFileDescriptor fd = null;
        PdfRenderer renderer = null;
        try {
            fd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(fd);
            if (renderer.getPageCount() <= 0) return null;
            PdfRenderer.Page page = renderer.openPage(0);
            int w = 640;
            int h = Math.max(1, (int) (w * (page.getHeight() / (float) page.getWidth())));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            page.close();
            File out = new File(mediaDir, "pdf-cover.png");
            if (!mediaDir.exists()) mediaDir.mkdirs();
            FileOutputStream fos = new FileOutputStream(out);
            bmp.compress(Bitmap.CompressFormat.PNG, 90, fos);
            fos.close();
            bmp.recycle();
            return out.getAbsolutePath();
        } catch (Throwable e) {
            return null;
        } finally {
            if (renderer != null) try { renderer.close(); } catch (Exception ignore) {}
            if (fd != null) try { fd.close(); } catch (IOException ignore) {}
        }
    }

    private static String readFile(File f) {
        try {
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            in.close();
            return new String(b, 0, off, "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }


    /**
     * 把这一页里内嵌的插图取出来，连它在本页的纵向位置一起记下来，
     * 由 addOrderedPage 按版面顺序插进正文，而不是一律堆在页末。
     * 整页扫描图（就是这页本身）不算插图，跳过去，否则每页一张大图，书就没法读了。
     * 返回值每项为 {图片路径, 说明, 纵向中心}，纵向中心为 -1 表示没定到位（排到页末）。
     */
    private static List<String[]> addPageImages(PDPage page, int pageNo,
                                                ImageStore images, File mediaDir,
                                                boolean[] fullPageOut) {
        List<String[]> out = new ArrayList<>();
        if (page == null || images == null || mediaDir == null) return out;
        // 这一页的插图以前取过，直接按索引挂上，省掉重新解码
        File idxFile = new File(new File(mediaDir, "pdfimg"), "p" + pageNo + ".idx");
        if (idxFile.isFile() && idxFile.length() > 0) {
            boolean legacy = false;
            try {
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(idxFile), "UTF-8"));
                String l;
                while ((l = br.readLine()) != null) {
                    String[] kv = l.split("\t");
                    if (kv.length >= 1 && !kv[0].isEmpty() && new File(kv[0]).isFile()) {
                        String alt = kv.length > 1 ? kv[1] : "第 " + pageNo + " 页插图";
                        float y = -1f;
                        if (kv.length > 3) {
                            try {
                                float top = Float.parseFloat(kv[2]);
                                float bottom = Float.parseFloat(kv[3]);
                                y = (top + bottom) / 2f;
                            } catch (Throwable ignore) {
                            }
                        } else {
                            // 旧缓存只记了图、没记位置：整页重取一次，免得老书插图还排在页末
                            legacy = true;
                        }
                        out.add(new String[]{kv[0], alt, Float.toString(y)});
                    }
                }
                br.close();
            } catch (Throwable ignore) {
            }
            if (!legacy) return out;
            out.clear();
        }
        StringBuilder idx = new StringBuilder();
        try {
            PDResources res = page.getResources();
            if (res == null) return out;
            float pw = page.getMediaBox().getWidth();
            float ph = page.getMediaBox().getHeight();
            if (pw <= 0 || ph <= 0) return out;
            float pageRatio = pw / ph;
            java.util.HashMap<String, float[]> rects = imageRects(page, ph);
            int taken = 0;
            List<PDImageXObject> imgs = new ArrayList<>();
            collectImages(res, 0, imgs);
            for (PDImageXObject img : imgs) {
                if (taken >= 6) break;
                int w = img.getWidth();
                int h = img.getHeight();
                if (w < 48 || h < 48) continue;
                // 超大图先放过，避免解成位图时把内存撑爆
                if ((long) w * h > 24000000L) continue;
                float imgRatio = w / (float) h;
                boolean fullPage = (long) w * h > 1500000L
                        && (Math.abs(imgRatio - pageRatio) < 0.12f
                        || Math.abs(imgRatio - 1f / pageRatio) < 0.12f);
                if (fullPage) {
                    if (fullPageOut != null) fullPageOut[0] = true;
                    continue;
                }
                Bitmap bmp = null;
                try {
                    bmp = img.getImage();
                } catch (Throwable e) {
                    continue;
                }
                if (bmp == null) continue;
                try {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, bos);
                    String path = images.save(bos.toByteArray(), mediaDir,
                            "pdfimg:p" + pageNo + "_" + taken);
                    if (path != null && !path.isEmpty()) {
                        String alt = "第 " + pageNo + " 页插图";
                        // 版面位置：只在该图是页上直接画出来的时候才有；包在表单里的取不到，排页末
                        float top = -1f, bottom = -1f;
                        try {
                            String[] names = nameOfImage(res, img, 0);
                            float[] r = null;
                            if (names != null) {
                                r = rects.get(names[0]);
                                // 图包在表单里：拿外层表单画在页面上的位置顶替
                                if (r == null && names[1] != null) r = rects.get(names[1]);
                            }
                            if (r != null) {
                                top = r[0];
                                bottom = r[1];
                            }
                        } catch (Throwable ignore) {
                        }
                        out.add(new String[]{path, alt, Float.toString((top + bottom) / 2f)});
                        idx.append(path).append('\t').append(alt)
                                .append('\t').append(top).append('\t').append(bottom).append('\n');
                        taken++;
                    }
                } finally {
                    try {
                        bmp.recycle();
                    } catch (Throwable ignore) {
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        if (idx.length() > 0) {
            try {
                File dir = new File(mediaDir, "pdfimg");
                dir.mkdirs();
                java.io.FileOutputStream fos = new java.io.FileOutputStream(idxFile, false);
                fos.write(idx.toString().getBytes("UTF-8"));
                fos.close();
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    /**
     * 图在页面资源里的名字：用来和内容流里的绘图动作对上位置。
     * 返回 {图片名, 所在表单名}；图直接挂在页面上时第二项为空。
     */
    private static String[] nameOfImage(PDResources res, PDImageXObject img, int depth) {
        if (res == null || depth > 2) return null;
        try {
            for (COSName name : res.getXObjectNames()) {
                PDXObject x = null;
                try {
                    x = res.getXObject(name);
                } catch (Throwable e) {
                    continue;
                }
                if (x == img) return new String[]{name.getName(), null};
                if (x instanceof com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject) {
                    String[] inner = nameOfImage(
                            ((com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject) x).getResources(),
                            img, depth + 1);
                    if (inner != null) {
                        if (inner[1] == null) inner[1] = name.getName();
                        return inner;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /**
     * 扫这一页内容流，记下每张图在页上的纵向范围（已换成"从页顶往下量"，和逐字坐标同一口径）。
     * 只跟 q/Q 与 cm 两层状态；包在表单里的图这次取不到，调用方按"排页末"兜底。
     */
    private static java.util.HashMap<String, float[]> imageRects(PDPage page, float pageH) {
        java.util.HashMap<String, float[]> map = new java.util.HashMap<>();
        try {
            com.tom_roush.pdfbox.pdfparser.PDFStreamParser parser =
                    new com.tom_roush.pdfbox.pdfparser.PDFStreamParser(page);
            parser.parse();
            java.util.List<Object> tokens = parser.getTokens();
            java.util.ArrayList<float[]> stack = new java.util.ArrayList<>();
            float[] ctm = new float[]{1f, 0f, 0f, 1f, 0f, 0f};
            stack.add(ctm.clone());
            java.util.ArrayList<Float> nums = new java.util.ArrayList<>();
            Object last = null;
            for (Object t : tokens) {
                if (t instanceof COSNumber) {
                    nums.add(((COSNumber) t).floatValue());
                    continue;
                }
                String op = null;
                if (t instanceof com.tom_roush.pdfbox.contentstream.operator.Operator) {
                    op = ((com.tom_roush.pdfbox.contentstream.operator.Operator) t).getName();
                } else if (t instanceof COSName) {
                    op = ((COSName) t).getName();
                }
                if (op != null) {
                    if (op.equals("q")) {
                        stack.add(((float[]) stack.get(stack.size() - 1)).clone());
                        ctm = (float[]) stack.get(stack.size() - 1);
                    } else if (op.equals("Q")) {
                        if (stack.size() > 1) stack.remove(stack.size() - 1);
                        ctm = (float[]) stack.get(stack.size() - 1);
                    } else if (op.equals("cm") && nums.size() >= 6) {
                        int b = nums.size() - 6;
                        float[] m = new float[]{nums.get(b), nums.get(b + 1), nums.get(b + 2),
                                nums.get(b + 3), nums.get(b + 4), nums.get(b + 5)};
                        ctm = mul(m, ctm);
                        stack.set(stack.size() - 1, ctm);
                    } else if (op.equals("Do") && last instanceof COSName) {
                        // 表单与图都记一次：图包在表单里时，用表单在页上的范围顶替
                        float[] r = unitSquareRect(ctm, pageH);
                        if (r != null) {
                            String key = ((COSName) last).getName();
                            float[] old = map.get(key);
                            if (old == null) {
                                map.put(key, r);
                            } else {
                                old[0] = Math.min(old[0], r[0]);
                                old[1] = Math.max(old[1], r[1]);
                            }
                        }
                    }
                    nums.clear();
                    last = t;
                    continue;
                }
                last = t;
                nums.clear();
            }
        } catch (Throwable ignore) {
        }
        return map;
    }

    /** 两个矩阵按 PDF 口径相乘：先按 m 变换，再按 ctm 变换 */
    private static float[] mul(float[] m, float[] ctm) {
        return new float[]{
                m[0] * ctm[0] + m[1] * ctm[2],
                m[0] * ctm[1] + m[1] * ctm[3],
                m[2] * ctm[0] + m[3] * ctm[2],
                m[2] * ctm[1] + m[3] * ctm[3],
                m[4] * ctm[0] + m[5] * ctm[2] + ctm[4],
                m[4] * ctm[1] + m[5] * ctm[3] + ctm[5]};
    }

    /** 图片占的是单位方框，按当前变换算出它在页上的纵向范围（top 小、bottom 大） */
    private static float[] unitSquareRect(float[] ctm, float pageH) {
        float x0 = ctm[4], y0 = ctm[5];
        float x1 = ctm[0] + ctm[4], y1 = ctm[1] + ctm[5];
        float x2 = ctm[2] + ctm[4], y2 = ctm[3] + ctm[5];
        float x3 = ctm[0] + ctm[2] + ctm[4], y3 = ctm[1] + ctm[3] + ctm[5];
        float minY = Math.min(Math.min(y0, y1), Math.min(y2, y3));
        float maxY = Math.max(Math.max(y0, y1), Math.max(y2, y3));
        float minX = Math.min(Math.min(x0, x1), Math.min(x2, x3));
        float maxX = Math.max(Math.max(x0, x1), Math.max(x2, x3));
        if (Math.max(maxX - minX, maxY - minY) < 2f) return null;
        return new float[]{pageH - maxY, pageH - minY};
    }

    /**
     * 把一页里的位图都找出来。很多书的插图不是直接挂在页面上，而是先包在
     * Form XObject 里再挂进来，以前只翻第一层，这类插图一张都取不到。
     */
    private static void collectImages(PDResources res, int depth, List<PDImageXObject> out) {
        if (res == null || depth > 2 || out.size() > 20) return;
        try {
            for (COSName name : res.getXObjectNames()) {
                PDXObject x = null;
                try {
                    x = res.getXObject(name);
                } catch (Throwable e) {
                    continue;
                }
                if (x instanceof PDImageXObject) {
                    out.add((PDImageXObject) x);
                } else if (x instanceof com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject) {
                    try {
                        com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject form =
                                (com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject) x;
                        collectImages(form.getResources(), depth + 1, out);
                    } catch (Throwable ignore) {
                    }
                }
            }
        } catch (Throwable ignore) {
        }
    }

    // ---------------- 逐页成章 / 后台补读 ----------------

    /** 后台补读的进度回调：每读完一批页调一次，参数是已读到的页号 */
    public interface FillProgress {
        void onBatch(int doneThroughPage);
    }

    /**
     * 打开时只读了开头 FAST_PAGES 页，这里把剩下的页一页页读完、就地替换占位。
     * 重新打开文档读，是因为打开流程结束就该把文档关掉，不能为了一本书长占一份文件句柄。
     */
    public static void fillRemaining(Book book, ImageStore images, File mediaDir, boolean proof, FillProgress cb) {
        if (book == null || book.pdfPath == null || book.pdfFillFrom <= 0) return;
        File pdf = new File(book.pdfPath);
        if (!pdf.isFile()) {
            book.pdfFillFrom = 0;
            return;
        }
        PDDocument doc = null;
        try {
            doc = PDDocument.load(pdf);
            int total = Math.min(book.pdfPageCount, doc.getNumberOfPages());
            File ocrDir = book.ocrDir;
            if (ocrDir == null) {
                ocrDir = new File(mediaDir, "ocr");
                if (!ocrDir.exists()) ocrDir.mkdirs();
                book.ocrDir = ocrDir;
            }
            if (book.coverPath == null || !new File(book.coverPath).isFile()) {
                book.coverPath = renderCover(pdf, mediaDir);
            }
            int from = Math.max(1, book.pdfFillFrom);
            while (from <= total) {
                int to = Math.min(total, from + FILL_BATCH - 1);
                List<Line> lines = collectLinesRange(doc, from, to);
                java.util.HashMap<Integer, Float> hs = pageHeightsRange(doc, from, to);
                int addPending = 0;
                for (int i = from - 1; i < to; i++) {
                    String ot = outlineTitle(i, book.pdfOutlinePages, book.pdfOutlineTitles);
                    Chapter nc = makePage(doc, i, ot == null ? book.title : ot, ot == null,
                            pageLinesOf(lines, i + 1),
                            hs.get(i + 1) == null ? 0f : hs.get(i + 1),
                            images, mediaDir, ocrDir, proof, false);
                    Chapter old = book.pdfPages.get(i + 1);
                    if (old != null && old.pendingOcr && !old.pendingFill) {
                        // 这一页已经被「重认」接管，交给识别去写，补读不许覆盖
                        continue;
                    }
                    if (old == null) {
                        book.pdfPages.put(i + 1, nc);
                        book.addChapter(nc);
                        if (nc.pendingOcr) addPending++;
                    } else {
                        old.items.clear();
                        old.items.addAll(nc.items);
                        old.pendingOcr = nc.pendingOcr;
                        old.pendingFill = false;
                        if (nc.pendingOcr) addPending++;
                    }
                }
                if (addPending > 0) book.needsOcr = true;
                book.invalidateBlocks();
                book.pdfFillFrom = to + 1;
                if (cb != null) cb.onBatch(to);
                from = to + 1;
            }
            book.pdfFillFrom = 0;
        } catch (Throwable e) {
            book.pdfFillFrom = 0;
        } finally {
            if (doc != null) try { doc.close(); } catch (IOException ignore) {}
        }
    }

    /**
     * 把一页按版面顺序装进章节：文字按行序排，插图按它在页上的纵向位置插到
     * 对应两段之间，取不到位置的（包在表单里、或旧缓存）排在页末。
     */
    private static void addOrderedPage(Chapter c, List<Line> pageLines, float pageH,
                                       List<String[]> imgs) {
        List<Line> ord = orderLines(pageLines, pageH);
        final List<String[]> pos = new ArrayList<>();
        final List<String[]> tail = new ArrayList<>();
        if (imgs != null) {
            for (String[] im : imgs) {
                float y = -1f;
                try {
                    y = Float.parseFloat(im[2]);
                } catch (Throwable ignore) {
                }
                if (y < 0f) tail.add(im);
                else pos.add(im);
            }
        }
        Collections.sort(pos, new Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                float ya = 0f, yb = 0f;
                try {
                    ya = Float.parseFloat(a[2]);
                    yb = Float.parseFloat(b[2]);
                } catch (Throwable ignore) {
                }
                return ya < yb ? -1 : (ya == yb ? 0 : 1);
            }
        });
        StringBuilder sb = new StringBuilder();
        int next = 0;
        for (Line l : ord) {
            while (next < pos.size()) {
                float y = 0f;
                try {
                    y = Float.parseFloat(pos.get(next)[2]);
                } catch (Throwable ignore) {
                }
                if (y > l.y) break;
                if (sb.length() > 0) sb.append('\n');
                sb.append(MARK_PREFIX).append(next).append(MARK_SUFFIX);
                next++;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(l.text);
        }
        List<String[]> marks = new ArrayList<>();
        for (String[] im : pos) marks.add(im);
        for (String[] im : tail) marks.add(im);
        addTextWithMarks(c, sb.toString(), marks);
    }

    /** 把带插图标记的整页文字装进章节，标记处换成插图 */
    private static void addTextWithMarks(Chapter c, String text, List<String[]> imgs) {
        if (text == null || text.isEmpty()) {
            appendImagesAtEnd(c, imgs);
            return;
        }
        StringBuilder cur = new StringBuilder();
        for (String raw : text.split("\n")) {
            String t = raw.trim();
            if (t.startsWith(MARK_PREFIX) && t.endsWith(MARK_SUFFIX)) {
                int idx = -1;
                try {
                    idx = Integer.parseInt(
                            t.substring(MARK_PREFIX.length(), t.length() - MARK_SUFFIX.length()));
                } catch (Throwable ignore) {
                }
                if (idx >= 0 && imgs != null && idx < imgs.size()) {
                    flushText(c, cur);
                    String[] im = imgs.get(idx);
                    c.addImage(im[0], im[1]);
                }
                continue;
            }
            if (cur.length() > 0) cur.append('\n');
            cur.append(raw);
        }
        flushText(c, cur);
    }

    private static final String MARK_PREFIX = "[[MXIMG:";
    private static final String MARK_SUFFIX = "]]";

    private static void flushText(Chapter c, StringBuilder cur) {
        if (cur.length() == 0) return;
        String t = cur.toString().trim();
        cur.setLength(0);
        if (!t.isEmpty()) c.addText(t);
    }

    /** 没有位置信息的页：插图统一排在这一页文字之后（旧行为，兜底用） */
    private static void appendImagesAtEnd(Chapter c, List<String[]> imgs) {
        if (imgs == null) return;
        for (String[] im : imgs) c.addImage(im[0], im[1]);
    }

    /** 造一页：文字层够用就直接用，不够就放识别占位，识别由阅读界面打开之后做 */
    private static Chapter makePage(PDDocument doc, int i, String title, boolean auto,
                                    List<Line> pageLines, float pageH,
                                    ImageStore images, File mediaDir, File ocrDir,
                                    boolean proof, boolean fontBroken) {
        Chapter c = new Chapter(title, auto);
        String raw = joinRaw(pageLines);
        File cache = new File(ocrDir, "p" + (i + 1) + ".txt");
        boolean cached = cache.isFile() && cache.length() > 0;

        PDPage pg = null;
        try {
            pg = doc.getPage(i);
        } catch (Throwable ignore) {
        }
        boolean[] fullPageFlag = new boolean[1];
        List<String[]> pageImgs = addPageImages(pg, i + 1, images, mediaDir, fullPageFlag);
        boolean fullPageImage = fullPageFlag[0];
        if (cached) {
            String t = readFile(cache);
            if (PAGE_IMAGE_MARK.equals(t.trim())) {
                // 这一页是整页图片：把上次画好的整页图挂回来。
                // 图文件没了不能再挂着"待识别"去重跑识别——纯图片页认不出字，
                // 会一直停在待识别、每回前台都白跑一轮。改成记空页，直接算完成。
                String img = images == null ? null : images.find(mediaDir, "pdfpage:p" + (i + 1));
                if (img != null) {
                    c.addImage(img, "第 " + (i + 1) + " 页整页图片");
                } else {
                    c.addText("（第 " + (i + 1) + " 页是整页图片，图片未能显示）");
                }
                c.pendingOcr = false;
            } else if (EMPTY_PAGE_MARK.equals(t.trim())) {
                // 这页上次认完是空的，这次直接算已完成，不重跑
                c.pendingOcr = false;
            } else if (!t.trim().isEmpty()) {
                c.addText(t);
                appendImagesAtEnd(c, pageImgs);
                c.pendingOcr = false;
            }
        } else if (fontBroken || pageLines.isEmpty() || looksBroken(raw, fullPageImage)) {
            c.addText("（该页正在排队识别，完成后自动显示）");
            appendImagesAtEnd(c, pageImgs);
            c.pendingOcr = true;
        } else {
            addOrderedPage(c, pageLines, pageH, pageImgs);
            // 开了文字层校对：先给文字层原样，识别完再替换
            if (proof) c.pendingOcr = true;
        }
        return c;
    }

    /** 这一页把全部行里属于它的挑出来 */
    private static List<Line> pageLinesOf(List<Line> all, int page) {
        List<Line> out = new ArrayList<>();
        for (int k = 0; k < all.size(); k++) {
            Line l = all.get(k);
            if (l.page == page) out.add(l);
        }
        return out;
    }

    /** 目录书签给的标题：没有就返回 null，由调用方用书名兜底 */
    private static String outlineTitle(int i, List<int[]> pages, List<String> titles) {
        for (int k = 0; k < pages.size(); k++) {
            if (pages.get(k)[0] == i) return titles.get(k);
        }
        return null;
    }

    private static void report(String msg) {
        if (progress != null) progress.onProgress(msg);
    }

    /**
     * 书名：先看 PDF 自己带的标题（中文书大多写在这里），没有或不可读才用文件名。
     * 文件名常见"001234_书名.pdf""12345678书名.pdf"这种前面挂一串数字的，一并去掉。
     */
    private static String pdfTitle(PDDocument doc, java.io.File file) {
        String meta = null;
        try {
            if (doc != null && doc.getDocumentInformation() != null) {
                meta = doc.getDocumentInformation().getTitle();
            }
        } catch (Throwable ignore) {
        }
        // 以前识别出来的名字优先（扫描版文件名是纯数字时，第一页识别出的书名会存在这里）
        try {
            String ov = new Prefs(AppCtx.get()).pdfTitle(file.getAbsolutePath());
            if (ov != null && !ov.trim().isEmpty()) return ov.trim();
        } catch (Throwable ignore) {
        }
        String t = cleanTitle(meta);
        if (!t.isEmpty()) return t;
        String name = cleanTitle(stripExt(file.getName()));
        return name.isEmpty() ? stripExt(file.getName()) : name;
    }

    private static String cleanTitle(String s) {
        if (s == null) return "";
        s = s.replace("\r", " ").replace("\n", " ").replace("\t", " ");
        // 生成工具留下的前缀
        s = s.replaceAll("(?i)^(microsoft word|microsoft powerpoint|microsoft publisher)\\s*-\\s*", "");
        // 前面挂的数字、序号、下划线、括号
        // 缓存文件名前面那串十六进制（带字母的那种）先去掉
        s = s.replaceAll("^[0-9a-fA-F]{5,16}[_\\-]", "");
        s = s.replaceAll("^[0-9０-９\\s_.\\-()（）【】\\[\\]]+", "");
        s = s.replaceAll("\\s{2,}", " ").trim();
        if (s.isEmpty()) return "";
        // 乱码、控制符、纯数字一律不要
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0xFFFD) return "";
        }
        String keep = s.replaceAll("[0-9０-９\\s\\p{Punct}]", "");
        if (keep.isEmpty()) return "";
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return s;
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
