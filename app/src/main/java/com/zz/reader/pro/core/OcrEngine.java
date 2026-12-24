package com.zz.reader.pro.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * 本地中文文字识别：PP-OCRv5 检测 + 方向分类 + 识别，ONNX Runtime 本地推理。
 * 做了三件事：整页方向校正、倾斜行摆正后再识别、按栏还原阅读顺序。
 */
public class OcrEngine {

    private static OcrEngine inst;

    /** 最近一次识别失败的原因，界面上要能看到，不能悄悄失败 */
    public static volatile String lastError;

    /** 识别进度：phase 是「检测」或「识别」，done 从 1 开始 */
    public interface Progress {
        void onProgress(String phase, int done, int total);
    }

    public static volatile Progress progress;
    private static long progressAt;

    private static void report(String phase, int done, int total) {
        Progress p = progress;
        if (p == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        // 只在整段结束或距上次超过一秒半时播一次，免得刷屏把朗读音切成碎片
        boolean last = done >= total;
        if (!last && now - progressAt < 1500) return;
        progressAt = now;
        try {
            p.onProgress(phase, done, total);
        } catch (Throwable ignore) {
        }
    }

    /** 退出应用时把本地识别占的内存放掉，进程回收才快 */
    public static synchronized void shutdown() {
        OcrEngine e = inst;
        inst = null;
        if (e == null) return;
        try { e.det.close(); } catch (Throwable ignore) {}
        try { e.cls.close(); } catch (Throwable ignore) {}
        try { e.rec.close(); } catch (Throwable ignore) {}
        try { if (e.recFast != null) e.recFast.close(); } catch (Throwable ignore) {}
        try { e.closeRenderer(); } catch (Throwable ignore) {}
        try { e.env.close(); } catch (Throwable ignore) {}
        try { LayoutDetector.shutdown(); } catch (Throwable ignore) {}
    }

    public static synchronized OcrEngine get() throws Exception {
        if (inst == null) inst = new OcrEngine();
        return inst;
    }

    private final OrtEnvironment env;
    private final OrtSession det;
    private final OrtSession cls;
    private final OrtSession rec;
    private final String detInput, clsInput, recInput;

    /** 导出 EPUB 这种整本书批量识别，用户可选"快一点"：用手机版小模型，快好几倍，字可能差一点 */
    private OrtSession recFast;
    private String recFastInput;
    private boolean recFastTried;
    private final String[] keys;
    /** 主模型是不是 v6：v6 需要整行上下文，行内碎框要合并得更狠 */
    private boolean v6;
    /** 快导模型配的那份字典；与主模型的字典项数不同，解码必须各用各的 */
    private String[] keysFast;

    private String openPath;
    private ParcelFileDescriptor openFd;
    private PdfRenderer openRenderer;

    private OcrEngine() throws Exception {
        Context c = AppCtx.get();
        if (c == null) throw new Exception("没有应用上下文");
        // 开关在真正创建识别引擎时从设置里取，打开书籍时不必提前加载本类
        try {
            skipFigureText = new com.zz.reader.pro.Prefs(c).style().skipImgText;
        } catch (Throwable ignore) {
        }
        env = OrtEnvironment.getEnvironment();
        // 用上多核：按本机核数开线程，四核以上封顶六路，兼顾速度与发热
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = cores <= 2 ? cores : (cores >= 6 ? 6 : cores);
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setIntraOpNumThreads(Math.max(1, threads));
        opts.setInterOpNumThreads(1);
        det = env.createSession(ModelAssets.prepare(c, "ocr/det5.onnx", "det5.onnx").getAbsolutePath(), opts);
        cls = env.createSession(ModelAssets.prepare(c, "ocr/cls.onnx", "cls.onnx").getAbsolutePath(), opts);
        // 识别用 server 版模型：同尺寸输入，认得更准，体积大一些但字错得少。
        // v6 small 在真机上会把碎框凑成单字、整页判空，已弃用，不再进入这条主链。
        OrtSession recBig = null;
        Throwable bigFail = null;
        try {
            recBig = env.createSession(
                    ModelAssets.prepare(c, "ocr/rec_server.onnx", "rec_server.onnx").getAbsolutePath(), opts);
        } catch (Throwable e) {
            bigFail = e;
            recBig = null;
        }
        if (recBig == null) {
            recBig = env.createSession(ModelAssets.prepare(c, "ocr/rec5.onnx", "rec5.onnx").getAbsolutePath(), opts);
            lastError = "大号识别模型未能加载，已退回小号模型："
                    + (bigFail == null ? "资产缺失"
                    : (bigFail.getMessage() == null ? bigFail.getClass().getSimpleName() : bigFail.getMessage()));
        }
        rec = recBig;
        String keyName = "ocr/keys5.txt";
        v6 = false;
        detInput = det.getInputNames().iterator().next();
        clsInput = cls.getInputNames().iterator().next();
        recInput = rec.getInputNames().iterator().next();
        keys = readKeys(c, keyName);
    }

    public boolean isReady() {
        return det != null && rec != null && keys != null && keys.length > 0;
    }

    // ---------------- 对外 ----------------

    public String recognizePage(File pdf, int pageIndex) throws Exception {
        return recognizePage(pdf, pageIndex, null, 0);
    }

    public String recognizePage(File pdf, int pageIndex, File ocrDir, int pageNo) throws Exception {
        Bitmap bmp = renderPage(pdf, pageIndex, 2000);
        if (bmp == null) return "";
        try {
            return recognize(bmp, ocrDir, pageNo);
        } finally {
            bmp.recycle();
        }
    }

    public Bitmap renderPage(File pdf, int pageIndex, int targetWidth) throws Exception {
        PdfRenderer r = rendererFor(pdf);
        if (r == null || pageIndex < 0 || pageIndex >= r.getPageCount()) return null;
        PdfRenderer.Page page = r.openPage(pageIndex);
        try {
            int w = targetWidth;
            int h = Math.max(1, (int) (w * (page.getHeight() / (float) page.getWidth())));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bmp;
        } finally {
            page.close();
        }
    }

    private synchronized OrtSession fastRec() {
        if (recFastTried) return recFast;
        recFastTried = true;
        try {
            Context c = AppCtx.get();
            if (c == null) return null;
            int cores = Runtime.getRuntime().availableProcessors();
            int threads = cores <= 2 ? cores : (cores >= 6 ? 6 : cores);
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(Math.max(1, threads));
            opts.setInterOpNumThreads(1);
            recFast = env.createSession(
                    ModelAssets.prepare(c, "ocr/rec5.onnx", "rec5.onnx").getAbsolutePath(), opts);
            recFastInput = recFast.getInputNames().iterator().next();
            keysFast = readKeys(c, "ocr/keys5.txt");
        } catch (Throwable t) {
            recFast = null;
        }
        return recFast;
    }

    /**
     * 模型指纹：导出缓存靠它判断"还是不是当初那套模型"。
     * 只用已解压到本地的那几个文件的实际大小，换了模型或换了快导/精导，指纹就变。
     */
    public String modelTag(boolean fast) {
        try {
            Context c = AppCtx.get();
            if (c == null) return "v" + (fast ? "f" : "s");
            File dir = new File(c.getFilesDir(), "models");
            long det = len(new File(dir, "det5.onnx"));
            long lay = len(new File(dir, "layout.onnx"));
            long rec = len(new File(dir, fast ? "rec5.onnx" : "rec6.onnx"));
            return "v" + (fast ? "f" : "s") + "-" + det + "-" + lay + "-" + rec;
        } catch (Throwable e) {
            return "v" + (fast ? "f" : "s");
        }
    }

    private static long len(File f) {
        return f == null || !f.isFile() ? 0L : f.length();
    }

    public int pageCountOf(File pdf) {
        try {
            PdfRenderer r = rendererFor(pdf);
            return r == null ? 0 : r.getPageCount();
        } catch (Throwable e) {
            return 0;
        }
    }

    private PdfRenderer rendererFor(File pdf) throws Exception {
        String p = pdf.getAbsolutePath();
        if (openPath != null && openPath.equals(p) && openRenderer != null) return openRenderer;
        closeRenderer();
        openFd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
        openRenderer = new PdfRenderer(openFd);
        openPath = p;
        return openRenderer;
    }

    private void closeRenderer() {
        if (openRenderer != null) try { openRenderer.close(); } catch (Exception ignore) {}
        if (openFd != null) try { openFd.close(); } catch (IOException ignore) {}
        openRenderer = null;
        openFd = null;
        openPath = null;
    }

    private static class Box {
        float cx, cy, w, h, angle;
    }

    // ---------------- 主流程 ----------------

    /**
     * 取景对齐用：把画面里所有文字框合并成一个整体范围，判断偏左偏右、太近太远。
     * 返回 7 个 0 到 1 的归一化值：左、上、右、下、文字块数、中心 x、中心 y；没看到文字返回 null。
     */
    public float[] textRegion(Bitmap src) throws Exception {
        if (src == null || src.isRecycled()) return null;
        java.util.List<Box> boxes = detect(src);
        if (boxes == null || boxes.isEmpty()) return null;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -1f, maxY = -1f;
        for (Box b : boxes) {
            float l = b.cx - b.w / 2f;
            float t = b.cy - b.h / 2f;
            float r = b.cx + b.w / 2f;
            float bb = b.cy + b.h / 2f;
            if (l < minX) minX = l;
            if (t < minY) minY = t;
            if (r > maxX) maxX = r;
            if (bb > maxY) maxY = bb;
        }
        int w = src.getWidth(), h = src.getHeight();
        float[] res = new float[7];
        res[0] = clamp01(minX / w);
        res[1] = clamp01(minY / h);
        res[2] = clamp01(maxX / w);
        res[3] = clamp01(maxY / h);
        res[4] = boxes.size();
        res[5] = (res[0] + res[2]) / 2f;
        res[6] = (res[1] + res[3]) / 2f;
        return res;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** 取景实时识别用的一行：框坐标是全尺寸像素，text 是这一行认出来的字 */
    public static class FrameLine {
        public float l, t, r, b;
        public String text = "";
    }

    /**
     * 取景实时识别的轻量路径：只做「检测 + 行合并 + 识别」，不碰卷曲展平、
     * 错切校正、版面模型、水印账本、页码剔除与阅读顺序，出来的是一帧的行列表。
     * 调用方按行列坐标自己算方向提示，按行做增量去重。
     */
    public java.util.List<FrameLine> frameLines(Bitmap src) throws Exception {
        java.util.List<FrameLine> out = new java.util.ArrayList<>();
        if (src == null || src.isRecycled()) return out;
        java.util.List<Box> boxes = detect(src);
        if (boxes == null || boxes.isEmpty()) return out;
        boxes = mergeRows(boxes);
        String[] texts = recAll(src, boxes);
        for (int i = 0; i < boxes.size(); i++) {
            String s = texts[i];
            if (s == null || s.trim().isEmpty()) continue;
            Box bx = boxes.get(i);
            FrameLine fl = new FrameLine();
            fl.l = bx.cx - bx.w / 2f;
            fl.r = bx.cx + bx.w / 2f;
            fl.t = bx.cy - bx.h / 2f;
            fl.b = bx.cy + bx.h / 2f;
            fl.text = s.trim();
            out.add(fl);
        }
        return out;
    }

    public String recognize(Bitmap src) throws Exception {
        return recognize(src, null, 0);
    }

    /** ocrDir、pageNo 给了才开水印过滤：水印账本按书存在识别缓存目录里 */
    public String recognize(Bitmap src, File ocrDir, int pageNo) throws Exception {
        Bitmap work = src;
        Bitmap owned = null;
        WatermarkFilter.Session wm = null;
        try {
            // 1) 整页方向：上下颠倒的页先转正
            try {
                if (classifyDirection(src) == 180) {
                    owned = rotate(src, 180);
                    work = owned;
                }
            } catch (Throwable ignore) {
            }

            // 1.5) 卷曲页展平：整页文字行同向明显弯曲时先把行拉直，再交给检测与识别。
            //      只改像素位置、尺寸不变；判定不成立或展平后墨迹没有更集中都退回原图。
            try {
                Bitmap flat = PageDewarp.dewarp(work);
                if (flat != null) {
                    if (owned != null && !owned.isRecycled()) owned.recycle();
                    owned = flat;
                    work = flat;
                    SelfCheck.report("第 " + pageNo + " 页：卷曲页已展平（"
                            + PageDewarp.lastReport + "）");
                }
            } catch (Throwable ignore) {
            }

            List<Box> boxes = detect(work);
            // 1.6) 整页错切：手持斜拍时整页往往是"旋转 + 页边弧面"叠在一起，
            //      卷曲判定不成立、展平不触发，行在左右两端高度差几十像素，
            //      检测只能捞到零碎几行。这时用列剖面互相关把行先拉回水平再检一次，
            //      两次结果取框多的那份；校正收益不足时 PageShear 自己会返回 null。
            {
                // 不再按"框太少"才试：放宽检测后框数够了，但行本身仍歪着，
                // 靠框多框少判不出来。交给 PageShear 自己判——振幅不够或校正后行不更集中，
                // 它会直接返回 null，代价只有一次列剖面投影。
                Bitmap shear = null;
                try {
                    shear = PageShear.dewarp(work);
                    if (shear != null) {
                        List<Box> sb = detect(shear);
                        if (sb != null && sb.size() > (boxes == null ? 0 : boxes.size())) {
                            if (owned != null && !owned.isRecycled()) owned.recycle();
                            owned = shear;
                            work = shear;
                            shear = null;
                            boxes = sb;
                            SelfCheck.report("第 " + pageNo + " 页：" + PageShear.lastReport);
                        }
                    }
                } catch (Throwable ignore) {
                } finally {
                    if (shear != null && !shear.isRecycled()) shear.recycle();
                }
            }
            // 整页横放的扫描件：文字行在图上变成竖的，检测框全是竖长条，识别率会很差。
            // 这种情况先把整页转九十度再认，哪个方向认得出横排就用哪个。
            if (mostlyVertical(boxes)) {
                Bitmap r90 = null;
                Bitmap r270 = null;
                try {
                    r90 = rotate(src, 90);
                    List<Box> b90 = detect(r90);
                    if (!mostlyVertical(b90)) {
                        if (owned != null && !owned.isRecycled()) owned.recycle();
                        owned = r90;
                        r90 = null;
                        work = owned;
                        boxes = b90;
                    } else {
                        r270 = rotate(src, -90);
                        List<Box> b270 = detect(r270);
                        if (!mostlyVertical(b270)) {
                            if (owned != null && !owned.isRecycled()) owned.recycle();
                            owned = r270;
                            r270 = null;
                            work = owned;
                            boxes = b270;
                        }
                    }
                } catch (Throwable ignore) {
                } finally {
                    if (r90 != null && !r90.isRecycled()) r90.recycle();
                    if (r270 != null && !r270.isRecycled()) r270.recycle();
                }
            }
            if (boxes == null || boxes.isEmpty()) return "";

            // 2) 把断成几块的一行合回一行，否则每块只有半行，裁图会把字切掉
            boxes = mergeRows(boxes);

            if (ocrDir != null) {
                try {
                    wm = new WatermarkFilter.Session(ocrDir, pageNo,
                            work.getWidth(), work.getHeight());
                } catch (Throwable ignore) {
                    wm = null;
                }
            }

            // 2.5) 先看整页版面：分成了哪些区块、谁在左谁在右。
            // 报纸那种五栏拼版，光靠"行坐标"分栏在标题、图注、侧栏一混就乱，
            // 有了区块才知道一栏读到哪、下一栏从哪起。
            java.util.List<LayoutDetector.Region> regions = null;
            // 长截图、长条页基本是单栏，版面模型在这上面既慢又没有可用的分栏结论，直接跳过
            boolean tall = work.getHeight() > work.getWidth() * 3;
            try {
                LayoutDetector ld = tall ? null : LayoutDetector.get();
                if (ld != null && ld.isReady()) regions = ld.detect(work);
            } catch (Throwable ignore) {
                regions = null;
            }
            if (regions != null && regions.size() >= 2) {
                // 页面最上、最下那一条里的窄区块，按页眉页脚处理，不参与阅读顺序
                // 页眉页码按"行高中位数"判，不再拿整页高度比例：
                // 扫描页页边距大、页面有倾斜时，页眉会落到 6% 以下，旧判据完全漏掉。
                java.util.Iterator<LayoutDetector.Region> it = regions.iterator();
                float medianH = medianHeight(regions);
                if (medianH <= 0) medianH = work.getHeight() * 0.02f;
                while (it.hasNext()) {
                    LayoutDetector.Region r = it.next();
                    float h = r.y1 - r.y0;
                    boolean top = r.y0 <= work.getHeight() * 0.10f;
                    boolean bottom = r.y1 >= work.getHeight() * 0.90f;
                    if ((top || bottom) && h <= medianH * 1.35f) it.remove();
                }
                if (regions.size() < 2) {
                    // 删得只剩一条，说明整页就一个区块，恢复原样交给后面的通用流程
                    regions = new java.util.ArrayList<LayoutDetector.Region>();
                }
                try {
                    SelfCheck.report("第 " + pageNo + " 页：版面模型检出 " + regions.size()
                            + " 个正文区块");
                } catch (Throwable ignore) {
                }
                if (regions.size() >= 2) {
                    String byLayout = assembleByLayout(work, boxes, regions, wm);
                    if (byLayout != null && byLayout.length() > 0) return byLayout;
                }
            }

            final int pageW = work.getWidth();

            // 3) 分栏：按整页横向投影找真栏边界。
            // 以前是看"相邻两块的横坐标差多少"，同栏里一长一短的行就会误报，断点一多干脆全丢，
            // 结果左右栏交织着拼，句子断成几截。
            final int[] col = new int[boxes.size()];
            {
                float[] lf = new float[boxes.size()];
                float[] rt = new float[boxes.size()];
                for (int i = 0; i < boxes.size(); i++) {
                    Box b = boxes.get(i);
                    lf[i] = b.cx - b.w / 2f;
                    rt[i] = b.cx + b.w / 2f;
                }
                int[] c = columnIdsBanded(boxes, lf, rt, pageW, work.getHeight());
                System.arraycopy(c, 0, col, 0, c.length);
            }
            final List<Box> order = boxes;
            Integer[] idx = new Integer[order.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
            java.util.Arrays.sort(idx, new Comparator<Integer>() {
                @Override
                public int compare(Integer ia, Integer ib) {
                    if (col[ia] != col[ib]) return col[ia] < col[ib] ? -1 : 1;
                    Box a = order.get(ia);
                    Box b = order.get(ib);
                    if (a.cy != b.cy) return a.cy < b.cy ? -1 : 1;
                    return a.cx < b.cx ? -1 : (a.cx == b.cx ? 0 : 1);
                }
            });
            List<Box> sorted = new ArrayList<>(order.size());
            int[] colSorted = new int[idx.length];
            for (int i = 0; i < idx.length; i++) {
                sorted.add(order.get(idx[i]));
                colSorted[i] = col[idx[i]];
            }
            boxes = sorted;
            final int[] colOfBox = colSorted;

            // 4) 逐块摆正后识别，栏内按行拼接
            StringBuilder out = new StringBuilder();
            int lastCol = -1;
            float lastY = -1e9f;
            float lastH = 20;
            int empty = 0;
            // 识别前把宽度相同的行凑成一组一次推理：模型和输入尺寸都没变，
            // 每行认出来的结果和逐行认完全一样，但少了大半的推理往返时间。
            String[] textsArr = recAll(work, boxes);
            for (int bi = 0; bi < boxes.size(); bi++) {
                Box b = boxes.get(bi);
                String t = textsArr[bi];
                if (t == null) {
                    try {
                        t = recognizeBox(work, b);
                    } catch (Throwable e) {
                        lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                }
                if (t == null || t.trim().isEmpty()) {
                    empty++;
                    continue;
                }
                // 页码与页脚序号：纯 1–4 位数字，且贴在页面上下两端、宽度不到页宽两成，
                // 读到正文里会让"003""004"混进句子，这里直接丢掉
                if (isPageNumber(t, b, work.getHeight(), pageW)) continue;
                if (wm != null) {
                    try {
                        if (wm.isWatermark(t.trim(), b.cx - b.w / 2f, b.cy - b.h / 2f, b.w, b.h)) {
                            continue;                       // 每页都有的水印，不念
                        }
                    } catch (Throwable ignore) {
                    }
                }
                int c = colOfBox[bi];
                boolean newLine = lastCol != c || b.cy - lastY > lastH * 0.9f;
                if (newLine) {
                    if (out.length() > 0) out.append('\n');
                }
                out.append(t.trim());
                lastCol = c;
                lastY = b.cy;
                lastH = Math.max(12, b.h);
            }
            // 整页几乎都认不出来，说明模型或截图出了问题，要让它能报出来，而不是悄悄返回空串
            if (out.length() == 0 && !boxes.isEmpty()) {
                if (lastError == null || lastError.isEmpty()) lastError = "这一页所有文字区块均未识别出内容";
            } else if (empty > 0 && empty > boxes.size() / 2) {
                lastError = "本页有 " + empty + " 行未识别出文字，可重新识别或调整字号";
            }
            return out.toString();
        } finally {
            if (wm != null) {
                try {
                    wm.end();
                } catch (Throwable ignore) {
                }
            }
            if (owned != null && !owned.isRecycled()) {
                try {
                    owned.recycle();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    // ---------------- 按版面顺序读 ----------------

    /**
     * 有了版面区块，就能按人眼读报的顺序拼：先横带，带内从左栏到右栏，栏内自上而下。
     * 块与块之间要不要换行，看上一段有没有说完——没说完就接上，说完了才另起一行。
     */
    /**
     * 兜底分栏：先把整页按"横向空白"切成几条横带，每条带里单独算栏缝。
     * 杂志常见"上面通栏大标题、下面三栏、底部再两栏"，整页一次投影会被标题搅乱，
     * 分带以后每条带各认各的，串栏少很多。返回每块的行序号，按 带→栏 编号递增。
     */
    private int[] columnIdsBanded(List<Box> boxes, float[] lf, float[] rt, float pageW, float pageH) {
        int n = boxes.size();
        int[] col = new int[n];
        if (n == 0) return col;
        // 每块占的纵向范围
        float[] top = new float[n];
        float[] bot = new float[n];
        for (int i = 0; i < n; i++) {
            top[i] = boxes.get(i).cy - boxes.get(i).h / 2f;
            bot[i] = boxes.get(i).cy + boxes.get(i).h / 2f;
        }
        // 横向投影找空白带
        final int NB = 100;
        boolean[] filled = new boolean[NB];
        for (int i = 0; i < n; i++) {
            int a = (int) Math.floor(top[i] / Math.max(1f, pageH) * NB);
            int b = (int) Math.ceil(bot[i] / Math.max(1f, pageH) * NB);
            for (int k = Math.max(0, a); k < Math.min(NB, b); k++) filled[k] = true;
        }
        int base = 0;
        int k = 0;
        while (k < NB) {
            if (!filled[k]) { k++; continue; }
            int s = k;
            while (k < NB && filled[k]) k++;
            int e = k;
            int count = 0;
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int ia = (int) Math.floor(top[i] / Math.max(1f, pageH) * NB);
                int ib = (int) Math.ceil(bot[i] / Math.max(1f, pageH) * NB);
                if (ia < e && ib > s) {
                    ids.add(i);
                    count++;
                }
            }
            if (count == 0) continue;
            float[] bl = new float[count];
            float[] br = new float[count];
            for (int j = 0; j < count; j++) {
                bl[j] = lf[ids.get(j)];
                br[j] = rt[ids.get(j)];
            }
            int[] cc = ColumnSplit.group(bl, br, pageW, 4);
            for (int j = 0; j < count; j++) col[ids.get(j)] = base + cc[j];
            int maxc = 1;
            for (int j = 0; j < count; j++) if (cc[j] + 1 > maxc) maxc = cc[j] + 1;
            base += maxc;
        }
        return col;
    }

    /**
     * 在线识别拿到的"行框 + 文字"，交给本地的版面模型和分栏逻辑排。
     * 认字用在线（切行更准、碎片少），分栏仍然用本机那套已经调好的几何规则，
     * 所以多栏页的读法和本地识别完全一致，不会因为换了识别来源就乱。
     */
    public String assembleOnline(Bitmap work, List<com.zz.reader.pro.core.OnlineOcr.Line> lines,
                                 java.io.File ocrDir, int pageNo) {
        if (work == null || lines == null || lines.isEmpty()) return "";
        final List<Box> boxes = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        for (com.zz.reader.pro.core.OnlineOcr.Line l : lines) {
            if (l == null || l.text == null) continue;
            String t = l.text.trim();
            if (t.isEmpty()) continue;
            Box b = new Box();
            b.cx = (l.x0 + l.x1) / 2f;
            b.cy = (l.y0 + l.y1) / 2f;
            b.w = Math.max(1f, l.x1 - l.x0);
            b.h = Math.max(1f, l.y1 - l.y0);
            b.angle = 0f;
            boxes.add(b);
            texts.add(t);
        }
        if (boxes.isEmpty()) return "";

        int pageW = work.getWidth();
        java.util.List<LayoutDetector.Region> regions = null;
        try {
            LayoutDetector ld = LayoutDetector.get();
            if (ld != null && ld.isReady()) regions = ld.detect(work);
        } catch (Throwable ignore) {
            regions = null;
        }

        final List<Box> order;
        if (regions != null && regions.size() >= 2) {
            java.util.Iterator<LayoutDetector.Region> it = regions.iterator();
            while (it.hasNext()) {
                LayoutDetector.Region r = it.next();
                float h = r.y1 - r.y0;
                boolean top = r.y0 <= work.getHeight() * 0.06f;
                boolean bottom = r.y1 >= work.getHeight() * 0.94f;
                if ((top || bottom) && h < work.getHeight() * 0.10f) it.remove();
            }
            try {
                SelfCheck.report("第 " + pageNo + " 页：版面模型检出 " + regions.size()
                        + " 个正文区块（在线识行）");
            } catch (Throwable ignore) {
            }
            if (regions.size() >= 2) {
                mergeBlocks(regions, pageW);
                dedupeBlocks(regions);
                final int n = regions.size();
                final List<List<Integer>> byBlock = new ArrayList<>();
                for (int i = 0; i < n; i++) byBlock.add(new ArrayList<Integer>());
                for (int i = 0; i < boxes.size(); i++) {
                    Box b = boxes.get(i);
                    if (inFigure(regions, b, pageW, work.getHeight())) continue;   // 图片里的字不算正文
                    int best = -1;
                    float bestArea = Float.MAX_VALUE;
                    for (int k = 0; k < n; k++) {
                        LayoutDetector.Region r = regions.get(k);
                        if (b.cx >= r.x0 && b.cx <= r.x1 && b.cy >= r.y0 && b.cy <= r.y1) {
                            float a = r.w() * r.h();
                            if (a < bestArea) { bestArea = a; best = k; }
                        }
                    }
                    if (best < 0) {
                        float limit = pageW * 0.10f;
                        float bd = Float.MAX_VALUE;
                        for (int k = 0; k < n; k++) {
                            LayoutDetector.Region r = regions.get(k);
                            float dx = Math.max(0, Math.max(r.x0 - b.cx, b.cx - r.x1));
                            float dy = Math.max(0, Math.max(r.y0 - b.cy, b.cy - r.y1));
                            float d = dx * dx + dy * dy;
                            if (d < bd) { bd = d; best = k; }
                        }
                        if (bd > limit * limit) best = -1;
                    }
                    if (best >= 0) byBlock.get(best).add(i);
                }
                int[] ord = ReadingOrder.orderByColumns(regions, pageW);
                List<Box> seq = new ArrayList<>();
                final List<String> seqText = new ArrayList<>();
                for (int oi = 0; oi < ord.length; oi++) {
                    final int bi = ord[oi];
                    List<Integer> ls = byBlock.get(bi);
                    java.util.Collections.sort(ls, new java.util.Comparator<Integer>() {
                        @Override
                        public int compare(Integer a, Integer b) {
                            Box x = boxes.get(a), y = boxes.get(b);
                            if (x.cy != y.cy) return x.cy < y.cy ? -1 : 1;
                            return x.cx < y.cx ? -1 : (x.cx == y.cx ? 0 : 1);
                        }
                    });
                    for (int idx : ls) {
                        seq.add(boxes.get(idx));
                        seqText.add(texts.get(idx));
                    }
                }
                return joinLines(seq, seqText);
            }
        }

        // 版面模型没给区块（单栏页或模型没跑起来）：按上到下、左到右
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) idx.add(i);
        final List<Box> bs = boxes;
        java.util.Collections.sort(idx, new java.util.Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                Box x = bs.get(a), y = bs.get(b);
                if (Math.abs(x.cy - y.cy) > Math.min(x.h, y.h) * 0.5f) return x.cy < y.cy ? -1 : 1;
                return x.cx < y.cx ? -1 : (x.cx == y.cx ? 0 : 1);
            }
        });
        List<Box> seq = new ArrayList<>();
        final List<String> seqText = new ArrayList<>();
        for (int i : idx) {
            seq.add(boxes.get(i));
            seqText.add(texts.get(i));
        }
        return joinLines(seq, seqText);
    }

    /** 按行拼文本：只有上一行已经收句、或者竖向空了很大一块，才换行 */
    private String joinLines(List<Box> seq, List<String> texts) {
        StringBuilder out = new StringBuilder();
        float lastY = -1e9f, lastH = 20;
        for (int i = 0; i < seq.size(); i++) {
            Box b = seq.get(i);
            String t = texts.get(i);
            if (out.length() > 0) {
                boolean ends = endsSentence(out);
                float y0 = b.cy - b.h / 2f;
                boolean gap = (y0 - lastY) > lastH * 1.4f;
                if (ends || gap) out.append('\n');
            }
            out.append(t);
            lastY = b.cy - b.h / 2f;
            lastH = Math.max(10, b.h);
        }
        return out.toString();
    }

    /**
     * 结构化识别一页：给出每行文字的坐标、所属版面区块、以及页面上的插图区块。
     * 阅读顺序与屏幕上读的完全一致（同样的版面模型、同样的分栏与合并规则），
     * 只是不拼成一整段文字，而是留下结构给导出 EPUB 用。
     */
    public PageStruct analyzePage(Bitmap src, File ocrDir, int pageNo) throws Exception {
        return analyzePage(src, ocrDir, pageNo, false);
    }

    /** fast=true 用手机版小识别模型，速度几倍，认字略差 */
    public PageStruct analyzePage(Bitmap src, File ocrDir, int pageNo, boolean fast) throws Exception {
        PageStruct ps = new PageStruct();
        if (src == null || src.isRecycled()) return ps;
        Bitmap work = src;
        Bitmap owned = null;
        WatermarkFilter.Session wm = null;
        try {
            try {
                if (classifyDirection(src) == 180) {
                    owned = rotate(src, 180);
                    work = owned;
                }
            } catch (Throwable ignore) {
            }
            List<Box> boxes = detect(work);
            if (boxes == null) boxes = new ArrayList<>();
            if (mostlyVertical(boxes)) {
                Bitmap r90 = rotate(src, 90);
                List<Box> b90 = detect(r90);
                if (!mostlyVertical(b90)) {
                    if (owned != null && !owned.isRecycled()) owned.recycle();
                    owned = r90; r90 = null; work = owned; boxes = b90;
                } else {
                    if (r90 != null && !r90.isRecycled()) r90.recycle();
                    Bitmap r270 = rotate(src, -90);
                    List<Box> b270 = detect(r270);
                    if (!mostlyVertical(b270)) {
                        if (owned != null && !owned.isRecycled()) owned.recycle();
                        owned = r270; r270 = null; work = owned; boxes = b270;
                    } else {
                        if (r270 != null && !r270.isRecycled()) r270.recycle();
                    }
                }
            }

            ps.width = work.getWidth();
            ps.height = work.getHeight();
            if (boxes.isEmpty()) return ps;
            boxes = mergeRows(boxes);

            if (ocrDir != null) {
                try {
                    wm = new WatermarkFilter.Session(ocrDir, pageNo, ps.width, ps.height);
                } catch (Throwable ignore) {
                    wm = null;
                }
            }

            List<LayoutDetector.Region> regions = null;
            try {
                LayoutDetector ld = LayoutDetector.get();
                if (ld != null && ld.isReady()) regions = ld.detect(work);
            } catch (Throwable ignore) {
                regions = null;
            }
            if (regions == null || regions.size() < 2) {
                LayoutDetector.Region whole = new LayoutDetector.Region();
                whole.x0 = 0; whole.y0 = 0; whole.x1 = ps.width; whole.y1 = ps.height;
                regions = new ArrayList<>();
                regions.add(whole);
            } else {
                java.util.Iterator<LayoutDetector.Region> it = regions.iterator();
                while (it.hasNext()) {
                    LayoutDetector.Region r = it.next();
                    float h = r.y1 - r.y0;
                    boolean top = r.y0 <= ps.height * 0.06f;
                    boolean bottom = r.y1 >= ps.height * 0.94f;
                    if ((top || bottom) && h < ps.height * 0.10f) it.remove();
                }
                if (regions.size() < 2) {
                    LayoutDetector.Region whole = new LayoutDetector.Region();
                    whole.x0 = 0; whole.y0 = 0; whole.x1 = ps.width; whole.y1 = ps.height;
                    regions = new ArrayList<>();
                    regions.add(whole);
                } else {
                    mergeBlocks(regions, ps.width);
                    dedupeBlocks(regions);
                }
            }
            int n = regions.size();

            // 图块：够大、里面几乎没有文字行的地方，当插图裁出来
            float pageArea = ps.width * (float) ps.height;
            if (boxes.size() < 6) {
                ps.pics.clear();
                ps.pics.add(new PageStruct.Rect(0, 0, ps.width, ps.height));
            } else {
                for (LayoutDetector.Region r : regions) {
                    float area = r.w() * r.h();
                    if (area < pageArea * 0.06f) continue;
                    float ta = 0;
                    for (Box b : boxes) {
                        if (b.cx >= r.x0 && b.cx <= r.x1 && b.cy >= r.y0 && b.cy <= r.y1) {
                            ta += b.w * b.h;
                        }
                    }
                    if (ta / area > 0.18f) continue;
                    if (r.w() < ps.width * 0.18f || r.h() < ps.height * 0.05f) continue;
                    ps.pics.add(new PageStruct.Rect(r.x0, r.y0, r.x1, r.y1));
                }
            }

            // 行归区块：落在区块里归它，落在外面归最近的，太远的不归
            List<List<Box>> byBlock = new ArrayList<>();
            for (int i = 0; i < n; i++) byBlock.add(new ArrayList<Box>());
            for (Box b : boxes) {
                int best = -1;
                float bestArea = Float.MAX_VALUE;
                for (int i = 0; i < n; i++) {
                    LayoutDetector.Region r = regions.get(i);
                    if (b.cx >= r.x0 && b.cx <= r.x1 && b.cy >= r.y0 && b.cy <= r.y1) {
                        float a = r.w() * r.h();
                        if (a < bestArea) { bestArea = a; best = i; }
                    }
                }
                if (best < 0) {
                    float limit = ps.width * 0.10f;
                    float bd = Float.MAX_VALUE;
                    for (int i = 0; i < n; i++) {
                        LayoutDetector.Region r = regions.get(i);
                        float dx = Math.max(0, Math.max(r.x0 - b.cx, b.cx - r.x1));
                        float dy = Math.max(0, Math.max(r.y0 - b.cy, b.cy - r.y1));
                        float d = dx * dx + dy * dy;
                        if (d < bd) { bd = d; best = i; }
                    }
                    if (bd > limit * limit) best = -1;
                }
                if (best >= 0) byBlock.get(best).add(b);
            }

            int[] order = n > 1 ? ReadingOrder.orderByColumns(regions, ps.width) : new int[]{0};
            for (int oi = 0; oi < order.length; oi++) {
                int bi = order[oi];
                LayoutDetector.Region rg = regions.get(bi);
                ps.blocks.add(new PageStruct.Rect(rg.x0, rg.y0, rg.x1, rg.y1));
                List<Box> ls = byBlock.get(bi);
                Collections.sort(ls, new Comparator<Box>() {
                    @Override
                    public int compare(Box a, Box b) {
                        if (a.cy != b.cy) return a.cy < b.cy ? -1 : 1;
                        return a.cx < b.cx ? -1 : (a.cx == b.cx ? 0 : 1);
                    }
                });
                int bi2 = ps.blocks.size() - 1;
                OrtSession sess = rec;
                String inName = recInput;
                if (fast) {
                    OrtSession f = fastRec();
                    if (f != null && recFastInput != null) { sess = f; inName = recFastInput; }
                }
                for (Box b : ls) {
                    String t = null;
                    try {
                        t = recognizeBoxWith(work, b, sess, inName, sess == recFast ? keysFast : keys);
                    } catch (Throwable e) {
                        lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                    if (t == null) continue;
                    t = t.trim();
                    if (!keepText(t)) continue;
                    if (wm != null) {
                        try {
                            if (wm.isWatermark(t, b.cx - b.w / 2f, b.cy - b.h / 2f, b.w, b.h)) continue;
                        } catch (Throwable ignore) {
                        }
                    }
                    PageStruct.Line ln = new PageStruct.Line();
                    ln.x0 = b.cx - b.w / 2f;
                    ln.y0 = b.cy - b.h / 2f;
                    ln.x1 = b.cx + b.w / 2f;
                    ln.y1 = b.cy + b.h / 2f;
                    ln.text = t;
                    ln.block = bi2;
                    ps.lines.add(ln);
                }
            }
            return ps;
        } finally {
            if (owned != null && !owned.isRecycled()) owned.recycle();
        }
    }

    /** 同一行里两段文字直接相接时，若两侧都是西文字符，补一个空格；
     *  中文之间不补，避免"你好 世界"。 */
    private static boolean needSpace(StringBuilder out, String next) {
        if (out.length() == 0 || next.isEmpty()) return false;
        char a = out.charAt(out.length() - 1);
        char b = next.charAt(0);
        if (a == ' ' || b == ' ') return false;
        return isWordChar(a) && isWordChar(b);
    }

    private static boolean isWordChar(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static float medianHeight(java.util.List<LayoutDetector.Region> rs) {
        int n = rs.size();
        if (n == 0) return 0;
        float[] hs = new float[n];
        for (int i = 0; i < n; i++) hs[i] = rs.get(i).y1 - rs.get(i).y0;
        java.util.Arrays.sort(hs);
        return hs[n / 2];
    }

    private String assembleByLayout(Bitmap work, List<Box> rows, List<LayoutDetector.Region> regions,
                                    WatermarkFilter.Session wm) {
        int pageW = work.getWidth();
        int n = regions.size();
        if (n < 2 || rows == null || rows.isEmpty()) return null;

        mergeBlocks(regions, pageW);
        dedupeBlocks(regions);
        n = regions.size();

        List<List<Box>> byBlock = new ArrayList<>();
        for (int i = 0; i < n; i++) byBlock.add(new ArrayList<Box>());
        int skipped = 0;

        // 每一行归到它落在的那个区块；落在区块外就归最近的区块，但太远的不归
        for (Box b : rows) {
            if (inFigure(regions, b, pageW, work.getHeight())) { skipped++; continue; }   // 图片里的字不算正文
            int best = -1;
            float bestArea = Float.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                LayoutDetector.Region r = regions.get(i);
                if (b.cx >= r.x0 && b.cx <= r.x1 && b.cy >= r.y0 && b.cy <= r.y1) {
                    float a = r.w() * r.h();
                    if (a < bestArea) { bestArea = a; best = i; }
                }
            }
            if (best < 0) {
                float limit = pageW * 0.10f;
                float bd = Float.MAX_VALUE;
                for (int i = 0; i < n; i++) {
                    LayoutDetector.Region r = regions.get(i);
                    float dx = Math.max(0, Math.max(r.x0 - b.cx, b.cx - r.x1));
                    float dy = Math.max(0, Math.max(r.y0 - b.cy, b.cy - r.y1));
                    float d = dx * dx + dy * dy;
                    if (d < bd) { bd = d; best = i; }
                }
                if (bd > limit * limit) best = -1;
            }
            if (best >= 0) byBlock.get(best).add(b);
        }

        int[] order = ReadingOrder.orderByColumns(regions, pageW);

        StringBuilder out = new StringBuilder();
        boolean has = false;
        float lastY = -1e9f, lastH = 20;
        int lastBlk = -1;
        float lastX0 = 0, lastX1 = 0;
        int empty = 0;

        for (int oi = 0; oi < order.length && oi < n; oi++) {
            int bi = order[oi];
            LayoutDetector.Region rg = regions.get(bi);
            List<Box> ls = byBlock.get(bi);

            // 这张区块是表格的话，按格子读，一行一行念清楚哪个数属于哪一列
            String tbl = readTable(work, rg);
            if (tbl != null) {
                if (out.length() > 0) out.append('\n');
                out.append(tbl);
                has = true;
                lastBlk = -1;
                continue;
            }

            Collections.sort(ls, new Comparator<Box>() {
                @Override
                public int compare(Box a, Box b) {
                    if (a.cy != b.cy) return a.cy < b.cy ? -1 : 1;
                    return a.cx < b.cx ? -1 : (a.cx == b.cx ? 0 : 1);
                }
            });

            for (int k = 0; k < ls.size(); k++) {
                Box b = ls.get(k);
                String t = null;
                try {
                    t = recognizeBox(work, b);
                } catch (Throwable e) {
                    lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                }
                if (t == null) { empty++; continue; }
                t = t.trim();
                if (!keepText(t)) { empty++; continue; }
                if (wm != null) {
                    try {
                        if (wm.isWatermark(t, b.cx - b.w / 2f, b.cy - b.h / 2f, b.w, b.h)) {
                            continue;                       // 每页都有的水印，不念
                        }
                    } catch (Throwable ignore) {
                    }
                }

                float y0 = b.cy - b.h / 2f;
                if (bi != lastBlk && has) {
                    float ox = Math.min(lastX1, b.cx + b.w / 2f) - Math.max(lastX0, b.cx - b.w / 2f);
                    float minW = Math.min(lastX1 - lastX0, b.w);
                    boolean disjoint = ox < 0.3f * minW;
                    boolean jump = (y0 - lastY) > lastH * 1.5f;
                    if (endsSentence(out) || jump || disjoint) {
                        // 同一栏、上一句还没收尾、间距又不大：只是版面模型把一段切成了几块，接回整段
                        if (!continuesBlock(out, t, ox > 0.55f * minW, y0 - lastY, lastH)) out.append('\n');
                    }
                } else if (bi == lastBlk && has) {
                    if ((y0 - lastY) > lastH * 1.15f) out.append('\n');
                }
                if (has && needSpace(out, t)) out.append(' ');
                out.append(t);
                has = true;
                lastBlk = bi;
                lastY = y0;
                lastH = Math.max(12, b.h);
                lastX0 = b.cx - b.w / 2f;
                lastX1 = b.cx + b.w / 2f;
            }
        }
        // 整页几乎都被当成图片，正文所剩无几：说明这一页的版式判定偏了，退回不过滤再认一遍
        if (skipped >= 5 && out.toString().trim().length() < 25 && skipFigureText) {
            try {
                skipFigureText = false;
                return assembleByLayout(work, rows, regions, wm);
            } finally {
                skipFigureText = true;
            }
        }
        if (empty > 0 && out.length() > 0) lastError = "这页有 " + empty + " 处未识别出文字";
        return out.toString();
    }

    /**
     * 版面模型会把一栏正文切成好几截，一截只有两三行。
     * 同一栏、宽度差不多、上下挨着的几截并回一整段，段落才不会被切碎。
     * 标题比正文矮得多，宽度也差一截，所以不会被并进正文里。
     */
    /** 版面模型对同一块区域常吐好几个重叠框（类别不同、边界略有差别），
     *  按重叠度合并，否则同一段话会被念两遍 */
    private void dedupeBlocks(List<LayoutDetector.Region> bs) {
        List<LayoutDetector.Region> kept = new ArrayList<>();
        List<LayoutDetector.Region> sorted = new ArrayList<>(bs);
        Collections.sort(sorted, new Comparator<LayoutDetector.Region>() {
            @Override
            public int compare(LayoutDetector.Region a, LayoutDetector.Region b) {
                float aa = a.w() * a.h(), bb = b.w() * b.h();
                return aa > bb ? -1 : (aa == bb ? 0 : 1);
            }
        });
        for (LayoutDetector.Region r : sorted) {
            boolean merged = false;
            for (LayoutDetector.Region o : kept) {
                if (iou(r, o) > 0.45f) {
                    o.x0 = Math.min(o.x0, r.x0);
                    o.y0 = Math.min(o.y0, r.y0);
                    o.x1 = Math.max(o.x1, r.x1);
                    o.y1 = Math.max(o.y1, r.y1);
                    o.score = Math.max(o.score, r.score);
                    merged = true;
                    break;
                }
            }
            if (!merged) kept.add(r);
        }
        bs.clear();
        bs.addAll(kept);
    }

    private float iou(LayoutDetector.Region a, LayoutDetector.Region b) {
        float x0 = Math.max(a.x0, b.x0), y0 = Math.max(a.y0, b.y0);
        float x1 = Math.min(a.x1, b.x1), y1 = Math.min(a.y1, b.y1);
        if (x1 <= x0 || y1 <= y0) return 0f;
        float in = (x1 - x0) * (y1 - y0);
        return in / (a.w() * a.h() + b.w() * b.h() - in);
    }

    /**
     * 跳过图片内文字。版面模型判为图片的区块，里面的字多为网页截图、软件界面、
     * 整版广告的零碎文字，混进正文会念成串不成的词组。开关在阅读设置里，关掉即恢复。
     */
    public static boolean skipFigureText = true;

    private boolean inFigure(List<LayoutDetector.Region> regs, Box b, int pageW, int pageH) {
        if (!skipFigureText) return false;
        float pageArea = pageW * pageH;
        for (LayoutDetector.Region r : regs) {
            if (r.cls != 3) continue;                       // 3 = figure
            if (r.w() * r.h() < pageArea * 0.02f) continue;      // 小图标不参与，免得误伤正文
            if (r.w() * r.h() > pageArea * 0.60f) continue;      // 整页几乎都是图，多半是扫描页被认成图，不能整页丢
            if (b.cx >= r.x0 && b.cx <= r.x1 && b.cy >= r.y0 && b.cy <= r.y1) return true;
        }
        return false;
    }

    private void mergeBlocks(List<LayoutDetector.Region> bs, int pageW) {
        for (int round = 0; round < 3; round++) {
            Collections.sort(bs, new Comparator<LayoutDetector.Region>() {
                @Override
                public int compare(LayoutDetector.Region a, LayoutDetector.Region b) {
                    if (a.y0 != b.y0) return a.y0 < b.y0 ? -1 : 1;
                    return a.x0 < b.x0 ? -1 : (a.x0 == b.x0 ? 0 : 1);
                }
            });
            List<LayoutDetector.Region> out = new ArrayList<>();
            float maxGap = Math.max(12f, pageW * 0.02f);
            for (LayoutDetector.Region b : bs) {
                boolean done = false;
                for (LayoutDetector.Region o : out) {
                    float wb = b.w(), wo = o.w();
                    float hb = b.h(), ho = o.h();
                    if (wb <= 0 || wo <= 0 || hb <= 0 || ho <= 0) continue;
                    float wmin = Math.min(wb, wo);
                    float hmin = Math.min(hb, ho);
                    boolean wok = Math.abs(wb - wo) < 0.20f * wmin;
                    boolean xok = Math.abs(b.x0 - o.x0) < 0.15f * wmin;
                    boolean hok = Math.max(hb, ho) / hmin < 3.0f;
                    float gap = Math.min(Math.abs(b.y0 - o.y1),
                            Math.min(Math.abs(o.y0 - b.y1), Math.abs(b.y0 - o.y0)));
                    if (wok && xok && hok && gap < maxGap) {
                        o.x0 = Math.min(o.x0, b.x0);
                        o.y0 = Math.min(o.y0, b.y0);
                        o.x1 = Math.max(o.x1, b.x1);
                        o.y1 = Math.max(o.y1, b.y1);
                        o.score = Math.max(o.score, b.score);
                        done = true;
                        break;
                    }
                }
                if (!done) out.add(b);
            }
            bs.clear();
            bs.addAll(out);
        }
    }

    /** 区块里若有格线，逐格识别；返回 null 表示这不是表格 */
    private String readTable(Bitmap work, LayoutDetector.Region rg) {
        // 窄块不判表格：一栏正文里凑出的"格线"最容易被误判，宁可当正文读
        if (rg.w() < work.getWidth() * 0.30f) return null;
        TableDetector.Grid g;
        try {
            g = TableDetector.find(work, (int) rg.x0, (int) rg.y0, (int) rg.x1, (int) rg.y1);
        } catch (Throwable e) {
            return null;
        }
        if (g == null || g.rows() < 1 || g.cols() < 2) return null;

        StringBuilder sb = new StringBuilder();
        sb.append("表格，").append(g.rows()).append(" 行 ").append(g.cols()).append(" 列");
        int filled = 0;
        for (int r = 0; r < g.rows(); r++) {
            String line = "";
            for (int c = 0; c < g.cols(); c++) {
                int cx0 = g.lineX[c], cx1 = g.lineX[c + 1];
                int cy0 = g.lineY[r], cy1 = g.lineY[r + 1];
                if (cx1 - cx0 < 8 || cy1 - cy0 < 6) continue;
                Box b = new Box();
                b.cx = (cx0 + cx1) / 2f;
                b.cy = (cy0 + cy1) / 2f;
                b.w = cx1 - cx0;
                b.h = cy1 - cy0;
                String t = null;
                try {
                    t = recognizeCell(work, b);
                } catch (Throwable ignore) {
                }
                if (t == null) continue;
                t = t.trim();
                if (!keepText(t)) continue;
                if (line.length() > 0) line += "，";
                line += t;
                filled++;
            }
            if (line.length() > 0) sb.append('\n').append("第").append(r + 1).append("行：").append(line);
        }
        return filled > 0 ? sb.toString() : null;
    }

    /** 格子里的字要留一点白，留太少会贴着格线被当成符号读进去 */
    private String recognizeCell(Bitmap src, Box b) throws Exception {
        int padX = Math.max(4, Math.round(b.h * 0.125f));
        int padY = Math.max(3, Math.round(b.h * 0.08f));
        int cw = (int) b.w + padX * 2;
        int ch = (int) b.h + padY * 2;
        if (cw < 6 || ch < 6) return "";
        int left = clamp((int) (b.cx - cw / 2f), 0, Math.max(0, src.getWidth() - 1));
        int top = clamp((int) (b.cy - ch / 2f), 0, Math.max(0, src.getHeight() - 1));
        int w2 = Math.min(cw, src.getWidth() - left);
        int h2 = Math.min(ch, src.getHeight() - top);
        if (w2 < 6 || h2 < 6) return "";
        Bitmap crop = Bitmap.createBitmap(src, left, top, w2, h2);
        int rh = 48;
        int rw = Math.max(16, Math.min(1600, (int) (rh * crop.getWidth() / (float) Math.max(1, crop.getHeight()))));
        Bitmap resized = Bitmap.createScaledBitmap(crop, rw, rh, true);
        crop.recycle();
        try {
            float[] data = toTensorInput(resized, rw, rh, new float[]{0.5f, 0.5f, 0.5f},
                    new float[]{0.5f, 0.5f, 0.5f});
            float[][][] out;
            try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, rh, rw});
                 OrtSession.Result r = rec.run(Collections.singletonMap(recInput, in))) {
                out = (float[][][]) r.get(0).getValue();
            }
            return ctc(out[0], keys);
        } finally {
            resized.recycle();
        }
    }

    /** 识别碎片过滤：太短又没有汉字的多半是装饰、图注残渣 */
    private static boolean keepText(String t) {
        if (t == null) return false;
        if (t.isEmpty()) return false;
        int han = 0, alnum = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch >= 0x4e00 && ch <= 0x9fff) han++;
            else if (Character.isLetterOrDigit(ch)) alnum++;
        }
        if (t.length() < 3 && han == 0) return false;
        if (han == 0 && alnum < t.length() * 0.5f) return false;
        if (boilerplate(t)) return false;
        return true;
    }

