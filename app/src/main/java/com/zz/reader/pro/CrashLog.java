package com.zz.reader.pro;

import android.content.Context;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.FileOutputStream;

/** 记一笔上次闪退的原因，下次进拍照识别时念出来，不用猜 */
public final class CrashLog {

    private CrashLog() {
    }

    private static File file(Context c) {
        return new File(c.getCacheDir(), "last_crash.txt");
    }

    public static void install(final Context app) {
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String s = "线程 " + t.getName() + "\n" + sw;
                try (FileOutputStream fos = new FileOutputStream(file(app), false)) {
                    fos.write(s.getBytes("UTF-8"));
                }
            } catch (Throwable ignore) {
            }
            if (old != null) old.uncaughtException(t, e);
        });
    }

    /** 有记录就返回第一行有用的，取出来顺手删掉 */
    public static String take(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return null;
            StringBuilder b = new StringBuilder();
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) b.append(new String(buf, 0, n, "UTF-8"));
            }
            f.delete();
            String[] lines = b.toString().split("\n");
            for (String line : lines) {
                if (line.contains("Exception") || line.contains("Error")) {
                    return line.trim().length() > 90 ? line.trim().substring(0, 90) : line.trim();
                }
            }
            return lines.length > 0 ? lines[0] : null;
        } catch (Throwable e) {
            return null;
        }
    }
}
