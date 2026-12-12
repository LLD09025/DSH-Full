package com.aifenduan.dshfull.host;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeLayout;
import com.aifenduan.dshfull.runtime.RuntimeManager;

import java.io.File;

/**
 * 主界面：运行时准备 → 引擎预热 → 上游 DSH Web UI。
 *
 * <p>整个准备过程都有进度条与阶段文字，用户可以清楚看到「装到哪一步」，
 * 不再对着白屏猜。全部本地，不联网、不跳转其它 App。</p>
 */
public class WebShellActivity extends HostPageActivity {

    private static final long POLL_MS = 400L;

    private WebView webView;
    private View bootPanel;
    private TextView phase;
    private TextView percent;
    private TextView detail;
    private TextView retry;
    private ProgressBar bar;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private BroadcastReceiver installReceiver;
    private boolean loaded;
    private boolean loading;
    private boolean failed;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            getWindow().setStatusBarColor(0x00000000);
            getWindow().setNavigationBarColor(0xFF0E1118);
            setContentView(R.layout.activity_web_shell);
            webView = findViewById(R.id.web_view);
            bootPanel = findViewById(R.id.boot_panel);
            phase = findViewById(R.id.tv_phase);
            percent = findViewById(R.id.tv_percent);
            detail = findViewById(R.id.tv_detail);
            retry = findViewById(R.id.tv_retry);
            bar = findViewById(R.id.boot_bar);

