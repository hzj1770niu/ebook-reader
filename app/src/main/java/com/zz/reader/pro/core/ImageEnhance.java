package com.zz.reader.pro.core;

import android.graphics.Bitmap;

/**
 * 拍照识字的预处理：把"打光不均匀、纸黄、字发灰"的照片先整干净再交给 OCR。
 * 做法是先去低频背景（缩小再放大当模糊背景），再按亮度直方图裁剪拉伸，
 * 文字边缘的明暗差被拉大，识别率会高一些，同时不会像二值化那样把浅色的字抹掉。
 */
public final class ImageEnhance {

    private ImageEnhance() {
    }

    /** 返回处理后的图；任何一步出问题都退回原图，绝不让预处理把认字搞挂 */
    public static Bitmap forOcr(Bitmap src) {
        if (src == null || src.isRecycled()) return src;
        try {
            int sw = src.getWidth();
            int sh = src.getHeight();
            if (sw < 8 || sh < 8) return src;

            // 1) 尺寸：太小放大（字太小认不出），太大缩小（省时间）
            int minSide = 1200;
            int maxSide = 2000;
            float scale = 1f;
            int big = Math.max(sw, sh);
            if (big < minSide) scale = minSide / (float) big;
            else if (big > maxSide) scale = maxSide / (float) big;
            int w = Math.max(8, (int) (sw * scale));
            int h = Math.max(8, (int) (sh * scale));
            Bitmap work;
            if (w == sw && h == sh) {
                work = src.copy(Bitmap.Config.ARGB_8888, true);
            } else {
                work = Bitmap.createScaledBitmap(src, w, h, true);
                if (work == null) return src;
                work = work.copy(Bitmap.Config.ARGB_8888, true);
            }
            if (work == null) return src;

            int[] px = new int[w * h];
            work.getPixels(px, 0, w, 0, 0, w, h);

            // 2) 低频背景：缩到 1/16 再放大回来，当作这一片纸的亮度
            int bw = Math.max(1, w / 16);
            int bh = Math.max(1, h / 16);
            Bitmap tiny = Bitmap.createScaledBitmap(work, bw, bh, true);
            int[] bp = new int[bw * bh];
            tiny.getPixels(bp, 0, bw, 0, 0, bw, bh);
            tiny.recycle();

            // 3) 去背景：纸的底色被压平，字和底之间的差被放大
            final float gain = 1.9f;
            for (int y = 0; y < h; y++) {
                float fy = y * (bh - 1) / (float) Math.max(1, h - 1);
                int y0 = (int) fy;
                int y1 = Math.min(bh - 1, y0 + 1);
                float ty = fy - y0;
                for (int x = 0; x < w; x++) {
                    float fx = x * (bw - 1) / (float) Math.max(1, w - 1);
                    int x0 = (int) fx;
                    int x1 = Math.min(bw - 1, x0 + 1);
                    float tx = fx - x0;

                    float r0 = (bp[y0 * bw + x0] >> 16) & 0xFF;
                    float r1 = (bp[y0 * bw + x1] >> 16) & 0xFF;
                    float r2 = (bp[y1 * bw + x0] >> 16) & 0xFF;
                    float r3 = (bp[y1 * bw + x1] >> 16) & 0xFF;
                    float bgr = (r0 * (1 - tx) + r1 * tx) * (1 - ty) + (r2 * (1 - tx) + r3 * tx) * ty;

                    float g0 = (bp[y0 * bw + x0] >> 8) & 0xFF;
                    float g1 = (bp[y0 * bw + x1] >> 8) & 0xFF;
                    float g2 = (bp[y1 * bw + x0] >> 8) & 0xFF;
                    float g3 = (bp[y1 * bw + x1] >> 8) & 0xFF;
                    float bgg = (g0 * (1 - tx) + g1 * tx) * (1 - ty) + (g2 * (1 - tx) + g3 * tx) * ty;

                    float b0 = bp[y0 * bw + x0] & 0xFF;
                    float b1 = bp[y0 * bw + x1] & 0xFF;
                    float b2 = bp[y1 * bw + x0] & 0xFF;
                    float b3 = bp[y1 * bw + x1] & 0xFF;
                    float bgb = (b0 * (1 - tx) + b1 * tx) * (1 - ty) + (b2 * (1 - tx) + b3 * tx) * ty;

                    int c = px[y * w + x];
                    int r = 128 + (int) ((((c >> 16) & 0xFF) - bgr) * gain);
                    int g = 128 + (int) ((((c >> 8) & 0xFF) - bgg) * gain);
                    int b = 128 + (int) (((c & 0xFF) - bgb) * gain);
                    px[y * w + x] = 0xFF000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
                }
            }

            // 4) 亮度直方图裁剪拉伸：最亮最暗各切掉 2%，剩下的拉满
            int[] hist = new int[256];
            for (int c : px) {
                int l = (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150 + (c & 0xFF) * 29) >> 8;
                hist[l]++;
            }
            int total = w * h;
            int cut = (int) (total * 0.02);
            int lo = 0, hi = 255, acc = 0;
            for (int i = 0; i < 256; i++) {
                acc += hist[i];
                if (acc > cut) {
                    lo = i;
                    break;
                }
            }
            acc = 0;
            for (int i = 255; i >= 0; i--) {
                acc += hist[i];
                if (acc > cut) {
                    hi = i;
                    break;
                }
            }
            if (hi - lo >= 24) {
                float k = 255f / (hi - lo);
                int[] lut = new int[256];
                for (int i = 0; i < 256; i++) lut[i] = clamp((int) ((i - lo) * k));
                for (int i = 0; i < px.length; i++) {
                    int c = px[i];
                    px[i] = 0xFF000000 | (lut[(c >> 16) & 0xFF] << 16)
                            | (lut[(c >> 8) & 0xFF] << 8) | lut[c & 0xFF];
                }
            }

            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            out.setPixels(px, 0, w, 0, 0, w, h);
            return out;
        } catch (Throwable e) {
            return src;
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
