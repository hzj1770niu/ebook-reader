package com.zz.reader.pro.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * PDB 解析：与电脑端一致地支持 Palm 数据库里的纯文本电子书（PalmDOC / TEXt / REAd）。
 * 头 78 字节后是记录表，正文在记录 1 之后；记录按 PalmDOC 压缩规则还原：
 * 0x00 空字符、0x01–0x08 原样若干字节、0x09–0x7F 单字节字符、
 * 0x80–0xBF 双字节回指（长度 3–10，距离 11 位）、0xC0–0xFF 空格加下一字节。
 */
public class PdbParser implements BookParser {

    private static final long MAX_SIZE = 60L * 1024 * 1024;

    @Override
    public Book parse(File file, String forcedEncoding, ImageStore images, File mediaDir)
            throws IOException, ParseException {
        if (file == null || !file.exists()) throw new ParseException("文件不存在或无法读取");
        if (file.length() > MAX_SIZE) throw new ParseException("这个 PDB 文件太大，暂不支持");
        byte[] data;
        try (FileInputStream in = new FileInputStream(file)) {
            data = EncodingDetector.readAll(in);
        }
        if (data.length < 86) throw new ParseException("这个 PDB 文件不完整");

        String type = new String(data, 60, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        String creator = new String(data, 64, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (!(type.equals("TEXt") && creator.equals("REAd"))) {
            throw new ParseException("这个 PDB 不是文字小说（类型为 " + type + "/" + creator
                    + "）。请在电脑端用转换工坊转成 EPUB 后再导入");
        }

        int numRecords = ((data[76] & 0xff) << 8) | (data[77] & 0xff);
        if (numRecords < 2) throw new ParseException("这个 PDB 里没有任何正文记录");
        int[] offsets = new int[numRecords + 1];
        for (int i = 0; i < numRecords; i++) {
            int p = 78 + i * 8;
            if (p + 4 > data.length) throw new ParseException("这个 PDB 的记录表不完整");
            offsets[i] = ((data[p] & 0xff) << 24) | ((data[p + 1] & 0xff) << 16)
                    | ((data[p + 2] & 0xff) << 8) | (data[p + 3] & 0xff);
        }
        offsets[numRecords] = data.length;

        // 记录 0 是书头：前 2 字节为压缩版本，1 不压缩、2 为 PalmDOC 压缩
        int version = 1;
        if (offsets[0] + 2 <= data.length) {
            version = ((data[offsets[0]] & 0xff) << 8) | (data[offsets[0] + 1] & 0xff);
        }

        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (int i = 1; i < numRecords; i++) {
            int from = offsets[i];
            int to = offsets[i + 1];
            if (from < 0 || to > data.length || from >= to) continue;
            byte[] rec = new byte[to - from];
            System.arraycopy(data, from, rec, 0, rec.length);
            if (version == 2) all.write(palmDocDecode(rec));
            else all.write(rec);
        }
        byte[] raw = all.toByteArray();
        if (raw.length == 0) throw new ParseException("这个 PDB 里没有任何可读文字");

        String enc = forcedEncoding;
        if (enc == null || enc.trim().isEmpty() || "自动检测".equals(enc)) enc = EncodingDetector.detect(raw);
        String text = EncodingDetector.decodeStrict(raw, enc);
        if (text == null) text = EncodingDetector.decodeLenient(raw, EncodingDetector.GB18030);
        if (text == null) text = EncodingDetector.decodeLenient(raw, EncodingDetector.UTF8);
        if (text == null || text.trim().isEmpty()) throw new ParseException("这个 PDB 里的文字解不出来，可能编码特殊");

        Book book = new Book();
        book.format = "PDB";
        book.encoding = enc;
        String hdrName = headerName(data);
        book.title = hdrName.isEmpty() ? TxtParser.stripExtension(file.getName()) : hdrName;
        book.author = "";

        List<String> paras = TextUtil.splitParagraphs(text);
        TxtParser.buildChapters(book, paras);
        if (book.chapters.isEmpty()) {
            Chapter c = new Chapter("正文", true);
            for (String p : paras) c.addText(p);
            book.addChapter(c);
        }
        if (images != null && mediaDir != null) {
            book.coverPath = images.generateCover(book.title, book.author, mediaDir);
        }
        return book;
    }

    private String headerName(byte[] data) {
        try {
            String s = new String(data, 0, 32, "GB18030");
            int z = s.indexOf('\0');
            if (z >= 0) s = s.substring(0, z);
            return s.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] palmDocDecode(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 4);
        int i = 0;
        byte[] buf;
        while (i < in.length) {
            int c = in[i] & 0xff;
            i++;
            if (c == 0x00) {
                out.write(0);
            } else if (c <= 0x08) {
                int n = c;
                if (i + n > in.length) n = in.length - i;
                out.write(in, i, n);
                i += n;
            } else if (c <= 0x7f) {
                out.write(c);
            } else if (c <= 0xbf) {
                if (i >= in.length) break;
                int len = ((c >> 5) & 0x07) + 3;
                int dist = ((c & 0x1f) << 8) | (in[i] & 0xff);
                i++;
                buf = out.toByteArray();
                int from = buf.length - dist;
                for (int k = 0; k < len; k++) {
                    int idx = from + k;
                    if (idx < 0) break;
                    // 回指可以重叠复制，必须边写边读，所以借着已经输出的缓冲区取字节
                    byte[] now = out.toByteArray();
                    if (idx >= now.length) break;
                    out.write(now[idx]);
                }
            } else {
                out.write(' ');
                out.write(c ^ 0x80);
            }
        }
        return out.toByteArray();
    }
}
