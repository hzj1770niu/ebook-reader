package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.List;

/** 一章：由若干"文本段"和"插图"按原始顺序组成 */
public class Chapter {
    public String title = "";
    /** 标题是程序凑出来的（如"第 3 节""正文"），不是书里原有的文字：这种标题不当作正文标题块插进去 */
    public boolean autoTitle = false;
    public final List<Item> items = new ArrayList<>();
    /** 这一章（PDF 的一页）还在等本地识别结果，识别完就地替换 */
    public boolean pendingOcr = false;
    /** 这一章（PDF 的一页）的文字层还没读出来，后台读完就地替换 */
    public boolean pendingFill = false;

    public Chapter() {
    }

    public Chapter(String title) {
        this.title = title == null ? "" : title;
    }

    public Chapter(String title, boolean autoTitle) {
        this.title = title == null ? "" : title;
        this.autoTitle = autoTitle;
    }

    /**
     * 加正文。整页文字（PDF 的一页、OCR 的一页）不能当成一个整段塞进来：
     * 一个段落高过一页时排版只能让它独占一页，超出的部分在分页模式下看不到，会漏字。
     * 所以这里按行切开，按空行分段，每块最多几行、几十到一百多字，保证任何字号下都排得下。
     */
    public void addText(String s) {
        if (s == null) return;
        String t = s.replace("\r", "").trim();
        if (t.isEmpty()) return;
        if (!t.contains("\n") && t.length() <= 120) {
            items.add(Item.text(t));
            return;
        }
        runLengthCap(t);
        return;
    }

    private void runLengthCap(String t) {
        StringBuilder cur = new StringBuilder();
        int lines = 0;
        for (String raw : t.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                flush(cur);
                lines = 0;
                continue;
            }
            // 一行本身就特别长（没有换行的排版），按句号再切
            while (line.length() > 240) {
                int cut = line.lastIndexOf('。', 240);
                if (cut < 40) cut = line.lastIndexOf('，', 240);
                if (cut < 40) cut = 240;
                flush(cur);
                lines = 0;
                items.add(Item.text(line.substring(0, cut + 1).trim()));
                line = line.substring(cut + 1).trim();
            }
            if (line.isEmpty()) continue;
            // 标题、小标题这类短行自己占一块，别和下一段话黏在一起
            if (cur.length() > 0 && line.length() <= 14 && !hasPunct(line)) {
                flush(cur);
                lines = 0;
            }
            // 断行要落在句子上：以前是攒满 3 行或 120 字就断，一句话正好跨过这个边界时，
            // 前后两半各成一块、各念一遍，中间就空出一拍，听着断断续续。
            boolean soft = (cur.length() + line.length() > 120 || lines >= 3);
            boolean hard = (cur.length() + line.length() > 240 || lines >= 6);
            if (soft && (hard || cur.length() == 0 || endsSentence(line))) {
                flush(cur);
                lines = 0;
            }
            if (cur.length() > 0) cur.append('　');
            cur.append(line);
            lines++;
        }
        flush(cur);
    }

    /** 这一行里有没有逗号类标点，判断是不是"半句话" */
    private static boolean hasPunct(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if ("。，、；：！？…．,;:!?".indexOf(c) >= 0) return true;
        }
        return false;
    }

    /** 这一行是不是说到句号了（句号、叹号、问号、分号、省略号、右引号收尾都算） */
    private static boolean endsSentence(String line) {
        if (line == null || line.isEmpty()) return false;
        char c = line.charAt(line.length() - 1);
        return "。！？；…．!?」』”\"）)】》".indexOf(c) >= 0;
    }

    private static int countLines(StringBuilder sb) {
        int n = 1;
        for (int i = 0; i < sb.length(); i++) if (sb.charAt(i) == '\n') n++;
        return n;
    }

    private void flush(StringBuilder cur) {
        String v = cur.toString().trim();
        cur.setLength(0);
        if (!v.isEmpty()) items.add(Item.text(v));
    }

    public void addImage(String path, String alt) {
        if (path == null || path.isEmpty()) return;
        items.add(Item.image(path, alt));
    }

    public boolean hasText() {
        for (Item i : items) {
            if (!i.isImage && !i.text.trim().isEmpty()) return true;
        }
        return false;
    }

    public static class Item {
        public final boolean isImage;
        public final String text;
        public final String imagePath;
        public final String alt;

        private Item(boolean isImage, String text, String imagePath, String alt) {
            this.isImage = isImage;
            this.text = text;
            this.imagePath = imagePath;
            this.alt = alt;
        }

        public static Item text(String s) {
            return new Item(false, s, null, null);
        }

        public static Item image(String path, String alt) {
            return new Item(true, null, path, alt);
        }
    }
}
