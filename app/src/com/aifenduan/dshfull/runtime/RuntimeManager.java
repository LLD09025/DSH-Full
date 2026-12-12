package com.aifenduan.dshfull.runtime;

import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.sdk.SdkEvents;
import com.aifenduan.dshfull.sdk.SdkJsonRpcClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 运行时生命周期状态机（纯 Java，可 JVM 测试）。
 *
 * <pre>
 * not-installed ──install──▶ installing ──ok──▶ stopped ──start──▶ starting ──initialize ok──▶ ready
 *       ▲                         │                                      │                       │
 *       └──────────fail────────────┴──────────────fail──────────────────▶ error ◀───────────────┘
 * </pre>
 *
 * <p>只做四件事：payload 是否就位、拉起/停止外部运行时进程、驱动 SDK initialize 握手、
 * 把 SDK 通知转发给监听者。真正的 payload 下载/解压/校验在 runtime-host.md（task-10）里，
 * 这里通过 {@link PayloadProvider}/{@link PayloadInstaller} 留好接缝。</p>
 *
 * <p>所有可能阻塞的操作都跑在单线程 worker 上；监听回调也在该线程触发，
 * UI 需要自己切回主线程（MainActivity 用 runOnUiThread）。</p>
 */
public final class RuntimeManager {

    /** 状态机的六个状态；wire 名与 docs/ app-architecture.md 一致。 */
    public enum State {
        NOT_INSTALLED("not-installed"),
        INSTALLING("installing"),
        STOPPED("stopped"),
        STARTING("starting"),
        READY("ready"),
        ERROR("error");

        private final String wire;

        State(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static State fromWire(String wire) {
            for (State state : values()) {
                if (state.wire.equals(wire)) {
                    return state;
                }
            }
            return ERROR;
        }
    }

    /** 生命周期与会话事件监听。默认方法便于只关心其中一两种。 */
    public interface Listener {
        void onStateChanged(State state, String detail);

        default void onSessionEvent(SdkEvents.Event event) {
        }

        default void onStatusChanged(SdkEvents.Status status) {
        }

        default void onNotification(String method, Map<String, Object> params) {
        }

        default void onApprovalRequested(SdkJsonRpcClient.ApprovalRequest request) {
        }

        default void onQuestionAsked(SdkJsonRpcClient.QuestionRequest request) {
        }
    }

    /** payload 安装接缝：真正实现从运行时包里来；骨架里只提供状态机与回调。 */
    public interface PayloadInstaller {
        void install(Progress progress) throws Exception;
    }

    public interface Progress {
        void report(String message);
    }

    /** initialize 参数与超时；字段与 dsh-sdk-protocol 的 InitializeParams 对应。 */
    public static final class LaunchOptions {
        public String provider;
        public String model;
        public String cwd;
        public String reasoningEffort;
        public Long maxTokens;
        public boolean approvalRequests = true;
        public boolean userQuestions = true;
        public long initializeTimeoutMs = 20_000L;

        public LaunchOptions(String provider, String model, String cwd) {
            this.provider = provider;
            this.model = model;
            this.cwd = cwd;
        }
    }

    private static final int STDERR_TAIL_LINES = 120;

    private final PayloadProvider payloadProvider;
    private final ProcessLauncher launcher;
    private final ExecutorService worker;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<Listener>();
    private static final long START_WATCHDOG_MS = 90_000L;

    private final Deque<String> stderrTail = new ArrayDeque<String>();

    private volatile State state = State.NOT_INSTALLED;
    private volatile String detail = "尚未检查运行时";
    private volatile LaunchedProcess process;
    private volatile SdkJsonRpcClient client;
    private volatile String sessionId;
    private volatile SdkJsonRpcClient.ApprovalHandler approvalHandler;
    private volatile SdkJsonRpcClient.QuestionHandler questionHandler;
    private volatile boolean shuttingDown;

    public RuntimeManager(PayloadProvider payloadProvider, ProcessLauncher launcher) {
        this.payloadProvider = payloadProvider;
        this.launcher = launcher;
        this.worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "dsh-runtime-manager");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    // ---------------- 监听 ----------------

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    // ---------------- 只读视图 ----------------

    public State state() {
        return state;
    }

    public String detail() {
        return detail;
    }

    public SdkJsonRpcClient client() {
        return client;
    }

    public LaunchedProcess process() {
        return process;
    }

    public String sessionId() {
        return sessionId;
    }

    public List<String> stderrTail() {
        synchronized (stderrTail) {
            return new ArrayList<String>(stderrTail);
        }
    }

