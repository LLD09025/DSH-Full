package com.aifenduan.dshfull.host;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.ListView;

import com.aifenduan.dshfull.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具与命令页：真实 {@code host/tools/list} 与 {@code host/commands/list}。
 *
 * <p>工具列表来自运行时注册表；斜杠命令点一下会带回对话页输入框。
 * 数据为空或不可用时如实显示，不编造。</p>
 */
public class ToolsActivity extends HostPageActivity {

    private final List<Object> rows = new ArrayList<Object>();
    private boolean showingCommands;
    private Button tabTools;
    private Button tabCommands;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("ToolsActivity", "onCreate");
            setContentView(R.layout.activity_tools);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position < 0 || position >= rows.size()) return;
                    Object row = rows.get(position);
                    if (row instanceof HostData.CommandItem) {
                        HostData.CommandItem command = (HostData.CommandItem) row;
                        Intent intent = new Intent(ToolsActivity.this, MainActivity.class);
                        intent.putExtra(MainActivity.EXTRA_PREFILL, "/" + command.name + " ");
                        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                        startActivity(intent);
                    } else if (row instanceof HostData.ToolItem) {
                        showRaw(((HostData.ToolItem) row).raw, "工具 " + ((HostData.ToolItem) row).name);
                    }
                }
            });

            bindBack();
            tabTools = findViewById(R.id.btn_tab_tools);
            tabCommands = findViewById(R.id.btn_tab_commands);
            tabTools.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showingCommands = false;
                    renderTabs();
                    refresh();
                }
            });
            tabCommands.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showingCommands = true;
                    renderTabs();
                    refresh();
                }
            });
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
                }
            });
            renderTabs();
            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "ToolsActivity");
        }
    }

    private void renderTabs() {
        if (tabTools == null || tabCommands == null) return;
        tabTools.setSelected(!showingCommands);
        tabCommands.setSelected(showingCommands);
        tabTools.setTextColor(getResources().getColor(showingCommands ? R.color.dsh_text_secondary : R.color.dsh_text));
        tabCommands.setTextColor(getResources().getColor(showingCommands ? R.color.dsh_text : R.color.dsh_text_secondary));
    }

    private void refresh() {
        final boolean commands = showingCommands;
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<List<Object>>() {
            @Override
            public List<Object> run() throws Exception {
                List<Object> out = new ArrayList<Object>();
                if (commands) {
                    out.addAll(HostData.listCommands());
                } else {
                    out.addAll(HostData.listTools());
                }
                return out;
            }
        }, new Done<List<Object>>() {
            @Override
            public void onResult(List<Object> value) {
                render(value, commands);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                rows.clear();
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

    private void render(List<Object> value, boolean commands) {
        rows.clear();
        rows.addAll(value);
        List<CardItem> cards = new ArrayList<CardItem>();
        for (Object row : rows) {
            if (row instanceof HostData.CommandItem) {
                HostData.CommandItem command = (HostData.CommandItem) row;
                StringBuilder subtitle = new StringBuilder();
                if (command.description != null) subtitle.append(command.description);
                if (command.argumentHint != null && !command.argumentHint.isEmpty()) {
                    if (subtitle.length() > 0) subtitle.append(" · ");
                    subtitle.append(command.argumentHint);
                }
                subtitle.append(" · 点击填入输入框");
                cards.add(new CardItem("/" + command.name, subtitle.toString(), 0, command));
            } else if (row instanceof HostData.ToolItem) {
                HostData.ToolItem tool = (HostData.ToolItem) row;
                cards.add(new CardItem(tool.name, tool.description == null ? "" : tool.description, 0, tool));
            }
        }
        cardAdapter.setItems(cards);
        setCaption(HostApiProvider.get().describe() + " · " + (commands ? "命令 " : "工具 ") + rows.size()
                + " 个 · " + (commands ? "host/commands/list" : "host/tools/list"));
        if (rows.isEmpty()) {
            setListState(STATE_EMPTY,
                    commands ? "运行时没有注册斜杠命令" : "运行时没有注册工具",
                    "这是 Host 返回的真实结果，不是加载失败。", null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void showRaw(final java.util.Map<String, Object> raw, String title) {
        String text = com.aifenduan.dshfull.json.Json.write(raw);
        if (text.length() > 3000) text = text.substring(0, 3000) + "…";
        showScrollableText(title, text);
    }
}
