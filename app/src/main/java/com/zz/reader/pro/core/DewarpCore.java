package com.zz.reader.pro.core;

/**
 * 书页拍摄卷曲（曲面畸变）展平：纯数组实现，不依赖 android，便于桌面回归测试。
 *
 * <p>与桌面版 moxiang_page_dewarp.py 同一口径：竖条内水平投影峰 → 追踪文字行轨迹 →
 * 稳健二次拟合 → 判定（行数、同向性、弯曲幅度）→ 构造纵向偏移场 → 重映射 →
 * 展平后墨迹集中度必须提升才采用。平整页、线性倾斜、透视缩放、单行标题、表格
 * 一律返回 null，调用方原样使用原图。</p>
 */
public final class DewarpCore {

    static final int MAX_W = 900;      // 分析用小图最大宽度
    static final int NB = 18;          // 竖条数量
    static final int MIN_TRACK = 5;    // 至少这么多条长轨迹才判定为卷曲
    static final double MIN_COVER = 0.60; // 单条轨迹至少覆盖这么多竖条

    private DewarpCore() {
    }

    /** 诊断结果，便于日志与回归测试 */
    public static final class Report {
        public boolean curled;
        public int curves;
        public double deviation;
        public double gain = 1.0;

        public String toString() {
            return "curled=" + curled + " curves=" + curves
                    + " deviation=" + (Math.round(deviation * 100) / 100.0)
                    + " gain=" + (Math.round(gain * 1000) / 1000.0);
        }
    }

