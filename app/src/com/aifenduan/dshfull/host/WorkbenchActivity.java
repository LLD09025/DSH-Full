package com.aifenduan.dshfull.host;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.runtime.RuntimeManager;
import com.aifenduan.dshfull.runtime.RuntimeLayout;

import java.io.File;

/**
 * 工作台页：真实引擎状态 + 入口卡片（模型 / 文件 / 诊断），以及 Host API 第一期
 * 未提供能力的显式说明入口。底部导航第 3 项。
 */
public class WorkbenchActivity extends HostPageActivity implements RuntimeManager.Listener {

    private RuntimeManager runtime;
    private TextView tvEngineDetail;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            setContentView(R.layout.activity_workbench);

            runtime = ((DshApp) getApplication()).runtime();
            tvEngineDetail = findViewById(R.id.tv_engine_detail);
            runtime.addListener(this);
            runtime.refresh();

            bindBottomNav(R.id.nav_workbench);
            findViewById(R.id.btn_start_engine).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    DshRuntimeService.start(WorkbenchActivity.this);
                }
            });
            findViewById(R.id.btn_stop_engine).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    DshRuntimeService.stop(WorkbenchActivity.this);
                }
            });
            findViewById(R.id.card_key).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, KeyActivity.class));
                }
            });
            findViewById(R.id.card_models).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, ModelsActivity.class));
                }
            });
            findViewById(R.id.card_files).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, FilesActivity.class));
                }
            });
            findViewById(R.id.card_diagnostics).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    loadDiagnostics();
                }
            });
            findViewById(R.id.card_plugins).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, PluginsActivity.class));
                }
            });
            findViewById(R.id.card_tools).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, ToolsActivity.class));
                }
            });
            findViewById(R.id.card_market).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, MarketActivity.class));
                }
            });
            findViewById(R.id.card_skills).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, SkillsActivity.class));
                }
            });
            findViewById(R.id.card_terminal).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    startActivity(new Intent(WorkbenchActivity.this, TerminalActivity.class));
                }
            });

            safe(new Runnable() { public void run() { renderEngine(runtime.state().wire(), runtime.detail()); } });
            safe(new Runnable() { public void run() { renderCaption(); } });
        // 卡片依次淡入，进入页面有层次感
        int[] cards = {R.id.card_key, R.id.card_tools, R.id.card_models, R.id.card_files,
                R.id.card_diagnostics, R.id.card_plugins, R.id.card_skills, R.id.card_market,
                R.id.card_terminal};
        for (int i = 0; i < cards.length; i++) {
            View card = findViewById(cards[i]);
            if (card != null) animateIn(card, i * 40L);
        }
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "WorkbenchActivity");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        safe(new Runnable() { public void run() { renderEngine(runtime.state().wire(), runtime.detail()); } });
        safe(new Runnable() { public void run() { renderCaption(); } });
        // 卡片依次淡入，进入页面有层次感
        int[] cards = {R.id.card_key, R.id.card_tools, R.id.card_models, R.id.card_files,
                R.id.card_diagnostics, R.id.card_plugins, R.id.card_skills, R.id.card_market,
                R.id.card_terminal};
        for (int i = 0; i < cards.length; i++) {
            View card = findViewById(cards[i]);
            if (card != null) animateIn(card, i * 40L);
        }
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

    private void renderEngine(String wire, String detail) {
        if (tvEngineDetail == null) {
            return;
        }
        boolean ready = "ready".equals(wire);
        StringBuilder sb = new StringBuilder();
        sb.append("状态：").append(wire == null ? "?" : wire);
        if (detail != null && !detail.isEmpty()) {
            sb.append(" · ").append(detail);
        }
        RuntimeLayout layout = new RuntimeLayout(new File(getFilesDir(), "runtime"));
        String current = layout.currentVersion();
        sb.append("\n运行时 payload：").append(current == null ? "未安装（用「首次运行向导」导入）" : current);
        sb.append(ready ? "\nSDK 通道：已就绪，可在「对话」发消息" : "\nSDK 通道：未就绪");
        tvEngineDetail.setText(sb.toString());
    }

    private void renderCaption() {
        setCaption(HostApiProvider.get().describe());
    }

    private void loadDiagnostics() {
        setCaption("正在读取 Host 诊断摘要…");
        runAsync(new Job<String>() {
            @Override
            public String run() throws Exception {
                return HostData.diagnosticsText();
            }
        }, new Done<String>() {
            @Override
            public void onResult(String text) {
                renderCaption();
                showScrollableText("Host 诊断摘要（已脱敏）", text);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                renderCaption();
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
