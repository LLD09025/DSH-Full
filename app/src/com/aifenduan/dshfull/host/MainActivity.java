package com.aifenduan.dshfull.host;

import android.Manifest;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.aifenduan.dshfull.R;
import com.aifenduan.dshfull.hostapi.HostApiClient;
import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.runtime.RuntimeManager;
import com.aifenduan.dshfull.sdk.SdkEvents;
import com.aifenduan.dshfull.sdk.SdkJsonRpcClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对话页：真实 SDK 通道 + 原生气泡 / 工具卡片 / 审批提问卡片 / 底部导航。
 *
 * <p>不依赖 WebView、不跳转 DSH Go。没有取消生成 API 时，「停止」如实说明并只提供
 * 停止引擎这个真实动作，不伪造“已停止”。</p>
 */
public class MainActivity extends HostPageActivity implements RuntimeManager.Listener {

    /** 其它页面带过来的输入框预填文本（例如斜杠命令）。 */
    public static final String EXTRA_PREFILL = "com.aifenduan.dshfull.extra.PREFILL";

    private static final long ANSWER_TIMEOUT_MS = 60_000L;
    private static final int REQ_NOTIFICATIONS = 41;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private RuntimeManager runtime;

    private TextView tvEngineChip;
    private TextView tvHostChip;
    private TextView tvStateDetail;
    private ScrollView scrollChat;
    private LinearLayout chatContainer;
    /** 待发送的图片块（type=image + base64）与文本文件内容。 */
    private final java.util.List<Map<String, Object>> pendingImages = new java.util.ArrayList<Map<String, Object>>();
    private final StringBuilder pendingFileText = new StringBuilder();
    private TextView tvAttachments;
    /** 已见过的会话事件类型（每种只记一次日志，避免刷屏）。 */
    private final java.util.Set<String> seenEventTypes = new java.util.HashSet<String>();
    /** 已经渲染过的 assistant 消息 id：防止重连/恢复时重复显示同一条回复。 */
    private final java.util.Set<String> renderedMessages = new java.util.HashSet<String>();
    private LinearLayout emptyState;
    private LinearLayout suggestionContainer;
    private EditText etInput;
    private Button btnSend;
    private Button btnStop;

    private HostApiClient hostClient;
    private HostApiClient.StateListener hostStateListener;

    private View typingView;
    private boolean running;
    private String shownActiveSession;

