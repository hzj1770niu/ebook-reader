package com.zz.reader.pro;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把从电脑网页上拿到的文件放进系统的「下载」目录。
 *
 * 安卓 10 及以上走 MediaStore，任何权限都不用申请，重名由系统自动加 (1)；
 * 安卓 9 及以下只能写公共下载目录，需要 WRITE_EXTERNAL_STORAGE。
 */
public class DownloadSaver {

    public interface Progress {
        void onProgress(long done, long total);
    }

    /** 返回真正落盘用的名字，失败抛出异常。total 小于等于 0 表示长度未知。 */
    public static String save(Context c, String wantedName, String mime, long total,
                              InputStream in, Progress p) throws Exception {
        String name = clean(wantedName);
        String type = mime == null || mime.trim().isEmpty()
                ? "application/octet-stream" : mime.trim();

        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, type);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri uri = c.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new Exception("无法在下载目录建立文件");

            OutputStream out = null;
            try {
                out = c.getContentResolver().openOutputStream(uri);
                if (out == null) throw new Exception("无法写入下载目录");
                copy(in, out, total, p);
            } catch (Exception e) {
                try {
                    c.getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            } finally {
                try {
                    if (out != null) out.close();
                } catch (Exception ignored) {
                }
            }

            try {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                c.getContentResolver().update(uri, done, null, null);
            } catch (Exception ignored) {
            }
            return queryName(c, uri, name);
        }

        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("下载目录不可用");
        File f = unique(dir, name);
        FileOutputStream out = new FileOutputStream(f);
        try {
            copy(in, out, total, p);
        } catch (Exception e) {
            try {
                out.close();
            } catch (Exception ignored) {
            }
            f.delete();
            throw e;
        }
        try {
            out.close();
        } catch (Exception ignored) {
        }
        return f.getName();
    }

    private static void copy(InputStream in, OutputStream out, long total, Progress p) throws Exception {
        byte[] buf = new byte[8192];
        long done = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            done += n;
            if (p != null) p.onProgress(done, total);
        }
        out.flush();
    }

    private static String queryName(Context c, Uri uri, String fallback) {
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                String n = cur.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
        } finally {
            try {
                if (cur != null) cur.close();
            } catch (Exception ignored) {
            }
        }
        return fallback;
    }

    private static File unique(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 9999; i++) {
            File g = new File(dir, base + " (" + i + ")" + ext);
            if (!g.exists()) return g;
        }
        return f;
    }

    /** 去掉路径分隔符与控制字符，防止跑到别的目录去。 */
    private static String clean(String name) {
        if (name == null) return "download";
        String s = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_").trim();
        while (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty()) return "download";
        if (s.length() > 120) s = s.substring(0, 120);
        return s;
    }
}
