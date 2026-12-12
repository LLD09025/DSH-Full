package com.aifenduan.dshfull.hostapi;

import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.json.Json.JsonException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host API（{@code host/1}）客户端：本机回环 TCP + 换行分隔 JSON-RPC 2.0。
 *
 * <p>与 {@code SdkJsonRpcClient}（Channel A，stdin/stdout）并列的第二通道：</p>
 * <ul>
 *   <li>握手来自 App 私有文件 {@code <filesDir>/dsh-home/host-handshake.json}，
 *       每次重连都重新读（运行时重启后端口和 token 都会变）；</li>
 *   <li>每个请求把 {@code params.auth.token} 填进参数，服务端校验后剥掉；</li>
 *   <li>支持请求超时、断线自动重连（指数退避）、状态回调、错误码映射；</li>
 *   <li>线程安全：一个读线程顺序处理入站帧，写帧串行，请求用 id→future 关联。</li>
 * </ul>
 *
 * <p><b>token 安全：</b>token 只存在于 {@link HostHandshake} 和请求参数里；
 * 本类的状态 detail、异常消息、{@link #debugDescription()} 都不含 token，
 * 也不打印 {@code params}。</p>
 */
public final class HostApiClient implements Closeable {

    // ---------------- wire 方法名（与 host-plugin 注册表一致） ----------------
    public static final String M_HOST_HELLO = "host/hello";
    public static final String M_LIFECYCLE_STATUS = "host/lifecycle/status";
    public static final String M_SESSION_LIST = "host/session/list";
    public static final String M_SESSION_SEARCH = "host/session/search";
    public static final String M_MODELS_LIST = "host/models/list";
    public static final String M_FS_LIST = "host/fs/list";
    public static final String M_FS_READ = "host/fs/read";
    public static final String M_FS_WRITE = "host/fs/write";
    public static final String M_DIAGNOSTICS_SUMMARY = "host/diagnostics/summary";

    /** 客户端状态，UI 直接展示。 */
    public enum State {
        STOPPED("stopped"),
        CONNECTING("connecting"),
        READY("ready"),
        RECONNECTING("reconnecting"),
        FAILED("failed");

        private final String wire;

        State(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** 状态监听；回调在后台线程，UI 自己切主线程。 */
    public interface StateListener {
        void onStateChanged(State state, String detail);
    }

    /** 握手来源：每次重连调用一次，保证运行时重启后的新 port/token 生效。 */
    public interface HandshakeProvider {
        HostHandshake load() throws HostApiException;
    }

    private static final int MAX_LINE_BYTES = 1024 * 1024;
    private static final long DEFAULT_CONNECT_TIMEOUT_MS = 5000L;
    private static final long DEFAULT_REQUEST_TIMEOUT_MS = 15000L;
    private static final long DEFAULT_RECONNECT_DELAY_MS = 1000L;

    private static final class Pending {
        final String method;
        final CompletableFuture<Map<String, Object>> future = new CompletableFuture<Map<String, Object>>();

        Pending(String method) {
            this.method = method;
        }
    }

    private final HandshakeProvider handshakeProvider;
    private final long connectTimeoutMs;
    private final long requestTimeoutMs;
    private final long reconnectDelayMs;
    private final int maxReconnectAttempts; // <=0 表示不限次数
    private final boolean autoHello;

    private final Object lifecycleLock = new Object();
    private final Object stateLock = new Object();
    private final Object writeLock = new Object();
    private final ConcurrentMap<String, Pending> pending = new ConcurrentHashMap<String, Pending>();
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<StateListener>();
    private final AtomicLong idCounter = new AtomicLong();
    private final ScheduledExecutorService timer;

    private volatile boolean running;
    private volatile boolean closed;
    private volatile State state = State.STOPPED;
    private volatile String detail = "未启动";
    private volatile Thread runner;
    private volatile Socket socket;
    private volatile BufferedWriter writer;
    private volatile HostHandshake currentHandshake;
    private volatile String lastDisconnectReason = "";
    private volatile long connectionEpoch;
    private volatile Map<String, Object> lastHello;
    private volatile String lastHelloError;
    private volatile int reconnects;

    // ---------------- 构造 ----------------

    public HostApiClient(HandshakeProvider handshakeProvider) {
        this(handshakeProvider, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_REQUEST_TIMEOUT_MS,
                DEFAULT_RECONNECT_DELAY_MS, 0, true);
    }

    public HostApiClient(HandshakeProvider handshakeProvider, long connectTimeoutMs,
                         long requestTimeoutMs, long reconnectDelayMs, int maxReconnectAttempts,
                         boolean autoHello) {
        if (handshakeProvider == null) {
            throw new IllegalArgumentException("handshakeProvider 不能为 null");
        }
        if (connectTimeoutMs <= 0L || requestTimeoutMs <= 0L || reconnectDelayMs < 0L) {
            throw new IllegalArgumentException("超时/退避参数必须为正");
        }
        this.handshakeProvider = handshakeProvider;
        this.connectTimeoutMs = connectTimeoutMs;
        this.requestTimeoutMs = requestTimeoutMs;
        this.reconnectDelayMs = reconnectDelayMs;
        this.maxReconnectAttempts = maxReconnectAttempts;
        this.autoHello = autoHello;
        this.timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "dsh-hostapi-timer");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    /** 固定握手（测试/内置用）。 */
    public static HandshakeProvider fixedProvider(final HostHandshake handshake) {
        return new HandshakeProvider() {
            @Override
            public HostHandshake load() {
                return handshake;
            }
        };
    }

    /** 每次重连都重新读握手文件（生产用）。 */
    public static HandshakeProvider fileProvider(final File file) {
        return new HandshakeProvider() {
            @Override
            public HostHandshake load() throws HostApiException {
                return HostHandshakeFiles.read(file);
            }
        };
    }

    // ---------------- 生命周期 ----------------

    /** 后台连接并保持重连；失败/断开都不会抛给调用者（状态走监听）。 */
    public void start() {
        synchronized (lifecycleLock) {
            if (closed || running) {
                return;
            }
            running = true;
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    maintainLoop();
                }
            }, "dsh-hostapi");
            thread.setDaemon(true);
            runner = thread;
            thread.start();
        }
    }

    /** 停止连接并保留客户端对象（可再次 start）。挂起请求按 CLOSED 失败。 */
    public void stop() {
        synchronized (lifecycleLock) {
            running = false;
        }
        closeSocket();
        rejectPending(HostApiException.closed());
        Thread thread = runner;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        setState(State.STOPPED, "已停止");
    }

    /** 停止并释放定时器；之后不可再用。 */
    @Override
    public void close() {
        stop();
        closed = true;
        timer.shutdownNow();
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isReady() {
        return state == State.READY;
    }

    public State state() {
        return state;
    }

    public String detail() {
        return detail;
    }

    /** 最近一次 host/hello 结果（可空）；不含 token。 */
    public Map<String, Object> lastHello() {
        return lastHello;
    }

    public String lastHelloError() {
        return lastHelloError;
    }

    public int reconnectCount() {
        return reconnects;
    }

    /** 可安全展示的一行状态（无 token）。 */
    public String statusLine() {
        StringBuilder sb = new StringBuilder();
        sb.append("Host 通道 ").append(state.wire());
        if (detail != null && !detail.isEmpty()) {
            sb.append(" · ").append(detail);
        }
        Map<String, Object> hello = lastHello;
        if (hello != null) {
            Object protocol = hello.get("protocol");
            if (protocol instanceof String) {
                sb.append(" · ").append(protocol);
            }
            Object capabilities = hello.get("capabilities");
            if (capabilities instanceof List) {
                sb.append(" · ").append(((List<?>) capabilities).size()).append(" 个方法");
            }
        }
        return sb.toString();
    }

    /** 调试摘要（无 token）。 */
    public String debugDescription() {
        return "HostApiClient{state=" + state.wire() + ", detail=" + detail
                + ", handshake=" + (currentHandshake == null ? "null" : currentHandshake.describe())
                + ", reconnects=" + reconnects + "}";
    }

    public void addStateListener(StateListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeStateListener(StateListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /** 等通道就绪（阻塞，后台线程用）。 */
    public boolean awaitReady(long timeoutMs) {
        return awaitState(State.READY, timeoutMs);
    }

    /** 等某个状态（阻塞；超时或客户端关闭返回 false）。 */
    public boolean awaitState(State target, long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        synchronized (stateLock) {
            while (!closed) {
                if (state == target) {
                    return true;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    return false;
                }
                try {
                    stateLock.wait(Math.min(remaining, 100L));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
    }

    // ---------------- 连接维护 ----------------

    private void maintainLoop() {
        int failures = 0;
        try {
            while (running && !closed) {
                long startedAt = System.currentTimeMillis();
                try {
                    setState(State.CONNECTING, "读取握手文件");
                    HostHandshake handshake = handshakeProvider.load();
                    currentHandshake = handshake;
                    setState(State.CONNECTING, "连接 " + handshake.endpoint());
                    connectSocket(handshake);
                    failures = 0;
                    setState(State.READY, handshake.endpoint());
                    maybeFetchHello();
                    readLoop();
                    if (running && !closed) {
                        reconnects++;
                        setState(State.RECONNECTING, "连接已断开"
                                + (lastDisconnectReason.isEmpty() ? "" : "：" + lastDisconnectReason));
                    }
                } catch (HostApiException error) {
                    if (!running || closed) {
                        break;
                    }
                    failures++;
                    setState(State.RECONNECTING, error.name() + " · " + error.getMessage());
                } catch (RuntimeException error) {
                    if (!running || closed) {
                        break;
                    }
                    failures++;
                    setState(State.RECONNECTING, "内部错误 · " + error.getClass().getSimpleName());
                } finally {
                    closeSocket();
                }
                if (!running || closed) {
                    break;
                }
                if (maxReconnectAttempts > 0 && failures >= maxReconnectAttempts) {
                    setState(State.FAILED, "连续 " + failures + " 次连接失败，已停止重连");
                    break;
                }
                sleepBackoff(failures, System.currentTimeMillis() - startedAt);
            }
        } finally {
            closeSocket();
            rejectPending(HostApiException.disconnected("连接线程已退出"));
            if (running && !closed && state != State.FAILED) {
                setState(State.RECONNECTING, "连接线程已退出");
            } else if (!running) {
                setState(State.STOPPED, "已停止");
            }
        }
    }

    private void sleepBackoff(int failures, long connectedForMs) {
        long delay = reconnectDelayMs;
        if (failures > 1) {
            int shift = Math.min(failures - 1, 4);
            delay = Math.min(reconnectDelayMs * (1L << shift), 10000L);
        }
        if (connectedForMs > 30000L) {
            delay = reconnectDelayMs; // 稳定过一段时间才断的，不必长退避
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void connectSocket(HostHandshake handshake) throws HostApiException {
        Socket candidate = new Socket();
        try {
            candidate.connect(new InetSocketAddress(handshake.host(), handshake.port()),
                    (int) connectTimeoutMs);
            candidate.setTcpNoDelay(true);
            candidate.setKeepAlive(true);
            // 读超时：避免对端静默断开后读线程永久阻塞
            candidate.setSoTimeout((int) Math.max(30000L, requestTimeoutMs * 2));
        } catch (IOException error) {
            closeQuietly(candidate);
            throw HostApiException.notConnected("连接 " + handshake.endpoint() + " 失败：" + error.getMessage());
        }
        BufferedWriter out;
        try {
            out = new BufferedWriter(new OutputStreamWriter(
                    candidate.getOutputStream(), StandardCharsets.UTF_8));
        } catch (IOException error) {
            closeQuietly(candidate);
            throw HostApiException.notConnected("取连接输出流失败：" + error.getMessage());
        }
        synchronized (writeLock) {
            socket = candidate;
            writer = out;
        }
        synchronized (stateLock) {
            connectionEpoch++;
        }
    }

    private void closeSocket() {
        Socket current;
        synchronized (writeLock) {
            current = socket;
            socket = null;
            writer = null;
        }
        closeQuietly(current);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 关闭失败没有补救动作
            }
        }
    }

    private void maybeFetchHello() {
        if (!autoHello) {
            return;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Map<String, Object> hello = hello();
                    lastHello = hello;
                    lastHelloError = null;
                } catch (HostApiException error) {
                    lastHelloError = error.describe();
                }
            }
        }, "dsh-hostapi-hello");
        thread.setDaemon(true);
        thread.start();
    }

    // ---------------- 读写帧 ----------------

    private void readLoop() {
        Socket current = socket;
        if (current == null) {
            markConnectionLost("socket 不存在");
            return;
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(current.getInputStream(), StandardCharsets.UTF_8));
            while (running && !closed) {
                String line = reader.readLine();
                if (line == null) {
                    markConnectionLost("对端关闭连接");
                    return;
                }
                if (line.isEmpty()) {
                    continue;
                }
                if (line.length() > MAX_LINE_BYTES) {
                    markConnectionLost("单行超过 1 MiB");
                    return;
                }
                handleLine(line);
            }
        } catch (IOException error) {
            markConnectionLost(error.getMessage() == null ? "IO 错误" : error.getMessage());
        } finally {
            try {
                if (reader != null) {
                    reader.close();
                }
            } catch (IOException ignored) {
                // 连接已断，关闭失败无影响
            }
        }
    }

    /**
     * 连接失效：推进 epoch、拒绝所有挂起请求。
     *
     * <p>epoch 的作用是堵住"读到 EOF 之后、重连之前的窗口里新加的请求"：
     * 请求在 write 之后发现 epoch 变了就立刻按 DISCONNECTED 失败，不会等到超时。</p>
     */
    private void markConnectionLost(String reason) {
        if (reason != null && !reason.isEmpty()) {
            lastDisconnectReason = reason;
        }
        synchronized (stateLock) {
            connectionEpoch++;
        }
        rejectPending(HostApiException.disconnected(lastDisconnectReason));
    }

    private void handleLine(String line) {
        Object parsed;
        try {
            parsed = Json.parse(line);
        } catch (JsonException error) {
            return; // 坏帧丢弃，传输继续（与 SDK 通道一致）
        }
        Map<String, Object> frame = Json.asObject(parsed);
        if (frame == null) {
            return;
        }
        Object idValue = frame.get("id");
        String method = Json.str(frame.get("method"), null);
        if (idValue != null && method != null && frame.get("result") == null && frame.get("error") == null) {
            respondMethodNotFound(idValue, method);
            return;
        }
        if (idValue == null) {
            return; // host/1 没有通知；忽略
        }
        String id = String.valueOf(idValue);
        Pending waiter = pending.remove(id);
        if (waiter == null) {
            return;
        }
        Object error = frame.get("error");
        if (error instanceof Map) {
            Map<String, Object> errorMap = Json.asObject(error);
            int code = (int) Json.lng(errorMap == null ? null : errorMap.get("code"), Integer.MIN_VALUE);
            String message = Json.str(errorMap == null ? null : errorMap.get("message"), "Host 调用失败");
            Object data = errorMap == null ? null : errorMap.get("data");
            waiter.future.completeExceptionally(HostApiException.wire(code, message, data));
            return;
        }
        Object result = frame.get("result");
        Map<String, Object> resultMap = Json.asObject(result);
        if (resultMap == null) {
            waiter.future.completeExceptionally(
                    HostApiException.invalidResponse(waiter.method + " 的 result 不是对象"));
            return;
        }
        waiter.future.complete(resultMap);
    }

    /** host/1 不定义服务端请求；真收到就按 JSON-RPC 回 method not found，避免对端挂住。 */
    private void respondMethodNotFound(Object id, String method) {
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("error", Json.obj("code", Long.valueOf(HostApiException.METHOD_NOT_FOUND),
                "message", "client does not implement " + method));
        writeFrame(frame);
    }

    private void writeFrame(Map<String, Object> frame) {
        synchronized (writeLock) {
            BufferedWriter out = writer;
            if (out == null) {
                throw new IllegalStateException("Host 通道未连接");
            }
            try {
                out.write(Json.write(frame));
                out.write('\n');
                out.flush();
            } catch (IOException error) {
                closeSocket();
                throw new IllegalStateException("Host 通道写入失败");
            }
        }
    }

    // ---------------- 调用 ----------------

    /**
     * 发一个 {@code host/*} 请求并等结果。
     *
     * @param params 业务参数（不含 auth；本方法补 {@code auth.token}）
     * @return 服务端 result 对象
     * @throws HostApiException 服务端错误码映射 / 超时 / 未连接
     */
    public Map<String, Object> call(String method, Map<String, Object> params) throws HostApiException {
        if (closed) {
            throw HostApiException.closed();
        }
        if (method == null || method.isEmpty()) {
            throw HostApiException.local(HostApiException.CODE_INVALID_RESPONSE, "method 不能为空");
        }
        awaitReadyFor(requestTimeoutMs);
        HostHandshake handshake = currentHandshake;
        if (handshake == null) {
            throw HostApiException.notConnected("握手尚未加载");
        }
        long epoch = connectionEpoch;
        final String id = "h" + idCounter.incrementAndGet();
        final Pending waiter = new Pending(method);
        pending.put(id, waiter);
        ScheduledFuture<?> timeout = timer.schedule(new Runnable() {
            @Override
            public void run() {
                if (pending.remove(id, waiter)) {
                    waiter.future.completeExceptionally(HostApiException.timeout(waiter.method, requestTimeoutMs));
                }
            }
        }, requestTimeoutMs, TimeUnit.MILLISECONDS);
        try {
            writeRequest(id, method, params, handshake);
            if (connectionEpoch != epoch) {
                // 写帧时连接刚好断掉：立刻失败，别等超时
                throw HostApiException.disconnected("连接在请求发出时断开");
            }
            return waiter.future.get(requestTimeoutMs + 5000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            waiter.future.completeExceptionally(HostApiException.timeout(method, requestTimeoutMs));
            throw HostApiException.timeout(method, requestTimeoutMs);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw HostApiException.disconnected("调用被中断");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof HostApiException) {
                throw (HostApiException) cause;
            }
            throw HostApiException.invalidResponse(String.valueOf(cause));
        } finally {
            timeout.cancel(false);
            pending.remove(id, waiter);
        }
    }

    private void writeRequest(String id, String method, Map<String, Object> params, HostHandshake handshake) {
        Map<String, Object> sent = new LinkedHashMap<String, Object>();
        if (params != null) {
            sent.putAll(params);
        }
        // auth 只进请求，不进日志/异常；服务端校验后剥掉。
        sent.put("auth", Json.obj("token", handshake.token()));
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("method", method);
        frame.put("params", sent);
        writeFrame(frame);
    }

    private void awaitReadyFor(long timeoutMs) throws HostApiException {
        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
        synchronized (stateLock) {
            while (true) {
                if (closed) {
                    throw HostApiException.closed();
                }
                if (state == State.READY) {
                    return;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0L) {
                    throw HostApiException.notConnected("当前状态 " + state.wire()
                            + (detail == null || detail.isEmpty() ? "" : "（" + detail + "）"));
                }
                try {
                    stateLock.wait(Math.min(remaining, 200L));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw HostApiException.disconnected("等待连接被中断");
                }
            }
        }
    }

    private void rejectPending(HostApiException error) {
        for (Map.Entry<String, Pending> entry : pending.entrySet()) {
            Pending waiter = entry.getValue();
            if (pending.remove(entry.getKey(), waiter)) {
                waiter.future.completeExceptionally(error);
            }
        }
    }

    private void setState(State next, String nextDetail) {
        synchronized (stateLock) {
            state = next;
            detail = nextDetail;
            stateLock.notifyAll();
        }
        for (StateListener listener : listeners) {
            try {
                listener.onStateChanged(next, nextDetail);
            } catch (RuntimeException ignored) {
                // 监听者异常不影响通道
            }
        }
    }

    // ---------------- 类型化调用（host/1 第一期方法） ----------------

    public Map<String, Object> hello() throws HostApiException {
        return call(M_HOST_HELLO, null);
    }

    public Map<String, Object> lifecycleStatus() throws HostApiException {
        return call(M_LIFECYCLE_STATUS, null);
    }

    public Map<String, Object> fsList(String root, String path) throws HostApiException {
        return call(M_FS_LIST, Json.obj("root", root, "path", path));
    }

    public Map<String, Object> fsRead(String root, String path, String encoding, Long maxBytes)
            throws HostApiException {
        Map<String, Object> params = Json.obj("root", root, "path", path);
        if (encoding != null) {
            params.put("encoding", encoding);
        }
        if (maxBytes != null) {
            params.put("maxBytes", maxBytes);
        }
        return call(M_FS_READ, params);
    }

    public Map<String, Object> fsWrite(String root, String path, String content, String encoding,
                                       boolean overwrite) throws HostApiException {
        Map<String, Object> params = Json.obj("root", root, "path", path, "content", content);
        if (encoding != null) {
            params.put("encoding", encoding);
        }
        if (overwrite) {
            params.put("overwrite", Boolean.TRUE);
        }
        return call(M_FS_WRITE, params);
    }

    public Map<String, Object> sessionList(Map<String, Object> params) throws HostApiException {
        return call(M_SESSION_LIST, params);
    }

    public Map<String, Object> sessionSearch(Map<String, Object> params) throws HostApiException {
        return call(M_SESSION_SEARCH, params);
    }

    public Map<String, Object> modelsList(Map<String, Object> params) throws HostApiException {
        return call(M_MODELS_LIST, params);
    }

    public Map<String, Object> diagnosticsSummary() throws HostApiException {
        return call(M_DIAGNOSTICS_SUMMARY, null);
    }

    /** 从 host/hello 结果里取 capabilities（缺省返回空列表）。 */
    public List<Object> capabilitiesOf(Map<String, Object> hello) {
        List<Object> capabilities = hello == null ? null : Json.asArray(hello.get("capabilities"));
        if (capabilities == null) {
            return java.util.Collections.emptyList();
        }
        return capabilities;
    }
}
