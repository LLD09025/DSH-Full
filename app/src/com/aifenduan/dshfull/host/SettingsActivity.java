package com.aifenduan.dshfull.host;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeLayout;
import com.aifenduan.dshfull.runtime.RuntimeManager;

import java.io.File;

/**
 * 设置页：引擎启停、Host 通道、运行时/向导入口、诊断、关于（版本与署名）。
 * 底部导航第 4 项。
 */
public class SettingsActivity extends HostPageActivity implements RuntimeManager.Listener {

    private RuntimeManager runtime;
    private TextView tvEngineDetail;
    private TextView tvHostDetail;
    private TextView tvPayloadDetail;
    private TextView tvAbout;
    private TextView tvPermissionDetail;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("SettingsActivity", "onCreate");
            setContentView(R.layout.activity_settings);

            // 关键顺序：先绑定视图，再加监听并 refresh。
            // refresh() 会同步触发 onStateChanged → renderEngine，视图没绑好会 NPE 闪退。
            runtime = ((DshApp) getApplication()).runtime();
            tvEngineDetail = findViewById(R.id.tv_engine_detail);
            tvHostDetail = findViewById(R.id.tv_host_detail);
            tvPayloadDetail = findViewById(R.id.tv_payload_detail);
            tvAbout = findViewById(R.id.tv_about);
        tvPermissionDetail = findViewById(R.id.tv_permission_detail);
            runtime.addListener(this);
            runtime.refresh();

