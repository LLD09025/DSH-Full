package com.aifenduan.dshfull.host;

import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeManager;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 模型与 API Key：一屏填完 provider / model / Key，直接写入本机运行时凭据文件。
 *
 * <p>与 Host API 无关——即使运行时还没启动、Host 通道没连上，也能先把 Key 存好。
 * Key 只写 {@code files/dsh-home/.credentials.yaml} 的 refs（0600），界面不回显、不进日志。</p>
 */
public class KeyActivity extends HostPageActivity {

    static final String DEFAULT_PROVIDER = "deepseek-official";
    static final String DEFAULT_MODEL = "deepseek-chat";

    private EditText etProvider;
    private EditText etModel;
    private EditText etKey;
    private EditText etBaseUrl;
    private TextView tvKeyStatus;
    private TextView tvStorage;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_key);
            etProvider = findViewById(R.id.et_provider);
            etModel = findViewById(R.id.et_model);
            etKey = findViewById(R.id.et_key);
        etBaseUrl = findViewById(R.id.et_base_url);
            tvKeyStatus = findViewById(R.id.tv_key_status);
            tvStorage = findViewById(R.id.tv_storage_detail);

            RuntimeManager.LaunchOptions defaults =
                    ((DshApp) getApplication()).launchOptions();
            etProvider.setText(defaults.provider == null ? DEFAULT_PROVIDER : defaults.provider);
            etModel.setText(defaults.model == null ? DEFAULT_MODEL : defaults.model);

            findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    finish();
                }
            });
            findViewById(R.id.btn_save_key).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    saveKey();
                }
            });
            findViewById(R.id.btn_test_key).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    testConnection();
                }
            });
            etProvider.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View view, boolean hasFocus) {
                    if (!hasFocus) refreshStatus();
                }
            });
            bindModeButtons();
        bindAdvancedToggle();
        bindDiscovery();
        refreshStatus();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "KeyActivity");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private String mode = "official";

    private void bindModeButtons() {
        View official = findViewById(R.id.btn_mode_official);
        View relay = findViewById(R.id.btn_mode_relay);
        if (official != null) official.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                applyMode("official");
            }
        });
        if (relay != null) relay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                applyMode("relay");
            }
        });
        restoreSavedChannel();
    }

    /**
     * 恢复已保存的渠道（重要 BUG 修复）：
     * 之前每次进这个页面都会把 provider/model 重置成官方默认，用户再点保存就把中转站配置冲掉了，
     * 表现为"明明填过 Key 又变回没配置"。
     */
    private void restoreSavedChannel() {
        RuntimeManager.LaunchOptions saved = ((DshApp) getApplication()).launchOptions();
        String provider = saved.provider == null ? "" : saved.provider.trim();
        String model = saved.model == null ? "" : saved.model.trim();
        String baseUrl = readPatchBaseUrl();
        if (!provider.isEmpty()) etProvider.setText(provider);
        if (!model.isEmpty() && etModel != null) etModel.setText(model);
        if (etBaseUrl != null && !baseUrl.isEmpty()) etBaseUrl.setText(baseUrl);
        boolean relay = !baseUrl.isEmpty() || (!provider.isEmpty() && !DEFAULT_PROVIDER.equals(provider));
        applyModeAppearance(relay ? "relay" : "official");
        LogFile.write("key", "打开填 Key 页：渠道=" + provider + " 模型=" + model
                + " 地址=" + (baseUrl.isEmpty() ? "（官方）" : baseUrl));
    }

    /** 从已写入的 patch 里读回 baseURL（不解析 YAML，只找那一行）。 */
    private String readPatchBaseUrl() {
        File patch = new File(dshHome(), "custom-provider.patch.yml");
        if (!patch.isFile()) return "";
        java.io.BufferedReader reader = null;
        try {
            reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.FileInputStream(patch), "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("baseURL:")) {
                    return trimmed.substring("baseURL:".length()).trim();
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (reader != null) { try { reader.close(); } catch (Exception ignored) { } }
        }
        return "";
    }

    /** 只改按钮外观 + 高级设置展开状态，不动输入框内容。 */
    private void applyModeAppearance(String next) {
        mode = next;
        View official = findViewById(R.id.btn_mode_official);
        View relay = findViewById(R.id.btn_mode_relay);
        if (official != null) {
            official.setBackgroundResource("official".equals(next)
                    ? R.drawable.bg_button_primary : R.drawable.bg_button_ghost);
        }
        if (relay != null) {
            relay.setBackgroundResource("relay".equals(next)
                    ? R.drawable.bg_button_primary : R.drawable.bg_button_ghost);
        }
        View advanced = findViewById(R.id.advanced_container);
        if (advanced != null && "relay".equals(next)) advanced.setVisibility(View.VISIBLE);
        refreshStatus();
    }

    private void applyMode(String next) {
        mode = next;
        // 注意：这个函数只在用户主动点按钮时调用；进入页面请用 restoreSavedChannel()
        if ("official".equals(next)) {
            etProvider.setText(DEFAULT_PROVIDER);
            if (etModel != null) etModel.setText(DEFAULT_MODEL);
            if (etBaseUrl != null) etBaseUrl.setText("");
        } else {
            etProvider.setText("my-relay");
            if (etModel != null) etModel.setText("deepseek-v4.1-flash");
            if (etBaseUrl != null && etBaseUrl.getText().toString().trim().isEmpty()) {
                // 只给占位符，不把任何具体中转站写进安装包
                etBaseUrl.setText("https://");
            }
        }
        View official = findViewById(R.id.btn_mode_official);
        View relay = findViewById(R.id.btn_mode_relay);
        if (official != null) {
            official.setBackgroundResource("official".equals(next)
                    ? R.drawable.bg_button_primary : R.drawable.bg_button_ghost);
        }
        if (relay != null) {
            relay.setBackgroundResource("relay".equals(next)
                    ? R.drawable.bg_button_primary : R.drawable.bg_button_ghost);
        }
        View advanced = findViewById(R.id.advanced_container);
        if (advanced != null && "relay".equals(next)) advanced.setVisibility(View.VISIBLE);
        refreshStatus();
    }

    private void bindAdvancedToggle() {
        final View container = findViewById(R.id.advanced_container);
        final TextView toggle = findViewById(R.id.tv_advanced_toggle);
        if (container == null || toggle == null) return;
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                boolean show = container.getVisibility() != View.VISIBLE;
                container.setVisibility(show ? View.VISIBLE : View.GONE);
                toggle.setText(show ? R.string.key_advanced_hide : R.string.key_advanced_show);
            }
        });
    }

    /** 自动识别：拿地址 + Key 去 /models 拉列表，选一个就填进模型框。 */
    private void bindDiscovery() {
        View button = findViewById(R.id.btn_discover_models);
        if (button == null) return;
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                discoverModels();
            }
        });
    }

    private void discoverModels() {
        final String baseUrl = etBaseUrl == null ? "" : etBaseUrl.getText().toString().trim();
        final String key = etKey == null ? "" : etKey.getText().toString().trim();
        if (baseUrl.isEmpty() || key.isEmpty()) {
            showMessage("还差一点", getString(R.string.discover_need_input));
            return;
        }
        tvKeyStatus.setText("正在识别模型…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final java.util.List<String> models = ModelDiscovery.fetch(baseUrl, key);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            LogFile.write("models", "页面已关闭，丢弃识别结果");
                            return;
                        }
                        if (models.isEmpty()) {
                            tvKeyStatus.setText("识别失败，可手动填模型名");
                            showMessage("没识别到", getString(R.string.discover_failed));
                            return;
                        }
                        tvKeyStatus.setText("识别到 " + models.size() + " 个模型");
                        final CharSequence[] items = models.toArray(new CharSequence[0]);
                        new android.app.AlertDialog.Builder(KeyActivity.this)
                                .setTitle("选一个模型")
                                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(android.content.DialogInterface dialog, int which) {
                                        if (etModel != null) {
                                            etModel.setText(models.get(which));
                                        }
                                        refreshStatus();
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                    }
                });
            }
        }, "model-discovery").start();
    }

    private File dshHome() {
        return new File(getFilesDir(), "dsh-home");
    }

    private void refreshStatus() {
        String provider = etProvider.getText().toString().trim();
        String ref = refNameFor(provider);
        boolean exists = CredentialsFile.hasRef(dshHome(), ref);
        String version = CredentialsFile.isVersion1(dshHome()) ? "（version 1）" : "（将新建）";
        tvKeyStatus.setText("将写入 refs: " + ref + " " + version
                + (exists ? " · 已存在（输入框留空即可沿用）" : " · 还没有（需要粘贴一次）"));
        tvStorage.setText("保存位置：" + CredentialsFile.fileFor(dshHome()).getAbsolutePath()
                + "\n权限 0600，只在本机；界面不回显，也不会写进日志或上传。"
                + "\n\n启动引擎后，运行时从这里读取 " + ref + " 发起模型请求。");
    }

    private void saveKey() {
        String provider = etProvider.getText().toString().trim();
        String model = etModel.getText().toString().trim();
        String key = etKey.getText().toString().trim();
        if (provider.isEmpty() || model.isEmpty()) {
            showMessage("还没填完", "provider 和 model 都要填，例如 deepseek-official / deepseek-chat。");
            return;
        }
        String ref = refNameFor(provider);
        String baseUrl = etBaseUrl == null ? "" : etBaseUrl.getText().toString().trim();
        boolean alreadyStored = CredentialsFile.hasRef(dshHome(), ref);
        if (key.isEmpty() && !alreadyStored) {
            showMessage("还没填 Key", "把 API Key 粘进来；它只会写到本机凭据文件，不会显示。\n\n"
                    + "如果你之前已经存过 Key，这里留空直接点保存即可（当前 refs 里没有 " + ref + "）。");
            return;
        }
        try {
            if (!key.isEmpty()) {
                CredentialsFile.writeRef(dshHome(), ref, key);
            }
            writeProviderPatch(provider, model, baseUrl, ref);
            ((DshApp) getApplication()).saveLaunchDefaults(provider, model, null);
            etKey.setText("");
            refreshStatus();
            showMessage("已保存", (key.isEmpty() ? "沿用已保存的 Key（" + ref + "），已更新渠道设置。" : "Key 已存好（" + ref + "）。")
                    + "\n\n"
                    + "渠道：" + provider + " / " + model
                    + (baseUrl.isEmpty() ? "（官方）" : "（" + baseUrl + "）")
                    + "\n\n下一步：回工作台点「启动引擎」，然后到「对话」页发一句试试。");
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
            showMessage("先安装运行时", "运行时还没安装，无法验证路由。Key 可以先保存，装好运行时再测。");
            return;
        }
        ((DshApp) getApplication()).saveLaunchDefaults(provider, model, null);
        tvKeyStatus.setText("正在验证路由（SDK initialize）…");
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> outcome = new AtomicReference<String>("等待超时（30s）");
        final RuntimeManager.Listener listener = new RuntimeManager.Listener() {
            @Override
            public void onStateChanged(RuntimeManager.State state, final String detail) {
                if (state == RuntimeManager.State.READY) {
                    outcome.set("✓ 路由可用：" + detail);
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
                        refreshStatus();
                        LogFile.write("key", "测试连接结果：" + result.replace("\n", " "));
                        if (!isFinishing() && !isDestroyed()) {
                            tvKeyStatus.setText("测试结果：" + result);
                        }
                        showMessage("测试连接", result
                                + "\n\n说明：这里用 SDK initialize 验证 provider/model 能否解析，"
                                + "不等于已发出模型请求。");
                    }
                });
            }
        }, "key-test").start();
    }

    /** 中转站/自建网关：写 custom-provider.patch.yml；留空则删除，回到内置官方渠道。 */
    private void writeProviderPatch(String provider, String model, String baseUrl, String ref) {
        java.io.File patch = new java.io.File(dshHome(), "custom-provider.patch.yml");
        String text = ProviderPatch.build(provider, model, baseUrl, ref);
        try {
            if (text == null) {
                if (patch.exists() && patch.delete()) {
                    LogFile.write("key", "已移除自定义渠道 patch，回到内置官方渠道");
                }
                return;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(patch);
            try {
                out.write(text.getBytes("UTF-8"));
                out.flush();
                out.getFD().sync();
            } finally {
                out.close();
            }
            LogFile.write("key", "已写入自定义渠道 patch：" + ProviderPatch.safeId(provider) + " → " + baseUrl);
        } catch (IOException error) {
            LogFile.write("key", "写自定义渠道 patch 失败：" + error.getMessage());
        }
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
}
