package com.zz.reader.pro.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 百度「文档解析（Unlimited-OCR）」异步接口。
 * 三步：提交拿 task_id、轮询 status、下载 parse_result_url 的 JSON。
 * 只处理 PDF（单块上限 500 页 / 100M），切块由调用方负责。
 */
public class CloudDoc {

    private static final String SUBMIT_URL =
            "https://aip.baidubce.com/rest/2.0/brain/online/v2/unlimited-ocr-parser/task";
    private static final String QUERY_URL =
            "https://aip.baidubce.com/rest/2.0/brain/online/v2/unlimited-ocr-parser/task/query";

    /** 页面上这些版面直接丢掉：页眉、页脚、页码、印章、整块插图 */
    private static final String[] DROP_TYPES = {
            "header", "footer", "page_number", "seal", "image"
    };

    public static String token(String ak, String sk) throws IOException {
        String body = "grant_type=client_credentials&client_id=" + enc(ak) + "&client_secret=" + enc(sk);
        String s = post("https://aip.baidubce.com/oauth/2.0/token", body, 30, 30);
        try {
            JSONObject o = new JSONObject(s);
            String t = o.optString("access_token", "");
            if (!t.isEmpty()) return t;
            String err = o.optString("error_description", o.optString("error", s));
            throw new IOException("取 token 失败：" + err);
        } catch (org.json.JSONException e) {
            throw new IOException("取 token 失败：" + head(s));
        }
    }

    /** 提交一块 PDF，返回 task_id。file 超过 45M 时不要用这个接口。 */
    public static String submit(File file, String ak, String sk, String token) throws IOException {
        byte[] raw = readAll(file, 45L * 1024 * 1024);
        String b64 = android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP);
        raw = null;
        StringBuilder sb = new StringBuilder(b64.length() + 200);
        sb.append("file_data=").append(enc(b64));
        sb.append("&file_name=").append(enc(file.getName()));
        sb.append("&angle_adjust=true&erase_watermark=true");
        String body = sb.toString();
        String s = post(SUBMIT_URL + "?access_token=" + token, body, 120, 240);
        try {
            JSONObject o = new JSONObject(s);
            int code = o.optInt("error_code", -1);
            if (code != 0) throw new IOException("提交失败：" + explain(code, o.optString("error_msg")));
            JSONObject r = o.optJSONObject("result");
            String id = r == null ? "" : r.optString("task_id", "");
            if (id.isEmpty()) throw new IOException("提交失败：没返回 task_id");
            return id;
        } catch (org.json.JSONException e) {
            throw new IOException("提交失败：" + head(s));
        }
    }

    /** 轮询一次。返回 status / 结果链接 / 错误话术 */
    public static TaskStatus query(String taskId, String token) throws IOException {
        String body = "task_id=" + enc(taskId);
        String s = post(QUERY_URL + "?access_token=" + token, body, 30, 60);
        TaskStatus st = new TaskStatus();
        try {
            JSONObject o = new JSONObject(s);
            int code = o.optInt("error_code", -1);
            if (code != 0) {
                st.status = "error";
                st.message = explain(code, o.optString("error_msg"));
                return st;
            }
            JSONObject r = o.optJSONObject("result");
            if (r == null) {
                st.status = "error";
                st.message = "没拿到任务状态";
                return st;
            }
            st.status = r.optString("status", "pending");
            st.resultUrl = r.optString("parse_result_url", "");
            st.message = r.optString("task_error", "");
        } catch (org.json.JSONException e) {
            st.status = "error";
            st.message = head(s);
        }
        return st;
    }

    public static class TaskStatus {
        public String status = "";      // pending / running / success / failed / error
        public String resultUrl = "";
        public String message = "";
    }

    /** 下载解析结果 JSON 文本 */
    public static String download(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = read(in);
            if (code >= 400) throw new IOException("下载结果失败：HTTP " + code);
            return s;
        } finally {
            c.disconnect();
        }
    }

    /**
     * 把解析结果 JSON 变成 每页文本：key 是原文件页号（从 0 开始），value 是该页正文。
     * 页眉、页脚、页码、印章、纯图片按版面类型直接丢掉；表格转 Markdown 附在页面末尾。
     */
    public static Map<Integer, String> toPages(String json) throws IOException {
        Map<Integer, String> out = new LinkedHashMap<>();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray pages = root.optJSONArray("pages");
            if (pages == null) return out;
            for (int i = 0; i < pages.length(); i++) {
                JSONObject page = pages.getJSONObject(i);
                int num = page.optInt("page_num", i);
                StringBuilder sb = new StringBuilder();
                JSONArray layouts = page.optJSONArray("layouts");
                if (layouts != null) {
                    for (int j = 0; j < layouts.length(); j++) {
                        JSONObject l = layouts.getJSONObject(j);
                        String type = l.optString("type", "");
                        if (isDrop(type)) continue;
                        String text = l.optString("text", "");
                        if (text == null) continue;
                        text = text.trim();
                        if (!text.isEmpty()) sb.append(text).append('\n');
                    }
                }
                JSONArray tables = page.optJSONArray("tables");
                if (tables != null) {
                    for (int j = 0; j < tables.length(); j++) {
                        String md = tables.getJSONObject(j).optString("markdown", "");
                        if (md != null && !md.trim().isEmpty()) sb.append(md.trim()).append('\n');
                    }
                }
                String text = sb.toString().trim();
                if (!text.isEmpty()) out.put(num, text);
            }
        } catch (org.json.JSONException e) {
            throw new IOException("解析结果读不懂：" + e.getMessage());
        }
        return out;
    }

    private static boolean isDrop(String type) {
        for (String d : DROP_TYPES) if (d.equals(type)) return true;
        return false;
    }

    // ---------------- 工具 ----------------

    private static String post(String url, String body, int connectSec, int readSec) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(connectSec * 1000);
        c.setReadTimeout(readSec * 1000);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try {
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String s = read(in);
            if (code >= 400 && (s == null || s.isEmpty())) throw new IOException("HTTP " + code);
            return s;
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        BufferedInputStream b = new BufferedInputStream(in);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = b.read(buf)) > 0) bo.write(buf, 0, n);
        b.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    private static byte[] readAll(File f, long limit) throws IOException {
        if (f.length() > limit) throw new IOException("这一块 " + (f.length() / 1048576) + "M，超过 45M 上限");
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length() + 16, Integer.MAX_VALUE));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } finally {
            in.close();
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String head(String s) {
        if (s == null) return "无响应";
        s = s.trim();
        return s.length() <= 120 ? s : s.substring(0, 120);
    }

    /** 百度错误码换成人话 */
    public static String explain(int code, String msg) {
        switch (code) {
            case 17: return "这个账号本月的免费页数用完了";
            case 18: return "调用太频，等一会儿";
            case 19: return "今天的额度超了";
            case 6: return "这个应用没有文档解析权限，去控制台开通";
            case 100: case 110: case 111: return "Key 或 Secret 不对";
            case 282003: return "参数缺失";
            case 282007: return "任务不存在，可能过期了";
            case 282810: case 282111: case 282000: return "文件太大或者格式不对";
            default:
                return (msg == null || msg.isEmpty()) ? ("错误码 " + code) : (msg + "（" + code + "）");
        }
    }
}
