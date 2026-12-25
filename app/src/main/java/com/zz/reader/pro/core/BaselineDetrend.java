package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 卷曲页残余弯曲：减去"同一视觉行内框中心随横坐标变化的共同二次趋势"。
 *
 * 书页卷曲或斜拍时，一行文字的左右两端纵坐标不同，行中心是一条弧线；
 * 按中心纵坐标排序就会把上行右端和下行左端混在一起，出现错行、串行。
 * 这里先在粗分的视觉行内取"框中心纵坐标相对该行中位纵坐标的残差"，
 * 对所有残差拟合一条共同的二次曲线 f(x)，再把每个框的纵坐标减去 f(x)。
 * 正常页 f(x) 幅度极小，低于阈值直接返回空，不改变既有行序。
 *
 * 与桌面端 moxiang_core._baseline_detrend 同一套判据：拟合样本横坐标只覆盖
 * 部分行，外推到全图时二次项会发散，必须把自变量夹回拟合区间；幅度超过
 * 半行距、或校正后把原本单调的行序拧出大量逆序，说明拟合到的是斜拍整体
 * 倾斜而不是书页弯曲，一律放弃校正，保留原始纵坐标。
 */
public final class BaselineDetrend {

    private BaselineDetrend() {
    }

    /**
     * @param cx 每个框中心横坐标
     * @param cy 每个框中心纵坐标
     * @param h  每个框高度
     * @return 每个框纵坐标应减掉的量；判定不成立时返回 null，调用方原样使用
     */
    public static float[] offsets(float[] cx, float[] cy, float[] h) {
        int n = cx.length;
        if (n < 8) return null;

        float[] heights = new float[n];
        for (int i = 0; i < n; i++) heights[i] = h[i];
        Arrays.sort(heights);
        float medH = median(heights, heights.length);
        if (medH <= 0) medH = 20f;

        // 1) 按中心纵坐标升序
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        final float[] fcy = cy;
        final float[] fcx = cx;
        Arrays.sort(order, (a, b) -> {
            if (fcy[a] != fcy[b]) return fcy[a] < fcy[b] ? -1 : 1;
            return fcx[a] < fcx[b] ? -1 : (fcx[a] == fcx[b] ? 0 : 1);
        });

        // 2) 粗分视觉行：弯曲行的左右端可差到一个字高以上，容差按行高取
        float tol = Math.max(4f, medH * 1.2f);
        List<int[]> groups = new ArrayList<>();
        List<Integer> cur = new ArrayList<>(n);
        cur.add(order[0]);
        for (int i = 1; i < n; i++) {
            int idx = order[i];
            int last = cur.get(cur.size() - 1);
            if (cy[idx] - cy[last] <= tol) {
                cur.add(idx);
            } else {
                groups.add(toArray(cur));
                cur = new ArrayList<>(n);
                cur.add(idx);
            }
        }
        groups.add(toArray(cur));
        if (groups.size() < 2) return null;

        // 3) 行距：相邻行中位纵坐标差的中位数
        float[] meds = new float[groups.size()];
        for (int g = 0; g < groups.size(); g++) meds[g] = medianOfCy(cy, groups.get(g));
        float[] diffs = new float[Math.max(0, meds.length - 1)];
        int dn = 0;
        for (int g = 1; g < meds.length; g++) {
            float d = meds[g] - meds[g - 1];
            if (d > 2f) diffs[dn++] = d;
        }
        float step;
        if (dn == 0) {
            step = Math.max(2f * medH, 20f);
        } else {
            Arrays.sort(diffs, 0, dn);
            step = diffs[dn / 2];
        }

        float minX = 1e9f, maxX = -1e9f;
        for (float v : cx) {
            if (v < minX) minX = v;
            if (v > maxX) maxX = v;
        }
        float span = Math.max(1f, maxX - minX);

        // 4) 拟合样本：整行跨度足够、框数不少于三个的视觉行，取相对该行中位的残差
        List<float[]> samples = new ArrayList<>();
        for (int[] g : groups) {
            if (g.length < 3) continue;
            float gx0 = 1e9f, gx1 = -1e9f;
            for (int idx : g) {
                gx0 = Math.min(gx0, cx[idx]);
                gx1 = Math.max(gx1, cx[idx]);
            }
            if (gx1 - gx0 < 0.30f * span) continue;
            float med = medianOfCy(cy, g);
            for (int idx : g) samples.add(new float[]{cx[idx], cy[idx] - med});
        }
        if (samples.size() < 10) return null;

        float[] xs = new float[samples.size()];
        float[] ys = new float[samples.size()];
        for (int i = 0; i < samples.size(); i++) {
            xs[i] = samples.get(i)[0];
            ys[i] = samples.get(i)[1];
        }
        float c0 = (minX + maxX) / 2f;
        float half = Math.max(1f, (maxX - minX) / 2f);
        float[] t = new float[xs.length];
        for (int i = 0; i < xs.length; i++) t[i] = (xs[i] - c0) / half;

        float[] coeff = fitQuadratic(t, ys);
        if (coeff == null) return null;
        // 剔除离群样本后再拟合一次
        float[] res = new float[t.length];
        for (int i = 0; i < t.length; i++) res[i] = ys[i] - evalQuad(coeff, t[i]);
        float[] absRes = new float[res.length];
        for (int i = 0; i < res.length; i++) absRes[i] = Math.abs(res[i]);
        float medRes = median(absRes, absRes.length);
        float[][] keep = new float[2][t.length];
        int kn = 0;
        float lim = Math.max(1.5f, 2.5f * medRes);
        for (int i = 0; i < t.length; i++) {
            if (absRes[i] <= lim) {
                keep[0][kn] = t[i];
                keep[1][kn] = ys[i];
                kn++;
            }
        }
        if (kn >= 10) {
            float[] c2 = fitQuadratic(Arrays.copyOf(keep[0], kn), Arrays.copyOf(keep[1], kn));
            if (c2 != null) coeff = c2;
        }

        // 5) 外推到全图，自变量夹回拟合区间
        float[] f = new float[n];
        float maxAbs = 0f;
        for (int i = 0; i < n; i++) {
            float ti = (cx[i] - c0) / half;
            if (ti < -1f) ti = -1f;
            if (ti > 1f) ti = 1f;
            f[i] = evalQuad(coeff, ti);
            maxAbs = Math.max(maxAbs, Math.abs(f[i]));
        }
        // 幅度太小：不是弯曲，不动
        if (maxAbs < Math.max(1.5f, step * 0.10f)) return null;
        // 幅度超过半行距：拟合到的是斜拍整体倾斜，放弃
        if (maxAbs > Math.max(2f, step * 0.5f)) return null;

        // 6) 校正后若原序被拧出大量逆序，同样放弃
        float[] cy2 = new float[n];
        for (int i = 0; i < n; i++) cy2[i] = cy[i] - f[i];
        int back = 0;
        float backTol = Math.max(2f, medH * 0.15f);
        for (int k = 0; k < n - 1; k++) {
            int ia = order[k], ib = order[k + 1];
            if (cy2[ib] < cy2[ia] - backTol) back++;
        }
        if (back > Math.max(2, (int) (n * 0.12f))) return null;

        return f;
    }

