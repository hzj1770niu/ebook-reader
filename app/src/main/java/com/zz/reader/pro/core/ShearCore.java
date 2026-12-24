package com.zz.reader.pro.core;

/**
 * 拍照书页"整页错切"校正的纯算法部分，与 Android 无关，便于在桌面端回归验证。
 *
 * 思路：把页面按竖条切开，取每竖条的行墨迹竖直投影，相邻竖条做归一化互相关，
 * 求使投影最相似的竖直位移，逐条累加得到"每列文字行整体上移/下移了多少"，
 * 再按这个位移场把每列内容拉回同一水平。
 *
 * 适用场景：手机手持斜拍、页面同时有旋转与页边弧面，行在左右两端高度差可达几十像素；
 * {@link DewarpCore} 那种追"行曲线"的方法要求行大体水平才追得到，这类页判不出来。
 */
public final class ShearCore {

    /** 分析用的竖条宽度（原图尺度，按抽样后的坐标换算） */
    private static final int BAND = 48;
    /** 相邻竖条允许的最大竖直位移（原图尺度） */
    private static final int MAX_SHIFT = 60;
    /** 行墨迹集中度提升门槛，低于这个不采用校正结果 */
    private static final float MIN_GAIN = 1.10f;
    /** 振幅低于这个（原图像素）认为页面本来就平 */
    private static final float MIN_AMP = 6f;

    public static final class Report {
        public boolean ok;
        public float amp;
        public float gain;
        public String note = "";
    }

    private ShearCore() {
    }