            bindBottomNav(R.id.nav_settings);
            findViewById(R.id.btn_start_engine).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    DshRuntimeService.start(SettingsActivity.this);
                }
            });
            findViewById(R.id.btn_stop_engine).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    DshRuntimeService.stop(SettingsActivity.this);
                }
            });
            findViewById(R.id.btn_wizard).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(SettingsActivity.this, FirstRunActivity.class));
                }
            });
            findViewById(R.id.btn_check_update).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                checkForUpdate();
            }
        });
        findViewById(R.id.btn_key_diagnose).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                DshApp app = (DshApp) getApplication();
                java.io.File home = new java.io.File(getFilesDir(), "dsh-home");
                StringBuilder text = new StringBuilder();
                text.append(CredentialsFile.diagnose(home));
                text.append("\n\n当前渠道：").append(app.launchOptions().provider)
                        .append(" / ").append(app.launchOptions().model);
                text.append("\n权限模式：").append(app.permissionMode());
                text.append("\n引擎状态：").append(app.runtime().state().wire())
                        .append(" · ").append(app.runtime().detail());
                showScrollableText("模型与 Key 自检", text.toString());
            }
        });
        findViewById(R.id.btn_autostart).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                final DshApp app = (DshApp) getApplication();
                boolean enabled = app.autoStartEnabled();
                new android.app.AlertDialog.Builder(SettingsActivity.this)
                        .setTitle(R.string.btn_autostart)
                        .setSingleChoiceItems(new CharSequence[]{
                                getString(R.string.autostart_on_enter) + "：开",
                                getString(R.string.autostart_on_enter) + "：关"},
                                enabled ? 0 : 1, new android.content.DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(android.content.DialogInterface dialog, int which) {
                                        app.setAutoStartEnabled(which == 0);
                                        LogFile.write("settings", "自动启动 → " + (which == 0 ? "开" : "关"));
                                        dialog.dismiss();
                                        showMessage("已保存", which == 0
                                                ? "进 App 会自动启动引擎；开机后也会自动拉起（需先手动打开过一次）。"
                                                : "已关闭自动启动，需要手动点「启动引擎」。");
                                    }
                                })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        findViewById(R.id.btn_permission_mode).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                choosePermissionMode();
            }
        });
        findViewById(R.id.btn_workspace).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                chooseWorkspace();
            }
        });
        findViewById(R.id.btn_tutorial).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startActivity(new Intent(SettingsActivity.this, TutorialActivity.class));
            }
        });
        findViewById(R.id.btn_logs).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showScrollableText("运行日志",
                        LogFile.describe() + "\n\n" + LogFile.tail(12000));
            }
        });
        findViewById(R.id.btn_licenses).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showScrollableText("开源许可证与源码声明",
                        readAssetText("licenses/COMPONENTS.md")
                                + "\n\n—— 源码提供声明 ——\n" + readAssetText("licenses/SOURCE-OFFER.md")
                                + "\n\n—— NOTICE ——\n" + readAssetText("licenses/NOTICE.md")
                                + "\n\n—— DSH 上游许可证 ——\n" + readAssetText("licenses/licenses-dsh-MIT.txt"));
            }
        });
        findViewById(R.id.btn_crash_log).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showScrollableText("崩溃日志", SafeScreen.readCrashLog(SettingsActivity.this, 12000));
            }
        });
        findViewById(R.id.btn_key).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(SettingsActivity.this, KeyActivity.class));
                }
            });
            findViewById(R.id.btn_diagnostics).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    loadDiagnostics();
                }
            });

            findViewById(R.id.btn_perm_accessibility).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    Permissions.openAccessibilitySettings(SettingsActivity.this);
                }
            });
            findViewById(R.id.btn_perm_files).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    Permissions.requestAllFiles(SettingsActivity.this);
                }
            });
            findViewById(R.id.btn_perm_notifications).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    Permissions.requestNotifications(SettingsActivity.this);
                }
            });

            safe(new Runnable() { public void run() { renderPermissions(); } });
            safe(new Runnable() { public void run() { renderAbout(); } });
            safe(new Runnable() { public void run() { renderEngine(runtime.state().wire(), runtime.detail()); } });
            safe(new Runnable() { public void run() { renderHost(); } });
            safe(new Runnable() { public void run() { renderPayload(); } });
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "SettingsActivity");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        safe(new Runnable() { public void run() { renderEngine(runtime.state().wire(), runtime.detail()); } });
        safe(new Runnable() { public void run() { renderHost(); } });
        safe(new Runnable() { public void run() { renderPayload(); } });
        safe(new Runnable() { public void run() { renderPermissions(); } });
    }

    @Override
    protected void onDestroy() {
        runtime.removeListener(this);
        super.onDestroy();
    }

    /** 渲染防护：单个区块异常只记录，不让整页闪退。 */
    private void safe(Runnable block) {
        try {
            block.run();
        } catch (RuntimeException error) {
            android.util.Log.w("DshFull", "render failed", error);
        }
    }

    private String readAssetText(String name) {
        java.io.InputStream in = null;
        try {
            in = getAssets().open(name);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return new String(out.toByteArray(), "UTF-8");
        } catch (Exception error) {
            return "（无法读取 " + name + "：" + error.getMessage() + "）";
        } finally {
            if (in != null) { try { in.close(); } catch (Exception ignored) {} }
        }
    }

    /** 完全权限 / 部分权限。 */
    private void choosePermissionMode() {
        final DshApp app = (DshApp) getApplication();
        final boolean full = app.isFullAccess();
        new android.app.AlertDialog.Builder(this)
                .setTitle("权限模式")
                .setSingleChoiceItems(new CharSequence[]{
                        getString(R.string.perm_mode_full), getString(R.string.perm_mode_partial)},
                        full ? 0 : 1, new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface dialog, int which) {
                                app.setPermissionMode(which == 0 ? "full" : "partial");
                                LogFile.write("settings", "权限模式 → " + (which == 0 ? "full" : "partial"));
                                dialog.dismiss();
                                showMessage("已切换", (which == 0
                                        ? "完全权限：工具调用自动执行，不再弹审批。\n适合你自己用、信任模型时。"
                                        : "部分权限：每次工具调用会弹卡片问你，允许才执行。")
                                        + "\n\n需要重启引擎后生效。");
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 选择/新建工作区子目录（不改动根目录绑定）。 */
    private void chooseWorkspace() {
        final DshApp app = (DshApp) getApplication();
        final java.io.File workspace = new java.io.File(getFilesDir(), "workspace");
        if (!workspace.isDirectory() && !workspace.mkdirs()) {
            showMessage("不能用", "无法创建工作区目录");
            return;
        }
        final java.util.List<String> dirs = new java.util.ArrayList<String>();
        dirs.add("（工作区根目录）");
        java.io.File[] children = workspace.listFiles();
        if (children != null) {
            for (java.io.File child : children) {
                if (child.isDirectory()) dirs.add(child.getName());
            }
        }
        dirs.add("＋ 新建文件夹…");
        new android.app.AlertDialog.Builder(this)
                .setTitle("工作区目录")
                .setItems(dirs.toArray(new CharSequence[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (which == 0) {
                            app.setWorkspaceSubdir("");
                            LogFile.write("settings", "工作区 → 根目录");
                            showMessage("已设置", "工作区：根目录\n\n需要重启引擎后生效。");
                        } else if (which == dirs.size() - 1) {
                            promptNewWorkspaceDir(app, workspace);
                        } else {
                            String name = dirs.get(which);
                            app.setWorkspaceSubdir(name);
                            LogFile.write("settings", "工作区 → " + name);
                            showMessage("已设置", "工作区：" + name + "\n\n需要重启引擎后生效。");
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void promptNewWorkspaceDir(final DshApp app, final java.io.File workspace) {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("文件夹名，例如 project-a");
        new android.app.AlertDialog.Builder(this)
                .setTitle("新建工作区文件夹")
                .setView(input)
                .setPositiveButton("创建并使用", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        String name = input.getText().toString().trim().replace("/", "-");
                        if (name.isEmpty()) {
                            showMessage("没创建", "名字不能为空");
                            return;
                        }
                        java.io.File target = new java.io.File(workspace, name);
                        if (!target.isDirectory() && !target.mkdirs()) {
                            showMessage("创建失败", "无法创建：" + name);
                            return;
                        }
                        app.setWorkspaceSubdir(name);
                        LogFile.write("settings", "新建并切换到工作区：" + name);
                        showMessage("已创建", "工作区：" + name + "\n\n需要重启引擎后生效。");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 检查更新：读 GitHub Release，比较版本；有新版本给下载按钮。 */
    private void checkForUpdate() {
        showMessage("检查更新", getString(R.string.update_checking));
        new Thread(new Runnable() {
            @Override
            public void run() {
                int code = 0;
                String version = "0.0.0";
                try {
                    android.content.pm.PackageInfo info = getPackageManager()
                            .getPackageInfo(getPackageName(), 0);
                    code = info.versionCode;
                    version = info.versionName;
                } catch (Exception ignored) {
                }
                final UpdateChecker.Result result = UpdateChecker.check(code, version);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (!result.ok) {
                            showMessage("检查更新", result.describe()
                                    + "\n\n可以手动到 https://github.com/LLD09025/DSH-Full/releases 查看。");
                            return;
                        }
                        if (!result.hasUpdate) {
                            showMessage("检查更新", result.describe());
                            return;
                        }
                        new android.app.AlertDialog.Builder(SettingsActivity.this)
                                .setTitle("发现新版本 " + result.latestVersion)
                                .setMessage(result.notes == null || result.notes.isEmpty()
                                        ? "有新版本可用。" : result.notes)
                                .setPositiveButton(R.string.update_download,
                                        new android.content.DialogInterface.OnClickListener() {
                                            @Override
                                            public void onClick(android.content.DialogInterface dialog, int which) {
                                                String url = result.downloadUrl == null
                                                        ? "https://github.com/LLD09025/DSH-Full/releases"
                                                        : result.downloadUrl;
                                                try {
                                                    startActivity(new android.content.Intent(
                                                            android.content.Intent.ACTION_VIEW,
                                                            android.net.Uri.parse(url)));
                                                } catch (RuntimeException error) {
                                                    showMessage("打不开浏览器", url);
                                                }
                                            }
                                        })
                                .setNegativeButton("稍后", null)
                                .show();
                    }
                });
            }
        }, "update-check").start();
    }

    private void renderEngine(String wire, String detail) {
        if (tvEngineDetail == null) {
            return;
        }
        boolean error = "error".equals(wire);
        tvEngineDetail.setText("状态：" + (wire == null ? "?" : wire)
                + (detail == null || detail.isEmpty() ? "" : " · " + detail)
                + "\n启动/停止通过前台服务（DshRuntimeService）执行。");
        tvEngineDetail.setTextColor(getResources().getColor(
                "ready".equals(wire) ? R.color.dsh_accent : error ? R.color.dsh_danger : R.color.dsh_text_secondary));
    }

    private void renderHost() {
        if (tvHostDetail == null) {
            return;
        }
        String line = HostApiProvider.get().describe();
        tvHostDetail.setText(line + "\nHost API：会话/文件/模型/插件/技能/终端/诊断已接通；"
                + "具体能力在工作台对应页面内显示。");
    }

    private void renderPermissions() {
        if (tvPermissionDetail == null) {
            return;
        }
        tvPermissionDetail.setText("状态：" + Permissions.summary(this));
    }

    private void renderPayload() {
        if (tvPayloadDetail == null) {
            return;
        }
        RuntimeLayout layout = new RuntimeLayout(new File(getFilesDir(), "runtime"));
        String current = layout.currentVersion();
        String previous = layout.previousVersion();
        StringBuilder sb = new StringBuilder();
        sb.append("当前版本：").append(current == null ? "未安装" : current);
        if (previous != null) {
            sb.append("\n可回滚版本：").append(previous);
        }
        sb.append("\n安装包只接受本地 .tar.gz/.zip；逐文件 sha256 + treeDigest 校验。");
        tvPayloadDetail.setText(sb.toString());
    }

    private void renderAbout() {
        if (tvAbout == null) {
            return;
        }
        String version = "0.1.0";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        tvAbout.setText("DSH 完整版 " + version + "\n作者：爱偷懒的端\n界面参考开源项目 dsh-Go（MIT，作者 CikeSeven）\n"
                + "作者：爱偷懒的端 · https://lld09025.github.io/\n"
                + "开源运行时协议，定制者保留署名。");
    }

    private void loadDiagnostics() {
        runAsync(new Job<String>() {
            @Override
            public String run() throws Exception {
                return HostData.diagnosticsText();
            }
        }, new Done<String>() {
            @Override
            public void onResult(String text) {
                showScrollableText("Host 诊断摘要（已脱敏）", text);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                showMessage("诊断不可用", errorText(error));
            }
        });
    }

    @Override
    public void onStateChanged(final RuntimeManager.State state, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                renderEngine(state.wire(), detail);
            }
        });
    }
}
