package com.zz.reader.pro.core;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * 在线识别（百度通用文字识别）。只有当使用者在设置里自己填了 Key 并打开开关时才会走到这里，
 * 没填就整条路径都不存在，全部在本机处理。
 *
 * 它返回的是一行一行的文字加坐标，直接按顺序往下拼会把左右两栏交错，
 * 所以这里拿坐标交给 ColumnSplit 先分栏，再栏内按上到下排，最后合成段落。
 */
public final class OnlineOcr {

    private OnlineOcr() {
    }

    public static volatile String lastError;
    /** 百度明确说出"本月次数用完"时置真，调用方据此把在线识别锁掉 */
    public static volatile boolean quotaOut;

    private static final String TOKEN_URL = "https://aip.baidubce.com/oauth/2.0/token";
    /** 含位置版：每行带回 left/top，能分栏；basic 结尾的是不含位置版，只有文字、额度多一倍 */
    private static final String OCR_URL = "https://aip.baidubce.com/rest/2.0/ocr/v1/general";
    private static final String OCR_URL_PRECISE = "https://aip.baidubce.com/rest/2.0/ocr/v1/accurate";
    private static final String OCR_URL_BASIC = "https://aip.baidubce.com/rest/2.0/ocr/v1/general_basic";
    private static final String OCR_URL_PRECISE_BASIC = "https://aip.baidubce.com/rest/2.0/ocr/v1/accurate_basic";

    private static String token;
    private static long tokenAt;

    private static class Row {
        int left, top, right, bottom;
        String text;
        int col;
    }

    /** 一行文字加它在页面上的框，给本地版面模型分栏用 */
    public static class Line {
        public float x0, y0, x1, y1;
        public String text;
    }

