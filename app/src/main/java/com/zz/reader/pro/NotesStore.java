package com.zz.reader.pro;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * 段落级的标记与笔记，按书存放。
 * 只记录段落序号与引文片段，正文本身仍来自原书，删掉这份记录书也不受影响。
 */
public class NotesStore {

    public static class Item {
        public int para;
        public int page;
        public String chapter = "";
        public boolean mark;
        public long time;
        public String text = "";
        public String note = "";
        /** 选区的结束段与段内起止位置；单段笔记时 endPara 等于 para、两个位置都为 0 */
        public int endPara;
        public int startChar;
        public int endChar;

        /** 是否为一个跨句、跨段的连续选区 */
        public boolean isRange() {
            return endPara > para || endChar > startChar;
        }
    }

    private final SharedPreferences sp;

    public NotesStore(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("reader_notes", Context.MODE_PRIVATE);
    }

    public List<Item> list(String uri) {
        List<Item> out = new ArrayList<>();
        String all = sp.getString("nt:" + uri, "");
        if (all == null || all.isEmpty()) return out;
        for (String line : all.split("\n")) {
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            if (f.length < 7) continue;
            Item it = new Item();
            it.para = parseInt(f[0]);
            it.page = parseInt(f[1]);
            it.chapter = f[2];
            it.mark = "1".equals(f[3]);
            it.time = parseLong(f[4]);
            it.text = f[5];
            it.note = f[6];
            if (f.length >= 10) {
                it.endPara = parseInt(f[7]);
                it.startChar = parseInt(f[8]);
                it.endChar = parseInt(f[9]);
            }
            if (it.endPara < it.para) it.endPara = it.para;
            out.add(it);
        }
        return out;
    }

    public Item find(String uri, int para) {
        for (Item it : list(uri)) if (it.para == para && !it.isRange()) return it;
        return null;
    }

    public boolean isMarked(String uri, int para) {
        Item it = find(uri, para);
        return it != null && it.mark;
    }

    /** 切换这一段的标记；这一段只有笔记没有标记时，标记与笔记并存 */
    public boolean toggleMark(String uri, int para, int page, String chapter, String text) {
        List<Item> all = list(uri);
        Item hit = null;
        for (Item it : all) if (it.para == para && !it.isRange()) hit = it;
        boolean now;
        if (hit == null) {
            hit = newItem(para, page, chapter, text);
            hit.mark = true;
            all.add(hit);
            now = true;
        } else {
            hit.mark = !hit.mark;
            now = hit.mark;
            if (!hit.mark && (hit.note == null || hit.note.trim().isEmpty())) all.remove(hit);
        }
        save(uri, all);
        return now;
    }

    public void putNote(String uri, int para, int page, String chapter, String text, String note) {
        List<Item> all = list(uri);
        Item hit = null;
        for (Item it : all) if (it.para == para && !it.isRange()) hit = it;
        if (hit == null) {
            hit = newItem(para, page, chapter, text);
            all.add(hit);
        }
        hit.note = note == null ? "" : note.trim();
        if (hit.note.isEmpty() && !hit.mark) all.remove(hit);
        else hit.time = System.currentTimeMillis();
        save(uri, all);
    }

    /**
     * 保存一条选区笔记：从 startPara 的 startChar 起，到 endPara 的 endChar 止。
     * 同一个起点段只留一条选区记录，再次保存视为修改。
     */
    public void putRange(String uri, int startPara, int startChar, int endPara, int endChar,
                         int page, String chapter, String text, String note) {
        List<Item> all = list(uri);
        Item hit = null;
        for (Item it : all) {
            if (it.para == startPara && it.isRange()) hit = it;
        }
        if (hit == null) {
            hit = newItem(startPara, page, chapter, text);
            all.add(hit);
        }
        hit.endPara = Math.max(startPara, endPara);
        hit.startChar = Math.max(0, startChar);
        hit.endChar = Math.max(0, endChar);
        hit.note = note == null ? "" : note.trim();
        if (hit.note.isEmpty() && !hit.mark) {
            // 空笔记也保留一条记录，作为选区标记
            hit.mark = true;
        }
        hit.time = System.currentTimeMillis();
        save(uri, all);
    }

    /** 某一段被哪些选区覆盖，用于渲染时给上下各段补底色 */
    public List<Item> ranges(String uri) {
        List<Item> out = new ArrayList<>();
        for (Item it : list(uri)) if (it.isRange()) out.add(it);
        return out;
    }

    public void remove(String uri, int para) {
        List<Item> all = list(uri);
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).para == para && !all.get(i).isRange()) {
                all.remove(i);
                break;
            }
        }
        save(uri, all);
    }

    /** 按选区标识精确删除，避免同一段起点的普通笔记与选区笔记互相误删 */
    public void removeItem(String uri, int para, int endPara, int startChar) {
        List<Item> all = list(uri);
        for (int i = 0; i < all.size(); i++) {
            Item it = all.get(i);
            if (it.para == para && it.endPara == endPara && it.startChar == startChar) {
                all.remove(i);
                break;
            }
        }
        save(uri, all);
    }

    public int countOnPage(String uri, int page) {
        int n = 0;
        for (Item it : list(uri)) if (it.page == page) n++;
        return n;
    }

    private Item newItem(int para, int page, String chapter, String text) {
        Item it = new Item();
        it.para = para;
        it.page = page;
        it.chapter = safe(chapter);
        String t = text == null ? "" : text.replace('\n', ' ').replace('\t', ' ');
        if (t.length() > 60) t = t.substring(0, 60) + "…";
        it.text = t;
        it.time = System.currentTimeMillis();
        return it;
    }

    private void save(String uri, List<Item> all) {
        StringBuilder sb = new StringBuilder();
        for (Item it : all) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(it.para).append('\t')
                    .append(it.page).append('\t')
                    .append(safe(it.chapter)).append('\t')
                    .append(it.mark ? "1" : "0").append('\t')
                    .append(it.time).append('\t')
                    .append(safe(it.text)).append('\t')
                    .append(safe(it.note)).append('\t')
                    .append(it.endPara > 0 ? it.endPara : it.para).append('\t')
                    .append(it.startChar).append('\t')
                    .append(it.endChar);
        }
        sp.edit().putString("nt:" + uri, sb.toString()).apply();
    }

    private static String safe(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ');
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable e) {
            return 0;
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable e) {
            return 0;
        }
    }
}
