package com.aifenduan.dshfull.sdk;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * 用 dsh-full-probe 的真实帧（新行分隔 JSON-RPC）回放验证 SDK 客户端。
 *
 * <p>覆盖任务要求的五类：initialize 回执、assistant/message、turn/end、approval/request、
 * user-question/ask；外加错误应答、非 JSON 行容忍、shutdown、无回调时 fail-closed。</p>
 */
public final class SdkJsonRpcClientTest {

    private SdkJsonRpcClientTest() {
    }

    public static void run() throws Exception {
        System.out.println("== SdkJsonRpcClient fixture 回放 ==");
        testInitialize();
        testChatAssistantAndTurnEnd();
        testApproval();
        testQuestion();
        testErrorResponses();
        testMalformedLineTolerated();
        testShutdown();
        testFailClosedWithoutHandlers();
    }

    // ---------------- initialize ----------------

    private static void testInitialize() throws Exception {
        TestSupport.check(true, "initialize：用真实请求参数发出，回执解析出 serverInfo");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        Map<String, Object> expectedRequest = TestSupport.loadFrames("initialize", "out").get(0);
        Map<String, Object> params = Json.asObject(expectedRequest.get("params"));
        String id = Json.str(expectedRequest.get("id"), "probe_9");

        CompletableFuture<Map<String, Object>> future =
                harness.client.requestWithId(id, "initialize", params);
        harness.feedAll(TestSupport.loadLines("initialize", "in"));
        Map<String, Object> result = future.get(3, TimeUnit.SECONDS);

        Map<String, Object> serverInfo = Json.asObject(result.get("serverInfo"));
        TestSupport.check(serverInfo != null, "initialize：回执里有 serverInfo");
        TestSupport.eq(SdkJsonRpcClient.SERVER_NAME,
                serverInfo == null ? null : serverInfo.get("name"),
                "initialize：身份是 deepseek-harness-sdk-runtime");
        TestSupport.eq(Json.write(expectedRequest), harness.firstWrittenFrame(),
                "initialize：发出的请求帧与真实帧一致");

        harness.client.close();
    }

    // ---------------- chat ----------------

