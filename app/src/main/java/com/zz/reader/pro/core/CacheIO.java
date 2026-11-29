package com.zz.reader.pro.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 识别缓存的读写。写一律先落 .tmp 再改名，
 * 免得进程被杀时留下半截文件，下次被当成"这页已经识别过"，永远缺一段。
 */
public class CacheIO {

    public static void write(File f, String text) {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(dir, f.getName() + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(text.getBytes("UTF-8"));
            fos.flush();
            fos.close();
            fos = null;
            if (f.exists()) f.delete();
            if (!tmp.renameTo(f)) {
                // 极少数情况改名失败，退回复制
                FileInputStream in = new FileInputStream(tmp);
                FileOutputStream out = new FileOutputStream(f, false);
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                out.close();
                tmp.delete();
            }
        } catch (Throwable e) {
            if (tmp.exists()) tmp.delete();
        } finally {
            if (fos != null) try { fos.close(); } catch (Exception ignore) {}
        }
    }

    public static String read(File f) {
        if (f == null || !f.isFile()) return "";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignore) {}
        }
    }
}
