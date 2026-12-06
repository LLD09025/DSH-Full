package com.aifenduan.dshfull.host;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型页：真实 {@code host/models/list}（providers + models 透传）。
 * 写 Key / 测试连接 / 选择模型在 host/1 第一期缺失，按钮给出明确说明。
 */
public class ModelsActivity extends HostPageActivity {

    private final List<Object> payloads = new ArrayList<Object>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_models);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= 0 && position < payloads.size()) {
                        showPayload(payloads.get(position));
                    }
                }
            });

            bindBack();
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
            refreshCredentials();
                }
            });
            findViewById(R.id.btn_write_key).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    // Key 不走 Host API：直接写运行时凭据文件，见 KeyActivity。
                    startActivity(new Intent(ModelsActivity.this, KeyActivity.class));
                }
            });
            findViewById(R.id.btn_test).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showUnavailable("测试连接",
                            "host/1 第一期没有“测试模型连接”方法：models/list 只列目录，不会发起真实推理请求。\n\n"
                                    + "要验证模型是否可用，请在对话里发一条短消息（SDK 通道），"
                                    + "而不是在这里伪造“连接成功”。");
                }
            });

            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "ModelsActivity");
        }
    }

    /** 已配置凭据：只显示 ref 名与数量，运行时从不返回密钥。 */
    private void refreshCredentials() {
        runAsync(new Job<HostData.CredentialStatus>() {
            @Override
            public HostData.CredentialStatus run() throws Exception {
                return HostData.credentialsStatus();
            }
        }, new Done<HostData.CredentialStatus>() {
            @Override
            public void onResult(HostData.CredentialStatus status) {
                String text = status.count == 0
                        ? "已配置凭据：无（先在「模型与 API Key」里保存 Key）"
                        : "已配置凭据：" + String.join("、", status.refs);
                android.widget.TextView caption = findViewById(R.id.tv_caption);
                if (caption != null) caption.setText(text);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                android.widget.TextView caption = findViewById(R.id.tv_caption);
                if (caption != null) caption.setText("凭据状态不可用：" + errorText(error));
            }
        });
    }

    private void refresh() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<List<HostData.ProviderItem>>() {
            @Override
            public List<HostData.ProviderItem> run() throws Exception {
                return HostData.listModels();
            }
        }, new Done<List<HostData.ProviderItem>>() {
            @Override
            public void onResult(List<HostData.ProviderItem> providers) {
                render(providers);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                payloads.clear();
                setCaption(HostApiProvider.get().describe());
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
            }
        });
    }

    private void render(List<HostData.ProviderItem> providers) {
        payloads.clear();
        List<CardItem> cards = new ArrayList<CardItem>();
        int models = 0;
        for (HostData.ProviderItem provider : providers) {
            payloads.add(provider);
            cards.add(new CardItem("渠道 · " + (provider.label == null ? provider.id : provider.label),
                    "id " + provider.id + " · " + provider.models.size() + " 个模型", 0, provider));
            for (HostData.ModelInfo model : provider.models) {
                payloads.add(model);
                models++;
                String subtitle = "id " + model.id;
                if (model.context != null) {
                    subtitle += " · 上下文 " + model.context;
                }
                cards.add(new CardItem(model.label == null ? model.id : model.label, subtitle, 0, model));
            }
        }
        cardAdapter.setItems(cards);
        setCaption(HostApiProvider.get().describe() + " · " + providers.size() + " 个渠道 / " + models + " 个模型");
        if (providers.isEmpty()) {
            setListState(STATE_EMPTY, "模型目录为空",
                    "Host 已连接但没有返回任何 provider/model。这是真实结果，不是加载失败。", null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void showPayload(Object payload) {
        StringBuilder message = new StringBuilder();
        Map<String, Object> raw;
        if (payload instanceof HostData.ProviderItem) {
            HostData.ProviderItem provider = (HostData.ProviderItem) payload;
            message.append("渠道 id：").append(provider.id).append('\n');
            message.append("名称：").append(provider.label == null ? "（无）" : provider.label).append('\n');
            message.append("模型数：").append(provider.models.size()).append('\n');
            raw = provider.raw;
            message.append("\n选择渠道需要 Host API（host/1 第一期未提供）。");
        } else if (payload instanceof HostData.ModelInfo) {
            HostData.ModelInfo model = (HostData.ModelInfo) payload;
            message.append("模型 id：").append(model.id).append('\n');
            message.append("名称：").append(model.label == null ? "（无）" : model.label).append('\n');
            if (model.context != null) {
                message.append("上下文：").append(model.context).append('\n');
            }
            raw = model.raw;
            message.append("\n切换模型需要 Host API（host/1 第一期未提供），本页不会假装切换成功。");
        } else {
            return;
        }
        String text = Json.write(raw);
        if (text.length() > 1600) {
            text = text.substring(0, 1600) + "…";
        }
        message.append("\n\n原始字段：\n").append(text);
        showMessage("详情", message.toString());
    }
}
