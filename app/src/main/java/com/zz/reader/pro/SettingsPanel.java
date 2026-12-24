package com.zz.reader.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.zz.reader.pro.core.PageStyle;

/**
 * 阅读设置面板（对应 Kindle 的 Aa 面板）：文字、布局、外观、朗读、文件五组。
 * 所有控件都是带文字的原生按钮，读屏能念出名字和当前值。
 */
public class SettingsPanel {

    public interface Callback {
        /** 只影响配色这类不改排版的变化 */
        void onThemeChanged();

        /** 影响排版，需要重新分页 */
        void onLayoutChanged();

        /** 当前这本书的 TXT 编码 */
        String encoding();

        /** 换编码后会按新编码重新读一遍文件 */
        void setEncoding(String v);

        /** 发起整本云端精解析（只有 PDF 有这一步） */
        void onCloudDoc();

        /** 换过语音引擎，朗读实例需要按新引擎重建 */
        void onTtsEngineChanged();
    }

    private final Activity act;
    private final PageStyle s;
    private final Prefs prefs;
    private final Callback cb;

    private SettingsPanel(Activity act, PageStyle s, Prefs prefs, Callback cb) {
        this.act = act;
        this.s = s;
        this.prefs = prefs;
        this.cb = cb;
    }

    private AlertDialog dlg;

    public static void show(Activity act, PageStyle style, Prefs prefs, Callback cb) {
        SettingsPanel p = new SettingsPanel(act, style, prefs, cb);
        p.dlg = p.build();
        p.dlg.show();
    }

