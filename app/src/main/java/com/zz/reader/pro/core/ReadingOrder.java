package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 把页面上的区块排成"人眼会按什么顺序读"：
 * 先按横带切开（横带之间互不重叠），带内再按列分组，列内自上而下，列间从左到右。
 * 通栏的大标题单独成带，插在它自己那一行的位置，不跟着某栏走。
 */
public class ReadingOrder {

    private static final float WIDE_RATIO = 0.55f;   // 宽度超过页宽这个比例才算通栏，不然两栏页里的半版正文会被误当通栏
    private static final float BAND_OVER = 0.45f;    // 纵向重叠超过这个比例算同一个横带
    private static final float COL_OVER = 0.50f;     // 横向重叠超过这个比例算同一竖栏
    private static final float WIDE_COL = 0.55f;     // 多栏页里超过这个宽度当通栏块

    public static int[] order(List<LayoutDetector.Region> blocks, int pageW) {
        int n = blocks == null ? 0 : blocks.size();
        int[] res = new int[n];
        if (n == 0) return res;
        if (n == 1) { res[0] = 0; return res; }

        List<Band> bands = new ArrayList<>();
        List<Integer> narrow = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            LayoutDetector.Region b = blocks.get(i);
            if (b.w() > pageW * WIDE_RATIO && b.h() < b.w() * 0.9f) {
                Band bd = new Band();
                bd.y0 = b.y0;
                bd.y1 = b.y1;
                bd.members.add(i);
                bands.add(bd);
            } else {
                narrow.add(i);
            }
        }

