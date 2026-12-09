package com.zz.reader.pro.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 滤掉每页都重复的水印。
 *
 * 扫描版书常见"加微信 xxxx""某某制作 仅供学习"这类压在图上的字，每页都在，念一遍很干扰。
 * 光看"同一行出现多次"不行：正文里也有重复的短句。所以三条一起卡：
 * 一、短行；二、同一位置（水印贴在同一处，正文每页都在变）；三、同一位置攒够页数。
 * 带"微信、QQ、制作、仅供"这类字眼的水印两页就认；像页眉书名这种不带字眼的，要五页。
 *
 * 水印里的微信号、QQ 号每页可能不一样，比对前先把数字、字母、标点全去掉，只留汉字比骨架。
 * 账本按书存在识别缓存目录里，确认以后回头把前面几页已经认好的同样行也删掉，不用重认。
 */
public final class WatermarkFilter {

    /** 页高切成几档，水印位置基本固定在同一档 */
    private static final int BUCKETS = 12;
    /** 带这些字眼：同一档出现两页就认 */
    private static final int PAGES_MARKED = 2;
    /** 不带字眼：同一档要出现五页才认，防止把正文里重复的短句当水印 */
    private static final int PAGES_PLAIN = 5;
    /** 只针对短行；水印不会是一整段 */
    private static final int MAX_BONE = 30;

    /** 页面上沿、下沿这一截里出现的纯数字才当页码，中间的一律当正文 */
    private static final float EDGE_TOP = 0.10f;
    private static final float EDGE_BOTTOM = 0.90f;

    /** 水印常见的字眼，命中就当它是水印 */
    private static final String[] MARKERS = {
            "微信", "威信", "薇信", "QQ", "qq", "群", "公众号", "制作", "整理", "扫描",
            "仅供", "学习", "交流", "下载", "免费", "电子书", "电子版", "高清", "版",
            "淘宝", "店铺", "联系", "客服", "禁", "销售", "转载", "出品", "翻印", "水印"
    };

    private WatermarkFilter() {
    }

    /** 一次判断一页，用完必须 end() */
    public static final class Session {

        private final File dir;
        private final int pageNo;
        private final float pageH;
        private final Map<String, Hit> map = new HashMap<>();
        private boolean dirty;
        private final List<String> justConfirmed = new ArrayList<>();

        static final class Hit {
            String sample;
            /** 位置档 -> 在这个档上出现过的页号 */
            final Map<Integer, List<Integer>> byBucket = new HashMap<>();
        }

        public Session(File dir, int pageNo, int pageW, int pageH) {
            this.dir = dir;
            this.pageNo = pageNo;
            this.pageH = pageH <= 0 ? 1 : pageH;
            load();
        }

        /**
         * 这一行是不是水印（返回 true 就别念）。
         * 页码、纯数字行当场判掉，其余要靠跨页攒够次数。
         */
        public boolean isWatermark(String text, float left, float top, float w, float h) {
            if (text == null) return false;
            String raw = text.trim();
            if (raw.isEmpty()) return false;
            String bone = boneOf(raw);
            if (bone.length() < 2) {
                // 骨架化以后什么都不剩：页码、纯数字、纯符号。页码只出现在页面首尾，
                // 正文中间的独立数字（年份、编号、诗句序号、表格里的数值）要留住。
                return inPageEdge(top, h) && digitsOnly(raw);
            }
            if (bone.length() > MAX_BONE) return false;

            int bucket = Math.min(BUCKETS - 1, Math.max(0, (int) (top / pageH * BUCKETS)));
            Hit hit = map.get(bone);
            if (hit == null) {
                hit = new Hit();
                hit.sample = raw;
                map.put(bone, hit);
                dirty = true;
            }
            List<Integer> pages = hit.byBucket.get(bucket);
            if (pages == null) {
                pages = new ArrayList<>();
                hit.byBucket.put(bucket, pages);
                dirty = true;
            }
            if (pages.contains(pageNo)) return false;      // 同一页里重复的行，交给原有去重
            pages.add(pageNo);
            dirty = true;

            int need = marked(raw) ? PAGES_MARKED : PAGES_PLAIN;
            if (pages.size() < need) return false;

            if (!justConfirmed.contains(bone)) {
                justConfirmed.add(bone);
                cleanOldPages(bone);
            }
            return true;
        }

