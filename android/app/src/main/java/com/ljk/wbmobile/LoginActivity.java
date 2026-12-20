package com.ljk.wbmobile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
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
                if (!req.isForMainFrame() || Endpoints.loginAllowed(req.getUrl().toString())) return false;
                tip.setText(ui(R.string.login_blocked));
                return true;
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                if (req.isForMainFrame() && !Endpoints.loginAllowed(req.getUrl().toString())) {
                    return new android.webkit.WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                            null, new java.io.ByteArrayInputStream(new byte[0]));
                }
                return null;
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                if (u == null) return;
                // 离开 /login 说明走完了授权流程；不用猜具体落地页
                boolean leftLogin = u.startsWith("http")
                        && !u.contains("/login")
                        && !u.contains("/oauth");
                if (leftLogin && !reachedDonePage) {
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
