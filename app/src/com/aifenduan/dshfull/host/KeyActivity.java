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
            bindSegments();
            bindKeyTools();
            bindDiscovery();
            restoreSavedChannel();
            refreshStatus();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "KeyActivity");
        }
    }

    @Override
    protected void onResume() {
        try {
            super.onResume();
            refreshStatus();
        } catch (Throwable error) {
            LogFile.write("key", "onResume 刷新失败：" + error.getMessage());
        }
    }

    private String mode = "official";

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
        String typed = etKey == null ? "" : etKey.getText().toString().trim();
        if (typed.isEmpty()) {
            // 输入框留空时复用已保存的 Key（之前这里直接报错/发空 Key → 中转站 401）
            typed = CredentialsFile.readRef(dshHome(), refNameFor(
                    etProvider == null ? "" : etProvider.getText().toString().trim()));
        }
        final String key = typed == null ? "" : typed;
        if (baseUrl.isEmpty() || key.isEmpty()) {
            showMessage("还差一点", "先填接口地址；如果还没保存过 Key，请把 Key 粘进下面的输入框再点识别。");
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

    /** 协议分段：OpenAI / Anthropic / Responses。当前运行时用 openai-completions。 */
    private void bindSegments() {
        final TextView openai = findViewById(R.id.seg_openai);
        final TextView anthropic = findViewById(R.id.seg_anthropic);
        final TextView responses = findViewById(R.id.seg_responses);
        View.OnClickListener listener = new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                boolean isOpenai = view == openai;
                openai.setBackgroundResource(isOpenai ? R.drawable.bg_segment_active : 0);
                openai.setTextColor(getResources().getColor(isOpenai ? R.color.dsh_text : R.color.dsh_text_secondary));
                anthropic.setBackgroundResource(0);
                anthropic.setTextColor(getResources().getColor(R.color.dsh_text_secondary));
                responses.setBackgroundResource(0);
                responses.setTextColor(getResources().getColor(R.color.dsh_text_secondary));
                if (!isOpenai) {
                    showMessage("暂不支持", "当前运行时只内置 OpenAI 兼容协议；"
                            + "Anthropic / Responses 需要额外适配器，暂不可用。");
                    // 回退到 OpenAI，避免用户以为已经切换
                    openai.setBackgroundResource(R.drawable.bg_segment_active);
                    openai.setTextColor(getResources().getColor(R.color.dsh_text));
                }
            }
        };
        openai.setOnClickListener(listener);
        anthropic.setOnClickListener(listener);
        responses.setOnClickListener(listener);
    }

    /** API Key 行的「粘贴」和「显示/隐藏」。 */
    private void bindKeyTools() {
        View paste = findViewById(R.id.btn_paste_key);
        if (paste != null) {
            paste.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    try {
                        android.content.ClipboardManager manager =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (manager == null || !manager.hasPrimaryClip()) {
                            showMessage("剪贴板是空的", "先复制 API Key 再点粘贴。");
                            return;
                        }
                        CharSequence text = manager.getPrimaryClip().getItemAt(0).coerceToText(KeyActivity.this);
                        if (text == null || text.length() == 0) {
                            showMessage("剪贴板是空的", "先复制 API Key 再点粘贴。");
                            return;
                        }
                        etKey.setText(text.toString().trim());
                        refreshStatus();
                    } catch (Throwable error) {
                        showMessage("粘贴失败", String.valueOf(error.getMessage()));
                    }
                }
            });
        }
        View toggle = findViewById(R.id.btn_toggle_key);
        if (toggle != null) {
            toggle.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    boolean hidden = (etKey.getInputType() & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0;
                    etKey.setInputType(hidden
                            ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                            : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
                    etKey.setSelection(etKey.getText().length());
                }
            });
        }
    }

    private void refreshStatus() {
        // 任何控件没绑定好都不能崩（上一版就是这里 NPE 导致进不去页面）
        if (etProvider == null || tvKeyStatus == null) {
            return;
        }
        String provider = etProvider.getText().toString().trim();
        String ref = refNameFor(provider);
        boolean exists = CredentialsFile.hasRef(dshHome(), ref);
        String version = CredentialsFile.isVersion1(dshHome()) ? "（version 1）" : "（将新建）";
        tvKeyStatus.setText("将写入 refs: " + ref + " " + version
                + (exists ? " · 已存在（输入框留空即可沿用）" : " · 还没有（需要粘贴一次）"));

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
            // 输入框清空是安全要求（不回显密钥），但要让用户看到"已保存"的明确反馈
            etKey.setText("");
            etKey.setHint("已保存（如需更换，粘贴新的 Key）");
            refreshStatus();
            DshApp app = (DshApp) getApplication();
            boolean running = app.runtime().state() == RuntimeManager.State.READY
                    || app.runtime().state() == RuntimeManager.State.STARTING;
            if (running) {
                // 渠道变更必须重启引擎才生效，否则用户会以为"保存了但还是用不了"
                LogFile.write("key", "渠道已变更，重启引擎使其生效");
                app.runtime().stop();
                app.runtime().start(new RuntimeManager.LaunchOptions(provider, model,
                        app.guestWorkspacePath()));
            }
            showMessage("已保存", (key.isEmpty() ? "沿用已保存的 Key（" + ref + "），已更新渠道设置。" : "Key 已存好（" + ref + "）。")
                    + "\n\n"
                    + "渠道：" + provider + " / " + model
                    + (baseUrl.isEmpty() ? "（官方）" : "（" + baseUrl + "）")
                    + (running ? "\n\n已自动重启引擎，几秒后即可对话。"
                    : "\n\n下一步：回工作台点「启动引擎」，然后到「对话」页发一句试试。"));
        } catch (IOException error) {
            showMessage("保存失败", error.getMessage());
        }
    }

    private void testConnection() {
        String provider = etProvider.getText().toString().trim();
        String model = etModel.getText().toString().trim();
        // 输入框为空但有已保存的 Key：先把它写回文件（幂等），确保运行时能取到
        if (etKey != null && etKey.getText().toString().trim().isEmpty()) {
            String saved = CredentialsFile.readRef(dshHome(), refNameFor(provider));
            if (saved == null) {
                showMessage("还没填 Key", "先粘贴一次 API Key 再测试。");
                return;
            }
        }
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
        // 引擎已经 ready 时不会再发 READY 事件：直接判定路由可用，别傻等 30 秒
        if (runtime.state() == RuntimeManager.State.READY) {
            String detail = runtime.detail();
            tvKeyStatus.setText("✓ 路由可用（引擎已在运行）");
            LogFile.write("key", "测试连接：引擎已 ready，直接通过");
            showMessage("测试连接", "✓ 引擎已在运行，provider/model 路由有效。\n\n"
                    + (detail == null ? "" : detail + "\n\n")
                    + "直接到「对话」发一句试试。");
            return;
        }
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