    /**
     * 版式套话：微博账号、网址、责编美编组版这类署名行。
     * 每页都有、和正文无关，念出来只会打断，逐条正则清掉。
     */
    private static boolean boilerplate(String t) {
        if (t == null) return false;
        String s = t.trim();
        if (s.isEmpty()) return false;
        // @开头的短行是互动栏口、微博账号，不是正文
        if (s.startsWith("@") && s.length() <= 24) return true;
        String low = s.toLowerCase();
        if (s.length() <= 80 && (low.contains("http://") || low.contains("https://")
                || low.contains("www.") || low.contains("t.sina") || low.contains("t.qq"))) {
            return true;
        }
        // 责编|黄旭 美编|黄莹 组版|向海蓉 责校|杨志刚
        if (s.matches("^[^。，；]{0,8}(责编|美编|组版|责校|校对|主编|本期编辑)[|｜:：].*")) return true;
        return false;
    }

    /**
     * 相邻两块是不是同一段话被切开了。
     * 条件是同一栏、上一句停在逗号分号这类软收尾、下一块接的是小写字母或连接符号，且间距不到三行。
     * 标题以汉字收尾，不会被并进来。
     */
    private static boolean continuesBlock(StringBuilder sb, String next, boolean sameColumn,
                                          float gap, float lastH) {
        if (!sameColumn || sb == null || sb.length() == 0 || next == null || next.isEmpty()) return false;
        if (gap > lastH * 2.5f) return false;
        char last = sb.charAt(sb.length() - 1);
        if ("，、；：,;".indexOf(last) < 0) return false;
        char first = next.charAt(0);
        if ("，。、；：)]）".indexOf(first) >= 0) return true;
        if (Character.isLowerCase(first) || Character.isDigit(first)) return true;
        // 汉字开头的续句只在行距紧贴时才算接排，避免把标题并进上一段
        return Character.isIdeographic(first) && gap <= lastH * 1.6f;
    }

