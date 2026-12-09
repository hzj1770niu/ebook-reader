package com.zz.reader.pro;

import android.content.Context;
import android.content.SharedPreferences;

import com.zz.reader.pro.core.PageStyle;

import java.util.ArrayList;
import java.util.List;

/** 全部阅读设置在本地保存，退出应用、换书都沿用 */
public class Prefs {

    private static final String NAME = "reader_prefs_pro";

    private final SharedPreferences sp;

    private static SharedPreferences sp0(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    private final Context ctx;

    public Prefs(Context c) {
        ctx = c;
        // 3.1 起主线改成连续滚动：升级时强制切一次，页末哨兵默认关（它只在分页模式里用）
        if (!sp0(c).getBoolean("flow_forced", false)) {
            // 连续滚动默认关闭，正常翻页不受影响；用户自行开启过的保持一致
            sp0(c).edit()
                    .putBoolean("auto_turn_focus", true)
                    .putBoolean("flow_forced", true).apply();
        }
        // 10.54：此前升级逻辑把页末自动翻页写过关闭，导致读屏连读时翻不了页；
        // 用户自己设过开关的保持原样，其余恢复为开启
        if (!sp0(c).getBoolean("auto_turn_migrated", false)) {
            boolean userSet = sp0(c).getBoolean("auto_turn_focus_set", false);
            sp0(c).edit()
                    .putBoolean("auto_turn_focus", userSet ? sp0(c).getBoolean("auto_turn_focus", true) : true)
                    .putBoolean("auto_turn_migrated", true).apply();
        }

        if (!sp0(c).getBoolean("paged_forced", false)) {
            sp0(c).edit().putBoolean("continuous", false)
                    .putBoolean("paged_forced", true).apply();
        }
        // 已有设置一律以用户选择为准；全新安装、卸载重装、清除数据后默认为关闭
        sp = c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    private static boolean isA11yOn(Context c) {
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            c.getApplicationContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
            return am != null && am.isTouchExplorationEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    public PageStyle style() {
        PageStyle s = new PageStyle();
        s.textSizeSp = get("font_size", 20);
        s.lineMult = sp.getInt("line_mult", 155) / 100f;
        s.paraSpacingDp = get("para_spacing", 10);
        s.indentChars = get("indent", 2);
        s.marginHorizontalDp = get("margin_h", 18);
        s.fontFamily = get("font_family", PageStyle.FONT_SANS);
        s.bold = sp.getBoolean("bold", false);
        s.justify = sp.getBoolean("justify", true);
        s.theme = get("theme", PageStyle.THEME_WHITE);
        s.showHeader = sp.getBoolean("show_header", true);
        s.showFooter = sp.getBoolean("show_footer", true);
        s.continuousScroll = sp.getBoolean("continuous", false);
        s.autoTurnOnFocus = sp.getBoolean("auto_turn_focus", true);
        s.pageAnim = get("page_anim", 1);
        s.volumeTurn = sp.getBoolean("volume_turn", true);
        s.autoSpeak = sp.getBoolean("auto_speak", false);
        s.keepScreenOn = sp.getBoolean("keep_screen_on", false);
        s.showProgressBar = sp.getBoolean("show_progress", true);
        s.ttsSpeed = sp.getInt("tts_speed", 100) / 100f;
        s.ocrProof = sp.getBoolean("ocr_proof", false);
        s.skipImgText = sp.getBoolean("skip_img_text", true);
        s.bgSpeak = sp.getBoolean("bg_speak", true);
        s.bgOcr = sp.getBoolean("bg_ocr", true);
        return s;
    }

    public void save(PageStyle s) {
        sp.edit()
                .putInt("font_size", s.textSizeSp)
                .putInt("line_mult", Math.round(s.lineMult * 100))
                .putInt("para_spacing", s.paraSpacingDp)
                .putInt("indent", s.indentChars)
                .putInt("margin_h", s.marginHorizontalDp)
                .putInt("font_family", s.fontFamily)
                .putBoolean("bold", s.bold)
                .putBoolean("justify", s.justify)
                .putInt("theme", s.theme)
                .putBoolean("show_header", s.showHeader)
                .putBoolean("show_footer", s.showFooter)
                .putBoolean("continuous", s.continuousScroll)
                .putBoolean("auto_turn_focus", s.autoTurnOnFocus)
                .putBoolean("auto_turn_focus", s.autoTurnOnFocus)
                .putInt("page_anim", s.pageAnim)
                .putBoolean("volume_turn", s.volumeTurn)
                .putBoolean("auto_speak", s.autoSpeak)
                .putBoolean("keep_screen_on", s.keepScreenOn)
                .putBoolean("show_progress", s.showProgressBar)
                .putInt("tts_speed", Math.round(s.ttsSpeed * 100))
                .putBoolean("ocr_proof", s.ocrProof)
                .putBoolean("skip_img_text", s.skipImgText)
                .putBoolean("bg_speak", s.bgSpeak)
                .putBoolean("bg_ocr", s.bgOcr)
                .apply();
    }

    /** 读屏在用时，默认走连续流（读屏可以一路连续听下去）；关掉读屏默认走分页 */
    private boolean touchExplorationOn() {
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            ctx.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE);
            return am != null && am.isTouchExplorationEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private int get(String key, int def) {
        return sp.getInt(key, def);
    }

    public String encodingChoice() {
        return sp.getString("encoding", "自动检测");
    }

    public boolean ocrBg() {
        return sp.getBoolean("bg_ocr", true);
    }

    public void setOcrBg(boolean v) {
        sp.edit().putBoolean("bg_ocr", v).apply();
    }

    public boolean autoUpdate() {
        return sp.getBoolean("auto_update", true);
    }

    public boolean proofOcr() {
        return sp.getBoolean("ocr_proof", false);
    }

    /** 启动时自动检查更新，默认开 */
    public boolean autoCheckUpdate() {
        return sp.getBoolean("auto_update", true);
    }

    public void setAutoCheckUpdate(boolean v) {
        sp.edit().putBoolean("auto_update", v).apply();
    }

    /** 扫描版 PDF 识别出的书名，按文件路径记下来，下次打开直接用它 */
    public String pdfTitle(String path) {
        if (path == null) return "";
        return sp.getString("pdf_title_" + Math.abs(path.hashCode()), "");
    }

    public void setPdfTitle(String path, String title) {
        if (path == null) return;
        sp.edit().putString("pdf_title_" + Math.abs(path.hashCode()),
                title == null ? "" : title).apply();
    }

    /** 改排版时是否念一句“正在排版”，默认开 */
    public boolean layoutHint() {
        return sp.getBoolean("layout_hint", true);
    }

    public void setLayoutHint(boolean v) {
        sp.edit().putBoolean("layout_hint", v).apply();
    }

    /** 朗读所用语音引擎包名；空字符串表示跟随系统默认 */
    public String ttsEngine() {
        String v = sp.getString("tts_engine", "");
        return v == null ? "" : v;
    }

    public void setTtsEngine(String pkg) {
        sp.edit().putString("tts_engine", pkg == null ? "" : pkg).apply();
    }

    /** 在线语音（微软）：联网时优先使用，断网或失败自动回退系统语音 */
    public boolean ttsOnline() {
        return sp.getBoolean("tts_online", false);
    }

    public void setTtsOnline(boolean v) {
        sp.edit().putBoolean("tts_online", v).apply();
    }

    /** 在线语音源：auto 微软优先、失败改用百度；ms 只用微软；bd 只用百度 */
    public String ttsSource() {
        String v = sp.getString("tts_source", "auto");
        return v == null ? "auto" : v;
    }

    public void setTtsSource(String v) {
        sp.edit().putString("tts_source", v).apply();
    }

    /** 在线语音音色 id；空字符串表示默认晓晓 */
    public String ttsVoice() {
        String v = sp.getString("tts_voice", "");
        return v == null ? "" : v;
    }

    public void setTtsVoice(String id) {
        sp.edit().putString("tts_voice", id == null ? "" : id).apply();
    }

    /** 书库排序：0 按最近打开，1 按名称，2 按加入先后 */
    public int sortMode() {
        return sp.getInt("sort_mode", 0);
    }

    public void setSortMode(int v) {
        sp.edit().putInt("sort_mode", v).apply();
    }

    /** 打开文档时是否写进书库，默认是 */
    public boolean addToLibrary() {
        return sp.getBoolean("add_to_library", true);
    }

    public void setAddToLibrary(boolean v) {
        sp.edit().putBoolean("add_to_library", v).apply();
    }

    /** 上次检查更新的时间，用来做六小时节流 */
    public long lastUpdateCheck() {
        return sp.getLong("last_update_check", 0L);
    }

    public void setLastUpdateCheck(long t) {
        sp.edit().putLong("last_update_check", t).apply();
    }

    public void setEncodingChoice(String v) {
        sp.edit().putString("encoding", v).apply();
    }

    /** 每本书自己的编码记忆；没设过就自动检测 */
    public String encodingFor(String bookKey) {
        return sp.getString("enc:" + bookKey, "自动检测");
    }

    public void setEncodingFor(String bookKey, String v) {
        sp.edit().putString("enc:" + bookKey, v).apply();
    }

    public static final String[] ENCODINGS =
            {"自动检测", "UTF-8", "GB18030", "GBK", "BIG5", "UTF-16LE", "UTF-16BE"};

    public List<String> themes() {
        List<String> l = new ArrayList<>();
        l.add("白底黑字");
        l.add("护眼米黄");
        l.add("浅绿护眼");
        l.add("深色");
        l.add("纯黑");
        l.add("黑底黄字高对比");
        return l;
    }

    // ---- 在线识别（使用者自己填的 Key，只存在本机） ----

    public String onlineAk() {
        return sp.getString("online_ak", "");
    }

    public void setOnlineAk(String v) {
        sp.edit().putString("online_ak", v == null ? "" : v.trim()).apply();
    }

    public String onlineSk() {
        return sp.getString("online_sk", "");
    }

    public void setOnlineSk(String v) {
        sp.edit().putString("online_sk", v == null ? "" : v.trim()).apply();
    }

    public boolean onlineEnabled() {
        return sp.getBoolean("online_enabled", false);
    }

    public void setOnlineEnabled(boolean on) {
        sp.edit().putBoolean("online_enabled", on).apply();
    }

    /** 本月已经用了几次在线识别，跨月自动归零，只在本机记账 */
    public int onlineUsed() {
        return onlineUsedThisMonth();
    }

    /** 手动校准：把本机记账改成指定数，用于跟控制台对齐 */
    public void setOnlineUsed(int n) {
        int v = n < 0 ? 0 : n;
        sp.edit().putString("online_ym", ym()).putInt("online_used", v).apply();
    }

    /** 百度说过本月次数用完（错误码 17）就把在线锁到月底，跨月自动解除；也能手动取消 */
    public boolean onlineQuotaOut() {
        return ym().equals(sp.getString("online_quota_ym", ""));
    }

    public void setOnlineQuotaOut(boolean out) {
        sp.edit().putString("online_quota_ym", out ? ym() : "").apply();
    }

    private static String ym() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        return c.get(java.util.Calendar.YEAR) + "-" + (c.get(java.util.Calendar.MONTH) + 1);
    }

    /** 本月已经用掉多少次在线识别；换月自动归零 */
    public int onlineUsedThisMonth() {
        String m = sp.getString("online_ym", "");
        if (!ym().equals(m)) {
            sp.edit().putString("online_ym", ym()).putInt("online_used", 0).apply();
            return 0;
        }
        return sp.getInt("online_used", 0);
    }

    public void bumpOnlineUsed() {
        int n = onlineUsedThisMonth() + 1;
        sp.edit().putString("online_ym", ym()).putInt("online_used", n).apply();
    }

    /** 拍照后先做图像清晰化再认字，默认开 */
    public boolean scanEnhance() {
        return sp.getBoolean("scan_enhance", true);
    }

    public void setScanEnhance(boolean on) {
        sp.edit().putBoolean("scan_enhance", on).apply();
    }

    public boolean scanAutoRead() {
        return sp.getBoolean("scan_auto_read", true);
    }

    public void setScanAutoRead(boolean on) {
        sp.edit().putBoolean("scan_auto_read", on).apply();
    }

    /** 滤掉每页都重复的水印（加微信、某某制作这类） */
    /** 跨页重复水印一律滤掉，不再给开关 */
    public boolean watermarkFilter() {
        return true;
    }

    public void setWatermarkFilter(boolean on) {
        sp.edit().putBoolean("watermark_filter", on).apply();
    }

    public boolean onlinePrecise() {
        return sp.getBoolean("online_precise", false);
    }

    public void setOnlinePrecise(boolean on) {
        sp.edit().putBoolean("online_precise", on).apply();
    }

    /** 含位置版：带坐标，能分栏。关掉只在读单栏书时才有意义 */
    public boolean onlineWithLoc() {
        return sp.getBoolean("online_with_loc", true);
    }

    public void setOnlineWithLoc(boolean on) {
        sp.edit().putBoolean("online_with_loc", on).apply();
    }

    /** 在线只负责认字和给行框，分栏、合行、接句仍然走本机那套版面规则 */
    public boolean onlineLocalLayout() {
        return sp.getBoolean("online_local_layout", false);
    }

    public void setOnlineLocalLayout(boolean on) {
        sp.edit().putBoolean("online_local_layout", on).apply();
    }

    public boolean onlineAll() {
        return sp.getBoolean("online_all", false);
    }

    public void setOnlineAll(boolean on) {
        sp.edit().putBoolean("online_all", on).apply();
    }
}
