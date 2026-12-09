package com.zz.reader.pro.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * 版面分析：一次看整页，把页面切成区块（标题、正文、图片、表格等）。
 * 用 DocLayout-YOLO，输入 1024 的等比例填充图，输出若干个框。
 * 有了区块才知道报纸那种五栏拼版该先读哪一栏。
 */
public class LayoutDetector {

    private static LayoutDetector inst;

    public static synchronized void shutdown() {
        LayoutDetector d = inst;
        inst = null;
        if (d == null) return;
        try { d.ses.close(); } catch (Throwable ignore) {}
    }

    public static synchronized LayoutDetector get() throws Exception {
        if (inst == null) inst = new LayoutDetector();
        return inst;
    }

    /** 页面上的一个区块，坐标是原页面的像素 */
    public static class Region {
        public float x0, y0, x1, y1, score;
        public int cls;
        public float cx() { return (x0 + x1) / 2f; }
        public float cy() { return (y0 + y1) / 2f; }
        public float w() { return x1 - x0; }
        public float h() { return y1 - y0; }
    }

    /** 置信度下限：低于此值的框不再参与版面组装 */
    private static final float MIN_SCORE = 0.50f;
    /** 置信度低于此值、宽度又超过页宽六成的框，当作误判的通栏丢掉 */
    private static final float WIDE_LOW = 0.60f;

    private final OrtEnvironment env;
    private final OrtSession ses;
    private final String inName;

    private LayoutDetector() throws Exception {
        Context c = AppCtx.get();
        if (c == null) throw new Exception("没有应用上下文");
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setIntraOpNumThreads(2);
        ses = env.createSession(
                ModelAssets.prepare(c, "ocr/layout.onnx", "layout.onnx").getAbsolutePath(), opts);
        inName = ses.getInputNames().iterator().next();
    }

    public boolean isReady() {
        return ses != null;
    }

    /** 检测整页区块。任何一步出问题就返回空表，上层自动退回老的分栏办法。 */
    public List<Region> detect(Bitmap src) {
        List<Region> out = new ArrayList<>();
        if (src == null || src.isRecycled()) return out;
        final int S = 1024;
        Bitmap pad = null;
        try {
            int w0 = src.getWidth(), h0 = src.getHeight();
            if (w0 <= 0 || h0 <= 0) return out;
            float sc = Math.min(S / (float) w0, S / (float) h0);
            int nw = Math.max(1, (int) (w0 * sc));
            int nh = Math.max(1, (int) (h0 * sc));
            int dx = (S - nw) / 2;
            int dy = (S - nh) / 2;

            pad = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(pad);
            cv.drawColor(Color.rgb(114, 114, 114));
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            cv.drawBitmap(src, new Rect(0, 0, w0, h0), new Rect(dx, dy, dx + nw, dy + nh), p);

            float[] data = toTensor(pad, S);

            float[][] box;
            try (OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 3, S, S});
                 OrtSession.Result r = ses.run(Collections.singletonMap(inName, in))) {
                float[][][] o = (float[][][]) r.get(0).getValue();
                box = o[0];
            }
            if (box == null || box.length == 0) return out;

            float inv = 1f / sc;
            for (float[] b : box) {
                if (b == null || b.length < 6) continue;
                float x1 = b[0], y1 = b[1], x2 = b[2], y2 = b[3];
                float sc2 = b[4];
                int cl = (int) b[5];
                if (sc2 < MIN_SCORE) continue;
                Region g = new Region();
                g.x0 = Math.max(0, (Math.min(x1, x2) - dx) * inv);
                g.y0 = Math.max(0, (Math.min(y1, y2) - dy) * inv);
                g.x1 = Math.min(w0, (Math.max(x1, x2) - dx) * inv);
                g.y1 = Math.min(h0, (Math.max(y1, y2) - dy) * inv);
                g.score = sc2;
                g.cls = cl;
                if (g.x1 - g.x0 < 12 || g.y1 - g.y0 < 8) continue;
                // 低分又特别宽的框多半是把两栏并成一块的假通栏，直接丢
                if (sc2 < WIDE_LOW && g.x1 - g.x0 > w0 * 0.6f) continue;
                out.add(g);
            }
            nms(out, 0.40f);
            return out;
        } catch (Throwable e) {
            OcrEngine.lastError = "版面分析失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return new ArrayList<>();
        } finally {
            if (pad != null && !pad.isRecycled()) pad.recycle();
        }
    }

    private static void nms(List<Region> rs, float iouTh) {
        if (rs.size() < 2) return;
        Collections.sort(rs, new Comparator<Region>() {
            @Override
            public int compare(Region a, Region b) {
                return a.score < b.score ? 1 : (a.score == b.score ? 0 : -1);
            }
        });
        List<Region> keep = new ArrayList<>();
        for (Region a : rs) {
            boolean drop = false;
            for (Region k : keep) {
                if (a.cls == k.cls && iou(a, k) > iouTh) { drop = true; break; }
            }
            if (!drop) keep.add(a);
        }
        rs.clear();
        rs.addAll(keep);
    }

    private static float iou(Region a, Region b) {
        float x0 = Math.max(a.x0, b.x0), y0 = Math.max(a.y0, b.y0);
        float x1 = Math.min(a.x1, b.x1), y1 = Math.min(a.y1, b.y1);
        if (x1 <= x0 || y1 <= y0) return 0f;
        float inter = (x1 - x0) * (y1 - y0);
        float ua = a.w() * a.h() + b.w() * b.h() - inter;
        return ua <= 0 ? 0f : inter / ua;
    }

    /** 只做除以 255，不减均值不除方差，和模型训练时的预处理对齐 */
    private static float[] toTensor(Bitmap bmp, int s) {
        float[] out = new float[3 * s * s];
        int[] px = new int[s * s];
        bmp.getPixels(px, 0, s, 0, 0, s, s);
        int plane = s * s;
        for (int i = 0; i < plane; i++) {
            int c = px[i];
            out[i] = Color.red(c) / 255f;
            out[plane + i] = Color.green(c) / 255f;
            out[2 * plane + i] = Color.blue(c) / 255f;
        }
        return out;
    }

    private static byte[] readAsset(Context c, String path) throws IOException {
        InputStream in = c.getAssets().open(path);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return bos.toByteArray();
    }
}