    private boolean receiverRegistered;
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            String state = intent.getStringExtra(DshRuntimeService.EXTRA_STATE);
            String message = intent.getStringExtra(DshRuntimeService.EXTRA_MESSAGE);
            renderEngine(state, message);
            renderHost();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        try {
            super.onCreate(savedInstanceState);
            LogFile.write("MainActivity", "onCreate");
            setContentView(R.layout.activity_main);

            tvEngineChip = findViewById(R.id.tv_engine_chip);
            tvHostChip = findViewById(R.id.tv_host_chip);
            tvStateDetail = findViewById(R.id.tv_state_detail);
            scrollChat = findViewById(R.id.scroll_chat);
            chatContainer = findViewById(R.id.chat_container);
            emptyState = findViewById(R.id.empty_state);
            suggestionContainer = findViewById(R.id.suggestion_container);
            etInput = findViewById(R.id.et_input);
            btnSend = findViewById(R.id.btn_send);
            btnStop = findViewById(R.id.btn_stop);

            runtime = ((DshApp) getApplication()).runtime();
            runtime.addListener(this);
            runtime.refresh();
            bindApprovalAndQuestions();
            bindBottomNav(R.id.nav_chat);
            applyPrefill(getIntent());
        bindButtonPress(findViewById(R.id.btn_send));
        bindButtonPress(findViewById(R.id.btn_stop));
            bindComposer();
        bindAttachments();
            buildSuggestions();
            renderEngine(runtime.state().wire(), runtime.detail());

            hostClient = ((DshApp) getApplication()).hostClient();
            if (hostClient != null) {
                hostStateListener = new HostApiClient.StateListener() {
                    @Override
                    public void onStateChanged(final HostApiClient.State state, final String detail) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                renderHost();
                            }
                        });
                    }
                };
                hostClient.addStateListener(hostStateListener);
            }
            renderHost();

            requestNotificationPermissionIfNeeded();
            if (!FirstRunActivity.isDone(this)) {
                startActivity(new Intent(MainActivity.this, FirstRunActivity.class));
            }
            updateEmptyState();
        } catch (Throwable error) {
            SafeScreen.guard(this, error, "MainActivity");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        ((DshApp) getApplication()).autoStartEngineIfPossible();
        IntentFilter filter = new IntentFilter(DshRuntimeService.ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(statusReceiver, filter);
        }
        receiverRegistered = true;
        renderEngine(runtime.state().wire(), runtime.detail());
        renderHost();
        announceActiveSession();
        applyPendingInput();
    }

    @Override
    protected void onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver);
            receiverRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        runtime.removeListener(this);
        if (hostClient != null && hostStateListener != null) {
            hostClient.removeStateListener(hostStateListener);
            hostStateListener = null;
        }
        super.onDestroy();
    }

    // ---------------- 顶栏状态 ----------------

    /** 按钮按压微缩放，降低"点下去没反馈"的感觉。 */
    private void bindButtonPress(View button) {
        if (button == null || button.getTag(R.id.tag_press) != null) return;
        button.setTag(R.id.tag_press, Boolean.TRUE);
        button.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View target, android.view.MotionEvent event) {
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                    target.animate().scaleX(0.94f).scaleY(0.94f).setDuration(70).start();
                } else if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP
                        || event.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) {
                    target.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                }
                return false;
            }
        });
    }

    private void applyPrefill(android.content.Intent intent) {
        if (intent == null || etInput == null) return;
        String prefill = intent.getStringExtra(EXTRA_PREFILL);
        if (prefill == null || prefill.isEmpty()) return;
        etInput.setText(prefill);
        etInput.setSelection(prefill.length());
        intent.removeExtra(EXTRA_PREFILL);
    }

    private void renderEngine(String wire, String detail) {
        if (tvEngineChip == null || tvStateDetail == null) {
            return;
        }
        boolean ready = "ready".equals(wire);
        boolean error = "error".equals(wire);
        tvEngineChip.setText("引擎 · " + (wire == null ? "?" : wire));
        tvEngineChip.setTextColor(getColorCompat(ready ? R.color.dsh_accent
                : error ? R.color.dsh_danger : R.color.dsh_text_secondary));
        String shortDetail = detail == null ? "" : detail;
        if (shortDetail.length() > 60) {
            shortDetail = shortDetail.substring(0, 60) + "…（详情在 设置 → 引擎）";
        }
        tvStateDetail.setText(shortDetail);
        btnSend.setEnabled(ready);
        if (!ready && running) {
            running = false;
            removeTyping();
        }
        updateRunningUi();
    }

    private void renderHost() {
        if (tvHostChip == null) {
            return;
        }
        String text = "Host · 未连接";
        int color = R.color.dsh_text_secondary;
        if (hostClient != null) {
            try {
                HostApiClient.State state = hostClient.state();
                text = "Host · " + (state == null ? "?" : state.wire());
                color = hostClient.isReady() ? R.color.dsh_accent : R.color.dsh_text_secondary;
            } catch (RuntimeException ignored) {
                text = "Host · 状态未知";
            }
        }
        tvHostChip.setText(text);
        tvHostChip.setTextColor(getColorCompat(color));
    }

    private int getColorCompat(int id) {
        return getResources().getColor(id);
    }

    // ---------------- 输入区 ----------------

    private void bindAttachments() {
        tvAttachments = findViewById(R.id.tv_attachments);
        View imageButton = findViewById(R.id.btn_pick_image);
        View fileButton = findViewById(R.id.btn_pick_file);
        if (imageButton != null) {
            imageButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    pickAttachment("image/*", REQ_IMAGE);
                }
            });
        }
        if (fileButton != null) {
            fileButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    pickAttachment("text/*", REQ_FILE);
                }
            });
        }
    }

    private static final int REQ_IMAGE = 6101;
    /** 回复超时：超过这个时间没有任何 assistant 事件，就在状态行提示，不阻塞后续输入。 */
    private static final long RESPONSE_TIMEOUT_MS = 120_000L;
    private static final int REQ_FILE = 6102;

    private void pickAttachment(String mime, int requestCode) {
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT);
            intent.setType(mime);
            intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
            startActivityForResult(android.content.Intent.createChooser(intent, "选择文件"), requestCode);
        } catch (RuntimeException error) {
            appendStatusLine("打不开文件选择器：" + error.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        android.net.Uri uri = data.getData();
        if (requestCode == REQ_IMAGE) {
            attachImage(uri);
        } else if (requestCode == REQ_FILE) {
            attachTextFile(uri);
        }
    }

    private void attachImage(android.net.Uri uri) {
        try {
            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "image/jpeg";
            if (!mime.equals("image/png") && !mime.equals("image/jpeg")
                    && !mime.equals("image/webp") && !mime.equals("image/gif")) {
                appendStatusLine("暂不支持这种图片格式：" + mime);
                return;
            }
            byte[] bytes = readAll(uri, 8 * 1024 * 1024);
            if (bytes == null) {
                appendStatusLine(getString(R.string.attach_image_too_big));
                return;
            }
            String base64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
            Map<String, Object> block = Json.obj(
                    "type", "image",
                    "mimeType", mime,
                    "data", base64,
                    "name", "image-" + (pendingImages.size() + 1) + (mime.contains("png") ? ".png" : ".jpg"));
            pendingImages.add(block);
            LogFile.write("chat", "已附加图片 " + mime + " " + bytes.length + " 字节");
            refreshAttachmentHint();
        } catch (Exception error) {
            appendStatusLine("读取图片失败：" + error.getMessage());
        }
    }

    private void attachTextFile(android.net.Uri uri) {
        try {
            byte[] bytes = readAll(uri, 256 * 1024);
            if (bytes == null) {
                appendStatusLine(getString(R.string.attach_file_too_big));
                return;
            }
            String text = new String(bytes, "UTF-8");
            if (text.indexOf(' ') >= 0) {
                appendStatusLine(getString(R.string.attach_file_unsupported));
                return;
            }
            String name = displayName(uri);
            pendingFileText.append("\n\n【文件：").append(name).append("】\n").append(text);
            LogFile.write("chat", "已附加文本文件 " + name + " " + bytes.length + " 字节");
            refreshAttachmentHint();
        } catch (Exception error) {
            appendStatusLine("读取文件失败：" + error.getMessage());
        }
    }

    private byte[] readAll(android.net.Uri uri, int limit) throws java.io.IOException {
        java.io.InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) return null;
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > limit) return null;
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            try { in.close(); } catch (java.io.IOException ignored) { }
        }
    }

    private String displayName(android.net.Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) return "file";
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    private void refreshAttachmentHint() {
        if (tvAttachments == null) return;
        if (pendingImages.isEmpty() && pendingFileText.length() == 0) {
            tvAttachments.setVisibility(View.GONE);
            return;
        }
        StringBuilder builder = new StringBuilder("待发送：");
        if (!pendingImages.isEmpty()) builder.append(pendingImages.size()).append(" 张图片 ");
        if (pendingFileText.length() > 0) builder.append("1 个文本文件");
        builder.append("（点发送一起带上）");
        tvAttachments.setText(builder.toString());
        tvAttachments.setVisibility(View.VISIBLE);
    }

    private void bindComposer() {
        findViewById(R.id.btn_send).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendMessage();
            }
        });
        btnStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                showStopDialog();
            }
        });
    }

    private void updateRunningUi() {
        btnStop.setVisibility(running ? View.VISIBLE : View.GONE);
    }

    private void sendMessage() {
        String rawText = etInput.getText().toString().trim();
        final java.util.List<Object> blocks = new java.util.ArrayList<Object>();
        StringBuilder fullText = new StringBuilder(rawText);
        if (pendingFileText.length() > 0) {
            fullText.append(pendingFileText);
        }
        if (fullText.length() == 0 && pendingImages.isEmpty()) {
            appendStatusLine("内容为空，没有发送");
            return;
        }
        final String text = fullText.toString();
        blocks.add(Json.obj("type", "text", "text", text.isEmpty() ? "（图片）" : text));
        blocks.addAll(pendingImages);
        if (!runtime.isReady()) {
            appendStatusLine("引擎未就绪（" + runtime.state().wire() + "），正在尝试自动启动…");
            ((DshApp) getApplication()).autoStartEngineIfPossible();
            return;
        }
        LogFile.write("chat", "发送：文字 " + text.length() + " 字，图片 " + pendingImages.size()
                + " 张，引擎 " + runtime.state().wire());
        // 立即显示"正在生成"，不等 status 事件（SDK 可能不发）
        running = true;
        ensureTyping();
        updateRunningUi();
        etInput.setText("");
        appendUserBubble(text.isEmpty() ? "（图片）" : text);
        final int imageCount = pendingImages.size();
        pendingImages.clear();
        pendingFileText.setLength(0);
        refreshAttachmentHint();
        final String activeSession = ((DshApp) getApplication()).activeSessionId();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Map<String, Object> receipt;
                    if (!activeSession.isEmpty()) {
                        // 会话页选中了 host/session/create 的会话：把该 id 传给 session/query
                        SdkJsonRpcClient rpc = runtime.client();
                        if (rpc == null) {
                            throw new IllegalStateException("SDK 通道未就绪");
                        }
                        Map<String, Object> params = Json.obj(
                                "sessionId", activeSession,
                                "contentBlocks", Json.arr(blocks.toArray()));
                        try {
                            receipt = rpc.call("session/query", params, 60_000L);
                        } catch (Exception sessionError) {
                            // 会话页建的会话可能还没在 SDK 侧 attach：回退到默认会话，别让用户卡住
                            LogFile.write("chat", "指定会话发送失败，回退默认会话：" + sessionError.getMessage());
                            receipt = runtime.sendQuery(blocks);
                        }
                    } else {
                        receipt = runtime.sendQuery(blocks);
                    }
                    final String kind = String.valueOf(receipt.get("kind"));
                    LogFile.write("chat", "已受理：kind=" + kind);
                    scheduleResponseWatchdog();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            appendStatusLine("已入队（" + kind + (imageCount > 0 ? " · 图片 " + imageCount + " 张" : "") + "）"
                                    + (activeSession.isEmpty() ? "" : " · 会话 " + shortId(activeSession))
                                    + "，等待模型回复…");
                        }
                    });
                } catch (final Exception error) {
                    LogFile.write("chat", "发送失败：" + error.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            removeTyping();
                            running = false;
                            updateRunningUi();
                        }
                    });
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            appendErrorCard("发送失败", String.valueOf(error.getMessage()));
                        }
                    });
                }
            }
        }, "dsh-send").start();
    }

    private void showStopDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.chat_stop_title)
                .setMessage(R.string.chat_stop_message)
                .setPositiveButton(R.string.chat_stop_engine, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        DshRuntimeService.stop(MainActivity.this);
                        appendStatusLine("已请求停止引擎");
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    // ---------------- 气泡与卡片 ----------------

    private View inflate(int layout) {
        View view = getLayoutInflater().inflate(layout, chatContainer, false);
        chatContainer.addView(view);
        updateEmptyState();
        // 入场：轻微上移 + 淡入，比直接出现自然
        view.setAlpha(0f);
        view.setTranslationY(20f);
        view.animate().alpha(1f).translationY(0f).setDuration(200)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        scrollToBottom();
        return view;
    }

    private void appendUserBubble(String text) {
        View view = inflate(R.layout.item_message_user);
        TextView bubble = view.findViewById(R.id.tv_bubble_text);
        bubble.setText(text);
    }

    private void appendAssistantBubble(String text) {
        View view = inflate(R.layout.item_message_assistant);
        TextView bubble = view.findViewById(R.id.tv_bubble_text);
        bubble.setText(text);
        removeTyping();
    }

    private void appendStatusLine(String text) {
        View view = inflate(R.layout.item_message_status);
        TextView line = view.findViewById(R.id.tv_status_line);
        line.setText(text);
    }

    private void appendToolCard(String title, String subtitle) {
        View view = inflate(R.layout.item_message_tool);
        TextView toolTitle = view.findViewById(R.id.tv_tool_title);
        TextView toolSubtitle = view.findViewById(R.id.tv_tool_subtitle);
        toolTitle.setText(title);
        if (subtitle == null || subtitle.isEmpty()) {
            toolSubtitle.setVisibility(View.GONE);
        } else {
            toolSubtitle.setVisibility(View.VISIBLE);
            toolSubtitle.setText(subtitle);
        }
    }

    private void appendErrorCard(String title, String message) {
        View view = inflate(R.layout.item_message_tool);
        TextView toolTitle = view.findViewById(R.id.tv_tool_title);
        TextView toolSubtitle = view.findViewById(R.id.tv_tool_subtitle);
        toolTitle.setText(TextUtils.isEmpty(title) ? "出错了" : title);
        toolTitle.setTextColor(getColorCompat(R.color.dsh_danger));
        toolSubtitle.setText(message == null ? "" : message);
    }

    private void ensureTyping() {
        if (typingView != null) {
            return;
        }
        typingView = inflate(R.layout.item_message_status);
        TextView line = typingView.findViewById(R.id.tv_status_line);
        line.setText("DSH 正在生成…");
    }

    private void removeTyping() {
        if (typingView != null) {
            chatContainer.removeView(typingView);
            typingView = null;
        }
    }

    /** 回复看门狗：超时没有 assistant 消息就把情况写清楚，避免"卡住但无提示"。 */
    private void scheduleResponseWatchdog() {
        final long started = System.currentTimeMillis();
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (running) {
                    long waited = (System.currentTimeMillis() - started) / 1000;
                    appendStatusLine("已等待 " + waited + " 秒仍无回复：可能是模型/中转站超时，"
                            + "或密钥/模型名不对。详情见 设置 →「模型与 Key 自检」与运行日志。");
                    LogFile.write("chat", "回复超时 " + waited + " 秒");
                }
            }
        }, RESPONSE_TIMEOUT_MS);
    }

    private void scrollToBottom() {
        scrollChat.post(new Runnable() {
            @Override
            public void run() {
                scrollChat.smoothScrollTo(0, chatContainer.getHeight());
            }
        });
    }

    private void updateEmptyState() {
        emptyState.setVisibility(chatContainer.getChildCount() == 0 ? View.VISIBLE : View.GONE);
    }

    private void buildSuggestions() {
        String[] prompts = new String[]{
                "用三句话总结这段对话",
                "看看工作区里有哪些文件，挑重要的告诉我",
                "帮我把刚才的内容整理成待办清单"
        };
        for (final String prompt : prompts) {
            Button chip = new Button(this, null, 0, R.style.Dsh_Button_Ghost);
            chip.setText(prompt);
            chip.setAllCaps(false);
            chip.setTextSize(12f);
            chip.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            chip.setTextColor(getColorCompat(R.color.dsh_text));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = (int) (getResources().getDisplayMetrics().density * 6);
            suggestionContainer.addView(chip, params);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    etInput.setText(prompt);
                    etInput.setSelection(etInput.getText().length());
                }
            });
        }
    }

    /** 工具与命令页点了斜杠命令：把 "/name " 填进输入框（只填，不自动发送）。 */
    private void applyPendingInput() {
        String pending = ((DshApp) getApplication()).consumePendingInput();
        if (pending == null || pending.isEmpty()) {
            return;
        }
        etInput.setText(pending);
        etInput.setSelection(etInput.getText().length());
        appendStatusLine("已填入命令：" + pending.trim() + "（回车发送）");
    }

    private void announceActiveSession() {
        String active = ((DshApp) getApplication()).activeSessionId();
        if (active == null) {
            active = "";
        }
        if (active.equals(shownActiveSession == null ? "" : shownActiveSession)) {
            return;
        }
        shownActiveSession = active;
        if (!active.isEmpty()) {
            appendStatusLine("当前会话：" + active + "（来自会话页；发送时传给 session/query）");
        }
    }

    private static String shortId(String id) {
        return id.length() > 12 ? id.substring(0, 12) + "…" : id;
    }

    // ---------------- 审批 / 提问（原生卡片） ----------------

    private void bindApprovalAndQuestions() {
        runtime.setApprovalHandler(new SdkJsonRpcClient.ApprovalHandler() {
            @Override
            public String decide(SdkJsonRpcClient.ApprovalRequest request) {
                // 完全权限：工具调用自动放行；部分权限：弹原生卡片等用户点
                if (((DshApp) getApplication()).isFullAccess()) {
                    LogFile.write("approval", "完全权限，自动允许：" + request.toolName);
                    return "allowed-once";
                }
                return askApproval(request);
            }
        });
        runtime.setQuestionHandler(new SdkJsonRpcClient.QuestionHandler() {
            @Override
            public Map<String, Object> answer(SdkJsonRpcClient.QuestionRequest request) {
                return askQuestion(request);
            }
        });
    }

    /** 工作线程调用：插入卡片、阻塞等原生按钮；超时/取消 → cancelled（fail-closed）。 */
    private String askApproval(final SdkJsonRpcClient.ApprovalRequest request) {
        final AtomicReference<String> outcome = new AtomicReference<String>("cancelled");
        final CountDownLatch latch = new CountDownLatch(1);
        ui.post(new Runnable() {
            @Override
            public void run() {
                View card = inflate(R.layout.item_message_approval);
                TextView title = card.findViewById(R.id.tv_approval_title);
                TextView reason = card.findViewById(R.id.tv_approval_reason);
                title.setText("需要批准：" + (request.toolName == null ? "工具" : request.toolName));
                reason.setText(request.reason == null ? "这个操作需要你点一下同意。" : request.reason);
                card.findViewById(R.id.btn_approval_allow).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        outcome.set("allowed-once");
                        latch.countDown();
                    }
                });
                card.findViewById(R.id.btn_approval_deny).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        outcome.set("rejected");
                        latch.countDown();
                    }
                });
            }
        });
        try {
            if (!latch.await(ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                outcome.set("cancelled");
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        appendStatusLine("审批超时，已按取消处理");
                    }
                });
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            outcome.set("cancelled");
        }
        return outcome.get();
    }

    /** 提问：把第一题的选项做成一排原生按钮；取消 = {cancelled:true}。 */
    private Map<String, Object> askQuestion(final SdkJsonRpcClient.QuestionRequest request) {
        final AtomicReference<Map<String, Object>> result =
                new AtomicReference<Map<String, Object>>(Json.obj("cancelled", Boolean.TRUE));
        final CountDownLatch latch = new CountDownLatch(1);
        if (request.questions == null || request.questions.isEmpty()) {
            return result.get();
        }
        final Map<String, Object> first = request.questions.get(0);
        final String questionId = String.valueOf(first.get("id"));
        final String questionText = first.get("question") == null ? "请选择一个选项" : String.valueOf(first.get("question"));
        final String[] labels = optionLabels(first);
        ui.post(new Runnable() {
            @Override
            public void run() {
                View card = inflate(R.layout.item_message_question);
                TextView title = card.findViewById(R.id.tv_question_title);
                title.setText(questionText);
                LinearLayout options = card.findViewById(R.id.question_options);
                for (final String label : labels) {
                    Button button = new Button(MainActivity.this, null, 0, R.style.Dsh_Button_Ghost);
                    button.setText(label);
                    button.setAllCaps(false);
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    params.bottomMargin = (int) (getResources().getDisplayMetrics().density * 6);
                    options.addView(button, params);
                    button.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View view) {
                            result.set(Json.obj("answers", Json.arr(
                                    Json.obj("id", questionId, "selected", Json.arr(label)))));
                            latch.countDown();
                        }
                    });
                }
                card.findViewById(R.id.btn_question_cancel).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View view) {
                        latch.countDown();
                    }
                });
            }
        });
        try {
            if (!latch.await(ANSWER_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        appendStatusLine("提问超时，已按取消处理");
                    }
                });
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    private static String[] optionLabels(Map<String, Object> question) {
        List<Object> options = Json.asArray(question.get("options"));
        if (options == null) {
            return new String[0];
        }
        List<String> labels = new ArrayList<String>();
        for (Object optionObj : options) {
            Map<String, Object> option = Json.asObject(optionObj);
            if (option != null && option.get("label") != null) {
                labels.add(String.valueOf(option.get("label")));
            }
        }
        return labels.toArray(new String[0]);
    }

    // ---------------- Runtime / SDK 回调 ----------------

    @Override
    public void onStateChanged(final RuntimeManager.State state, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                renderEngine(state.wire(), detail);
            }
        });
    }

    @Override
    public void onSessionEvent(final SdkEvents.Event event) {
        if (event != null && event.type != null && seenEventTypes.add(event.type)) {
            LogFile.write("chat", "首次收到事件类型：" + event.type);
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (event.assistantText != null) {
                    String messageId = messageIdOf(event.raw);
                    if (messageId != null && !renderedMessages.add(messageId)) {
                        LogFile.write("chat", "跳过重复消息 " + messageId);
                        return;
                    }
                    LogFile.write("chat", "收到回复 " + event.assistantText.length() + " 字");
                    appendAssistantBubble(event.assistantText);
                } else if ("turn/end".equals(event.type)) {
                    LogFile.write("chat", "回合结束：" + event.turnEndReason);
                    appendStatusLine("回合结束（" + (event.turnEndReason == null ? "未知" : event.turnEndReason) + "）");
                    removeTyping();
                } else if ("tool/call".equals(event.type)) {
                    String name = event.toolName == null ? "工具" : event.toolName;
                    appendToolCard("调用工具：" + name, callIdOf(event.raw));
                } else if ("user/message".equals(event.type)) {
                    // 自己发的消息已在本地回显
                }
            }
        });
    }

    @Override
    public void onStatusChanged(final SdkEvents.Status status) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                running = status.running;
                if (running) {
                    ensureTyping();
                } else {
                    removeTyping();
                }
                updateRunningUi();
            }
        });
    }

    private static String messageIdOf(Map<String, Object> event) {
        if (event == null) return null;
        Map<String, Object> data = Json.asObject(event.get("data"));
        if (data == null) return null;
        Map<String, Object> message = Json.asObject(data.get("message"));
        if (message == null) return null;
        return Json.str(message.get("id"), Json.str(message.get("messageId"), null));
    }

    private static String callIdOf(Map<String, Object> event) {
        Map<String, Object> data = Json.asObject(event.get("data"));
        if (data == null) {
            return null;
        }
        String callId = Json.str(data.get("callId"), null);
        return callId == null ? null : "callId " + callId;
    }

    // ---------------- 通知权限 ----------------

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
            }
        }
    }
}
