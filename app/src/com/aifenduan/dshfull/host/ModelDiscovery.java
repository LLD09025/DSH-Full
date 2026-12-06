package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.json.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型自动识别：向 OpenAI 兼容中转站的 {@code /models} 拉取可用模型列表。
 *
 * <p>只发一次 GET，带 Bearer Key；Key 不写日志、不进异常文本。失败返回空列表，
 * 由界面如实提示"识别不到，请手填"。</p>
 */
final class ModelDiscovery {

    private ModelDiscovery() {
    }

    /** base 形如 https://api.xxx.com 或 https://api.xxx.com/v1，都尝试一次。 */
    static List<String> fetch(String baseUrl, String apiKey) {
        List<String> models = new ArrayList<String>();
        if (baseUrl == null || baseUrl.trim().isEmpty() || apiKey == null || apiKey.trim().isEmpty()) {
            return models;
        }
        String base = baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String[] candidates = base.endsWith("/v1")
                ? new String[]{base + "/models"}
                : new String[]{base + "/models", base + "/v1/models"};
        for (String endpoint : candidates) {
            List<String> found = tryEndpoint(endpoint, apiKey.trim());
            if (!found.isEmpty()) {
                return found;
            }
        }
        return models;
    }

    private static List<String> tryEndpoint(String endpoint, String apiKey) {
        List<String> models = new ArrayList<String>();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(endpoint).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            if (code != 200) {
                log("models", "识别失败 " + endpoint + " → HTTP " + code);
                return models;
            }
            String body = readAll(connection.getInputStream());
            models.addAll(parseIds(body));
            log("models", "识别到 " + models.size() + " 个模型（" + endpoint + "）");
        } catch (Exception error) {
            log("models", "识别异常：" + error.getClass().getSimpleName()
                    + (error.getMessage() == null ? "" : " " + error.getMessage()));
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        return models;
    }

    /** 解析 OpenAI 的 {"data":[{"id":"..."},...]}；也兼容纯数组或 {"models":[...]}。 */
    static List<String> parseIds(String body) {
        List<String> ids = new ArrayList<String>();
        if (body == null) {
            return ids;
        }
        try {
            Object parsed = Json.parse(body);
            List<Object> rows = null;
            Map<String, Object> object = Json.asObject(parsed);
            if (object != null) {
                rows = Json.asArray(object.get("data"));
                if (rows == null) {
                    rows = Json.asArray(object.get("models"));
                }
            } else {
                rows = Json.asArray(parsed);
            }
            if (rows == null) {
                return ids;
            }
            for (Object row : rows) {
                if (row instanceof String) {
                    ids.add((String) row);
                    continue;
                }
                Map<String, Object> map = Json.asObject(row);
                if (map == null) continue;
                String id = Json.str(map.get("id"), null);
                if (id == null) id = Json.str(map.get("name"), null);
                if (id != null && !id.isEmpty() && !ids.contains(id)) {
                    ids.add(id);
                }
            }
        } catch (Exception error) {
            log("models", "解析模型列表失败：" + error.getMessage());
        }
        return ids;
    }

    /** 日志走反射调用 LogFile，保证本类能在纯 JVM 测试里编译运行。 */
    private static void log(String tag, String message) {
        try {
            Class<?> logFile = Class.forName("com.aifenduan.dshfull.host.LogFile");
            logFile.getMethod("write", String.class, String.class).invoke(null, tag, message);
        } catch (Throwable ignored) {
        }
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder builder = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            builder.append(line);
        }
        return builder.toString();
    }
}
