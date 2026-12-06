package com.aifenduan.dshfull.host;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeInstaller;
import com.aifenduan.dshfull.runtime.RuntimeLayout;
import com.aifenduan.dshfull.runtime.RuntimeManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 首次运行自助向导：选包安装运行时 → 填 provider/model/API Key → 开始对话。
 *
 * <p>全部原生，无 WebView、不跳转 DSH Go、不联网下载：
 * 安装走 {@link PayloadPackageInstaller}（逐文件 sha256 + treeDigest）与
 * {@link RuntimeInstaller}（原子安装/current 指针/回滚）；Key 只写
 * {@code files/dsh-home/.credentials.yaml} 的 refs（0600），不打印。</p>
 */
public class FirstRunActivity extends Activity {

    public static final String PREFS = "dsh_full";
    public static final String KEY_FIRST_RUN_DONE = "first_run_done";

    private static final int REQ_PICK_PACKAGE = 501;
    private static final String DEFAULT_PROVIDER = "deepseek-official";
    private static final String DEFAULT_MODEL = "deepseek-chat";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView tvRuntimeStatus;
    private TextView tvProgress;
    private TextView tvKeyStatus;
    private EditText etProvider;
    private EditText etModel;
    private EditText etKey;
    private Button btnPick;
    private Button btnAuto;
    private Button btnRollback;
    private Button btnSaveKey;
    private Button btnTestKey;
    private boolean importing;
    private android.content.BroadcastReceiver installReceiver;

