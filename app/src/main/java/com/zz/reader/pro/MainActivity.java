package com.zz.reader.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.ScrollView;
import com.zz.reader.pro.core.PageStyle;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import java.io.File;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import com.zz.reader.pro.core.ImageStore;

import java.util.ArrayList;
import java.util.List;

/** 书库：选文件、最近阅读（含封面与进度） */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 2001;
    private static final int REQ_PICK_IMAGES = 2004;
    private static final int REQ_CFG_EXPORT = 2002;
    private static final int REQ_CFG_IMPORT = 2003;

    private ListView list;
    private TextView empty;
    private RecentStore store;
    private ImageStore imageStore;
    private final List<RecentStore.Item> items = new ArrayList<>();
    private BookAdapter adapter;
    private CategoryStore cats;
    private LinearLayout actionBar;
    private String filterCat = "";
    private boolean selecting = false;
    private final java.util.LinkedHashSet<String> sel = new java.util.LinkedHashSet<>();
    /** 未完成导出任务的提示，一次会话只问一遍 */
    private boolean taskAsked = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(getApplicationContext());
        // 上一次闪退的原因在下次进入时说明一次，便于定位
        String lastCrash = CrashLog.take(this);
        setContentView(R.layout.activity_library);
        com.zz.reader.pro.core.AppCtx.init(this);
        store = new RecentStore(this);
        imageStore = new ImageStore(this);

        list = findViewById(R.id.listBooks);
        empty = findViewById(R.id.tvEmpty);
        Button open = findViewById(R.id.btnOpen);

        open.setOnClickListener(v -> pickFile());
        Button images = findViewById(R.id.btnImages);
        if (images != null) images.setOnClickListener(v -> pickImages());

        Button live = findViewById(R.id.btnLive);
        if (live != null) live.setOnClickListener(v ->
                startActivity(new Intent(this, LiveOcrActivity.class)));

        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettings());

        cats = new CategoryStore(this);
        actionBar = findViewById(R.id.actionBar);
        findViewById(R.id.btnCategory).setOnClickListener(v -> pickCategory());
        findViewById(R.id.btnSort).setOnClickListener(v -> pickSort());
        findViewById(R.id.btnRemote).setOnClickListener(v -> showRemote());
        findViewById(R.id.btnPc).setOnClickListener(v -> showPc());
        findViewById(R.id.btnMultiDelete).setOnClickListener(v -> confirmDeleteSelected());
        findViewById(R.id.btnMultiMove).setOnClickListener(v -> pickMoveTarget());
        findViewById(R.id.btnMultiAll).setOnClickListener(v -> selectAll());
        findViewById(R.id.btnMultiCancel).setOnClickListener(v -> exitMulti());

        adapter = new BookAdapter();
        list.setAdapter(adapter);
        reload();
        // 带配置的本机版：首次启动把内置的 Key 写进本地设置；公开发布版这里两个值是空的，什么也不做。
        // 写进本地以后一律读本地那份，所以以后装空配置的包升级，配置不会被清掉。
        Prefs pre0 = new Prefs(this);
        if (pre0.onlineAk().isEmpty() && OnlineConfig.AK != null && !OnlineConfig.AK.isEmpty()) {
            pre0.setOnlineAk(OnlineConfig.AK);
            pre0.setOnlineSk(OnlineConfig.SK);
            pre0.setOnlineEnabled(true);
        }

        boolean firstRun = showFirstRunNotice();
        if (lastCrash != null) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("上次异常")
                            .setMessage(lastCrash)
                            .setPositiveButton("关闭", null)
                            .show());
        }
        if (!firstRun) {
            // 等界面画出来再查，避免拖慢启动
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> UpdateChecker.autoCheck(this), 1500);
        }
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream != null) data = stream;
        }
        if (data != null) openBook(data, 0);
    }

    /** 书库里的即时反馈，交给读屏念一句 */
    private void announce(String text) {
        if (text == null) return;
        try {
            getWindow().getDecorView().announceForAccessibility(text);
        } catch (Throwable ignore) {
        }
    }

    private void reload() {
        items.clear();
        for (RecentStore.Item it : store.list()) {
            if (filterCat.isEmpty() || cats.categoryOf(it.uri).equals(filterCat)) items.add(it);
        }
        final int mode = new Prefs(this).sortMode();
        final java.text.Collator collator = java.text.Collator.getInstance(java.util.Locale.CHINA);
        collator.setStrength(java.text.Collator.PRIMARY);
        if (mode == 1) {
            java.util.Collections.sort(items, (a, b) -> collator.compare(a.title, b.title));
        } else if (mode == 2) {
            java.util.Collections.sort(items, (a, b) -> Long.compare(a.time, b.time));
        } else {
            java.util.Collections.sort(items, (a, b) -> Long.compare(b.time, a.time));
        }
        updateSortButton();
        adapter.notifyDataSetChanged();
        boolean isEmpty = items.isEmpty();
        empty.setVisibility(isEmpty ? View.VISIBLE : View.GONE);
        list.setVisibility(isEmpty ? View.GONE : View.VISIBLE);
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/epub+zip",
                "application/x-mobipocket-ebook",
                "application/octet-stream",
                "text/plain",
                "text/html",
                "application/rtf",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.ms-excel",
                "application/vnd.oasis.opendocument.text",
                "application/vnd.palm",
                "application/x-palm-database",
                "application/x-fictionbook+xml",
                "application/pdf"
        });
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            Toast.makeText(this, "未找到可用的文件选择器", Toast.LENGTH_LONG).show();
        }
    }

    /** 打开图片：可一次选多张，合成一本按页识别，导出与其他格式走同一套 */
    private void pickImages() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "image/jpeg", "image/png", "image/webp", "image/bmp",
                "image/gif", "image/tiff", "image/heic", "image/heif", "image/avif"
        });
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, REQ_PICK_IMAGES);
        } catch (Exception e) {
            announce("打不开图片选择界面");
        }
    }

    /** 合成好的那本 PDF 用文件路径打开，不用 file:// 走 Intent */
    private void openBookPath(File f) {
        Intent i = new Intent(this, ReaderActivity.class);
        i.putExtra("path", f.getAbsolutePath());
        i.putExtra(ReaderActivity.EXTRA_START_PARA, 0);
        try {
            startActivity(i);
        } catch (Exception e) {
            announce("打开失败：" + e.getMessage());
        }
    }

    private void openBook(Uri uri, int startPara) {
        Intent i = new Intent(this, ReaderActivity.class);
        i.setData(uri);
        i.putExtra("uri", uri);
        i.putExtra(ReaderActivity.EXTRA_START_PARA, startPara);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "打开失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** 书库设置：退出应用挪到这里，另外放版本和支持格式的说明 */
    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, pad, pad, dp(6));

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextSize(19);
        title.getPaint().setFakeBoldText(true);
        title.setFocusable(true);
        box.addView(title);
        final Button back = new Button(this);
        back.setText("← 返回");
        back.setMinHeight(dp(48));
        box.addView(back);

        Button about = new Button(this);
        about.setText("关于软件");
        about.setMinHeight(dp(52));
        about.setOnClickListener(v -> showAbout());
        box.addView(about);

        final Prefs prefs = new Prefs(this);

        CheckBox auto = new CheckBox(this);
        auto.setText("启动时自动检查更新");
        auto.setChecked(prefs.autoCheckUpdate());
        auto.setMinHeight(dp(52));
        auto.setOnCheckedChangeListener((b, on) -> {
            prefs.setAutoCheckUpdate(on);
            Toast.makeText(this, on ? "已开启启动时检查更新" : "已关闭启动时检查更新",
                    Toast.LENGTH_SHORT).show();
        });
        box.addView(auto);

        CheckBox addLib = new CheckBox(this);
        addLib.setText("打开文档时加入书库");
        addLib.setChecked(prefs.addToLibrary());
        addLib.setMinHeight(dp(52));
        addLib.setOnCheckedChangeListener((b, on) -> {
            prefs.setAddToLibrary(on);
            Toast.makeText(this, on ? "已开启：打开文档时加入书库" : "已关闭：打开文档时不加入书库",
                    Toast.LENGTH_SHORT).show();
        });
        box.addView(addLib);

        TextView addLibNote = new TextView(this);
        addLibNote.setTextSize(13);
        addLibNote.setText("关闭后仅作为文档查看器，不写入书库，不记录阅读进度。");
        addLibNote.setFocusable(true);
        addLibNote.setPadding(0, 0, 0, dp(8));
        box.addView(addLibNote);

        Button clearCache = new Button(this);
        clearCache.setText("清除缓存");
        clearCache.setMinHeight(dp(52));
        clearCache.setOnClickListener(v -> confirmClearCache());
        box.addView(clearCache);

        TextView clearNote = new TextView(this);
        clearNote.setTextSize(13);
        clearNote.setText("清除缓存不影响书库中的书籍。");
        clearNote.setFocusable(true);
        clearNote.setPadding(0, 0, 0, dp(8));
        box.addView(clearNote);

        Button clearOcr = new Button(this);
        clearOcr.setText("清除已识别图书");
        clearOcr.setMinHeight(dp(52));
        clearOcr.setOnClickListener(v -> confirmClearOcr());
        box.addView(clearOcr);

        TextView ocrClearNote = new TextView(this);
        ocrClearNote.setTextSize(13);
        ocrClearNote.setText("仅清除识别文字，书籍、封面、阅读进度与书签均保留。");
        ocrClearNote.setFocusable(true);
        ocrClearNote.setPadding(0, 0, 0, dp(8));
        box.addView(ocrClearNote);

        Button online = new Button(this);
        online.setText("识别设置（本地 / 在线 / 云端）");
        online.setMinHeight(dp(52));
        online.setOnClickListener(v -> showOnlineSettings());
        box.addView(online);

        Button check = new Button(this);
        check.setText("检查更新");
        check.setMinHeight(dp(52));
        check.setOnClickListener(v -> UpdateChecker.check(this));
        box.addView(check);

        Button ocrInfo = new Button(this);
        ocrInfo.setText("软件简介");
        ocrInfo.setMinHeight(dp(52));
        ocrInfo.setOnClickListener(v -> showIntro());
        box.addView(ocrInfo);

        Button log = new Button(this);
        log.setText("更新日志");
        log.setMinHeight(dp(52));
        log.setOnClickListener(v -> showChangelog());
        box.addView(log);

        Button backExp = new Button(this);
        backExp.setText("导出配置备份");
        backExp.setMinHeight(dp(52));
        backExp.setOnClickListener(v -> Backup.askExport(this));
        box.addView(backExp);

        Button backImp = new Button(this);
        backImp.setText("导入配置备份");
        backImp.setMinHeight(dp(52));
        backImp.setOnClickListener(v -> Backup.askImport(this));
        box.addView(backImp);

        TextView backNote = new TextView(this);
        backNote.setTextSize(13);
        backNote.setText("备份包含阅读设置、书库分类与网络书源，不含书籍文件与识别缓存。");
        backNote.setFocusable(true);
        backNote.setPadding(0, 0, 0, dp(8));
        box.addView(backNote);

        Button quit = new Button(this);
        quit.setText("退出应用");
        quit.setMinHeight(dp(52));
        quit.setOnClickListener(v -> confirmQuit());
        box.addView(quit);

        AlertDialog settingsDialog = new AlertDialog.Builder(this)
                .setView(box)
                .setPositiveButton("关闭", null)
                .create();
        back.setOnClickListener(v -> settingsDialog.dismiss());
        settingsDialog.show();
    }

    /** 第一次运行弹一次使用声明；清除数据后再运行会再弹 */
    private boolean showFirstRunNotice() {
        try {
            android.content.SharedPreferences sp =
                    getSharedPreferences("app_notice", MODE_PRIVATE);
            if (sp.getBoolean("shown", false)) return false;
            boolean oldAck = getSharedPreferences("reader_prefs_pro", MODE_PRIVATE)
                    .getBoolean("first_run_ack", false);
            if (oldAck) {
                sp.edit().putBoolean("shown", true).apply();
                return false;
            }
            sp.edit().putBoolean("shown", true).apply();
        } catch (Throwable ignore) {
            return false;
        }
        new AlertDialog.Builder(this)
                .setTitle("使用声明")
                .setMessage("本应用由【站在树上的牛】个人制作使用，禁止出售和向他人收费。\n\n"
                        + "联网只用于检查更新和你自己填了 Key 的在线识别；不填 Key 时数据只在本机。")
                .setPositiveButton("确定", null)
                .setCancelable(true)
                .show();
        return true;
    }

    /** 关于软件：作者与两条声明 */
    private void showAbout() {
        String text = "电子书阅读器 " + BuildConfig.VERSION_NAME + "\n\n"
                + "本应用由【站在树上的牛】个人制作使用，禁止出售、向他人收取任何费用，"
                + "出于方便使用的目的对外分发。\n\n"
                + "联网仅用于检查软件更新，数据仅保存在本机。";
        new AlertDialog.Builder(this)
                .setTitle("关于软件")
                .setMessage(text)
                .setPositiveButton("问题反馈", (d, w) -> Feedback.send(this))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 识别设置：本地、在线、云端，全收在这一处，首层不再零散摆 */
    private void showOnlineSettings() {
        final Prefs prefs = new Prefs(this);
        final PageStyle st = prefs.style();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, pad, pad, dp(8));

        // ---- 本地
        box.addView(section("本地识别"));
        box.addView(noteText("不联网、不上传。水印过滤与双栏排版默认开启，无需另行设置。"));

        final CheckBox proof = new CheckBox(this);
        proof.setText("文字层校对（PDF 逐页重新识别）");
        proof.setChecked(st.ocrProof);
        proof.setMinHeight(dp(52));
        box.addView(proof);
        box.addView(noteText("文字版 PDF 自带的文字层可能带错字，开了就以识别结果为准，第一次会慢。"));

        final CheckBox bgOcr = new CheckBox(this);
        bgOcr.setText("文字识别在后台继续");
        bgOcr.setChecked(prefs.ocrBg());
        bgOcr.setMinHeight(dp(52));
        box.addView(bgOcr);
        box.addView(noteText("开启后，离开本书或切换到后台时识别任务继续进行，通知栏显示识别状态；"
                + "关闭后，离开本书即停止识别，未完成的页面保持待识别状态，下次打开时继续。"));

        // ---- 在线
        box.addView(section("在线识别"));
        box.addView(noteText("填自己申请的 Key，只存本机。不填就全部在本地认。"));

        final EditText ak = new EditText(this);
        ak.setHint("API Key");
        ak.setSingleLine(true);
        ak.setText(prefs.onlineAk());
        ak.setContentDescription("API Key");
        box.addView(ak);

        final EditText sk = new EditText(this);
        sk.setHint("Secret Key");
        sk.setSingleLine(true);
        sk.setText(prefs.onlineSk());
        sk.setContentDescription("Secret Key");
        box.addView(sk);

        final CheckBox on = new CheckBox(this);
        on.setText("开启在线识别");
        on.setChecked(prefs.onlineEnabled());
        on.setMinHeight(dp(52));
        box.addView(on);

        final CheckBox precise = new CheckBox(this);
        precise.setText("高精度（识别准确度更高，额度消耗加倍）");
        precise.setChecked(prefs.onlinePrecise());
        precise.setMinHeight(dp(52));
        box.addView(precise);

        final CheckBox loc = new CheckBox(this);
        loc.setText("含位置版（逐行返回坐标，便于双栏分栏）");
        loc.setChecked(prefs.onlineWithLoc());
        loc.setMinHeight(dp(52));
        box.addView(loc);

        final CheckBox localLay = new CheckBox(this);
        localLay.setText("在线识别后，使用本机版面模型分栏");
        localLay.setChecked(prefs.onlineLocalLayout());
        localLay.setMinHeight(dp(52));
        box.addView(localLay);
        box.addView(noteText("文字识别由百度完成，分栏、合行、接句仍由本机处理，多栏页读法与本地识别一致。"
                + "开了会强制用含位置版，按每页一次扣额度。"));

        final CheckBox all = new CheckBox(this);
        all.setText("整本识别都走在线");
        all.setChecked(prefs.onlineAll());
        all.setMinHeight(dp(52));
        box.addView(all);

        final EditText usedEd = new EditText(this);
        usedEd.setHint("本月已用次数");
        usedEd.setSingleLine(true);
        usedEd.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        usedEd.setText(String.valueOf(prefs.onlineUsedThisMonth()));
        usedEd.setContentDescription("本月已用次数");
        box.addView(usedEd);

        final CheckBox quotaOut = new CheckBox(this);
        quotaOut.setText("本月次数已用完，仅使用本地识别");
        quotaOut.setChecked(prefs.onlineQuotaOut());
        quotaOut.setMinHeight(dp(52));
        box.addView(quotaOut);
        box.addView(noteText("百度未开放额度查询，请按控制台已用次数填写。额度用尽时自动勾选本月已用完，下月自动解除。"));

        LinearLayout cfgRow = new LinearLayout(this);
        cfgRow.setOrientation(LinearLayout.HORIZONTAL);
        Button cfgOut = new Button(this);
        cfgOut.setText("导出配置");
        cfgOut.setContentDescription("导出在线识别配置到文件");
        cfgOut.setOnClickListener(v -> exportOnlineConfig());
        Button cfgIn = new Button(this);
        cfgIn.setText("导入配置");
        cfgIn.setContentDescription("从文件导入在线识别配置");
        cfgIn.setOnClickListener(v -> importOnlineConfig());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        cfgRow.addView(cfgOut, lp);
        cfgRow.addView(cfgIn, new LinearLayout.LayoutParams(lp));
        box.addView(cfgRow);
        box.addView(noteText("导出的文件只含 API Key、Secret Key 与若干开关，不含本月用量。"
                + "清除应用数据或更换设备前先行导出，需要时导入即可，无需手工录入。"
                + "该文件等同于账号凭证，请勿转发给他人。"));

        // ---- 云端
        box.addView(section("云端精解析"));
        box.addView(noteText("整本 PDF 交给百度文档解析，按页扣额度。入口位于阅读页的「重新识别」菜单或阅读设置中，此处不发起请求。"));

        Button selfTest = new Button(this);
        selfTest.setText("识别自检（确认版面模型是否运行）");
        selfTest.setMinHeight(dp(52));
        selfTest.setOnClickListener(v -> showSelfCheck());
        box.addView(selfTest);

        ScrollView sv = new ScrollView(this);
        sv.addView(box, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("识别设置")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> {
                    prefs.setOnlineAk(ak.getText().toString());
                    prefs.setOnlineSk(sk.getText().toString());
                    boolean ok = on.isChecked();
                    prefs.setOnlineEnabled(ok
                            && com.zz.reader.pro.core.OnlineOcr.looksConfigured(
                                    prefs.onlineAk(), prefs.onlineSk()));
                    prefs.setOnlinePrecise(precise.isChecked());
                    prefs.setOnlineAll(all.isChecked() && prefs.onlineEnabled());
                    prefs.setOnlineQuotaOut(quotaOut.isChecked());
                    // 通用档没得选，一定带位置；只有高精度才允许关掉换额度
                    prefs.setOnlineWithLoc(!precise.isChecked() || loc.isChecked() || localLay.isChecked());
                    prefs.setOnlineLocalLayout(localLay.isChecked() && prefs.onlineEnabled());
                    prefs.setScanAutoRead(true);
                    // 拍照识别已移除，不再保存清晰度增强开关
                    prefs.setOcrBg(bgOcr.isChecked());
                    st.ocrProof = proof.isChecked();
                    prefs.save(st);
                    String n = usedEd.getText().toString().trim();
                    if (!n.isEmpty()) {
                        try {
                            prefs.setOnlineUsed(Integer.parseInt(n));
                        } catch (Throwable ignore) {
                        }
                    }
                    announce(ok ? "识别设置已保存，在线识别已开启" : "识别设置已保存，在线识别已关闭");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 识别自检：模型文件在不在、版面分析到底跑没跑、上次认出了几块 */
    private void showSelfCheck() {
        StringBuilder sb = new StringBuilder();
        sb.append("本地识别模型：");
        sb.append(assetExists("ocr/det5.onnx") && assetExists("ocr/rec5.onnx")
                && assetExists("ocr/cls.onnx") ? "文件都在" : "有文件缺失");
        sb.append("\n版面分析模型：");
        sb.append(assetExists("ocr/layout.onnx") ? "文件在（约 72M）" : "文件缺失");
        sb.append("\n\n上一次版面分析：");
        String last = com.zz.reader.pro.core.SelfCheck.lastLayout();
        sb.append(last.isEmpty() ? "暂无记录。请先打开一本扫描版 PDF，完成一次识别后返回查看。" : last);
        String err = com.zz.reader.pro.core.OcrEngine.lastError;
        sb.append("\n\n上一次识别报错：");
        sb.append(err == null || err.trim().isEmpty() ? "无" : err);
        sb.append("\n\n版面分析失败时将退回按横竖投影分栏，文字仍可识别，多栏段落顺序可能略有偏差。");
        new AlertDialog.Builder(this)
                .setTitle("识别自检")
                .setMessage(sb.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    private boolean assetExists(String path) {
        try {
            getAssets().open(path).close();
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private TextView section(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(16);
        tv.setPadding(0, dp(10), 0, dp(4));
        tv.setFocusable(true);
        return tv;
    }

    private TextView noteText(String t) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(13);
        tv.setFocusable(true);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private void showIntro() {
        String text = "支持格式\n"
                + "EPUB、Kindle 的 MOBI / AZW3 / AZW / PRC、PDF（文字版与扫描版）、"
                + "TXT、FB2、HTML、RTF、DOCX、XLSX。TXT 自动识别编码，避免乱码。\n\n"
                + "阅读\n"
                + "左右点按可以翻页，也可以单指滑动、双指滑动；分页与连续滚动在阅读界面的设置里切。\n\n"
                + "朗读\n"
                + "可以用读屏的连续朗读，也可以调系统语音引擎，阅读工具栏里有朗读按钮。\n\n"
                + "扫描版 PDF\n"
                + "文字在手机本地识别，不联网、不上传，用开源的 PP-OCRv5 模型。"
                + "颠倒的页先转正，倾斜的行先摆平，两栏三栏按栏拼回。"
                + "打开书时不立即识别，先快速打开，再于后台逐页补充文字；结果按页保存，再次打开无需重新识别。\n\n"
                + "Excel 表格\n"
                + "每个工作表一章，先念表头，再按行念“列名 内容”，一行一段，可逐行移动收听。\n\n"
                + "网络书库\n"
                + "支持 SMB 与标准 WebDAV。读回来的文件放在缓存里，设置里可以清除缓存。";
        new AlertDialog.Builder(this)
                .setTitle("软件简介")
                .setMessage(text)
                .setPositiveButton("关闭", null)
                .show();
    }

    /** 更新日志：从 4.0（正式更名为"电子书阅读器"）开始记 */
    private void showChangelog() {
        UpdateChecker.showChangelog(this);
    }

    /** 退出应用：界面先撤掉回桌面，后台再释放识别占的内存，最后结束进程 */
    private void quitNow() {
        for (android.app.Dialog dlg : openDialogs) {
            try { dlg.dismiss(); } catch (Throwable ignore) {}
        }
        openDialogs.clear();
        finishAffinity();
        new Thread(() -> {
            try { Thread.sleep(250); } catch (InterruptedException ignore) {}
            try { com.zz.reader.pro.core.OcrEngine.shutdown(); } catch (Throwable ignore) {}
            android.os.Process.killProcess(android.os.Process.myPid());
        }, "quit").start();
    }

    /** 退出应用：先确认一次，确认后结束所有界面并结束进程 */
    private final java.util.List<android.app.Dialog> openDialogs = new java.util.ArrayList<>();

    private void confirmQuit() {
        AlertDialog quitDialog = new AlertDialog.Builder(this)
                .setTitle("退出应用")
                .setMessage("确定退出吗？进度已保存。")
                .setPositiveButton("退出", (d, w) -> quitNow())
                .setNegativeButton("取消", null)
                .create();
        openDialogs.add(quitDialog);
        quitDialog.show();
    }

    private void confirmRemove(RecentStore.Item it) {
        new AlertDialog.Builder(this)
                .setTitle("移除这本书记录")
                .setMessage("仅从最近列表移除，手机中的原文件不会被删除。要移除《" + it.title + "》吗？")
                .setPositiveButton("移除", (d, w) -> {
                    store.remove(it.uri);
                    reload();
                    findViewById(R.id.tvAppTitle).announceForAccessibility("已移除");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void deleteTree(java.io.File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            java.io.File[] ls = f.listFiles();
            if (ls != null) for (java.io.File c : ls) deleteTree(c);
        }
        f.delete();
    }

    private void exportOnlineConfig() {
        try {
            Intent it = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("application/json");
            it.putExtra(Intent.EXTRA_TITLE, "在线识别配置.json");
            startActivityForResult(it, REQ_CFG_EXPORT);
        } catch (Throwable e) {
            announce("无法打开保存界面");
        }
    }

    private void importOnlineConfig() {
        try {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            startActivityForResult(it, REQ_CFG_IMPORT);
        } catch (Throwable e) {
            announce("无法打开文件选择界面");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CFG_EXPORT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            try (java.io.OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                if (os == null) throw new Exception("写不进去");
                os.write(com.zz.reader.pro.core.OnlinePrefsIO.toJson(new Prefs(this)).getBytes("UTF-8"));
                os.flush();
                announce("已导出在线识别配置");
            } catch (Throwable e) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                announce("导出配置失败：" + why);
            }
            return;
        }
        if (requestCode == REQ_CFG_IMPORT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            try (java.io.InputStream in = getContentResolver().openInputStream(data.getData())) {
                if (in == null) throw new Exception("读不到文件");
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                String msg = com.zz.reader.pro.core.OnlinePrefsIO.apply(new Prefs(this),
                        new String(bo.toByteArray(), "UTF-8"));
                announce(msg + "，重新打开设置即可看到");
            } catch (Throwable e) {
                String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                announce("导入配置失败：" + why);
            }
            return;
        }
        if (requestCode == Backup.REQ_EXPORT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            boolean ok = Backup.write(this, data.getData());
            announce(ok ? "配置已导出" : "导出配置失败");
            return;
        }
        if (requestCode == Backup.REQ_IMPORT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
            int n = Backup.read(this, data.getData());
            if (n <= 0) {
                announce("不是有效的配置文件");
                return;
            }
            announce("已导入 " + n + " 项配置，重新打开设置即可生效");
            reload();
            return;
        }
        if (requestCode == REQ_PICK_IMAGES && resultCode == RESULT_OK && data != null) {
            java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
            android.content.ClipData clip = data.getClipData();
            if (clip != null) {
                for (int k = 0; k < clip.getItemCount(); k++) {
                    Uri u = clip.getItemAt(k).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (uris.isEmpty()) return;
            for (Uri u : uris) {
                try {
                    getContentResolver().takePersistableUriPermission(u,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
            }
            final int n = uris.size();
            announce("已选择 " + n + " 张图片，正在合成一本");
            new Thread(() -> {
                File pdf = null;
                String err = null;
                try {
                    pdf = com.zz.reader.pro.core.ImagePdfBridge.toPdf(this, uris, "图片 " + n + " 张");
                } catch (Exception e) {
                    err = e.getMessage();
                }
                final File f = pdf;
                final String em = err;
                runOnUiThread(() -> {
                    if (f == null) {
                        announce("合成失败：" + (em == null ? "未知原因" : em));
                        return;
                    }
                    announce("已合成 " + n + " 页，正在打开");
                    openBookPath(f);
                });
            }).start();
            return;
        }
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            openBook(uri, 0);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
        checkUnfinishedExport();
    }

    /** 上次导出没跑完（进程被杀、强制停止、手机关机）：进门就问一句，接着导还是删掉 */
    private void checkUnfinishedExport() {
        if (taskAsked) return;
        if (EpubExportService.running) return;
        com.zz.reader.pro.core.EpubTask.Info t = com.zz.reader.pro.core.EpubTask.unfinished(this);
        if (t == null) return;
        taskAsked = true;
        String name = t.title == null || t.title.trim().isEmpty() ? "上次那本书" : "《" + t.title.trim() + "》";
        String prog = t.total > 0 ? "已识别 " + t.done + " / " + t.total + " 页。" : "";
        new AlertDialog.Builder(this)
                .setTitle("有未完成的导出任务")
                .setMessage(name + "上次导出未完成。\n" + prog
                        + "继续导出将沿用已识别的页面，无需重新识别；也可选择重新开始或删除记录。")
                .setPositiveButton("继续导出", (d, w) -> resumeTask(t, false))
                .setNeutralButton("重新开始", (d, w) -> resumeTask(t, true))
                .setNegativeButton("删除记录", (d, w) -> {
                    com.zz.reader.pro.core.EpubTask.clear(this);
                    announce("已删除未完成的导出记录");
                })
                .setCancelable(true)
                .show();
    }

    /** restart 为真时先清掉这本书的导出缓存，等于从头再认一遍 */
    private void resumeTask(com.zz.reader.pro.core.EpubTask.Info t, boolean restart) {
        java.io.File pdf = new java.io.File(t.pdf);
        if (!pdf.isFile()) {
            com.zz.reader.pro.core.EpubTask.clear(this);
            announce("原文件已不存在，无法继续导出");
            return;
        }
        if (restart) {
            try {
                java.io.File cacheRoot = t.cache == null || t.cache.isEmpty()
                        ? null : new java.io.File(t.cache);
                if (cacheRoot != null) deleteTree(new java.io.File(cacheRoot, "epub"));
                com.zz.reader.pro.core.EpubTask.clear(this);
            } catch (Throwable ignore) {
            }
        }
        try {
            android.net.Uri uri = android.net.Uri.parse(t.uri);
            java.io.File wm = t.wm == null || t.wm.isEmpty() ? null : new java.io.File(t.wm);
            java.io.File cache = t.cache == null || t.cache.isEmpty() ? null : new java.io.File(t.cache);
            EpubExportService.start(this, uri, pdf, t.title, wm, cache, t.fast, t.withImages);
            announce(restart ? "已重新开始导出，进度可在通知栏查看" : "已继续导出，进度可在通知栏查看");
        } catch (Throwable e) {
            com.zz.reader.pro.core.EpubTask.clear(this);
            announce("无法继续导出，请重新选择导出位置");
        }
    }

    private void updateSortButton() {
        Button b = findViewById(R.id.btnSort);
        int mode = new Prefs(this).sortMode();
        b.setText(mode == 1 ? "排序：名称" : (mode == 2 ? "排序：加入" : "排序：最近"));
    }

    private void pickSort() {
        String[] opts = {"按最近打开", "按名称", "按加入先后"};
        int cur = new Prefs(this).sortMode();
        new AlertDialog.Builder(this)
                .setTitle("排序方式")
                .setSingleChoiceItems(opts, cur, (d, w) -> {
                    new Prefs(this).setSortMode(w);
                    d.dismiss();
                    reload();
                    Toast.makeText(this, "已改为" + opts[w], Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 网络书库

    /** 连接电脑：没有记录就直接弹扫码；有记录给列表，可打开、改名、删除、再加一台。 */
    private void showPc() {
        final List<PcStore.Pc> pcs = new PcStore(this).list();
        if (pcs.isEmpty()) {
            startActivity(new Intent(this, ScanQrActivity.class));
            return;
        }
        String[] labels = new String[pcs.size()];
        for (int i = 0; i < pcs.size(); i++) labels[i] = pcs.get(i).label();
        ListView lv = new ListView(this);
        lv.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, labels));
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("电脑（长按可改名）")
                .setView(lv)
                .setNeutralButton("扫码添加", (d, w) ->
                        startActivity(new Intent(this, ScanQrActivity.class)))
                .setNegativeButton("删除", (d, w) -> removePc(pcs))
                .setPositiveButton("关闭", null)
                .create();
        lv.setOnItemClickListener((a, v, pos, id) -> {
            dlg.dismiss();
            openPc(pcs.get(pos));
        });
        lv.setOnItemLongClickListener((a, v, pos, id) -> {
            dlg.dismiss();
            editPc(pcs.get(pos));
            return true;
        });
        dlg.show();
    }

    private void openPc(PcStore.Pc pc) {
        Intent i = new Intent(this, PcWebActivity.class);
        i.putExtra("url", pc.url);
        startActivity(i);
    }

    private void editPc(final PcStore.Pc pc) {
        final EditText ed = new EditText(this);
        ed.setText(pc.name);
        ed.setHint("给这台电脑起个名字，例如 书房电脑");
        ed.setSingleLine(true);
        ed.setContentDescription("电脑名称");
        new AlertDialog.Builder(this)
                .setTitle(PcStore.hostOf(pc.url))
                .setView(ed)
                .setPositiveButton("保存名称", (d, w) -> {
                    new PcStore(this).add(ed.getText().toString(), pc.url);
                    announce("已保存名称");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void removePc(final List<PcStore.Pc> pcs) {
        String[] labels = new String[pcs.size()];
        for (int i = 0; i < pcs.size(); i++) labels[i] = pcs.get(i).label();
        new AlertDialog.Builder(this)
                .setTitle("删除哪一台")
                .setItems(labels, (d, w) -> {
                    new PcStore(this).remove(pcs.get(w).url);
                    announce("已删除 " + pcs.get(w).label());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showRemote() {
        final List<RemoteStore.Server> servers = new RemoteStore(this).list();
        if (servers.isEmpty()) {
            addServer();
            return;
        }
        String[] labels = new String[servers.size()];
        for (int i = 0; i < servers.size(); i++) labels[i] = servers.get(i).label();

        ListView lv = new ListView(this);
        lv.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, labels));

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("网络书库（长按可编辑）")
                .setView(lv)
                .setNeutralButton("添加", (d, w) -> addServer())
                .setNegativeButton("删除", (d, w) -> removeServer(servers))
                .setPositiveButton("关闭", null)
                .create();
        lv.setOnItemClickListener((a, v, pos, id) -> {
            dlg.dismiss();
            openServer(servers.get(pos));
        });
        lv.setOnItemLongClickListener((a, v, pos, id) -> {
            dlg.dismiss();
            editServer(servers, pos);
            return true;
        });
        dlg.show();
    }

    private void editServer(final List<RemoteStore.Server> servers, final int index) {
        RemoteStore.Server s = servers.get(index);
        showServerForm(s, index);
    }

    private void removeServer(final List<RemoteStore.Server> servers) {
        String[] labels = new String[servers.size()];
        for (int i = 0; i < servers.size(); i++) labels[i] = servers.get(i).label();
        new AlertDialog.Builder(this)
                .setTitle("删除哪个")
                .setItems(labels, (d, w) -> {
                    new RemoteStore(this).remove(w);
                    Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openServer(RemoteStore.Server s) {
        Intent i = new Intent(this, RemoteBrowseActivity.class);
        i.putExtra("type", s.type);
        i.putExtra("host", s.host);
        i.putExtra("user", s.user);
        i.putExtra("pass", s.pass);
        startActivity(i);
    }

    private void addServer() {
        showServerForm(null, -1);
    }

    /** 添加与编辑共用一套表单：index 为 -1 时是新增，否则就地改掉原条目 */
    private void showServerForm(RemoteStore.Server existing, final int index) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, dp(8), pad, dp(4));

        final RadioGroup rg = new RadioGroup(this);
        RadioButton smb = new RadioButton(this);
        smb.setId(1001);
        smb.setText("SMB（Windows 共享、NAS）");
        RadioButton dav = new RadioButton(this);
        dav.setId(1002);
        dav.setText("WebDAV");
        rg.addView(smb);
        rg.addView(dav);
        box.addView(rg);

        final EditText host = new EditText(this);
        host.setHint("SMB：地址/共享名，如 192.168.1.10/我的共享；WebDAV：https://域名/目录");
        host.setSingleLine(false);
        box.addView(host);

        final EditText user = new EditText(this);
        user.setHint("用户名，可不填；使用微软账户的电脑可填邮箱地址");
        user.setSingleLine(true);
        box.addView(user);

        final EditText pass = new EditText(this);
        pass.setHint("密码，可留空");
        pass.setSingleLine(true);
        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(pass);

        TextView tip = new TextView(this);
        tip.setTextSize(13);
        tip.setText("SMB 需写成 地址/共享名，例如 192.168.1.10/我的共享，共享名就是电脑上右键共享文件夹时看到的名称。用户名与密码可留空，按匿名访问。WebDAV 需填写到目录。");
        tip.setFocusable(true);
        box.addView(tip);

        if (existing != null) {
            rg.check(existing.type == 1 ? 1002 : 1001);
            host.setText(existing.host);
            user.setText(existing.user);
            pass.setText(existing.pass);
        } else {
            rg.check(1001);
        }

        new AlertDialog.Builder(this)
                .setTitle(existing == null ? "添加服务器" : "编辑服务器")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    String h = host.getText().toString().trim();
                    if (h.isEmpty()) {
                        Toast.makeText(this, "地址不能为空", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    RemoteStore.Server s = new RemoteStore.Server();
                    s.type = rg.getCheckedRadioButtonId() == 1002 ? 1 : 0;
                    s.host = h;
                    s.user = user.getText().toString().trim();
                    s.pass = pass.getText().toString();
                    RemoteStore rs = new RemoteStore(this);
                    if (index >= 0) {
                        rs.update(index, s);
                    } else {
                        rs.add(s);
                    }
                    openServer(s);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmClearOcr() {
        final int pages = ImageStore.countOcr(this);
        final long size = ImageStore.sizeOcr(this);
        if (pages <= 0) {
            new AlertDialog.Builder(this)
                    .setTitle("清除已识别图书")
                    .setMessage("当前没有可清除的识别结果")
                    .setPositiveButton("关闭", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清除已识别图书")
                .setMessage("当前有 " + pages + " 页识别结果，占用 " + CacheStore.human(size)
                        + "。清除后这些书需重新识别；书籍、封面、阅读进度与书签不受影响。")
                .setPositiveButton("清除", (d, w) -> {
                    int n = ImageStore.clearOcr(this);
                    Toast.makeText(this, "已清除 " + n + " 页识别结果，相关书籍下次打开时将重新识别",
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmClearCache() {
        final long size = CacheStore.size(this);
        new AlertDialog.Builder(this)
                .setTitle("清除缓存")
                .setMessage("现在缓存占 " + CacheStore.human(size) + "。清掉以后网络书库里的书下次打开要重新下载，书库里记录的不会丢。")
                .setPositiveButton("清除", (d, w) -> {
                    long freed = CacheStore.clear(this);
                    Toast.makeText(this, "已清除 " + CacheStore.human(freed), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 分类与多选

    private void updateCategoryButton() {
        Button b = findViewById(R.id.btnCategory);
        b.setText(filterCat.isEmpty() ? "全部分类" : "分类：" + filterCat);
        b.setContentDescription(filterCat.isEmpty() ? "分类" : "分类 " + filterCat);
    }

    private void pickCategory() {
        final List<String> cs = cats.list();
        String[] opts = new String[cs.size() + 3];
        opts[0] = "全部书籍";
        for (int i = 0; i < cs.size(); i++) opts[i + 1] = "分类：" + cs.get(i);
        opts[cs.size() + 1] = "新建分类…";
        opts[cs.size() + 2] = "管理分类…";
        new AlertDialog.Builder(this)
                .setTitle("分类")
                .setItems(opts, (d, w) -> {
                    if (w == 0) {
                        filterCat = "";
                        updateCategoryButton();
                        reload();
                        Toast.makeText(this, "显示全部书籍", Toast.LENGTH_SHORT).show();
                    } else if (w == opts.length - 2) {
                        askNewCategory(null);
                    } else if (w == opts.length - 1) {
                        manageCategories();
                    } else {
                        filterCat = cs.get(w - 1);
                        updateCategoryButton();
                        reload();
                        Toast.makeText(this, items.isEmpty() ? "分类 " + filterCat + " 内暂无书籍"
                                : "分类 " + filterCat + "，共 " + items.size() + " 本",
                                Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 新建分类；建完如果有待移动的选中书就移过去 */
    private void askNewCategory(Runnable after) {
        EditText et = new EditText(this);
        et.setHint("分类名称");
        et.setContentDescription("输入新分类的名称");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, dp(6), pad, 0);
        box.addView(et);
        new AlertDialog.Builder(this)
                .setTitle("新建分类")
                .setView(box)
                .setPositiveButton("创建", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) {
                        Toast.makeText(this, "名称为空，未创建", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    cats.add(name);
                    if (selecting && !sel.isEmpty()) {
                        final int moved = sel.size();
                        for (String uri : sel) cats.setCategory(uri, name);
                        exitMulti();
                        reload();
                        Toast.makeText(this, "已创建分类「" + name + "」，移入 " + moved + " 本",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Toast.makeText(this, "已创建分类「" + name, Toast.LENGTH_SHORT).show();
                    if (after != null) after.run();
                    else {
                        filterCat = name;
                        updateCategoryButton();
                        reload();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void manageCategories() {
        final List<String> cs = cats.list();
        if (cs.isEmpty()) {
            Toast.makeText(this, "暂无分类，请先创建", Toast.LENGTH_SHORT).show();
            askNewCategory(null);
            return;
        }
        String[] opts = new String[cs.size()];
        for (int i = 0; i < cs.size(); i++) opts[i] = cs.get(i);
        new AlertDialog.Builder(this)
                .setTitle("管理分类，点选可删除")
                .setItems(opts, (d, w) -> {
                    final String name = cs.get(w);
                    new AlertDialog.Builder(this)
                            .setTitle("删除分类 " + name)
                            .setMessage("删除分类后，其中的书将回到未分类")
                            .setPositiveButton("删除", (dd, ww) -> {
                                cats.removeCategory(name);
                                if (filterCat.equals(name)) filterCat = "";
                                updateCategoryButton();
                                reload();
                                Toast.makeText(this, "已删除分类 " + name, Toast.LENGTH_SHORT).show();
                            })
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void enterMulti(String uri) {
        selecting = true;
        sel.clear();
        sel.add(uri);
        actionBar.setVisibility(View.VISIBLE);
        adapter.notifyDataSetChanged();
    }

    private void toggleSelect(String uri) {
        if (sel.contains(uri)) sel.remove(uri);
        else sel.add(uri);
        if (sel.isEmpty()) {
            exitMulti();
            return;
        }
        adapter.notifyDataSetChanged();
    }

    private void exitMulti() {
        selecting = false;
        sel.clear();
        actionBar.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void selectAll() {
        sel.clear();
        for (RecentStore.Item it : items) sel.add(it.uri);
        adapter.notifyDataSetChanged();
        Toast.makeText(this, "已选择 " + sel.size() + " 本", Toast.LENGTH_SHORT).show();
    }

    private void confirmDeleteSelected() {
        if (sel.isEmpty()) {
            Toast.makeText(this, "未选择书籍", Toast.LENGTH_SHORT).show();
            return;
        }
        final int n = sel.size();
        new AlertDialog.Builder(this)
                .setTitle("删除选中的 " + n + " 本")
                .setMessage("仅移除记录，不删除原文件")
                .setPositiveButton("删除", (d, w) -> {
                    for (String uri : sel) {
                        store.remove(uri);
                        cats.setCategory(uri, "");
                    }
                    exitMulti();
                    reload();
                    Toast.makeText(this, "已从书库移除 " + n + " 本", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 单本移分类，给转子操作用 */
    private void moveOne(final RecentStore.Item it) {
        final List<String> cs = cats.list();
        String[] opts = new String[cs.size() + 2];
        for (int i = 0; i < cs.size(); i++) opts[i] = cs.get(i);
        opts[cs.size()] = "新建分类…";
        opts[cs.size() + 1] = "移到未分类";
        new AlertDialog.Builder(this)
                .setTitle("将《" + it.title + "》移到")
                .setItems(opts, (d, w) -> {
                    if (w == opts.length - 2) {
                        askNewCategory(null);
                        return;
                    }
                    if (w == opts.length - 1) {
                        cats.setCategory(it.uri, "");
                        reload();
                        Toast.makeText(this, "已移到未分类", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    cats.setCategory(it.uri, cs.get(w));
                    reload();
                    Toast.makeText(this, "已移到分类 " + cs.get(w), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickMoveTarget() {
        if (sel.isEmpty()) {
            Toast.makeText(this, "未选择书籍", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<String> cs = cats.list();
        String[] opts = new String[cs.size() + 2];
        for (int i = 0; i < cs.size(); i++) opts[i] = cs.get(i);
        opts[cs.size()] = "新建分类…";
        opts[cs.size() + 1] = "移到未分类";
        new AlertDialog.Builder(this)
                .setTitle("把选中的 " + sel.size() + " 本移到")
                .setItems(opts, (d, w) -> {
                    if (w == opts.length - 2) {
                        askNewCategory(null);
                        return;
                    }
                    if (w == opts.length - 1) {
                        for (String uri : sel) cats.setCategory(uri, "");
                        exitMulti();
                        reload();
                        Toast.makeText(this, "已移到未分类", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final String name = cs.get(w);
                    for (String uri : sel) cats.setCategory(uri, name);
                    exitMulti();
                    reload();
                    Toast.makeText(this, "已移到分类 " + name + "，共 " + cs.size() + " 个分类可用",
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private class BookAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            ImageView iv;
            TextView tv;
            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
                iv = (ImageView) row.getChildAt(0);
                tv = (TextView) row.getChildAt(1);
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(dp(10), dp(10), dp(10), dp(10));
                iv = new ImageView(MainActivity.this);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(76));
                lp.rightMargin = dp(14);
                iv.setLayoutParams(lp);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setFocusable(false);
                iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(iv);
                tv = new TextView(MainActivity.this);
                tv.setTextSize(17);
                tv.setFocusable(false);
                tv.setLayoutParams(new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(tv);
            }
            RecentStore.Item it = items.get(position);
            String cat = cats.categoryOf(it.uri);
            String line2 = it.format + (it.percent > 0 ? "　已读 " + it.percent + "%" : "")
                    + (cat.isEmpty() ? "" : "　分类：" + cat);
            boolean picked = selecting && sel.contains(it.uri);
            tv.setText((picked ? "已选中　" : "") + it.title + "\n" + line2);
            final RecentStore.Item rowItem = it;
            A11y.attach(row, null,
                    A11y.act(A11y.MOVE_CATEGORY, "移到分类", () -> moveOne(rowItem)),
                    A11y.act(A11y.DELETE_BOOK, "从书库删除", () -> confirmRemove(rowItem)));

            Bitmap bmp = null;
            if (it.cover != null && !it.cover.isEmpty()) {
                bmp = imageStore.load(it.cover, dp(56) * 2, dp(76) * 2);
            }
            if (bmp != null) {
                iv.setImageBitmap(bmp);
                iv.setVisibility(View.VISIBLE);
            } else {
                iv.setImageDrawable(null);
                iv.setVisibility(View.GONE);
            }
            row.setClickable(true);
            row.setOnClickListener(v -> {
                if (selecting) {
                    toggleSelect(it.uri);
                } else {
                    openBook(Uri.parse(it.uri), it.para);
                }
            });
            row.setOnLongClickListener(v -> {
                if (selecting) {
                    toggleSelect(it.uri);
                } else {
                    enterMulti(it.uri);
                }
                return true;
            });
            row.setContentDescription(it.title + "，" + it.format + " 格式"
                    + (it.percent > 0 ? "，已读 " + it.percent + "%" : "")
                    + (cat.isEmpty() ? "" : "，分类 " + cat)
                    + (picked ? "，已选中" : ""));
            return row;
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
