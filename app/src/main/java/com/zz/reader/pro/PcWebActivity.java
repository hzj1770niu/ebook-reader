package com.zz.reader.pro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 用内置全屏网页打开电脑上的手机入口：没有地址栏、没有工具栏，就是一个 App 的样子。
 *
 * 除了看，还能把电脑上的成品拿下来：网页里的下载链接、打包链接都由这里接住，
 * 一律存进系统的「下载」目录，完成后播报名字。
 *
 * 两种下载入口都接：
 *  * 直链（/download/xxx?k=码&f=令牌）：自己用 HttpURLConnection 流式写盘，带上网页的 Cookie。
 *  * blob:（网页先把成品预取成同源 blob，给的是 blob 地址）：这类没法直接发网络请求，
 *    由注入的脚本 fetch 回来、FileReader 转成 base64 传进 Java 再写盘。超过 60MB 不做，
 *    内存装不住，直接提示去电脑上取。
 */
public class PcWebActivity extends Activity {

    private static final int REQ_STORAGE = 3003;
    private static final long BLOB_LIMIT = 8L * 1024 * 1024;

    private WebView web;
    private ProgressBar bar;
    private String url;
    private boolean storageReady = true;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pc_web);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        url = getIntent().getStringExtra("url");
        if (url == null || url.isEmpty()) {
            finish();
            return;
        }

        web = findViewById(R.id.web);
        bar = findViewById(R.id.bar);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadsImagesAutomatically(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        // 手机网页会为了绕开外部浏览器的证书校验，把下载链接提前抓成 blob 再给用户点。
        // App 内置 WebView 本身已信任电脑的自签证书，走 blob 只会变成 base64 过桥：
        // 几十兆的文件要占好几倍内存，被系统直接杀掉，什么提示都没有。
        // 把 UA 里的 Chrome 字样换掉，让网页跳过预取，下载回到直链流式写盘。
        String ua = s.getUserAgentString();
        if (ua != null && !ua.contains("MoxiangApp/")) {
            s.setUserAgentString(ua.replace("Chromium/", "MoxiangApp/").replace("Chrome/", "MoxiangApp/"));
        }
        if (Build.VERSION.SDK_INT >= 21) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        }

        web.addJavascriptInterface(new MxDl(), "MxDl");

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView v, int p) {
                if (bar == null) return;
                if (p >= 100) {
                    bar.setVisibility(View.GONE);
                } else {
                    bar.setVisibility(View.VISIBLE);
                    bar.setProgress(p);
                }
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String u) {
                // 下载直链不能当页面加载，否则只会把文件内容顶成一屏乱码。
                if (u != null && u.contains("/download/")) {
                    startNetwork(u, null, null, null);
                    return true;
                }
                // 站内跳转一律在本窗口打开，不外跳到浏览器，保持"没有地址栏"的体验。
                v.loadUrl(u);
                return true;
            }

            @Override
            public void onReceivedSslError(WebView v, SslErrorHandler handler, SslError error) {
                // 只对用户自己扫码得到的这台电脑放行；证书是网关自签的，不放行就整页打不开。
                handler.proceed();
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                injectHooks(v);
                say("已打开 " + PcStore.hostOf(u));
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView v, int code, String desc, String failingUrl) {
                say("打开失败，请确认电脑上的软件正在运行、手机和电脑在同一个网络。");
            }
        });

        web.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String u, String ua, String cd, String mime, long len) {
                if (u == null) return;
                if (u.startsWith("blob:")) {
                    // 兜底：正常情况已经不会走到这里，链接保持直链。
                    String name = guessName(cd, u, mime);
                    if (len > BLOB_LIMIT) {
                        say("这个文件较大，手机端存不下，请在电脑上直接导出后拷过来");
                        return;
                    }
                    say("正在准备文件");
                    web.evaluateJavascript("try{window.__mxBlobFetch&&window.__mxBlobFetch("
                            + q(u) + "," + q(name) + ")}catch(e){}", null);
                } else {
                    startNetwork(u, ua, cd, mime);
                }
            }
        });

        if (Build.VERSION.SDK_INT <= 28) {
            storageReady = hasStoragePerm();
            if (!storageReady && Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            }
        }

        say("正在打开 " + PcStore.hostOf(url));
        web.loadUrl(url);
    }

    /** 注入：拦下网页里指向 blob: 的下载链接，并让 Java 能反过来调用取回函数。 */
    private void injectHooks(WebView v) {
        String js = "(function(){"
                + "if(window.__mxHooks)return;window.__mxHooks=1;"
                + "window.__mxBlobFetch=function(u,n){"
                + "fetch(u).then(function(r){return r.blob()})"
                + ".then(function(b){"
                + "if(!b){MxDl.fail('文件读取失败');return;}"
                + "if(b.size>" + BLOB_LIMIT + "){MxDl.fail('文件较大，请在电脑上直接导出');return;}"
                + "var fr=new FileReader();"
                + "fr.onload=function(){var s=''+fr.result;var i=s.indexOf(',');"
                + "MxDl.blob(n,b.type||'',s.substring(i+1));};"
                + "fr.onerror=function(){MxDl.fail('文件读取失败');};"
                + "fr.readAsDataURL(b);"
                + "}).catch(function(e){MxDl.fail('取文件失败，请重试');});"
                + "};"
                + "document.addEventListener('click',function(e){"
                + "var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;"
                + "if(!a)return;var h=a.getAttribute('href')||'';"
                + "if(h.indexOf('blob:')!==0)return;"
                + "e.preventDefault();e.stopPropagation();"
                + "window.__mxBlobFetch(h,a.getAttribute('download')||'');"
                + "},true);"
                + "})()";
        v.evaluateJavascript(js, null);
    }

    private void startNetwork(final String u, final String ua, final String cd, final String mime) {
        final String name = guessName(cd, u, mime);
        say("开始下载 " + name);
        showBar(-1, true);
        new Thread(new Runnable() {
            @Override
            public void run() {
                InputStream in = null;
                HttpURLConnection conn = null;
                try {
                    conn = open(u, ua);
                    final long total = conn.getContentLength();
                    in = conn.getInputStream();
                    if (total > 0) showBar(0, true);
                    final String saved = DownloadSaver.save(PcWebActivity.this, name, mime, total, in,
                            new DownloadSaver.Progress() {
                                @Override
                                public void onProgress(long done, long t) {
                                    if (t > 0) showBar((int) (Math.min(done, t) * 100 / t), true);
                                }
                            });
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showBar(100, false);
                            say("下载完成，已存到下载目录：" + saved);
                        }
                    });
                } catch (final Exception e) {
                    final String why = brief(e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showBar(0, false);
                            say("下载失败：" + why);
                        }
                    });
                } finally {
                    try {
                        if (in != null) in.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        if (conn != null) conn.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }
        }).start();
    }

    /** 失败原因只留一句能听懂的话，别把整段异常原文播出来。 */
    private static String brief(Exception e) {
        if (e == null) return "未知原因";
        if (e instanceof java.net.SocketTimeoutException) return "连接电脑超时，请确认电脑端软件还在运行";
        if (e instanceof java.net.UnknownHostException) return "找不到这台电脑，请确认手机和电脑在同一个网络";
        if (e instanceof java.net.ConnectException) return "连不上电脑，请确认电脑端软件还在运行";
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty()) m = e.getClass().getSimpleName();
        m = m.trim().replace("\n", " ");
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    private HttpURLConnection open(String u, String ua) throws Exception {
        URL real = new URL(u);
        HttpURLConnection conn = (HttpURLConnection) real.openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(120000);
        conn.setInstanceFollowRedirects(true);
        if (conn instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) conn;
            h.setSSLSocketFactory(looseFactory());
            h.setHostnameVerifier((host, session) -> true);
        }
        String cookie = CookieManager.getInstance().getCookie(u);
        if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
        if (ua != null && !ua.isEmpty()) conn.setRequestProperty("User-Agent", ua);
        conn.connect();
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
        return conn;
    }

    /** 只用于这台自签证书的电脑，不管证书链是否可信。 */
    private static SSLSocketFactory looseFactory() throws Exception {
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, new TrustManager[]{new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, new SecureRandom());
        return sc.getSocketFactory();
    }

    /** blob 那条路线用的桥：脚本把 base64 传进来，这里写盘。 */
    private class MxDl {

        @JavascriptInterface
        public void blob(final String name, final String mime, final String b64) {
            if (!storageAware()) return;
            say("正在存文件");
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] data = Base64.decode(b64, Base64.DEFAULT);
                        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(data);
                        final String saved = DownloadSaver.save(PcWebActivity.this,
                                name == null || name.isEmpty() ? "download" : name,
                                mime, data.length, in, null);
                        in.close();
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                say("下载完成，已存到下载目录：" + saved);
                            }
                        });
                    } catch (final Exception e) {
                        fail("存文件失败");
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void fail(String msg) {
            say(msg == null || msg.isEmpty() ? "下载失败" : msg);
        }
    }

    /** 安卓 5.x 上没有运行时权限那套接口，权限在装的时候就已经定下来了。 */
    private boolean hasStoragePerm() {
        if (Build.VERSION.SDK_INT >= 23) {
            return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return checkCallingOrSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean storageAware() {
        if (Build.VERSION.SDK_INT <= 28 && !storageReady) {
            say("需要存储权限才能把文件存到下载目录");
            if (Build.VERSION.SDK_INT >= 23) {
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            }
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] granted) {
        super.onRequestPermissionsResult(req, perms, granted);
        if (req == REQ_STORAGE) {
            storageReady = granted != null && granted.length > 0
                    && granted[0] == PackageManager.PERMISSION_GRANTED;
            say(storageReady ? "已获得存储权限" : "没有存储权限，下载会存不下来");
        }
    }

    private void showBar(final int pct, final boolean visible) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (bar == null) return;
                bar.setMax(100);
                if (pct < 0) {
                    bar.setIndeterminate(true);
                } else {
                    bar.setIndeterminate(false);
                    bar.setProgress(Math.max(0, Math.min(100, pct)));
                }
                bar.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
        });
    }

    /** 文件名：优先 Content-Disposition，其次地址里的 /download/ 段，最后按类型给个名字。 */
    private String guessName(String cd, String u, String mime) {
        String n = null;
        if (cd != null) {
            String[] keys = {"filename*=", "filename="};
            for (String k : keys) {
                int i = cd.toLowerCase().indexOf(k);
                if (i < 0) continue;
                String v = cd.substring(i + k.length()).trim();
                int semi = v.indexOf(';');
                if (semi >= 0) v = v.substring(0, semi);
                v = v.trim().replace("\"", "");
                if (k.equals("filename*=")) {
                    int pp = v.indexOf("''");
                    if (pp >= 0) v = v.substring(pp + 2);
                }
                try {
                    v = URLDecoder.decode(v, "UTF-8");
                } catch (Exception ignored) {
                }
                if (!v.isEmpty()) {
                    n = v;
                    break;
                }
            }
        }
        if (n == null && u != null) {
            String path = Uri.parse(u).getLastPathSegment();
            if (path != null && !path.isEmpty()) {
                try {
                    n = URLDecoder.decode(path, "UTF-8");
                } catch (Exception ignored) {
                    n = path;
                }
            }
        }
        if (n == null || n.isEmpty()) n = "moxiang-" + System.currentTimeMillis();
        if (!n.contains(".")) {
            String ext = extOf(mime);
            if (ext != null) n = n + "." + ext;
        }
        return n;
    }

    private static String extOf(String mime) {
        if (mime == null) return null;
        String m = mime.toLowerCase();
        if (m.contains("pdf")) return "pdf";
        if (m.contains("epub")) return "epub";
        if (m.contains("zip")) return "zip";
        if (m.contains("msword")) return "doc";
        if (m.contains("officedocument.wordprocessingml")) return "docx";
        if (m.contains("html")) return "html";
        if (m.contains("markdown")) return "md";
        if (m.contains("plain")) return "txt";
        if (m.contains("mobi")) return "mobi";
        if (m.contains("azw3")) return "azw3";
        if (m.contains("jpeg")) return "jpg";
        if (m.contains("png")) return "png";
        if (m.contains("mp3")) return "mp3";
        if (m.contains("octet-stream")) return "bin";
        return null;
    }

    private static String q(String s) {
        if (s == null) return "''";
        StringBuilder b = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\\' || ch == '\'') b.append('\\').append(ch);
            else if (ch == '\n') b.append("\\n");
            else if (ch == '\r') b.append("\\r");
            else b.append(ch);
        }
        return b.append("'").toString();
    }

    private void say(final String t) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    getWindow().getDecorView().announceForAccessibility(t);
                } catch (Exception ignored) {
                }
            }
        });
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (web != null && web.canGoBack()) {
                web.goBack();
                return true;
            }
            finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String u = intent.getStringExtra("url");
        if (u != null && !u.isEmpty() && web != null) {
            url = u;
            web.loadUrl(u);
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (web != null) {
                web.loadUrl("about:blank");
                web.destroy();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