    public static boolean isDone(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_FIRST_RUN_DONE, false);
    }

    public static void markDone(Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_FIRST_RUN_DONE, true).apply();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("FirstRunActivity", "onCreate");
            setContentView(R.layout.activity_first_run);
            // 导入 200+ MB payload 需要几分钟：保持屏幕亮着，避免后台被系统冻结
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

            tvRuntimeStatus = findViewById(R.id.tv_runtime_status);
            tvProgress = findViewById(R.id.tv_progress);
            tvKeyStatus = findViewById(R.id.tv_key_status);
            etProvider = findViewById(R.id.et_provider);
            etModel = findViewById(R.id.et_model);
            etKey = findViewById(R.id.et_key);
            btnPick = findViewById(R.id.btn_pick_package);
            btnAuto = findViewById(R.id.btn_autodiscover);
            btnRollback = findViewById(R.id.btn_rollback);
            btnSaveKey = findViewById(R.id.btn_save_key);
            btnTestKey = findViewById(R.id.btn_test_key);

            RuntimeManager.LaunchOptions defaults = ((DshApp) getApplication()).launchOptions();
            etProvider.setText(defaults.provider == null ? DEFAULT_PROVIDER : defaults.provider);
            etModel.setText(defaults.model == null ? DEFAULT_MODEL : defaults.model);

            btnPick.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    pickPackage();
                }
            });
            btnAuto.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    autodiscover();
                }
            });
            btnRollback.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    rollback();
                }
            });
            btnSaveKey.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    saveKey();
                }
            });
            btnTestKey.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    testConnection();
                }
            });
            findViewById(R.id.btn_start_chat).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    markDone(FirstRunActivity.this);
                    startActivity(new Intent(FirstRunActivity.this, MainActivity.class));
                    finish();
                }
            });
            findViewById(R.id.btn_skip).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    markDone(FirstRunActivity.this);
                    startActivity(new Intent(FirstRunActivity.this, MainActivity.class));
                    finish();
                }
            });

            bindPermissions();
            refreshRuntimeStatus();
            refreshKeyStatus();
            maybeInstallBundled();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "FirstRunActivity");
        }
    }

    // ---------------- ⓪ 权限 ----------------

    private void bindPermissions() {
        findViewById(R.id.btn_perm_notifications).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestNotifications(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_accessibility).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showMessage("开启手机操控",
                        "接下来会跳到系统的「无障碍」页面：找到「DSH 手机操控」，打开开关。\n\n"
                                + "开启后 DSH 才能读取界面文字并点击、输入；随时可以在同一页面关掉。");
                Permissions.openAccessibilitySettings(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_overlay).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestOverlay(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_battery).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestBatteryUnrestricted(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_files).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestAllFiles(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_microphone).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestMicrophone(FirstRunActivity.this);
            }
        });
        findViewById(R.id.btn_perm_all).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                Permissions.requestNotifications(FirstRunActivity.this);
                Permissions.requestOverlay(FirstRunActivity.this);
            }
        });
        refreshPermissionSummary();
    }

    private void refreshPermissionSummary() {
        TextView summary = findViewById(R.id.tv_permission_summary);
        if (summary != null) {
            int granted = Permissions.grantedCount(this);
            int total = Permissions.totalCount();
            summary.setText("已开启 " + granted + "/" + total + "\n" + Permissions.summary(this));
            summary.setTextColor(getResources().getColor(
                    granted >= total ? R.color.dsh_accent : R.color.dsh_text_secondary));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionSummary();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPermissionSummary();
    }

    /** 装完并且已有 Key 时，自动启动引擎，用户不用再点。 */
    private void autoStartEngine() {
        try {
            String provider = etProvider.getText().toString().trim();
            String model = etModel.getText().toString().trim();
            if (provider.isEmpty() || model.isEmpty()) {
                return;
            }
            ((DshApp) getApplication()).saveLaunchDefaults(provider, model, null);
            ((DshApp) getApplication()).runtime().start(
                    new com.aifenduan.dshfull.runtime.RuntimeManager.LaunchOptions(provider, model,
                            new File(getFilesDir(), "workspace").getAbsolutePath()));
            tvProgress.setText("正在启动引擎…（成功后回工作台可看到 ready）");
            LogFile.write("FirstRun", "安装完成后自动启动引擎：" + provider + "/" + model);
        } catch (Throwable error) {
            LogFile.write("FirstRun", "自动启动引擎失败：" + error.getMessage());
        }
    }

    /**
     * 内置运行时：APK 自带引擎，首次打开自动释放并安装，用户不用选包。
     * 只有运行时未安装、且 APK 里确实带了 payload 时才触发。
     */
    private void maybeInstallBundled() {
        if (!BundledRuntime.isBundled(this)) {
            return;
        }
        File runtimeRoot = new File(getFilesDir(), "runtime");
        String current = new RuntimeLayout(runtimeRoot).currentVersion();
        if (current != null) {
            tvProgress.setText("内置运行时已安装：" + current);
            return;
        }
        if (PayloadInstallService.isFinished() && PayloadInstallService.error() == null) {
            tvProgress.setText("运行时已安装：" + PayloadInstallService.detailText());
            return;
        }
        // 已在进行中（例如从后台回来）：直接接上进度
        if (!PayloadInstallService.isFinished() && PayloadInstallService.percent() > 0) {
            tvProgress.setText(PayloadInstallService.stageText() + " · "
                    + PayloadInstallService.percent() + "%");
        }
        if (installReceiver == null) {
            installReceiver = new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, Intent intent) {
                    if (intent == null) return;
                    final boolean done = intent.getBooleanExtra(PayloadInstallService.EXTRA_DONE, false);
                    final String stage = intent.getStringExtra(PayloadInstallService.EXTRA_STAGE);
                    final int percent = intent.getIntExtra(PayloadInstallService.EXTRA_PERCENT, 0);
                    final String detail = intent.getStringExtra(PayloadInstallService.EXTRA_DETAIL);
                    final String error = intent.getStringExtra(PayloadInstallService.EXTRA_ERROR);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            android.widget.ProgressBar bar = findViewById(R.id.progress_import);
                            if (bar != null && percent > 0) bar.setProgress(percent);
                            tvProgress.setText((stage == null ? "" : stage) + " · " + percent + "%"
                                    + (detail == null || detail.isEmpty() ? "" : " · " + detail));
                            if (done) {
                                ((DshApp) getApplication()).runtime().refresh();
                                refreshRuntimeStatus();
                                if (error != null) {
                                    showMessage("运行时安装失败", error
                                            + "\n\n可以点「选择安装包」手动导入，或用设置里的崩溃日志反馈。");
                                } else {
                                    android.widget.ProgressBar doneBar = findViewById(R.id.progress_import);
                                    if (doneBar != null) doneBar.setProgress(66);
                                    String provider = etProvider == null ? "" : etProvider.getText().toString().trim();
                                    boolean hasKey = provider != null && !provider.isEmpty()
                                            && CredentialsFile.hasRef(new File(getFilesDir(), "dsh-home"),
                                            refNameFor(provider));
                                    if (hasKey) {
                                        showMessage("运行时安装完成",
                                                "已检测到 API Key，正在自动启动引擎…\n\n启动成功后可以直接开始对话。");
                                        autoStartEngine();
                                    } else {
                                        showMessage("运行时安装完成",
                                                "引擎已就绪。\n\n下一步：填 provider / model / API Key，然后回工作台点「启动引擎」。");
                                    }
                                }
                            }
                        }
                    });
                }
            };
            android.content.IntentFilter progressFilter =
                    new android.content.IntentFilter(PayloadInstallService.ACTION_PROGRESS);
            // Android 13+（targetSdk 34）要求显式声明导出标志：这个广播只来自本 App 的服务
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(installReceiver, progressFilter, android.content.Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(installReceiver, progressFilter);
            }
        }
        tvProgress.setText("正在后台安装内置运行时…\n"
                + "可以退出 App 或切到别的应用，进度看通知栏；装完回来即可。");
        PayloadInstallService.start(this);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_PACKAGE || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        try {
            File copied = copyToCache(data.getData());
            importPackage(copied, true);
        } catch (IOException error) {
            showMessage("读取安装包失败", error.getMessage() + "\n\n如果来自云盘/文档提供方，可能不允许直接读取；换用本地文件再试。");
        }
    }

    // ---------------- ① 安装 ----------------

    private void pickPackage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_PICK_PACKAGE);
        } catch (RuntimeException error) {
            showMessage("无法打开文件选择器", String.valueOf(error.getMessage()));
        }
    }

    private void autodiscover() {
        List<File> candidates = new ArrayList<File>();
        File[] dirs = new File[]{
                new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "dsh-full"),
                new File("/sdcard/Download/dsh-full")
        };
        for (File dir : dirs) {
            File[] children;
            try {
                children = dir.listFiles();
            } catch (RuntimeException denied) {
                continue;
            }
            if (children == null) {
                continue;
            }
            for (File child : children) {
                String name = child.getName().toLowerCase();
                if (child.isFile() && (name.endsWith(".tar.gz") || name.endsWith(".tgz")
                        || name.endsWith(".zip"))) {
                    candidates.add(child);
                }
            }
        }
        if (candidates.isEmpty()) {
            showMessage("没有自动发现安装包",
                    "请把 .tar.gz / .zip 安装包放到 /sdcard/Download/dsh-full/，或点「选择安装包」用系统文件选择器。\n\n"
                            + "（本 App 不联网下载运行时。）");
            return;
        }
        final File chosen = candidates.get(0);
        new AlertDialog.Builder(this)
                .setTitle("发现 " + candidates.size() + " 个安装包")
                .setMessage("使用：" + chosen.getAbsolutePath() + "\n大小：" + (chosen.length() / 1024 / 1024) + " MB")
                .setPositiveButton("安装", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        importPackage(chosen, false);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void importPackage(final File packageFile, final boolean deleteAfter) {
        if (importing) {
            return;
        }
        importing = true;
        setButtonsEnabled(false);
        tvProgress.setText("准备导入：" + packageFile.getName()
                + "\n（约 200 MB，需要几分钟；请保持 App 在前台，屏幕不会自动熄灭）");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    verifySiblingSha256(packageFile);
                    PayloadPackageInstaller installer = new PayloadPackageInstaller(
                            new File(getFilesDir(), "runtime"),
                            android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a",
                            android.os.Build.VERSION.SDK_INT,
                            getCacheDir());
                    PayloadPackageInstaller.ImportResult result = installer.importPackage(packageFile,
                            new PayloadPackageInstaller.Progress() {
                                @Override
                                public void report(final String stage, final int percent, final String detail) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            android.widget.ProgressBar bar = findViewById(R.id.progress_import);
                                            if (bar != null) {
                                                bar.setProgress(percent);
                                            }
                                            tvProgress.setText(stage + " · " + percent + "%"
                                                    + (detail == null ? "" : " · " + detail));
                                        }
                                    });
                                }
                            });
                    final String summary = "已安装运行时 " + result.version
                            + "\n文件 " + result.filesExtracted + " 个 · " + (result.bytesExtracted / 1024 / 1024) + " MB"
                            + (result.previousVersion == null ? "" : "\n上一版（可回滚）：" + result.previousVersion);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            HostPluginSync.sync(FirstRunActivity.this);
                            ((DshApp) getApplication()).runtime().refresh();
                            refreshRuntimeStatus();
                            tvProgress.setText("✓ 安装完成：" + result.version);
                            android.widget.ProgressBar doneBar = findViewById(R.id.progress_import);
                            if (doneBar != null) {
                                doneBar.setProgress(66);
                            }
                            showMessage("运行时安装完成", summary + "\n\n下一步：填 provider / model / API Key。");
                        }
                    });
                } catch (final Exception error) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            tvProgress.setText("安装失败：" + describe(error));
                            showMessage("安装失败", describe(error)
                                    + "\n\n安装失败不会改动当前版本（RuntimeInstaller 的 current 指针保持不变）。");
                        }
                    });
                } finally {
                    importing = false;
                    if (deleteAfter) {
                        // 只删自己复制到 cache 的临时副本，绝不删用户 /sdcard 上的原包
                        packageFile.delete();
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            setButtonsEnabled(true);
                        }
                    });
                }
            }
        }, "first-run-import").start();
    }

    /** 如果安装包旁边有同名 .sha256，先校验整包；没有就依赖包内逐文件清单。 */
    private static void verifySiblingSha256(File packageFile) throws IOException {
        File hashFile = new File(packageFile.getParentFile(), packageFile.getName() + ".sha256");
        if (!hashFile.isFile()) {
            return;
        }
        String text = readText(hashFile).trim();
        String expected = text.split("\\s+")[0];
        if (expected.length() != 64) {
            throw new IOException("同目录 .sha256 文件格式不对，拒绝导入");
        }
        String actual = PayloadPackageInstaller.sha256Hex(packageFile);
        if (!actual.equalsIgnoreCase(expected)) {
            throw new IOException("安装包整包 sha256 不符，拒绝导入");
        }
    }

    private void rollback() {
        final RuntimeInstaller installer = new RuntimeInstaller(
                new File(getFilesDir(), "runtime"), deviceAbi(), android.os.Build.VERSION.SDK_INT);
        setButtonsEnabled(false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    RuntimeInstaller.RollbackResult result = installer.rollback();
                    final String message = "已回滚：" + (result.from == null ? "?" : result.from) + " → " + result.to;
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            HostPluginSync.sync(FirstRunActivity.this);
                            ((DshApp) getApplication()).runtime().refresh();
                            refreshRuntimeStatus();
                            tvProgress.setText(message);
                            showMessage("回滚完成", message);
                        }
                    });
                } catch (final Exception error) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showMessage("无法回滚", describe(error));
                        }
                    });
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            setButtonsEnabled(true);
                        }
                    });
                }
            }
        }, "first-run-rollback").start();
    }

    private void refreshRuntimeStatus() {
        File runtimeRoot = new File(getFilesDir(), "runtime");
        RuntimeLayout layout = new RuntimeLayout(runtimeRoot);
        String current = layout.currentVersion();
        boolean launcherReady = ((DshApp) getApplication()).runtime().isReady();
        StringBuilder sb = new StringBuilder();
        if (current == null) {
            sb.append("运行时：未安装。请选择本地安装包（.tar.gz/.zip）。");
        } else {
            sb.append("运行时：已安装 ").append(current);
            String previous = layout.previousVersion();
            if (previous != null) {
                sb.append("（可回滚到 ").append(previous).append("）");
            }
            File dir = layout.versionDir(current);
            if (dir != null && !new File(dir, "payload.json").isFile()) {
                sb.append("\n⚠ 版本目录缺 payload.json，建议重新安装");
            }
            sb.append("\n启动器：");
            sb.append(launcherReady ? "就绪" : "未就绪（需要 native proot/loader 与运行数据）");
        }
        tvRuntimeStatus.setText(sb.toString());
    }

    // ---------------- ② Key ----------------

    private void refreshKeyStatus() {
        File dshHome = new File(getFilesDir(), "dsh-home");
        String provider = etProvider.getText().toString().trim();
        String ref = refNameFor(provider);
        boolean exists = CredentialsFile.hasRef(dshHome, ref);
        String version = CredentialsFile.isVersion1(dshHome) ? "（version 1）" : "";
        tvKeyStatus.setText("将写入：" + CredentialsFile.FILE_NAME + " → refs: " + ref
                + version + (exists ? " · 已存在" : ""));
    }

    private void saveKey() {
        String provider = etProvider.getText().toString().trim();
        String model = etModel.getText().toString().trim();
        String key = etKey.getText().toString().trim();
        if (provider.isEmpty() || model.isEmpty()) {
            showMessage("还没填完", "provider 和 model 都要填，例如 deepseek-official / deepseek-chat。");
            return;
        }
        if (key.isEmpty()) {
            showMessage("还没填 Key", "把 API Key 粘进来；它只会写到本机凭据文件，不会显示。");
            return;
        }
        String ref = refNameFor(provider);
        try {
            File dshHome = new File(getFilesDir(), "dsh-home");
            CredentialsFile.writeRef(dshHome, ref, key);
            ((DshApp) getApplication()).saveLaunchDefaults(provider, model, null);
            etKey.setText("");
            refreshKeyStatus();
            android.widget.ProgressBar bar = findViewById(R.id.progress_import);
            if (bar != null) {
                bar.setProgress(100);
            }
            showMessage("已保存",
                    "已写入 " + CredentialsFile.FILE_NAME + " 的 refs: " + ref + "（权限 0600）。\n"
                            + "provider/model 已记住：" + provider + " / " + model + "\n\n"
                            + "本页不会回显 Key，也不会把它写进日志或上传。");
        } catch (IOException error) {
            showMessage("保存失败", error.getMessage());
        }
    }

    private void testConnection() {
        String provider = etProvider.getText().toString().trim();
        String model = etModel.getText().toString().trim();
        if (provider.isEmpty() || model.isEmpty()) {
            showMessage("还没填完", "provider 和 model 都要填。");
            return;
        }
        final RuntimeManager runtime = ((DshApp) getApplication()).runtime();
        runtime.refresh();
        if (runtime.state() == RuntimeManager.State.NOT_INSTALLED) {
            showMessage("先安装运行时", "运行时未安装，无法测试模型连接。先在上面安装本地安装包。");
            return;
        }
        ((DshApp) getApplication()).saveLaunchDefaults(provider, model, null);
        tvProgress.setText("正在测试连接（SDK initialize）…");
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> outcome = new AtomicReference<String>("等待超时（30s）");
        final RuntimeManager.Listener listener = new RuntimeManager.Listener() {
            @Override
            public void onStateChanged(RuntimeManager.State state, final String detail) {
                if (state == RuntimeManager.State.READY) {
                    outcome.set("✓ 初始化成功：" + detail);
                    latch.countDown();
                } else if (state == RuntimeManager.State.ERROR) {
                    outcome.set("✗ 初始化失败：" + detail);
                    latch.countDown();
                }
            }
        };
        runtime.addListener(listener);
        runtime.start(new RuntimeManager.LaunchOptions(provider, model,
                ((DshApp) getApplication()).guestWorkspacePath()));
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    latch.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                runtime.removeListener(listener);
                final String result = outcome.get();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        tvProgress.setText("连接测试：" + result);
                        showMessage("测试连接", result
                                + "\n\n说明：这里用 SDK initialize 验证 provider/model 路由能否解析；"
                                + "不代表已发出模型请求。");
                    }
                });
            }
        }, "first-run-test").start();
    }

    /** provider → 凭据 ref 名：deepseek* → DEEPSEEK_API_KEY；其它渠道 → <PROVIDER>_API_KEY。 */
    static String refNameFor(String provider) {
        String normalized = provider == null ? "" : provider.trim();
        String upper = normalized.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]+", "_");
        if (upper.isEmpty()) {
            upper = "CUSTOM";
        }
        if (upper.startsWith("DEEPSEEK")) {
            return "DEEPSEEK_API_KEY";
        }
        return upper + "_API_KEY";
    }

    // ---------------- 工具 ----------------

    private String deviceAbi() {
        return android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "arm64-v8a";
    }

    private File copyToCache(Uri uri) throws IOException {
        String displayName = "package.tar.gz";
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && !value.isEmpty()) {
                        displayName = value.replaceAll("[^A-Za-z0-9._-]", "_");
                    }
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        File dir = new File(getCacheDir(), "first-run");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建临时目录");
        }
        File target = new File(dir, System.currentTimeMillis() + "-" + displayName);
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("无法读取所选文件");
        }
        OutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        return target;
    }

    private void setButtonsEnabled(boolean enabled) {
        btnPick.setEnabled(enabled);
        btnAuto.setEnabled(enabled);
        btnRollback.setEnabled(enabled);
        btnSaveKey.setEnabled(enabled);
        btnTestKey.setEnabled(enabled);
    }

    private void showMessage(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message == null ? "" : message)
                .setPositiveButton(R.string.action_ok, null)
                .show();
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private static String readText(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), "UTF-8");
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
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
        super.onDestroy();
    }
}
