package com.zz.reader.pro.core;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.List;

/**
 * 找书页上那种有框线的表格：横线、竖线一交，就是一张格子网。
 * 只认几何，不认识字；拿到行线和列线交给识别去逐格读。
 * 装饰用的短横线、栏间空白线都不够长，会被滤掉。
 */
public class TableDetector {

    /** 一张表格的骨架：行线、列线各自的像素坐标 */
    public static class Grid {
        public int[] lineY;
        public int[] lineX;

        public int rows() { return Math.max(0, lineY.length - 1); }
        public int cols() { return Math.max(0, lineX.length - 1); }
    }

    /** 最短的线要占到区域宽/高的这个比例，防止把正文里的下划线当成格线 */
    private static final float MIN_LINE_RATIO = 0.85f;
    /** 线的绝对长度下限，小区域里的短横线不算 */
    private static final int MIN_LINE_LEN = 60;
    /** 相邻几个像素都算同一条线 */
    private static final int LINE_TOL = 4;
    /** 真的太表行距、列距是匀的；正文里凑出来的线忽宽忽窄，变异系数会很大 */
    private static final float MAX_CV = 0.45f;
    /** 书里的表不会太大，超出的多半是版面线 */
    private static final int MAX_ROWS = 25;
    private static final int MAX_COLS = 12;

    /**
     * 在指定区域内找表格骨架。找不到返回 null（不是表格，交给普通排版去读）。
     */
    public static Grid find(Bitmap page, int x0, int y0, int x1, int y1) {
        if (page == null || page.isRecycled()) return null;
        int pw = page.getWidth(), ph = page.getHeight();
        x0 = Math.max(0, x0); y0 = Math.max(0, y0);
        x1 = Math.min(pw, x1); y1 = Math.min(ph, y1);
        int w = x1 - x0, h = y1 - y0;
        if (w < 60 || h < 40) return null;

        int[] px;
        try {
            px = new int[w * h];
            page.getPixels(px, 0, w, x0, y0, w, h);
        } catch (Throwable e) {
            return null;
        }

        // 灰度二值：字和线都算黑
        byte[] bin = new byte[w * h];
        for (int i = 0; i < w * h; i++) {
            int c = px[i];
            int g = ((c >> 16 & 0xff) * 77 + (c >> 8 & 0xff) * 150 + (c & 0xff) * 29) >> 8;
            bin[i] = (byte) (g < 190 ? 1 : 0);
        }

        int minH = Math.max(MIN_LINE_LEN, (int) (w * MIN_LINE_RATIO));
        int minV = Math.max(MIN_LINE_LEN, (int) (h * MIN_LINE_RATIO));

        // 横线：逐行找最长的一段连续黑
        List<Integer> ys = new ArrayList<>();
        for (int y = 0; y < h; y++) {
            int base = y * w;
            int run = 0, best = 0;
            for (int x = 0; x < w; x++) {
                if (bin[base + x] != 0) {
                    run++;
                    if (run > best) best = run;
                } else {
                    run = 0;
                }
            }
            if (best >= minH) addLine(ys, y);
        }

        // 竖线：逐列找最长的一段连续黑
        List<Integer> xs = new ArrayList<>();
        for (int x = 0; x < w; x++) {
            int run = 0, best = 0;
            for (int y = 0; y < h; y++) {
                if (bin[y * w + x] != 0) {
                    run++;
                    if (run > best) best = run;
                } else {
                    run = 0;
                }
            }
            if (best >= minV) addLine(xs, x);
        }

        // 至少要两行两列才算一张表；一条孤零零的横线只是分隔线
        if (ys.size() < 3 || xs.size() < 3) return null;
        int rows = ys.size() - 1, cols = xs.size() - 1;
        if (rows > MAX_ROWS || cols > MAX_COLS) return null;
        // 格线得排得匀：正文里凑出来的"线"位置乱跳，方差一大就否掉
        if (cv(ys) > MAX_CV || cv(xs) > MAX_CV) return null;

        int[] ly = toArray(ys, x0 == 0 ? x0 : x0);   // 转成整页坐标
        int[] lx = toArray(xs, y0);
        Grid g = new Grid();
        g.lineY = offset(ly, y0);
        g.lineX = offset(lx, x0);
        return g;
    }

    private static void addLine(List<Integer> list, int v) {
        if (list.isEmpty() || v - list.get(list.size() - 1) > LINE_TOL) list.add(v);
    }

    /** 间距的变异系数：真表格接近 0，凑出来的线会很大 */
    private static float cv(List<Integer> vs) {
        int n = vs.size() - 1;
        if (n < 1) return 9f;
        float sum = 0f;
        for (int i = 1; i < vs.size(); i++) sum += (vs.get(i) - vs.get(i - 1));
        float mean = sum / n;
        if (mean <= 0.5f) return 9f;
        float var = 0f;
        for (int i = 1; i < vs.size(); i++) {
            float d = (vs.get(i) - vs.get(i - 1)) - mean;
            var += d * d;
        }
        var /= n;
        return (float) (Math.sqrt(var) / mean);
    }

    private static int[] toArray(List<Integer> list, int ignored) {
        int[] a = new int[list.size()];
        for (int i = 0; i < a.length; i++) a[i] = list.get(i);
        return a;
    }

    private static int[] offset(int[] a, int off) {
        int[] b = new int[a.length];
        for (int i = 0; i < a.length; i++) b[i] = a[i] + off;
        return b;
    }
}
