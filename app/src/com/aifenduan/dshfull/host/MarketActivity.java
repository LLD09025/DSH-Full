package com.aifenduan.dshfull.host;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件市场页：真实 {@code host/plugins/bundles|registries|install|remove}。
 *
 * <p>市场内容只来自运行时（pluginManager.listBundles / registries），不联网抓页面、
 * 不伪造包与渠道；渠道不可用时把结构化 unavailable 原样显示。安装/卸载都要二次确认。</p>
 */
public class MarketActivity extends HostPageActivity {

    private LinearLayout bundlesContainer;
    private LinearLayout registriesContainer;
    private TextView tvCaption;
    private TextView tvMarketNote;
    private Button btnInstall;

    private final List<HostData.BundleItem> bundles = new ArrayList<HostData.BundleItem>();
    private String registryError;
    private int registryCount;

    private static final class MarketData {
        final List<HostData.BundleItem> bundles;
        final List<HostData.RegistryItem> registries;
        final String registryError;

        MarketData(List<HostData.BundleItem> bundles, List<HostData.RegistryItem> registries,
                   String registryError) {
            this.bundles = bundles;
            this.registries = registries;
            this.registryError = registryError;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("MarketActivity", "onCreate");
            setContentView(R.layout.activity_market);

            bundlesContainer = findViewById(R.id.market_bundles);
            registriesContainer = findViewById(R.id.market_registries);
            tvCaption = findViewById(R.id.tv_caption);
            tvMarketNote = findViewById(R.id.tv_market_note);
            btnInstall = findViewById(R.id.btn_install);

            bindBack();
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
                }
            });
            btnInstall.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showInstallDialog(null);
                }
            });

            tvMarketNote.setText("市场内容来自运行时 host/plugins/bundles 与 host/plugins/registries；"
                    + "本页不联网抓市场页面。安装/卸载前都会二次确认。");
            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "MarketActivity");
        }
    }

    private void refresh() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<MarketData>() {
            @Override
            public MarketData run() throws Exception {
                List<HostData.BundleItem> bundleItems = HostData.pluginBundles();
                List<HostData.RegistryItem> registries = new ArrayList<HostData.RegistryItem>();
                String error = null;
                try {
                    registries = HostData.pluginRegistries();
                } catch (HostApiException registryFailure) {
                    // 渠道不可用是真实状态：原样展示，不用空列表冒充
                    error = registryFailure.userMessage();
                }
                return new MarketData(bundleItems, registries, error);
            }
        }, new Done<MarketData>() {
            @Override
            public void onResult(MarketData data) {
                bundles.clear();
                bundles.addAll(data.bundles);
                registryError = data.registryError;
                registryCount = data.registries.size();
                render(data.registries);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                bundles.clear();
                tvCaption.setText(HostApiProvider.get().describe());
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
            }
        });
    }

    private void render(List<HostData.RegistryItem> registries) {
        bundlesContainer.removeAllViews();
        registriesContainer.removeAllViews();

        for (final HostData.BundleItem bundle : bundles) {
            String subtitle = bundle.id;
            if (bundle.version != null) {
                subtitle += " · v" + bundle.version;
            }
            subtitle += bundle.installed ? " · 已安装" : " · 未安装";
            if (bundle.installed) {
                subtitle += bundle.enabled ? " · 已启用" : " · 已停用";
            }
            if (bundle.kind != null) {
                subtitle += " · " + bundle.kind;
            }
            addCard(bundlesContainer, bundle.name == null ? bundle.id : bundle.name, subtitle,
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View view) {
                            showBundleMenu(bundle);
                        }
                    });
        }
        if (bundles.isEmpty()) {
            addCard(bundlesContainer, "运行时没有 bundle",
                    "host/plugins/bundles 返回空列表（真实结果，不是加载失败）。", null);
        }

        if (registryError != null) {
            addCard(registriesContainer, "插件渠道不可用", registryError, null);
        } else {
            for (HostData.RegistryItem registry : registries) {
                addCard(registriesContainer, registry.id,
                        registry.url == null ? "（没有 url）" : registry.url, null);
            }
            if (registries.isEmpty()) {
                addCard(registriesContainer, "没有可用渠道",
                        "host/plugins/registries 返回空列表（真实结果）。", null);
            }
        }

        String caption = HostApiProvider.get().describe() + " · bundle " + bundles.size() + " 个";
        if (registryError != null) {
            caption += " · 渠道不可用";
        } else {
            caption += " · 渠道 " + registryCount + " 个";
        }
        tvCaption.setText(caption);
        setListState(STATE_CONTENT, null, null, null, null);
    }

    /** 往容器里塞一张卡片（列表项样式）。 */
    private void addCard(LinearLayout container, String title, String subtitle, View.OnClickListener listener) {
        View card = getLayoutInflater().inflate(R.layout.item_card, container, false);
        TextView titleView = card.findViewById(R.id.tv_item_title);
        TextView subtitleView = card.findViewById(R.id.tv_item_subtitle);
        titleView.setText(title);
        if (subtitle == null || subtitle.isEmpty()) {
            subtitleView.setVisibility(View.GONE);
        } else {
            subtitleView.setText(subtitle);
        }
        if (listener != null) {
            card.setOnClickListener(listener);
        } else {
            card.setClickable(false);
            card.setFocusable(false);
            card.findViewById(R.id.iv_item_icon).setVisibility(View.GONE);
        }
        container.addView(card);
    }

    // ---------------- bundle 操作 ----------------

    private void showBundleMenu(final HostData.BundleItem bundle) {
        List<String> actions = new ArrayList<String>();
        if (!bundle.installed) {
            actions.add("安装（二次确认）");
        } else {
            actions.add(bundle.enabled ? "停用" : "启用");
            actions.add("卸载（二次确认）");
        }
        actions.add("查看详情");
        new AlertDialog.Builder(this)
                .setTitle(bundle.name == null ? bundle.id : bundle.name)
                .setItems(actions.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (!bundle.installed) {
                            if (which == 0) {
                                showInstallConfirm(bundle.id);
                            } else {
                                showBundleDetail(bundle);
                            }
                            return;
                        }
                        if (which == 0) {
                            toggleBundle(bundle);
                        } else if (which == 1) {
                            showRemoveConfirm(bundle);
                        } else {
                            showBundleDetail(bundle);
                        }
                    }
                })
                .show();
    }

    private void toggleBundle(final HostData.BundleItem bundle) {
        final boolean enabled = !bundle.enabled;
        runAsync(new Job<Void>() {
            @Override
            public Void run() throws Exception {
                HostData.setPluginEnabled(bundle.id, enabled);
                return null;
            }
        }, new Done<Void>() {
            @Override
            public void onResult(Void ignored) {
                showMessage("已切换", bundle.id + " → " + (enabled ? "启用" : "停用")
                        + "\n（host/plugins/set-enabled）");
                refresh();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                showError("切换失败", error);
            }
        });
    }

    private void showRemoveConfirm(final HostData.BundleItem bundle) {
        new AlertDialog.Builder(this)
                .setTitle("卸载 " + (bundle.name == null ? bundle.id : bundle.name))
                .setMessage("spec：" + bundle.id + "\n\n会从 profile 移除这个 bundle。此操作不可撤销，"
                        + "确认后会再问一次。")
                .setPositiveButton("继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        new AlertDialog.Builder(MarketActivity.this)
                                .setTitle("确认卸载（第二次确认）")
                                .setMessage("确定卸载 " + bundle.id + " 吗？")
                                .setPositiveButton("卸载", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog2, int which2) {
                                        doRemove(bundle.id);
                                    }
                                })
                                .setNegativeButton(R.string.action_cancel, null)
                                .show();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void doRemove(final String spec) {
        tvCaption.setText("正在卸载 " + spec + " …");
        runAsync(new Job<Boolean>() {
            @Override
            public Boolean run() throws Exception {
                return HostData.removeBundle(spec);
            }
        }, new Done<Boolean>() {
            @Override
            public void onResult(Boolean removed) {
                showMessage("已卸载", spec + (removed == null ? "" : "\n（host/plugins/remove）"));
                refresh();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                refresh();
                showError("卸载失败", error);
            }
        });
    }

    private void showInstallDialog(String prefill) {
        final EditText input = new EditText(this);
        input.setHint("bundle spec，例如 @deepseek-ai/dsh-plugin-xxx");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setTextColor(getResources().getColor(R.color.dsh_text));
        if (prefill != null) {
            input.setText(prefill);
        }
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(48, 24, 48, 24);
        container.addView(input);
        new AlertDialog.Builder(this)
                .setTitle("安装插件 bundle（host/plugins/install）")
                .setView(container)
                .setPositiveButton("继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String spec = input.getText().toString().trim();
                        if (spec.isEmpty()) {
                            showMessage("spec 为空", "填写要安装的 bundle spec。");
                            return;
                        }
                        showInstallConfirm(spec);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void showInstallConfirm(final String spec) {
        new AlertDialog.Builder(this)
                .setTitle("确认安装")
                .setMessage("将由运行时插件管理器安装：\n" + spec
                        + "\n\n安装来源与内容由运行时决定，本 App 不校验也不替换内容；确认后会再问一次。")
                .setPositiveButton("继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        new AlertDialog.Builder(MarketActivity.this)
                                .setTitle("确认安装（第二次确认）")
                                .setMessage("确定安装 " + spec + " 吗？")
                                .setPositiveButton("安装", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog2, int which2) {
                                        doInstall(spec);
                                    }
                                })
                                .setNegativeButton(R.string.action_cancel, null)
                                .show();
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void doInstall(final String spec) {
        tvCaption.setText("正在安装 " + spec + " …（等运行时完成）");
        runAsync(new Job<java.util.Map<String, Object>>() {
            @Override
            public java.util.Map<String, Object> run() throws Exception {
                return HostData.installBundle(spec);
            }
        }, new Done<java.util.Map<String, Object>>() {
            @Override
            public void onResult(java.util.Map<String, Object> result) {
                String text = Json.write(result);
                if (text.length() > 2000) {
                    text = text.substring(0, 2000) + "…";
                }
                showScrollableText("安装完成：" + spec, "host/plugins/install 返回：\n" + text);
                refresh();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                refresh();
                showError("安装失败", error);
            }
        });
    }

    private void showBundleDetail(HostData.BundleItem bundle) {
        String raw = Json.write(bundle.raw);
        if (raw.length() > 1800) {
            raw = raw.substring(0, 1800) + "…";
        }
        showScrollableText(bundle.name == null ? bundle.id : bundle.name,
                "id：" + bundle.id
                        + "\nversion：" + (bundle.version == null ? "（无）" : bundle.version)
                        + "\ninstalled：" + bundle.installed
                        + "\nenabled：" + bundle.enabled
                        + "\nkind：" + (bundle.kind == null ? "（无）" : bundle.kind)
                        + "\n\n原始字段：\n" + raw);
    }
}
