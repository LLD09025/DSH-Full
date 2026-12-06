package com.aifenduan.dshfull.host;

/** Host API 调用失败：保留 JSON-RPC 错误码与 host/1 的结构化 data（kind/service/retryable）。 */
public class HostApiException extends Exception {

    /** host/1 固定错误码（与 host-plugin/PROTOCOL.md 一致）。 */
    public static final int UNAUTHENTICATED = -32001;
    public static final int BAD_REQUEST = -32100;
    public static final int NOT_FOUND = -32101;
    public static final int UNAVAILABLE = -32102;
    public static final int CONFLICT = -32103;
    public static final int POLICY_DENIED = -32104;
    public static final int RESTART_REQUIRED = -32105;
    public static final int INTERNAL = -32106;

    public final int code;
    public final String kind;
    public final String service;
    public final boolean retryable;

    public HostApiException(int code, String message) {
        this(code, message, null, null, code == INTERNAL);
    }

    public HostApiException(int code, String message, String kind, String service, boolean retryable) {
        super(message);
        this.code = code;
        this.kind = kind;
        this.service = service;
        this.retryable = retryable;
    }

    public boolean isUnavailable() {
        return code == UNAVAILABLE || "unavailable".equals(kind);
    }

    public boolean isNotFound() {
        return code == NOT_FOUND || "not_found".equals(kind);
    }

    public boolean isPolicyDenied() {
        return code == POLICY_DENIED || "policy_denied".equals(kind);
    }

    /** 给用户看的一句话（不夹带堆栈/路径细节）。 */
    public String userMessage() {
        String base = getMessage() == null || getMessage().isEmpty() ? "Host API 调用失败" : getMessage();
        if (isUnavailable() && service != null && !service.isEmpty()) {
            return base + "（服务：" + service + "，当前不可用）";
        }
        return base;
    }
}
