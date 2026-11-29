package com.zz.reader.pro.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 未完成的导出任务记录。
 *
 * 导出的进度本来就在单页缓存里（epub 子目录），只要记下"这本书、导到哪、
 * 存在哪个文件"，进程被杀、手机关机之后再打开，就能从缓存接着导。
 *
 * 记录只写轻量字段，每五页更新一次，断电最多丢五页记录，不影响正确性：
 * 缓存里已经算好的页照样命中。
 */
public class EpubTask {

    private static final String SP = "zz_epub_task";

    public static class Info {
        public String pdf, uri, title, wm, cache;
        public boolean fast;
        public boolean withImages = true;
        public int done, total;
        public long time;

        public boolean valid() {
            return pdf != null && !pdf.isEmpty() && uri != null && !uri.isEmpty();
        }
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    /** 开始导出时记一笔，状态为 running */
    public static void saveStart(Context c, String pdf, String uri, String title, String wm,
                                 String cache, boolean fast, int total) {
        saveStart(c, pdf, uri, title, wm, cache, fast, true, total);
    }

    public static void saveStart(Context c, String pdf, String uri, String title, String wm,
                                 String cache, boolean fast, boolean withImages, int total) {
        try {
            sp(c).edit()
                    .putString("state", "running")
                    .putString("pdf", pdf)
                    .putString("uri", uri)
                    .putString("title", title == null ? "" : title)
                    .putString("wm", wm == null ? "" : wm)
                    .putString("cache", cache == null ? "" : cache)
                    .putBoolean("fast", fast)
                    .putBoolean("noimg", !withImages)
                    .putInt("done", 0)
                    .putInt("total", total)
                    .putLong("time", System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignore) {
        }
    }

    public static void saveDone(Context c, int done, int total) {
        try {
            sp(c).edit().putInt("done", done).putInt("total", total)
                    .putLong("time", System.currentTimeMillis()).apply();
        } catch (Throwable ignore) {
        }
    }

    /** 正常结束、取消、失败，都清掉记录，下次不再提示 */
    public static void clear(Context c) {
        try {
            sp(c).edit().clear().apply();
        } catch (Throwable ignore) {
        }
    }

    /** 有记录且状态仍是 running，说明上次没跑完（进程被杀、关机、强制停止都算） */
    public static Info unfinished(Context c) {
        try {
            SharedPreferences p = sp(c);
            if (!"running".equals(p.getString("state", ""))) return null;
            Info i = new Info();
            i.pdf = p.getString("pdf", "");
            i.uri = p.getString("uri", "");
            i.title = p.getString("title", "");
            i.wm = p.getString("wm", "");
            i.cache = p.getString("cache", "");
            i.withImages = !p.getBoolean("noimg", false);
            i.fast = p.getBoolean("fast", false);
            i.done = p.getInt("done", 0);
            i.total = p.getInt("total", 0);
            i.time = p.getLong("time", 0L);
            return i.valid() ? i : null;
        } catch (Throwable e) {
            return null;
        }
    }
}