    /**
     * 计算纵向重映射场。返回 null 表示不是卷曲页或展平无效。
     * mapY 长度为 w*h，值为该像素应取的原图行坐标（可越界，调用方夹紧）。
     */
    public static float[] mapY(int[] gray, int w, int h, Report rep) {
        if (gray == null || w < 120 || h < 120 || w > 12000 || h > 12000) return null;
        // 1) 分析用小图（面积平均缩放，等价 cv2 INTER_AREA 的近似）
        float sc = Math.min(1f, MAX_W / (float) w);
        int sw = Math.max(8, Math.round(w * sc));
        int sh = Math.max(8, Math.round(h * sc));
        int[] sg = resample(gray, w, h, sw, sh);
        if (sw < 200 || sh < 200) return null;

        byte[] ink = ink(sg, sw, sh);
        Curve[] curves = trace(ink, sw, sh);
        double dev = judge(curves, ink, sw, sh);
        if (rep != null) {
            rep.curves = curves.length;
            rep.deviation = dev;
        }
        if (dev <= 0) return null;

        float[] off = offset(ink, sw, sh, curves);
        if (off == null) return null;

        // 2) 偏移场放大到原图尺寸；map_y = y + off * sy
        float[] offFull = resampleF(off, sw, sh, w, h);
        float sy = h / (float) sh;
        float[] map = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                map[row + x] = y + offFull[row + x] * sy;
            }
        }

        // 3) 有效性：展平后行墨迹必须更集中，否则退回不展平
        int[] flat = remap(gray, w, h, map);
        int[] fg = resample(flat, w, h, sw, sh);
        double c0 = concentration(ink, sw, sh);
        double c1 = concentration(ink(fg, sw, sh), sw, sh);
        if (rep != null) rep.gain = c1 / Math.max(1.0, c0);
        if (c1 <= c0 * 1.02) return null;
        if (rep != null) rep.curled = true;
        return map;
    }

    /** 按 mapY 重映射灰度图（供测试与集中度校验使用） */
    public static int[] remap(int[] gray, int w, int h, float[] mapY) {
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float my = mapY[row + x];
                if (my < 0f) my = 0f;
                if (my > h - 1) my = h - 1;
                int y0 = (int) my;
                int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
                float t = my - y0;
                int a = gray[y0 * w + x];
                int b = gray[y1 * w + x];
                out[row + x] = (int) (a + (b - a) * t + 0.5f);
            }
        }
        return out;
    }

    // ---------------- 小图灰度 ----------------

    static int[] resample(int[] src, int sw, int sh, int tw, int th) {
        if (sw == tw && sh == th) return src.clone();
        int[] out = new int[tw * th];
        float fx = sw / (float) tw;
        float fy = sh / (float) th;
        for (int y = 0; y < th; y++) {
            int y0 = (int) (y * fy);
            int y1 = Math.max(y0 + 1, (int) ((y + 1) * fy));
            if (y1 > sh) y1 = sh;
            for (int x = 0; x < tw; x++) {
                int x0 = (int) (x * fx);
                int x1 = Math.max(x0 + 1, (int) ((x + 1) * fx));
                if (x1 > sw) x1 = sw;
                long sum = 0;
                int n = 0;
                for (int yy = y0; yy < y1; yy++) {
                    int row = yy * sw;
                    for (int xx = x0; xx < x1; xx++) {
                        sum += src[row + xx];
                        n++;
                    }
                }
                out[y * tw + x] = n > 0 ? (int) (sum / n) : 0;
            }
        }
        return out;
    }

    static float[] resampleF(float[] src, int sw, int sh, int tw, int th) {
        float[] out = new float[tw * th];
        float fx = (sw - 1) / (float) Math.max(1, tw - 1);
        float fy = (sh - 1) / (float) Math.max(1, th - 1);
        for (int y = 0; y < th; y++) {
            float sy = y * fy;
            int y0 = (int) sy;
            int y1 = Math.min(sh - 1, y0 + 1);
            float ty = sy - y0;
            for (int x = 0; x < tw; x++) {
                float sx = x * fx;
                int x0 = (int) sx;
                int x1 = Math.min(sw - 1, x0 + 1);
                float tx = sx - x0;
                float a = src[y0 * sw + x0], b = src[y0 * sw + x1];
                float c = src[y1 * sw + x0], d = src[y1 * sw + x1];
                out[y * tw + x] = (a * (1 - tx) + b * tx) * (1 - ty)
                        + (c * (1 - tx) + d * tx) * ty;
            }
        }
        return out;
    }

    // ---------------- 墨迹 ----------------

    /** 文字墨迹二值图（1 = 墨迹）：自适应阈值后按行做水平闭运算 */
    static byte[] ink(int[] g, int w, int h) {
        long[] it = new long[(w + 1) * (h + 1)];
        for (int y = 0; y < h; y++) {
            long rowSum = 0;
            int r0 = y * w;
            int d0 = (y + 1) * (w + 1);
            int d1 = y * (w + 1);
            for (int x = 0; x < w; x++) {
                rowSum += g[r0 + x];
                it[d0 + x + 1] = it[d1 + x + 1] + rowSum;
            }
        }
        final int r = 15;       // blockSize 31
        final int C = 11;
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int y0 = y - r < 0 ? 0 : y - r;
            int y1 = y + r + 1 > h ? h : y + r + 1;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = x - r < 0 ? 0 : x - r;
                int x1 = x + r + 1 > w ? w : x + r + 1;
                long sum = it[y1 * (w + 1) + x1] - it[y0 * (w + 1) + x1]
                        - it[y1 * (w + 1) + x0] + it[y0 * (w + 1) + x0];
                int area = (x1 - x0) * (y1 - y0);
                int mean = (int) (sum / Math.max(1, area));
                out[row + x] = (byte) (g[row + x] + C <= mean ? 1 : 0);
            }
        }
        // 水平闭运算：填充同一行内小于核宽的间隙，把一行相邻的字连起来
        int kw = Math.max(7, Math.round(w / 90f));
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int last = -1;
            for (int x = 0; x < w; x++) {
                if (out[row + x] != 0) {
                    if (last >= 0 && x - last - 1 <= kw) {
                        for (int k = last + 1; k < x; k++) out[row + k] = 1;
                    }
                    last = x;
                }
            }
        }
        return out;
    }

    /** 行墨迹集中度：行投影平方和，行越集中数值越大 */
    static double concentration(byte[] ink, int w, int h) {
        if (w <= 0 || h <= 0) return 0.0;
        double sum = 0.0;
        for (int y = 0; y < h; y++) {
            int c = 0;
            int row = y * w;
            for (int x = 0; x < w; x++) if (ink[row + x] != 0) c++;
            sum += (double) c * c;
        }
        return sum;
    }

    // ---------------- 行轨迹 ----------------

    static final class Curve {
        double a, b, c;     // y = a*t^2 + b*t + c，t = (x - cx) / half
        double cx, half;
        double x0, x1;
        double dev;
        double flat;
        int sign;
    }

    static int[] stripPeaks(byte[] ink, int w, int h, int x0, int x1,
                            double minGap, double minAmp) {
        int n = h;
        float[] p = new float[n];
        for (int y = 0; y < n; y++) {
            int c = 0;
            int row = y * w;
            for (int x = x0; x < x1; x++) if (ink[row + x] != 0) c++;
            p[y] = c;
        }
        if (n < 8) return new int[0];
        // 只在 y 方向做盒式平滑，核长取 minGap 的一半且取奇数
        int k = Math.max(3, ((int) minGap) / 2 | 1);
        float[] q = new float[n];
        int rad = k / 2;
        for (int y = 0; y < n; y++) {
            int lo = Math.max(0, y - rad);
            int hi = Math.min(n - 1, y + rad);
            float s = 0f;
            for (int i = lo; i <= hi; i++) s += p[i];
            q[y] = s / (hi - lo + 1);
        }
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int i = 1; i < n - 1; i++) {
            if (q[i] >= q[i - 1] && q[i] > q[i + 1] && q[i] >= minAmp) {
                if (!out.isEmpty() && i - out.get(out.size() - 1) < minGap) {
                    int prev = out.get(out.size() - 1);
                    if (q[i] > q[prev]) out.set(out.size() - 1, i);
                } else {
                    out.add(i);
                }
            }
        }
        int[] a = new int[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        return a;
    }

    static Curve[] trace(byte[] ink, int w, int h) {
        double stepGuess = Math.max(8.0, h / 30.0);
        double minGap = Math.max(6.0, stepGuess * 0.55);
        double minAmp = Math.max(2.0, (w / (double) NB) * 0.035);
        double stripW = w / (double) NB;
        double[] xs = new double[NB];
        int[][] peaks = new int[NB][];
        for (int j = 0; j < NB; j++) {
            int sx0 = (int) Math.max(0, j * stripW - stripW * 0.25);
            int sx1 = (int) Math.min(w, (j + 1) * stripW + stripW * 0.25);
            xs[j] = (sx0 + sx1) / 2.0;
            peaks[j] = stripPeaks(ink, w, h, sx0, sx1, minGap, minAmp);
        }

        // 轨迹追踪：按上一段斜率预测下一条竖条里的峰
        java.util.List<java.util.List<double[]>> tracks = new java.util.ArrayList<>(); // {j, y}
        java.util.List<Integer> active = new java.util.ArrayList<>();
        double tol = Math.max(8.0, stepGuess * 0.65);
        for (int j = 0; j < NB; j++) {
            int[] pk = peaks[j];
            java.util.Set<Integer> used = new java.util.HashSet<>();
            for (int ai = active.size() - 1; ai >= 0; ai--) {
                int ti = active.get(ai);
                java.util.List<double[]> tr = tracks.get(ti);
                double prevY = tr.get(tr.size() - 1)[1];
                double pred = prevY + (tr.size() > 1
                        ? prevY - tr.get(tr.size() - 2)[1] : 0.0);
                int best = -1;
                double bd = Double.MAX_VALUE;
                for (int k = 0; k < pk.length; k++) {
                    if (used.contains(k)) continue;
                    double d = Math.abs(pk[k] - pred);
                    if (d < bd) {
                        bd = d;
                        best = k;
                    }
                }
                if (best >= 0 && bd <= tol) {
                    used.add(best);
                    tr.add(new double[]{j, pk[best]});
                } else {
                    active.remove(ai);
                }
            }
            for (int k = 0; k < pk.length; k++) {
                if (used.contains(k)) continue;
                java.util.List<double[]> tr = new java.util.ArrayList<>();
                tr.add(new double[]{j, pk[k]});
                tracks.add(tr);
                active.add(tracks.size() - 1);
            }
        }

        int minLen = Math.max(6, (int) (NB * MIN_COVER));
        java.util.List<Curve> out = new java.util.ArrayList<>();
        for (java.util.List<double[]> tr : tracks) {
            if (tr.size() < minLen) continue;
            double[] xx = new double[tr.size()];
            double[] yy = new double[tr.size()];
            for (int i = 0; i < tr.size(); i++) {
                xx[i] = xs[(int) tr.get(i)[0]];
                yy[i] = tr.get(i)[1];
            }
            double[] fit = fitQuad(xx, yy);
            if (fit == null) continue;
            Curve cv = new Curve();
            cv.a = fit[0];
            cv.b = fit[1];
            cv.c = fit[2];
            cv.cx = fit[3];
            cv.half = fit[4];
            double x0 = xx[0], x1 = xx[xx.length - 1];
            for (double v : xx) {
                if (v < x0) x0 = v;
                if (v > x1) x1 = v;
            }
            cv.x0 = x0;
            cv.x1 = x1;
            cv.dev = deviation(cv, x0, x1);
            cv.flat = median(yy);
            cv.sign = cv.a > 0 ? 1 : -1;
            out.add(cv);
        }
        return out.toArray(new Curve[0]);
    }

    /** 稳健二次拟合：两轮 MAD 剔点；返回 {a,b,c,cx,half} 或 null */
    static double[] fitQuad(double[] xs, double[] ys) {
        int n = xs.length;
        if (n < 6) return null;
        double cx = (xs[0] + xs[n - 1]) / 2.0;
        double half = Math.max(1.0, (xs[n - 1] - xs[0]) / 2.0);
        double[] t = new double[n];
        double[] y = ys.clone();
        for (int i = 0; i < n; i++) t[i] = (xs[i] - cx) / half;

        int m = n;
        for (int iter = 0; iter < 2; iter++) {
            double[] co = solveQuad(t, y, m);
            if (co == null) return null;
            double[] res = new double[m];
            for (int i = 0; i < m; i++) {
                double py = co[0] * t[i] * t[i] + co[1] * t[i] + co[2];
                res[i] = y[i] - py;
            }
            double med = median(res);
            double[] abs = new double[m];
            for (int i = 0; i < m; i++) abs[i] = Math.abs(res[i] - med);
            double mad = median(abs);
            double lim = Math.max(2.0, 2.5 * mad);
            int keep = 0;
            boolean all = true;
            for (int i = 0; i < m; i++) {
                if (Math.abs(res[i]) <= lim) keep++;
                else all = false;
            }
            if (keep < 6 || all) break;
            double[] nt = new double[keep];
            double[] ny = new double[keep];
            int p = 0;
            for (int i = 0; i < m; i++) {
                if (Math.abs(res[i]) <= lim) {
                    nt[p] = t[i];
                    ny[p] = y[i];
                    p++;
                }
            }
            t = nt;
            y = ny;
            m = keep;
        }
        double[] co = solveQuad(t, y, m);
        if (co == null) return null;
        return new double[]{co[0], co[1], co[2], cx, half};
    }

    /** 最小二乘解 y = a t^2 + b t + c */
    static double[] solveQuad(double[] t, double[] y, int n) {
        double s0 = n, s1 = 0, s2 = 0, s3 = 0, s4 = 0;
        double r0 = 0, r1 = 0, r2 = 0;
        for (int i = 0; i < n; i++) {
            double ti = t[i];
            double ti2 = ti * ti;
            s1 += ti;
            s2 += ti2;
            s3 += ti2 * ti;
            s4 += ti2 * ti2;
            r0 += y[i];
            r1 += ti * y[i];
            r2 += ti2 * y[i];
        }
        double[][] m = {
                {s4, s3, s2, r2},
                {s3, s2, s1, r1},
                {s2, s1, s0, r0}
        };
        // 3x3 高斯消元（列主元）
        for (int col = 0; col < 3; col++) {
            int piv = col;
            for (int r = col + 1; r < 3; r++) {
                if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            }
            if (Math.abs(m[piv][col]) < 1e-12) return null;
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            double d = m[col][col];
            for (int c = col; c < 4; c++) m[col][c] /= d;
            for (int r = 0; r < 3; r++) {
                if (r == col) continue;
                double f = m[r][col];
                if (f == 0) continue;
                for (int c = col; c < 4; c++) m[r][c] -= f * m[col][c];
            }
        }
        return new double[]{m[0][3], m[1][3], m[2][3]};
    }

    static double polyAt(Curve c, double x) {
        double t = (x - c.cx) / c.half;
        return c.a * t * t + c.b * t + c.c;
    }

    /** 二次曲线相对端点连线的最大偏离（线性倾斜不算弯曲） */
    static double deviation(Curve c, double x0, double x1) {
        double t0 = (x0 - c.cx) / c.half;
        double t1 = (x1 - c.cx) / c.half;
        double tm = (t0 + t1) / 2.0;
        return Math.abs(c.a * (tm - t0) * (tm - t1));
    }

    static double median(double[] v) {
        double[] a = v.clone();
        java.util.Arrays.sort(a);
        int n = a.length;
        if (n == 0) return 0.0;
        return n % 2 == 1 ? a[n / 2] : (a[n / 2 - 1] + a[n / 2]) / 2.0;
    }

    static double median(java.util.List<Double> v) {
        double[] a = new double[v.size()];
        for (int i = 0; i < a.length; i++) a[i] = v.get(i);
        return median(a);
    }

    /** 是否确为卷曲页：行数、覆盖、同向性、弯曲幅度四项都要达标；返回弯曲幅度或 0 */
    static double judge(Curve[] curves, byte[] ink, int w, int h) {
        if (curves.length < MIN_TRACK) return 0.0;
        int pos = 0, neg = 0;
        for (Curve c : curves) {
            if (c.sign > 0) pos++;
            else neg++;
        }
        int major = pos >= neg ? 1 : -1;
        double same = (major > 0 ? pos : neg) / (double) curves.length;
        if (same < 0.75) return 0.0;
        double[] devs = new double[curves.length];
        for (int i = 0; i < curves.length; i++) devs[i] = curves[i].dev;
        double medDev = median(devs);
        java.util.List<Double> flats = new java.util.ArrayList<>();
        for (Curve c : curves) flats.add(c.flat);
        java.util.Collections.sort(flats);
        java.util.List<Double> steps = new java.util.ArrayList<>();
        for (int i = 1; i < flats.size(); i++) {
            double d = flats.get(i) - flats.get(i - 1);
            if (d > 2.0) steps.add(d);
        }
        double medStep;
        if (steps.isEmpty()) medStep = Math.max(12.0, h / 30.0);
        else {
            java.util.Collections.sort(steps);
            medStep = steps.get(steps.size() / 2);
        }
        double need = Math.max(2.5, Math.min(medStep * 0.16, 25.0));
        if (medDev < need) return 0.0;
        return medDev;
    }

    /** 按曲线控制点构造 (h, NB) 的垂直偏移场，再沿 x 插值成连续场 */
    static float[] offset(byte[] ink, int w, int h, Curve[] curves) {
        java.util.List<Curve> good = new java.util.ArrayList<>();
        for (Curve c : curves) if (c.dev > 0) good.add(c);
        if (good.size() < 2) return null;
        java.util.Collections.sort(good, (a, b) -> Double.compare(a.flat, b.flat));
        int m = good.size();
        double[] flats = new double[m];
        for (int i = 0; i < m; i++) flats[i] = good.get(i).flat;
        for (int i = 1; i < m; i++) if (flats[i] - flats[i - 1] <= 0) return null;

        double stripW = w / (double) NB;
        double[] xs = new double[NB];
        for (int j = 0; j < NB; j++) {
            int sx0 = (int) Math.max(0, j * stripW - stripW * 0.25);
            int sx1 = (int) Math.min(w, (j + 1) * stripW + stripW * 0.25);
            xs[j] = (sx0 + sx1) / 2.0;
        }

        // 每个竖条：把各曲线在该 x 的 y 减去自身 flat，得到控制点；按 y 线性插值到整列
        double[][] delta = new double[NB][m];
        for (int j = 0; j < NB; j++) {
            double x = xs[j];
            for (int i = 0; i < m; i++) {
                Curve c = good.get(i);
                double xc = Math.min(Math.max(x, c.x0), c.x1);
                delta[j][i] = polyAt(c, xc) - flats[i];
            }
        }
        float[] offStrip = new float[NB * h];
        for (int j = 0; j < NB; j++) {
            for (int y = 0; y < h; y++) {
                double v = interp(flats, delta[j], y);
                offStrip[j * h + y] = (float) v;
            }
        }

        // 沿 x 在相邻竖条中心之间线性插值
        float[] off = new float[h * w];
        double dw = Math.max(1.0, xs.length > 1 ? xs[1] - xs[0] : stripW);
        for (int x = 0; x < w; x++) {
            double t = (x - xs[0]) / dw;
            int j0 = (int) Math.floor(t);
            if (j0 < 0) j0 = 0;
            if (j0 > NB - 1) j0 = NB - 1;
            int j1 = Math.min(NB - 1, j0 + 1);
            double a = t - j0;
            if (a < 0) a = 0;
            if (a > 1) a = 1;
            for (int y = 0; y < h; y++) {
                float v0 = offStrip[j0 * h + y];
                float v1 = offStrip[j1 * h + y];
                off[y * w + x] = (float) (v0 * (1 - a) + v1 * a);
            }
        }
        return off;
    }

    /** 折线插值；端点外取端值（等价 np.interp 的 left/right） */
    static double interp(double[] xs, double[] ys, double v) {
        int n = xs.length;
        if (n == 0) return 0.0;
        if (v <= xs[0]) return ys[0];
        if (v >= xs[n - 1]) return ys[n - 1];
        int lo = 0, hi = n - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) / 2;
            if (xs[mid] <= v) lo = mid;
            else hi = mid;
        }
        double t = (v - xs[lo]) / (xs[hi] - xs[lo]);
        return ys[lo] + (ys[hi] - ys[lo]) * t;
    }
}
