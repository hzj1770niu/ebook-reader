package com.zz.reader.pro;

import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.List;
import java.util.Locale;

/** 系统语音朗读封装：逐句排队朗读，回调当前句子序号 */
public class TtsPlayer {

    public interface Listener {
        void onReady(boolean ok, String message);

        void onSpeakingSentence(int index);

        void onFinishedAll();
    }

    private TextToSpeech tts;
    private boolean ready;
    private Listener listener;
    private int currentIndex = -1;
    private int lastIndex = -1;
    private boolean speaking;
    private int readyState = -1;
    private String readyMsg = "";
    /** 引擎迟迟不回报念完时的兜底计时：按字数估时长，到点就当这批念完了 */
    private final Handler guard = new Handler(Looper.getMainLooper());
    private Runnable guardTask;
    private List<String> queued;
    private int queuedEnd = -1;
    private float lastSpeed = 1f;

    private final Prefs prefs;

    public TtsPlayer(Context context) {
        this(context, new Prefs(context).ttsEngine());
    }

    /**
     * 指定语音引擎；enginePkg 为空表示跟随系统默认。
     * 指定引擎只在本应用内生效，不改动系统的默认语音库。
     */
    public TtsPlayer(Context context, String enginePkg) {
        prefs = new Prefs(context);
        try {
            tts = build(context, enginePkg);
        } catch (Throwable t) {
            SysCompat.degrade("朗读-引擎创建", "创建失败", t);
            readyState = 0;
            readyMsg = "语音引擎启动失败，朗读功能用不了";
        }
    }

    private TextToSpeech build(Context context, String enginePkg) {
        TextToSpeech.OnInitListener l = status -> onInit(status);
        if (enginePkg != null && !enginePkg.isEmpty()) {
            try {
                return new TextToSpeech(context.getApplicationContext(), l, enginePkg);
            } catch (Throwable t) {
                SysCompat.degrade("朗读-指定引擎", "创建失败，回退系统默认", t);
            }
        }
        return new TextToSpeech(context.getApplicationContext(), l);
    }

    private void onInit(int status) {
        if (tts == null) return;
        if (status == TextToSpeech.SUCCESS) {
            // 手机上的语音引擎对"中文"的语言代码支持不一致，按顺序试三种写法
            int r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                r = tts.setLanguage(Locale.CHINA);
            }
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                r = tts.setLanguage(Locale.getDefault());
            }
            ready = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
            if (ready) {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        int idx = parseIndex(utteranceId);
                        currentIndex = idx;
                        if (listener != null) listener.onSpeakingSentence(idx);
                        // 每句开口时按剩余字数重新估计，比整批一个总时长更准
                        armGuardForRemaining(idx);
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        int idx = parseIndex(utteranceId);
                        if (idx == lastIndex) {
                            cancelGuard();
                            speaking = false;
                            currentIndex = -1;
                            if (listener != null) listener.onFinishedAll();
                        }
                    }

