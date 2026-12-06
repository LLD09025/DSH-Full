package com.aifenduan.dshfull.hostapi;

import com.aifenduan.dshfull.json.Json;
import com.aifenduan.dshfull.json.Json.JsonException;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

/**
 * Host API 握手内容：{@code host/1} 每次运行时启动时写进 App 私有文件的
 * {@code {protocol, transport, host, port, token}}。
 *
 * <p>对应 host-plugin 的 {@code publishHandshake}/{@code handshakeFile}。这里只做**严格校验**：
 * 协议名、传输名、回环地址、端口范围、token 形状。任何一条不满足都拒绝，
 * 不做"猜一个端口试试"的宽容解析。</p>
 *
 * <p><b>token 安全：</b>{@link #token()} 只供 {@link HostApiClient} 放进请求的
 * {@code params.auth}；{@link #describe()} / {@link #toString()} 永远只显示
 * {@code <redacted>}。不要把本对象直接序列化进日志。</p>
 */
public final class HostHandshake {

    public static final String PROTOCOL = "host/1";
    public static final String TRANSPORT = "tcp-jsonrpc-lines";

    private static final int MIN_TOKEN = 8;
    private static final int MAX_TOKEN = 512;

    private final String protocol;
    private final String transport;
    private final String host;
    private final int port;
    private final String token;

    public HostHandshake(String protocol, String transport, String host, int port, String token)
            throws HostApiException {
        if (!PROTOCOL.equals(protocol)) {
            throw HostApiException.handshakeInvalid("protocol 必须是 " + PROTOCOL + "（实际 "
                    + quote(protocol) + "）");
        }
        if (!TRANSPORT.equals(transport)) {
            throw HostApiException.handshakeInvalid("transport 必须是 " + TRANSPORT + "（实际 "
                    + quote(transport) + "）");
        }
        this.host = requireLoopback(host);
        if (port < 1 || port > 65535) {
            throw HostApiException.handshakeInvalid("port 越界：" + port);
        }
        this.port = port;
        this.token = requireToken(token);
        this.protocol = protocol;
        this.transport = transport;
    }

    /** 从已解析的 JSON 对象构造（Strict JSON：类型必须对）。 */
    public static HostHandshake fromJson(Object parsed) throws HostApiException {
        Map<String, Object> map = Json.asObject(parsed);
        if (map == null) {
            throw HostApiException.handshakeInvalid("顶层必须是 JSON 对象");
        }
        Object protocol = map.get("protocol");
        Object transport = map.get("transport");
        Object host = map.get("host");
        Object port = map.get("port");
        Object token = map.get("token");
        if (!(protocol instanceof String)) {
            throw HostApiException.handshakeInvalid("缺少字符串 protocol");
        }
        if (!(transport instanceof String)) {
            throw HostApiException.handshakeInvalid("缺少字符串 transport");
        }
        if (!(host instanceof String)) {
            throw HostApiException.handshakeInvalid("缺少字符串 host");
        }
        if (!(port instanceof Number)) {
            throw HostApiException.handshakeInvalid("缺少数字 port");
        }
        if (!(token instanceof String)) {
            throw HostApiException.handshakeInvalid("缺少字符串 token");
        }
        long rawPort = ((Number) port).longValue();
        if (rawPort < 1 || rawPort > 65535) {
            throw HostApiException.handshakeInvalid("port 越界：" + rawPort);
        }
        return new HostHandshake((String) protocol, (String) transport, (String) host,
                (int) rawPort, (String) token);
    }

    /** 从握手文件字节文本构造。 */
    public static HostHandshake fromJsonText(String text) throws HostApiException {
        if (text == null || text.trim().isEmpty()) {
            throw HostApiException.handshakeInvalid("内容为空");
        }
        Object parsed;
        try {
            parsed = Json.parse(text);
        } catch (JsonException error) {
            throw HostApiException.handshakeInvalid("不是合法 JSON：" + error.getMessage());
        }
        return fromJson(parsed);
    }

    public String protocol() {
        return protocol;
    }

    public String transport() {
        return transport;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    /**
     * 本次运行时随机 token。只允许交给 {@link HostApiClient} 放进 {@code params.auth}；
     * 不打印、不落日志、不进异常消息。
     */
    public String token() {
        return token;
    }

    /** {@code 127.0.0.1:54321}，可安全展示/写日志。 */
    public String endpoint() {
        return host + ":" + port;
    }

    /** 可安全展示的摘要（token 脱敏）。 */
    public String describe() {
        return protocol + " " + transport + " " + endpoint() + " token=" + redactedToken();
    }

    /** 永远不包含 token 明文。 */
    @Override
    public String toString() {
        return describe();
    }

    private String redactedToken() {
        return "<redacted:" + token.length() + ">";
    }

    // ---------------- 校验 ----------------

    private static String requireLoopback(String host) throws HostApiException {
        if (host == null || host.trim().isEmpty()) {
            throw HostApiException.handshakeInvalid("缺少 host");
        }
        String trimmed = host.trim();
        if (trimmed.length() > 255) {
            throw HostApiException.handshakeInvalid("host 过长");
        }
        // 只允许回环：不做 DNS 猜测，也不接受域名（避免把 token 发到远端）。
        boolean loopbackLiteral = "127.0.0.1".equals(trimmed)
                || "localhost".equalsIgnoreCase(trimmed)
                || "::1".equals(trimmed)
                || "[::1]".equals(trimmed);
        if (!loopbackLiteral) {
            throw HostApiException.handshakeInvalid("host 必须是回环地址（实际 " + quote(trimmed) + "）");
        }
        try {
            InetAddress address = InetAddress.getByName(
                    "[::1]".equals(trimmed) ? "::1" : ("localhost".equalsIgnoreCase(trimmed) ? "127.0.0.1" : trimmed));
            if (!address.isLoopbackAddress()) {
                throw HostApiException.handshakeInvalid("host 不是回环地址：" + quote(trimmed));
            }
        } catch (UnknownHostException error) {
            throw HostApiException.handshakeInvalid("host 无法解析：" + quote(trimmed));
        }
        return "::1".equals(trimmed) || "[::1]".equals(trimmed) ? "127.0.0.1" : trimmed;
    }

    private static String requireToken(String token) throws HostApiException {
        if (token == null) {
            throw HostApiException.handshakeInvalid("缺少 token");
        }
        if (token.length() < MIN_TOKEN || token.length() > MAX_TOKEN) {
            throw HostApiException.handshakeInvalid("token 长度不合法（" + token.length() + "）");
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                throw HostApiException.handshakeInvalid("token 含非法字符");
            }
        }
        return token;
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        return "'" + value + "'";
    }
}
