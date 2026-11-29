package com.zz.reader.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.KeyEvent;

/**
 * 朗读后台保活：切到后台或锁屏后继续朗读。
 * 通知走媒体播放样式，锁屏与通知中心的上一首、下一首映射为上一句、下一句或上一段、下一段，
 * 耳机线控与蓝牙按键由 MediaSession 统一接手。
 */
public class SpeakService extends Service {

    private static final String CHANNEL = "reader_speak_bg";
    private static final int NOTIFY_ID = 2001;

    private static final String ACTION_START = "com.zz.reader.pro.SPEAK_START";
    private static final String ACTION_REFRESH = "com.zz.reader.pro.SPEAK_REFRESH";
    public static final String ACTION_PREV = "com.zz.reader.pro.SPEAK_PREV";
    public static final String ACTION_NEXT = "com.zz.reader.pro.SPEAK_NEXT";
    public static final String ACTION_TOGGLE = "com.zz.reader.pro.SPEAK_TOGGLE";

    private PowerManager.WakeLock wakeLock;
    private MediaSession session;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean playingNow = false;
    private AudioManager am;
    private AudioFocusRequest focusRequest;
    private BroadcastReceiver btnReceiver;
    private AudioTrack silentTrack;
    private Thread silentThread;
    private volatile boolean silentRunning = false;

    /** 由阅读界面注入，动作都在主线程执行 */
    public interface Listener {
        void onPrev();

        void onNext();

        void onPlay();

        void onPause();
    }

    private static Listener listener;

    public static void setListener(Listener l) {
        listener = l;
    }

