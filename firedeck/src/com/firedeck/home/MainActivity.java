package com.firedeck.home;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {
    private WebView webView;
    private AppCatalog appCatalog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUi();

        appCatalog = new AppCatalog(this);

        Intent svc = new Intent(this, RemoteService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#08090d"));
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            private int retryCount = 0;

            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                if (failingUrl != null && failingUrl.contains("127.0.0.1:" + RemoteService.PORT) && retryCount < 15) {
                    retryCount++;
                    view.postDelayed(() -> view.loadUrl("http://127.0.0.1:" + RemoteService.PORT + "/tv"), 400);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && url.contains("127.0.0.1:" + RemoteService.PORT)) {
                    retryCount = 0;
                }
            }
        });
        webView.addJavascriptInterface(new Bridge(), "FireDeck");

        setContentView(webView);
        webView.postDelayed(() -> webView.loadUrl("http://127.0.0.1:" + RemoteService.PORT + "/tv"), 250);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (webView != null) {
            webView.requestFocus();
            webView.evaluateJavascript("window.onFireDeckResume && window.onFireDeckResume()", null);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        hideSystemUi();
        if (webView != null) {
            webView.evaluateJavascript("window.onFireDeckHome && window.onFireDeckHome()", null);
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (webView != null && !webView.hasFocus()) {
                webView.requestFocus();
            }
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_MENU) {
                webView.evaluateJavascript("window.onFireDeckMenu && window.onFireDeckMenu()", null);
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK) {
                webView.evaluateJavascript("window.onFireDeckBack && window.onFireDeckBack()", null);
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );
    }

    public class Bridge {
        @JavascriptInterface
        public boolean launchApp(String pkg) {
            return appCatalog.launchApp(pkg);
        }

        @JavascriptInterface
        public String getRemoteUrl() {
            return "http://" + RemoteService.getLocalIpAddress(MainActivity.this) + ":" + RemoteService.PORT;
        }

        @JavascriptInterface
        public boolean isAdbReady() {
            return RemoteService.isAdbReady();
        }
    }
}
