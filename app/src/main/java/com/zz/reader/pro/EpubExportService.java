package com.zz.reader.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.zz.reader.pro.core.EpubExporter;
import com.zz.reader.pro.core.OcrEngine;

import java.io.File;
import java.io.OutputStream;

/**
 * 导出 EPUB 放到前台服务里跑：拿到唤醒锁，锁屏也继续认。
 * 顺带把进度放到通知栏，屏幕关着也能听进度。
 */
public class EpubExportService extends Service {

    public static final String ACTION_START = "com.zz.reader.pro.EPUB_START";
    public static final String ACTION_CANCEL = "com.zz.reader.pro.EPUB_CANCEL";
    public static final String ACTION_ACK = "com.zz.reader.pro.EPUB_ACK";

    public static volatile boolean running;
    public static volatile boolean cancelReq;
    public static volatile int done, total;
    public static volatile String finishMsg;

    private static String notiTitle = "导出 EPUB";
    private static final int NOTI_ID = 2001;
    private static final int NOTI_DONE_ID = 2002;
    private static final String CHANNEL = "zz_epub_export";
    private static final String CHANNEL_DONE = "zz_epub_done";

    private PowerManager.WakeLock lock;
    private Thread worker;
    private String chanCreated;

    public static void start(Context c, Uri uri, File pdf, String title, File wmDir, File cacheDir,
                            boolean fast, boolean withImages) {
        Intent it = new Intent(c, EpubExportService.class);
        it.setAction(ACTION_START);
        it.putExtra("uri", uri.toString());
        it.putExtra("pdf", pdf.getAbsolutePath());
        it.putExtra("title", title);
        it.putExtra("fast", fast);
        it.putExtra("noimg", !withImages);
        it.putExtra("wm", wmDir == null ? "" : wmDir.getAbsolutePath());
        it.putExtra("cache", cacheDir == null ? "" : cacheDir.getAbsolutePath());
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(it);
        else c.startService(it);
    }

    public static void cancel(Context c) {
        cancelReq = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent == null ? null : intent.getAction();
        if (ACTION_CANCEL.equals(act)) {
            cancelReq = true;
            return START_NOT_STICKY;
        }
        if (ACTION_ACK.equals(act)) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(NOTI_DONE_ID);
            } catch (Throwable ignore) {
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(act)) return START_NOT_STICKY;
        if (running) return START_NOT_STICKY;

