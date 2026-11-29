package com.zz.reader.pro.core;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 大模型文件不能直接塞进内存读一遍：八十兆的 byte[] 一申请就是上百兆的峰值，
 * 手机上很容易直接把进程压死。第一次用时解到应用私有目录，以后按文件路径加载。
 */
public class ModelAssets {

    private static final String DIR = "models";

    public static File prepare(Context c, String assetPath, String fileName) throws IOException {
        File dir = new File(c.getFilesDir(), DIR);
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, fileName);
        if (out.exists() && out.length() > 1024L * 1024L) return out;

        File tmp = new File(dir, fileName + ".tmp");
        InputStream in = null;
        FileOutputStream fo = null;
        try {
            in = c.getAssets().open(assetPath);
            fo = new FileOutputStream(tmp);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
            fo.flush();
            fo.close();
            fo = null;
            if (!tmp.renameTo(out)) {
                // 有的机型 rename 不成功，退回复制
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) throw new IOException("模型解压失败：" + fileName);
            }
            return out;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) {}
            if (fo != null) try { fo.close(); } catch (Throwable ignore) {}
            if (tmp.exists() && !out.exists()) tmp.delete();
        }
    }

    /** 已经解压过的模型，占多大 */
    public static long usedBytes(Context c) {
        File dir = new File(c.getFilesDir(), DIR);
        long total = 0;
        File[] ls = dir.listFiles();
        if (ls != null) for (File f : ls) total += f.length();
        return total;
    }

    public static void clear(Context c) {
        File dir = new File(c.getFilesDir(), DIR);
        File[] ls = dir.listFiles();
        if (ls != null) for (File f : ls) f.delete();
    }
}
