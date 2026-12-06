package com.aifenduan.dshfull.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极小的 strict-JSON 解析/序列化工具（纯 Java，不依赖 org.json / Android）。
 *
 * <p>为什么自己写：SDK 通道和 Host API 都是 newline-delimited JSON-RPC，核心协议层需要在
 * JVM 单元测试里跑，不能只用 android.jar 里的 org.json。这里只实现协议需要的那部分：
 * 对象、数组、字符串、数字、布尔、null，严格拒绝注释/尾逗号/NaN。</p>
 *
 * <p>解析结果：对象 {@code LinkedHashMap<String,Object>}（保序）、数组 {@code ArrayList<Object>}、
 * 整数 {@code Long}、小数 {@code Double}、字符串 {@code String}、布尔 {@code Boolean}、{@code null}。</p>
 */
public final class Json {

    /** 解析错误：非法输入一律抛这个，不静默产出半截对象。 */
    public static final class JsonException extends Exception {
        public JsonException(String message) {
            super(message);
        }
    }

    private final String text;
    private int pos;

    private Json(String text) {
        this.text = text;
    }

    /** 解析一个完整的 JSON 值；尾部除空白外不允许有其它字符。 */
    public static Object parse(String text) throws JsonException {
        if (text == null) {
            throw new JsonException("输入为 null");
        }
        Json p = new Json(text);
        p.skipWs();
        Object value = p.readValue();
        p.skipWs();
        if (p.pos != text.length()) {
            throw new JsonException("JSON 结束后还有多余内容 @" + p.pos);
        }
        return value;
    }

    /** 序列化；Map/List/String/Number/Boolean/null 之外的类型直接拒绝。 */
    public static String write(Object value) {
        StringBuilder sb = new StringBuilder(256);
        writeValue(sb, value);
        return sb.toString();
    }