        notifyChan();
        startForeground(NOTI_ID, buildNoti("正在准备", true));

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zz:epub-export");
                lock.setReferenceCounted(false);
                lock.acquire(6 * 60 * 60 * 1000L);
            }
        } catch (Throwable ignore) {
        }

        final Uri uri = Uri.parse(intent.getStringExtra("uri"));
        final File pdf = new File(intent.getStringExtra("pdf"));
        final String title = intent.getStringExtra("title");
        final boolean fast = intent.getBooleanExtra("fast", false);
        final boolean withImages = !intent.getBooleanExtra("noimg", false);
        notiTitle = withImages ? "导出 EPUB" : "导出纯文本 EPUB";
        String wm = intent.getStringExtra("wm");
        final File wmDir = (wm == null || wm.isEmpty()) ? null : new File(wm);
        String cp = intent.getStringExtra("cache");
        final File cacheDir = (cp == null || cp.isEmpty()) ? null : new File(cp);

        running = true;
        cancelReq = false;
        done = 0;
        finishMsg = null;
        try {
            com.zz.reader.pro.core.EpubTask.saveStart(this, pdf.getAbsolutePath(), uri.toString(),
                    title, wm, cacheDir == null ? "" : cacheDir.getAbsolutePath(), fast,
                    withImages, 0);
        } catch (Throwable ignore) {
        }

        worker = new Thread(() -> {
            String msg;
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new Exception("写不进去");
                OcrEngine o = OcrEngine.get();
                int pc = o.pageCountOf(pdf);
                total = pc;
                com.zz.reader.pro.core.EpubTask.saveDone(this, 0, pc);
                EpubExporter.Result r = EpubExporter.export(this, o, pdf, title, wmDir, fast, cacheDir, withImages, os,
                        new EpubExporter.Progress() {
                            @Override
                            public boolean onStart(int pageNo, int tt) {
                                total = tt;
                                return cancelReq;
                            }

                            @Override
                            public void onDone(int d, int tt) {
                                done = d;
                                total = tt;
                                // 通知栏每五页刷一次就够，逐页刷只是白白叫醒系统
                                if (d == tt || d % 5 == 0) {
                                    updateNoti("已识别 " + d + " / " + tt + " 页");
                                    com.zz.reader.pro.core.EpubTask.saveDone(
                                            EpubExportService.this, d, tt);
                                }
                            }
                        });
                com.zz.reader.pro.core.EpubTask.clear(this);
                if (r.cancelled) {
                    try {
                        android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri);
                    } catch (Throwable ignore) {}
                    msg = "已取消，未导出";
                    saveLast("已取消", msg, 0, 0, r);
                    notifyDone("导出已取消", msg);
                } else {
                    msg = describe(r, withImages);
                    saveLast("已完成", msg, r.pages, r.images, r);
                    notifyDone("导出完成", msg);
                    finishMsg = msg;
                }
            } catch (Throwable e) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                com.zz.reader.pro.core.EpubTask.clear(this);
                msg = "导出失败：" + why;
                saveLast("失败", msg, 0, 0, null);
                notifyDone("导出失败", msg);
                finishMsg = msg;
            }
            if (finishMsg == null) finishMsg = "导出已取消，未导出";
            running = false;
            releaseLock();
            try {
                stopForeground(false);
            } catch (Throwable ignore) {
            }
            stopSelf();
        }, "epub-export");
        worker.start();
        return START_NOT_STICKY;
    }


    /** 把结果写成一句人话，跳过页、无字页都点名列出 */
    private static String describe(EpubExporter.Result r, boolean withImages) {
        StringBuilder sb = new StringBuilder();
        sb.append("导出完成：共 ").append(r.pages).append(" 页");
        if (withImages) sb.append("，").append(r.images).append(" 张插图");
        else sb.append("（纯文本）");
        if (r.skipped.size() > 0) {
            sb.append("；跳过 ").append(r.skipped.size()).append(" 页（第 ")
              .append(list(r.skipped)).append(" 页）");
        } else {
            sb.append("；未跳过任何页");
        }
        if (r.emptyPages.size() > 0) {
            sb.append("；").append(r.emptyPages.size()).append(" 页未识别出文字（第 ")
              .append(list(r.emptyPages)).append(" 页）");
        }
        return sb.toString();
    }

    private static String list(java.util.List<Integer> pages) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < pages.size(); i++) {
            if (i > 0) b.append("、");
            b.append(pages.get(i));
        }
        return b.toString();
    }

    /** 结果落到本地，界面随时能查到上一次导出的结论，不依赖通知是否被划掉 */
    private void saveLast(String state, String msg, int pages, int images, EpubExporter.Result r) {
        try {
            android.content.SharedPreferences p = getSharedPreferences("zz_epub_last", MODE_PRIVATE);
            p.edit()
             .putString("state", state)
             .putString("msg", msg)
             .putLong("time", System.currentTimeMillis())
             .putInt("pages", pages)
             .putInt("images", images)
             .putString("skipped", r == null ? "" : list(r.skipped))
             .putString("empty", r == null ? "" : list(r.emptyPages))
             .putBoolean("acked", false)
             .apply();
        } catch (Throwable ignore) {
        }
    }

    /** 完成通知：带「确定」动作，点一下才清掉，不会被静默划过 */
    private void notifyDone(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                if (chanCreated == null || !CHANNEL_DONE.equals(chanCreated)) {
                    NotificationChannel ch = new NotificationChannel(CHANNEL_DONE, "导出结果",
                            NotificationManager.IMPORTANCE_DEFAULT);
                    ch.setShowBadge(true);
                    nm.createNotificationChannel(ch);
                    chanCreated = CHANNEL_DONE;
                }
                b = new Notification.Builder(this, CHANNEL_DONE);
            } else {
                b = new Notification.Builder(this);
            }
            Intent open = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            Intent ack = new Intent(this, EpubExportService.class).setAction(ACTION_ACK);
            PendingIntent ap = PendingIntent.getService(this, 2, ack,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            b.setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
             .setSmallIcon(android.R.drawable.stat_sys_download_done)
             .setAutoCancel(true).setOngoing(false).setContentIntent(pi)
             .addAction(new Notification.Action.Builder(null, "确定", ap).build());
            nm.notify(NOTI_DONE_ID, Build.VERSION.SDK_INT >= 16 ? b.build() : b.getNotification());
        } catch (Throwable ignore) {
        }
    }
    private void notifyChan() {
        if (Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL, "导出",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            chanCreated = CHANNEL;
        } catch (Throwable ignore) {
        }
    }

    private Notification buildNoti(String text, boolean ongoing) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle(notiTitle).setContentText(text).setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(ongoing).setOnlyAlertOnce(true).setContentIntent(pi);
        if (ongoing) {
            Intent ci = new Intent(this, EpubExportService.class).setAction(ACTION_CANCEL);
            PendingIntent cp = PendingIntent.getService(this, 1, ci,
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            b.addAction(new Notification.Action.Builder(null, "取消", cp).build());
        }
        return Build.VERSION.SDK_INT >= 16 ? b.build() : b.getNotification();
    }

    private void updateNoti(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTI_ID, buildNoti(text, false));
        } catch (Throwable ignore) {
        }
    }

    private void releaseLock() {
        try {
            if (lock != null && lock.isHeld()) lock.release();
        } catch (Throwable ignore) {
        }
        lock = null;
    }

    @Override
    public void onDestroy() {
        releaseLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
