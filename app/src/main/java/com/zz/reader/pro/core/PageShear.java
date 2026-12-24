package com.zz.reader.pro.core;

import android.graphics.Bitmap;

/**
 * 识别前的"整页错切"校正适配层：Bitmap 进出，算法在 {@link ShearCore}。
 * 判定不成立、或校正后行墨迹没有明显更集中时返回 null，调用方原样使用原图。
 *
 * 与 {@link PageDewarp} 的分工：DewarpCore 治"行本身的弯曲"（要求行大体水平），
 * 这里治"整页斜拍 + 页边弧面"（行在左右两端高度差很大、卷曲判定不成立的那种页）。
 */
public final class PageShear {

    /** 设置里可关；默认开 */
    public static volatile boolean enabled = true;
    /** 最近一次判定结果，供自检日志查看 */
    public static volatile String lastReport = "";

    private PageShear() {
    }

    public static Bitmap dewarp(Bitmap src) {
        if (!enabled || src == null || src.isRecycled()) return null;
        lastReport = "";
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w < 200 || h < 200 || w > 12000 || h > 12000) return null;
            // OCR 页本身按 2000 像素量级渲染，超过 2400 先缩，省内存
            int maxSide = 2400;
            Bitmap work = src;
            Bitmap owned = null;
            if (Math.max(w, h) > maxSide) {
                float sc = maxSide / (float) Math.max(w, h);
                int nw = Math.max(8, Math.round(w * sc));
                int nh = Math.max(8, Math.round(h * sc));
                owned = Bitmap.createScaledBitmap(src, nw, nh, true);
                if (owned == null) return null;
                work = owned;
                w = nw;
                h = nh;
            }

            int[] px = new int[w * h];
            work.getPixels(px, 0, w, 0, 0, w, h);

            ShearCore.Report rep = new ShearCore.Report();
            float[] colDy = new float[w];
            if (!ShearCore.columnShift(px, w, h, colDy, rep)) {
                lastReport = String.format(java.util.Locale.US,
                        "错切判定不成立：%s amp=%.1f gain=%.3f",
                        rep.note, rep.amp, rep.gain);
                if (owned != null && !owned.isRecycled()) owned.recycle();
                return null;
            }

            int[] out = ShearCore.remap(px, w, h, colDy);
            Bitmap flat = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            flat.setPixels(out, 0, w, 0, 0, w, h);
            if (owned != null && !owned.isRecycled()) owned.recycle();
            lastReport = String.format(java.util.Locale.US,
                    "%s amp=%.1f gain=%.3f", rep.note, rep.amp, rep.gain);
            return flat;
        } catch (Throwable e) {
            lastReport = "错切校正异常：" + e.getClass().getSimpleName();
            return null;
        }
    }
}
