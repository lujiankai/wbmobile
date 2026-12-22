package com.ljk.wbmobile;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 内嵌登录页。
 *
 * ★ 为什么必须内嵌，不能丢给系统浏览器（这是 2.0 线登录一直失败的根因）：
 *   引擎的登录是「打开授权页 + 自己每秒轮询 /v2/auth/state 换 token」的模式
 *   （见 engine 里的 loopGetToken，间隔 1s，总超时 300s）。
 *   一旦登录页被系统浏览器接走，我们的进程就退到后台，ColorOS 这类 ROM
 *   会限制后台进程的网络 —— 日志里实测 11.9 秒后抛 `write ECONNABORTED`，
 *   而这个异常在引擎里被当成致命错误，整轮登录直接判死（user 看到的
 *   就是"登了三次都没成功"）。
 *   1.5.x 一直是在 WebView 里 `location.href = authUrl` 打开，App 始终在前台，
 *   所以从没踩到这一刀。这里照同样的方式做，只是换成独立 Activity，
 *   免得登录页把聊天界面顶掉。
 */
public class LoginActivity extends Activity {

    public static final String EXTRA_URL = "url";

    private WebView web;
    private TextView tip;
    private ProgressBar bar;
    private boolean reachedDonePage = false;
    private volatile boolean polling = true;
    private Thread pollThread;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String url = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_URL);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0d1117"));

        // ---- 顶部：提示 + 关闭
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(14), dp(10), dp(8), dp(10));

        tip = new TextView(this);
        tip.setText(ui(R.string.login_prompt));
        tip.setTextColor(Color.parseColor("#8b949e"));
        tip.setTextSize(12);
        head.addView(tip, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = new TextView(this);
        close.setText(ui(R.string.login_close));
        close.setTextColor(Color.parseColor("#58a6ff"));
        close.setTextSize(13);
        close.setPadding(dp(10), dp(6), dp(10), dp(6));
        close.setOnClickListener(v -> finish());
        head.addView(close);
        root.addView(head);

        // ---- 进度条
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setVisibility(View.GONE);
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

        // ---- WebView
        web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " WorkBuddyApp/2.0");

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, false);

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                bar.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
                bar.setProgress(p);
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                final String target = req.getUrl().toString();
                // 微信小程序授权：登录页 / URL Link 页会导航到 weixin://dl/business/…，
                // WebView 自己拉不起微信，必须转成系统 Intent 交给微信客户端。
                if (Endpoints.wechatScheme(target)) {
                    openWechat(target);
                    return true;
                }
                if (!req.isForMainFrame() || Endpoints.loginAllowed(target)) return false;
                tip.setText(ui(R.string.login_blocked));
                return true;
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                final String target = req.getUrl().toString();
                // weixin:// 不走网络请求；放行到 shouldOverrideUrlLoading 去拉起微信
                if (req.isForMainFrame() && Endpoints.wechatScheme(target)) return null;
                if (req.isForMainFrame() && !Endpoints.loginAllowed(target)) {
                    return new android.webkit.WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                            null, new java.io.ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override
            public void onPageStarted(WebView view, String u, android.graphics.Bitmap favicon) {
                // 兜底：少数 WebView 对 JS 赋值的自定义协议不回调 shouldOverrideUrlLoading
                if (u != null && Endpoints.wechatScheme(u)) {
                    view.stopLoading();
                    openWechat(u);
                }
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                if (u == null) return;
                // 离开 /login、/oauth 并回到产品域名才算走完授权；Google/GitHub/微信 URL Link 的中间页不算
                if (Endpoints.loginLanding(u) && !reachedDonePage) {
                    reachedDonePage = true;
                    tip.setText(ui(R.string.login_ok));
                    tip.setTextColor(Color.parseColor("#3fb950"));
                }
            }
        });

        if (!Endpoints.loginAllowed(url)) {
            tip.setText(ui(R.string.login_bad));
            tip.setTextColor(Color.parseColor("#f85149"));
        } else {
            web.loadUrl(url);
            startLoginStatusPolling();
        }
    }

    /** 浏览器 / 微信小程序授权完成后，由系统拉起微信客户端。 */
    private void openWechat(String url) {
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            it.addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(it);
            tip.setTextColor(Color.parseColor("#8b949e"));
            tip.setText(ui(R.string.login_open_wechat));
        } catch (ActivityNotFoundException | SecurityException e) {
            tip.setTextColor(Color.parseColor("#f85149"));
            tip.setText(ui(R.string.login_no_wechat));
        }
    }

    /**
     * 登录页打开期间轮询本机账号状态：微信小程序授权后用户切回本应用时，
     * 引擎已经拿到 token，登录页自动关闭并把结果回传给 Flutter 侧继续连接。
     */
    private void startLoginStatusPolling() {
        if (pollThread != null) return;
        pollThread = new Thread(() -> {
            while (polling) {
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (!polling) return;
                Boolean authed = accountAuthenticated();
                if (authed == null || !authed) continue;
                runOnUiThread(() -> {
                    if (polling && !isFinishing()) {
                        polling = false;
                        setResult(RESULT_OK);
                        finish();
                    }
                });
                return;
            }
        }, "wb-login-status");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    /** 读本机网关的账号状态；网关未启动或请求异常返回 null（下次再试）。 */
    private Boolean accountAuthenticated() {
        try {
            int port = LocalServer.currentPort();
            if (port <= 0) return null;
            String key = LocalServer.keys().app;
            HttpURLConnection c = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/api/v1/auth/account/status")
                    .openConnection(java.net.Proxy.NO_PROXY);
            try {
                c.setConnectTimeout(1200);
                c.setReadTimeout(1800);
                c.setRequestMethod("GET");
                c.setRequestProperty("x-wb-token", key);
                if (c.getResponseCode() != 200) return null;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0 && bos.size() < 65536) bos.write(buf, 0, n);
                }
                org.json.JSONObject j = new org.json.JSONObject(
                        new String(bos.toByteArray(), StandardCharsets.UTF_8));
                org.json.JSONObject d = j.optJSONObject("data");
                return (d == null ? j : d).optBoolean("authenticated", false);
            } finally {
                c.disconnect();
            }
        } catch (Throwable notReady) {
            return null;
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        polling = false;
        if (pollThread != null) {
            pollThread.interrupt();
            pollThread = null;
        }
        if (web != null) {
            web.setWebViewClient(null);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private String ui(int id, Object... args) {
        return UiLanguage.resources(this).getString(id, args);
    }
}
