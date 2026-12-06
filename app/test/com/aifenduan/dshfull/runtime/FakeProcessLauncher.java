package com.aifenduan.dshfull.runtime;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 测试用的假运行时进程：不启动任何真实二进制，用 dsh-full-probe 的真实帧当服务端。
 *
 * <p>它按请求方法回放：
 * <ul>
 *   <li>initialize → fixtures/initialize/in.jsonl（回执 id 改成请求的 id）</li>
 *   <li>session/query → fixtures/chat/in.jsonl（收据 id 改成请求的 id）</li>
 *   <li>shutdown → 空回执</li>
 *   <li>其它 → JSON-RPC -32601</li>
 * </ul>
 * {@code failInitialize=true} 时 initialize 回真实错误码，用来验证 RuntimeManager 的 error 状态。</p>
 */
public final class FakeProcessLauncher implements ProcessLauncher {

    private final boolean failInitialize;

    public FakeProcessLauncher(boolean failInitialize) {
        this.failInitialize = failInitialize;
    }

    @Override
    public LaunchedProcess launch(List<String> command, Map<String, String> environment)
            throws IOException {
        final PipedInputStream clientStdout = new PipedInputStream(256 * 1024);
        final PipedOutputStream serverStdout = new PipedOutputStream(clientStdout);
        final PipedOutputStream clientStdin = new PipedOutputStream();
        final PipedInputStream serverStdin = new PipedInputStream(clientStdin, 64 * 1024);

        final FakeLaunchedProcess process = new FakeLaunchedProcess(clientStdout, clientStdin);
        Thread server = new Thread(new Runnable() {
            @Override
            public void run() {
                serve(serverStdin, serverStdout, process);
            }
        }, "fake-runtime-server");
        server.setDaemon(true);
        server.start();
        return process;
    }

    private void serve(InputStream serverStdin, OutputStream serverStdout, FakeLaunchedProcess process) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(serverStdin, StandardCharsets.UTF_8));
        Writer writer = new OutputStreamWriter(serverStdout, StandardCharsets.UTF_8);
        try {
            String line;
            while (!process.destroyed && (line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                Map<String, Object> frame;
                try {
                    frame = Json.asObject(Json.parse(trimmed));
                } catch (Json.JsonException e) {
                    continue;
                }
                if (frame == null) {
                    continue;
                }
                String method = Json.str(frame.get("method"), "");
                String id = Json.str(frame.get("id"), "");
                if ("initialize".equals(method)) {
                    if (failInitialize) {
                        write(writer, Json.write(Json.obj("jsonrpc", "2.0", "id", id,
                                "error", Json.obj("code", -32603,
                                        "message", "no adapter registered for provider \"fake\""))));
                    } else {
                        replay(writer, "initialize", id);
                    }
                } else if ("session/query".equals(method) || "session/prompt".equals(method)) {
                    replay(writer, "chat", id);
                } else if ("shutdown".equals(method)) {
                    write(writer, Json.write(Json.obj("jsonrpc", "2.0", "id", id,
                            "result", Json.emptyObject())));
                } else {
                    write(writer, Json.write(Json.obj("jsonrpc", "2.0", "id", id,
                            "error", Json.obj("code", -32601,
                                    "message", "unknown method: " + method))));
                }
            }
        } catch (IOException ignored) {
            // 进程被销毁、管道关闭属于正常结束
        }
    }

    private static void replay(Writer writer, String scenario, String requestId) throws IOException {
        List<String> lines = TestSupport.loadLines(scenario, "in");
        for (String line : lines) {
            Map<String, Object> frame;
            try {
                frame = Json.asObject(Json.parse(line));
            } catch (Json.JsonException e) {
                continue;
            }
            if (frame == null) {
                continue;
            }
            if (frame.containsKey("id")) {
                frame.put("id", requestId);
            }
            write(writer, Json.write(frame));
        }
    }

    private static void write(Writer writer, String text) throws IOException {
        writer.write(text);
        writer.write("\n");
        writer.flush();
    }

    private static final class FakeLaunchedProcess implements LaunchedProcess {
        private final InputStream stdout;
        private final OutputStream stdin;
        private volatile boolean destroyed;

        FakeLaunchedProcess(InputStream stdout, OutputStream stdin) {
            this.stdout = stdout;
            this.stdin = stdin;
        }

        @Override
        public InputStream stdout() {
            return stdout;
        }

        @Override
        public OutputStream stdin() {
            return stdin;
        }

        @Override
        public InputStream stderr() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public boolean isAlive() {
            return !destroyed;
        }

        @Override
        public void destroy() {
            destroyed = true;
            try {
                stdin.close();
            } catch (IOException ignored) {
            }
            try {
                stdout.close();
            } catch (IOException ignored) {
            }
        }
    }
}
