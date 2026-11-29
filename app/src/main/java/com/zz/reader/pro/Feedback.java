package com.zz.reader.pro;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;

/**
 * 问题反馈：打开系统邮件应用，收件人、主题与模板预先填好。
 * 只依赖系统邮件客户端，不申请网络权限，也不上传任何内容。
 */
public class Feedback {

    public static final String ADDRESS = "hzj1770@icloud.com";
    private static final String SUBJECT = "电子书阅读器 问题反馈";

    public static void send(Activity act) {
        if (act == null) return;
        String body = buildBody(act);
        Uri mailto = Uri.parse("mailto:" + ADDRESS
                + "?subject=" + Uri.encode(SUBJECT)
                + "&body=" + Uri.encode(body));
        Intent it = new Intent(Intent.ACTION_SENDTO, mailto);
        try {
            act.startActivity(it);
            return;
        } catch (ActivityNotFoundException ignore) {
        }
        // 部分机型未注册 mailto 处理，退回通用发送界面，同样预填收件人
        Intent fallback = new Intent(Intent.ACTION_SEND);
        fallback.setType("text/plain");
        fallback.putExtra(Intent.EXTRA_EMAIL, new String[]{ADDRESS});
        fallback.putExtra(Intent.EXTRA_SUBJECT, SUBJECT);
        fallback.putExtra(Intent.EXTRA_TEXT, body);
        try {
            act.startActivity(Intent.createChooser(fallback, "选择邮件应用"));
        } catch (Throwable e) {
            Toast.makeText(act, "未找到可用的邮件应用，请手动发送至 " + ADDRESS,
                    Toast.LENGTH_LONG).show();
        }
    }

    private static String buildBody(Activity act) {
        String ver = "";
        try {
            ver = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Throwable ignore) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("请在此说明遇到的问题，若方便请附上复现步骤：\n\n\n");
        sb.append("------\n");
        sb.append("软件版本：").append(ver).append('\n');
        sb.append("设备型号：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("系统版本：Android ").append(Build.VERSION.RELEASE).append('\n');
        return sb.toString();
    }
}