    /**
     * 只要"行框 + 文字"，不要已经排好的顺序。
     * 上层拿这些行框交给本地的版面模型和分栏逻辑，跟本地识别的结果走同一套排版。
     * 返回的坐标已经换算回传进来那张位图的尺寸。
     */
    public static List<Line> lines(Bitmap bmp, String ak, String sk,
                                   boolean precise, boolean withLoc,
                                   java.io.File ocrDir, int pageNo) throws Exception {
        lastError = null;
        quotaOut = false;
        List<Line> out = new ArrayList<>();
        if (bmp == null) return out;
        WatermarkFilter.Session wm = null;
        if (ocrDir != null) {
            try {
                wm = new WatermarkFilter.Session(ocrDir, pageNo, bmp.getWidth(), bmp.getHeight());
            } catch (Throwable ignore) {
                wm = null;
            }
        }
        try {
            // fetch 已经按原图坐标返回，不再缩放，所以这里不乘任何倍数
            float k = 1f;
            List<Row> rows = fetch(bmp, ak, sk, precise, withLoc);
            for (Row r : rows) {
                if (wm != null) {
                    boolean skip;
                    try {
                        skip = wm.isWatermark(r.text, r.left, r.top, r.right - r.left, r.bottom - r.top);
                    } catch (Throwable e) {
                        skip = false;
                    }
                    if (skip) continue;
                }
                Line ln = new Line();
                ln.x0 = r.left * k;
                ln.y0 = r.top * k;
                ln.x1 = r.right * k;
                ln.y1 = r.bottom * k;
                ln.text = r.text;
                if (ln.x1 - ln.x0 < 6 || ln.y1 - ln.y0 < 4) continue;
                out.add(ln);
            }
            return out;
        } finally {
            if (wm != null) {
                try {
                    wm.end();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /** 分段上传的进度，done 是从 1 开始数的段号，total 是总段数 */
    public interface Progress {
        void onProgress(int done, int total);
    }

    public static volatile Progress progress;

    /** 单段最大高度：按宽度缩到 1600 之后，高度超过这个数就分段，避免超出接口的长度上限 */
    private static final int PIECE_H = 3600;
    /** 相邻段的重叠高度，保证跨段的整行不会被切断丢掉 */
    private static final int PIECE_OVERLAP = 300;

    /**
     * 取行。图片比一页书长得多（长截图、长条网页）时按高度切成几段分别上传，
     * 每段都保持原始分辨率，不缩放；段与段之间留出重叠，后一段丢掉重叠部分的行，避免重复。
     */
    private static List<Row> fetch(Bitmap bmp, String ak, String sk,
                                   boolean precise, boolean withLoc) throws Exception {
        String tk = token(ak, sk);
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int sendW = Math.min(w, 1600);
        float sentH = h * (sendW / (float) Math.max(1, w));
        if (sentH <= 4000f) {
            List<Row> one = fetchOnce(bmp, tk, precise, withLoc);
            report(1, 1);
            return one;
        }
        List<Row> all = new ArrayList<>();
        int total = 0;
        for (int y = 0; y < h; y += PIECE_H - PIECE_OVERLAP) total++;
        int idx = 0;
        for (int y0 = 0; y0 < h; y0 += PIECE_H - PIECE_OVERLAP) {
            int ph = Math.min(PIECE_H, h - y0);
            idx++;
            Bitmap cut = Bitmap.createBitmap(bmp, 0, y0, w, ph);
            List<Row> part;
            try {
                part = fetchOnce(cut, tk, precise, withLoc);
            } finally {
                if (!cut.isRecycled()) cut.recycle();
            }
            int skipTop = idx == 1 ? 0 : PIECE_OVERLAP;
            for (Row r : part) {
                if (r.top < skipTop) continue;
                r.top += y0;
                r.bottom += y0;
                all.add(r);
            }
            report(idx, total);
        }
        return all;
    }

    private static void report(int done, int total) {
        Progress p = progress;
        if (p == null) return;
        try {
            p.onProgress(done, total);
        } catch (Throwable ignore) {
        }
    }

    /** 发一次请求，只把 words_result 解析成行，不做水印、不做分栏 */
    private static List<Row> fetchOnce(Bitmap bmp, String tk,
                                       boolean precise, boolean withLoc) throws Exception {
        byte[] jpg = toJpeg(bmp, 1600);
        String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
        String body = "image=" + URLEncoder.encode(b64, "UTF-8");
        String base = precise ? (withLoc ? OCR_URL_PRECISE : OCR_URL_PRECISE_BASIC)
                : (withLoc ? OCR_URL : OCR_URL_BASIC);
        String url = base + "?access_token=" + tk;
        JSONObject r = post(url, body.getBytes("UTF-8"), "application/x-www-form-urlencoded");
        if (r == null) throw new Exception("没连上识别服务");
        if (r.has("error_code")) {
            int code = r.optInt("error_code");
            if (code == 17) quotaOut = true;
            lastError = explain(code, r.optString("error_msg"));
            throw new Exception(lastError);
        }
        JSONArray arr = r.optJSONArray("words_result");
        List<Row> rows = new ArrayList<>();
        if (arr == null) return rows;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String t = o.optString("words", "").trim();
            if (t.isEmpty()) continue;
            Row row = new Row();
            row.text = t;
            JSONObject loc = o.optJSONObject("location");
            if (loc != null) {
                row.left = loc.optInt("left");
                row.top = loc.optInt("top");
                row.right = row.left + loc.optInt("width");
                row.bottom = row.top + loc.optInt("height");
            } else {
                row.left = 0;
                row.top = rows.size() * 40;
                row.right = 1;
                row.bottom = row.top + 40;
            }
            rows.add(row);
        }
        return rows;
    }

    /** 只为看有没有配置；真正的 Key 由调用方从本地设置里取 */
    public static boolean looksConfigured(String ak, String sk) {
        return ak != null && ak.trim().length() >= 16 && sk != null && sk.trim().length() >= 24;
    }

    public static String recognize(Bitmap bmp, String ak, String sk) throws Exception {
        return recognize(bmp, ak, sk, false, true);
    }

    /** precise=true 走高精度版；withLoc=true 走含位置版（能分栏），false 走不含位置版（额度多一倍） */
    public static String recognize(Bitmap bmp, String ak, String sk, boolean precise) throws Exception {
        return recognize(bmp, ak, sk, precise, true);
    }

    public static String recognize(Bitmap bmp, String ak, String sk,
                                   boolean precise, boolean withLoc) throws Exception {
        return recognize(bmp, ak, sk, precise, withLoc, null, 0);
    }

    /** ocrDir、pageNo 给了才用水印账本，滤掉每页都重复的那种水印 */
    public static String recognize(Bitmap bmp, String ak, String sk,
                                   boolean precise, boolean withLoc,
                                   java.io.File ocrDir, int pageNo) throws Exception {
        lastError = null;
        quotaOut = false;
        if (bmp == null) return "";
        WatermarkFilter.Session wm = null;
        if (ocrDir != null) {
            try {
                wm = new WatermarkFilter.Session(ocrDir, pageNo, bmp.getWidth(), bmp.getHeight());
            } catch (Throwable ignore) {
                wm = null;
            }
        }
        try {
            return doRecognize(bmp, ak, sk, precise, withLoc, wm);
        } finally {
            if (wm != null) {
                try {
                    wm.end();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    private static String doRecognize(Bitmap bmp, String ak, String sk,
                                      boolean precise, boolean withLoc,
                                      WatermarkFilter.Session wm) throws Exception {
        List<Row> rows0 = fetch(bmp, ak, sk, precise, withLoc);
        if (rows0.isEmpty()) return "";

        List<Row> rows = rows0;

        if (wm != null) {
            List<Row> kept = new ArrayList<>(rows.size());
            for (Row x : rows) {
                boolean skip;
                try {
                    skip = wm.isWatermark(x.text, x.left, x.top, x.right - x.left, x.bottom - x.top);
                } catch (Throwable e) {
                    skip = false;
                }
                if (!skip) kept.add(x);
            }
            rows = kept;
            if (rows.isEmpty()) return "";
        }

        int[] col = new int[rows.size()];
        if (withLoc) {
            // 有坐标才谈得上分栏；不含位置版就按百度给的顺序一路往下
            int pageW = 1;
            for (Row x : rows) pageW = Math.max(pageW, x.right);
            float[] lf = new float[rows.size()];
            float[] rt = new float[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                lf[i] = rows.get(i).left;
                rt[i] = rows.get(i).right;
            }
            col = ColumnSplit.group(lf, rt, pageW + 1, 4);
        }
        for (int i = 0; i < rows.size(); i++) rows.get(i).col = col[i];

        final List<Row> list = rows;
        java.util.Collections.sort(list, new java.util.Comparator<Row>() {
            @Override
            public int compare(Row a, Row b) {
                if (a.col != b.col) return a.col < b.col ? -1 : 1;
                if (a.top != b.top) return a.top < b.top ? -1 : 1;
                return a.left < b.left ? -1 : 1;
            }
        });

        // 一行一行接成段落：句号、问号、感叹号结尾就当这一段完了，否则接着下一行
        StringBuilder sb = new StringBuilder();
        String prev = "";
        int prevCol = Integer.MIN_VALUE;
        for (Row x : list) {
            String t = x.text;
            if (t.equals(prev)) continue;      // 偶尔重复输出同一行
            prev = t;
            boolean newCol = x.col != prevCol;
            prevCol = x.col;
            if (newCol && sb.length() > 0) sb.append('\n');
            boolean changed = sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n';
            if (changed || (!newCol && sb.length() > 0)) sb.append(t);
            else sb.append(t);
            char last = t.charAt(t.length() - 1);
            if (last == '。' || last == '？' || last == '！' || last == '.' || last == '!' || last == '?'
                    || last == '”' || last == '」' || last == '』') {
                sb.append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static String explain(int code, String msg) {
        switch (code) {
            case 17:
                return "该账号本月的免费次数已用完，仅使用本地识别";
            case 18:
                return "调用过于频繁，请稍后重试";
            case 19:
                return "今天的请求量超出上限";
            case 6:
                return "没有这个接口的权限，检查申请时勾了通用文字识别";
            case 100:
            case 110:
            case 111:
                return "Key 或 Secret 不对，重新填一次";
            case 282810:
            case 282111:
            case 282000:
                return "图片太大或格式不对";
            default:
                return "在线识别报错 " + code + (msg == null || msg.isEmpty() ? "" : "：" + msg);
        }
    }

    private static String token(String ak, String sk) throws Exception {
        long now = System.currentTimeMillis();
        if (token != null && now - tokenAt < 29L * 24 * 3600 * 1000) return token;
        String body = "grant_type=client_credentials&client_id=" + URLEncoder.encode(ak, "UTF-8")
                + "&client_secret=" + URLEncoder.encode(sk, "UTF-8");
        JSONObject r = post(TOKEN_URL, body.getBytes("UTF-8"), "application/x-www-form-urlencoded");
        if (r == null) throw new Exception("没连上认证服务");
        if (r.has("access_token")) {
            token = r.optString("access_token");
            tokenAt = now;
            return token;
        }
        String err = r.optString("error_description", r.optString("error", "认证没通过"));
        lastError = err;
        throw new Exception(err);
    }

    private static JSONObject post(String url, byte[] body, String contentType) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(30000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            String s = bos.toString("UTF-8");
            return new JSONObject(s);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static byte[] toJpeg(Bitmap bmp, int maxW) throws Exception {
        Bitmap src = bmp;
        Bitmap owned = null;
        try {
            if (bmp.getWidth() > maxW) {
                int h = Math.max(1, (int) (bmp.getHeight() * maxW / (float) bmp.getWidth()));
                owned = Bitmap.createScaledBitmap(bmp, maxW, h, true);
                src = owned;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            src.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            return bos.toByteArray();
        } finally {
            if (owned != null && !owned.isRecycled()) owned.recycle();
        }
    }
}
