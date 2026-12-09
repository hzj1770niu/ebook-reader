package com.zz.reader.pro;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/**
 * 语音引擎清单：列出本机已安装的文字转语音引擎，供朗读设置里挑选。
 * 只在本应用内生效，不改动系统的默认语音库设置。
 */
public class TtsEngines {

    /** 系统默认语音引擎的读取键，与系统设置共用同一个键 */
    private static final String DEFAULT_KEY = "tts_default_synth";

    public static class Engine {
        public final String pkg;
        public final String label;
        public final boolean isDefault;

        Engine(String pkg, String label, boolean isDefault) {
            this.pkg = pkg;
            this.label = label;
            this.isDefault = isDefault;
        }
    }

    public static String defaultPkg(Context c) {
        try {
            String v = Settings.Secure.getString(c.getContentResolver(), DEFAULT_KEY);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    public static List<Engine> list(Context c) {
        List<Engine> out = new ArrayList<>();
        String def = defaultPkg(c);
        try {
            PackageManager pm = c.getPackageManager();
            Intent it = new Intent("android.intent.action.TTS_SERVICE");
            List<ResolveInfo> rs = pm.queryIntentServices(it, 0);
            for (ResolveInfo ri : rs) {
                if (ri == null || ri.serviceInfo == null) continue;
                String pkg = ri.serviceInfo.packageName;
                if (pkg == null || pkg.isEmpty()) continue;
                boolean dup = false;
                for (Engine e : out) {
                    if (e.pkg.equals(pkg)) {
                        dup = true;
                        break;
                    }
                }
                if (dup) continue;
                out.add(new Engine(pkg, labelOf(pm, pkg), pkg.equals(def)));
            }
        } catch (Throwable t) {
            SysCompat.degrade("朗读-引擎清单", "读取失败", t);
        }
        return out;
    }

    /** 按设置里的引擎创建实例；未指定则用系统默认 */
    public static android.speech.tts.TextToSpeech create(Context c, android.speech.tts.TextToSpeech.OnInitListener l) {
        String pkg = new Prefs(c).ttsEngine();
        if (!pkg.isEmpty()) {
            try {
                return new android.speech.tts.TextToSpeech(c.getApplicationContext(), l, pkg);
            } catch (Throwable t) {
                SysCompat.degrade("朗读-指定引擎", "创建失败，回退系统默认", t);
            }
        }
        return new android.speech.tts.TextToSpeech(c.getApplicationContext(), l);
    }

    /** 当前选用的引擎名称；跟随系统时返回系统默认引擎的名称 */
    public static String currentLabel(Context c) {
        String pkg = new Prefs(c).ttsEngine();
        if (pkg.isEmpty()) pkg = defaultPkg(c);
        String name = labelOf(c.getPackageManager(), pkg);
        if (name.isEmpty()) name = pkg;
        return name;
    }

    public static String labelOf(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            return String.valueOf(pm.getApplicationInfo(pkg, 0).loadLabel(pm));
        } catch (Throwable t) {
            return pkg;
        }
    }
}
