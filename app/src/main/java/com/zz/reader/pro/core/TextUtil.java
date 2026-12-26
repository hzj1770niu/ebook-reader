package com.zz.reader.pro.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TextUtil {

    /**
     * 章节标题的多套规则，按顺序试，任一命中就当成一章的开头。
     * 小说 TXT 的写法太杂，单条正则覆盖不住：带序号的中文/阿拉伯数字、卷/章/回/节/部/篇/话，
     * 序号在后（卷一），各种前后缀（序章、楔子、番外一），括号包住的，英文 Chapter/Part/Section。
     */
    /** 章节字样开头的强规则，允许的标题较长，网文常见「第一章 ×××××…」这种长标题 */
    private static final Pattern STRONG_HEAD = Pattern.compile(
            "^(第[〇零一二三四五六七八九十百千万两0-9０-９]{1,10}[章节回卷部篇集话幕]"
                    + "|[卷章回节部篇]\\s?[〇零一二三四五六七八九十百千万两0-9０-９]{1,8})");

    private static final Pattern[] CHAPTER_RULES = {
            // 第X章 / 第12回 / 第００1节，允许前面有括号和“【”，后面跟章名
            Pattern.compile("^【?\\[?\\(?第[〇零一二三四五六七八九十百千万两0-9０-９]{1,10}"
                    + "[章节回卷部篇集话幕]\\)?\\]?】?(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,32})?$"),
            // 卷一 风起、卷二
            Pattern.compile("^[卷章回节部篇]\\s?[〇零一二三四五六七八九十百千万两0-9０-９]{1,8}"
                    + "(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,32})?$"),
            // 序章、序言、序、楔子、引子、前言、后记、尾声、终章、大结局、番外一、外传、附录
            // 以及不带数字的卷名：上卷、中卷、下卷
            Pattern.compile("^(序章|序言|序|楔子|引子|前言|后记|尾声|终章|大结局|番外[〇零一二三四五六七八九十0-9]*"
                    + "|外传|附录|上卷|中卷|下卷)(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,32})?$"),
            // 整行被括号包住的标题：【第一章 开端】、（二）楔子、【尾声】
            Pattern.compile("^[【\\(（\\[][^。，！？；\\n]{1,32}[】\\)）\\]]$"),
            // Chapter 1 / CHAPTER 12 A new start / Chapter IV
            Pattern.compile("^[Cc][Hh]apter\\s*([0-9]{1,4}|[IVXLC]{1,8})"
                    + "(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,40})?$"),
            Pattern.compile("^[Pp]art\\s*([0-9]{1,4}|[IVXLC]{1,8})(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,40})?$"),
            Pattern.compile("^[Ss]ection\\s*([0-9]{1,4}|[IVXLC]{1,8})(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,40})?$"),
            // Episode 1 / Episode IV / EPISODE 12 归来
            Pattern.compile("^[Ee][Pp]isode\\s*([0-9]{1,4}|[IVXLC]{1,8})"
                    + "(\\s*[:：、．.]?\\s*[^。，！？；\\n]{0,40})?$"),
    };

    /**
     * 桌面端公共分章规则（moxiang_toc.TXT_RULE）原样移植。
     * 只作为新增的一档使用：命中才算，命中不了仍走上面的旧规则，
     * 保证原来能切出来的章节一条都不会丢。
     * 补齐旧规则缺的：自序、代序、引言、结语、跋，以及 Chapter 带中文数字的写法。
     */
    private static final String DESKTOP_TOC_RULE =
            "^(?:第[0-9零一二三四五六七八九十百千两〇]+[章节節回卷部篇集话]"
            + "|序章|序言|自序|代序|前言|引言|楔子|引子|尾声|终章|结语|后记|跋|番外"
            + "|卷[0-9零一二三四五六七八九十]+|上卷|中卷|下卷"
            + "|(?:CHAPTER|Chapter|chapter|EPISODE|Episode|episode|PART|Part|part)"
            + "[ \\u3000\\t]+(?:[0-9０-９]+|[IVXLCivxlc]+|[零一二三四五六七八九十百]+))"
            + "[ \\u3000\\t]*(?:[：:、·.．][ \\u3000\\t]*)?[^\\u3000]{0,30}$";

    private static final Pattern DESKTOP_TOC = Pattern.compile(DESKTOP_TOC_RULE);

    /** 不带序号的词头标题。这类词也常出现在正文句首，必须额外要求「词后无粘连」。 */
    private static final String[] WORD_HEADS = {
            "序章", "序言", "自序", "代序", "前言", "引言", "楔子",
            "引子", "尾声", "终章", "结语", "后记", "跋", "番外"
    };

    private TextUtil() {
    }

    /** 这一行是不是说到句号了（句号、叹号、问号、分号、省略号、右引号收尾都算） */
    public static boolean endsWithSentence(String line) {
        if (line == null || line.isEmpty()) return false;
        char c = line.charAt(line.length() - 1);
        return "。！？；…．!?」』”\"）)】》".indexOf(c) >= 0;
    }

    /**
     * 把"半句话就被换行打断"的文本接回整句。
     * 识别出来的每一行末尾都带换行，句号没到就换行时，读起来一句一顿。
     * 这里只在句号、问号、叹号收句的地方保留换行，其余换行直接接上；
     * 短标题（十四字以内且没有标点）自己站一行，不会被并进下一段。
     */
    public static String joinWrappedLines(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.indexOf('\n') < 0) return raw;
        StringBuilder out = new StringBuilder(raw.length());
        boolean haveLine = false;
        for (String rawLine : raw.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                haveLine = false;
                continue;
            }
            if (!haveLine) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                out.append(line);
                haveLine = true;
                continue;
            }
            String prev = prevLineOf(out);
            boolean prevEnds = endsWithSentence(prev);
            boolean shortHeading = line.length() <= 14 && !hasAnyPunct(line);
            if (prevEnds || shortHeading) {
                out.append('\n');
            } else {
                char a = out.charAt(out.length() - 1);
                char b = line.charAt(0);
                if (a < 128 && b < 128 && Character.isLetterOrDigit(a) && Character.isLetterOrDigit(b)) {
                    out.append(' ');
                }
            }
            out.append(line);
        }
        return out.toString();
    }

    private static String prevLineOf(StringBuilder sb) {
        int i = sb.length() - 1;
        while (i >= 0 && sb.charAt(i) == '\n') i--;
        int start = i;
        while (start >= 0 && sb.charAt(start) != '\n') start--;
        return sb.substring(start + 1, i + 1);
    }

    private static boolean hasAnyPunct(String line) {
        for (int i = 0; i < line.length(); i++) {
            if ("。，、；：！？…．,;:!?".indexOf(line.charAt(i)) >= 0) return true;
        }
        return false;
    }

    /**
     * 把任意空白行结构化为段落列表，保证每段不为空串。
     * 以前每行都要 split、trim、再过一次正则去尾空白：几十万行的长篇小说，
     * 光是这一步就要两三秒。现在按下标走一遍原串，不建中间数组、不逐行跑正则。
     */
    public static List<String> splitParagraphs(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        int n = raw.length();

        // 第一遍只数：是不是"软换行"（段落在句子中间断行）的长文
        int nonEmpty = 0;
        int endsPunct = 0;
        long totalLen = 0;
        int p = 0;
        while (p < n) {
            int[] b = nextLine(raw, p, n);
            int s = b[0], e = b[1];
            p = b[2];
            if (e > s) {
                nonEmpty++;
                totalLen += e - s;
                if (endsSentence(raw.charAt(e - 1))) endsPunct++;
            }
        }
        boolean softWrap = nonEmpty > 3 && (totalLen / nonEmpty) >= 50
                && endsPunct * 2 < nonEmpty;

        // 第二遍按行成段
        StringBuilder buf = new StringBuilder();
        p = 0;
        while (p < n) {
            int[] b = nextLine(raw, p, n);
            int s = b[0], e = b[1];
            p = b[2];
            if (e <= s) {
                if (!softWrap) continue;
                flush(buf, out);
                continue;
            }
            String t = raw.substring(s, e);
            if (t.indexOf('\u3000') >= 0) t = t.replace('\u3000', ' ');
            if (t.indexOf('\u200B') >= 0 || t.indexOf('\uFEFF') >= 0) {
                t = t.replace("\u200B", "").replace("\uFEFF", "");
                if (t.isEmpty()) continue;
            }
            if (softWrap) {
                if (buf.length() > 0 && !isAsciiWord(buf.charAt(buf.length() - 1))
                        && !isAsciiWord(t.charAt(0))) {
                    // 中文软换行直接拼接
                } else if (buf.length() > 0) {
                    buf.append(' ');
                }
                buf.append(t);
                if (endsSentence(t.charAt(t.length() - 1)) || looksLikeChapterTitle(t)) {
                    flush(buf, out);
                }
                if (buf.length() > 4000) flush(buf, out);
            } else {
                flush(buf, out);
                if (t.length() > 900) {
                    out.addAll(chunkLongText(t, 700));
                } else {
                    out.add(t);
                }
            }
        }
        flush(buf, out);
        return out;
    }

    /** 从 from 起取下一行：返回 {起, 止, 下一行起点}，起止已去掉行首行尾的空白 */
    private static int[] nextLine(String raw, int from, int n) {
        int s = from;
        while (s < n && isLinePad(raw.charAt(s))) s++;
        int e = s;
        int q = s;
        while (q < n) {
            char c = raw.charAt(q);
            if (c == '\n' || c == '\r') break;
            if (!isLinePad(c)) e = q + 1;
            q++;
        }
        int next = q;
        while (next < n && (raw.charAt(next) == '\n' || raw.charAt(next) == '\r')) next++;
        return new int[]{s, e, next};
    }

    /** 行首行尾要当空白处理的字符：半角空白、制表、全角空格、零宽与 BOM */
    private static boolean isLinePad(char c) {
        return c <= ' ' || c == '\u3000' || c == '\uFEFF' || c == '\u200B';
    }

    private static boolean isAsciiWord(String s) {
        if (s == null || s.isEmpty()) return false;
        return isAsciiWord(s.charAt(0));
    }

    private static boolean isAsciiWord(char c) {
        return c < 128 && Character.isLetterOrDigit(c);
    }

    /** 句末标点判定（单字符版，省掉一次取串） */
    private static boolean endsSentence(char last) {
        return last == '。' || last == '！' || last == '？' || last == '；' || last == '…'
                || last == '"' || last == '”' || last == '」' || last == '』'
                || last == '.' || last == '!' || last == '?';
    }

    /** 行首是否以句末标点结束 */
    private static boolean endsSentence(String line) {
        if (line.isEmpty()) return false;
        char last = line.charAt(line.length() - 1);
        return last == '。' || last == '！' || last == '？' || last == '；' || last == '…'
                || last == '"' || last == '”' || last == '」' || last == '』'
                || last == '.' || last == '!' || last == '?';
    }

    private static void flush(StringBuilder buf, List<String> out) {
        if (buf.length() > 0) {
            String s = buf.toString().trim();
            if (!s.isEmpty()) out.add(s);
            buf.setLength(0);
        }
    }

    /** 单段文本过长时（例如无换行的整本 txt）切成可视段落 */
    public static List<String> chunkLongText(String s, int size) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        int n = s.length();
        int start = 0;
        while (start < n) {
            int end = Math.min(n, start + size);
            if (end < n) {
                int cut = findBreak(s, start, end);
                if (cut > start) end = cut;
            }
            String piece = s.substring(start, end).trim();
            if (!piece.isEmpty()) out.add(piece);
            start = end;
        }
        return out;
    }

    private static int findBreak(String s, int start, int end) {
        for (int i = end; i > start + (end - start) / 2; i--) {
            char c = s.charAt(i - 1);
            if (c == '。' || c == '！' || c == '？' || c == '；') return i;
        }
        return end;
    }

    /** 句子切分：给逐句朗读、逐句导航用 */
    public static List<String> splitSentences(String paragraph) {
        List<String> out = new ArrayList<>();
        for (int[] sp : sentenceSpans(paragraph)) {
            out.add(paragraph.substring(sp[0], sp[1]));
        }
        return out;
    }

    /**
     * 句子切分并保留段内字符位置，返回每句的 [起始下标, 结束下标)。
     * 切分规则与 splitSentences 完全一致；选段、选句记笔记要用原始位置，
     * 不能拿朗读用的合并结果，否则位置对不上正文。
     */
    public static List<int[]> sentenceSpans(String paragraph) {
        List<int[]> out = new ArrayList<>();
        if (paragraph == null || paragraph.isEmpty()) return out;
        int start = 0;
        int n = paragraph.length();
        for (int i = 0; i < n; i++) {
            char c = paragraph.charAt(i);
            boolean end = false;
            if (c == '。' || c == '！' || c == '？' || c == '；' || c == '．' || c == '…') {
                end = true;
                // 连续的省略号 / 叹问号合并成一句
                while (i + 1 < n) {
                    char nx = paragraph.charAt(i + 1);
                    if (nx == '…' || nx == '！' || nx == '？' || nx == '。' || nx == '"' || nx == '”'
                            || nx == '」' || nx == '』') {
                        i++;
                    } else break;
                }
            } else if (c == '\n') {
                end = true;
            } else if (c == '.' || c == '!' || c == '?') {
                // 英文句末，要求后面是空格或结尾，避免把 3.14 切断
                if (i + 1 >= n) end = true;
                else {
                    char nx = paragraph.charAt(i + 1);
                    if (nx == ' ' || nx == '\n' || nx == '"') end = true;
                }
            }
            if (end) {
                addSpan(out, paragraph, start, i + 1);
                start = i + 1;
            }
        }
        if (start < n) addSpan(out, paragraph, start, n);
        return out;
    }

    /** 去掉首尾空白后记下这一句的位置，空句不记 */
    private static void addSpan(List<int[]> out, String s, int from, int to) {
        int a = from;
        int b = to;
        while (a < b && Character.isWhitespace(s.charAt(a))) a++;
        while (b > a && Character.isWhitespace(s.charAt(b - 1))) b--;
        if (b > a) out.add(new int[]{a, b});
    }

    private static final Pattern HEADING_TAG =
            Pattern.compile("<h[12][^>]*>(.*?)</h[12]>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * 把一段 HTML 按 h1/h2 切成若干章，返回 [标题, 片段]。
     * EPUB 有的书整本放在一个 xhtml 里，光按文件分章只能得到一章，这里按标题再切一次。
     * 没有标题时返回一段（标题为空，由调用方补）。
     */
    public static List<String[]> splitHtmlChapters(String html) {
        List<String[]> res = new ArrayList<>();
        if (html == null || html.isEmpty()) return res;
        List<int[]> spans = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        Matcher m = HEADING_TAG.matcher(html);
        while (m.find()) {
            spans.add(new int[]{m.start(), m.end()});
            String t = htmlToPlain(m.group(1)).trim();
            if (t.length() > 60) t = t.substring(0, 60);
            titles.add(t);
        }
        if (spans.isEmpty()) {
            res.add(new String[]{"", html});
            return res;
        }
        if (spans.get(0)[0] > 0) {
            String pre = html.substring(0, spans.get(0)[0]);
            if (htmlToPlain(pre).trim().length() > 20) {
                res.add(new String[]{"开始", pre});
            }
        }
        for (int i = 0; i < spans.size(); i++) {
            int from = spans.get(i)[1];
            int to = (i + 1 < spans.size()) ? spans.get(i + 1)[0] : html.length();
            if (to < from) to = from;
            res.add(new String[]{titles.get(i), html.substring(from, to)});
        }
        return res;
    }

    /** HTML 片段转可读纯文本，保留段落结构 */
    public static String htmlToPlain(String html) {
        if (html == null || html.isEmpty()) return "";
        StringBuilder out = new StringBuilder(html.length());
        int n = html.length();
        int i = 0;
        boolean inTag = false;
        boolean inScript = false;
        boolean inStyle = false;
        boolean inHead = false;
        String tagName = "";
        while (i < n) {
            char c = html.charAt(i);
            if (c == '<') {
                int close = html.indexOf('>', i);
                if (close < 0) break;
                String raw = html.substring(i + 1, close).trim();
                String lower = raw.toLowerCase();
                String name = tagNameOf(lower);
                if (name.equals("script")) {
                    if (!lower.startsWith("/")) inScript = true;
                    else inScript = false;
                    i = close + 1;
                    continue;
                }
                if (name.equals("style")) {
                    if (!lower.startsWith("/")) inStyle = true;
                    else inStyle = false;
                    i = close + 1;
                    continue;
                }
                if (name.equals("head")) {
                    if (!lower.startsWith("/")) inHead = true;
                    else inHead = false;
                    i = close + 1;
                    continue;
                }
                if (!inScript && !inStyle && !inHead) {
                    if (lower.startsWith("/")) {
                        if (isBlockStart(name)) appendNewline(out, 1);
                    } else {
                        if (isBlockStart(name)) appendNewline(out, 1);
                        if (name.equals("br")) appendNewline(out, 1);
                        if (name.equals("img")) {
                            appendAltText(out, lower);
                        }
                    }
                }
                i = close + 1;
                continue;
            }
            if (!inScript && !inStyle && !inHead) {
                if (c == '&') {
                    int semi = html.indexOf(';', i);
                    if (semi > i && semi - i <= 10) {
                        String ent = html.substring(i, semi + 1);
                        String decoded = decodeEntity(ent);
                        if (decoded != null) {
                            out.append(decoded);
                            i = semi + 1;
                            continue;
                        }
                    }
                }
                out.append(c);
            }
            i++;
        }
        return out.toString();
    }

    private static void appendAltText(StringBuilder out, String lowerTag) {
        int altIdx = lowerTag.indexOf("alt=");
        if (altIdx < 0) return;
        char quote = lowerTag.charAt(altIdx + 4);
        int start = altIdx + 5;
        int end = lowerTag.indexOf(quote, start);
        if (end < 0) return;
        String alt = lowerTag.substring(start, end);
        if (!alt.trim().isEmpty()) out.append('【').append(alt.trim()).append('】');
    }

    private static String tagNameOf(String lowerTag) {
        int i = 0;
        if (lowerTag.startsWith("/")) i = 1;
        StringBuilder sb = new StringBuilder();
        while (i < lowerTag.length()) {
            char c = lowerTag.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
            else break;
            i++;
        }
        return sb.toString();
    }

    private static boolean isBlockStart(String name) {
        return name.equals("p") || name.equals("div") || name.equals("br") || name.equals("li")
                || name.equals("tr") || name.equals("section") || name.equals("article")
                || name.equals("header") || name.equals("footer") || name.equals("blockquote")
                || name.equals("h1") || name.equals("h2") || name.equals("h3") || name.equals("h4")
                || name.equals("h5") || name.equals("h6") || name.equals("pre") || name.equals("table")
                || name.equals("figure") || name.equals("caption") || name.equals("dd") || name.equals("dt");
    }

    private static void appendNewline(StringBuilder out, int count) {
        int len = out.length();
        if (len == 0) return;
        char last = out.charAt(len - 1);
        if (last == '\n') return;
        out.append('\n');
    }

    public static String decodeEntity(String ent) {
        if (ent.equals("&amp;")) return "&";
        if (ent.equals("&lt;")) return "<";
        if (ent.equals("&gt;")) return ">";
        if (ent.equals("&quot;")) return "\"";
        if (ent.equals("&#39;") || ent.equals("&apos;")) return "'";
        if (ent.equals("&nbsp;")) return " ";
        if (ent.equals("&mdash;")) return "—";
        if (ent.equals("&ndash;")) return "–";
        if (ent.equals("&hellip;")) return "…";
        if (ent.equals("&ldquo;")) return "“";
        if (ent.equals("&rdquo;")) return "”";
        if (ent.equals("&lsquo;")) return "‘";
        if (ent.equals("&rsquo;")) return "’";
        if (ent.startsWith("&#")) {
            try {
                String body = ent.substring(2, ent.length() - 1);
                int code;
                if (body.startsWith("x") || body.startsWith("X")) {
                    code = Integer.parseInt(body.substring(1), 16);
                } else {
                    code = Integer.parseInt(body);
                }
                return new String(Character.toChars(code));
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /** 粗略估算一行能放多少字（中文按 1 字宽，西文按 0.55 字宽） */
    public static int estimateCharsPerLine(int widthPx, float textSizePx) {
        if (textSizePx <= 0) return 20;
        return Math.max(4, (int) Math.floor(widthPx / textSizePx));
    }

    public static boolean looksLikeChapterTitle(String line) {
        return isChapterTitle(line);
    }

    /** 够得上章节标题的首字符；正文行绝大多数第一个字就不在其中，一次比字符就跳过 */
    private static boolean headFirstPossible(char c) {
        return "第序自代前引楔尾终结后跋番卷上中下章回节部篇集话幕大外附"
                .indexOf(c) >= 0
                || c == '【' || c == '（' || c == '(' || c == '['
                || (c >= '0' && c <= '9') || (c >= '０' && c <= '９')
                || c == 'C' || c == 'c' || c == 'P' || c == 'p' || c == 'S' || c == 's'
                || c == 'E' || c == 'e';
    }

    /** 多规则判断一行是不是章节标题 */
    public static boolean isChapterTitle(String line) {
        if (line == null) return false;
        int raw = line.length();
        if (raw < 1 || raw > 120) return false;
        char c0 = line.charAt(0);
        if (!headFirstPossible(c0)) {
            // 行首有空白时再让真正的判定去处理，其余直接放过
            int i = 0;
            while (i < raw && (line.charAt(i) <= ' ' || line.charAt(i) == '\u3000')) i++;
            if (i >= raw || !headFirstPossible(line.charAt(i))) return false;
        }
        String t = line.trim();
        if (t.length() == 0 || t.length() > 44) return false;
        // 正文句子不能被当成标题：出现句号、或长度太长、或以逗号结尾的都排除
        if (t.indexOf('。') >= 0) return false;
        if (t.endsWith("，") || t.endsWith("、")) return false;
        // 强规则优先：识别以章节序号开头的长标题，上限放宽到 60 字
        if (t.length() <= 60 && STRONG_HEAD.matcher(t).find()
                && t.indexOf('，') < 0 && t.indexOf('；') < 0
                && t.indexOf('！') < 0 && t.indexOf('？') < 0) return true;
        for (Pattern rule : CHAPTER_RULES) {
            if (rule.matcher(t).matches()) return true;
        }
        return false;
    }

    /**
     * 跟桌面端一致的行规整：全角数字转半角、全角空格与不换行空格按空格处理、
     * 多个空白合一、去首尾空白。不先规整，同一行在这边能命中、那边命中不了。
     */
    public static String normalizeLine(String line) {
        if (line == null) return "";
        String s = line.replace("\r", "").replace("\n", "")
                .replace('\u00a0', ' ').replace('\u3000', ' ');
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '０' && c <= '９') c = (char) ('0' + (c - '０'));
            sb.append(c);
        }
        return sb.toString().replaceAll("[ \\t]+", " ").trim();
    }

    /**
     * 桌面规则新增的那一档：只用来补「自序、代序、引言、结语、跋」这类旧规则不认的标题。
     *
     * 误判防护比桌面更严，原因是手机上没有人工核对环节：
     * - 规整后超过 20 字不认（桌面允许 30 字），长句开头的「引言：……」一律挡住；
     * - 整行含句末标点（。！？；）不认；
     * - 以句末或停顿标点收尾不认。
     * 这样只会漏掉极少数超长真标题，不会把正文段落切成一章。
     */
    public static boolean isDesktopExtraTitle(String line) {
        if (line == null) return false;
        // 先按长度和首字符挡一遍，几十万行的正文不再逐行做规整与正则
        if (line.length() > 60) return false;
        int i = 0;
        while (i < line.length() && (line.charAt(i) <= ' ' || line.charAt(i) == '\u3000')) i++;
        if (i >= line.length()) return false;
        char c0 = line.charAt(i);
        if ("第序自代前引楔尾终结后跋番卷上中下CcEePp".indexOf(c0) < 0) return false;
        String s = normalizeLine(line);
        if (s.isEmpty() || s.length() > 20) return false;
        if (s.indexOf('。') >= 0 || s.indexOf('！') >= 0 || s.indexOf('？') >= 0
                || s.indexOf('；') >= 0 || s.indexOf('!') >= 0 || s.indexOf('?') >= 0
                || s.indexOf(';') >= 0) return false;
        char end = s.charAt(s.length() - 1);
        if ("。，、；：,;:".indexOf(end) >= 0) return false;
        if (!DESKTOP_TOC.matcher(s).matches()) return false;
        // 「引言部分我就不多说了」这类正文句子，正则本身挡不住，要求词头后必须断开
        for (String head : WORD_HEADS) {
            if (s.startsWith(head)) {
                String rest = s.substring(head.length());
                if (rest.isEmpty()) return true;
                char c = rest.charAt(0);
                if (c == ' ' || "：:、·.．-—".indexOf(c) >= 0) return true;
                if ("番外".equals(head) && rest.matches("[〇零一二三四五六七八九十0-9]{1,3}")) return true;
                return false;
            }
        }
        return true;
    }

    public static String cleanTitle(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\r\\n\\t]", " ").replaceAll("  +", " ").trim();
    }
}
