package com.zz.reader.pro;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 手机要连的电脑列表：扫码或手输得到的完整地址（含配对码），本地保存。 */
public class PcStore {

    public static class Pc {
        public String name = "";
        public String url = "";

        public String label() {
            if (name != null && !name.trim().isEmpty()) return name.trim();
            return hostOf(url);
        }
    }

    private static final String SP = "pcs";

    /** 从地址里取出主机与端口，作为默认名称，例如 192.168.1.5:8765。 */
    public static String hostOf(String url) {
        try {
            android.net.Uri u = android.net.Uri.parse(url);
            String h = u.getHost();
            int p = u.getPort();
            if (h == null) return url;
            return p > 0 ? h + ":" + p : h;
        } catch (Exception e) {
            return url;
        }
    }

    private final SharedPreferences sp;

    public PcStore(Context c) {
        sp = c.getSharedPreferences(SP, Context.MODE_PRIVATE);
    }

    public List<Pc> list() {
        List<Pc> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp.getString("list", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Pc p = new Pc();
                p.name = o.optString("n", "");
                p.url = o.optString("u", "");
                if (p.url.isEmpty()) continue;
                out.add(p);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void save(List<Pc> items) {
        JSONArray a = new JSONArray();
        for (Pc p : items) {
            JSONObject o = new JSONObject();
            try {
                o.put("n", p.name);
                o.put("u", p.url);
            } catch (Exception ignored) {
            }
            a.put(o);
        }
        sp.edit().putString("list", a.toString()).apply();
    }

    /** 同一地址不重复：已存在就更新名称并提到最前。 */
    public void add(String name, String url) {
        if (url == null || url.trim().isEmpty()) return;
        List<Pc> items = list();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).url.equals(url)) {
                Pc p = items.remove(i);
                if (name != null && !name.trim().isEmpty()) p.name = name.trim();
                items.add(0, p);
                save(items);
                return;
            }
        }
        Pc p = new Pc();
        p.name = name == null ? "" : name.trim();
        p.url = url.trim();
        items.add(0, p);
        save(items);
    }

    public void remove(String url) {
        List<Pc> items = list();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).url.equals(url)) {
                items.remove(i);
                break;
            }
        }
        save(items);
    }

    public void clear() {
        sp.edit().remove("list").apply();
    }
}
