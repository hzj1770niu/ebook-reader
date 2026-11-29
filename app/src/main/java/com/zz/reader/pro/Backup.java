package com.zz.reader.pro;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 配置备份与还原：阅读设置、书库分类、网络书源一起存成一个 JSON 文件，
 * 走系统文件选择器读写，不需要申请存储权限。
 */
public class Backup {

    public static final int REQ_EXPORT = 9101;
    public static final int REQ_IMPORT = 9102;

    /** 参与备份的配置文件，与各存储类中的名字一致 */
    static final String[] FILES = {"reader_prefs_pro", "categories_pro", "remote_pro"};
    private static final String APP_TAG = "ebook-reader";

    public static void askExport(Activity act) {
        String name = "阅读器配置备份-"
                + new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date()) + ".json";
        Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("application/json");
        it.putExtra(Intent.EXTRA_TITLE, name);
        try {
            act.startActivityForResult(it, REQ_EXPORT);
        } catch (Throwable e) {
            Toast.makeText(act, "系统未提供文件保存界面", Toast.LENGTH_LONG).show();
        }
    }

    public static void askImport(Activity act) {
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("application/json");
        it.putExtra("android.content.extra.SHOW_ADVANCED", true);
        try {
            act.startActivityForResult(it, REQ_IMPORT);
        } catch (Throwable e) {
            Toast.makeText(act, "系统未提供文件选择界面", Toast.LENGTH_LONG).show();
        }
    }

    public static boolean write(Activity act, Uri uri) {
        if (act == null || uri == null) return false;
        try {
            JSONObject root = new JSONObject();
            root.put("app", APP_TAG);
            try {
                root.put("version", act.getPackageManager()
                        .getPackageInfo(act.getPackageName(), 0).versionName);
            } catch (Throwable ignore) {
            }
            root.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date()));
            JSONObject files = new JSONObject();
            for (String name : FILES) {
                SharedPreferences sp = act.getSharedPreferences(name, Activity.MODE_PRIVATE);
                JSONObject one = new JSONObject();
                for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof Set) {
                        JSONObject wrap = new JSONObject();
                        wrap.put("type", "set");
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (Object o : (Set<?>) v) arr.put(String.valueOf(o));
                        wrap.put("value", arr);
                        one.put(e.getKey(), wrap);
                    } else if (v instanceof Boolean) {
                        one.put(e.getKey(), new JSONObject().put("type", "bool").put("value", v));
                    } else if (v instanceof Integer) {
                        one.put(e.getKey(), new JSONObject().put("type", "int").put("value", v));
                    } else if (v instanceof Long) {
                        one.put(e.getKey(), new JSONObject().put("type", "long").put("value", v));
                    } else if (v instanceof Float) {
                        one.put(e.getKey(), new JSONObject().put("type", "float").put("value", v));
                    } else {
                        one.put(e.getKey(), new JSONObject().put("type", "string")
                                .put("value", String.valueOf(v)));
                    }
                }
                files.put(name, one);
            }
            root.put("files", files);
            byte[] data = root.toString().getBytes("UTF-8");
            OutputStream out = act.getContentResolver().openOutputStream(uri, "wt");
            if (out == null) return false;
            out.write(data);
            out.flush();
            out.close();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 返回导入的条目数，0 表示文件无效或没有可还原内容 */
    public static int read(Activity act, Uri uri) {
        if (act == null || uri == null) return 0;
        try {
            InputStream in = act.getContentResolver().openInputStream(uri);
            if (in == null) return 0;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            JSONObject root = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            if (!APP_TAG.equals(root.optString("app"))) return 0;
            JSONObject files = root.optJSONObject("files");
            if (files == null) return 0;
            int count = 0;
            for (String name : FILES) {
                JSONObject one = files.optJSONObject(name);
                if (one == null) continue;
                SharedPreferences.Editor ed = act.getSharedPreferences(name, Activity.MODE_PRIVATE).edit();
                java.util.Iterator<String> keys = one.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    JSONObject wrap = one.optJSONObject(k);
                    if (wrap == null) continue;
                    String type = wrap.optString("type");
                    Object v = wrap.opt("value");
                    if ("bool".equals(type)) ed.putBoolean(k, wrap.optBoolean("value"));
                    else if ("int".equals(type)) ed.putInt(k, wrap.optInt("value"));
                    else if ("long".equals(type)) ed.putLong(k, wrap.optLong("value"));
                    else if ("float".equals(type)) ed.putFloat(k, (float) wrap.optDouble("value"));
                    else if ("set".equals(type)) {
                        org.json.JSONArray arr = wrap.optJSONArray("value");
                        Set<String> set = new java.util.HashSet<>();
                        if (arr != null) for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
                        ed.putStringSet(k, set);
                    } else {
                        ed.putString(k, wrap.optString("value"));
                    }
                    count++;
                }
                ed.apply();
            }
            return count;
        } catch (Throwable e) {
            return 0;
        }
    }
}