    /** 构造对象字面量：obj("k", v, "k2", v2)。键必须是 String。 */
    public static Map<String, Object> obj(Object... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("obj() 需要偶数个参数");
        }
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            if (!(kv[i] instanceof String)) {
                throw new IllegalArgumentException("obj() 的键必须是 String");
            }
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    /** 构造数组字面量。 */
    public static List<Object> arr(Object... items) {
        List<Object> list = new ArrayList<Object>(items.length);
        for (Object item : items) {
            list.add(item);
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) {
        if (value instanceof Map) {
            return (Map<String, Object>) value;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object value) {
        if (value instanceof List) {
            return (List<Object>) value;
        }
        return null;
    }

    public static String str(Object value, String fallback) {
        return value instanceof String ? (String) value : fallback;
    }

    public static long lng(Object value, long fallback) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    public static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return fallback;
    }

    public static Map<String, Object> emptyObject() {
        return new LinkedHashMap<String, Object>();
    }

    // ---------------- 解析 ----------------

    private void skipWs() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    private Object readValue() throws JsonException {
        if (pos >= text.length()) {
            throw new JsonException("意外的输入结束");
        }
        char c = text.charAt(pos);
        switch (c) {
            case '{':
                return readObject();
            case '[':
                return readArray();
            case '"':
                return readString();
            case 't':
                expect("true");
                return Boolean.TRUE;
            case 'f':
                expect("false");
                return Boolean.FALSE;
            case 'n':
                expect("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return readNumber();
                }
                throw new JsonException("非法字符 '" + c + "' @" + pos);
        }
    }

    private void expect(String literal) throws JsonException {
        if (!text.startsWith(literal, pos)) {
            throw new JsonException("期望 " + literal + " @" + pos);
        }
        pos += literal.length();
    }

    private Map<String, Object> readObject() throws JsonException {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        pos++; // {
        skipWs();
        if (pos < text.length() && text.charAt(pos) == '}') {
            pos++;
            return map;
        }
        while (true) {
            skipWs();
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new JsonException("对象的键必须是字符串 @" + pos);
            }
            String key = readString();
            skipWs();
            if (pos >= text.length() || text.charAt(pos) != ':') {
                throw new JsonException("缺少冒号 @" + pos);
            }
            pos++;
            skipWs();
            map.put(key, readValue());
            skipWs();
            if (pos >= text.length()) {
                throw new JsonException("对象未闭合");
            }
            char c = text.charAt(pos);
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                return map;
            }
            throw new JsonException("对象里期望 , 或 } @" + pos);
        }
    }

    private List<Object> readArray() throws JsonException {
        List<Object> list = new ArrayList<Object>();
        pos++; // [
        skipWs();
        if (pos < text.length() && text.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (true) {
            skipWs();
            list.add(readValue());
            skipWs();
            if (pos >= text.length()) {
                throw new JsonException("数组未闭合");
            }
            char c = text.charAt(pos);
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == ']') {
                pos++;
                return list;
            }
            throw new JsonException("数组里期望 , 或 ] @" + pos);
        }
    }

    private String readString() throws JsonException {
        pos++; // "
        StringBuilder sb = new StringBuilder();
        while (pos < text.length()) {
            char c = text.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                if (pos >= text.length()) {
                    throw new JsonException("字符串转义不完整");
                }
                char e = text.charAt(pos++);
                switch (e) {
                    case '"':
                        sb.append('"');
                        break;
                    case '\\':
                        sb.append('\\');
                        break;
                    case '/':
                        sb.append('/');
                        break;
                    case 'b':
                        sb.append('\b');
                        break;
                    case 'f':
                        sb.append('\f');
                        break;
                    case 'n':
                        sb.append('\n');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'u':
                        if (pos + 4 > text.length()) {
                            throw new JsonException("\\u 转义不足 4 位");
                        }
                        String hex = text.substring(pos, pos + 4);
                        pos += 4;
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException ex) {
                            throw new JsonException("非法 \\u 转义：" + hex);
                        }
                        break;
                    default:
                        throw new JsonException("未知转义 \\" + e);
                }
            } else if (c < 0x20) {
                throw new JsonException("字符串里出现未转义的控制字符");
            } else {
                sb.append(c);
            }
        }
        throw new JsonException("字符串未闭合");
    }

    private Object readNumber() throws JsonException {
        int start = pos;
        boolean decimal = false;
        if (text.charAt(pos) == '-') {
            pos++;
        }
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c >= '0' && c <= '9') {
                pos++;
            } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                if (c == '.' || c == 'e' || c == 'E') {
                    decimal = true;
                }
                pos++;
            } else {
                break;
            }
        }
        String raw = text.substring(start, pos);
        if (raw.isEmpty() || "-".equals(raw)) {
            throw new JsonException("非法数字 @" + start);
        }
        try {
            if (!decimal) {
                return Long.parseLong(raw);
            }
            return Double.parseDouble(raw);
        } catch (NumberFormatException ex) {
            throw new JsonException("非法数字：" + raw);
        }
    }

    // ---------------- 序列化 ----------------

    private static void writeValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String) {
            writeString(sb, (String) value);
        } else if (value instanceof Boolean) {
            sb.append(((Boolean) value) ? "true" : "false");
        } else if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("JSON 不支持 NaN/Infinity");
            }
            sb.append(String.valueOf(d));
        } else if (value instanceof Number) {
            sb.append(String.valueOf(((Number) value).longValue()));
        } else if (value instanceof Map) {
            writeObject(sb, (Map<?, ?>) value);
        } else if (value instanceof List) {
            writeArray(sb, (List<?>) value);
        } else {
            throw new IllegalArgumentException("不支持序列化的类型：" + value.getClass().getName());
        }
    }

    private static void writeObject(StringBuilder sb, Map<?, ?> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String)) {
                throw new IllegalArgumentException("JSON 对象的键必须是 String");
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            writeString(sb, (String) entry.getKey());
            sb.append(':');
            writeValue(sb, entry.getValue());
        }
        sb.append('}');
    }

    private static void writeArray(StringBuilder sb, List<?> list) {
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            writeValue(sb, list.get(i));
        }
        sb.append(']');
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