            android.webkit.CookieManager cookieManager = android.webkit.CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            cookieManager.setAcceptThirdPartyCookies(webView, true);

            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            settings.setSupportZoom(false);
            webView.setWebChromeClient(new WebChromeClient());
            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    hideBootPanel();
                    setStateChip("运行中");
                    injectMobilePolish(view);
                }

                @Override
                public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                                            android.webkit.WebResourceError errorInfo) {
                    if (request != null && request.isForMainFrame()) {
                        failed = true;
                        fatal("界面加载失败：" + (errorInfo == null ? "未知" : errorInfo.getDescription()));
                    }
                }
            });
            View exit = findViewById(R.id.btn_exit);
            if (exit != null) {
                exit.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        // 回到原生对话页
                        startActivity(new android.content.Intent(WebShellActivity.this, MainActivity.class)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                        finish();
                    }
                });
            }
            requestIgnoreBatteryOptimizations();
            findViewById(R.id.btn_log).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showRecentLog();
                }
            });
            retry.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    WebUiHolder.stop();
                    WebUiHolder.reset();
                    loaded = false;
                    failed = false;
                    retry.setVisibility(View.GONE);
                    boot();
                }
            });
            boot();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "WebShellActivity");
        }
    }

    private void boot() {
        if (loaded) {
            String warm = WebUiHolder.url();
            if (warm != null) webView.loadUrl(warm);
            return;
        }
        loaded = true;
        loading = true;
        showProgress("检查运行时", 2, "正在确认本地运行时…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    prepareRuntime();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            startWeb();
                        }
                    });
                } catch (final Throwable error) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            fatal("准备运行时失败：" + error.getMessage());
                        }
                    });
                }
            }
        }, "dsh-shell-prepare").start();
    }

    /** 第一步：确保运行时与 profile 齐备，缺就自动装（带进度）。 */
    private void prepareRuntime() {
        Context context = getApplicationContext();
        File runtimeRoot = new File(context.getFilesDir(), "runtime");
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        File versionDir = layout.currentDir();
        boolean hasWeb = versionDir != null && new File(versionDir,
                "rootfs/root/.dsh/profiles/web/package.json").isFile();
        if (!hasWeb) {
            PayloadInstallService.resetState();
            ui.post(new Runnable() {
                @Override
                public void run() {
                    showProgress("安装运行时", 5,
                            "首次使用需要解包内置运行时（手机上实测十几秒到一分钟），之后就不用再等。");
                    watchInstall();
                    PayloadInstallService.start(getApplicationContext());
                }
            });
            long deadline = System.currentTimeMillis() + 8 * 60_000L;
            while (System.currentTimeMillis() < deadline) {
                File dir = new RuntimeLayout(runtimeRoot).currentDir();
                if (dir != null && new File(dir, "rootfs/root/.dsh/profiles/web/package.json").isFile()) {
                    break;
                }
                if (PayloadInstallService.error() != null) {
                    throw new RuntimeException(PayloadInstallService.error());
                }
                sleep(POLL_MS);
            }
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                showProgress("初始化数据", 70, "正在准备配置与工作区…");
            }
        });
        HomeSeeder.ensure(context);
        HomeSeeder.ensureProfile(context, "web");
    }

    /** 第二步：预热 Web UI（已预热则秒进）。 */
    private void startWeb() {
        String warm = WebUiHolder.url();
        if (warm != null) {
            showProgress("打开工作台", 95, "已就绪，正在加载界面…");
            loading = false;
            webView.loadUrl(warm);
            return;
        }
        showProgress("启动工作台", WebUiHolder.starting() ? 80 : 75,
                "正在启动本地服务，通常十几秒；之后打开会很快。");
        // 运行时刚装好时，之前那次失败的错误要清掉，否则永远不再重试
        WebUiHolder.reset();
        WebUiHolder.warm(getApplicationContext());
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                String url = WebUiHolder.url();
                if (url != null) {
                    showProgress("打开工作台", 95, "正在加载界面…");
                    webView.loadUrl(url);
                    return;
                }
                if (WebUiHolder.starting()) {
                    loading = true;
                    int next = Math.min(93, bar.getProgress() + 1);
                    showProgress("启动工作台", next, "正在启动本地服务，通常十几秒…");
                    ui.postDelayed(this, 900L);
                    return;
                }
                if (!failed) {
                    failed = true;
                    fatal("工作台启动失败：" + (WebUiHolder.error() == null
                            ? "超时，请点重试" : WebUiHolder.error()));
                }
            }
        }, 900L);
    }


    /** 原生底栏：在 WebView 里点上游自己的按钮/焦点，保持原版界面但操作像 App。 */
    /** 后台保活第一步：申请忽略电池优化（小米等 ROM 否则会很快杀进程）。 */
    private void requestIgnoreBatteryOptimizations() {
        try {
            android.os.PowerManager power = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (power == null || power.isIgnoringBatteryOptimizations(getPackageName())) return;
            android.content.Intent intent = new android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            LogFile.write("keepalive", "已请求忽略电池优化");
        } catch (Throwable error) {
            LogFile.write("keepalive", "请求忽略电池优化失败：" + error.getMessage());
        }
    }

    /** 注入手机优化层（样式 + 悬浮新对话），不改上游代码。 */
    private void injectMobilePolish(WebView view) {
        try {
            String css = readAsset("web/mobile.css");
            String js = readAsset("web/mobile.js");
            String prefix = "window.__dshMobileCss = " + quote(css) + ";\n";
            view.evaluateJavascript(prefix + js, null);
            LogFile.write("webui", "已注入手机优化层");
        } catch (Throwable error) {
            LogFile.write("webui", "注入优化层失败：" + error.getMessage());
        }
    }

    private static String quote(String text) {
        StringBuilder builder = new StringBuilder(text.length() + 16);
        builder.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') builder.append("\\\"");
            else if (c == '\\') builder.append("\\\\");
            else if (c == '\n') builder.append("\\n");
            else if (c == '\r') builder.append("\\r");
            else builder.append(c);
        }
        builder.append('"');
        return builder.toString();
    }

    private String readAsset(String path) throws java.io.IOException {
        java.io.InputStream in = getAssets().open(path);
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        try {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
        } finally {
            in.close();
        }
        return new String(buffer.toByteArray(), "UTF-8");
    }

    private void watchInstall() {
        if (installReceiver != null) return;
        installReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                int value = intent.getIntExtra(PayloadInstallService.EXTRA_PERCENT, 0);
                String stage = intent.getStringExtra(PayloadInstallService.EXTRA_STAGE);
                boolean done = intent.getBooleanExtra(PayloadInstallService.EXTRA_DONE, false);
                // 安装占 5%→70%
                int mapped = 5 + Math.round(value * 0.65f);
                showProgress(done ? "运行时就绪" : (stage == null ? "安装运行时" : stage),
                        done ? 70 : mapped, intent.getStringExtra(PayloadInstallService.EXTRA_DETAIL));
            }
        };
        IntentFilter filter = new IntentFilter(PayloadInstallService.ACTION_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installReceiver, filter);
        }
    }

    private void showProgress(final String phaseText, final int value, final String detailText) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (bootPanel != null) bootPanel.setVisibility(View.VISIBLE);
                if (phase != null) phase.setText(phaseText);
                if (bar != null) bar.setProgress(Math.max(0, Math.min(100, value)));
                if (percent != null) percent.setText(value + "%");
                if (detail != null) detail.setText(detailText == null ? "" : detailText);
                if (retry != null && value < 100) retry.setVisibility(View.GONE);
                View logButton = findViewById(R.id.btn_log);
                if (logButton != null && value < 100) logButton.setVisibility(View.GONE);
            }
        });
    }

    /** 失败时把最近的日志直接显示出来，方便用户截图反馈。 */
    private void showRecentLog() {
        String text = "日志文件：" + new File(new File(getFilesDir(), "logs"), "app.log").getAbsolutePath();
        try {
            File log = new File(new File(getFilesDir(), "logs"), "app.log");
            if (log.isFile()) {
                java.util.List<String> lines = new java.util.ArrayList<String>();
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(log), "UTF-8"));
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lines.add(line);
                        if (lines.size() > 120) lines.remove(0);
                    }
                } finally {
                    reader.close();
                }
                StringBuilder builder = new StringBuilder();
                for (String line : lines) builder.append(line).append('\n');
                text = builder.toString();
            } else {
                text = text + "\n（还没有日志）";
            }
        } catch (Throwable error) {
            text = "读取日志失败：" + error.getMessage();
        }
        android.widget.TextView view = new android.widget.TextView(this);
        view.setText(text);
        view.setTextSize(10f);
        view.setTextIsSelectable(true);
        view.setPadding(28, 28, 28, 28);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(view);
        new android.app.AlertDialog.Builder(this)
                .setTitle("最近日志（可长按复制）")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void setStateChip(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // 全屏模式下没有状态胶囊；保留方法以便以后加壳
                if (true) return;
            }
        });
    }

    private void fatal(String message) {
        LogFile.write("webui", "失败：" + message);
        if (bootPanel != null) bootPanel.setVisibility(View.VISIBLE);
        if (phase != null) phase.setText("启动失败");
        if (bar != null) bar.setProgress(0);
        if (percent != null) percent.setText("");
        if (detail != null) detail.setText(message);
        if (retry != null) retry.setVisibility(View.VISIBLE);
        View logButton = findViewById(R.id.btn_log);
        if (logButton != null) logButton.setVisibility(View.VISIBLE);
    }

    private void hideBootPanel() {
        if (bootPanel != null) bootPanel.setVisibility(View.GONE);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从后台回来：进程被系统杀掉时自动重启，不用用户手动点重试
        if (loaded && !loading && !WebUiHolder.alive() && WebUiHolder.url() == null) {
            LogFile.write("webui", "回到前台发现服务已退出，自动重启");
            loaded = false;
            failed = false;
            boot();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        if (installReceiver != null) {
            try {
                unregisterReceiver(installReceiver);
            } catch (RuntimeException ignored) {
            }
            installReceiver = null;
        }
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
        }
        super.onDestroy();
    }
}
