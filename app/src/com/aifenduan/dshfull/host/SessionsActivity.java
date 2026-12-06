package com.aifenduan.dshfull.host;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话页：真实 {@code host/session/list|search|create}。
 *
 * <p>新建走 host/session/create；点会话可设为当前会话并跳到对话页（对话页用该
 * sessionId 发 query）。删除会话 host/1 仍未提供 → 显式 unavailable；搜索后端没挂载
 * 全文检索时，Host 会返回 mode=filter + note，这里如实显示"本地过滤，不是全文检索"。</p>
 */
public class SessionsActivity extends HostPageActivity {

    private static final int LIMIT = 50;

    private final List<HostData.SessionItem> items = new ArrayList<HostData.SessionItem>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_sessions);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= 0 && position < items.size()) {
                        showSessionMenu(items.get(position));
                    }
                }
            });

            bindBottomNav(R.id.nav_sessions);
            findViewById(R.id.btn_new).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showCreateDialog();
                }
            });
            findViewById(R.id.btn_refresh).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    refresh();
                }
            });
            findViewById(R.id.btn_search).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    search();
                }
            });

            refresh();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "SessionsActivity");
        }
    }

    // ---------------- 新建会话（真实 host/session/create） ----------------

    private void showCreateDialog() {
        final EditText cwdInput = new EditText(this);
        cwdInput.setHint("cwd（可留空 = 运行时当前目录）");
        cwdInput.setTextColor(getResources().getColor(R.color.dsh_text));
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(48, 24, 48, 24);
        container.addView(cwdInput);
        new AlertDialog.Builder(this)
                .setTitle("新建会话（host/session/create）")
                .setView(container)
                .setPositiveButton(R.string.action_new_session, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        createSession(cwdInput.getText().toString().trim());
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void createSession(final String cwd) {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<HostData.SessionCreateResult>() {
            @Override
            public HostData.SessionCreateResult run() throws Exception {
                return HostData.createSession(cwd);
            }
        }, new Done<HostData.SessionCreateResult>() {
            @Override
            public void onResult(final HostData.SessionCreateResult result) {
                ((DshApp) getApplication()).setActiveSessionId(result.id);
                String message = "已创建会话：" + result.id
                        + (result.cwd == null ? "" : "\ncwd：" + result.cwd)
                        + "\n\n已设为当前会话，点「去对话」开始发送（对话页会把该 sessionId 传给 session/query）。";
                new AlertDialog.Builder(SessionsActivity.this)
                        .setTitle("会话已创建")
                        .setMessage(message)
                        .setPositiveButton("去对话", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                openChat();
                            }
                        })
                        .setNegativeButton(R.string.action_ok, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                refresh();
                            }
                        })
                        .show();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                });
                showError("新建会话失败", error);
            }
        });
    }

    // ---------------- 会话操作 ----------------

    private void showSessionMenu(final HostData.SessionItem item) {
        final boolean isActive = item.id.equals(((DshApp) getApplication()).activeSessionId());
        String[] actions = new String[]{
                isActive ? "当前会话（点「去对话」继续）" : "设为当前会话并去对话",
                "查看详情",
                "删除会话（不可用）"
        };
        new AlertDialog.Builder(this)
                .setTitle(item.displayTitle())
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        switch (which) {
                            case 0:
                                ((DshApp) getApplication()).setActiveSessionId(item.id);
                                openChat();
                                break;
                            case 1:
                                showDetail(item);
                                break;
                            case 2:
                                showUnavailable("删除会话",
                                        "host/1 目前没有 session/delete 方法（liveSessions 只有 list/create/get）。\n\n"
                                                + "本页不会伪造删除成功，也不会去删运行时里的会话文件。");
                                break;
                            default:
                                break;
                        }
                    }
                })
                .show();
    }

    private void openChat() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(intent);
    }

    // ---------------- 列表 / 搜索 ----------------

    private void refresh() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<List<HostData.SessionItem>>() {
            @Override
            public List<HostData.SessionItem> run() throws Exception {
                return HostData.listSessions(LIMIT);
            }
        }, new Done<List<HostData.SessionItem>>() {
            @Override
            public void onResult(List<HostData.SessionItem> value) {
                render(value, null, null);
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

    private void search() {
        EditText input = findViewById(R.id.et_search);
        final String query = input.getText().toString().trim();
        if (query.isEmpty()) {
            refresh();
            return;
        }
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<HostData.SearchResult>() {
            @Override
            public HostData.SearchResult run() throws Exception {
                return HostData.searchSessionsDetailed(query, LIMIT);
            }
        }, new Done<HostData.SearchResult>() {
            @Override
            public void onResult(HostData.SearchResult result) {
                render(result.items, query, result.note);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                items.clear();
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        search();
                    }
                });
            }
        });
    }

    private void render(List<HostData.SessionItem> rows, String query, String note) {
        items.clear();
        items.addAll(rows);
        String activeId = ((DshApp) getApplication()).activeSessionId();
        List<CardItem> cards = new ArrayList<CardItem>();
        for (HostData.SessionItem item : items) {
            StringBuilder subtitle = new StringBuilder();
            subtitle.append(item.id);
            if (item.id.equals(activeId)) {
                subtitle.append(" · 当前会话");
            }
            if (item.updatedAt != null) {
                subtitle.append(" · ").append(item.updatedAt);
            }
            if (item.workspace != null) {
                subtitle.append(" · ").append(item.workspace);
            }
            cards.add(new CardItem(item.displayTitle(), subtitle.toString(), 0, item));
        }
        cardAdapter.setItems(cards);
        String source = query == null ? "会话列表" : "搜索 “" + query + "”";
        StringBuilder caption = new StringBuilder();
        caption.append(HostApiProvider.get().describe()).append(" · ").append(source)
                .append(" · ").append(items.size()).append(" 条");
        if (note != null && !note.isEmpty()) {
            caption.append("\n").append(note);
        }
        setCaption(caption.toString());
        if (items.isEmpty()) {
            setListState(STATE_EMPTY, query == null ? "还没有会话" : "没有匹配的会话",
                    query == null
                            ? "点右上角「新建会话」走 host/session/create，或先在对话页发一条消息。"
                            : (note == null || note.isEmpty() ? "换个关键词试试。" : note),
                    null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void showDetail(final HostData.SessionItem item) {
        StringBuilder message = new StringBuilder();
        message.append("id：").append(item.id).append('\n');
        message.append("标题：").append(item.title == null ? "（无）" : item.title).append('\n');
        if (item.updatedAt != null) {
            message.append("更新时间：").append(item.updatedAt).append('\n');
        }
        if (item.workspace != null) {
            message.append("工作区：").append(item.workspace).append('\n');
        }
        String raw = Json.write(item.raw);
        if (raw.length() > 1600) {
            raw = raw.substring(0, 1600) + "…";
        }
        message.append("\n原始字段：\n").append(raw);
        message.append("\n\n切换会话 = 把该 id 设为当前会话（host/session/get 可验证存在性）；"
                + "删除会话 host/1 未提供，不会伪造。");
        showMessage(item.displayTitle(), message.toString());
    }
}
