package com.aifenduan.dshfull.sdk;

import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.json.Json.JsonException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DSH SDK 通道客户端：newline-delimited JSON-RPC 2.0（dsh-sdk-protocol 0.2.2-rc.1）。
 *
 * <p>纯 Java、不依赖 Android：用 {@code InputStream/OutputStream} 构造，便于用
 * {@code FakeProcessLauncher} 回放真实探针帧做 JVM 单元测试。</p>
 *
 * <p>只暴露协议文档里的方法，不发明新方法：
 * initialize / session/prompt / session/query / session/resume / session/wait /
 * session/working-directory/get|set / shutdown；服务端请求 approval/request 与
 * user-question/ask 由本类按回调自动应答（没有回调时 fail-closed 成取消）。</p>
 *
 * <p>线程模型：一个读线程顺序处理入站帧；请求-应答用 CompletableFuture 关联；
 * 写帧加锁串行。{@link #close()} 只停读线程与流包装，不关闭调用方拥有的进程流。</p>
 */
public final class SdkJsonRpcClient implements Closeable {

    /** 服务端在 initialize 回执里的稳定身份。 */
    public static final String SERVER_NAME = "deepseek-harness-sdk-runtime";

    /** 本机客户端生成 id 的接口；测试注入固定 id 以对齐真实帧。 */
    public interface IdGenerator {
        String nextId();
    }

    /** 通用通知监听：session.event / session.status / session.query.completed / subagent.* 等。 */
    public interface NotificationListener {
        void onNotification(String method, Map<String, Object> params);

        /** 非 JSON 行或形状不对的帧：记录但不打断传输（传输仍可继续）。 */
        default void onProtocolIssue(String message) {
        }
    }

    /** 审批回调：返回 allowed-once / rejected / cancelled 之一；异常由本类兜底成 cancelled。 */
    public interface ApprovalHandler {
        String decide(ApprovalRequest request);
    }

    /** 提问回调：返回 {answers:[{id,selected,custom?}]} 或 {cancelled:true}。 */
    public interface QuestionHandler {
        Map<String, Object> answer(QuestionRequest request);
    }

    /** JSON-RPC 错误应答。 */
    public static final class RpcException extends Exception {
        public final int code;
        public final Object data;

        RpcException(int code, String message, Object data) {
            super(message);
            this.code = code;
            this.data = data;
        }
    }

    /** approval/request 的宿主侧视图。 */
    public static final class ApprovalRequest {
        public final String sessionId;
        public final String toolName;
        public final String callId;
        public final String reason;

        ApprovalRequest(String sessionId, String toolName, String callId, String reason) {
            this.sessionId = sessionId;
            this.toolName = toolName;
            this.callId = callId;
            this.reason = reason;
        }
    }

    /** user-question/ask 的宿主侧视图。 */
    public static final class QuestionRequest {
        public final String requestId;
        public final String sessionId;
        public final List<Map<String, Object>> questions;

        QuestionRequest(String requestId, String sessionId, List<Map<String, Object>> questions) {
            this.requestId = requestId;
            this.sessionId = sessionId;
            this.questions = questions;
        }
    }

    private static final AtomicLong FALLBACK_COUNTER = new AtomicLong();

    private final BufferedReader reader;
    private final BufferedWriter writer;
    private final IdGenerator idGenerator;
    private final ConcurrentMap<String, CompletableFuture<Map<String, Object>>> pending =
            new ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>>();
    private final Object writeLock = new Object();

    private volatile NotificationListener notificationListener;
    private volatile ApprovalHandler approvalHandler;
    private volatile QuestionHandler questionHandler;
    private volatile boolean closed;
    private volatile Thread readerThread;
    private volatile String lastProtocolIssue;

    public SdkJsonRpcClient(InputStream in, OutputStream out) {
        this(in, out, new IdGenerator() {
            @Override
            public String nextId() {
                return "dsh_" + FALLBACK_COUNTER.incrementAndGet();
            }
        });
    }

    public SdkJsonRpcClient(InputStream in, OutputStream out, IdGenerator idGenerator) {
        this.reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        this.idGenerator = idGenerator;
    }

    public void setNotificationListener(NotificationListener listener) {
        this.notificationListener = listener;
    }

    public void setApprovalHandler(ApprovalHandler handler) {
        this.approvalHandler = handler;
    }

    public void setQuestionHandler(QuestionHandler handler) {
        this.questionHandler = handler;
    }

    /** 启动读线程；重复调用无副作用。 */
    public synchronized void start() {
        if (closed || readerThread != null) {
            return;
        }
        readerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "sdk-jsonrpc-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public boolean isClosed() {
        return closed;
    }

    public String lastProtocolIssue() {
        return lastProtocolIssue;
    }

    public int pendingCount() {
        return pending.size();
    }

    // ---------------- 出站请求 ----------------

    /** 自动生成 id 的异步请求。 */
    public CompletableFuture<Map<String, Object>> request(String method, Map<String, Object> params) {
        return requestWithId(idGenerator.nextId(), method, params);
    }

    /** 指定 id 的异步请求（测试对齐真实帧时用）。 */
    public CompletableFuture<Map<String, Object>> requestWithId(String id, String method,
                                                                Map<String, Object> params) {
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<Map<String, Object>>();
        if (closed) {
            future.completeExceptionally(new IOException("SDK 通道已关闭"));
            return future;
        }
        pending.put(id, future);
        try {
            writeFrame(requestFrame(id, method, params));
        } catch (IOException e) {
            pending.remove(id);
            future.completeExceptionally(e);
        }
        return future;
    }

    /** 自动 id 的阻塞请求。 */
    public Map<String, Object> call(String method, Map<String, Object> params, long timeoutMs)
            throws RpcException, IOException, InterruptedException, TimeoutException {
        return callWithId(idGenerator.nextId(), method, params, timeoutMs);
    }

    /** 指定 id 的阻塞请求；超时会移除 pending，不留下悬挂的 future。 */
    public Map<String, Object> callWithId(String id, String method, Map<String, Object> params,
                                          long timeoutMs)
            throws RpcException, IOException, InterruptedException, TimeoutException {
        CompletableFuture<Map<String, Object>> future = requestWithId(id, method, params);
        try {
            return await(future, timeoutMs);
        } finally {
            pending.remove(id);
        }
    }

    /** 无参通知（本客户端目前只用于 shutdown 之外的自定义通知场景，保留给 Host 扩展）。 */
    public void notify(String method, Map<String, Object> params) throws IOException {
        Map<String, Object> frame = Json.obj("jsonrpc", "2.0", "method", method);
        if (params != null) {
            frame.put("params", params);
        }
        writeFrame(frame);
    }

    /** 发送 shutdown 并关闭通道：先尽量等回执，再停读线程。 */
    public void shutdownAndClose(long timeoutMs) {
        if (!closed) {
            try {
                call("shutdown", Json.emptyObject(), timeoutMs);
            } catch (Exception ignored) {
                // 回执拿不到也要关，进程销毁由 RuntimeManager 负责
            }
        }
        close();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        Thread thread = readerThread;
        if (thread != null) {
            thread.interrupt();
        }
        for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : pending.entrySet()) {
            entry.getValue().completeExceptionally(new IOException("SDK 通道被关闭"));
        }
        pending.clear();
    }

    // ---------------- 入站处理 ----------------

    private void readLoop() {
        try {
            String line;
            while (!closed && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                Object parsed;
                try {
                    parsed = Json.parse(trimmed);
                } catch (JsonException e) {
                    // stdout 只应该有协议帧；非协议行记录后跳过，传输继续（探针已验证服务端也容忍）
                    lastProtocolIssue = "忽略非 JSON 行：" + e.getMessage();
                    NotificationListener listener = notificationListener;
                    if (listener != null) {
                        listener.onProtocolIssue(lastProtocolIssue);
                    }
                    continue;
                }
                Map<String, Object> frame = Json.asObject(parsed);
                if (frame == null) {
                    lastProtocolIssue = "忽略非对象帧";
                    continue;
                }
                dispatch(frame);
            }
        } catch (IOException e) {
            if (!closed) {
                lastProtocolIssue = "读通道失败：" + e.getMessage();
                NotificationListener listener = notificationListener;
                if (listener != null) {
                    listener.onProtocolIssue(lastProtocolIssue);
                }
            }
        } catch (RuntimeException e) {
            lastProtocolIssue = "读循环异常：" + e;
        } finally {
            if (!closed) {
                closed = true;
            }
            for (Map.Entry<String, CompletableFuture<Map<String, Object>>> entry : pending.entrySet()) {
                entry.getValue().completeExceptionally(new IOException("SDK 传输结束"));
            }
            pending.clear();
        }
    }

    private void dispatch(Map<String, Object> frame) {
        Object idObj = frame.get("id");
        String method = Json.str(frame.get("method"), null);
        boolean hasId = idObj != null;
        if (hasId && method != null) {
            handleServerRequest(String.valueOf(idObj), method, Json.asObject(frame.get("params")));
            return;
        }
        if (hasId) {
            handleResponse(String.valueOf(idObj), frame);
            return;
        }
        if (method != null) {
            NotificationListener listener = notificationListener;
            if (listener != null) {
                listener.onNotification(method, Json.asObject(frame.get("params")));
            }
        }
    }

    private void handleResponse(String id, Map<String, Object> frame) {
        CompletableFuture<Map<String, Object>> future = pending.remove(id);
        if (future == null) {
            // 迟到/未知 id 的应答：丢弃，不放大成错误
            return;
        }
        Map<String, Object> error = Json.asObject(frame.get("error"));
        if (error != null) {
            int code = (int) Json.lng(error.get("code"), -32603);
            String message = Json.str(error.get("message"), "JSON-RPC 错误");
            future.completeExceptionally(new RpcException(code, message, error.get("data")));
            return;
        }
        Object result = frame.get("result");
        Map<String, Object> resultMap = Json.asObject(result);
        if (resultMap == null) {
            resultMap = new LinkedHashMap<String, Object>();
            resultMap.put("value", result);
        }
        future.complete(resultMap);
    }

    private void handleServerRequest(String id, String method, Map<String, Object> params) {
        Map<String, Object> safeParams = params == null ? Json.emptyObject() : params;
        try {
            if ("approval/request".equals(method)) {
                ApprovalRequest request = new ApprovalRequest(
                        Json.str(safeParams.get("sessionId"), ""),
                        Json.str(safeParams.get("toolName"), ""),
                        Json.str(safeParams.get("callId"), null),
                        Json.str(safeParams.get("reason"), null));
                String outcome = "cancelled";
                ApprovalHandler handler = approvalHandler;
                if (handler != null) {
                    try {
                        outcome = handler.decide(request);
                    } catch (RuntimeException e) {
                        outcome = "cancelled";
                    }
                }
                if (!"allowed-once".equals(outcome) && !"rejected".equals(outcome)
                        && !"cancelled".equals(outcome)) {
                    outcome = "cancelled";
                }
                writeFrame(responseFrame(id, Json.obj("outcome", outcome)));
                return;
            }
            if ("user-question/ask".equals(method)) {
                QuestionRequest request = new QuestionRequest(
                        Json.str(safeParams.get("requestId"), ""),
                        Json.str(safeParams.get("sessionId"), ""),
                        parseQuestions(safeParams.get("questions")));
                Map<String, Object> result;
                QuestionHandler handler = questionHandler;
                if (handler == null) {
                    result = Json.obj("cancelled", Boolean.TRUE);
                } else {
                    try {
                        result = handler.answer(request);
                    } catch (RuntimeException e) {
                        result = Json.obj("cancelled", Boolean.TRUE);
                    }
                    if (result == null) {
                        result = Json.obj("cancelled", Boolean.TRUE);
                    }
                }
                writeFrame(responseFrame(id, result));
                return;
            }
            writeFrame(errorFrame(id, -32601, "未支持的宿主侧请求：" + method));
        } catch (IOException e) {
            lastProtocolIssue = "应答 " + method + " 失败：" + e.getMessage();
        }
    }

    private static List<Map<String, Object>> parseQuestions(Object raw) {
        List<Map<String, Object>> questions = new ArrayList<Map<String, Object>>();
        List<Object> list = Json.asArray(raw);
        if (list == null) {
            return questions;
        }
        for (Object item : list) {
            Map<String, Object> question = Json.asObject(item);
            if (question != null) {
                questions.add(question);
            }
        }
        return questions;
    }

    // ---------------- 帧构造与写入 ----------------

    private static Map<String, Object> requestFrame(String id, String method, Map<String, Object> params) {
        Map<String, Object> frame = Json.obj("jsonrpc", "2.0", "id", id, "method", method);
        frame.put("params", params == null ? Json.emptyObject() : params);
        return frame;
    }

    private static Map<String, Object> responseFrame(String id, Map<String, Object> result) {
        return Json.obj("jsonrpc", "2.0", "id", id, "result", result);
    }

    private static Map<String, Object> errorFrame(String id, int code, String message) {
        return Json.obj("jsonrpc", "2.0", "id", id, "error", Json.obj("code", code, "message", message));
    }

    private void writeFrame(Map<String, Object> frame) throws IOException {
        synchronized (writeLock) {
            if (closed) {
                throw new IOException("SDK 通道已关闭");
            }
            writer.write(Json.write(frame));
            writer.write("\n");
            writer.flush();
        }
    }

    private static Map<String, Object> await(CompletableFuture<Map<String, Object>> future, long timeoutMs)
            throws RpcException, InterruptedException, TimeoutException {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RpcException) {
                throw (RpcException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            RpcException wrapped = new RpcException(-32603,
                    cause == null ? "请求失败" : String.valueOf(cause.getMessage()), null);
            throw wrapped;
        }
    }
}
