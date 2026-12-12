package com.aifenduan.dshfull.host;

import android.annotation.SuppressLint;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.TextView;

import com.aifenduan.dshfull.R;

/**
 * 网页工作台：加载本地运行时提供的完整 Web 界面（插件市场、模型选择、权限预设、
 * 定时任务、目标计划等），页面完全来自本机 127.0.0.1，不联网、不跳转其它 App。
 *
 * <p>这是「功能齐全」的主要载体；原生页仍保留常用操作（对话、会话、文件、终端）。</p>
 */
public class WebWorkbenchActivity extends HostPageActivity {

    private WebView webView;
    private TextView status;
    private WebUiServer server;
    private boolean ready;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_web_workbench);
            webView = findViewById(R.id.web_view);
            status = findViewById(R.id.tv_web_status);
            findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
            findViewById(R.id.btn_reload).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startServer();
                }
            });

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setBlockNetworkLoads(false);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    if (status != null) status.setVisibility(View.GONE);
                }
            });
            startServer();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "WebWorkbenchActivity");
        }
    }

    private void startServer() {
        if (ready) {
            if (webView != null && server != null && server.url() != null) {
                webView.loadUrl(server.url());
            }
            return;
        }
        ready = true;
        status.setText("正在启动本地工作台…");
        status.setVisibility(View.VISIBLE);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final FilePayloadProvider provider =
                        new FilePayloadProvider(WebWorkbenchActivity.this);
                server = new WebUiServer(provider);
                final String url = server.start(60_000L);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (url == null) {
                            status.setText("工作台启动失败：" + (server.error() == null
                                    ? "超时或运行时未就绪" : server.error()));
                            status.setVisibility(View.VISIBLE);
                            return;
                        }
                        webView.loadUrl(url);
                    }
                });
            }
        }, "dsh-web-boot").start();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
        }
        super.onDestroy();
    }
}
