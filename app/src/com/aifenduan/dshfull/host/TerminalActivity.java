package com.aifenduan.dshfull.host;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import com.aifenduan.dshfull.R;

/**
 * 终端页：真实 {@code host/terminal/*}。
 *
 * <p>在运行时（guest）里执行**一次性**命令，返回 exitCode/stdout/stderr/truncated/
 * timedOut/durationMs；不是交互式 PTY，也没有持续会话。上限由
 * host/terminal/capabilities 给出，页面上如实显示。</p>
 */
public class TerminalActivity extends HostPageActivity {

    private EditText etCommand;
    private TextView tvOutput;
    private TextView tvStatus;
    private TextView tvCaption;
    private ScrollView scrollOutput;
    private Button btnRun;

    private String lastCommand = "";
    private long timeoutMs = 30_000L;
    private long maxTimeoutMs = 120_000L;
    private boolean capabilitiesReady;
    private boolean running;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("TerminalActivity", "onCreate");
            setContentView(R.layout.activity_terminal);

            etCommand = findViewById(R.id.et_command);
            tvOutput = findViewById(R.id.tv_terminal_output);
            tvStatus = findViewById(R.id.tv_terminal_status);
            tvCaption = findViewById(R.id.tv_terminal_caption);
            scrollOutput = findViewById(R.id.scroll_output);
            btnRun = findViewById(R.id.btn_run);