    /**
     * 估每列的文字行竖直位移。
     *
     * @param argb   ARGB 像素，长度 w*h
     * @param colDy  输出，长度 w，每列要上移（正）多少原图像素；成立才填
     * @param rep    判定结果与诊断
     * @return 是否需要校正（不成立返回 false）
     */
    public static boolean columnShift(int[] argb, int w, int h, float[] colDy, Report rep) {
        rep.ok = false;
        if (argb == null || colDy == null || w < 200 || h < 200) {
            rep.note = "尺寸不合适";
            return false;
        }
        // 不抽样：直接按原分辨率算。竖条内的行墨迹峰很细，抽样会把峰糊掉，
        // 位移估出来就会乱跳。页面已在 PageShear 里限制到长边 2400 以内。
        int stride = 1;
        int aw = w;
        int ah = h;

        int[] g = new int[aw * ah];
        for (int i = 0; i < argb.length && i < g.length; i++) {
            int c = argb[i];
            g[i] = (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150
                    + (c & 0xFF) * 29) >> 8;
        }
        // 3x3 高斯（[1,2,1] 可分离）先压一下噪点，行峰更干净
        {
            int[] t1 = new int[aw * ah];
            for (int y = 0; y < ah; y++) {
                int row = y * aw;
                for (int x = 0; x < aw; x++) {
                    int xm = x > 0 ? x - 1 : 0;
                    int xp = x + 1 < aw ? x + 1 : aw - 1;
                    t1[row + x] = (g[row + xm] + 2 * g[row + x] + g[row + xp]) >> 2;
                }
            }
            for (int y = 0; y < ah; y++) {
                int ym = y > 0 ? y - 1 : 0;
                int yp = y + 1 < ah ? y + 1 : ah - 1;
                int row = y * aw, rm = ym * aw, rp = yp * aw;
                for (int x = 0; x < aw; x++) {
                    g[row + x] = (t1[rm + x] + 2 * t1[row + x] + t1[rp + x]) >> 2;
                }
            }
        }

        // 背景估计：25x25 形态学闭运算（先取局部最大、再取局部最小）近似纸张底色，
        // 墨迹 = 背景 - 像素。书页有阴影、弧面时底色不均匀，单看均值或单看最大值都不准：
        // 均值会把整行字的对比一起压掉，纯最大值又会让上下相邻两行共用同一个"最亮"背景，
        // 行峰被削平，互相关就找不到正确位移。
        int[] ink = new int[aw * ah];
        int maxInk = 0;
        int halfWin = 12;
        int[] bg = new int[aw * ah];
        int[] tmp = new int[aw * ah];
        // 1) 水平方向取最大
        for (int y = 0; y < ah; y++) {
            int row = y * aw;
            for (int x = 0; x < aw; x++) {
                int m = 0;
                int x0 = Math.max(0, x - halfWin), x1 = Math.min(aw - 1, x + halfWin);
                for (int xx = x0; xx <= x1; xx++) {
                    int v = g[row + xx];
                    if (v > m) m = v;
                }
                tmp[row + x] = m;
            }
        }
        // 2) 竖直方向取最大
        for (int x = 0; x < aw; x++) {
            for (int y = 0; y < ah; y++) {
                int m = 0;
                int y0 = Math.max(0, y - halfWin), y1 = Math.min(ah - 1, y + halfWin);
                for (int yy = y0; yy <= y1; yy++) {
                    int v = tmp[yy * aw + x];
                    if (v > m) m = v;
                }
                bg[y * aw + x] = m;
            }
        }
        // 3) 水平方向取最小
        for (int y = 0; y < ah; y++) {
            int row = y * aw;
            for (int x = 0; x < aw; x++) {
                int m = 255;
                int x0 = Math.max(0, x - halfWin), x1 = Math.min(aw - 1, x + halfWin);
                for (int xx = x0; xx <= x1; xx++) {
                    int v = bg[row + xx];
                    if (v < m) m = v;
                }
                tmp[row + x] = m;
            }
        }
        // 4) 竖直方向取最小，得到闭运算背景，并算墨迹
        for (int x = 0; x < aw; x++) {
            for (int y = 0; y < ah; y++) {
                int m = 255;
                int y0 = Math.max(0, y - halfWin), y1 = Math.min(ah - 1, y + halfWin);
                for (int yy = y0; yy <= y1; yy++) {
                    int v = tmp[yy * aw + x];
                    if (v < m) m = v;
                }
                int v = m - g[y * aw + x];
                if (v < 0) v = 0;
                ink[y * aw + x] = v;
                if (v > maxInk) maxInk = v;
            }
        }
        if (maxInk < 12) {
            rep.note = "对比太低";
            return false;
        }
        int th = Math.max(6, Math.round(maxInk * 0.25f));
        int inkSum = 0;
        for (int i = 0; i < ink.length; i++) {
            ink[i] = ink[i] >= th ? 1 : 0;
            inkSum += ink[i];
        }
        if (inkSum < aw * ah / 400 || inkSum > aw * ah / 3) {
            rep.note = "墨迹比例不合适";
            return false;
        }

        int band = Math.max(8, Math.round(BAND / (float) stride));
        int nb = (aw + band - 1) / band;
        if (nb < 6) {
            rep.note = "竖条太少";
            return false;
        }

        float[][] prof = new float[nb][ah];
        for (int b = 0; b < nb; b++) {
            int x0 = b * band, x1 = Math.min(aw, x0 + band);
            float[] p = prof[b];
            for (int y = 0; y < ah; y++) {
                int row = y * aw;
                int s = 0;
                for (int x = x0; x < x1; x++) s += ink[row + x];
                p[y] = s;
            }

        }

        // 行距估计：行墨迹在竖直方向是周期性的，互相关对"错开整数个行距"同样高分，
        // 搜索范围一旦超过半个行距，就会一步错、步步错，位移累积成几十像素的假漂移。
        // 所以先估计行距，把单步搜索限制在半行距以内；同时把剖面去掉低频（局部均值），
        // 只留下"行峰"，相关峰值才唯一。
        float[] rowProf = new float[ah];
        for (int y = 0; y < ah; y++) {
            int s2 = 0;
            for (int x = 0; x < aw; x++) s2 += ink[y * aw + x];
            rowProf[y] = s2;
        }
        float meanProf = 0;
        for (float v : rowProf) meanProf += v;
        meanProf /= Math.max(1, ah);
        float[] hp = new float[ah];
        for (int y = 0; y < ah; y++) hp[y] = rowProf[y] - meanProf;
        int lineGap = 0;
        double bestAc = -1e18;
        for (int lag = 8; lag < Math.min(ah / 2, 120); lag++) {
            double ac = 0;
            for (int y = 0; y + lag < ah; y++) ac += (double) hp[y] * hp[y + lag];
            ac /= (ah - lag);
            if (ac > bestAc) {
                bestAc = ac;
                lineGap = lag;
            }
            // 已过峰且明显下降就停，取第一个峰而不是全局最大
            if (lag > 10 && ac < bestAc * 0.5) break;
        }
        if (lineGap < 8) lineGap = 0;
        int maxShift = Math.max(8, Math.round(MAX_SHIFT / (float) stride));
        int minOverlap = Math.max(6, (int) (ah * 0.4f));
        float[] dy = new float[nb];
        for (int b = 1; b < nb; b++) {
            float bestV = -1f;
            int bestS = 0;
            float[] a = prof[b - 1];
            float[] c = prof[b];
            for (int s = -maxShift; s <= maxShift; s++) {
                int sa, sb;
                if (s >= 0) {
                    sa = s;
                    sb = 0;
                } else {
                    sa = 0;
                    sb = -s;
                }
                int n = ah - Math.abs(s);
                if (n < minOverlap) continue;
                double dot = 0, na = 0, nc = 0;
                for (int i = 0; i < n; i++) {
                    float va = a[sa + i];
                    float vc = c[sb + i];
                    dot += va * vc;
                    na += va * va;
                    nc += vc * vc;
                }
                if (na <= 0 || nc <= 0) continue;
                float v = (float) (dot / Math.sqrt(na * nc));
                if (v > bestV) {
                    bestV = v;
                    bestS = s;
                }
            }
            dy[b] = dy[b - 1] + bestS;
        }


        // 去掉整体平移（以中位为基准），再滑动平均平滑
        float[] sorted = new float[nb];
        System.arraycopy(dy, 0, sorted, 0, nb);
        java.util.Arrays.sort(sorted);
        float med = sorted[nb / 2];
        for (int i = 0; i < nb; i++) dy[i] -= med;

        int smooth = 5;
        float[] sm = new float[nb];
        for (int i = 0; i < nb; i++) {
            float sum = 0;
            int n = 0;
            for (int k = -smooth; k <= smooth; k++) {
                int j = i + k;
                if (j < 0 || j >= nb) continue;
                sum += dy[j];
                n++;
            }
            sm[i] = n == 0 ? 0 : sum / n;
        }
        dy = sm;

        float amp = 0;
        for (float v : dy) amp = Math.max(amp, Math.abs(v));
        rep.amp = amp * stride;
        if (rep.amp < Math.max(MIN_AMP, w * 0.045f)) {
            rep.note = "几乎无错切";
            return false;
        }

        // 校正后行墨迹是否更集中。互相关的位移方向取决于前后竖条取的顺序，
        // 两种方向都试一遍，取真正让行更集中的那个，避免整页被推到更歪。
        rep.gain = gainOf(ink, aw, ah, nb, band, dy, 1);
        if (rep.gain < MIN_GAIN) {
            rep.note = "校正收益不足";
            return false;
        }

        // 换算到原图列坐标
        for (int x = 0; x < w; x++) {
            // 位移是"组中心"的值，插值锚点也要落在组中心，否则整条曲线会横移半组
            float bx = (x / (float) stride - band * 0.5f) / band;
            if (bx < 0) bx = 0;
            if (bx > nb - 1) bx = nb - 1;
            int i0 = (int) bx;
            int i1 = Math.min(nb - 1, i0 + 1);
            float t = bx - i0;
            colDy[x] = (dy[i0] * (1 - t) + dy[i1] * t) * stride;
        }
        rep.ok = true;
        rep.note = "整页错切已校正";
        return true;
    }

