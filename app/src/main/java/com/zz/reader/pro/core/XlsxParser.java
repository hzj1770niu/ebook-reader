package com.zz.reader.pro.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Excel（xlsx / xlsm）解析：每个工作表一章。
 * 首行当表头，之后每行按“列名 内容”成对念出，一行一段，读屏可逐行移动收听。
 * XML 用一个极简的扫描器读，不依赖第三方库，逻辑也可在电脑上单独验证。
 */
public class XlsxParser implements BookParser {

    private ZipFile zip;
    private final List<String> shared = new ArrayList<>();
    private final Map<String, String> wbRels = new HashMap<>();
    private final Map<String, String> lastHeaders = new java.util.LinkedHashMap<>();

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        ZipFile zf;
        try {
            zf = new ZipFile(file);
        } catch (Exception e) {
            throw new ParseException("这个表格打不开，可能文件已损坏", e);
        }
        this.zip = zf;
        shared.clear();
        wbRels.clear();
        try {
            if (zip.getEntry("xl/workbook.xml") == null) {
                throw new ParseException("这不是有效的 Excel 工作簿（xlsx）");
            }
            readSharedStrings();
            readWorkbookRels();

            Book book = new Book();
            book.format = "XLSX";
            book.encoding = "UTF-8";
            book.title = TextUtil.cleanTitle(TxtParser.stripExtension(file.getName()));
            book.author = "";

            List<Chapter> chapters = readWorkbook();
            if (chapters.isEmpty()) throw new ParseException("这个表格里没有可读的内容");
            book.chapters.addAll(chapters);
            return book;
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
            this.zip = null;
        }
    }

    private void readSharedStrings() {
        String xml = readText("xl/sharedStrings.xml");
        if (xml == null) return;
        X x = new X(xml);
        StringBuilder cur = null;
        int rph = 0;
        boolean inT = false;
        while (x.next()) {
            if (x.type == X.START) {
                if ("si".equals(x.name)) cur = new StringBuilder();
                else if ("rPh".equals(x.name)) rph++;
                else if ("t".equals(x.name)) inT = true;
            } else if (x.type == X.TEXT) {
                if (inT && cur != null && rph == 0) cur.append(x.text);
            } else if (x.type == X.END) {
                if ("t".equals(x.name)) inT = false;
                else if ("si".equals(x.name) && cur != null) {
                    shared.add(cur.toString());
                    cur = null;
                } else if ("rPh".equals(x.name) && rph > 0) {
                    rph--;
                }
            }
        }
    }

    private void readWorkbookRels() {
        String xml = readText("xl/_rels/workbook.xml.rels");
        if (xml == null) return;
        X x = new X(xml);
        while (x.next()) {
            if (x.type == X.START && "Relationship".equals(x.name)) {
                String id = x.attr("Id");
                String target = x.attr("Target");
                if (id != null && target != null) wbRels.put(id, target);
            }
        }
    }

    private List<Chapter> readWorkbook() {
        List<Chapter> out = new ArrayList<>();
        String xml = readText("xl/workbook.xml");
        if (xml == null) return out;
        List<String[]> sheets = new ArrayList<>();
        X x = new X(xml);
        while (x.next()) {
            if (x.type == X.START && "sheet".equals(x.name)) {
                String nm = x.attr("name");
                String rid = x.attr("id");
                String target = rid == null ? null : wbRels.get(rid);
                if (target == null) continue;
                String path = target.startsWith("/") ? target.substring(1) : "xl/" + target;
                sheets.add(new String[]{nm == null ? "工作表" : nm, path});
            }
        }
        for (String[] sh : sheets) {
            Chapter ch = new Chapter(sh[0], false);
            readSheet(sh[1], ch);
            if (!ch.items.isEmpty()) out.add(ch);
        }
        return out;
    }

    private void readSheet(String path, Chapter ch) {
        String xml = readText(path);
        if (xml == null) return;
        Map<String, String> headers = new java.util.LinkedHashMap<>();
        List<String[]> rows = new ArrayList<>();
        X x = new X(xml);
        int rowNo = 0;
        StringBuilder line = null;
        boolean inCell = false;
        String cellRef = null;
        String cellType = null;
        StringBuilder val = new StringBuilder();
        while (x.next()) {
            if (x.type == X.START) {
                if ("row".equals(x.name) && !x.selfClose) {
                    String r = x.attr("r");
                    rowNo = parseInt(r, rowNo + 1);
                    line = new StringBuilder();
                } else if ("c".equals(x.name)) {
                    cellRef = x.attr("r");
                    cellType = x.attr("t");
                    val.setLength(0);
                    inCell = !x.selfClose;
                }
            } else if (x.type == X.TEXT) {
                if (inCell) val.append(x.text);
            } else if (x.type == X.END) {
                if ("c".equals(x.name)) {
                    if (line != null && inCell) addCell(line, cellRef, cellType, val);
                    inCell = false;
                } else if ("row".equals(x.name)) {
                    if (line != null && line.length() > 0) {
                        rows.add(new String[]{String.valueOf(rowNo), "第" + rowNo + "行：" + line});
                    }
                    line = null;
                }
            }
        }
        buildTable(rows, headers, ch);
    }

    private void addCell(StringBuilder line, String ref, String type, StringBuilder raw) {
        String text = cellText(type, raw);
        if (text.isEmpty()) return;
        if (line.length() > 0) line.append("；");
        line.append(colOf(ref)).append(" ").append(text);
    }

    private String cellText(String type, StringBuilder raw) {
        String v = raw == null ? "" : raw.toString().trim();
        if (type == null) return v;
        if ("s".equals(type)) {
            try {
                int i = Integer.parseInt(v);
                return i >= 0 && i < shared.size() ? shared.get(i).trim() : "";
            } catch (Throwable e) {
                return "";
            }
        }
        if ("b".equals(type)) return "TRUE".equalsIgnoreCase(v) ? "是" : "否";
        return v;
    }

    private String colOf(String ref) {
        if (ref == null || ref.isEmpty()) return "未知列";
        int i = 0;
        while (i < ref.length() && Character.isLetter(ref.charAt(i))) i++;
        return i == 0 ? "未知列" : ref.substring(0, i) + "列";
    }

    private int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable e) {
            return def;
        }
    }

    /**
     * 表头不一定在第一行：很多表格首行只有标题（合并成一格），第二行才是栏目。
     * 取第一行“至少两个有内容的格”作表头，它上面的行按标题念。
     */
    private void buildTable(List<String[]> rows, Map<String, String> headers, Chapter ch) {
        if (rows.isEmpty()) return;
        int headIdx = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (cellCount(rows.get(i)[1]) >= 2) {
                headIdx = i;
                break;
            }
        }
        for (int i = 0; i < headIdx; i++) {
            String title = rows.get(i)[1].replaceFirst("^第\\d+行：", "").trim();
            if (cellCount(rows.get(i)[1]) == 1) {
                int sp = title.indexOf(' ');
                if (sp > 0) title = title.substring(sp + 1).trim();
            }
            if (!title.isEmpty()) ch.addText("标题：" + title);
        }
        String head = rows.get(headIdx)[1];
        collectHeaders(head, headers);
        lastHeaders.clear();
        lastHeaders.putAll(headers);
        ch.addText("表头：" + headerLine(head, headers));
        for (int i = headIdx + 1; i < rows.size(); i++) {
            String body = rows.get(i)[1];
            if (isSummary(body)) {
                String sum = summaryLine(body);
                if (!sum.isEmpty()) ch.addText(sum);
                continue;
            }
            String relabeled = relabel(body, headers);
            if (relabeled != null && !relabeled.isEmpty()) ch.addText(relabeled);
        }
    }

    /** 合计行：首格就是“合计 / 总计 / 小计”，单独念成一句，不带列名重复 */
    private boolean isSummary(String line) {
        int idx = line.indexOf('：');
        if (idx < 0) return false;
        String first = line.substring(idx + 1).split("；")[0];
        int sp = first.indexOf(' ');
        String v = sp > 0 ? first.substring(sp + 1).trim() : first.trim();
        return v.equals("合计") || v.equals("总计") || v.equals("小计") || v.equals("共");
    }

    private String summaryLine(String line) {
        int idx = line.indexOf('：');
        if (idx < 0) return "";
        String[] parts = line.substring(idx + 1).split("；");
        StringBuilder sb = new StringBuilder(parts[0].substring(Math.max(0, parts[0].indexOf(' ') + 1)).trim());
        sb.append("：");
        for (int i = 1; i < parts.length; i++) {
            int sp = parts[i].indexOf(' ');
            if (sp <= 0) continue;
            String col = parts[i].substring(0, sp).replace("列", "");
            String val = parts[i].substring(sp + 1);
            String name = headersLookup(col);
            sb.append(name).append(" ").append(val);
            if (i < parts.length - 1) sb.append("；");
        }
        return sb.toString();
    }

    private String headersLookup(String col) {
        String name = lastHeaders.get(col);
        return name == null ? col + "列" : name;
    }

    private int cellCount(String line) {
        int idx = line.indexOf('：');
        if (idx < 0 || idx == line.length() - 1) return 0;
        String body = line.substring(idx + 1);
        if (body.isEmpty()) return 0;
        return body.split("；").length;
    }

    /** 表头念成“表头：姓名；年龄；部门”，不带列字母，听起来更像表格的栏目 */
    private String headerLine(String head, Map<String, String> headers) {
        if (headers.isEmpty()) return head.replaceFirst("^第\\d+行：", "");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (sb.length() > 0) sb.append("；");
            sb.append(e.getValue());
        }
        return sb.toString();
    }

    private void collectHeaders(String head, Map<String, String> headers) {
        int idx = head.indexOf('：');
        if (idx < 0) return;
        for (String p : head.substring(idx + 1).split("；")) {
            int sp = p.indexOf(' ');
            if (sp <= 0) continue;
            String col = p.substring(0, sp).replace("列", "");
            String name = p.substring(sp + 1).trim();
            if (!name.isEmpty()) headers.put(col, name);
        }
    }

    private String relabel(String line, Map<String, String> headers) {
        if (headers.isEmpty()) return line;
        int idx = line.indexOf('：');
        if (idx < 0) return line;
        StringBuilder sb = new StringBuilder(line.substring(0, idx + 1));
        boolean first = true;
        for (String p : line.substring(idx + 1).split("；")) {
            int sp = p.indexOf(' ');
            if (sp <= 0) continue;
            String col = p.substring(0, sp).replace("列", "");
            String val = p.substring(sp + 1);
            String name = headers.get(col);
            if (!first) sb.append("；");
            first = false;
            sb.append(name == null ? col + "列" : name).append(" ").append(val);
        }
        return sb.toString();
    }

    private String readText(String name) {
        ZipEntry e = zip.getEntry(name);
        if (e == null) return null;
        try (InputStream in = zip.getInputStream(e)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable e2) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 极简 XML 扫描

    private static final class X {
        static final int START = 1, END = 2, TEXT = 3;

        private final String s;
        private int i = 0;
        int type;
        boolean selfClose;
        String name = "";
        String text = "";
        private final Map<String, String> attrs = new HashMap<>();

        X(String s) {
            this.s = s == null ? "" : s;
        }

        String attr(String k) {
            String v = attrs.get(k);
            if (v != null) return v;
            for (Map.Entry<String, String> e : attrs.entrySet()) {
                if (e.getKey().endsWith(":" + k)) return e.getValue();
            }
            return null;
        }

        String text() {
            return text;
        }

        boolean next() {
            while (i < s.length()) {
                int lt = s.indexOf('<', i);
                if (lt < 0) return false;
                if (lt > i) {
                    String raw = s.substring(i, lt);
                    i = lt;
                    String t = unescape(raw);
                    if (!t.trim().isEmpty()) {
                        type = TEXT;
                        text = t;
                        return true;
                    }
                    continue;
                }
                int gt = s.indexOf('>', i);
                if (gt < 0) return false;
                String tag = s.substring(i + 1, gt);
                i = gt + 1;
                if (tag.startsWith("?") || tag.startsWith("!")) continue;
                attrs.clear();
                if (tag.startsWith("/")) {
                    type = END;
                    name = tag.substring(1).trim();
                    text = "";
                    return true;
                }
                boolean self = tag.endsWith("/");
                if (self) tag = tag.substring(0, tag.length() - 1);
                selfClose = self;
                type = START;
                name = "";
                text = "";
                int k = 0;
                while (k < tag.length() && !Character.isWhitespace(tag.charAt(k))) {
                    name += tag.charAt(k);
                    k++;
                }
                while (k < tag.length()) {
                    while (k < tag.length() && Character.isWhitespace(tag.charAt(k))) k++;
                    int eq = tag.indexOf('=', k);
                    if (eq < 0) break;
                    String an = tag.substring(k, eq).trim();
                    int q1 = tag.indexOf('"', eq);
                    if (q1 < 0) break;
                    int q2 = tag.indexOf('"', q1 + 1);
                    if (q2 < 0) break;
                    attrs.put(an, unescape(tag.substring(q1 + 1, q2)));
                    k = q2 + 1;
                }
                return true;
            }
            return false;
        }

        private static String unescape(String t) {
            if (t.indexOf('&') < 0) return t;
            return t.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&");
        }
    }
}
