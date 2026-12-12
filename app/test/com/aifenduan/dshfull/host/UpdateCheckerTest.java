package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.util.Map;

/** UpdateChecker：版本解析、比较、Release 资产选择。 */
public final class UpdateCheckerTest {

    private UpdateCheckerTest() {
    }

    public static void run() throws Exception {
        TestSupport.eq("0.33.0", UpdateChecker.normalizeVersion("apk-dsh-0.33.0"), "tag 去前缀");
        TestSupport.eq("0.33.0", UpdateChecker.normalizeVersion("v0.33.0"), "v 前缀");
        TestSupport.eq("0.33.0", UpdateChecker.normalizeVersion("0.33.0"), "纯版本号");
        TestSupport.eq("", UpdateChecker.normalizeVersion(null), "null 安全");

        TestSupport.eq(3300, UpdateChecker.parseCodeFromTag("apk-dsh-0.33.0"), "版本码解析");
        TestSupport.eq(3400, UpdateChecker.parseCodeFromTag("apk-dsh-0.34.0"), "版本码递增");
        TestSupport.check(UpdateChecker.parseCodeFromTag("apk-dsh-0.34.0")
                > UpdateChecker.parseCodeFromTag("apk-dsh-0.33.9"), "0.34 > 0.33.9");
        TestSupport.eq(0, UpdateChecker.parseCodeFromTag("nonsense"), "无法解析返回 0");

        TestSupport.check(UpdateChecker.compareVersions("0.34.0", "0.33.0") > 0, "0.34 更新");
        TestSupport.check(UpdateChecker.compareVersions("0.33.0", "0.33.0") == 0, "同版本相等");
        TestSupport.check(UpdateChecker.compareVersions("0.33.0", "0.34.0") < 0, "旧版本更小");
        TestSupport.check(UpdateChecker.compareVersions("1.0", "0.99.99") > 0, "短版本号也对");

        Map<String, Object> body = Json.asObject(Json.parse(
                "{\"tag_name\":\"apk-dsh-0.34.0\",\"body\":\"更新说明\",\"assets\":["
                        + "{\"name\":\"notes.txt\",\"browser_download_url\":\"https://x/notes.txt\"},"
                        + "{\"name\":\"DSH-Full-0.34.0-release.apk\",\"browser_download_url\":\"https://x/app.apk\"}]}"));
        TestSupport.eq("https://x/app.apk", UpdateChecker.firstApkUrl(body), "选第一个 apk 资产");
        TestSupport.eq("0.34.0", UpdateChecker.normalizeVersion(Json.str(body.get("tag_name"), "")), "body 版本解析");

        Map<String, Object> noApk = Json.asObject(Json.parse(
                "{\"tag_name\":\"apk-dsh-0.34.0\",\"assets\":[{\"name\":\"a.zip\",\"browser_download_url\":\"https://x/a.zip\"}]}"));
        TestSupport.check(UpdateChecker.firstApkUrl(noApk) == null, "没有 apk 资产返回 null");
        TestSupport.check(UpdateChecker.firstApkUrl(null) == null, "null body 安全");
    }
}