                    @Override
                    public void onError(String utteranceId) {
                        cancelGuard();
                        speaking = false;
                        currentIndex = -1;
                        if (listener != null) listener.onFinishedAll();
                    }
                });
                readyState = 1;
                readyMsg = "语音引擎已就绪";
                if (listener != null) listener.onReady(true, readyMsg);
            } else {
                readyState = 0;
                readyMsg = "所选语音引擎不支持中文，请更换引擎或改用系统默认。";
                if (listener != null) listener.onReady(false, readyMsg);
            }
        } else {
            readyState = 0;
            readyMsg = "语音引擎启动失败，朗读功能用不了";
            if (listener != null) listener.onReady(false, readyMsg);
        }
    }

    /** 界面可能比引擎晚一步注册监听，这里把已经出来的结果补发一次 */
    public void setListener(Listener l) {
        this.listener = l;
        if (l != null && readyState >= 0) l.onReady(readyState == 1, readyMsg);
    }

    public boolean isReady() {
        return ready;
    }

    public boolean isSpeaking() {
        return speaking || (tts != null && tts.isSpeaking());
    }

    public void setSpeed(float speed) {
        if (tts != null) tts.setSpeechRate(speed);
    }

    /**
     * 从 startIndex 开始朗读这批句子；会先清空之前的朗读队列。
     */
    public void speak(List<String> sentences, int startIndex, float speed) {
        speakSystem(sentences, startIndex, speed);
    }

    /** 系统语音路径 */
    private void speakSystem(List<String> sentences, int startIndex, float speed) {
        if (tts == null) {
            if (listener != null) listener.onFinishedAll();
            return;
        }
        tts.stop();
        if (sentences == null || sentences.isEmpty()) {
            if (listener != null) listener.onFinishedAll();
            return;
        }
        if (startIndex < 0) startIndex = 0;
        if (startIndex >= sentences.size()) startIndex = sentences.size() - 1;
        tts.setSpeechRate(speed);
        speaking = true;
        currentIndex = startIndex;
        lastIndex = -1;
        queued = sentences;
        queuedEnd = -1;
        lastSpeed = speed;
        for (int i = startIndex; i < sentences.size(); i++) {
            String text = sentences.get(i);
            if (text == null || text.trim().isEmpty()) continue;
            Bundle params = new Bundle();
            int mode = lastIndex < 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD;
            String id = i + "#" + sentences.size();
            tts.speak(text, mode, params, id);
            lastIndex = i;
        }
        queuedEnd = lastIndex;
        armGuard(budgetMs(charsFrom(startIndex, lastIndex), speed));
    }

    /** 从 from 到 to 这几句的总字数 */
    private int charsFrom(int from, int to) {
        if (queued == null || to < 0) return 0;
        int n = 0;
        for (int i = Math.max(0, from); i <= to && i < queued.size(); i++) {
            String t = queued.get(i);
            if (t != null) n += t.trim().length();
        }
        return n;
    }

    /** 按中文字数估朗读时长：每秒约 4.5 字，乘以语速，另留余量 */
    private long budgetMs(int chars, float speed) {
        double sec = chars / 4.5 / Math.max(0.5f, speed);
        return (long) (sec * 1000 * 1.5) + 5000;
    }

    private void armGuard(long ms) {
        cancelGuard();
        guardTask = new Runnable() {
            @Override
            public void run() {
                guardTask = null;
                if (!speaking) return;
                // 引擎没有回报念完：按念完处理，让朗读继续往下走，不卡在当前页或当前段
                speaking = false;
                currentIndex = -1;
                if (listener != null) listener.onFinishedAll();
            }
        };
        guard.postDelayed(guardTask, Math.max(1000, ms));
    }

    private void armGuardForRemaining(int idx) {
        if (queued == null || queuedEnd < 0) return;
        armGuard(budgetMs(charsFrom(idx, queuedEnd), lastSpeed));
    }

    private void cancelGuard() {
        if (guardTask != null) {
            guard.removeCallbacks(guardTask);
            guardTask = null;
        }
    }

    public void stop() {
        cancelGuard();
        if (tts != null) tts.stop();
        speaking = false;
        currentIndex = -1;
    }

    /** 只念一句：读完即回调结束，用于上一句、下一句这类单步导航 */
    public void speakSingle(List<String> sentences, int index, float speed) {
        if (tts == null || sentences == null || sentences.isEmpty()) return;
        if (index < 0) index = 0;
        if (index >= sentences.size()) index = sentences.size() - 1;
        String text = sentences.get(index);
        if (text == null || text.trim().isEmpty()) return;
        tts.stop();
        tts.setSpeechRate(speed);
        speaking = true;
        currentIndex = index;
        lastIndex = index;
        queued = sentences;
        queuedEnd = index;
        lastSpeed = speed;
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, new Bundle(), index + "#1");
        armGuard(budgetMs(text.trim().length(), speed));
    }

    public int currentIndex() {
        return currentIndex;
    }

    public void shutdown() {
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        ready = false;
    }

    private int parseIndex(String utteranceId) {
        if (utteranceId == null) return -1;
        int hash = utteranceId.indexOf('#');
        if (hash < 0) return -1;
        try {
            return Integer.parseInt(utteranceId.substring(0, hash));
        } catch (Exception e) {
            return -1;
        }
    }
}