    public boolean isReady() {
        return state == State.READY && client != null && !client.isClosed();
    }

    /** 审批/提问回调由 UI 层注入；没注入时 SDK 客户端会 fail-closed 成取消。 */
    public void setApprovalHandler(SdkJsonRpcClient.ApprovalHandler handler) {
        this.approvalHandler = handler;
    }

    public void setQuestionHandler(SdkJsonRpcClient.QuestionHandler handler) {
        this.questionHandler = handler;
    }

    // ---------------- 状态机操作 ----------------

    /** 刷新 payload 安装状态；不碰正在运行的进程。 */
    public void refresh() {
        State current = state;
        if (current == State.READY || current == State.STARTING || current == State.INSTALLING) {
            return;
        }
        boolean installed = payloadProvider != null && payloadProvider.isInstalled();
        if (installed) {
            setState(State.STOPPED, "运行时已安装，未启动");
        } else {
            setState(State.NOT_INSTALLED, "运行时未安装：payload 由 DSH Full 运行时包提供");
        }
    }

    /** 异步安装 payload：状态 INSTALLING，完成后回到 STOPPED/ERROR。 */
    public void install(final PayloadInstaller installer) {
        runAsync(new Runnable() {
            @Override
            public void run() {
                if (installer == null) {
                    setState(State.ERROR, "没有可用的安装实现");
                    return;
                }
                setState(State.INSTALLING, "正在安装运行时 payload");
                try {
                    installer.install(new Progress() {
                        @Override
                        public void report(String message) {
                            setState(State.INSTALLING, message == null ? "正在安装运行时 payload" : message);
                        }
                    });
                    ListenerSnapshot.snapshot(listeners);
                    if (payloadProvider != null && payloadProvider.isInstalled()) {
                        setState(State.STOPPED, "运行时安装完成");
                    } else {
                        setState(State.ERROR, "安装结束但未找到运行时标记文件");
                    }
                } catch (Exception e) {
                    setState(State.ERROR, "安装失败：" + describe(e));
                }
            }
        });
    }

    /** 异步启动：拉起进程 → 连 SDK → initialize → READY。 */
    public void start(final LaunchOptions options) {
        final LaunchOptions effective = options == null
                ? new LaunchOptions(null, null, null) : options;
        runAsync(new Runnable() {
            @Override
            public void run() {
                if (state == State.READY || state == State.STARTING) {
                    return;
                }
                if (payloadProvider == null || !payloadProvider.isInstalled()) {
                    setState(State.NOT_INSTALLED, "运行时未安装：请先安装 DSH Full 运行时包");
                    return;
                }
                setState(State.STARTING, "正在启动运行时进程");
                armStartWatchdog();
                try {
                    logLaunchDiagnostics();
                    LaunchedProcess launched = launcher.launch(
                            payloadProvider.launchCommand(), payloadProvider.environment());
                    process = launched;
                    drainStderr(launched);
                    SdkJsonRpcClient rpc = new SdkJsonRpcClient(launched.stdout(), launched.stdin());
                    rpc.setNotificationListener(new SdkJsonRpcClient.NotificationListener() {
                        @Override
                        public void onNotification(String method, Map<String, Object> params) {
                            handleNotification(method, params);
                        }

                        @Override
                        public void onProtocolIssue(String message) {
                            appendStderr("[protocol] " + message);
                        }
                    });
                    rpc.setApprovalHandler(new SdkJsonRpcClient.ApprovalHandler() {
                        @Override
                        public String decide(SdkJsonRpcClient.ApprovalRequest request) {
                            for (Listener listener : listeners) {
                                listener.onApprovalRequested(request);
                            }
                            SdkJsonRpcClient.ApprovalHandler handler = approvalHandler;
                            return handler == null ? "cancelled" : handler.decide(request);
                        }
                    });
                    rpc.setQuestionHandler(new SdkJsonRpcClient.QuestionHandler() {
                        @Override
                        public Map<String, Object> answer(SdkJsonRpcClient.QuestionRequest request) {
                            for (Listener listener : listeners) {
                                listener.onQuestionAsked(request);
                            }
                            SdkJsonRpcClient.QuestionHandler handler = questionHandler;
                            if (handler == null) {
                                return Json.obj("cancelled", Boolean.TRUE);
                            }
                            return handler.answer(request);
                        }
                    });
                    client = rpc;
                    rpc.start();

                    Map<String, Object> params = initializeParams(effective);
                    Map<String, Object> result = rpc.call("initialize", params,
                            effective.initializeTimeoutMs);
                    Map<String, Object> serverInfo = Json.asObject(result.get("serverInfo"));
                    String name = serverInfo == null ? "" : Json.str(serverInfo.get("name"), "");
                    if (!SdkJsonRpcClient.SERVER_NAME.equals(name)) {
                        throw new IOException("initialize 回执身份不符：" + name);
                    }
                    setState(State.READY, "运行时就绪 · " + name);
                } catch (Exception e) {
                    cleanup();
                    setState(State.ERROR, "启动失败：" + describe(e));
                }
            }
        });
    }

