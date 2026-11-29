package com.zz.reader.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** 识别后台保活：离开本书或切到后台后继续文字识别 */
public class OcrService extends Service {

    private static final String CHANNEL = "reader_ocr_bg";
    private static final int NOTIFY_ID = 2002;

    private PowerManager.WakeLock wakeLock;

    public static void start(Context c, String title) {
        try {
            Intent i = new Intent(c, OcrService.class);
            i.putExtra("title", title);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            android.util.Log.w("SpeakService","start 失败",t);
        }
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, OcrService.class));
        } catch (Throwable t) {
            android.util.Log.w("SpeakService","stop 失败",t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            return handleStart(intent);
        } catch (Throwable t) {
            android.util.Log.w("BgService", "onStartCommand 异常", t);
            return START_NOT_STICKY;
        }
    }

    private int handleStart(Intent intent) {
        String title = intent == null ? null : intent.getStringExtra("title");
        if (title == null || title.isEmpty()) title = "正在识别文字";
        Notification n = build(title);
        // 前台服务在部分系统版本上会被限制启动，失败时不让应用崩溃，任务照常在本进程内继续
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Throwable t) {
            android.util.Log.w("BgService", "startForeground 失败", t);
            try {
                startForeground(NOTIFY_ID, n);
            } catch (Throwable t2) {
                android.util.Log.w("BgService", "startForeground 降级失败", t2);
            }
        }
        acquireLock();
        // 被系统回收后按需重建，保证朗读不中断
        return START_STICKY;
    }

    private Notification build(String title) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "文字识别",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("文字识别在后台进行时显示");
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("文字识别")
                .setContentText(title)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void acquireLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "reader:ocr");
                wakeLock.setReferenceCounted(false);
            }
            // 不设超时：识别整本扫描版 PDF 常常超过半小时，带超时的锁一到期 CPU 就会睡下去，
            // 表现为锁屏后识别停住、进度不再推进。锁只在服务存活期间持有，服务停了即释放。
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable t) {
            android.util.Log.w("SpeakService","wakeLock 失败",t);
        }
    }

    @Override
    public void onDestroy() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
