package com.zz.reader.pro;

import com.zz.reader.pro.core.Chapter;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.AlphaAnimation;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.zz.reader.pro.core.Book;
import com.zz.reader.pro.core.ImagePdfBridge;
import com.zz.reader.pro.core.ImageStore;
import com.zz.reader.pro.core.LayoutEngine;
import com.zz.reader.pro.core.PageStyle;
import com.zz.reader.pro.core.ParseException;
import com.zz.reader.pro.core.ParserFactory;
import com.zz.reader.pro.core.TextUtil;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 阅读界面：专业排版（分页、页眉页脚、页码进度）＋ 全程无障碍 */
public class ReaderActivity extends Activity {

    public static final String EXTRA_START_PARA = "start_para";

    private View readerRoot;
    private TextView tvHeader;
    private TextView tvFooter;
    private ScrollView scroll;
    private LinearLayout contentArea;
    private View progressLine;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private TextView tvBookInfo;
    private SeekBar seekProgress;
    private Button btnSpeak;

    private LinearLayout splash;
    private ImageView ivSplashCover;
    private TextView tvSplashTitle;
    private TextView tvSplashSub;
    private boolean splashVisible = false;

    private Prefs prefs;
    private PageStyle style;
    private RecentStore recent;
    private NotesStore notesStore;
    private TtsPlayer tts;

    // 待定的选区起点：段号、段内起始字符；-1 表示没有起点
    private int selStartPara = -1;
    private int selStartChar = 0;
    private int selStartPage = 0;
    private boolean selAnnounced = false;

    private Book book;
    private LayoutEngine engine;
    private int pageIndex = 0;
    private int pendingPara = 0;
    private ImageStore imageStore;

    private Uri sourceUri;
    private boolean barVisible = false;
    private boolean loading = false;

    // 手势
    private boolean twoFingerArmed = false;
    private float gestureStartX;
    private float gestureStartY;
    private final float[] fingerStartX = new float[4];
    private final float[] fingerStartY = new float[4];
    private final int[] fingerId = {-1, -1, -1, -1};
    private float downX;
    private float downY;
    private long downTime;
    private android.view.GestureDetector gestureDetector;
    private boolean singleSwipeDone = false;
    /** 正在横向拖动正文（跟手），此时页面随手指平移 */
    private boolean dragHorizontal = false;
    private boolean swipeHandled = false;

    // 朗读
    private List<String> sentences = new ArrayList<>();