    /** 异步停止：尽量发 shutdown，再销毁进程。 */
    public void stop() {
        runAsync(new Runnable() {
            @Override
            public void run() {
                SdkJsonRpcClient rpc = client;
                if (rpc != null) {
                    rpc.shutdownAndClose(2_000L);
                }
                LaunchedProcess launched = process;
                if (launched != null) {
                    launched.destroy();
                }
                client = null;
                process = null;
                setState(State.STOPPED, "运行时已停止");
            }
        });
    }

    /**
     * 在当前会话里发一句话（session/query）。
     *
     * @return JSON-RPC 回执：{@code {kind:"prompt",messageId}} 或 {@code {kind:"command",execution}}
     */
    public Map<String, Object> sendQuery(String text) throws Exception {
        List<Object> blocks = new java.util.ArrayList<Object>();
        blocks.add(Json.obj("type", "text", "text", text));
        return sendQuery(blocks);
    }

    /**
     * 发送多段内容：文本 + 图片（base64）+ 文件引用。
     *
     * @param contentBlocks 已构造好的 SDK contentBlocks
     */
    public Map<String, Object> sendQuery(List<Object> contentBlocks) throws Exception {
        SdkJsonRpcClient rpc = client;
        if (rpc == null || rpc.isClosed() || state != State.READY) {
            throw new IllegalStateException("运行时未就绪（当前：" + state.wire() + "）");
        }
        if (contentBlocks == null || contentBlocks.isEmpty()) {
            throw new IllegalArgumentException("内容为空");
        }
        String id = ensureSessionId();
        Map<String, Object> params = Json.obj(
                "sessionId", id,
                "contentBlocks", Json.arr(contentBlocks.toArray()));
        return rpc.call("session/query", params, 60_000L);
    }