    private AlertDialog build() {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        root.setPadding(pad, pad, pad, dp(8));

        // ---- 文字
        header(root, "文字");
        numberRow(root, "字号", () -> s.textSizeSp + " 号", 14, 40, 1,
                () -> s.textSizeSp, v -> s.textSizeSp = v);
        numberRow(root, "行距", () -> String.format(java.util.Locale.CHINA, "%.1f 倍", s.lineMult),
                10, 24, 1, () -> Math.round(s.lineMult * 10), v -> s.lineMult = v / 10f);
        numberRow(root, "段落间距", () -> s.paraSpacingDp + " 点", 0, 24, 2,
                () -> s.paraSpacingDp, v -> s.paraSpacingDp = v);
        numberRow(root, "首行缩进", () -> s.indentChars == 0 ? "不缩进" : s.indentChars + " 个字",
                0, 2, 1, () -> s.indentChars, v -> s.indentChars = v);
        switchRow(root, "字体", () -> fontName(),
                () -> s.fontFamily = (s.fontFamily + 1) % 3);
        switchRow(root, "字重", () -> s.bold ? "加粗" : "正常",
                () -> s.bold = !s.bold);

        // ---- 布局
        header(root, "朗读");
        switchRow(root, "后台朗读", () -> s.bgSpeak ? "开启" : "关闭",
                () -> s.bgSpeak = !s.bgSpeak);
        note(root, "后台朗读：开启后切换至后台或锁屏时朗读继续，通知栏显示朗读状态。"
                + "朗读导航：朗读期间显示导航按钮，可在按句与按段之间切换。"
                + "朗读所用引擎在本面板“语音引擎”项中选择，默认跟随系统；读屏语音库请在本机读屏软件中切换。");
        header(root, "布局");
        numberRow(root, "左右页边距", () -> s.marginHorizontalDp + " 点", 6, 40, 2,
                () -> s.marginHorizontalDp, v -> s.marginHorizontalDp = v);
        switchRow(root, "对齐方式", () -> s.justify ? "两端对齐" : "左对齐",
                () -> s.justify = !s.justify);
        note(root, "连续滚动：开启后全书连续排列，朗读可跨页连续进行，左右滑动翻页不再生效。"
                + "如需保留翻页，请关闭此项，改用工具栏朗读按钮。");
        switchRow(root, "连续滚动",
                () -> s.continuousScroll ? "开启" : "关闭",
                () -> s.continuousScroll = !s.continuousScroll);
        switchRow(root, "页眉（书名章节）", () -> s.showHeader ? "显示" : "隐藏",
                () -> s.showHeader = !s.showHeader);
        switchRow(root, "页脚（页码进度）", () -> s.showFooter ? "显示" : "隐藏",
                () -> s.showFooter = !s.showFooter);
        switchRow(root, "顶部进度细线", () -> s.showProgressBar ? "显示" : "隐藏",
                () -> s.showProgressBar = !s.showProgressBar);

        // ---- 外观
        header(root, "外观");
        switchRow(root, "主题配色", () -> themeName(), () -> {
            s.theme = (s.theme + 1) % 6;
            prefs.save(s);
            cb.onThemeChanged();
        });
        switchRow(root, "念到页末自动翻页",
                () -> s.autoTurnOnFocus ? "开启" : "关闭",
                () -> {
                    s.autoTurnOnFocus = !s.autoTurnOnFocus;
                    // 记下这是用户自己设的，升级迁移不再改动它
                    act.getSharedPreferences("reader_prefs_pro", android.content.Context.MODE_PRIVATE)
                            .edit().putBoolean("auto_turn_focus_set", true).apply();
                });
        switchRow(root, "翻页动画", () -> s.pageAnim == 0 ? "无动画" : "淡入",
                () -> s.pageAnim = s.pageAnim == 0 ? 1 : 0);

        // ---- 朗读
        header(root, "朗读");
        button(root, "语音引擎：" + TtsEngines.currentLabel(act), this::pickTtsEngine);
        note(root, "默认跟随系统语音库。可在本应用内改用其他已安装的引擎，只影响本应用的朗读，不改动系统的默认语音设置。");
        numberRow(root, "朗读语速", () -> String.format(java.util.Locale.CHINA, "%.1f 倍", s.ttsSpeed),
                5, 100, 5, () -> Math.round(s.ttsSpeed * 10), v -> s.ttsSpeed = v / 10f);
        switchRow(root, "改排版时提示", () -> prefs.layoutHint() ? "开启" : "关闭",
                () -> prefs.setLayoutHint(!prefs.layoutHint()));
        switchRow(root, "自动朗读并隐藏工具栏", () -> s.autoSpeak ? "开启" : "关闭",
                () -> s.autoSpeak = !s.autoSpeak);
        switchRow(root, "音量键朗读导航", () -> s.volumeTurn ? "开启" : "关闭",
                () -> s.volumeTurn = !s.volumeTurn);
        switchRow(root, "阅读时屏幕常亮", () -> s.keepScreenOn ? "开启" : "关闭",
                () -> s.keepScreenOn = !s.keepScreenOn);

        // ---- 文件
        header(root, "文件");
        switchRow(root, "跳过图片内文字", () -> s.skipImgText ? "开启" : "关闭",
                () -> s.skipImgText = !s.skipImgText);
        note(root, "开启后，版面分析判定为图片的区块（网页截图、软件界面、整版广告）里识别出的零碎文字不计入正文。"
                + "若某页的插图里确有需要朗读的文字，可临时关闭此项。");
        switchRow(root, "文字层校对（PDF 逐页重新识别）", () -> s.ocrProof ? "开启" : "关闭",
                () -> s.ocrProof = !s.ocrProof);
        note(root, "提示：文字版 PDF 的文字层可能带有错字，打开后每页会重新识别，以识别结果为准，首次较慢。");
        button(root, "整本云端精解析（PDF）", cb::onCloudDoc);
        note(root, "整本交给百度文档解析，按页扣额度；中途退出下次进来接着查，不会重复交。");
        switchRow(root, "TXT 文字编码", cb::encoding, () -> {
            String[] all = Prefs.ENCODINGS;
            String cur = cb.encoding();
            int idx = 0;
            for (int i = 0; i < all.length; i++) {
                if (all[i].equals(cur)) {
                    idx = i;
                    break;
                }
            }
            cb.setEncoding(all[(idx + 1) % all.length]);
        });

        // ---- 帮助与反馈
        header(root, "帮助与反馈");
        button(root, "赞赏作者（微信 / 支付宝）", () -> Donate.show(act));
        button(root, "问题反馈（发送邮件）", () -> Feedback.send(act));
        note(root, "打开系统邮件应用，收件人、主题与模板已预填，补充问题描述后即可发送。");

        ScrollView sv = new ScrollView(act);
        sv.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final PageStyle snapshot = s.copy();
        return new AlertDialog.Builder(act)
                .setTitle("阅读设置")
                .setView(sv)
                .setPositiveButton("完成", (d, w) -> {
                    prefs.save(s);
                    cb.onLayoutChanged();
                })
                .setNegativeButton("取消", (d, w) -> {
                    s.copyFrom(snapshot);
                    prefs.save(s);
                    cb.onThemeChanged();
                    cb.onLayoutChanged();
                })
                .create();
    }

