package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.json.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * task-24：Host API 新增方法（session/create、fs/rename、fs/delete、plugins/*、skills/*）
 * 在 HostData 层的参数与解析测试。用可编程的假 HostApi，不需要真运行时。
 */
public final class HostApiExtTest {

    private HostApiExtTest() {
    }

    private static final class FakeHost implements HostApi {
        String method;
        Map<String, Object> params;
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        HostApiException error;

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public String describe() {
            return "fake host";
        }

        @Override
        public Map<String, Object> call(String method, Map<String, Object> params) throws HostApiException {
            this.method = method;
            this.params = params;
            if (error != null) {
                throw error;
            }
            return result;
        }
    }

    public static void run() throws Exception {
        System.out.println();
        System.out.println("== Host API 新增方法（session/create、fs/rename|delete、plugins、skills） ==");
        testCreateSession();
        testSearchMode();
        testRename();
        testDelete();
        testPlugins();
        testSkills();
        testTerminal();
        testPluginMarket();
        testUnavailablePropagation();
    }

    private static FakeHost install() {
        FakeHost fake = new FakeHost();
        HostApiProvider.install(fake);
        return fake;
    }

    private static void testCreateSession() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("id", "session-abc", "cwd", "/workspace");
            HostData.SessionCreateResult result = HostData.createSession("  /workspace  ");
            TestSupport.eq("host/session/create", fake.method, "新建会话：方法名");
            TestSupport.eq("/workspace", Json.str(fake.params.get("cwd"), null), "新建会话：cwd 去空白后传入");
            TestSupport.eq("session-abc", result.id, "新建会话：解析 id");
            TestSupport.eq("/workspace", result.cwd, "新建会话：解析 cwd");

            fake.result = Json.obj("id", "session-def");
            HostData.createSession("");
            TestSupport.check(!fake.params.containsKey("cwd"), "新建会话：cwd 为空时不传该参数");

            fake.result = Json.obj("cwd", "/x");
            boolean rejected = false;
            try {
                HostData.createSession("/x");
            } catch (HostApiException expected) {
                rejected = expected.code == HostApiException.INTERNAL;
            }
            TestSupport.check(rejected, "新建会话：返回缺 id 时按 INTERNAL 拒绝");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testSearchMode() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("mode", "filter", "note", "运行时没有挂载全文搜索后端",
                    "items", Json.arr(Json.obj("id", "s1", "title", "T")), "next", null);
            HostData.SearchResult result = HostData.searchSessionsDetailed("hi", 5);
            TestSupport.eq("host/session/search", fake.method, "搜索：方法名");
            TestSupport.eq("hi", Json.str(fake.params.get("q"), null), "搜索：q 参数");
            TestSupport.eq(5, Json.lng(fake.params.get("limit"), -1), "搜索：limit 参数");
            TestSupport.eq("filter", result.mode, "搜索：mode=filter 原样返回（本地过滤要如实标注）");
            TestSupport.check(result.note != null && result.note.contains("全文"), "搜索：note 原样返回");
            TestSupport.eq(1, result.items.size(), "搜索：items 解析");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testRename() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("root", "workspace", "from", "a.txt", "to", "b.txt", "moved", true);
            boolean moved = HostData.renameEntry("workspace", "a.txt", "b.txt", false);
            TestSupport.check(moved, "改名：返回 moved");
            TestSupport.eq("host/fs/rename", fake.method, "改名：方法名");
            TestSupport.eq("workspace", Json.str(fake.params.get("root"), null), "改名：root");
            TestSupport.eq("a.txt", Json.str(fake.params.get("from"), null), "改名：from");
            TestSupport.eq("b.txt", Json.str(fake.params.get("to"), null), "改名：to");
            TestSupport.check(!fake.params.containsKey("overwrite"), "改名：默认不传 overwrite");

            HostData.renameEntry("workspace", "a.txt", "b.txt", true);
            TestSupport.eq(Boolean.TRUE, fake.params.get("overwrite"), "改名：覆盖时传 overwrite=true");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testDelete() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("removed", "file");
            String removed = HostData.deleteEntry("workspace", "a.txt", false);
            TestSupport.eq("host/fs/delete", fake.method, "删除：方法名");
            TestSupport.eq("a.txt", Json.str(fake.params.get("path"), null), "删除：path");
            TestSupport.check(!fake.params.containsKey("recursive"), "删除：文件不传 recursive");
            TestSupport.eq("file", removed, "删除：解析 removed=file");