        // 其余按纵向重叠切横带
        Collections.sort(narrow, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                float ya = blocks.get(a).y0, yb = blocks.get(b).y0;
                return ya < yb ? -1 : (ya == yb ? 0 : 1);
            }
        });
        Band cur = null;
        for (int idx : narrow) {
            LayoutDetector.Region b = blocks.get(idx);
            if (cur != null && overlap(b.y0, b.y1, cur.y0, cur.y1) > BAND_OVER * Math.min(b.h(), cur.y1 - cur.y0)) {
                cur.members.add(idx);
                cur.y0 = Math.min(cur.y0, b.y0);
                cur.y1 = Math.max(cur.y1, b.y1);
            } else {
                cur = new Band();
                cur.y0 = b.y0;
                cur.y1 = b.y1;
                cur.members.add(idx);
                bands.add(cur);
            }
        }

        Collections.sort(bands, new Comparator<Band>() {
            @Override
            public int compare(Band a, Band b) {
                return a.y0 < b.y0 ? -1 : (a.y0 == b.y0 ? 0 : 1);
            }
        });

        int k = 0;
        for (Band bd : bands) {
            if (bd.members.size() == 1) {
                res[k++] = bd.members.get(0);
                continue;
            }
            List<List<Integer>> cols = splitColumns(bd.members, blocks);
            for (List<Integer> col : cols) {
                Collections.sort(col, new Comparator<Integer>() {
                    @Override
                    public int compare(Integer a, Integer b) {
                        float ya = blocks.get(a).y0, yb = blocks.get(b).y0;
                        return ya < yb ? -1 : (ya == yb ? 0 : 1);
                    }
                });
                for (int idx : col) res[k++] = idx;
            }
        }
        return res;
    }

    /** 带内按横向重叠聚列，列按左边界从左到右 */
    private static List<List<Integer>> splitColumns(List<Integer> members, final List<LayoutDetector.Region> blocks) {
        List<List<Integer>> cols = new ArrayList<>();
        List<Integer> sorted = new ArrayList<>(members);
        Collections.sort(sorted, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                float xa = blocks.get(a).x0, xb = blocks.get(b).x0;
                return xa < xb ? -1 : (xa == xb ? 0 : 1);
            }
        });
        for (int idx : sorted) {
            LayoutDetector.Region b = blocks.get(idx);
            boolean placed = false;
            for (List<Integer> col : cols) {
                float c0 = 1e9f, c1 = -1e9f;
                for (int m : col) {
                    LayoutDetector.Region r = blocks.get(m);
                    c0 = Math.min(c0, r.x0);
                    c1 = Math.max(c1, r.x1);
                }
                if (overlap(b.x0, b.x1, c0, c1) > COL_OVER * Math.min(b.w(), c1 - c0)) {
                    col.add(idx);
                    placed = true;
                    break;
                }
            }
            if (!placed) {
                List<Integer> nc = new ArrayList<>();
                nc.add(idx);
                cols.add(nc);
            }
        }
        Collections.sort(cols, new Comparator<List<Integer>>() {
            @Override
            public int compare(List<Integer> a, List<Integer> b) {
                float xa = 1e9f, xb = 1e9f;
                for (int i : a) xa = Math.min(xa, blocks.get(i).x0);
                for (int i : b) xb = Math.min(xb, blocks.get(i).x0);
                return xa < xb ? -1 : (xa == xb ? 0 : 1);
            }
        });
        return cols;
    }

    private static float overlap(float a0, float a1, float b0, float b1) {
        float v = Math.min(a1, b1) - Math.max(a0, b0);
        return v > 0 ? v : 0f;
    }

    private static class Band {
        float y0, y1;
        List<Integer> members = new ArrayList<>();
    }

    /**
     * 周刊、杂志这种多栏页的读法：通栏的大块自己站一段，剩下的按纵向分成几段，
     * 每段里按横向中心聚成几栏，栏从左到右，栏内自上而下。
     * 比按横带逐带切要稳：一页三大栏的书不会因为某几行高低不齐就左右来回跳。
     */
    public static int[] orderByColumns(List<LayoutDetector.Region> blocks, int pageW) {
        int n = blocks == null ? 0 : blocks.size();
        int[] res = new int[n];
        if (n == 0) return res;
        if (n == 1) { res[0] = 0; return res; }

        List<Integer> wide = new ArrayList<>();
        List<Integer> narrow = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            LayoutDetector.Region b = blocks.get(i);
            if (b.w() >= pageW * WIDE_COL) wide.add(i);
            else narrow.add(i);
        }

        final List<LayoutDetector.Region> bl = blocks;
        Collections.sort(wide, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                float ya = bl.get(a).y0, yb = bl.get(b).y0;
                return ya < yb ? -1 : (ya == yb ? 0 : 1);
            }
        });

        List<Seg> segs = new ArrayList<>();
        for (int wi : wide) {
            Seg s = new Seg();
            s.y0 = bl.get(wi).y0;
            s.members.add(wi);
            segs.add(s);
        }

        // 以通栏块的底边为界，把窄区块分到各段
        float lo = -1e9f;
        for (int k = 0; k <= wide.size(); k++) {
            float hi = k < wide.size() ? bl.get(wide.get(k)).y1 : 1e9f;
            List<Integer> part = new ArrayList<>();
            for (int idx : narrow) {
                float cy = (bl.get(idx).y0 + bl.get(idx).y1) / 2f;
                if (cy > lo && cy <= hi) part.add(idx);
            }
            if (!part.isEmpty()) {
                Seg s = new Seg();
                s.y0 = Float.MAX_VALUE;
                for (int idx : part) s.y0 = Math.min(s.y0, bl.get(idx).y0);
                s.members.addAll(part);
                segs.add(s);
            }
            if (k < wide.size()) lo = bl.get(wide.get(k)).y1;
        }

        Collections.sort(segs, new Comparator<Seg>() {
            @Override
            public int compare(Seg a, Seg b) {
                return a.y0 < b.y0 ? -1 : (a.y0 == b.y0 ? 0 : 1);
            }
        });

        int k = 0;
        for (Seg s : segs) {
            if (s.members.size() == 1 && wide.contains(s.members.get(0))) {
                res[k++] = s.members.get(0);
                continue;
            }
            for (List<Integer> col : clusterColumns(s.members, blocks, pageW)) {
                Collections.sort(col, new Comparator<Integer>() {
                    @Override
                    public int compare(Integer a, Integer b) {
                        float ya = bl.get(a).y0, yb = bl.get(b).y0;
                        return ya < yb ? -1 : (ya == yb ? 0 : 1);
                    }
                });
                for (int idx : col) res[k++] = idx;
            }
        }
        return res;
    }

    /** 段内按区块横向中心聚栏：中心差超过 0.10 页宽就换栏，栏按左边界从左到右 */
    private static List<List<Integer>> clusterColumns(List<Integer> members,
                                                      final List<LayoutDetector.Region> blocks, int pageW) {
        final float thr = Math.max(80f, pageW * 0.10f);
        List<Integer> sorted = new ArrayList<>(members);
        Collections.sort(sorted, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                float ca = (blocks.get(a).x0 + blocks.get(a).x1) / 2f;
                float cb = (blocks.get(b).x0 + blocks.get(b).x1) / 2f;
                return ca < cb ? -1 : (ca == cb ? 0 : 1);
            }
        });
        List<List<Integer>> cols = new ArrayList<>();
        for (int idx : sorted) {
            float c = (blocks.get(idx).x0 + blocks.get(idx).x1) / 2f;
            if (!cols.isEmpty()) {
                int last = cols.get(cols.size() - 1).get(0);
                float lc = (blocks.get(last).x0 + blocks.get(last).x1) / 2f;
                if (c - lc <= thr) {
                    cols.get(cols.size() - 1).add(idx);
                    continue;
                }
            }
            List<Integer> nc = new ArrayList<>();
            nc.add(idx);
            cols.add(nc);
        }
        Collections.sort(cols, new Comparator<List<Integer>>() {
            @Override
            public int compare(List<Integer> a, List<Integer> b) {
                float xa = 1e9f, xb = 1e9f;
                for (int i : a) xa = Math.min(xa, blocks.get(i).x0);
                for (int i : b) xb = Math.min(xb, blocks.get(i).x0);
                return xa < xb ? -1 : (xa == xb ? 0 : 1);
            }
        });
        return cols;
    }

    private static class Seg {
        float y0;
        List<Integer> members = new ArrayList<>();
    }
}
