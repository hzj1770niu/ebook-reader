package com.zz.reader.pro.core;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 识别自检记录：版面模型到底有没有跑、跑出了几块，都落成一行一行，用户自己能查 */
public class SelfCheck {

    private static final String NAME = "ocr_selfcheck.txt";
    private static final int KEEP = 60;

    private static File file() {
        Context c = AppCtx.get();
        if (c == null) return null;
        return new File(c.getFilesDir(), NAME);
    }

    public static void report(String line) {
        File f = file();
        if (f == null || line == null) return;
        try {
            String ts = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date());
            String all = read();
            String[] old = all.split("\n");
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, old.length - (KEEP - 1));
            for (int i = start; i < old.length; i++) {
                if (!old[i].trim().isEmpty()) sb.append(old[i]).append('\n');
            }
            sb.append(ts).append(' ').append(line).append('\n');
            FileOutputStream out = new FileOutputStream(f, false);
            out.write(sb.toString().getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignore) {
        }
    }

    public static String read() {
        File f = file();
        if (f == null || !f.isFile()) return "";
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }

    /** 最近一条版面分析结果，没有就返回空 */
    public static String lastLayout() {
        String all = read().trim();
        if (all.isEmpty()) return "";
        String[] lines = all.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (lines[i].contains("版面模型")) return lines[i].trim();
        }
        return "";
    }
}