    public static void start(Context c, String title, String text, String prevLabel,
                             String nextLabel, boolean playing) {
        try {
            Intent i = new Intent(c, SpeakService.class);
            i.setAction(ACTION_START);
            i.putExtra("title", title);
            i.putExtra("text", text);
            i.putExtra("prev", prevLabel);
            i.putExtra("next", nextLabel);
            i.putExtra("playing", playing);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "start 失败", t);
        }
    }

    /** 朗读状态或导航粒度变化时刷新通知与媒体按键文案 */
    public static void refresh(Context c, String title, String text, String prevLabel,
                               String nextLabel, boolean playing) {
        try {
            Intent i = new Intent(c, SpeakService.class);
            i.setAction(ACTION_REFRESH);
            i.putExtra("title", title);
            i.putExtra("text", text);
            i.putExtra("prev", prevLabel);
            i.putExtra("next", nextLabel);
            i.putExtra("playing", playing);
            c.startService(i);
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "refresh 失败", t);
        }
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, SpeakService.class));
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "stop 失败", t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        registerButtonReceiver();
        startSilentKeeper();
        try {
            session = new MediaSession(this, "EasyReaderSpeak");
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setCallback(new MediaSession.Callback() {
                @Override
                public void onSkipToPrevious() {
                    dispatch(0);
                }

                @Override
                public void onSkipToNext() {
                    dispatch(1);
                }

                @Override
                public void onPlay() {
                    dispatch(2);
                }

                @Override
                public void onPause() {
                    dispatch(3);
                }

                @Override
                public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
            });
            session.setActive(true);
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "MediaSession 初始化失败", t);
        }
    }

    /**
     * 媒体按键兜底：部分系统与耳机不会把按键交给媒体会话，
     * 用高优先级广播接收器直接收 MEDIA_BUTTON，再分派到同一套动作。
     */
    /**
     * 静音播放通道：朗读由系统语音引擎发声，本应用自身没有音频轨，
     * 系统就不会把本应用登记为当前播放器，媒体按键与耳机线控便会被送到别处。
     * 这里用一条零音量、纯静音的媒体音频轨占住播放器身份，声音与功耗都可忽略。
     */
    private void startSilentKeeper() {
        if (silentRunning) return;
        try {
            int sr = 44100;
            int minBuf = AudioTrack.getMinBufferSize(sr,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(minBuf, 4096);
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            if (Build.VERSION.SDK_INT >= 23) {
                silentTrack = new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
            } else {
                silentTrack = new AudioTrack(attrs, fmt, bufSize,
                        AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
            }
            silentTrack.setVolume(0f);
            silentTrack.play();
            silentRunning = true;
            silentThread = new Thread(() -> {
                short[] zeros = new short[512];
                try {
                    while (silentRunning && silentTrack != null) {
                        int n = silentTrack.write(zeros, 0, zeros.length);
                        if (n <= 0) {
                            try {
                                Thread.sleep(20);
                            } catch (InterruptedException e) {
                                break;
                            }
                        }
                    }
                } catch (Throwable t) {
                    android.util.Log.w("SpeakService", "静音通道写入中断", t);
                }
            }, "speak-silence");
            silentThread.setDaemon(true);
            silentThread.start();
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "静音通道启动失败", t);
        }
    }

    private void stopSilentKeeper() {
        silentRunning = false;
        try {
            if (silentTrack != null) {
                silentTrack.stop();
                silentTrack.release();
            }
        } catch (Throwable ignored) {
        }
        silentTrack = null;
        silentThread = null;
    }

    private void registerButtonReceiver() {
        try {
            if (btnReceiver == null) {
                btnReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) return;
                        KeyEvent ev = Build.VERSION.SDK_INT >= 33
                                ? intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                                : intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                        handleKey(ev);
                    }
                };
            }
            IntentFilter f = new IntentFilter(Intent.ACTION_MEDIA_BUTTON);
            f.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btnReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(btnReceiver, f);
            }
            if (Build.VERSION.SDK_INT < 26) {
                if (am == null) am = (AudioManager) getSystemService(AUDIO_SERVICE);
                am.registerMediaButtonEventReceiver(
                        new ComponentName(this, SpeakService.class));
            }
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "注册媒体按键接收失败", t);
        }
    }

    private void handleKey(KeyEvent ev) {
        if (ev == null || ev.getAction() != KeyEvent.ACTION_DOWN) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (ev.getKeyCode() == lastKeyCode && now - lastKeyAt < 400) return;
        lastKeyCode = ev.getKeyCode();
        lastKeyAt = now;
        switch (ev.getKeyCode()) {
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                dispatch(1);
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                dispatch(0);
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                dispatch(2);
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                dispatch(3);
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                dispatch(playingNow ? 3 : 2);
                break;
            default:
                break;
        }
    }

    private int lastKeyCode = -1;
    private long lastKeyAt = 0;

    private void dispatch(int what) {
        main.post(() -> {
            Listener l = listener;
            if (l == null) return;
            try {
                if (what == 0) l.onPrev();
                else if (what == 1) l.onNext();
                else if (what == 2) l.onPlay();
                else l.onPause();
            } catch (Throwable t) {
                android.util.Log.w("SpeakService", "媒体按键处理异常", t);
            }
        });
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
        String action = intent == null ? null : intent.getAction();
        if (ACTION_PREV.equals(action)) {
            dispatch(0);
            return START_STICKY;
        }
        if (ACTION_NEXT.equals(action)) {
            dispatch(1);
            return START_STICKY;
        }
        if (ACTION_TOGGLE.equals(action)) {
            dispatch(playingNow ? 3 : 2);
            return START_STICKY;
        }
        if (Intent.ACTION_MEDIA_BUTTON.equals(action)) {
            KeyEvent ev = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                    : (KeyEvent) intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            handleKey(ev);
            return START_STICKY;
        }
        String title = intent == null ? null : intent.getStringExtra("title");
        String text = intent == null ? null : intent.getStringExtra("text");
        String prev = intent == null ? null : intent.getStringExtra("prev");
        String next = intent == null ? null : intent.getStringExtra("next");
        boolean playing = intent == null || intent.getBooleanExtra("playing", true);
        if (title == null || title.isEmpty()) title = "正在朗读";
        if (text == null || text.isEmpty()) text = "后台朗读";
        if (prev == null || prev.isEmpty()) prev = "上一句";
        if (next == null || next.isEmpty()) next = "下一句";
        Notification n = build(title, text, prev, next, playing);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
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
        updateSession(title, text, playing);
        playingNow = playing;
        if (playing) requestFocus();
        else abandonFocus();
        acquireLock();
        return START_STICKY;
    }

    private void updateSession(String title, String text, boolean playing) {
        try {
            if (session == null) return;
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, text)
                    .build());
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_PLAY_PAUSE
                            | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                            | PlaybackState.ACTION_SKIP_TO_NEXT)
                    .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                            PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                    .build());
            session.setActive(true);
            // 会话没接住的媒体按键，转给服务再处理一次
            session.setMediaButtonReceiver(PendingIntent.getService(this, 10,
                    new Intent(this, SpeakService.class).setAction(Intent.ACTION_MEDIA_BUTTON),
                    Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "更新媒体会话失败", t);
        }
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, SpeakService.class);
        i.setAction(action);
        return PendingIntent.getService(this, code, i,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    private Notification build(String title, String text, String prevLabel,
                               String nextLabel, boolean playing) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "后台朗读",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("朗读在后台进行时显示，可在锁屏上切换上一句、下一句或上一段、下一段");
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, prevLabel,
                        actionIntent(ACTION_PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "暂停朗读" : "继续朗读",
                        actionIntent(ACTION_TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, nextLabel,
                        actionIntent(ACTION_NEXT, 3)).build());
        if (Build.VERSION.SDK_INT >= 21) {
            Notification.MediaStyle style = new Notification.MediaStyle();
            if (session != null) style.setMediaSession(session.getSessionToken());
            style.setShowActionsInCompactView(0, 1, 2);
            b.setStyle(style);
        }
        return Build.VERSION.SDK_INT >= 16 ? b.build() : b.getNotification();
    }

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            if (playingNow) dispatch(3);
        }
    };

    /**
     * 朗读时申请音频焦点：系统把本应用认作当前播放器，
     * TalkBack 的双指双击与耳机、蓝牙的播放暂停键才会送到本会话。
     */
    private void requestFocus() {
        try {
            if (am == null) am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build();
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener(focusListener, main)
                            .setWillPauseWhenDucked(false)
                            .build();
                }
                am.requestAudioFocus(focusRequest);
            } else {
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "申请音频焦点失败", t);
        }
    }

    private void abandonFocus() {
        try {
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest != null) am.abandonAudioFocusRequest(focusRequest);
            } else {
                am.abandonAudioFocus(focusListener);
            }
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "释放音频焦点失败", t);
        }
    }

    private void acquireLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "reader:speak");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire(30 * 60 * 1000L);
        } catch (Throwable t) {
            android.util.Log.w("SpeakService", "wakeLock 失败", t);
        }
    }

    @Override
    public void onDestroy() {
        abandonFocus();
        stopSilentKeeper();
        try {
            if (btnReceiver != null) unregisterReceiver(btnReceiver);
        } catch (Throwable ignored) {
        }
        try {
            if (session != null) {
                session.setActive(false);
                session.release();
                session = null;
            }
        } catch (Throwable ignored) {
        }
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