            bindBack();
            btnRun.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    runCommand();
                }
            });
            findViewById(R.id.btn_prev).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    if (lastCommand.isEmpty()) {
                        showMessage("没有上一条", "先执行一次命令。");
                        return;
                    }
                    etCommand.setText(lastCommand);
                    etCommand.setSelection(etCommand.getText().length());
                }
            });
            View.OnClickListener clear = new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    tvOutput.setText("");
                    tvStatus.setText(R.string.terminal_ready);
                }
            };
            findViewById(R.id.btn_clear).setOnClickListener(clear);
            findViewById(R.id.btn_clear_secondary).setOnClickListener(clear);
            findViewById(R.id.btn_timeout).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    chooseTimeout();
                }
            });

            loadCapabilities();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "TerminalActivity");
        }
    }

    private void loadCapabilities() {
        tvStatus.setText(R.string.terminal_loading_capabilities);
        runAsync(new Job<HostData.TerminalCapabilities>() {
            @Override
            public HostData.TerminalCapabilities run() throws Exception {
                return HostData.terminalCapabilities();
            }
        }, new Done<HostData.TerminalCapabilities>() {
            @Override
            public void onResult(HostData.TerminalCapabilities capabilities) {
                capabilitiesReady = capabilities.exec;
                if (capabilities.maxTimeoutMs > 0) {
                    maxTimeoutMs = capabilities.maxTimeoutMs;
                    if (timeoutMs > maxTimeoutMs) {
                        timeoutMs = maxTimeoutMs;
                    }
                }
                StringBuilder caption = new StringBuilder();
                caption.append("一次性执行（不是交互式 PTY）");
                if (capabilities.cwd != null) {
                    caption.append(" · cwd ").append(capabilities.cwd);
                }
                if (capabilities.maxOutputBytes > 0) {
                    caption.append(" · stdout 上限 ").append(capabilities.maxOutputBytes / 1024).append(" KB");
                }
                caption.append(" · 超时上限 ").append(maxTimeoutMs / 1000).append(" s");
                if (capabilities.note != null && !capabilities.note.isEmpty()) {
                    caption.append("\n").append(capabilities.note);
                }
                tvCaption.setText(caption.toString());
                btnRun.setEnabled(capabilitiesReady);
                tvStatus.setText(capabilitiesReady ? R.string.terminal_ready
                        : R.string.terminal_exec_unavailable);
                if (!capabilitiesReady) {
                    appendOutput("host/terminal/capabilities 返回 exec=false：运行时没有可执行终端。\n");
                }
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                capabilitiesReady = false;
                btnRun.setEnabled(false);
                tvCaption.setText(HostApiProvider.get().describe());
                tvStatus.setText("终端不可用：" + errorText(error));
                appendOutput("host/terminal/capabilities 失败：\n" + errorText(error) + "\n");
            }
        });
    }

    private void runCommand() {
        if (running) {
            return;
        }
        final String command = etCommand.getText().toString().trim();
        if (command.isEmpty()) {
            showMessage("命令为空", "输入要执行的命令，例如 ls -la。");
            return;
        }
        if (!capabilitiesReady) {
            showMessage("终端不可用",
                    "host/terminal/capabilities 没给出可用执行能力（或 Host 通道未连接）。\n\n"
                            + "本页不会伪造命令输出。");
            return;
        }
        running = true;
        btnRun.setEnabled(false);
        lastCommand = command;
        tvStatus.setText("执行中…");
        appendOutput("$ " + command + "\n");
        runAsync(new Job<HostData.TerminalResult>() {
            @Override
            public HostData.TerminalResult run() throws Exception {
                return HostData.terminalExec(command, null, timeoutMs);
            }
        }, new Done<HostData.TerminalResult>() {
            @Override
            public void onResult(HostData.TerminalResult result) {
                renderResult(command, result);
            }
        }, new Failed() {
            @Override
            public void onError(Throwable error) {
                tvStatus.setText("执行失败：" + errorText(error));
                appendOutput("[error] " + errorText(error) + "\n");
                resetRunning();
            }
        });
    }

    private void renderResult(String command, HostData.TerminalResult result) {
        StringBuilder body = new StringBuilder();
        if (result.stdout != null && !result.stdout.isEmpty()) {
            body.append(result.stdout);
        }
        if (result.stderr != null && !result.stderr.isEmpty()) {
            if (body.length() > 0) {
                body.append("\n");
            }
            body.append("--- stderr ---\n").append(result.stderr);
        }
        if (body.length() == 0) {
            body.append("（无输出）");
        }
        appendOutput(body + "\n");
        if (result.truncated) {
            appendOutput("[truncated] 输出超过上限，已截断。\n");
        }
        if (result.timedOut) {
            appendOutput("[timedOut] 超时 " + timeoutMs / 1000 + "s 被终止"
                    + (result.signal == null ? "" : "（signal " + result.signal + "）") + "。\n");
        }
        StringBuilder status = new StringBuilder();
        status.append(result.timedOut ? "超时" : (result.exitCode == null ? "无退出码" : "退出码 " + result.exitCode));
        if (result.durationMs >= 0) {
            status.append(" · ").append(result.durationMs).append(" ms");
        }
        if (result.spawnError) {
            status.append(" · 启动失败");
        }
        status.append(" · 超时 ").append(timeoutMs / 1000).append(" s");
        tvStatus.setText(status.toString());
        scrollOutput.post(new Runnable() {
            @Override
            public void run() {
                scrollOutput.fullScroll(View.FOCUS_DOWN);
            }
        });
        resetRunning();
    }

    private void resetRunning() {
        running = false;
        btnRun.setEnabled(capabilitiesReady);
    }

    private void appendOutput(String text) {
        tvOutput.append(text);
        scrollOutput.post(new Runnable() {
            @Override
            public void run() {
                scrollOutput.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void chooseTimeout() {
        final long[] options = new long[]{10_000L, 30_000L, 60_000L, 120_000L};
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) {
            long value = Math.min(options[i], maxTimeoutMs);
            labels[i] = (value / 1000) + " s" + (options[i] > maxTimeoutMs ? "（上限）" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("执行超时")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        timeoutMs = Math.min(options[which], maxTimeoutMs);
                        tvStatus.setText("已设置超时 " + timeoutMs / 1000 + " s");
                    }
                })
                .show();
    }
}