    // ---- 连续流（读屏连续朗读用）：一次渲染若干页的正文，滚动时接着追加，不做整页替换
    private static final int FLOW_BATCH_PAGES = 4;
    private static final int FLOW_MAX_PAGES = 12;
    private int flowStartPage = -1;
    private int flowEndPage = -1;
    private final List<Integer> flowPageChildIndex = new ArrayList<>();
    private final List<Integer> flowPageY = new ArrayList<>();
    private final List<Integer> flowPageSentenceStart = new ArrayList<>();
    private boolean flowAppending = false;
    private boolean speaking = false;
    private Button btnSpeakPrev, btnSpeakNext, btnGran, btnCloseSpeak;
    /** 朗读时的导航粒度：true 按段，false 按句 */
    private boolean speakParaMode = false;
    /** 朗读栏是否显示：开始朗读后为真，点“关闭朗读栏”后为假 */
    private boolean speakSession = false;
    private int lastSpokenIdx = -1;
    private boolean ocrDirty = false;
    private boolean continuous = false;
    private int pendingSpeak = -1;
    private boolean pendingContinuous;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ocrStarted = false;
    /** 整本重识别时强制走本地，忽略“整本都走在线”的设置 */
    private boolean forceLocalWhole = false;
    private volatile boolean ocrCancel = false;
    /** 同一本 PDF 在另一处已被接管或已停止时，这里的旧任务要退出 */
    private static volatile Thread OCR_THREAD = null;
    private static final java.util.Set<String> OCR_CANCEL = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Set<String> OCR_RUNNING = new java.util.HashSet<>();
    private static volatile boolean OCR_ACTIVE = false;
    private static volatile int OCR_TOTAL = 0;
    private static volatile int OCR_DONE = 0;
    /** 上一次云端整本解析在本进程里是否处于"已完成待刷新" */
    private boolean cloudWasActive = false;
    private static volatile boolean OCR_QUOTA_OUT = false;
    private long lastTouchSave = 0;
    private long lastSeek = 0;
    private int layoutRetry = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_reader);

        prefs = new Prefs(this);
        style = prefs.style();
        // 这里只同步一个开关，不能因为识别组件加载失败就连打开书都失败：
        // 个别机型上识别库的本地文件加载不了，提前触发类加载会直接闪退。
        SysCompat.run("打开书-识别开关",
                () -> com.zz.reader.pro.core.OcrEngine.skipFigureText = style.skipImgText);
        recent = new RecentStore(this);
        notesStore = new NotesStore(this);
        tts = new TtsPlayer(this);

        readerRoot = findViewById(R.id.readerRoot);
        tvHeader = findViewById(R.id.tvHeader);
        tvHeader.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tvHeader.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tvHeader.setFocusable(false);
        tvFooter = findViewById(R.id.tvFooter);
        // 页码这行是给眼睛的装饰：不让读屏去念它，也不让它被焦点遍历到
        tvFooter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tvFooter.setFocusable(false);
        tvFooter.setContentDescription(null);
        scroll = findViewById(R.id.scroll);
        contentArea = findViewById(R.id.contentArea);
        gestureDetector = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(MotionEvent e) { return true; }

                    @Override
                    public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                        if (e1 == null || e2 == null || singleSwipeDone) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        float adx = Math.abs(dx);
                        boolean byPos = adx >= dp(16);
                        boolean byVel = Math.abs(vx) > 220f && Math.abs(vx) >= Math.abs(vy);
                        if (!byPos && !byVel) return false;
                        singleSwipeDone = true;
                        swipeHandled = false;
                        ui.post(dx < 0 ? ReaderActivity.this::nextPage : ReaderActivity.this::prevPage);
                        return true;
                    }
                });
        progressLine = findViewById(R.id.progressLine);
        topBar = findViewById(R.id.topBar);
        bottomBar = findViewById(R.id.bottomBar);
        tvBookInfo = findViewById(R.id.tvBookInfo);
        seekProgress = findViewById(R.id.seekProgress);
        btnSpeak = findViewById(R.id.btnSpeak);
        btnSpeakPrev = findViewById(R.id.btnSpeakPrev);
        btnSpeakNext = findViewById(R.id.btnSpeakNext);
        btnGran = findViewById(R.id.btnGran);
        btnSpeakPrev.setOnClickListener(v -> speakNav(-1));
        btnSpeakNext.setOnClickListener(v -> speakNav(1));
        btnGran.setOnClickListener(v -> {
            boolean wasContinuous = continuous && speaking;
            speakParaMode = !speakParaMode;
            paraChain = false;
            if (wasContinuous) {
                tts.stop();
                if (speakParaMode) {
                    int from = navPara >= 0 ? navPara : currentPara();
                    speakParagraphAt(from, 1, true);
                } else {
                    startSpeak(Math.max(0, lastSpokenIdx), true);
                }
            }
            updateSpeakButton();
            announce(speakParaMode ? "已切换为按段朗读" : "已切换为按句朗读");
        });

        splash = findViewById(R.id.splash);
        ivSplashCover = findViewById(R.id.ivSplashCover);
        tvSplashTitle = findViewById(R.id.tvSplashTitle);
        tvSplashSub = findViewById(R.id.tvSplashSub);

        sourceUri = getIntent().getData() != null
                ? getIntent().getData()
                : (Uri) getIntent().getParcelableExtra("uri");
        // 多张图片合成的那本 PDF 由书库直接给文件路径，避免用 file:// 走 Intent 触发暴露检查
        String pathExtra = getIntent().getStringExtra("path");
        if (pathExtra != null && !pathExtra.isEmpty()) {
            File pf = new File(pathExtra);
            if (pf.isFile()) sourceUri = Uri.fromFile(pf);
        }
        pendingPara = getIntent().getIntExtra(EXTRA_START_PARA, 0);
        if (pendingPara == 0 && getIntent().getParcelableExtra("uri") != null) {
            pendingPara = getIntent().getIntExtra(EXTRA_START_PARA, 0);
        }

        splash.setOnClickListener(v -> hideSplash());
        bindTools();
        applyTheme();
        scroll.setAccessibilityDelegate(pagingDelegate());
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> ui.post(this::onFlowScrolled));
        scroll.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

        SpeakService.setListener(new SpeakService.Listener() {
            @Override
            public void onPrev() {
                speakNav(-1);
            }

            @Override
            public void onNext() {
                speakNav(1);
            }

            @Override
            public void onPlay() {
                if (!speaking) toggleSpeak();
            }

            @Override
            public void onPause() {
                if (speaking) toggleSpeak();
            }
        });

        bindTtsListener();

        if (sourceUri == null) {
            Toast.makeText(this, "没有收到要打开的文件", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        loadBook();
    }

    /** 朗读回调单独一处，换引擎重建实例后重新挂一次 */
    private void bindTtsListener() {
        tts.setListener(new TtsPlayer.Listener() {
            @Override
            public void onReady(boolean ok, String message) {
                ui.post(() -> {
                    if (!ok) {
                        announce(message);
                        return;
                    }
                    if (pendingSpeak >= 0) {
                        int idx = pendingSpeak;
                        boolean c = pendingContinuous;
                        pendingSpeak = -1;
                        startSpeak(idx, c);
                    } else if (style.autoSpeak && book != null && !speaking) {
                        startSpeak(0, true);
                    }
                });
            }

            @Override
            public void onSpeakingSentence(int index) {
                lastSpokenIdx = index;
                // 连续滚动时正文里可能夹着未识别页的排队提示，念到这里就停，不继续往下滚
                if (sentences != null && index >= 0 && index < sentences.size()) {
                    String s = sentences.get(index);
                    if (s != null && s.contains("（该页正在排队识别")) {
                        continuous = false;
                        paraChain = false;
                        speaking = false;
                        tts.stop();
                        updateSpeakButton();
                        announce("已到未识别页面，朗读暂停");
                    }
                }
            }

            @Override
            public void onFinishedAll() {
                ui.post(ReaderActivity.this::onSpeakFinished);
            }
        });
    }

    private void bindTools() {
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnToc).setOnClickListener(v -> showToc());
        findViewById(R.id.btnBookmark).setOnClickListener(v -> showBookmarks());
        findViewById(R.id.btnSearch).setOnClickListener(v -> showSearch());
        findViewById(R.id.btnOriginal).setOnClickListener(v -> openOriginal());
        findViewById(R.id.btnExportText).setOnClickListener(v -> askExportAs());
        findViewById(R.id.btnAa).setOnClickListener(v -> SettingsPanel.show(this, style, prefs,
                new SettingsPanel.Callback() {
                    @Override
                    public void onThemeChanged() {
                        applyTheme();
                    }

                    @Override
                    public void onLayoutChanged() {
                        onStyleChanged();
                    }

                    @Override
                    public String encoding() {
                        return prefs.encodingFor(sourceUri == null ? "" : sourceUri.toString());
                    }

                    @Override
                    public void setEncoding(String v) {
                        prefs.setEncodingFor(sourceUri == null ? "" : sourceUri.toString(), v);
                        pendingPara = currentPara();
                        loadBook();
                    }

                    @Override
                    public void onCloudDoc() {
                        confirmCloudDoc();
                    }

                    @Override
                    public void onTtsEngineChanged() {
                        boolean wasSpeaking = speaking;
                        try {
                            tts.shutdown();
                        } catch (Throwable ignore) {
                        }
                        tts = new TtsPlayer(ReaderActivity.this);
                        bindTtsListener();
                        updateSpeakButton();
                        announce("语音引擎已切换为" + TtsEngines.currentLabel(ReaderActivity.this));
                        if (wasSpeaking) {
                            announce("朗读已暂停，可用朗读按钮重新开始");
                        }
                    }
                }));
        findViewById(R.id.btnOcrStatus).setOnClickListener(v -> showOcrStatus());
        btnCloseSpeak = findViewById(R.id.btnCloseSpeak);
        btnCloseSpeak.setOnClickListener(v -> closeSpeakBar());
        findViewById(R.id.btnPrevPage).setOnClickListener(v -> goPage(pageIndex - 1));
        findViewById(R.id.btnNextPage).setOnClickListener(v -> goPage(pageIndex + 1));
        btnSpeak.setOnClickListener(v -> toggleSpeak());

        Button btnNotes = findViewById(R.id.btnNotes);
        btnNotes.setOnClickListener(v -> showNotes());
        findViewById(R.id.btnHideBar).setOnClickListener(v -> setBarVisible(false));
        findViewById(R.id.btnReOcr).setOnClickListener(v -> askReOcr());

        seekProgress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || engine == null) return;
                int max = Math.max(1, engine.pages().size() - 1);
                int target = Math.round(progress / 1000f * max);
                if (flowActive()) {
                    long now = System.currentTimeMillis();
                    if (now - lastSeek < 350) return;
                    lastSeek = now;
                }
                goPage(target);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
    }

    // ---------------------------------------------------------------- 主题

    private void applyTheme() {
        int bg = style.bgColor();
        int fg = style.fgColor();
        int dim = style.dimColor();
        readerRoot.setBackgroundColor(bg);
        scroll.setBackgroundColor(bg);
        contentArea.setBackgroundColor(bg);
        tvHeader.setTextColor(dim);
        tvFooter.setTextColor(dim);
        int lineColor = style.theme == PageStyle.THEME_CONTRAST ? 0xFFFFE600
                : (style.theme == PageStyle.THEME_DARK || style.theme == PageStyle.THEME_BLACK
                ? 0x33FFFFFF : 0x33000000);
        progressLine.setBackgroundColor(lineColor);
        if (splash != null) {
            splash.setBackgroundColor(bg);
            tvSplashTitle.setTextColor(fg);
            tvSplashSub.setTextColor(dim);
        }
        progressLine.setVisibility(style.showProgressBar ? View.VISIBLE : View.GONE);
        tvBookInfo.setTextColor(0xB3FFFFFF);
    }

    // ---------------------------------------------------------------- 加载与排版

    private void loadBook() {
        if (loading) return;
        loading = true;
        announce("正在读取文件");
        new Thread(() -> {
            Book result = null;
            String error = null;
            ImageStore store = null;
            File dir = null;
            try {
                try {
                    getContentResolver().takePersistableUriPermission(sourceUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                File f = FileUtils.copyToCache(this, sourceUri);
                // 图片当书看：先合成一本 PDF，再走 PDF 那条链路，识别、页图、缓存、导出全部复用
                if (ImagePdfBridge.isImage(f.getName())) {
                    final String imgName = FileUtils.queryName(this, sourceUri);
                    ui.post(() -> announce("正在把图片合成一本"));
                    f = ImagePdfBridge.toPdf(this, sourceUri, imgName);
                    sourceUri = Uri.fromFile(f);
                }
                store = new ImageStore(getApplicationContext());
                dir = store.dirFor(f.getName() + "_" + f.length());
                result = ParserFactory.parse(f, prefs.encodingFor(sourceUri.toString()), store, dir);
                // 记下解包目录，以后要补原版式、补识别都靠它
                result.mediaDir = dir;
                result.sourcePath = f.getAbsolutePath();
                result.sourceUri = sourceUri.toString();
                result.sourceSize = f.length();
            } catch (ParseException e) {
                error = e.getMessage();
            } catch (Exception e) {
                error = "读取失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            final Book b = result;
            final String err = error;
            final ImageStore s2 = store;
            ui.post(() -> {
                loading = false;
                if (b == null) {
                    showError(err);
                    return;
                }
                book = b;
                imageStore = s2;
                afterBookLoaded();
            });
        }).start();
    }

    private void afterBookLoaded() {
        findViewById(R.id.btnReOcr).setVisibility(
                book.pdfPath == null ? View.GONE : View.VISIBLE);
        findViewById(R.id.btnExportText).setVisibility(
                alreadyPlainText() ? View.GONE : View.VISIBLE);
        findViewById(R.id.btnOriginal).setVisibility(
                originalAvailable() || origSourceAvailable() ? View.VISIBLE : View.GONE);
        tvBookInfo.setText(bookInfoText());
        readerRoot.post(() -> {
            if (readerRoot.getHeight() <= 0) {
                if (layoutRetry++ < 40) readerRoot.postDelayed(this::afterBookLoaded, 60);
                return;
            }
            layoutRetry = 0;
            showSplash();
            buildLayout(true);
            hintCloudResume();
        });
    }

    /** 上次整本云端解析没跑完，进书时报一声，点「重认」里的整本那一项就能接着查 */
    private void hintCloudResume() {
        try {
            Book bk = book;
            if (bk == null || bk.ocrDir == null || bk.pdfPath == null) return;
            java.io.File f = new java.io.File(bk.ocrDir, "cloud_task.json");
            if (!f.isFile()) return;
            String s = com.zz.reader.pro.core.CacheIO.read(f);
            if (s.contains("\"state\":\"done\"") && !s.contains("\"state\":\"running\"")
                    && !s.contains("\"state\":\"failed\"") && !s.contains("\"state\":\"new\"")) return;
            ui.postDelayed(() -> announce("上次云端解析未完成，可在「重新识别」中选择「整本云端精解析」继续"), 2500);
        } catch (Throwable ignore) {
        }
    }


    /**
     * 扫描版 PDF、以及开了文字层校对的页，识别一律在书打开之后一页一页做，
     * 每做完一页就替换正文并重排，随时能看到进度，不会把打开卡住。
     */
    /** 去掉空白和标点以后还剩几个字，用来判断"这页到底是正文还是图片" */
    private static int compactLen(String s) {
        if (s == null) return 0;
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) n++;
        }
        return n;
    }

    private int chapterIndexOfCurrentPage() {
        try {
            LayoutEngine.Page pg = engine.pages().get(pageIndex);
            Book.Block b = engine.para(pg.startPara);
            return b == null ? -1 : b.chapterIndex;
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean ocrRefreshPending = false;

    /** 当前页刚被识别完：重排一次并保持阅读位置，不影响翻页与朗读外的操作 */
    private void refreshAfterOcrIfCurrent() {
        if (ocrRefreshPending || speaking || isFinishing()) return;
        int ci = chapterIndexOfCurrentPage();
        if (ci < 0) return;
        Chapter ch = book.pdfPages.get(ci + 1);
        if (ch == null || ch.pendingOcr) return;
        ocrRefreshPending = true;
        buildLayout(true);
        ocrRefreshPending = false;
    }

    private boolean fillStarted = false;
    /** 补读完重排时按章回位：段落数量变了，段落号不能再当位置用 */
    private boolean fillAnchor = false;

    /** 打开只看开头几页，剩下的页后台补读：读到哪页，那页就是真正文，打开不再干等 */
    private void startFillWorker() {
        if (book == null || book.pdfFillFrom <= 0 || fillStarted) return;
        fillStarted = true;
        final Book b = book;
        final ImageStore st = imageStore;
        final boolean proof;
        {
            boolean p0 = false;
            try {
                p0 = new Prefs(this).proofOcr();
            } catch (Throwable ignore) {
            }
            proof = p0;
        }
        Thread t = new Thread(() -> {
            try {
                com.zz.reader.pro.core.PdfBookParser.fillRemaining(b, st, b.mediaDir, proof, null);
            } catch (Throwable ignore) {
                b.pdfFillFrom = 0;
            }
            ui.post(() -> {
                if (isFinishing() || book != b) return;
                ensureOcrAfterFill(0);
                relayoutAfterFill(0);
                if (pendingTextExport) {
                    pendingTextExport = false;
                    ui.postDelayed(this::doExportWholeText, 800);
                }
            });
        }, "pdf-fill");
        t.setDaemon(true);
        t.start();
    }

    /** 补出来的页里有扫描页时，识别线程可能已经收工了，这里等它退干净再接着开 */
    private void ensureOcrAfterFill(int tries) {
        if (book == null || !book.needsOcr || tries > 30) return;
        if (ocrStarted) {
            ui.postDelayed(() -> ensureOcrAfterFill(tries + 1), 800);
            return;
        }
        startOcrWorker();
    }

    /** 补读完重排一次：前面的段落一个没动，段落号照旧，阅读位置不会跳 */
    private void relayoutAfterFill(int tries) {
        if (isFinishing() || book == null) return;
        if (speaking) {
            // 朗读中重排会打断朗读，等这一轮读完再排
            if (tries > 300) return;
            ui.postDelayed(() -> relayoutAfterFill(tries + 1), 1000);
            return;
        }
        pendingPara = currentPara();
        // 补读把后文段落数量改了，段落号靠不住；按"章"回位，PDF 一章就是一页
        int ci = chapterIndexOfCurrentPage();
        if (ci >= 0) {
            navAnchorChapter = ci;
            fillAnchor = true;
        }
        buildLayout(true);
    }

    private void startOcrWorker() {
        if (book == null || !book.needsOcr || book.pdfPath == null) return;
        if (ocrStarted) return;
        final String ocrKey = book.pdfPath;
        boolean bg = prefs.style().bgOcr;
        synchronized (OCR_RUNNING) {
            // 同一本书已经有一轮识别在跑，换到别处再打开也不重复启动
            if (OCR_RUNNING.contains(ocrKey)) {
                // 上一次打开这本书留下的识别线程可能仍在跑，先把旧任务叫停，避免两处同时改同一份页数据
                OCR_CANCEL.add(ocrKey);
                OCR_RUNNING.remove(ocrKey);
                // 不在主线程等待，旧任务由取消标记自行退出
            }
            OCR_RUNNING.add(ocrKey);
        }
        ocrStarted = true;
        ocrCancel = false;
        OCR_CANCEL.remove(ocrKey);
        if (bg) OcrService.start(this, (book.title.isEmpty() ? "PDF" : book.title) + " · 文字识别中");
        OCR_ACTIVE = true;
        OCR_TOTAL = book.pdfPageCount;
        // 进度要按“全书还剩多少待识别”来算：已经做过并落盘的页算已完成，
        // 否则每次打开都从 0 页起报，看上去像之前识别的结果都丢了。
        final int alreadyDone = Math.max(0, OCR_TOTAL - pendingPageCount());
        OCR_DONE = alreadyDone;
        updateOcrStatusButton();
        final Book b = book;
        final boolean forceLocal = forceLocalWhole;
        forceLocalWhole = false;
        final java.io.File pdf = new java.io.File(b.pdfPath);
        Thread t = new Thread(() -> {
          try {
            com.zz.reader.pro.core.OcrEngine o = null;
            String fail = null;
            try {
                o = com.zz.reader.pro.core.OcrEngine.get();
            } catch (Throwable e) {
                fail = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            if (o == null) {
                final String f = fail;
                synchronized (OCR_RUNNING) { OCR_RUNNING.remove(ocrKey); }
                OcrService.stop(ReaderActivity.this);
                OCR_ACTIVE = false;
                ui.post(() -> showNote("本地识别引擎未能启动：" + f));
                return;
            }
            final int total = b.pdfPageCount;
            com.zz.reader.pro.Prefs op = new com.zz.reader.pro.Prefs(ReaderActivity.this);
            if (op.onlineAk().isEmpty() && com.zz.reader.pro.OnlineConfig.AK != null
                    && !com.zz.reader.pro.OnlineConfig.AK.isEmpty()) {
                op.setOnlineAk(com.zz.reader.pro.OnlineConfig.AK);
                op.setOnlineSk(com.zz.reader.pro.OnlineConfig.SK);
                op.setOnlineEnabled(true);
            }
            final boolean onlineOn = op.onlineEnabled()
                    && com.zz.reader.pro.core.OnlineOcr.looksConfigured(op.onlineAk(), op.onlineSk());
            final String onlineAk = op.onlineAk();
            final String onlineSk = op.onlineSk();
            final boolean onlineAll = onlineOn && op.onlineAll() && !op.onlineQuotaOut()
                    && !forceLocal;
            final boolean onlinePrecise = op.onlinePrecise();
            final boolean onlineLoc = op.onlineWithLoc() || !onlinePrecise;
            // 水印账本按书存在识别缓存目录里；关掉开关就不传目录，等于不滤
            final java.io.File wmDir = op.watermarkFilter() ? b.ocrDir : null;
            ui.post(() -> announce(alreadyDone > 0
                    ? "识别继续，已完成 " + alreadyDone + " 页，共 " + total + " 页。"
                    : "开始识别，共 " + total + " 页。"));
            int done = alreadyDone;
            // 整本识别按页序从第一页开始推进，读到哪页等哪页，避免后文先认、前文长期排队
            int cursor = 1;
            boolean stopOnline = false;
            while (true) {
                // 用户在识别设置里关掉后台继续后，离开本书即停止识别，未完成页保持待识别
                if (ocrCancel || OCR_CANCEL.contains(ocrKey)) break;
                int p = -1;
                for (int i = cursor; i <= total; i++) {
                    Chapter c = b.pdfPages.get(i);
                    if (c != null && c.pendingOcr) {
                        p = i;
                        break;
                    }
                }
                if (p < 0) {
                    for (int i = 1; i < cursor && i <= total; i++) {
                        Chapter c = b.pdfPages.get(i);
                        if (c != null && c.pendingOcr) {
                            p = i;
                            break;
                        }
                    }
                }
                if (p < 0) break;
                cursor = p + 1;
                final Chapter ch = b.pdfPages.get(p);
                String text = "";
                if (onlineAll && !stopOnline) {
                    // 只有自己在设置里打开"整本都走在线"才会进这里，一页消耗一次
                    try {
                        android.graphics.Bitmap pg0 = o.renderPage(pdf, p - 1, 1600);
                        if (pg0 != null) {
                            if (op.onlineLocalLayout()) {
                                java.util.List<com.zz.reader.pro.core.OnlineOcr.Line> ls =
                                        com.zz.reader.pro.core.OnlineOcr.lines(pg0, onlineAk, onlineSk,
                                                onlinePrecise, true, wmDir, p);
                                text = o.assembleOnline(pg0, ls, wmDir, p);
                            } else {
                                text = com.zz.reader.pro.core.OnlineOcr.recognize(pg0, onlineAk, onlineSk, onlinePrecise, onlineLoc, wmDir, p);
                            }
                            pg0.recycle();
                            if (text != null && !text.trim().isEmpty()) op.bumpOnlineUsed();
                        }
                    } catch (Throwable e) {
                        text = "";
                        // 百度说本月次数用完，就锁到月底，这一页和后面全回落本地
                        if (com.zz.reader.pro.core.OnlineOcr.quotaOut) {
                            stopOnline = true;
                            op.setOnlineQuotaOut(true);
                            ui.post(() -> announce("本月在线识别次数已用完，本次改用本地识别"));
                        }
                    }
                }
                if (text == null || text.trim().isEmpty()) {
                    try {
                        text = o.recognizePage(pdf, p - 1, wmDir, p);
                    } catch (Throwable e) {
                        com.zz.reader.pro.core.OcrEngine.lastError =
                                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    }
                }
                if (text == null) text = "";
                done++;
                OCR_DONE = done;
                ui.post(this::updateOcrStatusButton);
                final int p0 = p;
                if (text.trim().isEmpty() || compactLen(text) < 12) {
                    // 整页图片页（海报、游戏截图、广告）：重排版里不能留一块空白，
                    // 把整页画出来当插图挂上，读到的是一张"第 N 页整页图片"
                    String imgPath = null;
                    try {
                        Bitmap page = o.renderPage(pdf, p0 - 1, 1400);
                        if (page != null) {
                            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                            page.compress(Bitmap.CompressFormat.JPEG, 85, bos);
                            page.recycle();
                            if (imageStore != null) {
                                imgPath = imageStore.save(bos.toByteArray(), b.mediaDir,
                                        "pdfpage:p" + p0);
                            }
                        }
                    } catch (Throwable ignore) {
                    }
                    final String ip = imgPath;
                    ch.pendingOcr = false;
                    if (b.ocrDir != null) {
                        // 认完就落盘标记：整页图片的记挂图，确实没字的记空页。
                        // 不落的后果是这些页每次打开都被当成"待认"，白跑一遍识别。
                        com.zz.reader.pro.core.CacheIO.write(
                                new java.io.File(b.ocrDir, "p" + p0 + ".txt"),
                                ip != null ? "[[PAGE_IMAGE]]"
                                        : com.zz.reader.pro.core.PdfBookParser.EMPTY_PAGE_MARK);
                    }
                    ui.post(() -> {
                        ch.items.clear();
                        if (ip != null) {
                            ch.addImage(ip, "第 " + p0 + " 页整页图片");
                        } else {
                            ch.addText("（第 " + p0 + " 页是整页图片，没能画出来）");
                        }
                        b.invalidateBlocks();
                        ocrDirty = true;
                    });
                    continue;
                }
                final String tx = text;
                final int dn = done;
                if (b.ocrDir != null) {
                    com.zz.reader.pro.core.CacheIO.write(
                            new java.io.File(b.ocrDir, "p" + p0 + ".txt"), tx);
                }
                ui.post(() -> {
                    if (p0 == 1 && weakTitle(b.title)) {
                        String line = firstLine(tx);
                        if (line != null) {
                            b.title = line;
                            new Prefs(this).setPdfTitle(b.pdfPath, line);
                            tvBookInfo.setText(bookInfoText());
                            if (barVisible && !book.title.isEmpty()) {
                                tvHeader.setText(book.title + (curChapterTitle().isEmpty() ? "" : "  ·  " + curChapterTitle()));
                            }
                        }
                    }
                    ch.items.clear();
                    ch.addText(tx);
                    ch.pendingOcr = false;
                    b.invalidateBlocks();
                    // 认完的正好是当前正在看的这一章，稍后刷新一次；其余页只标记，翻到时再重排
                    if (chapterIndexOfCurrentPage() == p0 - 1) {
                        if (!speaking) ui.postDelayed(this::refreshAfterOcrIfCurrent, 400);
                        else ocrDirty = true;
                    } else {
                        ocrDirty = true;
                    }
                });
            }
            final int finalDone = done;
            OCR_ACTIVE = false;
            OCR_DONE = OCR_TOTAL;
            ui.post(this::updateOcrStatusButton);
            synchronized (OCR_RUNNING) { OCR_RUNNING.remove(ocrKey); }
            OCR_CANCEL.remove(ocrKey);
            OcrService.stop(ReaderActivity.this);
            ui.post(() -> {
                if (!speaking) {
                    buildLayout(true);
                    ocrDirty = false;
                }
                findViewById(R.id.btnReOcr).setEnabled(true);
                announce("识别完成，共 " + finalDone + " 页");
                if (pendingTextExport) {
                    pendingTextExport = false;
                    ui.postDelayed(this::doExportWholeText, 800);
                }
            });
          } catch (Throwable e) {
            // 线程静默死亡会让 ocrStarted 一直是 true，页面永远停在排队提示，且再也不会重试
            final String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            com.zz.reader.pro.core.OcrEngine.lastError = msg;
            ui.post(() -> showNote("识别异常停止：" + msg));
          } finally {
            OCR_ACTIVE = false;
            ocrStarted = false;
            synchronized (OCR_RUNNING) { OCR_RUNNING.remove(ocrKey); }
            OCR_CANCEL.remove(ocrKey);
            OcrService.stop(ReaderActivity.this);
            ui.post(this::updateOcrStatusButton);
          }
        }, "reader-ocr");
        t.setPriority(Thread.MIN_PRIORITY);
        OCR_THREAD = t;
        t.start();
    }

    /** 连目录一起删：识别缓存里的 epub 子目录存的是导出结果，重认时必须一并作废 */
    private static void deleteTree(java.io.File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            java.io.File[] ls = f.listFiles();
            if (ls != null) for (java.io.File c : ls) deleteTree(c);
        }
        f.delete();
    }

    /** 工具栏那个“重认”：把整本 PDF 从头再识别一遍，重排一次，修掉上一次排版留下的截断 */
    private void reOcrBook() {
        if (book == null || book.pdfPath == null) {
            announce("仅 PDF 支持重新识别");
            return;
        }
        if (ocrStarted) {
            announce("识别进行中，请等待本次完成");
            return;
        }
        View b = findViewById(R.id.btnReOcr);
        b.setEnabled(false);
        for (int p = 1; p <= book.pdfPageCount; p++) {
            Chapter ch = book.pdfPages.get(p);
            if (ch == null) continue;
            ch.items.clear();
            ch.pendingOcr = true;
            ch.addText("（该页正在排队识别，完成后自动显示）");
        }
        // 重认是"重新来一遍"，旧结果先清掉，免得某页没认出来还被旧文本顶着
        try {
            if (book.ocrDir != null && book.ocrDir.isDirectory()) {
                java.io.File[] olds = book.ocrDir.listFiles();
                if (olds != null) for (java.io.File f : olds) deleteTree(f);
            }
        } catch (Throwable ignore) {
        }
        book.invalidateBlocks();
        book.needsOcr = true;
        ocrStarted = false;
        buildLayout(false);
        announce("将重新识别整本书，从第一页开始按顺序推进");
        startOcrWorker();
    }

    /** 整本本地重新识别前的确认：会清掉已有结果，明显慢于按页重识别 */
    private void confirmLocalWholeBook() {
        if (book == null || book.pdfPath == null) {
            announce("仅 PDF 支持重新识别");
            return;
        }
        int pages = book.pdfPageCount;
        new AlertDialog.Builder(this)
                .setTitle("整本本地重新识别")
                .setMessage("将逐页重新用本地识别处理全书共 " + pages
                        + " 页，从第一页开始按顺序识别，先前已识别结果会被清除。"
                        + "耗时较长，期间可继续阅读与操作。是否继续？")
                .setPositiveButton("开始识别", (d, w) -> {
                    forceLocalWhole = true;
                    reOcrBook();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 书名只有一个数字串、或干脆空着，就用第一页认出来的第一行顶上 */
    private boolean weakTitle(String t) {
        if (t == null || t.trim().isEmpty()) return true;
        String keep = t.trim().replaceAll("[0-9０-９\\s\\p{Punct}]", "");
        return keep.isEmpty();
    }

    private String firstLine(String tx) {
        if (tx == null) return null;
        for (String raw : tx.split("\n")) {
            String l = raw.trim();
            if (l.isEmpty()) continue;
            if (l.length() < 2) continue;
            // 页眉常见的纯页码、纯符号跳过
            String keep = l.replaceAll("[0-9０-９\\s\\p{Punct}]", "");
            if (keep.isEmpty()) continue;
            return l.length() > 60 ? l.substring(0, 60).trim() : l;
        }
        return null;
    }

    private String curChapterTitle() {
        try {
            return engine == null ? "" : engine.pages().get(pageIndex).chapterTitle;
        } catch (Throwable e) {
            return "";
        }
    }

    private String bookInfoText() {
        return book.title + (book.author.isEmpty() ? "" : " · " + book.author)
                + " · " + book.format + " · " + book.chapters.size() + " 章 · "
                + formatCount(book.totalChars()) + "字 · " + book.imageCount() + " 张图";
    }

    private static String formatCount(int n) {
        if (n >= 10000) return (n / 1000) / 10f + "万";
        return String.valueOf(n);
    }

    /** 重新分页，keepPara 表示按当前段落位置保持阅读位置 */
    private void buildLayout(boolean restore) {
        int rootW = readerRoot.getWidth();
        int rootH = readerRoot.getHeight();
        if (rootW <= 0 || rootH <= 0 || book == null) return;

        float density = getResources().getDisplayMetrics().density;
        int marginPx = Math.round(style.marginHorizontalDp * density);
        int contentW = rootW - marginPx * 2;
        int headerH = style.showHeader ? dp(28) : 0;
        int footerH = style.showFooter ? dp(28) : 0;
        // 正文容器自己有 6dp 上、10dp 下内边距，必须从可用高度里扣除，否则每页会溢出十几像素
        int contentH = rootH - headerH - footerH - dp(6) - dp(10) - dp(2);
        if (contentH < dp(80)) contentH = dp(80);

        int textPx = Math.round(style.textSizeSp * getResources().getDisplayMetrics().scaledDensity);
        final Typeface tf = typeface();

        final int keepPara = restore ? currentPara() : pendingPara;
        final int w = contentW;
        final int h = contentH;
        final int size = textPx;

        if (barVisible && new Prefs(this).layoutHint()) announce("正在排版文字");
        final long buildStartAt = System.currentTimeMillis();
        new Thread(() -> {
            final LayoutEngine e = new LayoutEngine(book, style, w, h, size, density, tf);
            // 打开书先只排开头几页，界面立刻有字可读；整本剩下的交给后台接着排
            e.computePrefix(FAST_PAGES, keepPara);
            ui.post(() -> applyFirstLayout(e, keepPara, buildStartAt));
            if (!e.fullyCut()) {
                e.computeRest();
                // 整本排完后重新分页：页码总数、进度、目录全部生效；正在朗读时不打断
                ui.post(() -> {
                    if (engine != e || isFinishing()) return;
                    if (!speaking) {
                        pageIndex = e.pageOfPara(currentPara());
                        clamp();
                        renderPage(true);
                    }
                });
            }
        }).start();
    }

    /** 秒开时先排出来供立即显示的页数 */
    private static final int FAST_PAGES = 8;

    private void applyFirstLayout(LayoutEngine e, final int keepPara, long buildStartAt) {
        engine = e;
        if (book.blocks().isEmpty()) {
            Toast.makeText(this, "这本书没有可显示的内容", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        boolean navDuringBuild = userNavAt > buildStartAt;
        boolean anchored = navDuringBuild || OCR_ACTIVE || fillAnchor;
        fillAnchor = false;
        int targetPara = keepPara;
        if (navAnchorChapter >= 0 && anchored) {
            // 识别期或重建期间用户翻过页：按“章”回位（PDF 章号等于页号，不随识别变化），
            // 不能拿段落号回位——未识别页只有一行占位，段落号含义完全变了，会把位置拽走。
            int fp = firstParaOfChapter(navAnchorChapter);
            if (fp >= 0) targetPara = fp;
        } else if (OCR_ACTIVE && keepPara > 0 && OCR_DONE > 0
                && book.chapterOfBlock(Math.min(keepPara, book.blocks().size() - 1)) > OCR_DONE - 1) {
            // 首次打开时目标页还没认到：停在已识别的最后一页，避免一打开就卡在“正在识别”
            int fp = firstParaOfChapter(OCR_DONE - 1);
            if (fp >= 0) targetPara = fp;
        }
        pageIndex = targetPara <= 0 ? 0 : e.pageOfPara(targetPara);
        clamp();
        navAnchorChapter = chapterIndexOfPage(pageIndex);
        renderPage(true);
        if (book != null && book.pdfPath != null && !countsAnnounced) {
            countsAnnounced = true;
            int totalPages = book.pdfPageCount;
            if (book.pdfFillFrom > 0) {
                announce("共 " + totalPages + " 页，开头已可阅读，其余正在后台读取");
            } else {
                int donePages = Math.max(0, totalPages - pendingPageCount());
                announce("共 " + totalPages + " 页，已识别 " + donePages + " 页");
            }
        }
        hideSplash();
        startOcrWorker();
        startFillWorker();
        loadSelection();
        if (selStartPara >= 0 && !selAnnounced) {
            selAnnounced = true;
            announce("存在未完成的选区起点，第 " + (selStartPage + 1)
                    + " 页，可到目标段落选择终点");
        }
        if (style.autoSpeak) hideBarQuietly();
        if (style.autoSpeak && tts.isReady() && !speaking) startSpeak(0, true);
    }

    private void onStyleChanged() {
        prefs.save(style);
        SysCompat.run("改设置-识别开关",
                () -> com.zz.reader.pro.core.OcrEngine.skipFigureText = style.skipImgText);
        applyTheme();
        buildLayout(true);
    }

    private Typeface typeface() {
        if (style.fontFamily == PageStyle.FONT_SERIF) return Typeface.SERIF;
        if (style.fontFamily == PageStyle.FONT_MONO) return Typeface.MONOSPACE;
        return Typeface.SANS_SERIF;
    }

    private int currentPara() {
        if (engine == null || engine.pages().isEmpty()) return pendingPara;
        LayoutEngine.Page p = engine.pages().get(Math.max(0, Math.min(pageIndex, engine.pages().size() - 1)));
        return p.startPara;
    }

    private void clamp() {
        if (engine == null) return;
        int total = engine.pages().size();
        if (pageIndex < 0) pageIndex = 0;
        if (pageIndex >= total) pageIndex = total - 1;
    }

    private void showError(String message) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("这本书读不出来")
                .setMessage((message == null ? "未知原因" : message)
                        + "\n\n如 TXT 出现乱码，可更换文字编码后重新打开。"
                        + "\n若提示没有权限，说明该文件的访问许可已过期，回书库重新选择该文件即可恢复。")
                .setPositiveButton("换编码重试", (d, w) -> {
                    String[] choices = Prefs.ENCODINGS;
                    new AlertDialog.Builder(this)
                            .setTitle("选择文字编码")
                            .setItems(choices, (d2, which) -> {
                                prefs.setEncodingChoice(choices[which]);
                                loadBook();
                            })
                            .show();
                })
                .setNegativeButton("返回", (d, w) -> finish())
                .setCancelable(false)
                .show();
    }

    // ---------------------------------------------------------------- 渲染

    /** 按段落范围把正文加进 contentArea，供分页渲染和连续流渲染共用 */
    private void renderRange(int fromPara, int toPara, int textPxExact, Typeface tf,
                             StringBuilder outText) {
        renderRange(fromPara, toPara, textPxExact, tf, outText, false);
    }

    private void renderRange(int fromPara, int toPara, int textPxExact, Typeface tf,
                             StringBuilder outText, boolean lastPage) {
        if (engine == null) return;
        if (fromPara < 0) fromPara = 0;
        if (toPara > engine.paraCount() - 1) toPara = engine.paraCount() - 1;
        final java.util.Map<Integer, NotesStore.Item> noteMap = new java.util.HashMap<>();
        final java.util.List<NotesStore.Item> rangeList = new java.util.ArrayList<>();
        if (notesStore != null && book != null && sourceUri != null) {
            for (NotesStore.Item it : notesStore.list(sourceUri.toString())) {
                if (it.isRange()) rangeList.add(it);
                else noteMap.put(it.para, it);
            }
        }
        int lastTextIdx = -1;
        for (int i = toPara; i >= fromPara; i--) {
            Book.Block bb = engine.para(i);
            if (bb != null && !bb.isImage() && bb.text != null && !bb.text.trim().isEmpty()) {
                lastTextIdx = i;
                break;
            }
        }
        for (int i = fromPara; i <= toPara; i++) {
            Book.Block b = engine.para(i);
            if (b == null) continue;
            if (b.isImage()) {
                addImageBlock(b, i);
                continue;
            }
            if (b.text == null || b.text.trim().isEmpty()) continue;
            boolean title = LayoutEngine.isTitle(b.text);
            TextView tv = new TextView(this);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, title ? textPxExact * 1.12f : textPxExact);
            tv.setTypeface(tf);
            tv.getPaint().setFakeBoldText(title || style.bold);
            if (Build.VERSION.SDK_INT >= 23) {
                tv.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
                tv.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
            }
            tv.setLineSpacing(0f, style.lineMult);
            tv.setTextColor(style.fgColor());
            tv.setText(LayoutEngine.buildPara(b.text, title, Math.round(style.indentChars * textPxExact)));
            if (title) tv.setGravity(android.view.Gravity.CENTER);
            if (Build.VERSION.SDK_INT >= 26 && style.justify && !title) {
                tv.setJustificationMode(android.text.Layout.JUSTIFICATION_MODE_INTER_WORD);
            }
            int spacingTop = dp(style.paraSpacingDp) + (title ? dp(style.paraSpacingDp / 2) : 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = spacingTop;
            tv.setLayoutParams(lp);
            tv.setFocusable(true);
            tv.setFocusableInTouchMode(true);
            tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            tv.setAccessibilityDelegate(scrollOnlyDelegate());
            final int para = i;
            NotesStore.Item nt = noteMap.get(i);
            boolean marked = nt != null && nt.mark;
            boolean inRange = false;
            for (NotesStore.Item rg : rangeList) {
                if (i >= rg.para && i <= rg.endPara) {
                    inRange = true;
                    break;
                }
            }
            if (marked) {
                // 标记过的段落给一层淡底，颜色取半透明，浅色与深色主题下都能分出层次
                tv.setBackgroundColor(0x33FFC107);
            } else if (inRange) {
                // 选区覆盖到的段落另用一层淡蓝底，与单段标记区分
                tv.setBackgroundColor(0x2A2196F3);
            }
            java.util.List<A11y.Act> acts = new java.util.ArrayList<>();
            acts.add(A11y.act(A11y.SPEAK, speaking ? "暂停朗读" : "朗读", this::toggleSpeak));
            acts.add(A11y.act(A11y.MARK_PARA, marked ? "取消标记此段" : "标记此段",
                    () -> toggleMark(para)));
            acts.add(A11y.act(A11y.NOTE_PARA, nt != null && nt.note != null && !nt.note.isEmpty()
                    ? "编辑此段笔记" : "为此段添加笔记", () -> addNoteDialog(para)));
            acts.add(A11y.act(A11y.SEL_START, "设为此段选择起点",
                    () -> pickSentence(para, true)));
            acts.add(A11y.act(A11y.SEL_END, "设为此段选择终点",
                    () -> pickSentence(para, false)));
            acts.add(A11y.act(A11y.SEL_CLEAR, "取消已记录的起点", this::clearSelection));
            acts.add(A11y.act(A11y.ADD_BOOKMARK, "加书签", this::addBookmarkAtCurrent));
            acts.add(A11y.act(A11y.PREV_PAGE, "上一页", this::prevPage));
            acts.add(A11y.act(A11y.NEXT_PAGE, "下一页", this::nextPage));
            final boolean isLastText = (i == lastTextIdx);
            final boolean last = lastPage;
            final int paraIdx = i;
            final String paraText = b.text;
            // 分页模式：落到本页最后一段念完就翻页；连续流模式：快读到已加载内容的末尾时提前续加载
            A11y.attachPageEnd(tv, scrollOnlyDelegate(),
                    () -> onParaFocused(tv, paraIdx, isLastText, last, paraText),
                    acts.toArray(new A11y.Act[0]));
            tv.setOnLongClickListener(v -> {
                showParaMenu(para);
                return true;
            });
            contentArea.addView(tv);
            if (outText != null) outText.append(b.text).append('\n');
        }
    }

    private static final String ZERO_WIDTH = "\u200b";

    private boolean sentinelBusy = false;
    private int lastFocusedPara = -1;
    private Runnable pendingFlip = null;
    private long lastAutoFlipAt = 0;
    private long lastFlowAutoScrollAt = 0;
    private Runnable pendingFlowScroll = null;
    private boolean suppressFocusOnce = false;

    /** 读屏焦点进入某段：落在本页最后一段时，按这段字数估一个朗读时长，念完再翻页 */
    private void onParaFocused(View host, int paraIdx, boolean isLastText, boolean lastPage, String text) {
        if (flowActive()) {
            // 连续滚动：焦点念到屏幕底部那一段时，往下滚一屏，并把读屏焦点移到新一屏首段。
            // 只滚屏不挪焦点，读屏会把焦点拉回原处，看上去就是没翻页。
            if (engine == null || flowEndPage < 0 || host == null) return;
            int vh = scroll.getHeight();
            if (vh <= 0) return;
            int sy = scroll.getScrollY();
            int bottomOnScreen = host.getBottom() - sy;
            if (bottomOnScreen < vh - dp(96)) return;
            // 屏幕里还有没念到的段落就不滚，避免一段一句连滚好几次，一滚就是好几页
            int hostIdx = contentArea.indexOfChild(host);
            for (int i = hostIdx + 1; i < contentArea.getChildCount(); i++) {
                View v = contentArea.getChildAt(i);
                if (v == null || v.getVisibility() != View.VISIBLE) continue;
                if (v.getTop() - sy < vh - dp(24)) return;
                break;
            }
            long now = System.currentTimeMillis();
            if (now - lastFlowAutoScrollAt < 1400) return;
            lastFlowAutoScrollAt = now;
            int tailPara = engine.pages().get(flowEndPage).endPara;
            if (paraIdx >= tailPara - 1 && flowEndPage < engine.pages().size() - 1 && !flowAppending) {
                flowAppending = true;
                appendFlowBatch();
                flowAppending = false;
            }
            // 只把当前这段顶到屏幕最上方，后面的内容跟着升上来；焦点一个都不动。
            // 前面几版都去改焦点，读屏的朗读被抢，才会读到几个字就跳。
            if (pendingFlowScroll != null) {
                ui.removeCallbacks(pendingFlowScroll);
                pendingFlowScroll = null;
            }
            final View h = host;
            pendingFlowScroll = () -> {
                pendingFlowScroll = null;
                if (!flowActive() || h.getParent() == null) return;
                int top = Math.max(0, h.getTop());
                scroll.scrollTo(0, top);
            };
            ui.postDelayed(pendingFlowScroll, 120);
            return;
        }
        lastFocusedPara = paraIdx;
        if (pendingFlip != null) {
            ui.removeCallbacks(pendingFlip);
            pendingFlip = null;
        }
        // 占位页整页只有一行提示，焦点一落上去就等于“到了页末”，
        // 以前会立刻自动翻页，一页接一页把书滚到后面，还会抵消用户往回想翻的操作。
        if (pagePending(pageIndex)) return;
        if (lastPage || !isLastText) return;
        if (style == null || !style.autoTurnOnFocus) return;
        int len = text == null ? 0 : text.trim().length();
        long est = Math.max(900L, Math.min(5000L, (long) len * 170L));
        final int idx = paraIdx;
        pendingFlip = () -> {
            pendingFlip = null;
            if (lastFocusedPara != idx) return;
            onReachPageEnd(false);
        };
        ui.postDelayed(pendingFlip, est);
    }

    private void onReachPageEnd(boolean lastPage) {
        if (pendingFlip != null) {
            ui.removeCallbacks(pendingFlip);
            pendingFlip = null;
        }
        if (sentinelBusy || lastPage || engine == null) return;
        if (!style.autoTurnOnFocus) return;
        // 只在“当前这一页还没识别完”时拦：这一页整页只有一行提示，焦点一落上去
        // 就等同页末，会一页接一页往后滚。已识别的页照旧自动翻，
        // 不要因为下一页还在识别就把正常翻页拦掉——翻到未识别页时那边自己会停。
        if (pagePending(pageIndex)) return;
        long now = System.currentTimeMillis();
        // 一次自动翻页至少间隔 900 毫秒：旧页面的焦点事件会在翻页后继续报上来，
        // 不设间隔就会连着触发几次，一翻好几页。
        if (now - lastAutoFlipAt < 900) return;
        lastAutoFlipAt = now;
        final int fromPage = pageIndex;
        sentinelBusy = true;
        ui.postDelayed(() -> {
            sentinelBusy = false;
            if (isFinishing() || engine == null) return;
            if (pageIndex >= engine.pages().size() - 1) return;
            // 延时期间用户手动翻过页，就不再按旧的那次自动翻页执行
            if (pageIndex != fromPage) return;
            pageIndex = fromPage + 1;
            renderPage(true);
            focusA11yFirstOnPage();
        }, 320);
    }

    /** 朗读期间把正文设为读屏不朗读：换页时焦点所在的旧段落被移除，
     *  读屏会自动落到新页第一段并念一遍，与语音引擎重复；同一语音库时还会互相打断。
     *  朗读结束即恢复。 */
    private void setReaderA11yMuted(boolean muted) {
        try {
            if (contentArea == null) return;
            contentArea.setImportantForAccessibility(muted
                    ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    : View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        } catch (Throwable ignore) {
        }
    }

    /** 把无障碍焦点直接交给当前页第一段，读屏就能接着往下念 */
    private void focusA11yFirstOnPage() {
        if (suppressFocusOnce || speaking) {
            suppressFocusOnce = false;
            return;
        }
        if (contentArea == null || contentArea.getChildCount() == 0) return;
        final View first = contentArea.getChildAt(0);
        Runnable give = () -> {
            if (first.getParent() == null) return;
            first.requestFocus();
            if (Build.VERSION.SDK_INT >= 21) {
                first.performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
            }
        };
        give.run();
        // 新页刚开始布局时焦点请求可能被丢掉，稍后再补两次
        ui.postDelayed(give, 260);
        ui.postDelayed(give, 760);
    }

    private void renderPage(boolean silent) {
        if (engine == null || book == null) return;
        // 朗读中换页：旧段落被移除时读屏会把焦点落到新页第一段再念一遍，
        // 只在这一瞬间把正文设为读屏不朗读，重建完成后立刻恢复；
        // 不能整个朗读期间都屏蔽，否则读屏不会再触发页末事件，自动翻页就失效了。
        final boolean muteForTts = speaking && !flowActive();
        if (muteForTts) setReaderA11yMuted(true);
        lastFocusedPara = -1;
        navPara = -1;
        if (pendingFlip != null) {
            ui.removeCallbacks(pendingFlip);
            pendingFlip = null;
        }
        clamp();
        if (flowActive()) {
            renderFlow(pageIndex, silent);
            return;
        }
        LayoutEngine.Page page = engine.pages().get(pageIndex);
        int marginPx = Math.round(style.marginHorizontalDp * getResources().getDisplayMetrics().density);
        contentArea.setPadding(marginPx, dp(6), marginPx, dp(10));

        contentArea.removeAllViews();
        int textPxSize = style.textSizeSp;
        // 渲染字号必须和分页测量用同一个像素值，否则某些机型会出现"测量能放下、显示却被切行"
        int textPxExact = Math.round(textPxSize * getResources().getDisplayMetrics().scaledDensity);
        Typeface tf = typeface();

        StringBuilder pageText = new StringBuilder();
        renderRange(page.startPara, Math.min(page.endPara, engine.paraCount() - 1),
                textPxExact, tf, pageText, pageIndex >= engine.pages().size() - 1);

        // 页眉、页脚
        String chapter = page.chapterTitle == null ? "" : page.chapterTitle;
        if (style.showHeader) {
            tvHeader.setText(book.title + (chapter.isEmpty() ? "" : "  ·  " + chapter));
        }
        int percent = engine.percentOfPage(pageIndex);
        int minutes = engine.minutesLeft(pageIndex, percent);
        if (style.showFooter) {
            String left = minutes > 0 ? "还剩约 " + minutes + " 分钟" : "快读完了";
            tvFooter.setText("第 " + (pageIndex + 1) + " / " + engine.pages().size()
                    + " 页   " + percent + "%   " + left);
        }
        applyChrome();

        // 逐句念的句间停顿很明显，把相邻短句拼成一段再交给语音引擎，听感会快不少
        // 按标点原样切句，句界与标点一致，单句导航才不会读到半句或连读两句
        sentences = TextUtil.splitSentences(pageText.toString());
        scroll.scrollTo(0, 0);
        seekProgress.setProgress((int) (1000L * pageIndex / Math.max(1, engine.pages().size() - 1)));
        updateSpeakButton();
        if (!silent) {
            int n = notesStore == null || sourceUri == null ? 0 : notesStore.countOnPage(sourceUri.toString(), pageIndex);
            if (n > 0) announce("本页有 " + n + " 条笔记");
        }
        animateIn();
        if (!speaking) focusFirstOnPage();
        savePosition();
        if (muteForTts) ui.postDelayed(() -> setReaderA11yMuted(false), 700);

        if (speaking && continuous) {
            // 朗读中翻页后，从新页继续（由 onSpeakFinished 触发，这里不打断）
        }
    }

    // ---------------------------------------------------------------- 连续流

    private boolean flowActive() {
        return style != null && style.continuousScroll && engine != null && !engine.pages().isEmpty();
    }

    /** 连续流：从 anchorPage 起渲染一批页的正文，后面靠滚动追加，不整页替换 */
    private void renderFlow(int anchorPage, boolean silent) {
        int totalPages = engine.pages().size();
        if (anchorPage < 0) anchorPage = 0;
        if (anchorPage >= totalPages) anchorPage = totalPages - 1;
        pageIndex = anchorPage;
        flowStartPage = anchorPage;
        flowEndPage = Math.min(totalPages - 1, anchorPage + FLOW_BATCH_PAGES - 1);
        buildFlowContent();
        scroll.scrollTo(0, 0);
        updateFlowFooter();
        updateSpeakButton();
        seekProgress.setProgress((int) (1000L * pageIndex / Math.max(1, totalPages - 1)));
        if (!speaking) focusFirstOnPage();
        savePosition();

    }

    private void buildFlowContent() {
        int marginPx = Math.round(style.marginHorizontalDp * getResources().getDisplayMetrics().density);
        contentArea.setTranslationX(0);
        contentArea.setPadding(marginPx, dp(6), marginPx, dp(10));
        contentArea.removeAllViews();
        flowPageChildIndex.clear();
        flowPageY.clear();
        flowPageSentenceStart.clear();
        List<String> all = new ArrayList<>();
        int textPxExact = Math.round(style.textSizeSp * getResources().getDisplayMetrics().scaledDensity);
        Typeface tf = typeface();
        for (int p = flowStartPage; p <= flowEndPage; p++) {
            flowPageChildIndex.add(contentArea.getChildCount());
            flowPageSentenceStart.add(all.size());
            StringBuilder sb = new StringBuilder();
            LayoutEngine.Page pg = engine.pages().get(p);
            renderRange(pg.startPara, Math.min(pg.endPara, engine.paraCount() - 1),
                    textPxExact, tf, sb);
            all.addAll(TextUtil.splitSentences(sb.toString()));
        }
        sentences = all;
        contentArea.post(this::collectFlowGeometry);
    }

    private void appendFlowBatch() {
        if (engine == null || flowStartPage < 0) return;
        int totalPages = engine.pages().size();
        if (flowEndPage >= totalPages - 1) return;
        trimFlowIfNeeded();
        int from = flowEndPage + 1;
        int to = Math.min(totalPages - 1, from + FLOW_BATCH_PAGES - 1);
        int textPxExact = Math.round(style.textSizeSp * getResources().getDisplayMetrics().scaledDensity);
        Typeface tf = typeface();
        List<String> all = new ArrayList<>(sentences);
        for (int p = from; p <= to; p++) {
            flowPageChildIndex.add(contentArea.getChildCount());
            flowPageSentenceStart.add(all.size());
            StringBuilder sb = new StringBuilder();
            LayoutEngine.Page pg = engine.pages().get(p);
            renderRange(pg.startPara, Math.min(pg.endPara, engine.paraCount() - 1),
                    textPxExact, tf, sb);
            all.addAll(TextUtil.splitSentences(sb.toString()));
        }
        sentences = all;
        flowEndPage = to;
        contentArea.post(this::collectFlowGeometry);
    }

    /** 渲染的页数太多时，把最前面一批（已经读过去的）移掉，并保持当前位置不跳 */
    private void trimFlowIfNeeded() {
        if (flowPageChildIndex.size() < FLOW_MAX_PAGES) return;
        int removeChildren = Math.min(flowPageChildIndex.get(FLOW_BATCH_PAGES), contentArea.getChildCount());
        if (removeChildren <= 0) return;
        View firstKept = contentArea.getChildAt(removeChildren);
        int removedHeight = firstKept == null ? 0 : firstKept.getTop();
        int sy = scroll.getScrollY();
        contentArea.removeViews(0, removeChildren);
        flowPageChildIndex.subList(0, Math.min(FLOW_BATCH_PAGES, flowPageChildIndex.size())).clear();
        for (int i = 0; i < flowPageChildIndex.size(); i++) {
            flowPageChildIndex.set(i, Math.max(0, flowPageChildIndex.get(i) - removeChildren));
        }
        if (!flowPageY.isEmpty()) {
            flowPageY.subList(0, Math.min(FLOW_BATCH_PAGES, flowPageY.size())).clear();
        }
        if (!flowPageSentenceStart.isEmpty()) {
            flowPageSentenceStart.subList(0, Math.min(FLOW_BATCH_PAGES, flowPageSentenceStart.size())).clear();
        }
        // 句子表跟着前面那批一起删掉，索引整体前移
        int removedSentences = FLOW_BATCH_PAGES < flowPageSentenceStart.size() ? flowPageSentenceStart.get(0) : 0;
        if (removedSentences > 0 && removedSentences <= sentences.size()) {
            sentences = new ArrayList<>(sentences.subList(removedSentences, sentences.size()));
            for (int i = 0; i < flowPageSentenceStart.size(); i++) {
                flowPageSentenceStart.set(i, Math.max(0, flowPageSentenceStart.get(i) - removedSentences));
            }
        }
        flowStartPage += FLOW_BATCH_PAGES;
        scroll.scrollTo(0, Math.max(0, sy - removedHeight));
        contentArea.post(this::collectFlowGeometry);
    }

    private void collectFlowGeometry() {
        flowPageY.clear();
        for (int idx : flowPageChildIndex) {
            View v = (idx >= 0 && idx < contentArea.getChildCount()) ? contentArea.getChildAt(idx) : null;
            flowPageY.add(v == null ? 0 : v.getTop());
        }
        syncPageFromScroll();
    }

    private void onFlowScrolled() {
        if (!flowActive() || flowStartPage < 0) return;
        syncPageFromScroll();
        if (flowAppending) return;
        int sy = scroll.getScrollY();
        int vh = scroll.getHeight();
        int ch = contentArea.getHeight();
        if (sy + vh + dp(320) >= ch && flowEndPage < engine.pages().size() - 1) {
            flowAppending = true;
            appendFlowBatch();
            flowAppending = false;
        }
    }

    private void syncPageFromScroll() {
        if (!flowActive() || engine == null || flowPageY.isEmpty()) return;
        int sy = scroll.getScrollY() + dp(12);
        int idx = 0;
        for (int i = 0; i < flowPageY.size(); i++) {
            if (flowPageY.get(i) <= sy) idx = i;
        }
        int newPage = Math.min(engine.pages().size() - 1, flowStartPage + idx);
        if (newPage != pageIndex) {
            pageIndex = newPage;
            if (barVisible) {
                updateFlowFooter();
                seekProgress.setProgress((int) (1000L * pageIndex
                        / Math.max(1, engine.pages().size() - 1)));
            }
            savePosition();
        }
    }

    private void updateFlowFooter() {
        if (engine == null) return;
        int total = engine.pages().size();
        LayoutEngine.Page pg = engine.pages().get(Math.max(0, Math.min(pageIndex, total - 1)));
        String chapter = pg.chapterTitle == null ? "" : pg.chapterTitle;
        if (style.showHeader) {
            tvHeader.setText(book.title + (chapter.isEmpty() ? "" : "  ·  " + chapter));
        }
        int percent = engine.percentOfPage(pageIndex);
        int minutes = engine.minutesLeft(pageIndex, percent);
        if (style.showFooter) {
            String left = minutes > 0 ? "还剩约 " + minutes + " 分钟" : "快读完了";
            tvFooter.setText("第 " + (pageIndex + 1) + " / " + total + " 页   " + percent + "%   " + left);
        }
        applyChrome();
    }

    /**
     * 自动翻屏：不走系统滚动动作（一次滚多少由读屏自己决定，会跳过内容），
     * 改为把“正在念的这一段的下一段”顶到屏幕上方，再把焦点交给它，顺序衔接。
     */
    private void autoScrollFlowByA11y(View host) {
        if (engine == null || host == null) return;
        int hostIdx = contentArea.indexOfChild(host);
        if (hostIdx < 0) return;
        int nextIdx = -1;
        for (int i = hostIdx + 1; i < contentArea.getChildCount(); i++) {
            View v = contentArea.getChildAt(i);
            if (v != null && v.getVisibility() == View.VISIBLE) { nextIdx = i; break; }
        }
        if (nextIdx < 0) {
            if (flowEndPage < engine.pages().size() - 1) {
                appendFlowBatch();
                ui.postDelayed(() -> autoScrollFlowByA11y(host), 200);
            }
            return;
        }
        final View next = contentArea.getChildAt(nextIdx);
        scroll.scrollTo(0, Math.max(0, next.getTop() - dp(24)));
        ui.postDelayed(() -> {
            if (!flowActive() || next.getParent() == null) return;
            next.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
        }, 260);
    }

    /** 滚屏后把读屏焦点送到新一屏的第一段，连续朗读才会接着往下走 */
    private void scrollNextA11yFocus() {
        ui.postDelayed(() -> {
            if (!flowActive()) return;
            int sy = scroll.getScrollY();
            // 只取屏幕上方刚露出的那一段，交给读屏接着念，不往后跳
            for (int i = 0; i < contentArea.getChildCount(); i++) {
                View v = contentArea.getChildAt(i);
                if (v == null || v.getVisibility() != View.VISIBLE) continue;
                if (v.getBottom() < sy + dp(24)) continue;
                v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
                break;
            }
        }, 320);
    }

    /** 连续流里"翻一页"就是滚一屏；滚到底就接着追加下一批 */
    private void flowScrollScreen(boolean forward) {
        if (!flowActive()) return;
        int vh = scroll.getHeight();
        int step = Math.max(dp(200), vh - dp(48));
        int target = scroll.getScrollY() + (forward ? step : -step);
        if (forward && target >= Math.max(0, contentArea.getHeight() - vh)
                && flowEndPage < engine.pages().size() - 1) {
            appendFlowBatch();
            final int want = target;
            contentArea.post(() -> {
                int max2 = Math.max(0, contentArea.getHeight() - scroll.getHeight());
                scroll.scrollTo(0, Math.min(want, max2));
            });
            return;
        }
        int max = Math.max(0, contentArea.getHeight() - vh);
        if (max <= 0) {
            // 内容还没铺满一屏：先追加下一批再滚，否则 scrollTo 等于没动
            if (flowEndPage < engine.pages().size() - 1) {
                appendFlowBatch();
                contentArea.post(() -> {
                    int vh2 = scroll.getHeight();
                    int max2 = Math.max(0, contentArea.getHeight() - vh2);
                    int target2 = scroll.getScrollY() + (forward ? Math.max(dp(200), vh2 - dp(48)) : -Math.max(dp(200), vh2 - dp(48)));
                    scroll.scrollTo(0, Math.max(0, Math.min(target2, max2)));
                });
            }
            return;
        }
        scroll.scrollTo(0, Math.max(0, Math.min(target, max)));
    }

    private int currentPageSentenceStart() {
        if (!flowActive() || flowPageSentenceStart.isEmpty()) return 0;
        int idx = pageIndex - flowStartPage;
        if (idx <= 0) return 0;
        if (idx >= flowPageSentenceStart.size()) idx = flowPageSentenceStart.size() - 1;
        return Math.max(0, flowPageSentenceStart.get(idx));
    }

    private List<String> mergeSentences(List<String> in) {
        List<String> out = new ArrayList<>();
        if (in == null) return out;
        StringBuilder sb = new StringBuilder();
        for (String t : in) {
            if (t == null || t.trim().isEmpty()) continue;
            String v = t.trim();
            if (sb.length() > 0 && sb.length() + v.length() > 90) {
                out.add(sb.toString());
                sb.setLength(0);
            }
            sb.append(v);
        }
        if (sb.length() > 0) out.add(sb.toString());
        return out;
    }

    private void addImageBlock(Book.Block b, int paraIndex) {
        int areaW = contentArea.getWidth();
        if (areaW <= 0) {
            areaW = readerRoot.getWidth()
                    - 2 * Math.round(style.marginHorizontalDp * getResources().getDisplayMetrics().density);
        }
        if (areaW <= 0) areaW = dp(320);
        Bitmap bmp = imageStore == null ? null : imageStore.load(b.imagePath, areaW, dp(420));
        if (bmp == null) {
            TextView tv = new TextView(this);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                    Math.round(style.textSizeSp * getResources().getDisplayMetrics().scaledDensity * 0.8f));
            tv.setTextColor(style.dimColor());
            tv.setText(b.imageAlt != null && !b.imageAlt.isEmpty() ? "（插图：" + b.imageAlt + "）" : "（插图无法显示）");
            tv.setFocusable(true);
            tv.setContentDescription(b.imageAlt == null ? "插图无法显示" : "插图，" + b.imageAlt);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(style.paraSpacingDp);
            tv.setLayoutParams(lp);
            contentArea.addView(tv);
            return;
        }
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int h = Math.max(dp(60), engine.heightOf(paraIndex) - dp(style.paraSpacingDp));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, h);
        lp.topMargin = dp(style.paraSpacingDp);
        iv.setLayoutParams(lp);
        iv.setFocusable(true);
        iv.setContentDescription(b.imageAlt != null && !b.imageAlt.trim().isEmpty()
                ? "插图，" + b.imageAlt : "插图");
        contentArea.addView(iv);
    }

    /** 翻页后把读屏焦点交给新页的第一段，连续朗读才能顺着往下走 */
    private void focusFirstOnPage() {
        if (suppressFocusOnce) {
            suppressFocusOnce = false;
            return;
        }
        if (contentArea == null || contentArea.getChildCount() == 0) return;
        View first = contentArea.getChildAt(0);
        if (first.requestFocus()) {
            first.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
        if (scroll != null) {
            scroll.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SCROLLED);
        }
    }

    private void animateIn() {
        if (style.pageAnim == 0) {
            contentArea.clearAnimation();
            return;
        }
        AlphaAnimation a = new AlphaAnimation(0.35f, 1f);
        a.setDuration(160);
        contentArea.startAnimation(a);
    }

    private String lastAnnouncedChapter = null;

    /** 翻页只报"换到哪一章"，不报页码；朗读进行中一律不出声，免得打断 */
    private void announceChapterIfChanged(String chapter) {
        if (speaking || splashVisible) return;
        String c = chapter == null ? "" : chapter.trim();
        if (c.equals(lastAnnouncedChapter == null ? "" : lastAnnouncedChapter)) return;
        lastAnnouncedChapter = c;
        if (!c.isEmpty()) announce("当前章节：" + c);
    }

    /** 「重新识别」：仅识别当前这一页，本地还是在线这一次自己选，选完不记，下次默认回到本地 */
    private void askReOcr() {
        final Book bk = book;
        if (bk == null || bk.pdfPath == null) {
            announce("仅 PDF 支持重新识别");
            return;
        }
        final int p = currentPdfPage();
        if (p <= 0) {
            announce("未定位到对应页码，请先翻页后重试");
            return;
        }
        try {
            android.widget.LinearLayout box = new android.widget.LinearLayout(this);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = (int) (12 * getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad, pad, pad);
            android.widget.Button b1 = new android.widget.Button(this);
            b1.setText("本地重新识别第 " + p + " 页");
            b1.setOnClickListener(v -> { dismissDialog(); reOcrPage(p, false); });
            android.widget.Button b2 = new android.widget.Button(this);
            b2.setText("本页云端高精度（按页扣额度）");
            b2.setOnClickListener(v -> { dismissDialog(); reOcrPage(p, true); });
            android.widget.Button b3 = new android.widget.Button(this);
            b3.setText("整本云端精解析（按页扣额度）");
            b3.setOnClickListener(v -> { dismissDialog(); confirmCloudDoc(); });
            android.widget.Button b4 = new android.widget.Button(this);
            b4.setText("取消");
            b4.setOnClickListener(v -> dismissDialog());
            android.widget.Button b0 = new android.widget.Button(this);
            b0.setText("整本本地重新识别（逐页，耗时较长）");
            b0.setOnClickListener(v -> { dismissDialog(); confirmLocalWholeBook(); });
            box.addView(b0);
            box.addView(b1);
            box.addView(b2);
            box.addView(b3);
            box.addView(b4);
            ocrDialog = new AlertDialog.Builder(this)
                    .setTitle("重新识别")
                    .setView(box)
                    .create();
            ocrDialog.show();
        } catch (Throwable e) {
            announce("打开失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private AlertDialog ocrDialog;

    private void dismissDialog() {
        if (ocrDialog != null) {
            try { ocrDialog.dismiss(); } catch (Throwable ignore) {}
            ocrDialog = null;
        }
    }

    /** 整本云端精解析：先讲清楚页数和额度，再动手 */
    private void confirmCloudDoc() {
        final Book bk = book;
        if (bk == null || bk.pdfPath == null) {
            announce("云端解析仅支持 PDF");
            return;
        }
        final Prefs q = new Prefs(this);
        if (!com.zz.reader.pro.core.OnlineOcr.looksConfigured(q.onlineAk(), q.onlineSk())) {
            announce("未填写在线识别 Key，请先在识别设置中填写");
            return;
        }
        final int pages = bk.pdfPageCount;
        String msg = "共 " + pages + " 页，整本提交百度文档解析，按页扣减额度。中途退出后再次进入可继续处理，已完成部分不重复计费。";
        try {
            new AlertDialog.Builder(this)
                    .setTitle("整本云端精解析")
                    .setMessage(msg)
                    .setPositiveButton("开始", (d, w) -> startCloudDoc())
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable e) {
            announce("打开失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void startCloudDoc() {
        final Book bk = book;
        if (bk == null || bk.pdfPath == null) return;
        final Prefs q = new Prefs(this);
        cloudWasActive = true;
        OCR_ACTIVE = true;
        OCR_TOTAL = bk.pdfPageCount;
        OCR_DONE = com.zz.reader.pro.core.CloudDocRunner.pagesDone(bk.ocrDir, bk.pdfPageCount);
        updateOcrStatusButton();
        com.zz.reader.pro.core.CloudDocRunner.run(this, new java.io.File(bk.pdfPath), bk.ocrDir,
                bk.pdfPageCount, q.onlineAk(), q.onlineSk(),
                new com.zz.reader.pro.core.CloudDocRunner.Cb() {
                    @Override public void msg(String s) {
                        ui.post(() -> announce(s));
                    }

                    @Override public void done(int pagesDone, int files) {
                        ui.post(() -> {
                            cloudWasActive = false;
                            if (!ocrStarted) {
                                OCR_ACTIVE = false;
                                OCR_DONE = OCR_TOTAL;
                            }
                            refreshFromCloudCache();
                            updateOcrStatusButton();
                            announce("云端解析完成，已保存 " + pagesDone + " 页");
                        });
                    }

                    @Override public void fail(String s) {
                        ui.post(() -> {
                            if (!com.zz.reader.pro.core.CloudDocRunner.ledgerPending(bk.ocrDir)) {
                                cloudWasActive = false;
                                if (!ocrStarted) {
                                    OCR_ACTIVE = false;
                                    OCR_DONE = OCR_TOTAL;
                                }
                                updateOcrStatusButton();
                            }
                            announce("云端解析中断：" + s + "；下次打开可继续");
                        });
                    }
                });
    }

    /** 云端结果已经写进每页缓存，把内存里的章节按缓存重填一遍 */
    private void refreshFromCloudCache() {
        Book bk = book;
        if (bk == null || bk.ocrDir == null) return;
        for (java.util.Map.Entry<Integer, Chapter> e : bk.pdfPages.entrySet()) {
            int no = e.getKey();
            Chapter c = e.getValue();
            java.io.File f = new java.io.File(bk.ocrDir, "p" + no + ".txt");
            if (!f.isFile() || f.length() == 0) continue;
            String t = com.zz.reader.pro.core.CacheIO.read(f);
            if (t.trim().isEmpty() || "[[PAGE_IMAGE]]".equals(t.trim())
                    || com.zz.reader.pro.core.PdfBookParser.EMPTY_PAGE_MARK.equals(t.trim())) continue;
            c.items.clear();
            c.addText(t);
            c.pendingOcr = false;
        }
        bk.invalidateBlocks();
        ocrDirty = false;
        buildLayout(true);
    }

    /** 重排第几页不等于 PDF 第几页，按章节里的原始页号换回去 */
    private int currentPdfPage() {
        if (book == null) return -1;
        int p = pageIndex + 1;
        try {
            if (engine != null && pageIndex >= 0 && pageIndex < engine.pages().size()) {
                p = engine.pages().get(pageIndex).chapterIndex + 1;
            }
        } catch (Throwable ignore) {
        }
        p = Math.max(1, Math.min(book.pdfPageCount <= 0 ? p : book.pdfPageCount, p));
        return p;
    }

    private void reOcrPage(final int p, final boolean online) {
        final Book bk = book;
        if (bk == null || bk.pdfPages == null || bk.pdfPath == null) {
            announce("仅 PDF 支持重新识别");
            return;
        }
        final Prefs q = new Prefs(this);
        if (online && !com.zz.reader.pro.core.OnlineOcr.looksConfigured(q.onlineAk(), q.onlineSk())) {
            announce("未填写在线识别 Key，请先在识别设置中填写");
            return;
        }
        if (online && q.onlineQuotaOut()) {
            announce("本月在线识别次数已用完，请改用本地识别");
            return;
        }
        final Chapter ch = bk.pdfPages.get(p);
        if (ch == null) {
            announce("第 " + p + " 页没有可识别内容");
            return;
        }
        announce(online ? "正在在线识别第 " + p + " 页，请稍候" : "正在本地识别第 " + p + " 页");
        if (online) {
            com.zz.reader.pro.core.OnlineOcr.progress = (done, total) -> {
                if (total <= 1) return;
                ui.post(() -> announce("云端识别中，已完成 " + done + " / " + total + " 段"));
            };
        } else {
            com.zz.reader.pro.core.OcrEngine.progress = (phase, done, total) -> {
                if (total <= 1) return;
                ui.post(() -> announce("检测".equals(phase)
                        ? "正在查找文字区域，第 " + done + " / " + total + " 段"
                        : "正在识别文字，已完成 " + done + " / " + total + " 行"));
            };
        }
        final java.io.File pdfFile = new java.io.File(bk.pdfPath);
        new Thread(() -> {
            String tx = "";
            String err = null;
            try {
                com.zz.reader.pro.core.OcrEngine o = com.zz.reader.pro.core.OcrEngine.get();
                android.graphics.Bitmap pg = o.renderPage(pdfFile, p - 1, online ? 1600 : 1400);
                if (pg != null) {
                    if (online) {
                        boolean loc = q.onlineWithLoc() || !q.onlinePrecise();
                        java.io.File wmDir = q.watermarkFilter() ? bk.ocrDir : null;
                        if (q.onlineLocalLayout()) {
                            java.util.List<com.zz.reader.pro.core.OnlineOcr.Line> ls =
                                    com.zz.reader.pro.core.OnlineOcr.lines(pg, q.onlineAk(), q.onlineSk(),
                                            q.onlinePrecise(), true, wmDir, p);
                            tx = o.assembleOnline(pg, ls, wmDir, p);
                        } else {
                            tx = com.zz.reader.pro.core.OnlineOcr.recognize(pg, q.onlineAk(), q.onlineSk(), q.onlinePrecise(), loc, wmDir, p);
                        }
                        if (tx != null && !tx.trim().isEmpty()) q.bumpOnlineUsed();
                    } else {
                        tx = o.recognize(pg, q.watermarkFilter() ? bk.ocrDir : null, p);
                    }
                    pg.recycle();
                }
            } catch (Throwable e) {
                if (online && com.zz.reader.pro.core.OnlineOcr.quotaOut) q.setOnlineQuotaOut(true);
                err = com.zz.reader.pro.core.OnlineOcr.lastError;
                if (err == null || err.isEmpty()) {
                    Throwable c = e;
                    boolean to = false, host = false;
                    while (c != null) {
                        if (c instanceof java.net.SocketTimeoutException) to = true;
                        if (c instanceof java.net.UnknownHostException) host = true;
                        c = c.getCause();
                    }
                    if (to) err = "云端识别超时，请检查网络后重试";
                    else if (host) err = "网络不可用，请检查网络连接";
                    else {
                        String m = e.getMessage();
                        err = "云端识别失败：" + (m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m);
                    }
                }
            }
            com.zz.reader.pro.core.OnlineOcr.progress = null;
            com.zz.reader.pro.core.OcrEngine.progress = null;
            final String tx0 = tx == null ? "" : tx;
            final String err0 = err;
            if (tx0.trim().isEmpty()) {
                ui.post(() -> announce(err0 == null ? "本页未识别出文字" : err0));
                return;
            }
            if (bk.ocrDir != null) {
                com.zz.reader.pro.core.CacheIO.write(
                        new java.io.File(bk.ocrDir, "p" + p + ".txt"), tx0);
            }
            ui.post(() -> {
                ch.items.clear();
                ch.addText(tx0);
                ch.pendingOcr = false;
                bk.invalidateBlocks();
                if (!speaking) buildLayout(true);
                else ocrDirty = true;
                announce("第 " + p + " 页已重新识别");
            });
        }).start();
    }

    /**
     * 回到前台时把云端整本解析的状态重新对上号：
     * 任务还在跑、或台账里还有没跑完的块，就把识别状态图标和页数恢复出来；
     * 任务已经结束，就把云端结果补进正文并报一声，避免"页面已经识别完、界面仍停在旧状态"。
     */
    private void syncCloudStatus() {
        try {
            Book bk = book;
            if (bk == null || bk.ocrDir == null || bk.pdfPath == null) return;
            boolean running = com.zz.reader.pro.core.CloudDocRunner.isRunning();
            boolean pending = com.zz.reader.pro.core.CloudDocRunner.ledgerPending(bk.ocrDir);
            int done = com.zz.reader.pro.core.CloudDocRunner.pagesDone(bk.ocrDir, bk.pdfPageCount);
            if (running || pending) {
                cloudWasActive = true;
                OCR_TOTAL = bk.pdfPageCount;
                OCR_DONE = Math.max(done, OCR_DONE);
                OCR_ACTIVE = true;
                updateOcrStatusButton();
                return;
            }
            boolean allDone = com.zz.reader.pro.core.CloudDocRunner.ledgerAllDone(bk.ocrDir);
            if (cloudWasActive || allDone) {
                boolean was = cloudWasActive;
                cloudWasActive = false;
                refreshFromCloudCache();
                if (!ocrStarted) {
                    OCR_ACTIVE = false;
                    OCR_DONE = OCR_TOTAL;
                }
                updateOcrStatusButton();
                if (was && done > 0) {
                    final int d0 = done;
                    ui.postDelayed(() -> announce("云端解析已完成，已保存 " + d0 + " 页"), 1200);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private void updateOcrStatusButton() {
        View b = findViewById(R.id.btnOcrStatus);
        if (b == null) return;
        b.setVisibility(OCR_ACTIVE ? View.VISIBLE : View.GONE);
    }

    /** 识别状态：总页数、已识别页数、剩余页数，可随时返回或关闭 */
    private void showOcrStatus() {
        int total = OCR_TOTAL;
        int done = Math.min(OCR_DONE, total);
        boolean cloud = com.zz.reader.pro.core.CloudDocRunner.isRunning();
        String msg = OCR_ACTIVE
                ? (cloud ? "云端整本解析进行中：" : "")
                + "共 " + total + " 页，已识别 " + done + " 页，剩余 " + Math.max(0, total - done) + " 页。"
                : "当前没有正在进行的识别任务。";
        if (OCR_QUOTA_OUT) msg += "本月在线识别次数已用完，已改用本地识别。";
        new AlertDialog.Builder(this)
                .setTitle("识别状态")
                .setMessage(msg)
                .setPositiveButton("返回", null)
                .setNeutralButton("朗读阅读状态", (d, w) -> announceReaderState())
                .setNegativeButton("关闭窗口", null)
                .show();
    }

    /** 把当前阅读与识别状态一次念清楚，便于定位“翻不了页”这类问题出在哪一环 */
    private void announceReaderState() {
        String mode = flowActive() ? "连续滚动版式" : "整页翻页版式";
        int total = engine == null ? 0 : engine.pages().size();
        boolean pend = pagePending(pageIndex);
        String ocr = OCR_ACTIVE
                ? "识别中，已完成 " + OCR_DONE + " 页，共 " + OCR_TOTAL + " 页"
                : "当前没有识别任务";
        String auto = style != null && style.autoTurnOnFocus ? "自动翻页开启" : "自动翻页关闭";
        String speak = speaking ? "正在朗读" : "未在朗读";
        announce(mode + "；共 " + total + " 个页；当前第 " + (pageIndex + 1) + " 页；"
                + (pend ? "本页尚未识别完成" : "本页已识别") + "；"
                + ocr + "；" + auto + "；" + speak);
    }

    private void updateSpeakButton() {
        // 工具栏藏起来的时候，这条动作就是唯一的入口：在正文上说"开始朗读"，就从当前位置一直往下读
        A11y.attach(scroll, null,
                A11y.act(A11y.SPEAK, speaking ? "暂停朗读" : "开始朗读", this::toggleSpeak),
                A11y.act(A11y.PREV_PAGE, "上一页", this::prevPage),
                A11y.act(A11y.NEXT_PAGE, "下一页", this::nextPage));
        updateOcrStatusButton();
        btnSpeak.setText(speaking ? "暂停" : "朗读");
        btnSpeak.setContentDescription(speaking
                ? "暂停朗读" : "自当前页起连续朗读，直至全书结尾");
        int nav = speakSession ? View.VISIBLE : View.GONE;
        btnSpeakPrev.setVisibility(nav);
        btnSpeakNext.setVisibility(nav);
        btnGran.setVisibility(nav);
        btnCloseSpeak.setVisibility(nav);
        String unit = speakParaMode ? "段" : "句";
        btnSpeakPrev.setText("上一" + unit);
        btnSpeakNext.setText("下一" + unit);
        btnSpeakPrev.setContentDescription("朗读上一" + unit);
        btnSpeakNext.setContentDescription("朗读下一" + unit);
        btnGran.setText(speakParaMode ? "按段导航" : "按句导航");
        btnGran.setContentDescription("当前为按" + unit + "导航，点按切换为按"
                + (speakParaMode ? "句" : "段") + "导航");
        refreshSpeakNotification();
    }

    private void savePosition() {
        savePosition(false);
    }

    private void savePosition(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastTouchSave < 400) return;
        lastTouchSave = now;
        if (book == null || engine == null) return;
        int percent = engine.percentOfPage(pageIndex);
        if (!new Prefs(this).addToLibrary()) return;
        recent.touch(sourceUri.toString(), book.title, book.format, book.coverPath,
                currentPara(), percent);
    }

    private void showSplash() {
        if (book == null || splash == null) return;
        ui.postDelayed(this::hideSplash, 1600);
        splashVisible = true;
        splash.setVisibility(View.VISIBLE);
        tvSplashTitle.setText(book.title);
        tvSplashSub.setText((book.author.isEmpty() ? "" : book.author + "　") + book.format
                + (book.chapters.isEmpty() ? "" : "　" + book.chapters.size() + " 章"));
        Bitmap cover = null;
        if (book.coverPath != null && !book.coverPath.isEmpty() && imageStore != null) {
            cover = imageStore.load(book.coverPath, dp(150), dp(210));
        }
        if (cover != null) {
            ivSplashCover.setImageBitmap(cover);
            ivSplashCover.setVisibility(View.VISIBLE);
        } else {
            ivSplashCover.setVisibility(View.GONE);
        }
    }

    private void hideSplash() {
        if (!splashVisible || splash == null) return;
        splashVisible = false;
        AlphaAnimation a = new AlphaAnimation(1f, 0f);
        a.setDuration(360);
        a.setFillAfter(true);
        splash.startAnimation(a);
        splash.setVisibility(View.GONE);
    }

    // ---------------------------------------------------------------- 翻页

    private boolean countsAnnounced = false;
    private long userNavAt = 0;
    private int navAnchorChapter = -1;

    private void goPage(int index) {
        if (engine == null) return;
        userNavAt = System.currentTimeMillis();
        // 后台刚认完的页只是把结果写进书里了，当前版式还是旧文字（仍是“正在排队识别”）。
        // 翻页时必须重建一次版式，才能把这页的新文字显示出来；
        // 重建是异步的，所以先记下目标页所属的章号，建完按章回位，不会被拽回别的地方。
        if (index >= 0 && index < engine.pages().size()) navAnchorChapter = chapterIndexOfPage(index);
        if (ocrDirty && !flowActive()) {
            ocrDirty = false;
            buildLayout(true);
        }
        // 用户手动翻页时，把还在倒计时的自动翻页一并撤掉，
        // 否则刚往回翻一页，自动翻页又把人推回下一页，看起来就是“翻不了页”。
        if (pendingFlip != null) {
            ui.removeCallbacks(pendingFlip);
            pendingFlip = null;
        }
        lastFocusedPara = -1;
        if (flowActive()) {
            int total = engine.pages().size();
            if (index < 0) {
                announce("已是第一页");
                return;
            }
            if (index >= total) {
                announce("已是最后一页");
                if (speaking) stopSpeak();
                return;
            }
            boolean wasSpeakingFlow = speaking;
            if (wasSpeakingFlow) tts.stop();
            renderFlow(index, false);
            if (wasSpeakingFlow) startSpeak(currentPageSentenceStart(), true);
            return;
        }
        if (index < 0) {
            announce("已是第一页");
            return;
        }
        if (index >= engine.pages().size()) {
            announce("已是最后一页");
            if (speaking) stopSpeak();
            return;
        }
        boolean wasSpeaking = speaking;
        if (wasSpeaking) tts.stop();
        pageIndex = index;
        navAnchorChapter = chapterIndexOfPage(index);
        renderPage(false);
        if (wasSpeaking) startSpeak(0, true);
    }

    /** 当前排版页落在第几章（PDF 里就是第几页，1 章 1 页） */
    private int chapterIndexOfPage(int page) {
        if (engine == null || engine.pages().isEmpty()) return -1;
        int p = Math.max(0, Math.min(page, engine.pages().size() - 1));
        int para = engine.pages().get(p).startPara;
        return book == null ? -1 : book.chapterOfBlock(Math.max(0, Math.min(para, book.blocks().size() - 1)));
    }

    /** 第 ci 章的第一个排版块序号；找不到时退回 -1 */
    private int firstParaOfChapter(int ci) {
        if (book == null || ci < 0) return -1;
        java.util.List<Book.Block> bs = book.blocks();
        for (int i = 0; i < bs.size(); i++) {
            if (bs.get(i).chapterIndex == ci) return i;
        }
        return -1;
    }

    /** 朗读按钮和转子里的朗读走同一套 */
    private void toggleSpeak() {
        if (speaking) stopSpeak();
        else startSpeak(flowActive() ? currentPageSentenceStart() : 0, true);
    }

    /** 原版式：把这一页按书原本的版面画出来看 */
    /** 有没有可用的原版式数据：网页那套（EPUB/Kindle）真解出来了，或者 PDF 文件还在 */
    private boolean originalAvailable() {
        if (book == null) return false;
        if (book.origDir != null && !book.origPages.isEmpty()) {
            for (String[] p : book.origPages) {
                if (new java.io.File(book.origDir, p[0]).isFile()) return true;
            }
        }
        return book.pdfPath != null && new java.io.File(book.pdfPath).isFile();
    }

    private void openOriginal() {
        if (book == null) return;
        // EPUB / Kindle 走网页渲染这条
        if (book.origDir != null && !book.origPages.isEmpty()) {
            openOriginalHtml();
            return;
        }
        if (book.pdfPath != null && new java.io.File(book.pdfPath).isFile()) {
            openPdfOriginal();
            return;
        }
        // 以前导入的书没解原始网页，源文件还在就当场补一份，进度笔记都不动
        if (origSourceAvailable()) {
            prepareOriginalHtml();
            return;
        }
        announce("原版式数据不可用");
    }

    /** 能不能补出原版式：EPUB 的源文件还在就行（MOBI 得重新导入那一次） */
    private boolean origSourceAvailable() {
        if (book == null) return false;
        if (book.pdfPath != null && new java.io.File(book.pdfPath).isFile()) return true;
        String fmt = book.format == null ? "" : book.format.toUpperCase();
        if (!(fmt.contains("EPUB") || fmt.contains("MOBI") || fmt.contains("AZW") || fmt.contains("PRC"))) {
            return false;
        }
        return book.sourcePath != null && !book.sourcePath.isEmpty()
                && new java.io.File(book.sourcePath).isFile() && book.mediaDir != null;
    }

    private void prepareOriginalHtml() {
        final Book b = book;
        String fmt = b.format == null ? "" : b.format.toUpperCase();
        if (!fmt.contains("EPUB")) {
            announce("需重新导入本书后才能使用原版式");
            return;
        }
        announce("正在生成原版式");
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = com.zz.reader.pro.core.EpubParser.exportOriginalOnly(
                        new java.io.File(b.sourcePath), b.mediaDir, b);
            } catch (Throwable ignore) {
            }
            final boolean okf = ok;
            ui.post(() -> {
                if (book != b) return;
                if (okf && b.origDir != null && !b.origPages.isEmpty()) {
                    findViewById(R.id.btnOriginal).setVisibility(View.VISIBLE);
                    openOriginalHtml();
                } else {
                    announce("未能提取原版式，已切换为重排版");
                }
            });
        }).start();
    }

    private void openPdfOriginal() {
        int pdfPageStart = 1;
        try {
            if (engine != null && pageIndex >= 0 && pageIndex < engine.pages().size()) {
                pdfPageStart = engine.pages().get(pageIndex).chapterIndex + 1;
            }
        } catch (Throwable ignore) {
        }
        final int pdfPage = pdfPageStart;
        // 直接进去，不再二次确认
        android.content.Intent it = new android.content.Intent(this, PdfViewActivity.class);
        it.putExtra(PdfViewActivity.EXTRA_PDF, book.pdfPath);
        it.putExtra(PdfViewActivity.EXTRA_PAGE, pdfPage);
        it.putExtra(PdfViewActivity.EXTRA_TITLE, book.title);
        if (book.ocrDir != null) {
            it.putExtra(PdfViewActivity.EXTRA_OCR, book.ocrDir.getAbsolutePath());
        }
        startActivity(it);
    }

    /** EPUB / Kindle 的原版式：拿书里原本的网页和样式渲染 */
    private void openOriginalHtml() {
        String[] pages = new String[book.origPages.size()];
        for (int i = 0; i < pages.length; i++) {
            String[] p = book.origPages.get(i);
            pages[i] = p[0] + "\t" + (p[1] == null ? "" : p[1]);
        }
        int start = 0;
        try {
            if (engine != null && pageIndex >= 0 && pageIndex < engine.pages().size()) {
                int ci = engine.pages().get(pageIndex).chapterIndex;
                start = Math.max(0, Math.min(ci, pages.length - 1));
            }
        } catch (Throwable ignore) {
        }
        // 直接进去，不再二次确认
        android.content.Intent it = new android.content.Intent(this, HtmlOrigActivity.class);
        it.putExtra(HtmlOrigActivity.EXTRA_DIR, book.origDir);
        it.putExtra(HtmlOrigActivity.EXTRA_TITLE, book.title);
        it.putExtra(HtmlOrigActivity.EXTRA_PAGES, pages);
        startActivity(it);
    }

    private static final int REQ_EXPORT_TEXT = 9101;
    private String pendingExportText;

    private static final int REQ_EXPORT_EPUB = 9103;
    private static final int REQ_EXPORT_TEXT_EPUB = 9104;
    private volatile boolean epubCancel;
    private boolean pendingEpubFast;
    private AlertDialog epubDialog;

    /** 已是纯文本的书，本身就以文本交付，不再提供导出入口 */
    private boolean alreadyPlainText() {
        if (book == null) return true;
        String f = book.format == null ? "" : book.format.trim().toUpperCase();
        return f.equals("TXT") || f.equals("TEXT") || f.equals("MARKDOWN");
    }

    /** 导出为：先选目标格式，再选保存位置 */
    private void askExportAs() {
        if (book == null) return;
        final boolean pdf = book.pdfPath != null;
        String[] items = pdf
                ? new String[]{"纯文本 TXT", "纯文本 EPUB（只含文字）", "带插图的 EPUB（逐页识别）"}
                : new String[]{"纯文本 TXT", "纯文本 EPUB"};
        new AlertDialog.Builder(this)
                .setTitle("导出为")
                .setItems(items, (d, which) -> {
                    if (pdf) {
                        if (which == 0) exportWholeText();
                        else if (which == 1) pickEpubTarget(false, false);   // 只导文字也必须用准确模型，不降识别质量
                        else askEpubImages();
                    } else {
                        if (which == 0) exportWholeText();
                        else exportTextEpub();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** PDF 导带插图的 EPUB：逐页识别耗时较长，再让用户选精导或快导 */
    private void askEpubImages() {
        new AlertDialog.Builder(this)
                .setTitle("导出成带插图的 EPUB")
                .setMessage("逐页重新识别本书，并将页内插图裁切后插入对应段落之后。"
                        + "页数较多时耗时较长，过程中可取消。"
                        + "导出期间锁屏后仍继续识别；若系统限制后台运行，请关闭本应用的电池优化。"
                        + "完成后给出提示，未识别出文字的页面与跳过页面将逐页列出。")
                .setPositiveButton("精确导出（准确优先）", (d, w) -> pickEpubTarget(false, true))
                .setNeutralButton("快速导出（速度优先）", (d, w) -> pickEpubTarget(true, true))
                .setNegativeButton("取消", null)
                .show();
    }

    private boolean pendingEpubWithImages = true;

    private void pickEpubTarget(boolean fast, boolean withImages) {
        final String title = book == null || book.title == null ? "" : book.title.trim();
        pendingEpubFast = fast;
        pendingEpubWithImages = withImages;
        try {
            String safe = title.isEmpty() ? "book" : title.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (safe.length() > 40) safe = safe.substring(0, 40);
            android.content.Intent it = new android.content.Intent(
                    android.content.Intent.ACTION_CREATE_DOCUMENT);
            it.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            it.setType("application/epub+zip");
            it.putExtra(android.content.Intent.EXTRA_TITLE, safe + ".epub");
            it.addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivityForResult(it, REQ_EXPORT_EPUB);
        } catch (Throwable e) {
            announce("无法打开保存界面");
        }
    }

    /** 非 PDF 的书直接把已解析的章节写成纯文本 EPUB，不重新识别 */
    /** 后文还在补读时不能导出：占位句会被写进成品 */
    private boolean exportBlockedByFill() {
        if (book == null || book.pdfFillFrom <= 0) return false;
        announce("正在后台读取剩余页面，读完后就能导出");
        return true;
    }

    private void exportTextEpub() {
        if (book == null) return;
        if (exportBlockedByFill()) return;
        final Book bk = book;
        final String title = bk.title == null ? "" : bk.title.trim();
        try {
            String safe = title.isEmpty() ? "book" : title.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (safe.length() > 40) safe = safe.substring(0, 40);
            android.content.Intent it = new android.content.Intent(
                    android.content.Intent.ACTION_CREATE_DOCUMENT);
            it.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            it.setType("application/epub+zip");
            it.putExtra(android.content.Intent.EXTRA_TITLE, safe + ".epub");
            startActivityForResult(it, REQ_EXPORT_TEXT_EPUB);
        } catch (Throwable e) {
            announce("无法打开保存界面");
        }
    }

    private void startEpubExport(android.net.Uri uri) {
        final Book bk = book;
        if (bk == null || bk.pdfPath == null) return;
        if (bk.pdfFillFrom > 0) {
            announce("正在后台读取剩余页面，读完后就能导出");
            return;
        }
        final String title = bk.title == null ? "" : bk.title.trim();
        final java.io.File pdf = new java.io.File(bk.pdfPath);
        final boolean fast = pendingEpubFast;
        final boolean withImages = pendingEpubWithImages;
        // 把写权限留住：进程被杀、关机重启后再点"继续导出"，还能写进同一个文件
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignore) {
        }

        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 9911);
            } catch (Throwable ignore) {
            }
        }

        final long t0 = System.currentTimeMillis();
        final android.widget.TextView tv = new android.widget.TextView(this);
        int pad = dp(16);
        tv.setPadding(pad, pad, pad, pad);
        tv.setText("正在准备…");
        epubDialog = new AlertDialog.Builder(this)
                .setTitle(withImages ? "正在导出 EPUB" : "正在导出纯文本 EPUB")
                .setView(tv)
                .setNegativeButton("取消", (d, w) -> EpubExportService.cancel(this))
                .setCancelable(false)
                .create();
        epubDialog.show();

        // 全书已识别完成：直接把内存里现成的文字与插图写成 EPUB，
        // 不再重新渲染页面、不再跑第二遍识别。
        if (!bk.needsOcr) {
            announce("全书已识别完成，直接使用现有识别结果导出");
            tv.setText("正在写入文件…");
            new Thread(() -> {
                String err = null;
                int chapters = 0;
                java.io.OutputStream os = null;
                try {
                    os = getContentResolver().openOutputStream(uri, "w");
                    if (os == null) throw new java.io.IOException("无法写入目标文件");
                    chapters = com.zz.reader.pro.core.BookEpubWriter.write(bk, os, title, withImages);
                } catch (Throwable e) {
                    err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                } finally {
                    try { if (os != null) os.close(); } catch (Throwable ignore) {}
                }
                final String ferr = err;
                final int n = chapters;
                ui.post(() -> {
                    try { if (epubDialog != null) epubDialog.dismiss(); } catch (Throwable ignore) {}
                    epubDialog = null;
                    if (ferr != null) {
                        announce("导出失败：" + ferr);
                    } else {
                        announce("导出完成，共 " + n + " 章，用时 " + clock(t0));
                    }
                });
            }, "epub-from-book").start();
            return;
        }

        announce(!withImages ? "已开始导出纯文本 EPUB，锁屏后继续识别"
                : (fast ? "快导已开始，锁屏后继续识别" : "精导已开始，锁屏后继续识别"));

        EpubExportService.start(this, uri, pdf, title,
                prefs.watermarkFilter() ? bk.ocrDir : null, bk.ocrDir, fast, withImages);
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable poll = new Runnable() {
            @Override
            public void run() {
                if (epubDialog == null) return;
                int d = EpubExportService.done, t = EpubExportService.total;
                if (t > 0) {
                    tv.setText("已识别 " + d + " / " + t + " 页\n已用 " + clock(t0)
                            + "\n锁屏后继续识别");
                } else {
                    tv.setText("正在打开这本书…\n已用 " + clock(t0));
                }
                String fin = EpubExportService.finishMsg;
                if (fin != null && !EpubExportService.running) {
                    EpubExportService.finishMsg = null;
                    try { epubDialog.dismiss(); } catch (Throwable ignore) {}
                    epubDialog = null;
                    announce(fin + "，用时 " + clock(t0));
                    maybeShowEpubResult();
                    return;
                }
                h.postDelayed(this, 800);
            }
        };
        h.postDelayed(poll, 400);
    }

    /** 上一次导出的结论：没点过「确定」就弹出来，点过就不再打扰 */
    private void maybeShowEpubResult() {
        try {
            final android.content.SharedPreferences p =
                    getSharedPreferences("zz_epub_last", MODE_PRIVATE);
            if (p.getBoolean("acked", true)) return;
            String msg = p.getString("msg", null);
            if (msg == null || msg.trim().isEmpty()) {
                p.edit().putBoolean("acked", true).apply();
                return;
            }
            if (isFinishing()) return;
            String title;
            if (EpubExportService.running) return;
            String state = p.getString("state", "");
            if ("已完成".equals(state)) title = "导出完成";
            else if ("已取消".equals(state)) title = "导出已取消";
            else title = "导出失败";
            final AlertDialog dlg = new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(msg + "\n点击「确定」关闭这条提示。")
                    .setPositiveButton("确定", (d, w) -> p.edit().putBoolean("acked", true).apply())
                    .setCancelable(false)
                    .create();
            dlg.setOnShowListener(d -> {
                try {
                    dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
                } catch (Throwable ignore) {
                }
            });
            dlg.show();
            announce(msg);
        } catch (Throwable ignore) {
        }
    }

    private static String clock(long t0) {
        long s = Math.max(0, (System.currentTimeMillis() - t0) / 1000);
        if (s < 60) return s + " 秒";
        return (s / 60) + " 分 " + (s % 60) + " 秒";
    }

    /** 把整本书的文字导成一个 TXT：只要正文，插图说明、页码、自动凑的标题都不写出去 */
    private void exportWholeText() {
        if (book == null) return;
        final int pending = pendingPageCount();
        if (book != null && book.pdfFillFrom > 0) {
            // 还有页在后台读，这时导出会把占位句写进文件
            pendingTextExport = true;
            showNote("正在后台读取剩余页面，读完后自动导出");
            return;
        }
        if (pending > 0) {
            pendingTextExport = true;
            // 之前那轮识别可能已停止或异常结束，此时只置标志会永远等不到导出，
            // 表现为点完没有任何反应。这里按实际运行状态判断，必要时重启。
            if (!ocrStarted || !OCR_RUNNING.contains(book.pdfPath)) startOcrWorker();
            showNote("本书还有 " + pending + " 页未识别，先完成全书识别，结束后自动导出");
            return;
        }
        doExportWholeText();
    }

    private boolean pendingTextExport = false;

    /** 待识别页数：仅统计仍挂着排队提示的页 */
    private int pendingPageCount() {
        if (book == null || book.chapters == null) return 0;
        int n = 0;
        for (Chapter c : book.chapters) {
            if (c == null || !c.pendingOcr) continue;
            boolean placeholder = false;
            for (Chapter.Item it : c.items) {
                if (it != null && !it.isImage && it.text != null
                        && it.text.contains("（该页正在排队识别")) {
                    placeholder = true;
                    break;
                }
            }
            if (placeholder) n++;
        }
        return n;
    }

    private void doExportWholeText() {
        if (book == null) return;
        if (pendingPageCount() > 0) {
            pendingTextExport = false;
            showNote("仍有页面未识别完成，导出已取消，请待识别完成后再导出");
            return;
        }
        StringBuilder sb = new StringBuilder();
        String title = book.title == null ? "" : book.title.trim();
        if (!title.isEmpty()) sb.append(title).append("\n");
        String author = book.author == null ? "" : book.author.trim();
        if (!author.isEmpty()) sb.append(author).append("\n");
        if (sb.length() > 0) sb.append("\n");

        int blocks = 0;
        StringBuilder body = new StringBuilder();
        for (Chapter c : book.chapters) {
            if (c == null) continue;
            // 自动凑出来的标题（"第 3 页""第 5 节"这种）不算书的正文，不导
            if (!c.autoTitle && c.title != null && !c.title.trim().isEmpty()) {
                if (body.length() > 0) body.append("\n");
                body.append(c.title.trim()).append("\n\n");
            }
            for (Chapter.Item it : c.items) {
                if (it == null || it.isImage) continue;   // 插图不写，也不写"第几页插图"这种说明
                String tx = it.text == null ? "" : it.text.trim();
                if (tx.isEmpty()) continue;
                // 排队提示与「整页图片未能画出」属占位文案，不写入文件
                if (tx.contains("（该页正在排队识别")) continue;
                if (tx.startsWith("（第 ") && tx.contains("页是整页图片")) continue;
                body.append(tx).append("\n");
                blocks++;
            }
            if (body.length() > 0 && !body.toString().endsWith("\n\n")) body.append("\n");
        }
        if (blocks == 0 || body.length() == 0) {
            showNote("没有可导出的文字：这本书的页面尚未识别出正文");
            return;
        }
        sb.append(body.toString().trim()).append("\n");
        pendingExportText = sb.toString();

        try {
            String safe = title.isEmpty() ? "book" : title.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (safe.length() > 40) safe = safe.substring(0, 40);
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT);
            it.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            it.setType("text/plain");
            it.putExtra(android.content.Intent.EXTRA_TITLE, safe + ".txt");
            showNote("即将打开保存界面，文件名已预填 " + safe + ".txt；选定后自动写入");
            startActivityForResult(it, REQ_EXPORT_TEXT);
        } catch (Throwable e) {
            showNote("无法打开保存界面：" + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_EXPORT_EPUB) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri u = data.getData();
                readerRoot.post(() -> startEpubExport(u));
            }
            return;
        }
        if (req == REQ_EXPORT_TEXT_EPUB) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri u = data.getData();
                final Book bk = book;
                if (bk == null) return;
                if (book.pdfFillFrom > 0) {
                    announce("正在后台读取剩余页面，读完后就能导出");
                    return;
                }
                final String t = bk.title == null ? "" : bk.title.trim();
                final String a = bk.author == null ? "" : bk.author.trim();
                new Thread(() -> {
                    String msg;
                    try (java.io.OutputStream out = getContentResolver().openOutputStream(u)) {
                        if (out == null) throw new Exception("写不进去");
                        int n = com.zz.reader.pro.core.TextEpubExport.write(bk, out, t, a);
                        msg = "已导出纯文本 EPUB，共 " + n + " 段";
                    } catch (Throwable e) {
                        String why = e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage();
                        msg = "导出失败：" + why;
                    }
                    final String m = msg;
                    runOnUiThread(() -> announce(m));
                }, "text-epub-export").start();
            }
            return;
        }
        if (req != REQ_EXPORT_TEXT) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            pendingExportText = null;
            announce("已取消导出，未生成文件");
            return;
        }
        String text = pendingExportText;
        pendingExportText = null;
        if (text == null) return;
        try (java.io.OutputStream out = getContentResolver().openOutputStream(data.getData(), "wt")) {
            if (out == null) throw new Exception("写不进去");
            out.write(text.getBytes("UTF-8"));
        } catch (Throwable e) {
            announce("保存失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return;
        }
        afterTextExport(data.getData(), text);
    }

    /** 写完 TXT 后交代清楚存到哪、下一步能做什么，不再只回一句"已导出" */
    private void afterTextExport(android.net.Uri uri, String text) {
        String name = displayNameOf(uri);
        if (name == null || name.trim().isEmpty()) name = "导出文件.txt";
        String where = locationOf(uri);
        String chars = "共 " + text.length() + " 字";
        announce("导出完成，" + name + "，" + where + "，" + chars);
        final android.net.Uri u = uri;
        final String n = name;
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("导出完成")
                .setMessage("文件：" + name + "\n保存位置：" + where + "\n" + chars
                        + "\n可在系统文件管理里按上述位置找到；也可点「分享」发送到其他应用。")
                .setPositiveButton("确定", null)
                .setNeutralButton("分享", (d, w) -> shareTextFile(u, n))
                .create();
        dlg.show();
    }

    private void shareTextFile(android.net.Uri uri, String name) {
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_SEND);
            it.setType("text/plain");
            it.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(it, "分享 " + name));
        } catch (Throwable e) {
            announce("没有可用于分享的应用");
        }
    }

    private String displayNameOf(android.net.Uri uri) {
        android.database.Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{"_display_name"}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String v = c.getString(0);
                if (v != null) return v;
            }
        } catch (Throwable ignore) {
        } finally {
            try { if (c != null) c.close(); } catch (Throwable ignore) {}
        }
        return null;
    }

    /** 把系统文件选择器返回的地址翻成人能听懂的存放位置 */
    private String locationOf(android.net.Uri uri) {
        try {
            String id = android.provider.DocumentsContract.getDocumentId(uri);
            if (id != null && !id.isEmpty()) {
                int colon = id.indexOf(':');
                String root = colon > 0 ? id.substring(0, colon) : "primary";
                String rest = colon > 0 ? id.substring(colon + 1) : id;
                int slash = rest.lastIndexOf('/');
                String dir = slash > 0 ? rest.substring(0, slash) : "";
                String rootName = root.equals("primary") ? "内部存储" : root;
                if (dir.isEmpty()) return rootName;
                return rootName + " / " + dir;
            }
        } catch (Throwable ignore) {
        }
        return "本次选择的位置";
    }

    private void nextPage() {
        if (flowActive()) {
            flowScrollScreen(true);
            return;
        }
        goPage(pageIndex + 1);
    }

    private void prevPage() {
        if (flowActive()) {
            flowScrollScreen(false);
            return;
        }
        goPage(pageIndex - 1);
    }

    private void toggleBar() {
        setBarVisible(!barVisible);
    }

    private void hideBarQuietly() {
        barVisible = false;
        topBar.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
        applyChrome();
    }

    /** 工具栏收起时把页眉、页脚（页码进度）一起藏起来：它们每滚一屏都要改字，会打断连续朗读 */
    private void applyChrome() {
        if (tvHeader == null || tvFooter == null) return;
        tvHeader.setVisibility(style.showHeader && barVisible ? View.VISIBLE : View.GONE);
        tvFooter.setVisibility(style.showFooter && barVisible ? View.VISIBLE : View.GONE);
    }

    private void setBarVisible(boolean visible) {
        barVisible = visible;
        topBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        bottomBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        applyChrome();
        if (visible) {
            announce("工具栏已显示");
        } else {
            announce("工具栏已隐藏");
        }
    }

    // ---------------------------------------------------------------- 手势

    private View.AccessibilityDelegate pagingDelegate;
    private View.AccessibilityDelegate scrollOnlyDelegate;

    /**
     * 段落上只开放"前/后滚动"两个动作：焦点停在哪一段，双指滑动都仍然翻页。
     * 这里不再加自定义动作，否则读屏逐段朗读时会被"操作菜单"干扰。
     */
    private View.AccessibilityDelegate scrollOnlyDelegate() {
        if (scrollOnlyDelegate != null) return scrollOnlyDelegate;
        scrollOnlyDelegate = new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setScrollable(true);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                    ui.post(ReaderActivity.this::nextPage);
                    return true;
                }
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                    ui.post(ReaderActivity.this::prevPage);
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        };
        return scrollOnlyDelegate;
    }

    private View.AccessibilityDelegate pagingDelegate() {
        if (pagingDelegate != null) return pagingDelegate;
        pagingDelegate = new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setScrollable(true);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.PAGE_PREV, "上一页"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.PAGE_NEXT, "下一页"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.SPEAK_FROM_HERE, "自当前位置朗读至全书结尾"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.SPEAK_STOP, "停止朗读"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.SHOW_TOOLS, "打开阅读工具栏"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(A11y.HIDE_TOOLS, "收起工具栏"));
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == A11y.SPEAK_FROM_HERE) {
                    ui.post(() -> {
                        if (speaking) stopSpeak();
                        startSpeak(flowActive() ? currentPageSentenceStart() : 0, true);
                    });
                    return true;
                }
                if (action == A11y.SPEAK_STOP) {
                    ui.post(ReaderActivity.this::stopSpeak);
                    return true;
                }
                if (action == A11y.SHOW_TOOLS) {
                    ui.post(() -> setBarVisible(true));
                    return true;
                }
                if (action == A11y.HIDE_TOOLS) {
                    ui.post(() -> setBarVisible(false));
                    return true;
                }
                if (action == A11y.PAGE_NEXT || action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                    ui.post(ReaderActivity.this::nextPage);
                    return true;
                }
                if (action == A11y.PAGE_PREV || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                    ui.post(ReaderActivity.this::prevPage);
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        };
        return pagingDelegate;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (swipeHandled) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                swipeHandled = false;
                singleSwipeDone = false;
                twoFingerArmed = false;
            }
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            swipeHandled = false;
            dragHorizontal = false;
            downX = ev.getX();
            downY = ev.getY();
            downTime = System.currentTimeMillis();
            singleSwipeDone = false;
            twoFingerArmed = false;
            rememberBothFingers(ev, true);
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (ev.getPointerCount() >= 2) {
                rememberBothFingers(ev, false);
                twoFingerArmed = true;
            }
        } else if (action == MotionEvent.ACTION_MOVE && ev.getPointerCount() >= 2) {
            if (!twoFingerArmed) {
                rememberBothFingers(ev, true);
                twoFingerArmed = true;
            }
            float bestDx = 0, bestDy = 0;
            boolean hit = false;
            for (int i = 0; i < ev.getPointerCount() && i < 4; i++) {
                int idx = idxOfPointer(ev.getPointerId(i));
                if (idx < 0) continue;
                float dx = ev.getX(i) - fingerStartX[idx];
                float dy = ev.getY(i) - fingerStartY[idx];
                if (Math.abs(dx) > Math.abs(bestDx)) bestDx = dx;
                if (Math.abs(dy) > Math.abs(bestDy)) bestDy = dy;
                if (Math.abs(dx) > dp(30) || Math.abs(dy) > dp(34)) hit = true;
            }
            if (hit) {
                twoFingerArmed = false;
                singleSwipeDone = true;
                swipeHandled = true;
                if (Math.abs(bestDx) >= Math.abs(bestDy)) {
                    ui.post(bestDx < 0 ? this::nextPage : this::prevPage);
                } else {
                    ui.post(bestDy < 0 ? this::nextPage : this::prevPage);
                }
                return true;
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            // 单指横移满 24dp 立即翻页，不等抬手、不看速度、不看竖向分量：
            // 手指一动就翻，跟翻手机屏幕一样跟手。
            float dx = ev.getX() - downX;
            if (!singleSwipeDone && Math.abs(dx) >= dp(24)) {
                singleSwipeDone = true;
                swipeHandled = true;
                ui.post(dx < 0 ? this::nextPage : this::prevPage);
                return true;
            }
        } else if (action == MotionEvent.ACTION_UP) {
            twoFingerArmed = false;
            float dx = ev.getX() - downX;
            // MOVE 事件稀的机器，抬手时补一次
            if (!singleSwipeDone && Math.abs(dx) >= dp(24)) {
                singleSwipeDone = true;
                swipeHandled = false;
                ui.post(dx < 0 ? this::nextPage : this::prevPage);
                return true;
            } else if (isTap(ev) && !singleSwipeDone) {
                handleTap(ev.getX());
            }
            singleSwipeDone = false;
        } else if (action == MotionEvent.ACTION_CANCEL) {
            twoFingerArmed = false;
            singleSwipeDone = false;
            swipeHandled = false;
        }
        return super.dispatchTouchEvent(ev);
    }

    /**
     * 单指横向滑动是否够格算翻页。两种模式用同一套宽松标准：
     * 横移满 32dp、且横向明显大于竖向（0.6 倍）就算。斜着滑一点也认，
     * 只有竖着往上推（横向很小）才交给滚动。
     */
    private boolean isHorizontalSwipe(float dx, float dy) {
        // 只看横向位移，不看竖向：竖向滚动时手的横向漂移很少超过 32dp，
        // 而斜着滑、手抖、滑得慢这些情况都可能让竖向分量偏大，再叠一个比例条件就会漏判。
        return Math.abs(dx) >= dp(32);
    }

    private void rememberBothFingers(MotionEvent ev, boolean reset) {
        if (reset) {
            for (int i = 0; i < 4; i++) fingerId[i] = -1;
        }
        for (int i = 0; i < ev.getPointerCount() && i < 4; i++) {
            int pid = ev.getPointerId(i);
            int slot = idxOfPointer(pid);
            if (slot < 0) slot = freeSlot();
            if (slot < 0) continue;
            fingerId[slot] = pid;
            fingerStartX[slot] = ev.getX(i);
            fingerStartY[slot] = ev.getY(i);
        }
    }

    private int idxOfPointer(int pointerId) {
        for (int i = 0; i < 4; i++) {
            if (fingerId[i] == pointerId) return i;
        }
        return -1;
    }

    private int freeSlot() {
        for (int i = 0; i < 4; i++) {
            if (fingerId[i] < 0) return i;
        }
        return -1;
    }

    private boolean isTouchExplorationOn() {
        android.view.accessibility.AccessibilityManager am =
                (android.view.accessibility.AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        return am != null && am.isTouchExplorationEnabled();
    }

    private boolean isTap(MotionEvent ev) {
        float dx = Math.abs(ev.getX() - downX);
        float dy = Math.abs(ev.getY() - downY);
        return dx < dp(14) && dy < dp(14) && System.currentTimeMillis() - downTime < 420;
    }

    private void handleTap(float x) {
        int w = readerRoot.getWidth();
        if (w <= 0) return;
        if (barVisible) {
            if (x > w / 3f && x < w * 2 / 3f) {
                setBarVisible(false);
            } else if (x >= w * 2 / 3f) {
                nextPage();
            } else {
                prevPage();
            }
            return;
        }
        if (x < w / 3f) {
            prevPage();
        } else if (x > w * 2 / 3f) {
            nextPage();
        } else {
            if (speaking && style.autoSpeak) {
                // 自动朗读时工具栏留在隐藏状态，避免误触把朗读打断
                return;
            }
            setBarVisible(true);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (style.volumeTurn && event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
                volumeNav(1);
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP) {
                volumeNav(-1);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ---------------------------------------------------------------- 目录 / 书签 / 搜索

    private void showToc() {
        if (book == null || engine == null) return;
        final List<String> titles = new ArrayList<>();
        final List<Integer> pages = new ArrayList<>();
        for (int ci = 0; ci < book.chapters.size(); ci++) {
            int para = book.chapterStartBlock(ci);
            int pg = engine.pageOfPara(para);
            pages.add(pg);
            int curChapter = engine.pages().isEmpty() ? -1
                    : engine.pages().get(Math.max(0, Math.min(pageIndex, engine.pages().size() - 1))).chapterIndex;
            String mark = ci == curChapter ? "　当前章" : "";
            titles.add(book.chapterTitle(ci) + "　（第 " + (pg + 1) + " 页）" + mark);
        }
        if (titles.isEmpty()) {
            announce("本书没有目录");
            return;
        }
        ListView lv = new ListView(this);
        lv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        lv.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, titles));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("目录，共 " + titles.size() + " 章")
                .setView(lv)
                .setNegativeButton("关闭", null)
                .create();
        lv.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            goPage(pages.get(position));
            announce(book.chapterTitle(position));
        });
        dialog.show();
    }

    /** 标记或取消标记某一段；读屏用户从段落的操作菜单进来，触屏用户长按段落进来 */
    private void toggleMark(int para) {
        if (book == null || engine == null || sourceUri == null) return;
        String text = "";
        try {
            Book.Block b = engine.para(para);
            if (b != null && !b.isImage() && b.text != null) text = b.text.trim();
        } catch (Throwable ignore) {
        }
        String chapter = "";
        try {
            LayoutEngine.Page p = engine.pages().get(pageIndex);
            if (p != null && p.chapterTitle != null) chapter = p.chapterTitle;
        } catch (Throwable ignore) {
        }
        boolean now = notesStore.toggleMark(sourceUri.toString(), para, pageIndex, chapter, text);
        renderPage(true);
        announce(now ? "已标记此段" : "已取消标记");
    }

    /** 长按段落弹出的菜单，与读屏的操作菜单是同一组功能 */
    private void showParaMenu(final int para) {
        if (book == null || engine == null || sourceUri == null) return;
        NotesStore.Item it = notesStore.find(sourceUri.toString(), para);
        final boolean marked = it != null && it.mark;
        final boolean hasNote = it != null && it.note != null && !it.note.trim().isEmpty();
        java.util.List<String> ops = new java.util.ArrayList<>();
        if (hasNote) {
            ops.add("编辑笔记");
            ops.add("删除笔记与标记");
        } else {
            ops.add("添加笔记");
        }
        ops.add(marked ? "取消标记" : "标记此段");
        if (selStartPara < 0) {
            ops.add("设为本段选择起点");
        } else if (para >= selStartPara) {
            ops.add("设为本段选择终点");
            ops.add("取消已记录的起点");
        }
        ops.add("查看全部笔记");
        final String[] items = ops.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("此段操作")
                .setItems(items, (d, which) -> {
                    String sel = items[which];
                    if (sel.startsWith("标记此段") || sel.equals("取消标记")) {
                        toggleMark(para);
                    } else if (sel.startsWith("添加笔记") || sel.equals("编辑笔记")) {
                        addNoteDialog(para);
                    } else if (sel.startsWith("设为本段选择起点")) {
                        pickSentence(para, true);
                    } else if (sel.startsWith("设为本段选择终点")) {
                        pickSentence(para, false);
                    } else if (sel.startsWith("取消已记录的起点")) {
                        clearSelection();
                    } else if (sel.equals("删除笔记与标记")) {
                        notesStore.remove(sourceUri.toString(), para);
                        renderPage(true);
                        announce("已删除笔记与标记");
                    } else {
                        showNotes();
                    }
                }).show();
    }

    /** 写笔记：输入框可直接由读屏输入，保存后这一段同时保留标记 */
    private void addNoteDialog(final int para) {
        if (book == null || engine == null || sourceUri == null) return;
        NotesStore.Item old = notesStore.find(sourceUri.toString(), para);
        EditText input = new EditText(this);
        input.setHint("输入笔记内容");
        input.setContentDescription("笔记本内容输入框");
        input.setMinLines(3);
        input.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        if (old != null && old.note != null) {
            input.setText(old.note);
            input.setSelection(input.getText().length());
        }
        new AlertDialog.Builder(this)
                .setTitle("此段笔记")
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    String note = input.getText().toString().trim();
                    String text = "";
                    String chapter = "";
                    try {
                        Book.Block b = engine.para(para);
                        if (b != null && !b.isImage() && b.text != null) text = b.text.trim();
                        LayoutEngine.Page p = engine.pages().get(pageIndex);
                        if (p != null && p.chapterTitle != null) chapter = p.chapterTitle;
                    } catch (Throwable ignore) {
                    }
                    notesStore.putNote(sourceUri.toString(), para, pageIndex, chapter, text, note);
                    renderPage(true);
                    announce(note.isEmpty() ? "笔记已清空" : "笔记已保存");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 选区笔记

    private int pageOfPara(int para) {
        try {
            return engine.pageOfPara(para);
        } catch (Throwable e) {
            return pageIndex;
        }
    }

    private String chapterOfPage(int p) {
        try {
            LayoutEngine.Page pg = engine.pages().get(Math.max(0, Math.min(p, engine.pages().size() - 1)));
            if (pg != null && pg.chapterTitle != null) return pg.chapterTitle;
        } catch (Throwable ignore) {
        }
        return "";
    }

    private String paraText(int para) {
        try {
            Book.Block b = engine.para(para);
            if (b != null && !b.isImage() && b.text != null) return b.text;
        } catch (Throwable ignore) {
        }
        return "";
    }

    /** 先选起点，再去别处选终点；两处都按句选，因此终点可以停在某段的句中 */
    private void pickSentence(final int para, final boolean asStart) {
        if (book == null || engine == null || sourceUri == null) return;
        if (!asStart && selStartPara < 0) {
            announce("请先选择起点");
            return;
        }
        final String text = paraText(para);
        if (text.trim().isEmpty()) {
            announce("此段没有可选文字");
            return;
        }
        final java.util.List<int[]> spans = TextUtil.sentenceSpans(text);
        final java.util.List<String> items = new ArrayList<>();
        items.add("整段（共 " + spans.size() + " 句）");
        for (int k = 0; k < spans.size(); k++) {
            String s = text.substring(spans.get(k)[0], spans.get(k)[1]).replace('\n', ' ');
            if (s.length() > 24) s = s.substring(0, 24) + "…";
            items.add("第 " + (k + 1) + " 句：" + s);
        }
        final int page = pageOfPara(para);
        final String title = (asStart ? "选择起点" : "选择终点")
                + " · 第 " + (page + 1) + " 页 · 共 " + spans.size() + " 句";
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    int from = which == 0 ? 0 : spans.get(which - 1)[0];
                    int to = which == 0 ? text.length() : spans.get(which - 1)[1];
                    if (asStart) {
                        selStartPara = para;
                        selStartChar = from;
                        selStartPage = page;
                        selAnnounced = true;
                        saveSelection();
                        announce("起点已记录，第 " + (page + 1) + " 页"
                                + (which == 0 ? "整段" : "第 " + which + " 句"));
                    } else {
                        if (para < selStartPara) {
                            announce("终点位于起点之前，请重新选择终点");
                            return;
                        }
                        if (para == selStartPara && to <= selStartChar) {
                            announce("终点位于起点之前，请重新选择终点");
                            return;
                        }
                        showRangeNoteDialog(para, to);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void clearSelection() {
        selStartPara = -1;
        selStartChar = 0;
        saveSelection();
        announce("已取消已记录的起点");
        renderPage(true);
    }

    private int[] rangeInfo(int endPara, int endChar) {
        int paras = 0;
        int sents = 0;
        for (int i = selStartPara; i <= endPara; i++) {
            String text = paraText(i);
            if (text.trim().isEmpty()) continue;
            paras++;
            for (int[] sp : TextUtil.sentenceSpans(text)) {
                if (i == selStartPara && sp[1] <= selStartChar) continue;
                if (i == endPara && sp[0] >= endChar) continue;
                sents++;
            }
        }
        return new int[]{paras, sents};
    }

    private String rangeQuote(int endPara, int endChar) {
        StringBuilder sb = new StringBuilder();
        for (int i = selStartPara; i <= endPara && sb.length() < 80; i++) {
            String text = paraText(i);
            if (text.isEmpty()) continue;
            int a = i == selStartPara ? Math.min(selStartChar, text.length()) : 0;
            int z = i == endPara ? Math.min(endChar, text.length()) : text.length();
            if (z <= a) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(text, a, z);
        }
        return sb.toString().replace('\n', ' ').trim();
    }

    /** 终点确定后先报范围与句数，再让用户决定写笔记还是只做标记 */
    private void showRangeNoteDialog(final int endPara, final int endChar) {
        if (engine == null || sourceUri == null) return;
        int[] info = rangeInfo(endPara, endChar);
        final String summary = "已选第 " + (selStartPage + 1) + " 页至第 "
                + (pageOfPara(endPara) + 1) + " 页，共 " + info[0] + " 段 " + info[1] + " 句";
        EditText input = new EditText(this);
        input.setHint("输入笔记内容，可留空仅做标记");
        input.setContentDescription("选区笔记内容输入框");
        input.setMinLines(3);
        input.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        new AlertDialog.Builder(this)
                .setTitle("选区笔记")
                .setMessage(summary)
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    String note = input.getText().toString().trim();
                    notesStore.putRange(sourceUri.toString(), selStartPara, selStartChar, endPara, endChar,
                            selStartPage, chapterOfPage(selStartPage), rangeQuote(endPara, endChar), note);
                    selStartPara = -1;
                    selStartChar = 0;
                    saveSelection();
                    renderPage(true);
                    announce("已保存，覆盖 " + info[0] + " 段 " + info[1] + " 句");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private android.content.SharedPreferences selPrefs() {
        return getSharedPreferences("reader_sel", MODE_PRIVATE);
    }

    /** 起点记在本地，退出阅读页或应用后仍可继续选终点 */
    private void saveSelection() {
        try {
            String key = "s:" + sourceUri;
            if (selStartPara < 0) selPrefs().edit().remove(key).apply();
            else selPrefs().edit().putString(key, selStartPara + ":" + selStartChar + ":" + selStartPage).apply();
        } catch (Throwable ignore) {
        }
    }

    private void loadSelection() {
        try {
            if (sourceUri == null) return;
            String v = selPrefs().getString("s:" + sourceUri, "");
            if (v == null || v.isEmpty()) return;
            String[] f = v.split(":");
            if (f.length < 3) return;
            int p = Integer.parseInt(f[0]);
            int c = Integer.parseInt(f[1]);
            int pg = Integer.parseInt(f[2]);
            if (engine != null && p >= 0 && p < engine.paraCount()) {
                selStartPara = p;
                selStartChar = c;
                selStartPage = pg;
            }
        } catch (Throwable ignore) {
        }
    }

    /** 全部笔记：一条一个焦点，点击跳到所在页 */
    private void showNotes() {
        if (book == null || engine == null || sourceUri == null) return;
        final List<NotesStore.Item> items = notesStore.list(sourceUri.toString());
        final List<String> lines = new ArrayList<>();
        for (NotesStore.Item it : items) {
            String head;
            if (it.isRange()) {
                head = "第 " + (it.page + 1) + " 至 " + (pageOfPara(it.endPara) + 1) + " 页"
                        + (it.chapter == null || it.chapter.isEmpty() ? "" : "  " + it.chapter)
                        + "  选区";
            } else {
                head = "第 " + (it.page + 1) + " 页"
                        + (it.chapter == null || it.chapter.isEmpty() ? "" : "  " + it.chapter)
                        + (it.mark ? "  已标记" : "");
            }
            String body = it.note == null ? "" : it.note.trim();
            if (body.isEmpty()) body = "（仅标记，无笔记）";
            lines.add(head + "\n" + (it.text == null || it.text.isEmpty() ? "" : "「" + it.text + "」\n")
                    + body);
        }
        ListView lv = new ListView(this);
        lv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        lv.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, lines) {
            @Override
            public View getView(final int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                A11y.attach(v, null, A11y.act(A11y.VIEW_NOTES, "删除这条笔记", () -> {
                    NotesStore.Item del = items.get(position);
                    notesStore.removeItem(sourceUri.toString(), del.para, del.endPara, del.startChar);
                    announce("已删除这条笔记");
                    renderPage(true);
                }));
                return v;
            }
        });
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(items.isEmpty() ? "暂无笔记" : "笔记，共 " + items.size() + " 条")
                .setView(lv)
                .setNegativeButton("关闭", null)
                .create();
        lv.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            goPage(items.get(position).page);
            announce("已跳转到笔记所在页");
        });
        lv.setOnItemLongClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            new AlertDialog.Builder(this)
                    .setTitle("删除这条笔记")
                    .setMessage("只删除这份笔记与标记，书里的内容不变")
                    .setPositiveButton("删除", (d2, w2) -> {
                        NotesStore.Item del = items.get(position);
                        notesStore.removeItem(sourceUri.toString(), del.para, del.endPara, del.startChar);
                        announce("已删除这条笔记");
                        renderPage(true);
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        dialog.show();
    }

    private void showBookmarks() {
        if (book == null || engine == null) return;
        final List<RecentStore.Bookmark> marks = recent.bookmarks(sourceUri.toString());
        final List<String> lines = new ArrayList<>();
        for (RecentStore.Bookmark b : marks) {
            lines.add((b.chapter.isEmpty() ? "第 " + (b.page + 1) + " 页" : b.chapter)
                    + (b.text.isEmpty() ? "" : "\n" + b.text));
        }
        ListView lv = new ListView(this);
        lv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        lv.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, lines) {
            @Override
            public View getView(final int position, View convertView, ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                A11y.attach(v, null, A11y.act(A11y.DELETE_BOOKMARK, "删除这条书签", () -> {
                    recent.removeBookmark(sourceUri.toString(), marks.get(position).para);
                    announce("已删除书签");
                }));
                return v;
            }
        });
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(marks.isEmpty() ? "暂无书签" : "书签，共 " + marks.size() + " 条")
                .setView(lv)
                .setNegativeButton("关闭", null)
                .setNeutralButton("批量删除", (d, w) -> bulkDeleteBookmarks(marks))
                .setPositiveButton("加书签", (d, w) -> addBookmarkAtCurrent());
        AlertDialog dialog = builder.create();
        lv.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            goPage(marks.get(position).page);
            announce("已跳转到书签位置");
        });
        lv.setOnItemLongClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            new AlertDialog.Builder(this)
                    .setTitle("删除这条书签")
                    .setMessage("删除后书里的内容不会变")
                    .setPositiveButton("删除", (d2, w2) -> {
                        recent.removeBookmark(sourceUri.toString(), marks.get(position).para);
                        announce("已删除书签");
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return true;
        });
        dialog.show();
    }

    /** 书签批量删除：勾选要删的，一次删掉 */
    private void bulkDeleteBookmarks(final List<RecentStore.Bookmark> marks) {
        if (marks.isEmpty()) {
            announce("暂无书签");
            return;
        }
        final String[] labels = new String[marks.size()];
        for (int i = 0; i < marks.size(); i++) {
            RecentStore.Bookmark b = marks.get(i);
            labels[i] = (b.chapter.isEmpty() ? "第 " + (b.page + 1) + " 页" : b.chapter)
                    + (b.text.isEmpty() ? "" : "：" + b.text);
        }
        final boolean[] checked = new boolean[marks.size()];
        new AlertDialog.Builder(this)
                .setTitle("勾选要删除的书签")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("删除选中", (d, w) -> {
                    int n = 0;
                    for (int i = 0; i < marks.size(); i++) {
                        if (checked[i]) {
                            recent.removeBookmark(sourceUri.toString(), marks.get(i).para);
                            n++;
                        }
                    }
                    announce(n == 0 ? "未选择书签" : "已删除 " + n + " 条书签");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addBookmarkAtCurrent() {
        if (book == null || engine == null) return;
        LayoutEngine.Page page = engine.pages().get(pageIndex);
        String snippet = "";
        for (int i = page.startPara; i <= Math.min(page.endPara, engine.paraCount() - 1); i++) {
            Book.Block b = engine.para(i);
            if (!b.isImage() && b.text != null && !b.text.trim().isEmpty()) {
                snippet = b.text.trim();
                break;
            }
        }
        boolean added = recent.addBookmark(sourceUri.toString(), page.startPara, pageIndex,
                page.chapterTitle, snippet);
        announce(added ? "已添加书签" : "本页已添加书签");
    }

    private void showSearch() {
        if (book == null || engine == null) return;
        EditText input = new EditText(this);
        input.setHint("输入要搜索的文字");
        input.setContentDescription("输入要搜索的文字");
        new AlertDialog.Builder(this)
                .setTitle("在书里搜索")
                .setView(input)
                .setPositiveButton("搜索", (d, w) -> doSearch(input.getText().toString()))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doSearch(String keyword) {
        if (keyword == null || keyword.trim().isEmpty()) {
            announce("请输入搜索内容");
            return;
        }
        final String kw = keyword.trim();
        final List<String> hits = new ArrayList<>();
        final List<Integer> hitPages = new ArrayList<>();
        int count = 0;
        for (int i = 0; i < engine.paraCount(); i++) {
            Book.Block b = engine.para(i);
            if (b == null || b.isImage() || b.text == null) continue;
            int idx = b.text.indexOf(kw);
            int inPara = 0;
            while (idx >= 0 && inPara < 3) {
                int from = Math.max(0, idx - 12);
                int to = Math.min(b.text.length(), idx + kw.length() + 12);
                String ctx = (from > 0 ? "…" : "") + b.text.substring(from, to)
                        + (to < b.text.length() ? "…" : "");
                hits.add("第 " + (engine.pageOfPara(i) + 1) + " 页　" + ctx);
                hitPages.add(engine.pageOfPara(i));
                count++;
                inPara++;
                if (count >= 500) break;
                idx = b.text.indexOf(kw, idx + kw.length());
            }
            if (count >= 500) break;
        }
        if (hits.isEmpty()) {
            announce("未找到「" + kw + "」");
            return;
        }
        final List<String> list = hits;
        ListView lv = new ListView(this);
        lv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)));
        lv.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, list));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("找到 " + list.size() + " 处")
                .setView(lv)
                .setNegativeButton("关闭", null)
                .create();
        lv.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            goPage(hitPages.get(position));
        });
        dialog.show();
        announce("找到 " + list.size() + " 处，点选可跳转");
    }

    // ---------------------------------------------------------------- 朗读

    private void startBgSpeakIfNeeded() {
        if (book == null) return;
        SpeakService.start(this, book.title, statusText(),
                prevLabel(), nextLabel(), speaking);
    }

    private String prevLabel() {
        return "上一" + (speakParaMode ? "段" : "句");
    }

    private String nextLabel() {
        return "下一" + (speakParaMode ? "段" : "句");
    }

    /** 通知栏与锁屏上的副标题 */
    private String statusText() {
        String chapter = "";
        try {
            chapter = engine == null ? "" : engine.pages().get(pageIndex).chapterTitle;
        } catch (Throwable ignore) {
        }
        String mode = speakParaMode ? "按段朗读" : "按句朗读";
        if (chapter != null && !chapter.isEmpty()) return chapter + " · " + mode;
        return mode;
    }

    /** 通知与媒体按键随朗读状态刷新 */
    private void refreshSpeakNotification() {
        if (book == null || !speakSession) return;
        try {
            SpeakService.refresh(this, book.title, statusText(),
                    prevLabel(), nextLabel(), speaking);
        } catch (Throwable ignore) {
        }
    }

    private boolean startSpeak(int sentenceIndex, boolean cont) {
        if (pagePending(pageIndex)) {
            speaking = false;
            continuous = false;
            paraChain = false;
            announce("本页尚未识别完成，已暂停朗读；可先阅读其他已识别页面");
            updateSpeakButton();
            return false;
        }
        if (speakParaMode && engine != null) {
            if (!tts.isReady()) {
                announce("语音引擎正在初始化，完成后自动开始");
                return false;
            }
            int from = currentPara();
            chainLastStart = -1;
            chainLastEnd = -1;
            speakParagraphAt(from, 1, cont);
            return false;
        }
        if (sentences == null || sentences.isEmpty()) {
            if (cont && engine != null && pageIndex < engine.pages().size() - 1) {
                pageIndex++;
                renderPage(true);
                startSpeak(0, true);
                return false;
            }
            announce("本页没有可朗读的文字");
            return false;
        }
        if (!tts.isReady()) {
            pendingSpeak = sentenceIndex;
            pendingContinuous = cont;
            announce("语音引擎正在初始化，完成后自动开始");
            return false;
        }
        continuous = cont;
        speaking = true;
        speakSession = true;
        updateSpeakButton();
        startBgSpeakIfNeeded();
        tts.setSpeed(style.ttsSpeed);
        lastSpokenIdx = Math.max(0, sentenceIndex);
        navStarted = true;
        tts.speak(sentences, Math.max(0, sentenceIndex), style.ttsSpeed);
        return false;
    }

    /** 朗读中跳到上一句或下一句，从那一句继续念下去 */
    private void speakRelativeSentence(int step) {
        if (sentences == null || sentences.isEmpty()) return;
        int idx = tts.currentIndex();
        if (idx < 0) idx = 0;
        int target = idx + step;
        if (target < 0) target = 0;
        if (target >= sentences.size()) {
            announce("已经是本页最后一句");
            return;
        }
        startSpeak(target, true);
    }

    /**
     * 音量键朗读导航：朗读中往下念一段或一句；暂停状态下只念一个单位就停下。
     * 单位取当前导航模式，按段朗读时按段，按句朗读时按句。
     */
    private void volumeNav(int dir) {
        if (engine == null) return;
        if (speaking) {
            ensureNavCursor();
            speakNav(dir);
            return;
        }
        speakSession = true;
        ensureNavCursor();
        navStarted = true;
        if (speakParaMode) {
            navParaStep(dir);
        } else {
            navSentenceStep(dir);
        }
    }

    /** 朗读导航：按段跳段首，按句跳相邻句 */
    private void speakNav(int dir) {
        if (!speakSession) return;
        ensureNavCursor();
        if (speakParaMode) {
            navParaStep(dir);
        } else {
            navSentenceStep(dir);
        }
    }

    /** 朗读游标：所在段落与段内句号，单步导航靠它跨页前进 */
    private int navPara = -1;
    private int navSent = 0;

    private void ensureNavCursor() {
        if (navPara >= 0 && navPara < (engine == null ? 0 : engine.paraCount())) return;
        if (engine == null) return;
        navPara = currentPara();
        navSent = 0;
        // 已在朗读或刚读过一句时，按最近念过的句子定位
        int idx = speaking ? tts.currentIndex() : lastSpokenIdx;
        if (idx >= 0 && sentences != null && idx < sentences.size()) {
            String spoken = sentences.get(idx);
            for (int p = navPara; p < engine.paraCount(); p++) {
                if (pageIndexOfPara(p) != pageIndex) break;
                java.util.List<String> ps = sentencesOfPara(p);
                for (int i = 0; i < ps.size(); i++) {
                    if (ps.get(i).trim().equals(spoken.trim())) {
                        navPara = p;
                        navSent = i;
                        return;
                    }
                }
            }
        }
    }

    private java.util.List<String> sentencesOfPara(int para) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (engine == null || para < 0 || para >= engine.paraCount()) return out;
        Book.Block b = engine.para(para);
        if (b == null || b.isImage() || b.text == null) return out;
        for (String t : TextUtil.splitSentences(b.text)) {
            if (t != null && !t.trim().isEmpty()) out.add(t.trim());
        }
        return out;
    }

    /** 找到段落后，切到该段所在页并按段的第几句开始念一句 */
    private void speakSentenceAt(int para, int sentIdx) {
        int page = pageIndexOfPara(para);
        if (page < 0) return;
        if (page != pageIndex) {
            tts.stop();
            speaking = false;
            pageIndex = page;
            renderPage(false);
        }
        java.util.List<String> ps = sentencesOfPara(para);
        if (ps.isEmpty()) return;
        int si = Math.max(0, Math.min(sentIdx, ps.size() - 1));
        String want = ps.get(si);
        navPara = para;
        navSent = si;
        navStarted = true;
        // 直接把这句原文交给语音引擎，不再靠页内句表反查，避免重复句导致定位偏移
        continuous = false;
        paraChain = false;
        speaking = true;
        speakSession = true;
        updateSpeakButton();
        startBgSpeakIfNeeded();
        tts.setSpeed(style.ttsSpeed);
        tts.speakSingle(java.util.Collections.singletonList(want), 0, style.ttsSpeed);
    }

    private boolean navStarted = false;

    private void navSentenceStep(int dir) {
        if (engine == null || navPara < 0) return;
        if (!navStarted) {
            // 尚未朗读过：先念本页第一句，避免跳句
            navStarted = true;
            java.util.List<String> ps0 = sentencesOfPara(navPara);
            if (!ps0.isEmpty()) {
                speakSentenceAt(navPara, 0);
                return;
            }
        }
        java.util.List<String> ps = sentencesOfPara(navPara);
        int next = navSent + dir;
        if (next >= 0 && next < ps.size()) {
            speakSentenceAt(navPara, next);
            return;
        }
        int p = navPara;
        while (true) {
            p += dir;
            if (p < 0 || p >= engine.paraCount()) {
                announce(dir > 0 ? "已到全书最后一句" : "已到全书第一句");
                return;
            }
            java.util.List<String> np = sentencesOfPara(p);
            if (!np.isEmpty()) {
                speakSentenceAt(p, dir > 0 ? 0 : np.size() - 1);
                return;
            }
        }
    }

    private void navParaStep(int dir) {
        if (engine == null || navPara < 0) return;
        if (!navStarted) {
            navStarted = true;
            speakParagraphAt(navPara, 1, false);
            return;
        }
        int from = dir > 0
                ? (paraCursorEnd >= 0 && paraCursorEnd >= navPara ? paraCursorEnd + 1 : groupEnd(navPara) + 1)
                : navPara;
        speakParagraphAt(from, dir, false);
    }

    private boolean paraChain = false;
    private int paraCursor = -1;
    private int paraCursorEnd = -1;
    /** 上一次按段连读读的那一组，用来拦住"读完又回到同一段"的重复 */
    private int chainLastStart = -1;
    private int chainLastEnd = -1;

    /**
     * 按段朗读：以"段"为朗读单位，整段原文一次交给语音引擎，读完由 onSpeakFinished 接下一段。
     * 有些书一行就是一句，段落被切得很碎，这时把同一章内相邻的短块并成一段，保证段落单位明显大于句子。
     */
    private void speakParagraphAt(int from, int dir, boolean cont) {
        if (engine == null) return;
        if (!tts.isReady()) {
            announce("语音引擎正在初始化，完成后自动开始");
            return;
        }
        int total = engine.paraCount();
        if (total <= 0) return;
        if (dir == 0) dir = 1;
        // 连读越过了全书最后一段：以前这里把越界起点夹回最后一段，
        // 结果最后一段被一遍遍重复朗读，永远停不下来
        if (dir > 0 && from >= total) {
            continuous = false;
            paraChain = false;
            speaking = false;
            chainLastStart = -1;
            chainLastEnd = -1;
            updateSpeakButton();
            announce("已到全书结尾");
            return;
        }
        int p;
        if (dir < 0) {
            p = previousGroupStart(Math.max(0, Math.min(total - 1, from)));
        } else {
            p = Math.max(0, Math.min(total - 1, from));
        }
        while (p >= 0 && p < total && !readablePara(p)) p += dir;
        if (p < 0 || p >= total) {
            continuous = false;
            paraChain = false;
            announce(dir >= 0 ? "已到全书最后一段" : "已到全书第一段");
            return;
        }
        int end = groupEnd(p);
        String text = groupText(p, end);
        if (text.isEmpty()) {
            continuous = false;
            paraChain = false;
            announce(dir >= 0 ? "已到全书最后一段" : "已到全书第一段");
            return;
        }
        // 连读又回到刚刚念完的那一组：说明已经走到头，停下并说明，不再重复
        if (cont && p == chainLastStart && end == chainLastEnd) {
            continuous = false;
            paraChain = false;
            speaking = false;
            chainLastStart = -1;
            chainLastEnd = -1;
            updateSpeakButton();
            announce("已到全书结尾");
            return;
        }
        chainLastStart = cont ? p : -1;
        chainLastEnd = cont ? end : -1;
        int page = pageIndexOfPara(p);
        if (page < 0) return;
        if (pagePending(page)) {
            continuous = false;
            paraChain = false;
            speaking = false;
            announce("该页尚未识别完成，已暂停朗读；可先阅读其他已识别页面");
            updateSpeakButton();
            return;
        }
        if (page != pageIndex) {
            tts.stop();
            pageIndex = page;
            renderPage(false);
        }
        paraCursor = p;
        paraCursorEnd = end;
        navPara = p;
        navSent = 0;
        navStarted = true;
        continuous = cont;
        paraChain = cont;
        speaking = true;
        speakSession = true;
        updateSpeakButton();
        startBgSpeakIfNeeded();
        tts.setSpeed(style.ttsSpeed);
        tts.speakSingle(java.util.Collections.singletonList(text), 0, style.ttsSpeed);
    }

    private boolean readablePara(int p) {
        Book.Block b = engine.para(p);
        return b != null && !b.isImage() && b.text != null && !b.text.trim().isEmpty()
                && pageIndexOfPara(p) >= 0;
    }

    /** 章标题单独成段，其余短块可并段 */
    private boolean isTitleBlock(int p) {
        Book.Block b = engine.para(p);
        if (b == null || b.text == null) return false;
        String t = b.text.trim();
        return t.startsWith("【") && t.endsWith("】");
    }

    /** 从 start 起能并进同一段的最远块号 */
    private int groupEnd(int start) {
        if (!readablePara(start)) return start;
        Book.Block first = engine.para(start);
        int end = start;
        int len = first.text.trim().length();
        while (len < 240 && end + 1 < engine.paraCount()) {
            int next = end + 1;
            if (!readablePara(next)) break;
            Book.Block nb = engine.para(next);
            if (nb.chapterIndex != first.chapterIndex) break;
            if (isTitleBlock(next)) break;
            String t = nb.text.trim();
            if (t.length() > 120) break;
            if (len + t.length() > 400) break;
            end = next;
            len += t.length();
        }
        return end;
    }

    private String groupText(int start, int end) {
        StringBuilder sb = new StringBuilder();
        for (int p = start; p <= end; p++) {
            Book.Block b = engine.para(p);
            if (b == null || b.isImage() || b.text == null) continue;
            String t = b.text.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append('　');
            sb.append(t);
        }
        return sb.toString();
    }

    /** 当前段之前的那一段的起始块号 */
    private int previousGroupStart(int cur) {
        for (int s = cur - 1; s >= 0; s--) {
            if (groupEnd(s) >= cur - 1) return s;
        }
        return 0;
    }

    private void speakOneSentence(int index) {
        continuous = false;
        speaking = true;
        speakSession = true;
        lastSpokenIdx = index;
        updateSpeakButton();
        tts.setSpeed(style.ttsSpeed);
        tts.speakSingle(sentences, index, style.ttsSpeed);
    }

    private void closeSpeakBar() {
        speakSession = false;
        continuous = false;
        paraChain = false;
        speaking = false;
        tts.stop();
        updateSpeakButton();
        announce("朗读栏已关闭");
    }

    /** 这一页是否仍处于待识别状态。
     *  判定必须以书里这一章的 pendingOcr 为准，不能看排版里的文字：
     *  识别是在后台完成的，当前版式可能还没重建，里面仍是“正在排队识别”的旧文字，
     *  按文字判定会把已经识别好的页也当成待识别，自动翻页就会被误拦。 */
    private boolean pagePending(int page) {
        if (engine == null || book == null) return false;
        try {
            int ci = chapterIndexOfPage(page);
            if (ci < 0) return false;
            Chapter c = book.pdfPages.get(ci + 1);
            if (c == null) return false;
            return c.pendingOcr;
        } catch (Throwable ignore) {
        }
        return false;
    }

    /** 段落所属页码 */
    private int pageIndexOfPara(int para) {        java.util.List<LayoutEngine.Page> pages = engine.pages();
        for (int i = 0; i < pages.size(); i++) {
            LayoutEngine.Page pg = pages.get(i);
            if (para >= pg.startPara && para <= pg.endPara) return i;
        }
        return -1;
    }

    /** 段落首句在当前朗读句表中的位置 */
    private int sentenceIndexOfPara(int para) {
        if (engine == null || sentences == null || sentences.isEmpty()) return 0;
        Book.Block b = engine.para(para);
        if (b == null || b.text == null) return 0;
        java.util.List<String> parts = TextUtil.splitSentences(b.text);
        if (parts.isEmpty()) return 0;
        String head = parts.get(0).trim();
        for (int i = 0; i < sentences.size(); i++) {
            String cur = sentences.get(i).trim();
            if (cur.startsWith(head) || head.startsWith(cur)) return i;
        }
        return 0;
    }

    private void stopSpeak() {
        continuous = false;
        paraChain = false;
        speaking = false;
        pendingSpeak = -1;
        tts.stop();
        setReaderA11yMuted(false);
        updateSpeakButton();
        // 暂停不撤掉媒体通知，锁屏上仍可继续朗读或切上一句、下一句、上一段、下一段
        refreshSpeakNotification();
    }

    private void onSpeakFinished() {
        if (paraChain && continuous && engine != null) {
            speakParagraphAt(paraCursorEnd + 1, 1, true);
            return;
        }
        speaking = false;
        SpeakService.stop(this);
        setReaderA11yMuted(false);
        updateSpeakButton();
        if (ocrDirty) {
            ocrDirty = false;
            buildLayout(true);
        }
        if (flowActive() && engine != null) {
            if (!continuous) return;
            if (flowEndPage < engine.pages().size() - 1) {
                int from = sentences.size();
                suppressFocusOnce = true;
                appendFlowBatch();
                if (from < sentences.size()) {
                    startSpeak(from, true);
                } else {
                    continuous = false;
                }
            } else {
                continuous = false;
                announce("已到全书结尾");
            }
            return;
        }
        if (continuous && engine != null && pageIndex < engine.pages().size() - 1) {
            // 语音引擎自己念下一页时，不要再把读屏焦点交给新页第一段：
            // 否则读屏会把第二页第一行再念一遍，与语音朗读重叠。
            suppressFocusOnce = true;
            pageIndex++;
            renderPage(true);
            if (pagePending(pageIndex)) {
                continuous = false;
                speaking = false;
                updateSpeakButton();
                announce("下一页尚未识别完成，已暂停朗读");
                return;
            }
            startSpeak(0, true);
        } else {
            boolean was = continuous;
            continuous = false;
            speaking = false;
            updateSpeakButton();
            if (was) announce("已到全书结尾");
        }
    }

    // ---------------------------------------------------------------- 生命周期

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyTheme();
        readerRoot.post(() -> {
            if (book != null && readerRoot.getWidth() > 0) buildLayout(true);
        });
    }

    @Override
    public void onBackPressed() {
        if (splashVisible) {
            hideSplash();
            return;
        }
        if (!barVisible && book != null) {
            setBarVisible(true);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncCloudStatus();
        maybeShowEpubResult();
        if (book != null && book.needsOcr && !ocrStarted) {
            startOcrWorker();
        }
        if (style.keepScreenOn) {
            readerRoot.setKeepScreenOn(true);
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePosition(true);
        // 锁屏只是屏幕熄灭，不等于离开本书：此时按设置里的“离开本书停止识别”去取消，
        // 会造成一锁屏识别就断、重新打开又从 0 页报进度。只有真正切到别的应用才按设置停。
        boolean screenOff = true;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            screenOff = pm != null && !pm.isInteractive();
        } catch (Throwable ignore) {
        }
        if (ocrStarted && screenOff) {
            OcrService.start(this, (book == null || book.title.isEmpty() ? "PDF" : book.title) + " · 文字识别中");
        } else if (ocrStarted && !prefs.style().bgOcr) {
            ocrCancel = true;
            ocrStarted = false;
            OCR_ACTIVE = false;
            OcrService.stop(this);
        }
        if (speaking) {
            if (prefs.style().bgSpeak) {
                startBgSpeakIfNeeded();
            } else {
                continuous = false;
                speaking = false;
                SpeakService.stop(this);
                tts.stop();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        SpeakService.stop(this);
        if (tts != null) tts.shutdown();
        if (imageStore != null) imageStore.clearMemory();
    }

    /** 提示同时走屏幕与无障碍播报：只 announce 的话，未开读屏时屏幕上什么都看不到，
     *  用户会以为按钮没响应。 */
    private void showNote(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            android.widget.Toast.makeText(this, text,
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (Throwable ignore) {
        }
        announce(text);
    }

    private void announce(String text) {
        if (text == null || readerRoot == null) return;
        readerRoot.announceForAccessibility(text);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