    /** 关闭资源（测试与进程退出用）：先停运行时，再停 worker。 */
    public void shutdown() {
        shuttingDown = true;
        State current = state;
        if (current == State.READY || current == State.STARTING) {
            stop();
        }
        worker.shutdown();
        try {
            worker.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        worker.shutdownNow();
    }

    // ---------------- 内部 ----------------

    private void runAsync(final Runnable task) {
        if (shuttingDown) {
            return;
        }
        worker.submit(task);
    }

    private Map<String, Object> initializeParams(LaunchOptions options) {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        if (options.provider != null) {
            params.put("provider", options.provider);
        }
        if (options.model != null) {
            params.put("model", options.model);
        }
        if (options.cwd != null) {
            params.put("cwd", options.cwd);
        }
        if (options.reasoningEffort != null) {
            params.put("reasoningEffort", options.reasoningEffort);
        }
        if (options.maxTokens != null) {
            params.put("maxTokens", options.maxTokens);
        }
        params.put("approvalRequests", options.approvalRequests);
        Map<String, Object> capabilities = new LinkedHashMap<String, Object>();
        capabilities.put("userQuestions", options.userQuestions);
        params.put("capabilities", capabilities);
        return params;
    }

    private String ensureSessionId() {
        String id = sessionId;
        if (id == null) {
            id = UUID.randomUUID().toString();
            sessionId = id;
        }
        return id;
    }

    private void handleNotification(String method, Map<String, Object> params) {
        for (Listener listener : listeners) {
            listener.onNotification(method, params);
        }
        SdkEvents.Event event = SdkEvents.parseSessionEvent(method, params);
        if (event != null) {
            for (Listener listener : listeners) {
                listener.onSessionEvent(event);
            }
            return;
        }
        SdkEvents.Status status = SdkEvents.parseStatus(method, params);
        if (status != null) {
            for (Listener listener : listeners) {
                listener.onStatusChanged(status);
            }
        }
    }

    private void drainStderr(final LaunchedProcess launched) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(launched.stderr(), StandardCharsets.UTF_8));
                    String line;
                    while (shutdownNotRequested() && (line = reader.readLine()) != null) {
                        appendStderr(line);
                    }
                } catch (IOException ignored) {
                    // 进程结束时 stderr 关闭是正常现象
                }
            }
        }, "dsh-runtime-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    private boolean shutdownNotRequested() {
        return !shuttingDown;
    }

    private void appendStderr(String line) {
        // 真机排障关键：proot/node 的真实报错都在 stderr，必须落盘
        try {
            Class<?> logFile = Class.forName("com.aifenduan.dshfull.host.LogFile");
            java.lang.reflect.Method write = logFile.getMethod("write", String.class, String.class);
            write.invoke(null, "stderr", line);
        } catch (Throwable ignored) {
        }
        synchronized (stderrTail) {
            stderrTail.addLast(line);
            while (stderrTail.size() > STDERR_TAIL_LINES) {
                stderrTail.removeFirst();
            }
        }
    }

    /** 启动前记录：命令、proot/loader、rootfs 关键文件是否可执行（不含任何密钥）。 */
    /** 启动看门狗：进程起来了但对端一直不回 initialize 时，必须给出明确错误而不是静默卡住。 */
    private void armStartWatchdog() {
        Thread watchdog = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(START_WATCHDOG_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (state == State.STARTING) {
                    String tail = "";
                    synchronized (stderrTail) {
                        if (!stderrTail.isEmpty()) tail = " · " + stderrTail.peekLast();
                    }
                    appendStderr("[watchdog] 启动超时 " + (START_WATCHDOG_MS / 1000) + " 秒，强制报错");
                    cleanup();
                    setState(State.ERROR, "启动超时：" + (START_WATCHDOG_MS / 1000) + " 秒内没有收到运行时响应" + tail);
                }
            }
        }, "dsh-start-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private void logLaunchDiagnostics() {
        try {
            Class<?> logFile = Class.forName("com.aifenduan.dshfull.host.LogFile");
            java.lang.reflect.Method write = logFile.getMethod("write", String.class, String.class);
            java.util.List<String> command = payloadProvider.launchCommand();
            write.invoke(null, "launch", "command=" + command);
            write.invoke(null, "launch", "command 含 --patch=" + command.contains("--patch")
                    + " 参数个数=" + command.size());
            try {
                Object patch = payloadProvider.getClass().getMethod("customProviderPatchFile").invoke(payloadProvider);
                if (patch instanceof java.io.File) {
                    java.io.File file = (java.io.File) patch;
                    write.invoke(null, "launch", "自定义渠道 patch 存在=" + file.isFile()
                            + " 路径=" + file.getAbsolutePath() + " 大小=" + file.length());
                }
            } catch (NoSuchMethodException ignored) {
                write.invoke(null, "launch", "自定义渠道 patch 信息不可用");
            }
            Map<String, String> env = payloadProvider.environment();
            write.invoke(null, "launch", "PROOT_LOADER=" + env.get("PROOT_LOADER")
                    + " LD_LIBRARY_PATH=" + env.get("LD_LIBRARY_PATH"));
            if (!command.isEmpty()) {
                java.io.File proot = new java.io.File(command.get(0));
                write.invoke(null, "launch", "proot exists=" + proot.isFile()
                        + " canExec=" + proot.canExecute() + " len=" + proot.length());
            }
            String runtimeDir = payloadProvider.runtimeDir();
            java.io.File node = new java.io.File(runtimeDir, "rootfs/opt/node/bin/node");
            write.invoke(null, "launch", "node exists=" + node.isFile() + " canExec=" + node.canExecute()
                    + " len=" + node.length());
            java.io.File dshBin = new java.io.File(runtimeDir,
                    "rootfs/opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js");
            write.invoke(null, "launch", "dshBin exists=" + dshBin.isFile());
        } catch (Throwable error) {
            // 诊断失败不影响启动
        }
    }

    private void cleanup() {
        SdkJsonRpcClient rpc = client;
        if (rpc != null) {
            rpc.close();
        }
        LaunchedProcess launched = process;
        if (launched != null) {
            launched.destroy();
        }
        client = null;
        process = null;
    }

    private void setState(State next, String nextDetail) {
        state = next;
        detail = nextDetail;
        for (Listener listener : listeners) {
            listener.onStateChanged(next, nextDetail);
        }
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "未知错误";
        }
        String message = error.getMessage();
        if (message == null || message.isEmpty()) {
            return error.getClass().getSimpleName();
        }
        return message;
    }

    /** 小工具：避免在 install 里对 null 集合做遍历。 */
    private static final class ListenerSnapshot {
        private ListenerSnapshot() {
        }

        static void snapshot(List<Listener> listeners) {
            // 目前无副作用；保留给将来需要快照的场合
            Collections.unmodifiableList(new ArrayList<Listener>(listeners));
        }
    }
}
