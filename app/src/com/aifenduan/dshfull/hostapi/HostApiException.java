package com.aifenduan.dshfull.hostapi;

/**
 * Host API（{@code host/1}）调用失败。
 *
 * <p>两类来源：</p>
 * <ul>
 *   <li>服务端 JSON-RPC error：{@link #code} / {@link #data} 原样保留，{@link #name} 由
 *       {@link #codeName(int)} 映射成稳定的符号名（UNAUTHENTICATED / UNAVAILABLE …）；</li>
 *   <li>客户端本地失败（连不上、握手文件坏、超时、断线）：用 -3300x 私有码，
 *       与服务端固定码区分，方便 UI 分开处理。</li>
 * </ul>
 *
 * <p><b>安全约束：</b>异常消息和 data 里不允许出现 token。客户端永远不会把
 * {@code params.auth} 拼进消息；服务端消息也不含 token。</p>
 */
public final class HostApiException extends Exception {

    // ---- 客户端本地错误码（服务端不会发这些码） ----
    public static final int CODE_TIMEOUT = -33001;
    public static final int CODE_NOT_CONNECTED = -33002;
    public static final int CODE_DISCONNECTED = -33003;
    public static final int CODE_HANDSHAKE_INVALID = -33004;
    public static final int CODE_CLOSED = -33005;
    public static final int CODE_INVALID_RESPONSE = -33006;
    public static final int CODE_HANDSHAKE_MISSING = -33007;

    // ---- host/1 固定错误码（与 host-plugin/lib/protocol.js 一致） ----
    public static final int UNAUTHENTICATED = -32001;
    public static final int BAD_REQUEST = -32100;
    public static final int NOT_FOUND = -32101;
    public static final int UNAVAILABLE = -32102;
    public static final int CONFLICT = -32103;
    public static final int POLICY_DENIED = -32104;
    public static final int RESTART_REQUIRED = -32105;
    public static final int INTERNAL = -32106;

    // ---- 标准 JSON-RPC ----
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private final int code;
    private final String name;
    private final boolean retryable;
    private final transient Object data;

    private HostApiException(int code, String name, boolean retryable, String message, Object data) {
        super(message);
        this.code = code;
        this.name = name;
        this.retryable = retryable;
        this.data = data;
    }

    public int code() {
        return code;
    }

    /** 稳定符号名：UNAUTHENTICATED / TIMEOUT / DISCONNECTED … */
    public String name() {
        return name;
    }

    /** UI 可以决定"稍后自动重试"还是"提示用户修配置"。 */
    public boolean retryable() {
        return retryable;
    }

    /** 服务端 error.data 原样返回（可能为 null）。 */
    public Object data() {
        return data;
    }

    /** 可安全写进日志/界面的短描述（不含 token）。 */
    public String describe() {
        return name + "(" + code + "): " + getMessage();
    }

    // ---------------- 工厂 ----------------

    static HostApiException wire(int code, String message, Object data) {
        return new HostApiException(code, codeName(code), retryableWire(code),
                message == null || message.isEmpty() ? codeName(code) : message, data);
    }

    static HostApiException local(int code, String message) {
        return new HostApiException(code, codeName(code), retryableLocal(code), message, null);
    }

    static HostApiException timeout(String method, long timeoutMs) {
        return local(CODE_TIMEOUT, "请求超时：" + method + " 在 " + timeoutMs + "ms 内没有应答");
    }

    static HostApiException notConnected(String detail) {
        return local(CODE_NOT_CONNECTED, "Host 通道未连接" + (detail == null ? "" : "：" + detail));
    }

    static HostApiException disconnected(String detail) {
        return local(CODE_DISCONNECTED, "Host 通道已断开" + (detail == null || detail.isEmpty() ? "" : "：" + detail));
    }

    static HostApiException handshakeInvalid(String message) {
        return local(CODE_HANDSHAKE_INVALID, "握手文件无效：" + message);
    }

    static HostApiException handshakeMissing(String message) {
        return local(CODE_HANDSHAKE_MISSING, "握手文件不可用：" + message);
    }

    static HostApiException closed() {
        return local(CODE_CLOSED, "Host 通道已关闭");
    }

    static HostApiException invalidResponse(String message) {
        return local(CODE_INVALID_RESPONSE, "Host 应答格式不对：" + message);
    }

    // ---------------- 映射表 ----------------

    /** 数字码 → 稳定符号名（未知码返回 RPC_ERROR）。 */
    public static String codeName(int code) {
        switch (code) {
            case PARSE_ERROR: return "PARSE_ERROR";
            case INVALID_REQUEST: return "INVALID_REQUEST";
            case METHOD_NOT_FOUND: return "METHOD_NOT_FOUND";
            case INVALID_PARAMS: return "INVALID_PARAMS";
            case INTERNAL_ERROR: return "INTERNAL_ERROR";
            case UNAUTHENTICATED: return "UNAUTHENTICATED";
            case BAD_REQUEST: return "BAD_REQUEST";
            case NOT_FOUND: return "NOT_FOUND";
            case UNAVAILABLE: return "UNAVAILABLE";
            case CONFLICT: return "CONFLICT";
            case POLICY_DENIED: return "POLICY_DENIED";
            case RESTART_REQUIRED: return "RESTART_REQUIRED";
            case INTERNAL: return "INTERNAL";
            case CODE_TIMEOUT: return "TIMEOUT";
            case CODE_NOT_CONNECTED: return "NOT_CONNECTED";
            case CODE_DISCONNECTED: return "DISCONNECTED";
            case CODE_HANDSHAKE_INVALID: return "HANDSHAKE_INVALID";
            case CODE_HANDSHAKE_MISSING: return "HANDSHAKE_MISSING";
            case CODE_CLOSED: return "CLOSED";
            case CODE_INVALID_RESPONSE: return "INVALID_RESPONSE";
            default: return "RPC_ERROR";
        }
    }

    /** 服务端码里哪些值得自动重试：暂时不可用/内部错误可重试；认证/参数/策略类不重试。 */
    static boolean retryableWire(int code) {
        switch (code) {
            case UNAVAILABLE:
            case INTERNAL:
            case INTERNAL_ERROR:
            case CONFLICT:
                return true;
            default:
                return false;
        }
    }

    static boolean retryableLocal(int code) {
        switch (code) {
            case CODE_TIMEOUT:
            case CODE_NOT_CONNECTED:
            case CODE_DISCONNECTED:
                return true;
            default:
                return false;
        }
    }
}