    private static void testChatAssistantAndTurnEnd() throws Exception {
        System.out.println("-- chat：user/message、assistant/message、turn/end、session.status --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        List<SdkEvents.Event> events = new CopyOnWriteArrayList<SdkEvents.Event>();
        List<SdkEvents.Status> statuses = new CopyOnWriteArrayList<SdkEvents.Status>();
        harness.client.setNotificationListener(new SdkJsonRpcClient.NotificationListener() {
            @Override
            public void onNotification(String method, Map<String, Object> params) {
                SdkEvents.Event event = SdkEvents.parseSessionEvent(method, params);
                if (event != null) {
                    events.add(event);
                }
                SdkEvents.Status status = SdkEvents.parseStatus(method, params);
                if (status != null) {
                    statuses.add(status);
                }
            }
        });

        Map<String, Object> expectedRequest = TestSupport.loadFrames("chat", "out").get(0);
        String id = Json.str(expectedRequest.get("id"), "probe_14");
        CompletableFuture<Map<String, Object>> future = harness.client.requestWithId(
                id, "session/query", Json.asObject(expectedRequest.get("params")));
        harness.feedAll(TestSupport.loadLines("chat", "in"));
        Map<String, Object> receipt = future.get(3, TimeUnit.SECONDS);

        TestSupport.eq("prompt", receipt.get("kind"), "chat：查询回执是 prompt");
        // 回执先到，事件在管道里还会继续到达：等它们处理完再断言
        waitUntil(new Condition() {
            @Override
            public boolean ok() {
                boolean assistant = false;
                boolean turnEnd = false;
                for (SdkEvents.Event event : events) {
                    if (event.assistantText != null) {
                        assistant = true;
                    }
                    if ("turn/end".equals(event.type)) {
                        turnEnd = true;
                    }
                }
                return assistant && turnEnd && statuses.size() >= 2;
            }
        }, 3000);
        TestSupport.check(receipt.get("messageId") instanceof String,
                "chat：回执带 messageId（只代表入队，不代表模型已回）");
        TestSupport.eq(Json.write(expectedRequest), harness.firstWrittenFrame(),
                "chat：发出的 session/query 与真实帧一致");

        String assistantText = null;
        String turnEndReason = null;
        boolean sawUserMessage = false;
        for (SdkEvents.Event event : events) {
            if (event.assistantText != null) {
                assistantText = event.assistantText;
            }
            if ("turn/end".equals(event.type)) {
                turnEndReason = event.turnEndReason;
            }
            if ("user/message".equals(event.type)) {
                sawUserMessage = true;
            }
        }
        TestSupport.eq("OK", assistantText, "chat：assistant/message 解析出文本 OK");
        TestSupport.eq("completed", turnEndReason, "chat：turn/end 原因 completed");
        TestSupport.check(sawUserMessage, "chat：收到 user/message 事件");
        TestSupport.check(statuses.size() >= 2, "chat：收到 session.status（running + idle）");
        if (statuses.size() >= 1) {
            TestSupport.check(statuses.get(0).running, "chat：第一个状态是 running");
        }
        if (statuses.size() >= 2) {
            TestSupport.check(!statuses.get(statuses.size() - 1).running,
                    "chat：最后一个状态是 idle");
        }

        harness.client.close();
    }

    // ---------------- approval ----------------

    private static void testApproval() throws Exception {
        System.out.println("-- approval：approval/request 回调 + 回执与真实帧一致 --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        final List<SdkJsonRpcClient.ApprovalRequest> seen =
                new CopyOnWriteArrayList<SdkJsonRpcClient.ApprovalRequest>();
        harness.client.setApprovalHandler(new SdkJsonRpcClient.ApprovalHandler() {
            @Override
            public String decide(SdkJsonRpcClient.ApprovalRequest request) {
                seen.add(request);
                return "allowed-once";
            }
        });
        harness.feedAll(TestSupport.loadLines("approval", "in"));
        Thread.sleep(300);

        TestSupport.check(seen.size() == 1, "approval：回调收到一次审批请求");
        if (!seen.isEmpty()) {
            TestSupport.eq("bash", seen.get(0).toolName, "approval：工具名 bash");
            TestSupport.check(seen.get(0).reason != null && !seen.get(0).reason.isEmpty(),
                    "approval：带可展示的原因");
        }
        Map<String, Object> expected = TestSupport.loadFrames("approval", "out").get(0);
        Map<String, Object> written = findWrittenFrame(captured, "result");
        TestSupport.check(written != null, "approval：客户端写出了应答帧");
        if (written != null) {
            TestSupport.eq(Json.write(expected.get("id")), Json.write(written.get("id")),
                    "approval：应答 id 对齐真实帧（request id）");
            TestSupport.eq(Json.write(expected.get("result")), Json.write(written.get("result")),
                    "approval：应答 outcome 与真实帧一致（allowed-once）");
        }
        harness.client.close();
    }

    // ---------------- question ----------------

    private static void testQuestion() throws Exception {
        System.out.println("-- question：user-question/ask 回调 + 应答与真实帧一致 --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        final List<SdkJsonRpcClient.QuestionRequest> seen =
                new CopyOnWriteArrayList<SdkJsonRpcClient.QuestionRequest>();
        harness.client.setQuestionHandler(new SdkJsonRpcClient.QuestionHandler() {
            @Override
            public Map<String, Object> answer(SdkJsonRpcClient.QuestionRequest request) {
                seen.add(request);
                String questionId = request.questions.isEmpty()
                        ? "probe_choice" : String.valueOf(request.questions.get(0).get("id"));
                return Json.obj("answers", Json.arr(
                        Json.obj("id", questionId, "selected", Json.arr("继续"))));
            }
        });
        harness.feedAll(TestSupport.loadLines("question", "in"));
        Thread.sleep(300);

        TestSupport.check(seen.size() == 1, "question：回调收到一次提问");
        if (!seen.isEmpty()) {
            TestSupport.eq("probe_choice", String.valueOf(seen.get(0).questions.get(0).get("id")),
                    "question：题目 id 是 probe_choice");
        }
        Map<String, Object> expected = TestSupport.loadFrames("question", "out").get(0);
        Map<String, Object> written = findWrittenFrame(captured, "result");
        TestSupport.check(written != null, "question：客户端写出了应答帧");
        if (written != null) {
            TestSupport.eq(Json.write(expected.get("result")), Json.write(written.get("result")),
                    "question：answers 与真实帧一致");
        }
        harness.client.close();
    }

    // ---------------- errors ----------------

    private static void testErrorResponses() throws Exception {
        System.out.println("-- errors：真实错误路径都映射成 RpcException --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        List<Map<String, Object>> requests = TestSupport.loadFrames("errors", "out");
        List<CompletableFuture<Map<String, Object>>> futures =
                new ArrayList<CompletableFuture<Map<String, Object>>>();
        for (Map<String, Object> request : requests) {
            futures.add(harness.client.requestWithId(
                    Json.str(request.get("id"), ""),
                    Json.str(request.get("method"), ""),
                    Json.asObject(request.get("params"))));
        }
        harness.feedAll(TestSupport.loadLines("errors", "in"));
        int rejected = 0;
        int withMessage = 0;
        for (CompletableFuture<Map<String, Object>> future : futures) {
            try {
                future.get(3, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof SdkJsonRpcClient.RpcException) {
                    rejected++;
                    if (e.getCause().getMessage() != null && !e.getCause().getMessage().isEmpty()) {
                        withMessage++;
                    }
                }
            }
        }
        TestSupport.eq(requests.size(), rejected, "errors：每个错误应答都 reject 了对应请求");
        TestSupport.eq(requests.size(), withMessage, "errors：错误都带可展示的 message");
        harness.client.close();
    }

    private static void testMalformedLineTolerated() throws Exception {
        System.out.println("-- framing：非 JSON 行被跳过，传输继续 --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        final List<String> issues = new CopyOnWriteArrayList<String>();
        harness.client.setNotificationListener(new SdkJsonRpcClient.NotificationListener() {
            @Override
            public void onNotification(String method, Map<String, Object> params) {
            }

            @Override
            public void onProtocolIssue(String message) {
                issues.add(message);
            }
        });
        CompletableFuture<Map<String, Object>> future = harness.client.requestWithId(
                "probe_9", "initialize", Json.emptyObject());
        harness.feed("this line is not json\n");
        harness.feed("{\"jsonrpc\":\"2.0\",\"id\":\"probe_9\",\"result\":{\"serverInfo\":{\"name\":"
                + "\"deepseek-harness-sdk-runtime\",\"version\":\"0.0.1\"}}}\n");
        Map<String, Object> result = future.get(3, TimeUnit.SECONDS);
        TestSupport.check(result.get("serverInfo") != null, "framing：坏行之后仍能完成请求");
        TestSupport.check(!issues.isEmpty(), "framing：坏行被记录到 protocolIssue");
        harness.client.close();
    }

    // ---------------- shutdown ----------------

    private static void testShutdown() throws Exception {
        System.out.println("-- shutdown：真实 shutdown 请求/回执 --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        Map<String, Object> expectedRequest = TestSupport.loadFrames("shutdown", "out").get(0);
        CompletableFuture<Map<String, Object>> future = harness.client.requestWithId(
                Json.str(expectedRequest.get("id"), "probe_20"),
                Json.str(expectedRequest.get("method"), "shutdown"),
                Json.asObject(expectedRequest.get("params")));
        harness.feedAll(TestSupport.loadLines("shutdown", "in"));
        Map<String, Object> result = future.get(3, TimeUnit.SECONDS);
        TestSupport.check(result != null && result.isEmpty(), "shutdown：回执是空对象");
        TestSupport.eq(Json.write(expectedRequest), harness.firstWrittenFrame(),
                "shutdown：请求帧与真实帧一致");
        harness.client.shutdownAndClose(200L);
        TestSupport.check(harness.client.isClosed(), "shutdown：关闭后 isClosed");
    }

    // ---------------- fail-closed ----------------

    private static void testFailClosedWithoutHandlers() throws Exception {
        System.out.println("-- fail-closed：没有回调时审批=取消、提问=取消 --");
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Harness harness = new Harness(captured, null);
        harness.feedAll(TestSupport.loadLines("approval", "in"));
        harness.feedAll(TestSupport.loadLines("question", "in"));
        Thread.sleep(300);
        String text = captured.toString("UTF-8");
        List<Map<String, Object>> frames = parseAll(text);
        boolean sawApprovalCancel = false;
        boolean sawQuestionCancel = false;
        for (Map<String, Object> frame : frames) {
            Map<String, Object> result = Json.asObject(frame.get("result"));
            if (result == null) {
                continue;
            }
            if ("cancelled".equals(result.get("outcome"))) {
                sawApprovalCancel = true;
            }
            if (Boolean.TRUE.equals(result.get("cancelled"))) {
                sawQuestionCancel = true;
            }
        }
        TestSupport.check(sawApprovalCancel, "fail-closed：审批没回调时回 cancelled");
        TestSupport.check(sawQuestionCancel, "fail-closed：提问没回调时回 cancelled:true");
        harness.client.close();
    }

    // ---------------- 工具 ----------------

    /** 简单轮询条件（避免为了测试引入 JUnit/awaitility）。 */
    interface Condition {
        boolean ok();
    }

    static void waitUntil(Condition condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.ok()) {
                return;
            }
            Thread.sleep(20);
        }
    }

    private static Map<String, Object> findWrittenFrame(ByteArrayOutputStream captured, String key) {
        for (Map<String, Object> frame : parseAll(captured.toString(java.nio.charset.StandardCharsets.UTF_8))) {
            if (frame.containsKey(key)) {
                return frame;
            }
        }
        return null;
    }

    static List<Map<String, Object>> parseAll(String text) {
        List<Map<String, Object>> frames = new ArrayList<Map<String, Object>>();
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                Map<String, Object> frame = Json.asObject(Json.parse(trimmed));
                if (frame != null) {
                    frames.add(frame);
                }
            } catch (Json.JsonException ignored) {
                // 测试里只关心可解析帧
            }
        }
        return frames;
    }

    /** 客户端 + 管道：write 端由测试喂入，captured 收集客户端输出。 */
    static final class Harness {
        final SdkJsonRpcClient client;
        private final PipedOutputStream feeder;
        private final ByteArrayOutputStream captured;

        Harness(ByteArrayOutputStream captured, SdkJsonRpcClient.IdGenerator ids) throws Exception {
            this.captured = captured;
            PipedInputStream in = new PipedInputStream(64 * 1024);
            this.feeder = new PipedOutputStream(in);
            OutputStream out = captured;
            this.client = ids == null
                    ? new SdkJsonRpcClient(in, out)
                    : new SdkJsonRpcClient(in, out, ids);
            this.client.start();
        }

        void feed(String line) throws Exception {
            feeder.write(line.getBytes(StandardCharsets.UTF_8));
            feeder.flush();
        }

        void feedAll(List<String> lines) throws Exception {
            for (String line : lines) {
                feed(line + "\n");
            }
        }

        String firstWrittenFrame() {
            List<Map<String, Object>> frames = parseAll(captured.toString(StandardCharsets.UTF_8));
            return frames.isEmpty() ? "<空>" : Json.write(frames.get(0));
        }
    }
}
