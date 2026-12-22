package com.zz.reader.pro.core;

import android.graphics.Bitmap;

/**
 * 识别前的卷曲页展平适配层：Bitmap 进出，算法在 {@link DewarpCore}。
 * 判定不是卷曲页、或展平后墨迹没有更集中时返回 null，调用方原样使用原图。
 */
public final class PageDewarp {

    /** 设置里可关；默认开，与桌面版一致 */
    public static volatile boolean enabled = true;
    /** 最近一次判定结果，供自检日志查看 */
    public static volatile String lastReport = "";

    private PageDewarp() {
    }

    public static Bitmap dewarp(Bitmap src) {
        if (!enabled || src == null || src.isRecycled()) return null;
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w < 120 || h < 120 || w > 12000 || h > 12000) return null;

            // 太大先缩到长边 2400 再分析，避免数组过大；OCR 本来也按这个量级取像素
            int maxSide = 2400;
            int big = Math.max(w, h);
            Bitmap work = src;
            Bitmap owned = null;
            if (big > maxSide) {
                float sc = maxSide / (float) big;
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
            int[] gray = new int[w * h];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                gray[i] = (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150
                        + (c & 0xFF) * 29) >> 8;
            }

            DewarpCore.Report rep = new DewarpCore.Report();
            float[] map = DewarpCore.mapY(gray, w, h, rep);
            lastReport = rep.toString();
            if (map == null) {
                if (owned != null && !owned.isRecycled()) owned.recycle();
                return null;
            }

            // 按重映射场纵向双线性采样，保留原来的颜色（水印过滤与插图判断都还认得出）
            int[] out = new int[w * h];
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    float my = map[row + x];
                    if (my < 0f) my = 0f;
                    if (my > h - 1) my = h - 1;
                    int y0 = (int) my;
                    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
                    float t = my - y0;
                    int c0 = px[y0 * w + x];
                    int c1 = px[y1 * w + x];
                    int a = (int) (((c0 >>> 24) & 0xFF) * (1 - t) + ((c1 >>> 24) & 0xFF) * t);
                    int r = (int) (((c0 >> 16) & 0xFF) * (1 - t) + ((c1 >> 16) & 0xFF) * t);
                    int g = (int) (((c0 >> 8) & 0xFF) * (1 - t) + ((c1 >> 8) & 0xFF) * t);
                    int b = (int) ((c0 & 0xFF) * (1 - t) + (c1 & 0xFF) * t);
                    out[row + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            }

            Bitmap flat = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            flat.setPixels(out, 0, w, 0, 0, w, h);
            if (owned != null && !owned.isRecycled()) owned.recycle();
            return flat;
        } catch (Throwable e) {
            lastReport = "展平异常：" + e.getClass().getSimpleName();
            return null;
        }
    }
}
