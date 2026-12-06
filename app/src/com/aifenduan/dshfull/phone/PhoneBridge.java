package com.aifenduan.dshfull.phone;

import android.content.Context;
import android.content.Intent;

import com.aifenduan.dshfull.json.Json;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 手机操控的本机通道：只监听 127.0.0.1 的随机端口，用随机 token 认证，
 * 把 phone/* 方法交给 {@link DshPhoneService} 执行。
 *
 * <p>运行时（Node）里的 local-dsh-full-host 插件读 {@code files/dsh-home/phone-bridge.json}
 * 拿到 host/port/token 后调用。没有 token 的请求一律拒绝；服务没开时返回结构化不可用。</p>
 */
public final class PhoneBridge {

    public static final String HANDSHAKE_NAME = "phone-bridge.json";
    private static final int MAX_FRAME = 64 * 1024;

    private final Context context;
    private volatile ServerSocket server;
    private volatile Thread worker;
    private volatile boolean running;
    private String token;

    public PhoneBridge(Context context) {
        this.context = context.getApplicationContext();
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            token = randomToken();
            ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            server = socket;
            running = true;
            writeHandshake(socket.getLocalPort());
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "phone-bridge");
            worker.setDaemon(true);
            worker.start();
        } catch (IOException error) {
            running = false;
            cleanupHandshake();
        }
    }

    public synchronized void stop() {
        running = false;
        ServerSocket socket = server;
        server = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        cleanupHandshake();
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket socket = server;
            if (socket == null) return;
            try {
                final Socket client = socket.accept();
                Thread handler = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        handle(client);
                    }
                }, "phone-bridge-client");
                handler.setDaemon(true);
                handler.start();
            } catch (IOException error) {
                if (!running) return;
            }
        }
    }

    private void handle(Socket client) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8"));
            OutputStream out = client.getOutputStream();
            String line = reader.readLine();
            if (line == null || line.length() > MAX_FRAME) {
                return;
            }
            Map<String, Object> response;
            try {
                Map<String, Object> frame = Json.asObject(Json.parse(line));
                response = dispatch(frame);
            } catch (Throwable error) {
                response = error(null, -32700, "请求解析失败：" + error.getMessage(), "bad_request");
            }
            out.write((Json.write(response) + "\n").getBytes("UTF-8"));
            out.flush();
        } catch (IOException ignored) {
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    private Map<String, Object> dispatch(Map<String, Object> frame) {
        Object id = frame == null ? null : frame.get("id");
        if (frame == null) {
            return error(id, -32600, "空请求", "bad_request");
        }
        Object paramsRaw = frame.get("params");
        Map<String, Object> params = paramsRaw instanceof Map ? Json.asObject(paramsRaw) : new LinkedHashMap<String, Object>();
        if (!authenticated(params)) {
            return error(id, -32001, "认证失败", "unauthenticated");
        }
        String method = Json.str(frame.get("method"), "");
        DshPhoneService service = DshPhoneService.get();
        if (service == null) {
            return error(id, -32106, "手机操控未开启：请先在设置里启用无障碍服务", "unavailable");
        }
        try {
            switch (method) {
                case "phone/capabilities": {
                    Map<String, Object> result = Json.obj(
                            "ready", DshPhoneService.ready(),
                            "actions", Json.arr("screen", "tapText", "tap", "swipe", "input", "key", "open"),
                            "note", "只读当前界面文字与可点元素；不截图、不读通知、不碰密码框");
                    return ok(id, result);
                }
                case "phone/screen": {
                    int limit = (int) Math.max(1, Math.min(300, Json.lng(params.get("limit"), 120)));
                    List<DshPhoneService.Element> elements = service.snapshot(limit);
                    Object[] rows = new Object[elements.size()];
                    for (int i = 0; i < elements.size(); i++) {
                        DshPhoneService.Element element = elements.get(i);
                        rows[i] = Json.obj(
                                "text", element.text,
                                "class", element.className,
                                "clickable", element.clickable,
                                "left", element.left,
                                "top", element.top,
                                "right", element.right,
                                "bottom", element.bottom);
                    }
                    return ok(id, Json.obj("count", rows.length, "elements", Json.arr(rows)));
                }
                case "phone/tapText": {
                    String text = Json.str(params.get("text"), null);
                    boolean tapped = service.tapText(text);
                    return ok(id, Json.obj("ok", tapped, "text", text));
                }
                case "phone/tap": {
                    int x = (int) Json.lng(params.get("x"), -1);
                    int y = (int) Json.lng(params.get("y"), -1);
                    if (x < 0 || y < 0) return error(id, -32602, "x/y 必须是屏幕坐标", "bad_request");
                    return ok(id, Json.obj("ok", service.tap(x, y)));
                }
                case "phone/swipe": {
                    int x1 = (int) Json.lng(params.get("x1"), -1);
                    int y1 = (int) Json.lng(params.get("y1"), -1);
                    int x2 = (int) Json.lng(params.get("x2"), -1);
                    int y2 = (int) Json.lng(params.get("y2"), -1);
                    long duration = Json.lng(params.get("durationMs"), 300L);
                    if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
                        return error(id, -32602, "坐标不完整", "bad_request");
                    }
                    return ok(id, Json.obj("ok", service.swipe(x1, y1, x2, y2, duration)));
                }
                case "phone/input": {
                    String text = Json.str(params.get("text"), "");
                    return ok(id, Json.obj("ok", service.inputText(text)));
                }
                case "phone/key": {
                    String key = Json.str(params.get("key"), "");
                    return ok(id, Json.obj("ok", service.key(key)));
                }
                case "phone/open": {
                    String pkg = Json.str(params.get("package"), null);
                    if (pkg == null || pkg.isEmpty()) {
                        return error(id, -32602, "需要 package", "bad_request");
                    }
                    Intent launch = context.getPackageManager().getLaunchIntentForPackage(pkg);
                    if (launch == null) return ok(id, Json.obj("ok", false, "reason", "未安装该应用"));
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(launch);
                    return ok(id, Json.obj("ok", true));
                }
                default:
                    return error(id, -32601, "未知方法：" + method, "not_found");
            }
        } catch (Throwable error) {
            return error(id, -32106, "手机操控执行失败：" + error.getMessage(), "internal");
        }
    }

    private boolean authenticated(Map<String, Object> params) {
        Object authRaw = params.get("auth");
        if (!(authRaw instanceof Map)) return false;
        Object given = Json.asObject(authRaw).get("token");
        if (!(given instanceof String)) return false;
        byte[] expected = token == null ? new byte[0] : token.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] actual = ((String) given).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return expected.length > 0 && java.security.MessageDigest.isEqual(expected, actual);
    }

    private static Map<String, Object> ok(Object id, Object result) {
        return Json.obj("jsonrpc", "2.0", "id", id, "result", result);
    }

    private static Map<String, Object> error(Object id, int code, String message, String kind) {
        return Json.obj("jsonrpc", "2.0", "id", id,
                "error", Json.obj("code", code, "message", message, "data", Json.obj("kind", kind)));
    }

    private void writeHandshake(int port) throws IOException {
        File file = new File(new File(context.getFilesDir(), "dsh-home"), HANDSHAKE_NAME);
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("无法创建目录：" + parent);
        }
        File temp = new File(file.getParentFile(), HANDSHAKE_NAME + ".tmp");
        Map<String, Object> body = Json.obj(
                "protocol", "phone/1",
                "transport", "tcp-jsonrpc-lines",
                "host", "127.0.0.1",
                "port", port,
                "token", token,
                "writtenAt", System.currentTimeMillis());
        FileOutputStream out = new FileOutputStream(temp);
        try {
            out.write((Json.write(body) + "\n").getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!temp.renameTo(file)) {
            throw new IOException("握手文件写入失败");
        }
        try {
            file.setReadable(false, false);
            file.setReadable(true, true);
            file.setWritable(false, false);
            file.setWritable(true, true);
        } catch (RuntimeException ignored) {
        }
    }

    private void cleanupHandshake() {
        File file = new File(new File(context.getFilesDir(), "dsh-home"), HANDSHAKE_NAME);
        if (file.exists()) {
            // 保留删除失败也无害
            file.delete();
        }
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder builder = new StringBuilder();
        for (byte value : bytes) {
            builder.append(Character.forDigit((value >> 4) & 0xF, 16));
            builder.append(Character.forDigit(value & 0xF, 16));
        }
        return builder.toString();
    }
}
