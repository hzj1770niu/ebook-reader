package com.zz.reader.pro;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.Locale;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 原版式看 EPUB / Kindle：直接拿书里原本的网页和样式渲染，两栏就是两栏，三栏就是三栏。
 * 这一层主要给眼睛用；靠读屏听书的话，逐段导航不如重排版顺手，进去会提示一次。
 */
public class HtmlOrigActivity extends Activity {

    public static final String EXTRA_DIR = "dir";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_PAGES = "pages";   // 每项 "相对路径\t标题"

    private WebView wv;
    private TextView tvPage;
    private LinearLayout topBar, bottomBar;
    private Button btnShowBars;
    private TextToSpeech tts;
    private boolean ttsReady;
    private static final int ACT_SPEAK = A11y.PLANE_SPEAK;
    private static final int ACT_NEXT = A11y.PLANE_NEXT;
    private static final int ACT_PREV = A11y.PLANE_PREV;
    private String[] pages = new String[0];
    private String rootDir = "";
    private int index = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        rootDir = getIntent().getStringExtra(EXTRA_DIR);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        String[] p = getIntent().getStringArrayExtra(EXTRA_PAGES);
        if (p != null) pages = p;
        if (rootDir == null) rootDir = "";

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);

        wv = new WebView(this);
        wv.setBackgroundColor(Color.WHITE);
        WebSettings set = wv.getSettings();
        set.setAllowFileAccess(true);
        set.setAllowContentAccess(true);
        try {
            set.setAllowFileAccessFromFileURLs(true);
            set.setAllowUniversalAccessFromFileURLs(true);
        } catch (Throwable ignore) {
        }
        set.setJavaScriptEnabled(false);
        set.setBuiltInZoomControls(true);
        set.setDisplayZoomControls(false);
        set.setLoadWithOverviewMode(true);
        set.setUseWideViewPort(true);
        root.addView(wv, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(10), dp(8), dp(10), dp(8));
        top.setBackgroundColor(0xF2181818);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title == null || title.isEmpty() ? "原版式" : title);
        tvTitle.setTextColor(Color.WHITE);
        tvTitle.setTextSize(14);
        tvTitle.setMaxLines(1);
        top.addView(tvTitle, new LinearLayout.LayoutParams(0, -2, 1));

        Button btnHide = new Button(this);
        btnHide.setText("隐藏");
        btnHide.setContentDescription("隐藏控件");
        btnHide.setOnClickListener(v -> setBarsVisible(false));
        top.addView(btnHide);

        Button btnClose = new Button(this);
        btnClose.setText("关闭");
        btnClose.setContentDescription("关闭");
        btnClose.setOnClickListener(v -> finish());
        top.addView(btnClose);

        root.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        topBar = top;

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(8), dp(6), dp(8), dp(6));
        bottom.setBackgroundColor(0xF2181818);

        Button btnPrev = new Button(this);
        btnPrev.setText("上一页");
        btnPrev.setContentDescription("上一页");
        btnPrev.setOnClickListener(v -> go(index - 1));
        bottom.addView(btnPrev);

        tvPage = new TextView(this);
        tvPage.setTextColor(Color.WHITE);
        tvPage.setTextSize(13);
        tvPage.setGravity(Gravity.CENTER);
        tvPage.setFocusable(true);
        bottom.addView(tvPage, new LinearLayout.LayoutParams(0, -2, 1));

        Button btnSpeak = new Button(this);
        btnSpeak.setText("朗读");
        btnSpeak.setContentDescription("朗读这一页");
        btnSpeak.setOnClickListener(v -> speakPage());
        bottom.addView(btnSpeak);

        Button btnNext = new Button(this);
        btnNext.setText("下一页");
        btnNext.setContentDescription("下一页");
        btnNext.setOnClickListener(v -> go(index + 1));
        bottom.addView(btnNext);

        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        bottomBar = bottom;

        btnShowBars = new Button(this);
        btnShowBars.setText("控件");
        btnShowBars.setContentDescription("显示控件");
        btnShowBars.setVisibility(android.view.View.GONE);
        btnShowBars.setOnClickListener(v -> setBarsVisible(true));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(dp(72), dp(44),
                Gravity.BOTTOM | Gravity.END);
        sp.setMargins(0, 0, dp(10), dp(10));
        root.addView(btnShowBars, sp);

        setContentView(root);
        tts = TtsEngines.create(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                try { tts.setLanguage(Locale.CHINA); } catch (Throwable ignore) {}
                ttsReady = true;
            }
        });
        // 工具栏隐藏时，读屏的操作菜单里还能朗读、翻页
        wv.setAccessibilityDelegate(new android.view.View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(android.view.View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_SPEAK, "朗读这一页"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_NEXT, "下一页"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_PREV, "上一页"));
            }

            @Override
            public boolean performAccessibilityAction(android.view.View host, int action, Bundle args) {
                if (action == ACT_SPEAK) { speakPage(); return true; }
                if (action == ACT_NEXT) { go(index + 1); return true; }
                if (action == ACT_PREV) { go(index - 1); return true; }
                return super.performAccessibilityAction(host, action, args);
            }
        });

        if (pages.length == 0) {
            Toast.makeText(this, "未提取到原版式，已使用重排版", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        Toast.makeText(this, "当前为原版式显示。以朗读为主时，建议使用重排版",
                Toast.LENGTH_LONG).show();
        go(0);
    }

    /** 朗读当前这一页的正文 */
    private String currentPlain() {
        if (pages.length == 0) return "";
        String rel = pages[index].split("\t", 2)[0];
        String html = readText(new File(rootDir, rel));
        return plainText(html);
    }

    private void speakPage() {
        String text = currentPlain();
        if (text == null || text.trim().isEmpty()) {
            Toast.makeText(this, "本页没有可读文字", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ttsReady) {
            Toast.makeText(this, "语音引擎尚未就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        int n = Math.min(text.length(), 20000);
        tts.speak(text.substring(0, n), TextToSpeech.QUEUE_FLUSH, null, "htmlpage" + index);
    }

    private void stopSpeak() {
        if (tts != null) try { tts.stop(); } catch (Throwable ignore) {}
    }

    /** 把网页标签扒掉，只留正文，念的时候不念标签和样式 */
    private static String plainText(String html) {
        if (html == null) return "";
        String s = html.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?i)<br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</(p|div|h[1-6]|li|tr)>", "\n");
        s = s.replaceAll("(?s)<[^>]+>", " ");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        s = s.replaceAll("&#\\d+;", " ");
        s = s.replaceAll("[ \t\\u00a0]+", " ");
        s = s.replaceAll("\n\\s*\n+", "\n");
        return s.trim();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /** 隐藏顶栏底栏，画面上只留一个"控件"按钮 */
    private void setBarsVisible(boolean on) {
        if (topBar != null) topBar.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
        if (bottomBar != null) bottomBar.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
        if (btnShowBars != null) btnShowBars.setVisibility(on ? android.view.View.GONE : android.view.View.VISIBLE);
    }

    private void go(int i) {
        if (pages.length == 0) return;
        if (i < 0) {
            Toast.makeText(this, "已是第一页", Toast.LENGTH_SHORT).show();
            return;
        }
        if (i >= pages.length) {
            Toast.makeText(this, "已是最后一页", Toast.LENGTH_SHORT).show();
            return;
        }
        index = i;
        String[] parts = pages[i].split("\t", 2);
        String rel = parts[0];
        String name = parts.length > 1 ? parts[1] : "";
        if (name.isEmpty()) name = "第 " + (i + 1) + " 页";
        tvPage.setText((i + 1) + " / " + pages.length);
        tvPage.setContentDescription((i + 1) + " / " + pages.length + "，" + name);

        File f = new File(rootDir, rel);
        File dir = f.getParentFile();
        String base = dir == null ? "file://" + rootDir + "/" : "file://" + dir.getAbsolutePath() + "/";
        String html = readText(f);
        if (html == null) {
            wv.loadDataWithBaseURL(base,
                    "<html><body style=\"padding:16px;font-size:16px\">这一页读不出来</body></html>",
                    "text/html", "UTF-8", null);
            return;
        }
        wv.loadDataWithBaseURL(base, html, "text/html", "UTF-8", null);
        stopSpeak();
        // 翻页后把焦点落到正文开头
        wv.post(() -> {
            wv.requestFocus();
            try {
                wv.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
            } catch (Throwable ignore) {
            }
        });
    }

    private String readText(File f) {
        if (f == null || !f.isFile()) return null;
        byte[] data = null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            data = bos.toByteArray();
        } catch (Throwable e) {
            return null;
        }
        if (data == null) return null;
        String s = new String(data, StandardCharsets.UTF_8);
        if (s.indexOf('\uFFFD') >= 0) {
            // UTF-8 解出乱字，多半是 GBK
            try {
                s = new String(data, "GBK");
            } catch (Throwable ignore) {
            }
        }
        return s;
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            try { tts.stop(); } catch (Throwable ignore) {}
            try { tts.shutdown(); } catch (Throwable ignore) {}
            tts = null;
        }
        try {
            if (wv != null) {
                wv.stopLoading();
                wv.loadUrl("about:blank");
                ViewGroup parent = (ViewGroup) wv.getParent();
                if (parent != null) parent.removeView(wv);
                wv.destroy();
            }
        } catch (Throwable ignore) {
        }
        wv = null;
        super.onDestroy();
    }
}
