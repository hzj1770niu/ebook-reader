package com.zz.reader.pro;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.pdf.PdfRenderer;
import android.os.Bundle;
import android.os.Build;
import android.speech.tts.TextToSpeech;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.os.ParcelFileDescriptor;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.zz.reader.pro.core.TextUtil;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 原版式看 PDF：把每一页按它本来的样子画出来，双栏就是双栏，杂志五栏就是五栏。
 * 主要给眼睛用：可以缩放、拖动、点两侧翻页、双指横滑翻页。
 * 每页上还挂着这页的文字（识别结果或文字层），读屏聚焦到页面上能听到内容，不至于什么都读不到。
 */
public class PdfViewActivity extends Activity {

    public static final String EXTRA_PDF = "pdf";
    public static final String EXTRA_PAGE = "page";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_OCR = "ocr";

    private ParcelFileDescriptor fd;
    private PdfRenderer renderer;
    private int total = 0, page = 1;
    private PdfPageView pv;
    private TextView tvPage;
    private File ocrDir;
    private String title = "";
    private LinearLayout topBar, bottomBar;
    private Button btnShowBars;
    private TextToSpeech tts;
    private boolean ttsReady;
    private Button btnSpeak;
    /** 正在整页往下读：读完这页自动翻下一页接着读 */
    private boolean speaking;
    private String utterId = "";
    /** 朗读语速，用阅读设置里那个，跟正文朗读保持一致 */
    private float speed = 1f;
    /** 连着几页都没认出文字，别一直往下空翻 */
    private int emptyPages = 0;
    /** 这一页开口的时间与估算时长：语音引擎不回报念完时按它兜底推进 */
    private long utterStartAt = 0;
    private long utterBudgetMs = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        title = getIntent().getStringExtra(EXTRA_TITLE);
        page = getIntent().getIntExtra(EXTRA_PAGE, 1);
        String ocr = getIntent().getStringExtra(EXTRA_OCR);
        if (ocr != null && !ocr.isEmpty()) {
            File d = new File(ocr);
            if (d.isDirectory()) ocrDir = d;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        pv = new PdfPageView();
        root.addView(pv, new FrameLayout.LayoutParams(-1, -1));

        // 顶栏：标题 + 关闭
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
        tvTitle.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        top.addView(tvTitle, lp);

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

        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        root.addView(top, tp);
        topBar = top;

        // 底栏：上一页 / 页码 / 下一页
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.setPadding(dp(8), dp(6), dp(8), dp(6));
        bottom.setBackgroundColor(0xF2181818);

        Button btnPrev = new Button(this);
        btnPrev.setText("上一页");
        btnPrev.setContentDescription("上一页");
        btnPrev.setOnClickListener(v -> prev());
        bottom.addView(btnPrev);

        tvPage = new TextView(this);
        tvPage.setTextColor(Color.WHITE);
        tvPage.setTextSize(13);
        tvPage.setGravity(Gravity.CENTER);
        tvPage.setFocusable(true);
        bottom.addView(tvPage, new LinearLayout.LayoutParams(0, -2, 1));

        btnSpeak = new Button(this);
        btnSpeak.setText("朗读");
        btnSpeak.setContentDescription("从这一页开始朗读，会一直往下读");
        btnSpeak.setOnClickListener(v -> toggleSpeak());
        bottom.addView(btnSpeak);

        Button btnNext = new Button(this);
        btnNext.setText("下一页");
        btnNext.setContentDescription("下一页");
        btnNext.setOnClickListener(v -> next());
        bottom.addView(btnNext);

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bottom, bp);
        bottomBar = bottom;

        // 隐藏控件以后右下角留一个"控件"，摸回来
        btnShowBars = new Button(this);
        btnShowBars.setText("控件");
        btnShowBars.setContentDescription("显示控件");
        btnShowBars.setVisibility(View.GONE);
        btnShowBars.setOnClickListener(v -> setBarsVisible(true));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(dp(72), dp(44),
                Gravity.BOTTOM | Gravity.END);
        sp.setMargins(0, 0, dp(10), dp(10));
        root.addView(btnShowBars, sp);