    /** 最小二乘二次拟合 y = a + b t + c t^2 */
    private static float[] fitQuadratic(float[] t, float[] y) {
        int n = t.length;
        if (n < 3) return null;
        double s0 = n, s1 = 0, s2 = 0, s3 = 0, s4 = 0;
        double r0 = 0, r1 = 0, r2 = 0;
        for (int i = 0; i < n; i++) {
            double ti = t[i], yi = y[i];
            double t2 = ti * ti;
            s1 += ti;
            s2 += t2;
            s3 += t2 * ti;
            s4 += t2 * t2;
            r0 += yi;
            r1 += yi * ti;
            r2 += yi * t2;
        }
        // 正规方程求解 3x3
        double[][] m = {
                {s0, s1, s2, r0},
                {s1, s2, s3, r1},
                {s2, s3, s4, r2}
        };
        for (int c = 0; c < 3; c++) {
            int piv = c;
            for (int r = c + 1; r < 3; r++) {
                if (Math.abs(m[r][c]) > Math.abs(m[piv][c])) piv = r;
            }
            if (Math.abs(m[piv][c]) < 1e-9) return null;
            if (piv != c) {
                double[] tmp = m[piv];
                m[piv] = m[c];
                m[c] = tmp;
            }
            double d = m[c][c];
            for (int k = c; k < 4; k++) m[c][k] /= d;
            for (int r = 0; r < 3; r++) {
                if (r == c) continue;
                double f = m[r][c];
                if (f == 0) continue;
                for (int k = c; k < 4; k++) m[r][k] -= f * m[c][k];
            }
        }
        float[] out = {(float) m[0][3], (float) m[1][3], (float) m[2][3]};
        if (!isFinite(out[0]) || !isFinite(out[1]) || !isFinite(out[2])) return null;
        return out;
    }

    private static float evalQuad(float[] c, float t) {
        return c[0] + c[1] * t + c[2] * t * t;
    }

    private static boolean isFinite(float v) {
        return !(Float.isNaN(v) || Float.isInfinite(v));
    }

    private static float medianOfCy(float[] cy, int[] idx) {
        float[] v = new float[idx.length];
        for (int i = 0; i < idx.length; i++) v[i] = cy[idx[i]];
        Arrays.sort(v);
        return median(v, v.length);
    }

    private static float median(float[] v, int n) {
        if (n <= 0) return 0f;
        return (n % 2 == 1) ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2f;
    }

    private static int[] toArray(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }
}
