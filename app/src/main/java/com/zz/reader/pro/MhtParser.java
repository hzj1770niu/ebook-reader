package com.zz.reader.pro.core;

import android.util.Base64;

import com.zz.reader.pro.core.Book;
import com.zz.reader.pro.core.EncodingDetector;
import com.zz.reader.pro.core.ImageStore;
import com.zz.reader.pro.core.ParseException;
import com.zz.reader.pro.core.ParserFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * MHT / MHTML 单文件网页：整页连同图片打包在一个 MIME 文件里。
 * 处理办法是把各部分拆开，图片落到媒体目录，再把内嵌引用改成文件名，
 * 交给 HTML 解析器统一走，正文与图片都不丢。
 */
public class MhtParser implements com.zz.reader.pro.core.BookParser {

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        if (file == null || !file.exists()) throw new ParseException("文件不存在或无法读取");
        byte[] data;
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            data = EncodingDetector.readAll(in);
        }
        String raw = new String(data, "ISO-8859-1");

        String boundary = findBoundary(raw);
        if (boundary == null) {
            // 没有 MIME 分隔时按普通 HTML 处理
            return new com.zz.reader.pro.core.HtmlParser().parse(file, forcedEncoding, images, mediaDir);
        }

        List<String> parts = splitParts(raw, boundary);
        String html = null;
        String charset = null;
        java.util.Map<String, String> cidToFile = new java.util.HashMap<>();
        java.util.Map<String, String> locToFile = new java.util.HashMap<>();
        int imgIndex = 0;

        for (String part : parts) {
            String[] hs = splitHeaders(part);
            String headers = hs[0];
            String body = hs[1];
            String ctype = header(headers, "Content-Type");
            String cte = header(headers, "Content-Transfer-Encoding");
            String cid = header(headers, "Content-ID");
            String loc = header(headers, "Content-Location");
            byte[] payload = decodeBody(body, cte);

            if (ctype != null && ctype.toLowerCase().startsWith("text/html")) {
                if (html == null) {
                    html = new String(payload, "ISO-8859-1");
                    int ci = ctype.toLowerCase().indexOf("charset=");
                    if (ci >= 0) {
                        charset = ctype.substring(ci + 8).replace("\"", "").trim();
                        int semi = charset.indexOf(';');
                        if (semi > 0) charset = charset.substring(0, semi).trim();
                    }
                }
            } else if (ctype != null && ctype.toLowerCase().startsWith("image/")) {
                String ext = "bin";
                String low = ctype.toLowerCase();
                if (low.contains("png")) ext = "png";
                else if (low.contains("jpeg") || low.contains("jpg")) ext = "jpg";
                else if (low.contains("gif")) ext = "gif";
                else if (low.contains("webp")) ext = "webp";
                else if (low.contains("bmp")) ext = "bmp";
                if (mediaDir == null || payload.length == 0) continue;
                if (!mediaDir.exists()) mediaDir.mkdirs();
                String name = "mht_" + (imgIndex++) + "." + ext;
                File out = new File(mediaDir, name);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(payload);
                }
                if (cid != null) cidToFile.put(cleanId(cid), name);
                if (loc != null) {
                    locToFile.put(loc.trim(), name);
                    try {
                        locToFile.put(java.net.URLDecoder.decode(loc.trim(), "UTF-8"), name);
                    } catch (Throwable ignore) {
                    }
                }
            }
        }

        if (html == null) throw new ParseException("这个 MHT 里没有正文网页");

        // 正文按它自己的字符集解码
        String enc = forcedEncoding;
        if (enc == null || enc.trim().isEmpty() || "自动检测".equals(enc)) {
            enc = charset;
        }
        byte[] htmlBytes = payloadOf(html);
        if (enc == null || enc.trim().isEmpty()) enc = EncodingDetector.detect(htmlBytes);
        String decoded = EncodingDetector.decodeStrict(htmlBytes, enc);
        if (decoded == null) decoded = EncodingDetector.decodeLenient(htmlBytes, enc);
        if (decoded == null) decoded = html;

        // 内嵌引用换成本地文件名
        for (java.util.Map.Entry<String, String> e : cidToFile.entrySet()) {
            decoded = decoded.replace("cid:" + e.getKey(), e.getValue());
        }
        for (java.util.Map.Entry<String, String> e : locToFile.entrySet()) {
            decoded = decoded.replace(e.getKey(), e.getValue());
        }

        File tmp = new File(mediaDir == null ? file.getParentFile() : mediaDir,
                "mht_" + Integer.toHexString(file.getName().hashCode()) + ".html");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(decoded.getBytes("UTF-8"));
        }
        try {
            Book book = new com.zz.reader.pro.core.HtmlParser()
                    .parse(tmp, EncodingDetector.UTF8, images, mediaDir);
            book.format = "MHT";
            book.title = com.zz.reader.pro.core.TextUtil.cleanTitle(
                    com.zz.reader.pro.core.TxtParser.stripExtension(file.getName()));
            return book;
        } finally {
            tmp.delete();
        }
    }

    private byte[] payloadOf(String html) {
        return html.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private String cleanId(String cid) {
        String s = cid.trim();
        if (s.startsWith("<") && s.endsWith(">")) s = s.substring(1, s.length() - 1);
        return s;
    }

    private String findBoundary(String raw) {
        int nl = raw.indexOf('\n');
        String first = nl < 0 ? raw : raw.substring(0, nl);
        String low = first.toLowerCase();
        int b = low.indexOf("boundary=");
        if (b < 0) return null;
        String v = first.substring(b + 9).trim();
        if (v.startsWith("\"")) {
            int e = v.indexOf('"', 1);
            if (e > 0) v = v.substring(1, e);
        } else {
            int e = v.indexOf(';');
            if (e > 0) v = v.substring(0, e).trim();
        }
        while (v.endsWith("\r")) v = v.substring(0, v.length() - 1);
        return v.isEmpty() ? null : v;
    }

    private List<String> splitParts(String raw, String boundary) {
        List<String> out = new ArrayList<>();
        String delim = "--" + boundary;
        int from = raw.indexOf(delim);
        if (from < 0) return out;
        while (true) {
            int start = raw.indexOf('\n', from);
            if (start < 0) break;
            int next = raw.indexOf(delim, start + 1);
            if (next < 0) break;
            out.add(raw.substring(start + 1, next));
            from = next;
        }
        return out;
    }

    private String[] splitHeaders(String part) {
        int idx = part.indexOf("\r\n\r\n");
        int skip = 4;
        if (idx < 0) {
            idx = part.indexOf("\n\n");
            skip = 2;
        }
        if (idx < 0) return new String[]{"", part};
        return new String[]{part.substring(0, idx), part.substring(idx + skip)};
    }

    private String header(String headers, String name) {
        String[] lines = headers.split("\n");
        StringBuilder sb = null;
        for (String line : lines) {
            String l = line.replace("\r", "");
            if (sb != null && (l.startsWith(" ") || l.startsWith("\t"))) {
                sb.append(l.trim());
                continue;
            }
            if (sb != null) break;
            int c = l.indexOf(':');
            if (c < 0) continue;
            if (l.substring(0, c).trim().equalsIgnoreCase(name)) {
                sb = new StringBuilder(l.substring(c + 1).trim());
            }
        }
        return sb == null ? null : sb.toString();
    }

    private byte[] decodeBody(String body, String cte) {
        if (cte == null) return body.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        String low = cte.toLowerCase();
        if (low.contains("base64")) {
            try {
                String s = body.replaceAll("[\\r\\n\\s]", "");
                return Base64.decode(s, Base64.DEFAULT);
            } catch (Throwable e) {
                return body.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
            }
        }
        if (low.contains("quoted-printable")) {
            return decodeQuotedPrintable(body);
        }
        return body.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private byte[] decodeQuotedPrintable(String s) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') {
                if (i + 1 < s.length() && (s.charAt(i + 1) == '\r' || s.charAt(i + 1) == '\n')) {
                    // 软换行
                    i++;
                    if (i + 1 < s.length() && s.charAt(i) == '\r' && s.charAt(i + 1) == '\n') i++;
                    continue;
                }
                if (i + 2 < s.length()) {
                    try {
                        out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                        i += 2;
                        continue;
                    } catch (Throwable ignore) {
                    }
                }
            }
            out.write((byte) c);
        }
        return out.toByteArray();
    }
}