    private static boolean endsSentence(StringBuilder sb) {
        if (sb == null || sb.length() == 0) return true;
        char c = sb.charAt(sb.length() - 1);
        return "。！？：；”』）】》…".indexOf(c) >= 0;
    }

    private static Bitmap rotate(Bitmap src, int degrees) {
        if (degrees == 0) return null;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
    }

    /** 检测框绝大多数是竖长条，说明文字行是竖的，整页方向不对 */
    /** 识别出来的这一小段是不是页码：纯数字、贴着上下页边、还很短 */
    private static boolean isPageNumber(String t, Box b, int pageH, int pageW) {
        if (t == null) return false;
        String s = t.trim().replace(" ", "");
        if (s.isEmpty() || s.length() > 4) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        if (b.w > pageW * 0.2f) return false;
        float cy = b.cy;
        return cy < pageH * 0.08f || cy > pageH * 0.92f;
    }

    private static boolean mostlyVertical(List<Box> boxes) {
        if (boxes == null || boxes.size() < 8) return false;
        int vert = 0;
        for (Box b : boxes) if (b.h > b.w * 1.8f) vert++;
        return vert > boxes.size() * 0.7f;
    }

    /** 同一行被切成几块的情况合回一行 */
    private List<Box> mergeRows(List<Box> boxes) {
        int n = boxes.size();
        if (n < 2) return boxes;
        float[] cx = new float[n];
        float[] cy = new float[n];
        float[] w = new float[n];
        float[] h = new float[n];
        for (int i = 0; i < n; i++) {
            Box b = boxes.get(i);
            cx[i] = b.cx;
            cy[i] = b.cy;
            w[i] = b.w;
            h[i] = b.h;
        }
        int[] leader = BoxMerge.merge(cx, cy, w, h);
        List<Box> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (leader[i] != i) continue;
            float x0 = 1e9f, x1 = -1e9f, y0 = 1e9f, y1 = -1e9f;
            for (int j = 0; j < n; j++) {
                if (leader[j] != i) continue;
                Box b = boxes.get(j);
                x0 = Math.min(x0, b.cx - b.w / 2f);
                x1 = Math.max(x1, b.cx + b.w / 2f);
                y0 = Math.min(y0, b.cy - b.h / 2f);
                y1 = Math.max(y1, b.cy + b.h / 2f);
            }
            Box nb = new Box();
            nb.cx = (x0 + x1) / 2f;
            nb.cy = (y0 + y1) / 2f;
            nb.w = x1 - x0;
            nb.h = y1 - y0;
            nb.angle = boxes.get(i).angle;
            out.add(nb);
        }
        return out;
    }

    // ---------------- 检测 ----------------

    /** 长截图按纵向切块分别检测：整幅缩到 1600 会把字抹得只剩几个像素，一块都检测不到 */
    private List<Box> detect(Bitmap src) throws Exception {
        int W = src.getWidth(), H = src.getHeight();
        if (H <= W * 3) return detectOne(src);

        List<Box> out = new ArrayList<>();
        int tileH = Math.max(600, W * 2);
        int step = Math.max(1, tileH - tileH / 8);
        int total = 0;
        for (int y0 = 0; y0 < H; y0 += step) total++;
        int done = 0;
        for (int y0 = 0; y0 < H; y0 += step) {
            done++;
            int y1 = Math.min(H, y0 + tileH);
            Bitmap sub;
            try {
                sub = Bitmap.createBitmap(src, 0, y0, W, y1 - y0);
            } catch (Throwable t) {
                break;
            }
            List<Box> part;
            try {
                part = detectOne(sub);
            } finally {
                sub.recycle();
            }
            report("检测", done, total);
            for (Box b : part) {
                float ny = b.cy + y0;
                boolean dup = false;
                for (Box e : out) {
                    if (Math.abs(e.cx - b.cx) < 12 && Math.abs(e.cy - ny) < 18) {
                        dup = true;
                        break;
                    }
                }
                if (dup) continue;
                b.cy = ny;
                out.add(b);
            }
            if (y1 >= H) break;
        }
        return out;
    }

    private List<Box> detectOne(Bitmap src) throws Exception {
        // 整页放大到 1600 再找字：页面本身按 2000 渲染，缩到 1600 既保细节又不至于太慢
        int maxSide = 1600;
        float scale = Math.min(1f, maxSide / (float) Math.max(src.getWidth(), src.getHeight()));
        int w = Math.max(32, (((int) (src.getWidth() * scale)) / 32) * 32);
        int h = Math.max(32, (((int) (src.getHeight() * scale)) / 32) * 32);

        Bitmap scaled = Bitmap.createScaledBitmap(src, w, h, true);
        float[] data = toTensorInput(scaled, w, h, new float[]{0.485f, 0.456f, 0.406f},
                new float[]{0.229f, 0.224f, 0.225f});
        float[][] map;
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, h, w});
             OrtSession.Result r = det.run(Collections.singletonMap(detInput, in))) {
            float[][][][] o = (float[][][][]) r.get(0).getValue();
            map = o[0][0];
        } finally {
            scaled.recycle();
        }

        int W = w, H = h;
        float sx = src.getWidth() / (float) W;
        float sy = src.getHeight() / (float) H;
        int srcH = src.getHeight();

        // 两档二值化。默认 0.3；手持斜拍、纸面偏灰或有反光的页面，整行概率会掉到 0.2 上下，
        // 0.3 一档往往只剩行尾几个短句（整页文字成片丢失）。放宽到 0.18 一般能整页救回，
        // 但噪声也会变多，所以只有在"框明显更多、抓到的概率质量明显更大、框没有糊成大块"
        // 三个条件同时成立时才采用放宽的那一档。
        List<Box> hi = collectBoxes(map, W, H, 0.30f, sx, sy, srcH);
        List<Box> lo = collectBoxes(map, W, H, 0.18f, sx, sy, srcH);
        if (lo.size() >= 8 && lo.size() > hi.size() * 1.4f
                && mass(map, lo, W, H, sx, sy) > mass(map, hi, W, H, sx, sy) * 1.15f
                && medianBoxH(lo) <= medianBoxH(hi) * 1.8f) {
            SelfCheck.report("检测放宽阈值：框 " + hi.size() + " → " + lo.size());
            return lo;
        }
        return hi;
    }

    /** 框里包住的概率质量，用来比较"哪一档抓到的文字更多" */
    private float mass(float[][] map, List<Box> boxes, int W, int H, float sx, float sy) {
        float sum = 0;
        for (Box b : boxes) {
            int x0 = Math.max(0, (int) ((b.cx - b.w / 2f) / sx));
            int x1 = Math.min(W - 1, (int) ((b.cx + b.w / 2f) / sx));
            int y0 = Math.max(0, (int) ((b.cy - b.h / 2f) / sy));
            int y1 = Math.min(H - 1, (int) ((b.cy + b.h / 2f) / sy));
            for (int y = y0; y <= y1; y++) {
                float[] row = map[y];
                for (int x = x0; x <= x1; x++) sum += row[x];
            }
        }
        return sum;
    }

    private static float medianBoxH(List<Box> boxes) {
        if (boxes.isEmpty()) return 0f;
        float[] hs = new float[boxes.size()];
        for (int i = 0; i < hs.length; i++) hs[i] = boxes.get(i).h;
        java.util.Arrays.sort(hs);
        return hs[hs.length / 2];
    }

    private List<Box> collectBoxes(float[][] map, int W, int H, float thresh,
                                   float sx, float sy, int srcH) {
        boolean[] hit = new boolean[W * H];
        for (int y = 0; y < H; y++) {
            float[] row = map[y];
            for (int x = 0; x < W; x++) hit[y * W + x] = row[x] > thresh;
        }
        List<Box> out = new ArrayList<>();
        boolean[] seen = new boolean[W * H];
        int[] stack = new int[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int p0 = y * W + x;
                if (!hit[p0] || seen[p0]) continue;
                int sp = 0;
                stack[sp++] = p0;
                seen[p0] = true;
                int count = 0;
                double sumX = 0, sumY = 0, sumXX = 0, sumYY = 0, sumXY = 0;
                int minX = x, maxX = x, minY = y, maxY = y;
                while (sp > 0) {
                    int p = stack[--sp];
                    int px = p % W, py = p / W;
                    count++;
                    sumX += px; sumY += py;
                    sumXX += (double) px * px; sumYY += (double) py * py; sumXY += (double) px * py;
                    if (px < minX) minX = px;
                    if (px > maxX) maxX = px;
                    if (py < minY) minY = py;
                    if (py > maxY) maxY = py;
                    for (int k = 0; k < 4; k++) {
                        int nx = px + (k == 0 ? 1 : k == 1 ? -1 : 0);
                        int ny = py + (k == 2 ? 1 : k == 3 ? -1 : 0);
                        if (nx < 0 || ny < 0 || nx >= W || ny >= H) continue;
                        int ni = ny * W + nx;
                        if (hit[ni] && !seen[ni]) {
                            seen[ni] = true;
                            if (sp < stack.length) stack[sp++] = ni;
                        }
                    }
                }
                // 以前是 14，句号、逗号、笔画少的字面积不够就被扔掉，整行读下来缺标点
                if (count < 5) continue;
                double mcx = sumX / count, mcy = sumY / count;
                double mu20 = sumXX / count - mcx * mcx;
                double mu02 = sumYY / count - mcy * mcy;
                double mu11 = sumXY / count - mcx * mcy;
                double theta = 0.5 * Math.atan2(2 * mu11, mu20 - mu02);
                if (theta > Math.PI / 4) theta -= Math.PI / 2;
                if (theta < -Math.PI / 4) theta += Math.PI / 2;

                Box b = new Box();
                b.cx = (minX + maxX) / 2f * sx;
                b.cy = (minY + maxY) / 2f * sy;
                b.w = (maxX - minX + 1) * sx;
                b.h = (maxY - minY + 1) * sy;
                b.angle = (float) theta;
                if (b.w < 8 || b.h < 6) continue;
                if (b.h > srcH * 0.25f) b.h = srcH * 0.12f;
                out.add(b);
            }
        }
        return out;
    }

    // ---------------- 识别 ----------------

    private String recognizeBox(Bitmap src, Box b) throws Exception {
        return recognizeBoxWith(src, b, rec, recInput, keys);
    }

    /** 这一行裁出来按 48 像素高送去识别时的宽度，用来给批处理分组 */
    private int rowWidth(Box b) {
        int padX = Math.max(6, Math.round(b.h * 0.28f));
        int padY = Math.max(4, Math.round(b.h * 0.20f));
        int cw = (int) b.w + padX * 2;
        int ch = (int) b.h + padY * 2;
        if (cw < 6 || ch < 6) return 0;
        return Math.max(16, Math.min(1600, (int) (48f * cw / (float) ch)));
    }

    /**
     * 按行批量识别。宽度相同的行合成一批送进模型，与逐行调用的输入完全一致，
     * 因此结果不变，只是省掉了重复的推理开销。批量失败的行回落到逐行识别。
     */
    private String[] recAll(Bitmap src, List<Box> boxes) {
        String[] out = new String[boxes.size()];
        if (boxes.isEmpty()) return out;
        java.util.LinkedHashMap<Integer, List<Integer>> groups = new java.util.LinkedHashMap<>();
        List<Integer> singles = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) {
            Box b = boxes.get(i);
            if (Math.abs(b.angle) > 0.05f) {
                singles.add(i);
                continue;
            }
            int rw = rowWidth(b);
            if (rw <= 0) {
                out[i] = "";
                continue;
            }
            List<Integer> g = groups.get(rw);
            if (g == null) {
                g = new ArrayList<>();
                groups.put(rw, g);
            }
            g.add(i);
        }
        int done = 0;
        final int total = boxes.size();
        // 第一次批处理时顺手和逐行结果对一遍：对不上就整页退回逐行，宁可慢也不许认错
        boolean batchTrusted = true;
        boolean checked = false;
        for (java.util.Map.Entry<Integer, List<Integer>> en : groups.entrySet()) {
            int rw = en.getKey();
            List<Integer> ids = en.getValue();
            for (int from = 0; from < ids.size(); from += 6) {
                int to = Math.min(ids.size(), from + 6);
                List<Integer> sub = ids.subList(from, to);
                String[] got = null;
                if (batchTrusted) {
                    try {
                        got = recBatch(src, boxes, sub, rw);
                    } catch (Throwable ignore) {
                        got = null;
                    }
                }
                if (got != null && !checked && sub.size() > 1) {
                    checked = true;
                    String[] one = new String[sub.size()];
                    boolean same = true;
                    for (int k = 0; k < sub.size(); k++) {
                        try {
                            one[k] = recognizeBox(src, boxes.get(sub.get(k)));
                        } catch (Throwable e) {
                            one[k] = null;
                        }
                        String a = got[k] == null ? "" : got[k].trim();
                        String b = one[k] == null ? "" : one[k].trim();
                        if (!a.equals(b)) same = false;
                    }
                    if (!same) {
                        batchTrusted = false;
                        got = one;
                    }
                }
                if (got != null) {
                    for (int k = 0; k < sub.size(); k++) out[sub.get(k)] = got[k];
                }
                done += sub.size();
                report("识别", done, total);
            }
        }
        for (int i : singles) {
            done++;
            report("识别", done, total);
        }
        return out;
    }

    /** 同宽的若干行一次推理，返回顺序与 ids 对应 */
    private String[] recBatch(Bitmap src, List<Box> boxes, List<Integer> ids, int rw) throws Exception {
        int n = ids.size();
        int rh = 48;
        float[] flat = new float[n * 3 * rh * rw];
        int at = 0;
        List<Bitmap> temps = new ArrayList<>();
        try {
            for (int k = 0; k < n; k++) {
                Box b = boxes.get(ids.get(k));
                int padX = Math.max(6, Math.round(b.h * 0.28f));
                int padY = Math.max(4, Math.round(b.h * 0.20f));
                int cw = (int) b.w + padX * 2;
                int ch = (int) b.h + padY * 2;
                int left = clamp((int) (b.cx - cw / 2f), 0, Math.max(0, src.getWidth() - 1));
                int top = clamp((int) (b.cy - ch / 2f), 0, Math.max(0, src.getHeight() - 1));
                int w2 = Math.min(cw, src.getWidth() - left);
                int h2 = Math.min(ch, src.getHeight() - top);
                Bitmap crop = Bitmap.createBitmap(src, left, top, Math.max(1, w2), Math.max(1, h2));
                Bitmap resized = Bitmap.createScaledBitmap(crop, rw, rh, true);
                crop.recycle();
                temps.add(resized);
                float[] d = toTensorInput(resized, rw, rh,
                        new float[]{0.5f, 0.5f, 0.5f}, new float[]{0.5f, 0.5f, 0.5f});
                System.arraycopy(d, 0, flat, at, d.length);
                at += d.length;
            }
            String[] res = new String[n];
            try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(flat),
                    new long[]{n, 3, rh, rw});
                 OrtSession.Result r = rec.run(Collections.singletonMap(recInput, in))) {
                OnnxTensor o = (OnnxTensor) r.get(0);
                long[] shape = o.getInfo().getShape();
                int steps = (int) shape[1];
                int cls = (int) shape[2];
                FloatBuffer fb = o.getFloatBuffer();
                float[] all = new float[n * steps * cls];
                fb.get(all);
                float[][] probs = new float[steps][cls];
                for (int k = 0; k < n; k++) {
                    int base = k * steps * cls;
                    for (int t2 = 0; t2 < steps; t2++) {
                        System.arraycopy(all, base + t2 * cls, probs[t2], 0, cls);
                    }
                    res[k] = ctc(probs, keys);
                }
            }
            return res;
        } finally {
            for (Bitmap t : temps) {
                if (t != null && !t.isRecycled()) t.recycle();
            }
        }
    }

    private String recognizeBoxWith(Bitmap src, Box b, OrtSession sess, String inName, String[] dict) throws Exception {
        // 检测框本身就比字略紧，再只加八像素，上下结构和标点会被切掉一截。
        // 按行高比例外扩，小字也能兜住。
        int padX = Math.max(6, Math.round(b.h * 0.28f));
        int padY = Math.max(4, Math.round(b.h * 0.20f));
        int cw = (int) b.w + padX * 2;
        int ch = (int) b.h + padY * 2;
        if (cw < 6 || ch < 6) return "";
        Bitmap crop;
        if (Math.abs(b.angle) > 0.05f) {
            crop = rotatedCrop(src, b, cw, ch);
        } else {
            int left = clamp((int) (b.cx - cw / 2f), 0, Math.max(0, src.getWidth() - 1));
            int top = clamp((int) (b.cy - ch / 2f), 0, Math.max(0, src.getHeight() - 1));
            int w2 = Math.min(cw, src.getWidth() - left);
            int h2 = Math.min(ch, src.getHeight() - top);
            crop = Bitmap.createBitmap(src, left, top, Math.max(1, w2), Math.max(1, h2));
        }
        int rh = 48;
        int rw = Math.max(16, Math.min(1600, (int) (rh * crop.getWidth() / (float) Math.max(1, crop.getHeight()))));
        Bitmap resized = Bitmap.createScaledBitmap(crop, rw, rh, true);
        crop.recycle();

        float[] data = toTensorInput(resized, rw, rh, new float[]{0.5f, 0.5f, 0.5f},
                new float[]{0.5f, 0.5f, 0.5f});
        float[][][] out;
        try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, rh, rw});
             OrtSession.Result r = sess.run(Collections.singletonMap(inName, in))) {
            out = (float[][][]) r.get(0).getValue();
        } finally {
            resized.recycle();
        }
        return ctc(out[0], dict);
    }

    private String recOne(Bitmap img, int rw, int rh) throws Exception {
        try {
            float[] data = toTensorInput(img, rw, rh, new float[]{0.5f, 0.5f, 0.5f},
                    new float[]{0.5f, 0.5f, 0.5f});
            float[][][] out;
            try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, rh, rw});
                 OrtSession.Result r = rec.run(Collections.singletonMap(recInput, in))) {
                out = (float[][][]) r.get(0).getValue();
            }
            if (out == null || out.length == 0 || out[0] == null) return "";
            return ctc(out[0], keys);
        } finally {
            img.recycle();
        }
    }

    private Bitmap rotatedCrop(Bitmap src, Box b, int cw, int ch) {
        Bitmap out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(Color.WHITE);
        Matrix m = new Matrix();
        m.setTranslate(-(b.cx - cw / 2f), -(b.cy - ch / 2f));
        m.postRotate((float) (-b.angle * 180.0 / Math.PI), cw / 2f, ch / 2f);
        c.drawBitmap(src, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private int classifyDirection(Bitmap src) {
        try {
            Bitmap small = Bitmap.createScaledBitmap(src, 192, 48, true);
            float[] data = toTensorInput(small, 192, 48, new float[]{0.5f, 0.5f, 0.5f},
                    new float[]{0.5f, 0.5f, 0.5f});
            small.recycle();
            float[][] out;
            try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, 48, 192});
                 OrtSession.Result r = cls.run(Collections.singletonMap(clsInput, in))) {
                float[][][] o = (float[][][]) r.get(0).getValue();
                out = o[0];
            }
            if (out != null && out.length > 0 && out[0].length >= 2) {
                return out[0][1] > out[0][0] ? 180 : 0;
            }
        } catch (Throwable ignore) {
        }
        return 0;
    }

    private String ctc(float[][] probs, String[] dict) {
        if (dict == null) return "";
        StringBuilder sb = new StringBuilder();
        int last = -1;
        for (float[] step : probs) {
            int best = 0;
            for (int i = 1; i < step.length; i++) if (step[i] > step[best]) best = i;
            if (best > 0 && best != last) {
                int k = best - 1;
                if (k >= 0 && k < dict.length) {
                    String ch = dict[k];
                    if (ch != null) sb.append(ch);
                }
            }
            last = best;
        }
        return sb.toString();
    }

    private float[] toTensorInput(Bitmap bmp, int w, int h, float[] mean, float[] std) {
        float[] out = new float[3 * w * h];
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int plane = w * h;
        for (int i = 0; i < plane; i++) {
            int c = px[i];
            out[i] = ((Color.red(c) / 255f) - mean[0]) / std[0];
            out[plane + i] = ((Color.green(c) / 255f) - mean[1]) / std[1];
            out[2 * plane + i] = ((Color.blue(c) / 255f) - mean[2]) / std[2];
        }
        return out;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static byte[] readAsset(Context c, String path) throws IOException {
        InputStream in = c.getAssets().open(path);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }

    private static String[] readKeys(Context c, String path) throws IOException {
        BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getAssets().open(path), "UTF-8"));
        List<String> list = new ArrayList<>();
        String line;
        while ((line = r.readLine()) != null) list.add(line);
        r.close();
        // 字典行数就是模型去掉 blank 之后的类别数，末尾不要再补东西，
        // 补上去的那一项没有任何输出类别跟它对应
        return list.toArray(new String[0]);
    }
}
