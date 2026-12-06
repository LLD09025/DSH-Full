package com.aifenduan.dshfull.host;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.aifenduan.dshfull.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 文件页：真实 {@code host/fs/list|read|write}；卡片行 + 加载/空/错误态。
 * host/1 第一期没有 rename/delete，长按菜单里显式 unavailable。
 */
public class FilesActivity extends HostPageActivity {

    private static final int READ_LIMIT = 256 * 1024;

    private final List<HostData.FsRoot> roots = new ArrayList<HostData.FsRoot>();
    private final List<HostData.FsEntry> entries = new ArrayList<HostData.FsEntry>();
    private int rootIndex = 0;
    private String path = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_files);

            ListView listView = findViewById(R.id.list_items);
            bindCardList(listView);
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override
                public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position < 0 || position >= entries.size()) {
                        return;
                    }
                    HostData.FsEntry entry = entries.get(position);
                    if (entry.isDirectory()) {
                        path = join(path, entry.name);
                        reload();
                    } else {
                        preview(entry);
                    }
                }
            });
            listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override
                public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                    if (position >= 0 && position < entries.size()) {
                        showEntryMenu(entries.get(position));
                    }
                    return true;
                }
            });

            bindBack();
            findViewById(R.id.btn_up).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    if (path.isEmpty()) {
                        showMessage("已经在根目录", "没有上一级了。");
                        return;
                    }
                    path = parent(path);
                    reload();
                }
            });
            findViewById(R.id.btn_new_file).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showNewFileDialog();
                }
            });
            findViewById(R.id.btn_root).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    showRootPicker();
                }
            });

            reload();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "FilesActivity");
        }
    }

    private void reload() {
        setListState(STATE_LOADING, null, null, null, null);
        runAsync(new Job<HostData.FsListing>() {
            @Override
            public HostData.FsListing run() throws Exception {
                if (roots.isEmpty()) {
                    HostData.HostInfo info = HostData.hello();
                    roots.clear();
                    roots.addAll(info.fsRoots);
                }
                if (roots.isEmpty()) {
                    throw new HostApiException(HostApiException.UNAVAILABLE,
                            "Host 没有配置文件根目录（host/hello.fsRoots 为空）", "unavailable", "fs", false);
                }
                if (rootIndex < 0 || rootIndex >= roots.size()) {
                    rootIndex = 0;
                }
                return HostData.listFiles(currentRootId(), path);
            }
        }, new Done<HostData.FsListing>() {
            @Override
            public void onResult(HostData.FsListing listing) {
                render(listing);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                entries.clear();
                setCaption(HostApiProvider.get().describe());
                setListState(STATE_ERROR, null, null, errorText(error), new Runnable() {
                    @Override
                    public void run() {
                        reload();
                    }
                });
            }
        });
    }

    private void render(HostData.FsListing listing) {
        entries.clear();
        entries.addAll(listing.entries);
        List<CardItem> cards = new ArrayList<CardItem>();
        for (HostData.FsEntry entry : entries) {
            String subtitle = entry.isDirectory() ? "目录" : (entry.displaySize().isEmpty() ? "文件" : "文件 · " + entry.displaySize());
            cards.add(new CardItem((entry.isDirectory() ? "📁 " : "📄 ") + entry.name, subtitle,
                    entry.isDirectory() ? R.drawable.ic_folder : R.drawable.ic_file, entry));
        }
        cardAdapter.setItems(cards);
        TextView pathView = findViewById(R.id.tv_path);
        if (pathView != null) {
            pathView.setText("/" + (path.isEmpty() ? "" : path));
        }
        String rootId = listing.root == null ? currentRootId() : listing.root;
        setCaption("root=" + rootId + (isCurrentRootWritable() ? "（可写）" : "（只读）")
                + " · " + entries.size() + " 项 · Host API fs/list");
        if (entries.isEmpty()) {
            setListState(STATE_EMPTY, "空目录", "这里还没有文件。可点「新建文件」写入（需可写根）。", null, null);
        } else {
            setListState(STATE_CONTENT, null, null, null, null);
        }
    }

    private void preview(final HostData.FsEntry entry) {
        final String fullPath = join(path, entry.name);
        runAsync(new Job<HostData.ReadResult>() {
            @Override
            public HostData.ReadResult run() throws Exception {
                return HostData.readFile(currentRootId(), fullPath, READ_LIMIT);
            }
        }, new Done<HostData.ReadResult>() {
            @Override
            public void onResult(HostData.ReadResult result) {
                String content;
                if ("base64".equals(result.encoding)) {
                    content = "（二进制文件，Host 返回 base64，长度 " + result.content.length() + "；本页不预览二进制）";
                } else {
                    content = result.content == null ? "" : result.content;
                }
                String suffix = result.truncated
                        ? "\n\n…（超过 256 KiB 已截断；完整大小 " + result.size + " B）" : "";
                showMessage(entry.name, content + suffix);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                showError("读取文件失败", error);
            }
        });
    }

    private void showNewFileDialog() {
        if (!isCurrentRootWritable()) {
            showUnavailable("新建文件",
                    "当前根目录是只读的（host/hello.fsRoots 里 writable=false），"
                            + "host/fs/write 会返回 POLICY_DENIED。\n\n本页不会绕过 Host 的只读策略。");
            return;
        }
        final EditText pathInput = new EditText(this);
        pathInput.setHint("相对路径，例如 note.txt 或 docs/a.md");
        pathInput.setText(path.isEmpty() ? "note.txt" : join(path, "note.txt"));
        pathInput.setInputType(InputType.TYPE_CLASS_TEXT);
        pathInput.setTextColor(getResources().getColor(R.color.dsh_text));
        final EditText contentInput = new EditText(this);
        contentInput.setHint("文件内容（UTF-8）");
        contentInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        contentInput.setMinLines(3);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(48, 24, 48, 24);
        container.addView(pathInput);
        container.addView(contentInput);
        new AlertDialog.Builder(this)
                .setTitle("新建文件（host/fs/write）")
                .setView(container)
                .setPositiveButton(R.string.action_save, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        createFile(pathInput.getText().toString().trim(), contentInput.getText().toString());
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void createFile(final String relativePath, final String content) {
        if (relativePath.isEmpty()) {
            showMessage("路径为空", "填写相对路径，例如 note.txt。");
            return;
        }
        runAsync(new Job<Long>() {
            @Override
            public Long run() throws Exception {
                return HostData.writeFile(currentRootId(), relativePath, content, false);
            }
        }, new Done<Long>() {
            @Override
            public void onResult(Long bytes) {
                showMessage("已写入", relativePath + "\n" + (bytes == null ? "" : bytes + " 字节") + "\n（host/fs/write）");
                path = parent(relativePath);
                reload();
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                if (error instanceof HostApiException
                        && ((HostApiException) error).code == HostApiException.CONFLICT) {
                    showMessage("文件已存在", "host/fs/write 默认不覆盖已有文件；本页也不主动覆盖。");
                    return;
                }
                showError("写入失败", error);
            }
        });
    }

    private void showEntryMenu(final HostData.FsEntry entry) {
        final String fullPath = join(path, entry.name);
        final String[] actions = {"打开", "重命名", "删除", "复制路径"};
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        switch (which) {
                            case 0:
                                if (entry.isDirectory()) {
                                    path = fullPath;
                                    reload();
                                } else {
                                    preview(entry);
                                }
                                break;
                            case 1:
                                showRenameDialog(entry);
                                break;
                            case 2:
                                confirmDelete(entry);
                                break;
                            case 3:
                                showMessage("相对路径（root=" + currentRootId() + "）", fullPath);
                                break;
                            default:
                                break;
                        }
                    }
                })
                .show();
    }

    // ---------------- 改名 / 删除（真实 host/fs/rename|delete） ----------------

    private void showRenameDialog(final HostData.FsEntry entry) {
        if (!isCurrentRootWritable()) {
            showUnavailable("重命名",
                    "当前根目录是只读的（writable=false），host/fs/rename 会返回 POLICY_DENIED。\n\n"
                            + "本页不会绕过 Host 的只读策略。");
            return;
        }
        final EditText nameInput = new EditText(this);
        nameInput.setText(entry.name);
        nameInput.setSelection(nameInput.getText().length());
        nameInput.setTextColor(getResources().getColor(R.color.dsh_text));
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(48, 24, 48, 24);
        container.addView(nameInput);
        new AlertDialog.Builder(this)
                .setTitle("重命名（host/fs/rename）")
                .setView(container)
                .setPositiveButton(R.string.action_save, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        renameEntry(entry, nameInput.getText().toString().trim(), false);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void renameEntry(final HostData.FsEntry entry, final String newName, final boolean overwrite) {
        if (newName.isEmpty()) {
            showMessage("名字为空", "填写新文件名。");
            return;
        }
        if (newName.contains("/") || newName.contains("\\")) {
            showMessage("名字不能带路径", "只改当前目录下的名字；要移动目录请用「上级」逐级操作。");
            return;
        }
        if (newName.equals(entry.name)) {
            return;
        }
        final String from = join(path, entry.name);
        final String to = join(path, newName);
        runAsync(new Job<Boolean>() {
            @Override
            public Boolean run() throws Exception {
                return HostData.renameEntry(currentRootId(), from, to, overwrite);
            }
        }, new Done<Boolean>() {
            @Override
            public void onResult(Boolean moved) {
                reload();
                showMessage("已重命名", entry.name + " → " + newName + "（host/fs/rename）");
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                if (error instanceof HostApiException
                        && ((HostApiException) error).code == HostApiException.CONFLICT && !overwrite) {
                    new AlertDialog.Builder(FilesActivity.this)
                            .setTitle("目标已存在")
                            .setMessage("已有同名文件/目录：" + newName + "\n\n要覆盖吗？覆盖会替换目标（host/fs/rename overwrite:true）。")
                            .setPositiveButton("覆盖", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    renameEntry(entry, newName, true);
                                }
                            })
                            .setNegativeButton(R.string.action_cancel, null)
                            .show();
                    return;
                }
                showError("重命名失败", error);
            }
        });
    }

    private void confirmDelete(final HostData.FsEntry entry) {
        if (!isCurrentRootWritable()) {
            showUnavailable("删除",
                    "当前根目录是只读的（writable=false），host/fs/delete 会返回 POLICY_DENIED。\n\n"
                            + "本页不会绕过 Host 的只读策略。");
            return;
        }
        String message = "删除：" + join(path, entry.name)
                + (entry.isDirectory()
                ? "\n\n这是目录，会递归删除其中所有内容（host/fs/delete recursive:true）。这个动作不可撤销。"
                : "\n\n这个动作不可撤销。");
        new AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage(message)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        deleteEntry(entry);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void deleteEntry(final HostData.FsEntry entry) {
        final String target = join(path, entry.name);
        runAsync(new Job<String>() {
            @Override
            public String run() throws Exception {
                return HostData.deleteEntry(currentRootId(), target, entry.isDirectory());
            }
        }, new Done<String>() {
            @Override
            public void onResult(String removed) {
                reload();
                showMessage("已删除", target + (removed == null || removed.isEmpty() ? "" : "（" + removed + "）"));
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                showError("删除失败", error);
            }
        });
    }

    private void showRootPicker() {
        if (roots.size() <= 1) {
            showMessage("根目录",
                    roots.isEmpty() ? "Host 未提供任何文件根目录。" : "当前只有一个根目录：" + roots.get(0).id
                            + (roots.get(0).writable ? "（可写）" : "（只读）"));
            return;
        }
        String[] labels = new String[roots.size()];
        for (int i = 0; i < roots.size(); i++) {
            HostData.FsRoot root = roots.get(i);
            labels[i] = root.id + (root.writable ? "（可写）" : "（只读）");
        }
        new AlertDialog.Builder(this)
                .setTitle("切换根目录")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        rootIndex = which;
                        path = "";
                        reload();
                    }
                })
                .show();
    }

    private String currentRootId() {
        return roots.isEmpty() ? "workspace" : roots.get(rootIndex).id;
    }

    private boolean isCurrentRootWritable() {
        return !roots.isEmpty() && roots.get(rootIndex).writable;
    }

    private static String join(String base, String name) {
        return base == null || base.isEmpty() ? name : base + "/" + name;
    }

    private static String parent(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        int index = value.lastIndexOf('/');
        return index <= 0 ? "" : value.substring(0, index);
    }
}
