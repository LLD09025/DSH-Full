package com.aifenduan.dshfull.sdk;

import com.aifenduan.dshfull.json.Json;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * SDK 会话事件 / 状态通知的轻量解析（只做宿主 UI 需要的字段，不复制整份协议类型）。
 *
 * <p>帧形状来自 dsh-sdk-protocol 0.2.2-rc.1 的真实回放：</p>
 * <pre>
 * session.event  params = { sessionId, event: { type, seq, time, data } }
 * session.status params = { sessionId, status: "running" | "idle" }
 * </pre>
 */
public final class SdkEvents {

    private SdkEvents() {
    }

    /** 一条 session.event 的常用字段。未知类型照样返回（type 原样保留）。 */
    public static final class Event {
        public final String sessionId;
        public final String type;
        public final long seq;
        public final String assistantText;
        public final String turnEndReason;
        public final String turnEndError;
        public final String toolName;
        public final Map<String, Object> raw;

        Event(String sessionId, String type, long seq, String assistantText, String turnEndReason,
              String turnEndError, String toolName, Map<String, Object> raw) {
            this.sessionId = sessionId;
            this.type = type;
            this.seq = seq;
            this.assistantText = assistantText;
            this.turnEndReason = turnEndReason;
            this.turnEndError = turnEndError;
            this.toolName = toolName;
            this.raw = raw;
        }

        @Override
        public String toString() {
            return "Event{" + type + ", seq=" + seq + (assistantText != null ? ", text=" + assistantText : "")
                    + (turnEndReason != null ? ", turnEnd=" + turnEndReason : "") + "}";
        }
    }

    /** session.status：整 Agent 级的 running/idle，不要当单会话状态用。 */
    public static final class Status {
        public final String sessionId;
        public final String status;
        public final boolean running;

        Status(String sessionId, String status) {
            this.sessionId = sessionId;
            this.status = status;
            this.running = "running".equals(status);
        }

        @Override
        public String toString() {
            return "Status{" + sessionId + ", " + status + "}";
        }
    }

    /**
     * 解析 session.event 通知；不是 session.event 或形状不对时返回 null（调用方继续走通用通知）。
     */
    public static Event parseSessionEvent(String method, Map<String, Object> params) {
        if (!"session.event".equals(method) || params == null) {
            return null;
        }
        Map<String, Object> event = Json.asObject(params.get("event"));
        if (event == null) {
            return null;
        }
        String type = Json.str(event.get("type"), "");
        if (type.isEmpty()) {
            return null;
        }
        String sessionId = Json.str(params.get("sessionId"), Json.str(event.get("sessionId"), ""));
        long seq = Json.lng(event.get("seq"), -1L);
        Map<String, Object> data = Json.asObject(event.get("data"));

        String assistantText = null;
        String turnEndReason = null;
        String turnEndError = null;
        String toolName = null;
        if (data != null) {
            if ("assistant/message".equals(type)) {
                assistantText = extractAssistantText(data);
            } else if ("turn/end".equals(type)) {
                Map<String, Object> reason = Json.asObject(data.get("reason"));
                if (reason != null) {
                    turnEndReason = Json.str(reason.get("kind"), null);
                    // 失败时把真实原因带出来（HTTP 状态、模型名、凭据问题都在这）
                    Map<String, Object> error = Json.asObject(reason.get("error"));
                    if (error != null) {
                        StringBuilder builder = new StringBuilder();
                        String message = Json.str(error.get("message"), null);
                        String code = Json.str(error.get("code"), null);
                        if (code != null) builder.append("[").append(code).append("] ");
                        if (message != null) builder.append(message);
                        turnEndError = builder.length() == 0 ? Json.write(error) : builder.toString();
                    }
                }
            } else if ("tool/call".equals(type) || "tool/result".equals(type)) {
                toolName = Json.str(data.get("toolName"), Json.str(data.get("tool"), null));
            }
        }
        return new Event(sessionId, type, seq, assistantText, turnEndReason, turnEndError, toolName, event);
    }

    /** 解析 session.status 通知；不是该通知时返回 null。 */
    public static Status parseStatus(String method, Map<String, Object> params) {
        if (!"session.status".equals(method) || params == null) {
            return null;
        }
        String status = Json.str(params.get("status"), "");
        if (status.isEmpty()) {
            return null;
        }
        String sessionId = Json.str(params.get("sessionId"), "");
        return new Status(sessionId, status);
    }

    /**
     * 从 assistant/message 的 data.message.content[] 里拼出文本。
     * 只认 {type:"text"} 块；工具调用/图片等其它块跳过。
     */
    public static String extractAssistantText(Map<String, Object> data) {
        Map<String, Object> message = Json.asObject(data.get("message"));
        if (message == null) {
            return null;
        }
        Object contentObj = message.get("content");
        List<Object> content = Json.asArray(contentObj);
        if (content == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Object blockObj : content) {
            Map<String, Object> block = Json.asObject(blockObj);
            if (block == null) {
                continue;
            }
            if ("text".equals(Json.str(block.get("type"), ""))) {
                String text = Json.str(block.get("text"), "");
                sb.append(text);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 便捷：把可能与 null 共存的 map 转成只读空 map，避免调用方重复判空。 */
    public static Map<String, Object> orEmpty(Map<String, Object> map) {
        return map == null ? Collections.<String, Object>emptyMap() : map;
    }
}
