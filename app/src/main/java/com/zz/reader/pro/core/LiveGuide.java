package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 取景识别的两条判定：方向提示与增量去重。
 * 参数与电脑端手机网页那套完全一致（包围盒中心偏移 13%、行高中位占比 1.8%/11.5%、
 * 横向跨度 30%），改一处两端方法一致。
 */
public final class LiveGuide {

    public static class Hint {
        public String text = "";
        public boolean aligned = false;
    }

    /**
     * 说手机该往哪边移：文字整体偏画面右侧，就让手机往右移。
     * 文字太小/太大优先判，这时左右微调没有意义。
     */
    public static Hint guide(List<OcrEngine.FrameLine> lines, int w, int h) {
        Hint hint = new Hint();
        if (lines == null || lines.isEmpty()) {
            hint.text = "没有看到文字，请把镜头对准书页";
            return hint;
        }
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -1e9f, y1 = -1e9f;
        int chars = 0;
        for (OcrEngine.FrameLine l : lines) {
            if (l.l < x0) x0 = l.l;
            if (l.t < y0) y0 = l.t;
            if (l.r > x1) x1 = l.r;
            if (l.b > y1) y1 = l.b;
            chars += l.text == null ? 0 : l.text.length();
        }
        float[] hs = new float[lines.size()];
        for (int i = 0; i < lines.size(); i++) hs[i] = lines.get(i).b - lines.get(i).t;
        java.util.Arrays.sort(hs);
        float medH = hs[hs.length / 2];
        float ratio = h > 0 ? medH / h : 0f;
        float dx = ((x0 + x1) / 2f - w / 2f) / w;
        float dy = ((y0 + y1) / 2f - h / 2f) / h;

        if (ratio > 0 && ratio < 0.018f) {
            hint.text = "文字太小了，请把手机再靠近一点";
            return hint;
        }
        if (ratio > 0.115f) {
            hint.text = "文字太大了，请稍微拿远一点";
            return hint;
        }
        if (Math.abs(dx) > 0.13f) {
            hint.text = "把手机向" + (dx > 0 ? "右" : "左") + "移一点";
            return hint;
        }
        if (Math.abs(dy) > 0.13f) {
            hint.text = "把手机向" + (dy > 0 ? "下" : "上") + "移一点";
            return hint;
        }
        if (chars < 4) {
            hint.text = "只看到几个字，请再对准整行文字";
            return hint;
        }
        if (w > 0 && (x1 - x0) < w * 0.30f) {
            // 看到了字但只占画面中间一小段：多半只框住半行，先提示把整行放进来
            hint.text = "只看到半行，请把整行放进画面";
            return hint;
        }
        hint.text = "已对准，正在识别";
        hint.aligned = true;
        return hint;
    }

    /** 画面里一行代表的高度占比，给"太远/太近"之外的自适应判断留口子 */
    public static float medianLineRatio(List<OcrEngine.FrameLine> lines, int h) {
        if (lines == null || lines.isEmpty() || h <= 0) return 0f;
        float[] hs = new float[lines.size()];
        for (int i = 0; i < lines.size(); i++) hs[i] = lines.get(i).b - lines.get(i).t;
        java.util.Arrays.sort(hs);
        return hs[hs.length / 2] / h;
    }

    /** 本帧相对已经追加过的行，新冒出来的那几行（连续取景时相邻帧高度重复） */
    public static List<String> newLines(List<String> seen, List<OcrEngine.FrameLine> lines, int keep) {
        List<String> added = new ArrayList<>();
        if (lines == null) return added;
        List<String> cur = new ArrayList<>();
        for (OcrEngine.FrameLine l : lines) {
            String s = key(l.text);
            if (!s.isEmpty()) cur.add(s);
        }
        if (cur.isEmpty()) return added;
        for (String s : cur) {
            if (seen.contains(s)) continue;
            added.add(s);
            seen.add(s);
        }
        // 只记最近 keep 行，画面翻页后旧行自然被淘汰，不会一直挡着新行
        while (seen.size() > keep) seen.remove(0);
        return added;
    }

    private static String key(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    /** 朗读用：把新增几行接成一句 */
    public static String join(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String s : lines) {
            if (s == null || s.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append('，');
            sb.append(s.trim());
        }
        return sb.toString();
    }

    public static String pct(float ratio) {
        return String.format(Locale.CHINA, "%.0f%%", ratio * 100);
    }
}