    /** 选语音引擎：跟随系统 + 本机已装的各个引擎 */
    private void pickTtsEngine() {
        java.util.List<TtsEngines.Engine> all = TtsEngines.list(act);
        String cur = prefs.ttsEngine();
        String[] items = new String[all.size() + 1];
        items[0] = cur.isEmpty() ? "跟随系统（当前）" : "跟随系统";
        int checked = 0;
        for (int i = 0; i < all.size(); i++) {
            TtsEngines.Engine e = all.get(i);
            StringBuilder sb = new StringBuilder(e.label);
            if (e.isDefault) sb.append("（系统默认）");
            if (e.pkg.equals(cur)) {
                sb.append("（当前）");
                checked = i + 1;
            }
            items[i + 1] = sb.toString();
        }
        new AlertDialog.Builder(act)
                .setTitle("语音引擎")
                .setSingleChoiceItems(items, checked, (d, which) -> {
                    prefs.setTtsEngine(which == 0 ? "" : all.get(which - 1).pkg);
                    d.dismiss();
                    cb.onTtsEngineChanged();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String fontName() {
        if (s.fontFamily == PageStyle.FONT_SERIF) return "衬线（宋体风格）";
        if (s.fontFamily == PageStyle.FONT_MONO) return "等宽";
        return "无衬线（黑体风格）";
    }

    private String themeName() {
        switch (s.theme) {
            case PageStyle.THEME_SEPIA:
                return "护眼米黄";
            case PageStyle.THEME_GREEN:
                return "浅绿护眼";
            case PageStyle.THEME_DARK:
                return "深色";
            case PageStyle.THEME_BLACK:
                return "纯黑";
            case PageStyle.THEME_CONTRAST:
                return "黑底黄字高对比";
            default:
                return "白底黑字";
        }
    }

    /** 一个可点的按钮条目 */
    private void button(LinearLayout parent, String text, Runnable click) {
        Button b = new Button(act);
        b.setText(text);
        b.setMinHeight(dp(52));
        b.setOnClickListener(v -> {
            // 先关掉设置面板，免得新弹窗压在它上面，读屏摸不到
            if (dlg != null) try { dlg.dismiss(); } catch (Throwable ignore) {}
            click.run();
        });
        parent.addView(b);
    }

    /** 一行说明文字，读屏能读到 */
    private void note(LinearLayout parent, String text) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setFocusable(true);
        tv.setContentDescription(text);
        tv.setPadding(0, dp(8), 0, dp(4));
        tv.setAlpha(0.8f);
        parent.addView(tv);
    }

    private void header(LinearLayout parent, String text) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextSize(17);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setFocusable(true);
        tv.setContentDescription(text);
        tv.setPadding(0, dp(14), 0, dp(4));
        parent.addView(tv);
    }

    /** 数值型设置：一行里放标签、减号、加号，点按一次改一档 */
    private void numberRow(LinearLayout parent, String label, ValueText valueText,
                           final int min, final int max, final int step,
                           IntGetter getter, IntSetter setter) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(3), 0, dp(3));

        final TextView tv = new TextView(act);
        tv.setTextSize(15);
        tv.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tv.setLayoutParams(lp);
        tv.setText(label + "：" + valueText.get());
        tv.setContentDescription(label + "，当前 " + valueText.get());

        Button minus = new Button(act);
        minus.setText("－");
        minus.setTextSize(16);
        minus.setMinWidth(dp(62));
        minus.setMinHeight(dp(52));
        minus.setContentDescription(label + " 减小");

        Button plus = new Button(act);
        plus.setText("＋");
        plus.setTextSize(16);
        plus.setMinWidth(dp(62));
        plus.setMinHeight(dp(52));
        plus.setContentDescription(label + " 增大");

        minus.setOnClickListener(v -> {
            int nv = Math.max(min, getter.get() - step);
            setter.set(nv);
            prefs.save(s);
            tv.setText(label + "：" + valueText.get());
            tv.setContentDescription(label + "，当前 " + valueText.get());
            tv.announceForAccessibility(label + " " + valueText.get());
        });
        plus.setOnClickListener(v -> {
            int nv = Math.min(max, getter.get() + step);
            setter.set(nv);
            prefs.save(s);
            tv.setText(label + "：" + valueText.get());
            tv.setContentDescription(label + "，当前 " + valueText.get());
            tv.announceForAccessibility(label + " " + valueText.get());
        });

        row.addView(tv);
        row.addView(minus);
        row.addView(plus);
        parent.addView(row);
    }

    /** 开关或循环切换型设置：整行一个按钮，点一下换到下一个值 */
    private void switchRow(LinearLayout parent, String label, ValueText valueText, final Runnable action) {
        Button btn = new Button(act);
        btn.setAllCaps(false);
        btn.setTextSize(15);
        btn.setMinHeight(dp(56));
        btn.setText(label + "：" + valueText.get());
        btn.setContentDescription(label + "，当前 " + valueText.get());
        btn.setOnClickListener(v -> {
            action.run();
            // 开关类设置点一下立即落盘，避免关闭面板后又被旧值覆盖
            prefs.save(s);
            btn.setText(label + "：" + valueText.get());
            btn.setContentDescription(label + "，当前 " + valueText.get());
            btn.announceForAccessibility(label + " " + valueText.get());
        });
        parent.addView(btn);
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                act.getResources().getDisplayMetrics()));
    }

    private interface ValueText {
        String get();
    }

    private interface IntGetter {
        int get();
    }

    private interface IntSetter {
        void set(int v);
    }
}