        setContentView(root);
        try {
            speed = new Prefs(getApplicationContext()).style().ttsSpeed;
        } catch (Throwable ignore) {
            speed = 1f;
        }
        if (speed < 0.5f) speed = 0.5f;
        if (speed > 4f) speed = 4f;
        tts = TtsEngines.create(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                try {
                    tts.setLanguage(Locale.CHINA);
                } catch (Throwable ignore) {
                }
                // 原版式这里的语速以前用的是引擎默认值，跟正文朗读那边完全两套，
                // 正文里设的 2.5 倍到这里就丢了。这里统一接上同一个设置，每次开口前再补一次。
                try {
                    tts.setSpeechRate(speed);
                } catch (Throwable ignore) {
                }
                try {
                    tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {
                        }

                        @Override
                        public void onDone(String utteranceId) {
                            runOnUiThread(() -> onSpoken(utteranceId));
                        }

                        @Override
                        public void onError(String utteranceId) {
                            runOnUiThread(() -> {
                                speaking = false;
                                updateSpeakButton();
                            });
                        }
                    });
                } catch (Throwable ignore) {
                }
                ttsReady = true;
            }
        });
        openPdf();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    /** 隐藏顶栏底栏，画面上只留一个"控件"按钮 */
    private void setBarsVisible(boolean on) {
        if (topBar != null) topBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (bottomBar != null) bottomBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (btnShowBars != null) btnShowBars.setVisibility(on ? View.GONE : View.VISIBLE);
    }

    private void openPdf() {
        String path = getIntent().getStringExtra(EXTRA_PDF);
        if (path == null || path.isEmpty()) {
            toast("没有拿到这本书的文件");
            finish();
            return;
        }
        try {
            fd = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(fd);
            total = renderer.getPageCount();
            if (page < 1) page = 1;
            if (page > total) page = total;
        } catch (Throwable e) {
            toast("打不开这个 PDF：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            finish();
            return;
        }
        pv.post(() -> showPage(page));
    }

    /** 点一下开始整页往下读，再点一下停 */
    private void toggleSpeak() {
        if (speaking) {
            speaking = false;
            utterStartAt = 0;
            stopSpeak();
            updateSpeakButton();
            toast("已停止朗读");
            return;
        }
        if (!ttsReady) {
            toast("语音引擎尚未就绪，请稍后");
            return;
        }
        if (total <= 0) return;
        emptyPages = 0;
        speaking = true;
        updateSpeakButton();
        speakCurrent();
    }

    /** 从这一页开口念；这页没认出文字就往后找，最多连找五页 */
    private void speakCurrent() {
        if (!speaking) return;
        for (int tries = 0; tries < 6; tries++) {
            String text = speechText(page);
            if (!text.isEmpty()) {
                emptyPages = 0;
                try {
                    tts.setSpeechRate(speed);
                    utterId = "p" + page + "-" + System.nanoTime();
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utterId);
                    utterStartAt = System.currentTimeMillis();
                    // 按中文字数估时长：每秒约 4.5 字，除以倍数，再留一半余量
                    double sec = text.length() / 4.5 / Math.max(0.5f, speed);
                    utterBudgetMs = (long) (sec * 1000 * 1.5) + 5000;
                    armWatchdog();
                } catch (Throwable e) {
                    speaking = false;
                    updateSpeakButton();
                }
                return;
            }
            emptyPages++;
            if (page >= total || emptyPages >= 5) {
                speaking = false;
                updateSpeakButton();
                toast(emptyPages >= 5 ? "后续页面尚未识别出文字，阅读到此" : "已经读到最后一页了");
                return;
            }
            showPage(page + 1, true);
        }
    }

    /** 这一页要念的内容：把半句话的换行接起来，别一句一顿 */
    private String speechText(int p) {
        String t = TextUtil.joinWrappedLines(readOcr(p));
        StringBuilder sb = new StringBuilder(t.length());
        for (String line : t.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            if (sb.length() > 0) {
                String prev = sb.toString();
                if (!TextUtil.endsWithSentence(prev)) sb.append('，');
            }
            sb.append(l);
        }
        return clip(sb.toString(), 20000).trim();
    }

    /** 一页念完了：还在读就翻下一页接着念 */
    private void onSpoken(String id) {
        if (!speaking) return;
        // 只拦明显属于别的页的回声；引擎把标识留空或改写时不能当作回声丢掉，
        // 否则永远等不到"念完"，停在当前页不往下走
        if (id != null && !id.isEmpty() && !id.equals(utterId)
                && !id.startsWith("p" + page + "-")) return;
        onPageSpoken();
    }

    /** 当前页结束，推进到下一页 */
    private void onPageSpoken() {
        if (!speaking) return;
        utterStartAt = 0;
        if (page >= total) {
            speaking = false;
            updateSpeakButton();
            toast("已经读到最后一页了");
            return;
        }
        showPage(page + 1, true);
        speakCurrent();
    }

    /** 兜底：超过估算时长仍没收到念完信号，就当这一页念完了 */
    private void armWatchdog() {
        pv.removeCallbacks(watchdog);
        pv.postDelayed(watchdog, Math.max(1000, utterBudgetMs));
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!speaking || utterStartAt <= 0) return;
            long elapsed = System.currentTimeMillis() - utterStartAt;
            if (elapsed < utterBudgetMs) {
                pv.postDelayed(this, Math.max(500, utterBudgetMs - elapsed));
                return;
            }
            utterStartAt = 0;
            onPageSpoken();
        }
    };

    private void updateSpeakButton() {
        if (btnSpeak == null) return;
        btnSpeak.setText(speaking ? "停止" : "朗读");
        btnSpeak.setContentDescription(speaking
                ? "停止朗读" : "从这一页开始朗读，读完自动翻下一页");
    }

    private void stopSpeak() {
        utterStartAt = 0;
        if (pv != null) pv.removeCallbacks(watchdog);
        if (tts != null) try { tts.stop(); } catch (Throwable ignore) {}
    }

    private void next() {
        if (page >= total) {
            toast("已经是最后一页");
            return;
        }
        showPage(page + 1);
    }

    private void prev() {
        if (page <= 1) {
            toast("已经是第一页");
            return;
        }
        showPage(page - 1);
    }

    private void showPage(int p) {
        showPage(p, false);
    }

    /** keepSpeaking：连续朗读自己翻页时用，翻完页别把正在念的停掉 */
    private void showPage(int p, boolean keepSpeaking) {
        if (renderer == null) return;
        if (p < 1) p = 1;
        if (p > total) p = total;
        page = p;
        PdfRenderer.Page rp = null;
        try {
            rp = renderer.openPage(p - 1);
            int vw = pv.getWidth() > 0 ? pv.getWidth() : getResources().getDisplayMetrics().widthPixels;
            int vh = pv.getHeight() > 0 ? pv.getHeight() : getResources().getDisplayMetrics().heightPixels;
            int w = Math.max(1, Math.min(vw, 1600));
            int h = Math.max(1, Math.round((float) rp.getHeight() / rp.getWidth() * w));
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            rp.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            pv.setBitmap(bmp, vw, vh);
            tvPage.setText("第 " + page + " / " + total + " 页");
            tvPage.setContentDescription("第 " + page + " 页，共 " + total + " 页");
            String text = readOcr(page);
            String cd = "第 " + page + " 页，共 " + total + " 页。";
            if (text == null || text.trim().isEmpty()) {
                pv.setContentDescription(cd + "本页尚未识别出文字");
            } else {
                pv.setContentDescription(cd + "这页的文字：" + clip(text, 2600));
            }
            if (!keepSpeaking) {
                speaking = false;
                stopSpeak();
                updateSpeakButton();
                // 手动翻页才把焦点交回页面，让读屏从这页开头念。
                // 连续朗读自动翻页时不能抢焦点：读屏会把整页文字再念一遍，
                // 听起来就像同一页被反复朗读、不往下走。
                pv.post(() -> {
                    pv.requestFocus();
                    try {
                        pv.performAccessibilityAction(
                                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
                        pv.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
                    } catch (Throwable ignore) {
                    }
                });
            }
        } catch (Throwable e) {
            toast("这一页渲染不出来：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        } finally {
            if (rp != null) {
                try {
                    rp.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        s = s.replace('\u0000', ' ').trim();
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** 这页已有的文字（识别结果）；没有就返回空 */
    private String readOcr(int p) {
        if (ocrDir == null) return "";
        File f = new File(ocrDir, "p" + p + ".txt");
        if (!f.isFile() || f.length() == 0) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            return "";
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        if (tts != null) {
            try { tts.stop(); } catch (Throwable ignore) {}
            try { tts.shutdown(); } catch (Throwable ignore) {}
            tts = null;
        }
        try {
            if (renderer != null) renderer.close();
        } catch (Throwable ignore) {
        }
        try {
            if (fd != null) fd.close();
        } catch (Throwable ignore) {
        }
        renderer = null;
        fd = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------ 画页面的视图

    class PdfPageView extends View {

        private Bitmap bmp;
        private final Matrix mx = new Matrix();
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private float scale = 1f;
        private float tx = 0f, ty = 0f;
        private int vw, vh;
        private float lastX, lastY;
        private float downX, downY;
        private boolean flippedThisGesture;
        private static final int ACT_SPEAK = A11y.PLANE_SPEAK;
        private static final int ACT_NEXT = A11y.PLANE_NEXT;
        private static final int ACT_PREV = A11y.PLANE_PREV;

        private final ScaleGestureDetector sgd;
        private final GestureDetector gd;

        PdfPageView() {
            super(PdfViewActivity.this);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            // 工具栏隐藏时，读屏的"操作"菜单里还能翻页、还能朗读
            setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_SPEAK,
                            speaking ? "停止朗读" : "朗读这一页"));
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_NEXT, "下一页"));
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(ACT_PREV, "上一页"));
                }

                @Override
                public boolean performAccessibilityAction(View host, int action, Bundle args) {
                    if (action == ACT_SPEAK) {
                        toggleSpeak();
                        return true;
                    }
                    if (action == ACT_NEXT) {
                        next();
                        return true;
                    }
                    if (action == ACT_PREV) {
                        prev();
                        return true;
                    }
                    return super.performAccessibilityAction(host, action, args);
                }
            });
            sgd = new ScaleGestureDetector(PdfViewActivity.this,
                    new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        @Override
                        public boolean onScale(ScaleGestureDetector d) {
                            float f = d.getScaleFactor();
                            float ns = Math.max(1f, Math.min(6f, scale * f));
                            float ratio = ns / scale;
                            if (ratio == 1f) return true;
                            scale = ns;
                            tx = d.getFocusX() - (d.getFocusX() - tx) * ratio;
                            ty = d.getFocusY() - (d.getFocusY() - ty) * ratio;
                            clampPan();
                            invalidate();
                            return true;
                        }
                    });
            gd = new GestureDetector(PdfViewActivity.this, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    float x = e.getX();
                    if (x < getWidth() * 0.32f) {
                        prev();
                        return true;
                    }
                    if (x > getWidth() * 0.68f) {
                        next();
                        return true;
                    }
                    return false;
                }
            });
        }

        void setBitmap(Bitmap b, int viewW, int viewH) {
            Bitmap old = bmp;
            bmp = b;
            vw = viewW;
            vh = viewH;
            scale = 1f;
            tx = 0f;
            ty = 0f;
            clampPan();
            invalidate();
            if (old != null && old != b && !old.isRecycled()) old.recycle();
        }

        private void clampPan() {
            if (bmp == null) return;
            float sw = bmp.getWidth() * scale;
            float sh = bmp.getHeight() * scale;
            // 横竖都居中，超出的部分才允许拖
            tx = sw <= vw ? (vw - sw) / 2f : Math.min(0f, Math.max(vw - sw, tx));
            ty = sh <= vh ? (vh - sh) / 2f : Math.min(0f, Math.max(vh - sh, ty));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bmp == null || bmp.isRecycled()) return;
            mx.reset();
            mx.postScale(scale, scale);
            mx.postTranslate(tx, ty);
            canvas.drawBitmap(bmp, mx, paint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            sgd.onTouchEvent(e);
            gd.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastX = e.getX();
                    lastY = e.getY();
                    downX = e.getX();
                    downY = e.getY();
                    flippedThisGesture = false;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    lastX = e.getX();
                    lastY = e.getY();
                    downX = e.getX();
                    downY = e.getY();
                    flippedThisGesture = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getX() - lastX;
                    float dy = e.getY() - lastY;
                    // 从按下算起总共走了多远，不能只算这一帧的位移，否则永远达不到阈值
                    float movedX = e.getX() - downX;
                    float movedY = e.getY() - downY;
                    boolean horizontal = Math.abs(movedX) > Math.abs(movedY) * 1.4f;
                    if (e.getPointerCount() >= 2) {
                        // 双指横滑翻页，一次手势只翻一页
                        if (!flippedThisGesture && horizontal
                                && Math.abs(movedX) > getWidth() * 0.10f) {
                            flippedThisGesture = true;
                            if (movedX < 0) next();
                            else prev();
                        }
                    } else if (scale <= 1.05f) {
                        // 没放大时单指横滑也翻页，跟阅读页手感一致
                        if (!flippedThisGesture && horizontal
                                && Math.abs(movedX) > getWidth() * 0.18f) {
                            flippedThisGesture = true;
                            if (movedX < 0) next();
                            else prev();
                        }
                    } else {
                        tx += dx;
                        ty += dy;
                        clampPan();
                        invalidate();
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                    return true;
                }
                default:
                    return true;
            }
        }
    }
}
