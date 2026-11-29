package com.zz.reader.pro.core;

import com.zz.reader.pro.Prefs;

import org.json.JSONObject;

/**
 * 在线识别配置的导入导出。
 *
 * 只带凭证与开关，不带本月用量与额度状态：那两项是本机记账，跟换机无关，
 * 带过去反而会跟控制台对不上。
 */
public class OnlinePrefsIO {

    private static final int VERSION = 1;

    public static String toJson(Prefs p) throws Exception {
        JSONObject o = new JSONObject();
        o.put("kind", "zz-online-config");
        o.put("version", VERSION);
        o.put("ak", p.onlineAk());
        o.put("sk", p.onlineSk());
        o.put("enabled", p.onlineEnabled());
        o.put("precise", p.onlinePrecise());
        o.put("withLoc", p.onlineWithLoc());
        o.put("localLayout", p.onlineLocalLayout());
        o.put("all", p.onlineAll());
        return o.toString(2);
    }

    /** 返回导入了哪些项，用来给用户一句实话；格式不对就抛出来，绝不半吞半吐地写 */
    public static String apply(Prefs p, String text) throws Exception {
        JSONObject o = new JSONObject(text);
        if (!"zz-online-config".equals(o.optString("kind"))) throw new Exception("所选文件不是本应用导出的配置文件");
        String ak = o.optString("ak", "").trim();
        String sk = o.optString("sk", "").trim();
        if (ak.isEmpty() || sk.isEmpty()) throw new Exception("配置文件中缺少 API Key 或 Secret Key");
        p.setOnlineAk(ak);
        p.setOnlineSk(sk);
        if (o.has("enabled")) p.setOnlineEnabled(o.optBoolean("enabled"));
        if (o.has("precise")) p.setOnlinePrecise(o.optBoolean("precise"));
        if (o.has("withLoc")) p.setOnlineWithLoc(o.optBoolean("withLoc"));
        if (o.has("localLayout")) p.setOnlineLocalLayout(o.optBoolean("localLayout"));
        if (o.has("all")) p.setOnlineAll(o.optBoolean("all"));
        return "已导入在线识别配置";
    }
}