        /** 这一行是不是贴在页面首尾：页眉页脚区，页码、文件刊头都在这两条带子里 */
        private boolean inPageEdge(float top, float h) {
            float bottom = top + (h > 0 ? h : 0);
            return top <= pageH * EDGE_TOP || bottom >= pageH * EDGE_BOTTOM;
        }

        /** 存账本 */
        public void end() {
            if (!dirty) return;
            try {
                if (dir != null) dir.mkdirs();
                File f = new File(dir, ".watermark");
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, Hit> e : map.entrySet()) {
                    Hit h = e.getValue();
                    String sample = h.sample == null ? "" : h.sample.replace('\t', ' ').replace('\n', ' ');
                    for (Map.Entry<Integer, List<Integer>> b : h.byBucket.entrySet()) {
                        if (b.getValue().isEmpty()) continue;
                        sb.append(e.getKey()).append('\t')
                                .append(b.getKey()).append('\t')
                                .append(join(b.getValue())).append('\t')
                                .append(sample).append('\n');
                    }
                }
                try (FileOutputStream fos = new FileOutputStream(f, false)) {
                    OutputStreamWriter ow = new OutputStreamWriter(fos, "UTF-8");
                    ow.write(sb.toString());
                    ow.flush();
                }
                dirty = false;
            } catch (Throwable ignore) {
            }
        }

        /** 确认某一行是水印以后，把这本书前面已经认好的页里同样的行删掉 */
        private void cleanOldPages(String bone) {
            if (dir == null) return;
            File[] fs = dir.listFiles();
            if (fs == null) return;
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("p") || !n.endsWith(".txt")) continue;
                int no;
                try {
                    no = Integer.parseInt(n.substring(1, n.length() - 4));
                } catch (Throwable e) {
                    continue;
                }
                if (no >= pageNo) continue;                 // 后面还没写出来的页不用管
                try {
                    String text = read(f);
                    String out = dropLines(text, bone);
                    if (!out.equals(text)) write(f, out);
                } catch (Throwable ignore) {
                }
            }
        }

        private void load() {
            if (dir == null) return;
            File f = new File(dir, ".watermark");
            if (!f.exists()) return;
            try {
                String all = read(f);
                for (String line : all.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    String[] p = line.split("\t", -1);
                    if (p.length < 3) continue;
                    int bucket;
                    try {
                        bucket = Integer.parseInt(p[1].trim());
                    } catch (Throwable e) {
                        continue;
                    }
                    Hit hit = map.get(p[0]);
                    if (hit == null) {
                        hit = new Hit();
                        hit.sample = p.length > 3 ? p[3] : "";
                        map.put(p[0], hit);
                    }
                    List<Integer> pages = new ArrayList<>();
                    for (String s : p[2].split(",")) {
                        try {
                            pages.add(Integer.parseInt(s.trim()));
                        } catch (Throwable ignore) {
                        }
                    }
                    hit.byBucket.put(bucket, pages);
                }
            } catch (Throwable ignore) {
            }
        }
    }

    /** 带水印常见字眼 */
    private static boolean marked(String raw) {
        String low = raw.toLowerCase();
        for (String m : MARKERS) {
            if (low.contains(m.toLowerCase())) return true;
        }
        return false;
    }

    /** 删掉文本里骨架等于给定骨架的整行（水印本来各占一行，整行删就够） */
    private static String dropLines(String text, String bone) {
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (boneOf(line).equals(bone)) continue;        // 整行就是水印
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    /** 只留汉字，数字、字母、标点、空格全去掉，得到"骨架" */
    public static String boneOf(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) sb.append(c);
        }
        return sb.toString();
    }

    /** 全是数字、符号、空格这种，当作页码 */
    static boolean digitsOnly(String s) {
        int d = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isDigit(c)) d++;
            else if (c == ' ' || c == '-' || c == '—' || c == '·' || c == '－') continue;
            else return false;
        }
        return d > 0 && d <= 6;
    }

    private static String join(List<Integer> l) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(l.get(i));
        }
        return sb.toString();
    }

    private static String read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.max(1, Math.min(f.length(), 8 << 20))];
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r <= 0) break;
                n += r;
            }
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return new String(out, "UTF-8");
        }
    }

    private static void write(File f, String s) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f, false)) {
            OutputStreamWriter ow = new OutputStreamWriter(fos, "UTF-8");
            ow.write(s);
            ow.flush();
        }
    }
}