            fake.result = Json.obj("removed", "directory");
            removed = HostData.deleteEntry("workspace", "dir", true);
            TestSupport.eq(Boolean.TRUE, fake.params.get("recursive"), "删除：目录传 recursive=true");
            TestSupport.eq("directory", removed, "删除：解析 removed=directory");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testPlugins() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("count", 2, "items", Json.arr(
                    Json.obj("id", "p1", "name", "Plugin One", "enabled", true, "phase", "ready"),
                    Json.obj("id", "p2", "name", "Plugin Two", "enabled", false, "readOnlyReason", "bundled")));
            List<HostData.PluginItem> plugins = HostData.listPlugins();
            TestSupport.eq("host/plugins/list", fake.method, "插件：方法名");
            TestSupport.eq(2, plugins.size(), "插件：解析条数");
            TestSupport.eq("p1", plugins.get(0).id, "插件：id");
            TestSupport.check(plugins.get(0).enabled, "插件：enabled=true");
            TestSupport.eq("ready", plugins.get(0).phase, "插件：phase");
            TestSupport.eq("bundled", plugins.get(1).readOnlyReason, "插件：readOnlyReason");

            fake.result = Json.obj("id", "p1", "enabled", false);
            HostData.setPluginEnabled("p1", false);
            TestSupport.eq("host/plugins/set-enabled", fake.method, "插件启停：方法名");
            TestSupport.eq("p1", Json.str(fake.params.get("id"), null), "插件启停：id");
            TestSupport.eq(Boolean.FALSE, fake.params.get("enabled"), "插件启停：enabled=false");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testSkills() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("count", 1, "items", Json.arr(
                    Json.obj("name", "demo", "description", "演示技能", "source", "workspace")));
            List<HostData.SkillItem> skills = HostData.listSkills();
            TestSupport.eq("host/skills/list", fake.method, "技能：方法名");
            TestSupport.eq(1, skills.size(), "技能：解析条数");
            TestSupport.eq("demo", skills.get(0).name, "技能：name");
            TestSupport.eq("演示技能", skills.get(0).description, "技能：description");
            TestSupport.eq("workspace", skills.get(0).source, "技能：source");

