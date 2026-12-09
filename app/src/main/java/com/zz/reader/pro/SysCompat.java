package com.zz.reader.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 系统能力兼容层：统一按"版本判断 + 运行时探测 + 失败降级"三层次处理。
 *
 * 约定：
 * 1. 版本号只决定走哪条路，不当作"一定能用"的依据；
 * 2. 真正调用前允许先探一次，结果缓存，避免每次重复试错；
 * 3. 任何一项失败都要退到旧方案或静默跳过，最差是不生效，不允许把界面带崩。
 * 4. 每一次降级都记一条，出问题时能查到是哪台机器、哪一项。
 */
public final class SysCompat {

    private SysCompat() {
    }

    public interface Probe {
        boolean test() throws Throwable;
    }

    private static final Map<String, Boolean> CAPS = new HashMap<>();
    private static final Map<String, Boolean> TRIED = new HashMap<>();

    public static int sdk() {
        return Build.VERSION.SDK_INT;
    }

    public static boolean atLeast(int v) {
        return Build.VERSION.SDK_INT >= v;
    }

    /** 探测某项能力是否可用；只试一次，结果记住 */
    public static boolean cap(String key, Probe p) {
        synchronized (CAPS) {
            if (TRIED.containsKey(key)) return Boolean.TRUE.equals(CAPS.get(key));
            TRIED.put(key, true);
        }
        boolean ok = false;
        try {
            ok = p != null && p.test();
        } catch (Throwable t) {
            degrade(key, "能力探测失败", t);
        }
        synchronized (CAPS) {
            CAPS.put(key, ok);
        }
        return ok;
    }

    /** 通知渠道：版本够才建，建失败不影响后续流程 */
    public static boolean channel(Context c, String id, String name, int importance, boolean badge) {
        if (!atLeast(26)) return true;
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            NotificationChannel ch = new NotificationChannel(id, name, importance);
            ch.setShowBadge(badge);
            nm.createNotificationChannel(ch);
            return true;
        } catch (Throwable t) {
            degrade("通知渠道 " + id, "创建失败", t);
            return false;
        }
    }

    /**
     * 前台服务：优先带类型（29 起），失败退回不带类型，再失败也不终止任务。
     * type 传 0 表示不指定类型。
     */
    public static boolean startForeground(Service s, int id, Notification n, int type) {
        if (atLeast(29) && type != 0) {
            try {
                s.startForeground(id, n, type);
                return true;
            } catch (Throwable t) {
                degrade("前台服务 " + id, "带类型启动失败，改走无类型", t);
            }
        }
        try {
            s.startForeground(id, n);
            return true;
        } catch (Throwable t) {
            degrade("前台服务 " + id, "启动失败，改为后台进程内继续", t);
            return false;
        }
    }

    /** 执行一段可能在新系统上不被支持的操作，失败只记日志，不向外抛 */
    public static boolean run(String tag, Runnable r) {
        if (r == null) return false;
        try {
            r.run();
            return true;
        } catch (Throwable t) {
            degrade(tag, "调用失败，已跳过", t);
            return false;
        }
    }

    /** 记一条降级：日志里留痕，缓存文件里留档，最多保留六十四千字节 */
    public static void degrade(String tag, String why, Throwable t) {
        String line = SystemClock.uptimeMillis() / 1000 + "s | sdk " + sdk() + " | " + tag + " | " + why
                + (t == null ? "" : " | " + t.getClass().getSimpleName());
        try {
            android.util.Log.w("SysCompat", line);
        } catch (Throwable ignore) {
        }
        Context c = com.zz.reader.pro.core.AppCtx.get();
        if (c == null) return;
        try {
            File f = new File(c.getCacheDir(), "compat_degrade.txt");
            if (f.exists() && f.length() > 64 * 1024) f.delete();
            try (FileOutputStream fo = new FileOutputStream(f, true)) {
                fo.write((line + "\n").getBytes("UTF-8"));
            }
        } catch (Throwable ignore) {
        }
    }
}
