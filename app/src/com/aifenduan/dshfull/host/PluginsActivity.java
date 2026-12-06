package com.aifenduan.dshfull.host;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * 插件页：真实 {@code host/plugins/list} + {@code host/plugins/set-enabled}。
 *
 * <p>只读插件（readOnlyReason 非空）不允许切换，直接显示原因；切换失败按 host/1
 * 错误码显示 unavailable/policy 语义，不假装成功。</p>
 */
public class PluginsActivity extends HostPageActivity {

    private final List<HostData.PluginItem> items = new ArrayList<HostData.PluginItem>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_plugins);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= 0 && position < items.size()) {
                        showPluginMenu(items.get(position));
                    }
                }
            });

            bindBack();
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
                }
            });
            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "PluginsActivity");
        }
    }

    private void refresh() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<List<HostData.PluginItem>>() {
            @Override
            public List<HostData.PluginItem> run() throws Exception {
                return HostData.listPlugins();
            }
        }, new Done<List<HostData.PluginItem>>() {
            @Override
            public void onResult(List<HostData.PluginItem> value) {
                render(value);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                items.clear();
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

    private void render(List<HostData.PluginItem> plugins) {
        items.clear();
        items.addAll(plugins);
        List<CardItem> cards = new ArrayList<CardItem>();
        for (HostData.PluginItem plugin : items) {
            StringBuilder subtitle = new StringBuilder(plugin.id);
            subtitle.append(" · ").append(plugin.enabled ? "已启用" : "已停用");
            if (plugin.phase != null && !plugin.phase.isEmpty()) {
                subtitle.append(" · ").append(plugin.phase);
            }
            if (plugin.readOnlyReason != null && !plugin.readOnlyReason.isEmpty()) {
                subtitle.append(" · 只读：").append(plugin.readOnlyReason);
            }
            cards.add(new CardItem(plugin.name == null ? plugin.id : plugin.name, subtitle.toString(), 0, plugin));
        }
        cardAdapter.setItems(cards);
        setCaption(HostApiProvider.get().describe() + " · 插件 " + items.size()
                + " 个 · host/plugins/list");
        if (items.isEmpty()) {
            setListState(STATE_EMPTY, "运行时没有插件",
                    "Host 返回的插件列表为空。这是真实结果，不是加载失败。", null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void showPluginMenu(final HostData.PluginItem plugin) {
        StringBuilder message = new StringBuilder();
        message.append("id：").append(plugin.id).append('\n');
        message.append("名称：").append(plugin.name == null ? "（无）" : plugin.name).append('\n');
        message.append("状态：").append(plugin.enabled ? "已启用" : "已停用").append('\n');
        if (plugin.phase != null) {
            message.append("phase：").append(plugin.phase).append('\n');
        }
        if (plugin.readOnlyReason != null && !plugin.readOnlyReason.isEmpty()) {
            message.append("只读原因：").append(plugin.readOnlyReason).append('\n');
        }
        String raw = Json.write(plugin.raw);
        if (raw.length() > 1200) {
            raw = raw.substring(0, 1200) + "…";
        }
        message.append("\n原始字段：\n").append(raw);

        if (plugin.readOnlyReason != null && !plugin.readOnlyReason.isEmpty()) {
            showMessage(plugin.name == null ? plugin.id : plugin.name,
                    message + "\n\n该插件只读，host/plugins/set-enabled 会被拒绝；本页不提供切换。");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(plugin.name == null ? plugin.id : plugin.name)
                .setMessage(message + "\n\n要" + (plugin.enabled ? "停用" : "启用") + "这个插件吗？")
                .setPositiveButton(plugin.enabled ? "停用" : "启用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        toggle(plugin, !plugin.enabled);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void toggle(final HostData.PluginItem plugin, final boolean enabled) {
        setCaption("正在" + (enabled ? "启用" : "停用") + " " + plugin.id + " …");
        runAsync(new Job<Void>() {
            @Override
            public Void run() throws Exception {
                HostData.setPluginEnabled(plugin.id, enabled);
                return null;
            }
        }, new Done<Void>() {
            @Override
            public void onResult(Void ignored) {
                showMessage("已切换", plugin.id + " → " + (enabled ? "启用" : "停用")
                        + "\n（host/plugins/set-enabled）");
                refresh();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                setCaption(HostApiProvider.get().describe() + " · 插件 " + items.size() + " 个");
                showError("切换失败", error);
            }
        });
    }
}
