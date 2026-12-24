package com.zz.reader.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 赞赏作者：微信赞赏码与支付宝收款码各一张静态图片，本机存放、不联网。
 * 两张码分别用带文字的按钮打开放大视图，读屏能念出按钮名与图片说明；
 * 放大视图点空白处或按「关闭」即可退出，不影响阅读状态。
 */
public class Donate {

    /** 与桌面端两款软件共用的同一段声明，措辞保持一致 */
    static final String DISCLAIMER =
            "本软件免费开放使用。赞赏纯属自愿，不解锁任何功能，也不提供服务承诺。"
                    + "您的支持，是持续维护更新的动力。";

    public static void show(final Activity act) {
        if (act == null || act.isFinishing()) return;
        int pad = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16,
                act.getResources().getDisplayMetrics());

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView tv = new TextView(act);
        tv.setText(DISCLAIMER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        // 可聚焦、可长按选择：读屏焦点能落到这段声明上逐字朗读
        tv.setFocusable(true);
        tv.setTextIsSelectable(true);
        root.addView(tv, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        addButton(root, act, "微信赞赏码", pad, () -> showQr(act, "微信赞赏码",
                R.drawable.donate_wechat, "微信赞赏码图片。请用另一台手机的微信扫一扫识别，或让人帮忙扫码。"));

        addButton(root, act, "支付宝收款码", pad, () -> showQr(act, "支付宝收款码",
                R.drawable.donate_alipay, "支付宝收款码图片。请用另一台手机的支付宝扫一扫识别，或让人帮忙扫码。"));

        TextView tip = new TextView(act);
        tip.setText("两条码都是应用内自带的静态图片，不联网、不上传任何信息。"
                + "打开后可以看到整张码，找家人朋友用手机扫一下即可。");
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        int gap = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8,
                act.getResources().getDisplayMetrics());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = gap;
        root.addView(tip, lp);

        ScrollView sv = new ScrollView(act);
        sv.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(act)
                .setTitle("赞赏作者")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .show();
    }

    private static void addButton(LinearLayout root, final Activity act, String label,
                                  int pad, Runnable onClick) {
        android.widget.Button b = new android.widget.Button(act);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        root.addView(b, lp);
    }

    private static void showQr(final Activity act, String title, int res, String desc) {
        if (act == null || act.isFinishing()) return;
        ImageView iv = new ImageView(act);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setImageResource(res);
        iv.setContentDescription(desc);
        iv.setFocusable(true);

        ScrollView sv = new ScrollView(act);
        sv.addView(iv, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(act)
                .setTitle(title)
                .setView(sv)
                .setNegativeButton("关闭", null)
                .show();
    }
}