            fake.result = Json.obj("name", "demo", "content", "hello");
            Map<String, Object> detail = HostData.getSkill("demo");
            TestSupport.eq("host/skills/get", fake.method, "技能详情：方法名");
            TestSupport.eq("demo", Json.str(fake.params.get("name"), null), "技能详情：name");
            TestSupport.eq("hello", Json.str(detail.get("content"), null), "技能详情：解析返回");
        } finally {
            HostApiProvider.reset();
        }
    }


    private static void testTerminal() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("exec", true, "pty", false, "cwd", "/workspace",
                    "note", "一次性命令执行", "maxOutputBytes", 262144, "maxTimeoutMs", 120000);
            HostData.TerminalCapabilities caps = HostData.terminalCapabilities();
            TestSupport.eq("host/terminal/capabilities", fake.method, "终端能力：方法名");
            TestSupport.check(caps.exec && !caps.pty, "终端能力：exec=true / pty=false");
            TestSupport.eq(262144L, caps.maxOutputBytes, "终端能力：maxOutputBytes");
            TestSupport.eq(120000L, caps.maxTimeoutMs, "终端能力：maxTimeoutMs");

            fake.result = Json.obj("exitCode", 0, "stdout", "hi\n", "stderr", "",
                    "truncated", false, "timedOut", false, "durationMs", 12,
                    "cwd", "/workspace", "command", "echo hi");
            HostData.TerminalResult result = HostData.terminalExec("echo hi", "", 30000);
            TestSupport.eq("host/terminal/exec", fake.method, "终端执行：方法名");
            TestSupport.eq("echo hi", Json.str(fake.params.get("command"), null), "终端执行：command");
            TestSupport.check(!fake.params.containsKey("cwd"), "终端执行：cwd 为空不传");
            TestSupport.eq(30000L, Json.lng(fake.params.get("timeoutMs"), -1), "终端执行：timeoutMs");
            TestSupport.eq(0, result.exitCode, "终端执行：exitCode=0");
            TestSupport.eq("hi\n", result.stdout, "终端执行：stdout");
            TestSupport.check(!result.timedOut && !result.truncated, "终端执行：timedOut/truncated=false");
            TestSupport.eq(12L, result.durationMs, "终端执行：durationMs");

            fake.result = Json.obj("exitCode", null, "signal", "SIGKILL", "stdout", "",
                    "stderr", "", "truncated", false, "timedOut", true, "durationMs", 5000);
            result = HostData.terminalExec("sleep 999", "/workspace", 5000);
            TestSupport.check(result.exitCode == null, "终端执行：超时 exitCode=null");
            TestSupport.check(result.timedOut && "SIGKILL".equals(result.signal), "终端执行：超时 signal");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testPluginMarket() throws Exception {
        FakeHost fake = install();
        try {
            fake.result = Json.obj("count", 2, "items", Json.arr(
                    Json.obj("id", "bundle-a", "name", "Bundle A", "version", "1.2.3",
                            "installed", true, "enabled", true, "kind", "bundle"),
                    Json.obj("id", "bundle-b", "name", "Bundle B", "version", "0.1.0",
                            "installed", false, "enabled", false, "kind", "bundle")));
            List<HostData.BundleItem> bundles = HostData.pluginBundles();
            TestSupport.eq("host/plugins/bundles", fake.method, "市场：bundle 方法名");
            TestSupport.eq(2, bundles.size(), "市场：bundle 条数");
            TestSupport.eq("bundle-a", bundles.get(0).id, "市场：bundle id");
            TestSupport.eq("1.2.3", bundles.get(0).version, "市场：bundle version");
            TestSupport.check(bundles.get(0).installed && bundles.get(0).enabled, "市场：installed/enabled");
            TestSupport.check(!bundles.get(1).installed, "市场：未安装 bundle");

            fake.result = Json.obj("count", 1, "items", Json.arr(
                    Json.obj("id", "npm", "url", "https://registry.npmjs.org")));
            List<HostData.RegistryItem> registries = HostData.pluginRegistries();
            TestSupport.eq("host/plugins/registries", fake.method, "市场：registries 方法名");
            TestSupport.eq(1, registries.size(), "市场：registries 条数");
            TestSupport.eq("npm", registries.get(0).id, "市场：registry id");
            TestSupport.eq("https://registry.npmjs.org", registries.get(0).url, "市场：registry url");

            fake.result = Json.obj("spec", "@scope/plugin", "result", Json.obj("ok", true));
            Map<String, Object> installed = HostData.installBundle("@scope/plugin");
            TestSupport.eq("host/plugins/install", fake.method, "市场：install 方法名");
            TestSupport.eq("@scope/plugin", Json.str(fake.params.get("spec"), null), "市场：install spec");
            TestSupport.check(installed.get("result") != null, "市场：install 返回原样");

            fake.result = Json.obj("spec", "@scope/plugin", "removed", true);
            boolean removed = HostData.removeBundle("@scope/plugin");
            TestSupport.eq("host/plugins/remove", fake.method, "市场：remove 方法名");
            TestSupport.eq("@scope/plugin", Json.str(fake.params.get("spec"), null), "市场：remove spec");
            TestSupport.check(removed, "市场：remove 返回 removed");

            fake.error = new HostApiException(HostApiException.UNAVAILABLE,
                    "运行时没有可用的插件渠道", "unavailable", "pluginManager", false);
            boolean unavailable = false;
            try {
                HostData.pluginRegistries();
            } catch (HostApiException expected) {
                unavailable = expected.isUnavailable() && "pluginManager".equals(expected.service);
            }
            TestSupport.check(unavailable, "市场：渠道不可用时 UNAVAILABLE 原样传播");
        } finally {
            HostApiProvider.reset();
        }
    }

    private static void testUnavailablePropagation() throws Exception {
        FakeHost fake = install();
        try {
            fake.error = new HostApiException(HostApiException.UNAVAILABLE,
                    "运行时没有挂载 skills.get", "unavailable", "skills", false);
            boolean unavailable = false;
            try {
                HostData.getSkill("demo");
            } catch (HostApiException expected) {
                unavailable = expected.isUnavailable() && "skills".equals(expected.service);
            }
            TestSupport.check(unavailable, "错误语义：UNAVAILABLE 原样传播（含 service）");
        } finally {
            HostApiProvider.reset();
        }
}
}