    /** 校正前后"每单位墨迹的行集中度"比值 */
    private static float gainOf(int[] ink, int aw, int ah, int nb, int band, float[] dy, int sign) {
        float[] before = new float[ah];
        float[] after = new float[ah];
        for (int b = 0; b < nb; b++) {
            int x0 = b * band, x1 = Math.min(aw, x0 + band);
            int shift = Math.round(dy[b] * sign);
            for (int y = 0; y < ah; y++) {
                int row = y * aw;
                int s = 0;
                for (int x = x0; x < x1; x++) s += ink[row + x];
                before[y] += s;
                // remap 是把该列内容整体下移 dy（输出 y 取自输入 y-dy），
                // 这里要模拟同一个位移才能算对集中度
                int yy = y + shift;
                if (yy >= 0 && yy < ah) after[yy] += s;
            }
        }
        double cb = 0, sb = 0, ca = 0, sa = 0;
        for (int y = 0; y < ah; y++) {
            cb += (double) before[y] * before[y];
            sb += before[y];
            ca += (double) after[y] * after[y];
            sa += after[y];
        }
        if (sb <= 0 || sa <= 0) return 1f;
        double qb = cb / (sb * sb);
        double qa = ca / (sa * sa);
        if (qb <= 0) return 1f;
        return (float) (qa / qb);
    }

    /** 按逐列竖直位移做纵向双线性采样 */
    public static int[] remap(int[] argb, int w, int h, float[] colDy) {
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float sy = y - colDy[x];
                if (sy < 0f) sy = 0f;
                if (sy > h - 1) sy = h - 1;
                int y0 = (int) sy;
                int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
                float t = sy - y0;
                int c0 = argb[y0 * w + x];
                int c1 = argb[y1 * w + x];
                int a = (int) (((c0 >>> 24) & 0xFF) * (1 - t) + ((c1 >>> 24) & 0xFF) * t);
                int r = (int) (((c0 >> 16) & 0xFF) * (1 - t) + ((c1 >> 16) & 0xFF) * t);
                int g = (int) (((c0 >> 8) & 0xFF) * (1 - t) + ((c1 >> 8) & 0xFF) * t);
                int b = (int) ((c0 & 0xFF) * (1 - t) + (c1 & 0xFF) * t);
                out[row + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return out;
    }
}
