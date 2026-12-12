package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.json.Json;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 更新检查：读 GitHub Release 的最新版本，和本机版本比较。
 *
 * <p>只做一次 GET，不带任何凭据；失败一律返回"检查失败"，绝不谎报有新版本。
 * 下载由用户自己点（不自动安装，避免触发未知来源与签名问题）。</p>
 */
final class UpdateChecker {

    /** 发布仓库（与站点一致）。 */
    static final String REPO = "LLD09025/DSH-Full";
    private static final String LATEST_API = "https://api.github.com/repos/" + REPO + "/releases/latest";

    private UpdateChecker() {
    }

    /** 检查结果。 */
    static final class Result {
        final boolean ok;
        final boolean hasUpdate;
        final String latestVersion;
        final int latestCode;
        final String downloadUrl;
        final String notes;
        final String error;

        Result(boolean ok, boolean hasUpdate, String latestVersion, int latestCode,
               String downloadUrl, String notes, String error) {
            this.ok = ok;
            this.hasUpdate = hasUpdate;
            this.latestVersion = latestVersion;
            this.latestCode = latestCode;
            this.downloadUrl = downloadUrl;
            this.notes = notes;
            this.error = error;
        }

        String describe() {
            if (!ok) return "检查更新失败：" + (error == null ? "网络不可用" : error);
            if (!hasUpdate) return "已是最新版本 " + latestVersion;
            return "发现新版本 " + latestVersion + (notes == null || notes.isEmpty() ? "" : "\n\n" + notes);
        }
    }

    static Result check(int currentCode, String currentVersion) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(LATEST_API).openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "DSH-Full-App");
            int code = connection.getResponseCode();
            if (code != 200) {
                log("update", "检查更新 HTTP " + code);
                return new Result(false, false, null, 0, null, null, "HTTP " + code);
            }
            Map<String, Object> body = Json.asObject(Json.parse(readAll(connection.getInputStream())));
            if (body == null) {
                return new Result(false, false, null, 0, null, null, "返回内容无法解析");
            }
            String tag = Json.str(body.get("tag_name"), "");
            String latestVersion = normalizeVersion(tag);
            int latestCode = parseCodeFromTag(tag);
            String downloadUrl = firstApkUrl(body);
            String notes = Json.str(body.get("body"), "");
            boolean hasUpdate = latestCode > 0
                    ? latestCode > currentCode
                    : compareVersions(latestVersion, currentVersion) > 0;
            log("update", "最新=" + latestVersion + "(" + latestCode + ") 本机="
                    + currentVersion + "(" + currentCode + ") → " + (hasUpdate ? "有更新" : "已最新"));
            return new Result(true, hasUpdate, latestVersion, latestCode, downloadUrl, notes, null);
        } catch (Exception error) {
            log("update", "检查更新异常：" + error.getClass().getSimpleName()
                    + " " + (error.getMessage() == null ? "" : error.getMessage()));
            return new Result(false, false, null, 0, null, null,
                    error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** 从 Release JSON 里取第一个 .apk 资产地址。 */
    static String firstApkUrl(Map<String, Object> body) {
        List<Object> assets = Json.asArray(body == null ? null : body.get("assets"));
        if (assets == null) return null;
        for (Object item : assets) {
            Map<String, Object> asset = Json.asObject(item);
            if (asset == null) continue;
            String name = Json.str(asset.get("name"), "");
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
                return Json.str(asset.get("browser_download_url"), null);
            }
        }
        return null;
    }

    /** tag 形如 apk-dsh-0.33.0 或 0.33.0 → 0.33.0 */
    static String normalizeVersion(String tag) {
        if (tag == null) return "";
        String value = tag.trim();
        int dash = value.lastIndexOf('-');
        if (dash >= 0 && dash < value.length() - 1) value = value.substring(dash + 1);
        if (value.startsWith("v")) value = value.substring(1);
        return value;
    }

    /** 从 tag 里的 x.y.z 推出一个单调递增的整数，用于可靠比较。 */
    static int parseCodeFromTag(String tag) {
        String version = normalizeVersion(tag);
        String[] parts = version.split("\\.");
        if (parts.length < 2) return 0;
        try {
            int major = Integer.parseInt(parts[0].replaceAll("[^0-9]", ""));
            int minor = Integer.parseInt(parts[1].replaceAll("[^0-9]", ""));
            int patch = parts.length > 2 ? Integer.parseInt(parts[2].replaceAll("[^0-9]", "")) : 0;
            return major * 10000 + minor * 100 + patch;
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    /** 语义化版本比较：返回 >0 表示 a 更新。 */
    static int compareVersions(String a, String b) {
        int[] left = numbers(a);
        int[] right = numbers(b);
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int x = i < left.length ? left[i] : 0;
            int y = i < right.length ? right[i] : 0;
            if (x != y) return x > y ? 1 : -1;
        }
        return 0;
    }

    private static int[] numbers(String version) {
        if (version == null || version.trim().isEmpty()) return new int[0];
        List<Integer> out = new ArrayList<Integer>();
        for (String part : version.trim().split("\\.")) {
            try {
                out.add(Integer.parseInt(part.replaceAll("[^0-9]", "")));
            } catch (NumberFormatException ignored) {
                out.add(0);
            }
        }
        int[] result = new int[out.size()];
        for (int i = 0; i < result.length; i++) result[i] = out.get(i);
        return result;
    }

    private static void log(String tag, String message) {
        try {
            Class.forName("com.aifenduan.dshfull.host.LogFile")
                    .getMethod("write", String.class, String.class).invoke(null, tag, message);
        } catch (Throwable ignored) {
        }
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder builder = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) builder.append(line).append('\n');
        return builder.toString();
    }
}
