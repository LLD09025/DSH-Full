package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.json.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Host API 的数据读取与宽松解析。
 *
 * <p>host/1 的 session/list、models/list 只是"透传注入服务的结果"，字段名由真实
 * 适配器决定（sessionQuery.listSessions / llm.listProviders 等）。这里对常见字段名
 * 做兼容（id/sessionId、title/name、updatedAt/mtime…），拿不准就把原始 JSON 留在
 * {@code raw} 里给详情对话框看 —— 不猜测、不编造字段。</p>
 */
public final class HostData {

    private HostData() {
    }

    // ---------------- DTO ----------------

    public static final class FsRoot {
        public final String id;
        public final boolean writable;

        FsRoot(String id, boolean writable) {
            this.id = id;
            this.writable = writable;
        }
    }

    public static final class HostInfo {
        public final String protocol;
        public final String profile;
        public final String runtimeVersion;
        public final String dshVersion;
        public final List<String> capabilities;
        public final List<FsRoot> fsRoots;

        HostInfo(String protocol, String profile, String runtimeVersion, String dshVersion,
                 List<String> capabilities, List<FsRoot> fsRoots) {
            this.protocol = protocol;
            this.profile = profile;
            this.runtimeVersion = runtimeVersion;
            this.dshVersion = dshVersion;
            this.capabilities = capabilities;
            this.fsRoots = fsRoots;
        }
    }

    public static final class SessionItem {
        public final String id;
        public final String title;
        public final String updatedAt;
        public final String workspace;
        public final Map<String, Object> raw;

        SessionItem(String id, String title, String updatedAt, String workspace, Map<String, Object> raw) {
            this.id = id;
            this.title = title;
            this.updatedAt = updatedAt;
            this.workspace = workspace;
            this.raw = raw;
        }

        public String displayTitle() {
            if (title != null && !title.trim().isEmpty()) {
                return title;
            }
            if (id == null) {
                return "（无标题会话）";
            }
            return id.length() > 8 ? id.substring(0, 8) + "…" : id;
        }
    }

    public static final class ModelInfo {
        public final String id;
        public final String label;
        public final String context;
        public final Map<String, Object> raw;

        ModelInfo(String id, String label, String context, Map<String, Object> raw) {
            this.id = id;
            this.label = label;
            this.context = context;
            this.raw = raw;
        }
    }

    public static final class ProviderItem {
        public final String id;
        public final String label;
        public final List<ModelInfo> models;
        public final Map<String, Object> raw;

        ProviderItem(String id, String label, List<ModelInfo> models, Map<String, Object> raw) {
            this.id = id;
            this.label = label;
            this.models = models;
            this.raw = raw;
        }
    }

    public static final class FsEntry {
        public final String name;
        public final String type;
        public final long size;
        public final String mtime;
        public final Map<String, Object> raw;

        FsEntry(String name, String type, long size, String mtime, Map<String, Object> raw) {
            this.name = name;
            this.type = type;
            this.size = size;
            this.mtime = mtime;
            this.raw = raw;
        }

        public boolean isDirectory() {
            return "directory".equals(type);
        }

        public String displaySize() {
            if (isDirectory()) {
                return "";
            }
            if (size < 0) {
                return "";
            }
            if (size < 1024) {
                return size + " B";
            }
            if (size < 1024 * 1024) {
                return (size / 1024) + " KB";
            }
            return String.format(java.util.Locale.ROOT, "%.1f MB", size / 1024.0 / 1024.0);
        }
    }

    public static final class ReadResult {
        public final String content;
        public final String encoding;
        public final long size;
        public final boolean truncated;

        ReadResult(String content, String encoding, long size, boolean truncated) {
            this.content = content;
            this.encoding = encoding;
            this.size = size;
            this.truncated = truncated;
        }
    }

    public static final class FsListing {
        public final String root;
        public final String path;
        public final List<FsEntry> entries;

        FsListing(String root, String path, List<FsEntry> entries) {
            this.root = root;
            this.path = path;
            this.entries = entries;
        }
    }

    public static final class SessionCreateResult {
        public final String id;
        public final String cwd;

        SessionCreateResult(String id, String cwd) {
            this.id = id;
            this.cwd = cwd;
        }
    }

    public static final class SearchResult {
        public final List<SessionItem> items;
        public final String mode;
        public final String note;

        SearchResult(List<SessionItem> items, String mode, String note) {
            this.items = items;
            this.mode = mode;
            this.note = note;
        }
    }

    public static final class PluginItem {
        public final String id;
        public final String name;
        public final boolean enabled;
        public final String phase;
        public final String readOnlyReason;
        public final Map<String, Object> raw;

        PluginItem(String id, String name, boolean enabled, String phase, String readOnlyReason,
                   Map<String, Object> raw) {
            this.id = id;
            this.name = name;
            this.enabled = enabled;
            this.phase = phase;
            this.readOnlyReason = readOnlyReason;
            this.raw = raw;
        }
    }

    public static final class SkillItem {
        public final String name;
        public final String description;
        public final String source;
        public final Map<String, Object> raw;

        SkillItem(String name, String description, String source, Map<String, Object> raw) {
            this.name = name;
            this.description = description;
            this.source = source;
            this.raw = raw;
        }
    }

    public static final class TerminalCapabilities {
        public final boolean exec;
        public final boolean pty;
        public final String cwd;
        public final String note;
        public final long maxOutputBytes;
        public final long maxTimeoutMs;

        TerminalCapabilities(boolean exec, boolean pty, String cwd, String note,
                             long maxOutputBytes, long maxTimeoutMs) {
            this.exec = exec;
            this.pty = pty;
            this.cwd = cwd;
            this.note = note;
            this.maxOutputBytes = maxOutputBytes;
            this.maxTimeoutMs = maxTimeoutMs;
        }
    }

    public static final class TerminalResult {
        public final Integer exitCode;
        public final String signal;
        public final String stdout;
        public final String stderr;
        public final boolean truncated;
        public final boolean timedOut;
        public final long durationMs;
        public final String cwd;
        public final String command;
        public final boolean spawnError;
        public final Map<String, Object> raw;

        TerminalResult(Integer exitCode, String signal, String stdout, String stderr,
                       boolean truncated, boolean timedOut, long durationMs, String cwd,
                       String command, boolean spawnError, Map<String, Object> raw) {
            this.exitCode = exitCode;
            this.signal = signal;
            this.stdout = stdout;
            this.stderr = stderr;
            this.truncated = truncated;
            this.timedOut = timedOut;
            this.durationMs = durationMs;
            this.cwd = cwd;
            this.command = command;
            this.spawnError = spawnError;
            this.raw = raw;
        }
    }

    public static final class BundleItem {
        public final String id;
        public final String name;
        public final String version;
        public final boolean installed;
        public final boolean enabled;
        public final String kind;
        public final Map<String, Object> raw;

        BundleItem(String id, String name, String version, boolean installed, boolean enabled,
                   String kind, Map<String, Object> raw) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.installed = installed;
            this.enabled = enabled;
            this.kind = kind;
            this.raw = raw;
        }
    }

    public static final class RegistryItem {
        public final String id;
        public final String url;
        public final Map<String, Object> raw;

        RegistryItem(String id, String url, Map<String, Object> raw) {
            this.id = id;
            this.url = url;
            this.raw = raw;
        }
    }

    public static final class ToolItem {
        public final String name;
        public final String description;
        public final Map<String, Object> raw;

        ToolItem(String name, String description, Map<String, Object> raw) {
            this.name = name;
            this.description = description;
            this.raw = raw;
        }
    }

    public static final class CommandItem {
        public final String name;
        public final String description;
        public final String argumentHint;
        public final Map<String, Object> raw;

        CommandItem(String name, String description, String argumentHint, Map<String, Object> raw) {
            this.name = name;
            this.description = description;
            this.argumentHint = argumentHint;
            this.raw = raw;
        }
    }

    public static final class CredentialStatus {
        public final List<String> refs;
        public final int count;
        public final Map<String, Object> raw;

        CredentialStatus(List<String> refs, int count, Map<String, Object> raw) {
            this.refs = refs;
            this.count = count;
            this.raw = raw;
        }
    }

    // ---------------- 方法封装 ----------------

    private static Map<String, Object> call(String method, Map<String, Object> params)
            throws HostApiException {
        return HostApiProvider.get().call(method, params == null ? Json.emptyObject() : params);
    }

    public static HostInfo hello() throws HostApiException {
        Map<String, Object> result = call("host/hello", Json.emptyObject());
        List<FsRoot> roots = new ArrayList<FsRoot>();
        List<Object> rawRoots = Json.asArray(result.get("fsRoots"));
        if (rawRoots != null) {
            for (Object item : rawRoots) {
                Map<String, Object> root = Json.asObject(item);
                if (root == null) {
                    continue;
                }
                String id = Json.str(root.get("id"), null);
                if (id != null && !id.isEmpty()) {
                    roots.add(new FsRoot(id, Json.bool(root.get("writable"), false)));
                }
            }
        }
        return new HostInfo(
                Json.str(result.get("protocol"), null),
                Json.str(result.get("profile"), null),
                Json.str(result.get("runtimeVersion"), null),
                Json.str(result.get("dshVersion"), null),
                stringList(result.get("capabilities")),
                roots);
    }

    public static List<SessionItem> listSessions(int limit) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        if (limit > 0) {
            params.put("limit", limit);
        }
        Map<String, Object> result = call("host/session/list", params);
        return parseSessions(result, "items");
    }

    public static List<SessionItem> searchSessions(String query, int limit) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("q", query == null ? "" : query);
        if (limit > 0) {
            params.put("limit", limit);
        }
        Map<String, Object> result = call("host/session/search", params);
        // search 结果可能是 items / hits / results，逐个兜底
        List<SessionItem> items = parseSessions(result, "items");
        if (!items.isEmpty()) {
            return items;
        }
        items = parseSessions(result, "hits");
        if (!items.isEmpty()) {
            return items;
        }
        return parseSessions(result, "results");
    }

    public static List<ProviderItem> listModels() throws HostApiException {
        Map<String, Object> result = call("host/models/list", Json.emptyObject());
        List<ProviderItem> providers = new ArrayList<ProviderItem>();
        List<Object> rawProviders = Json.asArray(result.get("providers"));
        if (rawProviders == null) {
            Object single = result.get("provider");
            Map<String, Object> provider = Json.asObject(single);
            if (provider != null) {
                rawProviders = new ArrayList<Object>();
                rawProviders.add(provider);
            }
        }
        if (rawProviders == null) {
            return providers;
        }
        for (Object item : rawProviders) {
            Map<String, Object> provider = Json.asObject(item);
            if (provider == null) {
                continue;
            }
            String providerId = firstString(provider, "id", "name", "providerId");
            String providerLabel = firstString(provider, "label", "displayName", "name", "title");
            List<ModelInfo> models = new ArrayList<ModelInfo>();
            List<Object> rawModels = Json.asArray(provider.get("models"));
            if (rawModels != null) {
                for (Object modelObj : rawModels) {
                    Map<String, Object> model = Json.asObject(modelObj);
                    if (model == null) {
                        continue;
                    }
                    String modelId = firstString(model, "id", "model", "name");
                    String modelLabel = firstString(model, "label", "displayName", "name", "id");
                    String context = firstString(model, "contextWindow", "context", "contextLength", "maxTokens");
                    models.add(new ModelInfo(modelId, modelLabel, context, model));
                }
            }
            providers.add(new ProviderItem(providerId, providerLabel == null ? providerId : providerLabel,
                    models, provider));
        }
        return providers;
    }

    public static HostInfo describeOrNull() {
        try {
            return hello();
        } catch (HostApiException e) {
            return null;
        }
    }

    public static FsListing listFiles(String root, String path) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("root", root);
        params.put("path", path == null ? "" : path);
        Map<String, Object> result = call("host/fs/list", params);
        List<FsEntry> entries = new ArrayList<FsEntry>();
        List<Object> rawEntries = Json.asArray(result.get("entries"));
        if (rawEntries != null) {
            for (Object item : rawEntries) {
                Map<String, Object> entry = Json.asObject(item);
                if (entry == null) {
                    continue;
                }
                String name = Json.str(entry.get("name"), null);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String type = Json.str(entry.get("type"), "file");
                long size = Json.lng(entry.get("size"), -1L);
                entries.add(new FsEntry(name, type, size, Json.str(entry.get("mtime"), null), entry));
            }
        }
        return new FsListing(Json.str(result.get("root"), root),
                Json.str(result.get("path"), path == null ? "" : path), entries);
    }

    public static ReadResult readFile(String root, String path, int limit) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("root", root);
        params.put("path", path);
        params.put("limit", limit);
        Map<String, Object> result = call("host/fs/read", params);
        Map<String, Object> meta = Json.asObject(result.get("meta"));
        long size = meta == null ? -1L : Json.lng(meta.get("size"), -1L);
        boolean truncated = meta != null && Json.bool(meta.get("truncated"), false);
        return new ReadResult(Json.str(result.get("content"), ""),
                Json.str(result.get("encoding"), "utf8"), size, truncated);
    }

    public static long writeFile(String root, String path, String content, boolean overwrite)
            throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("root", root);
        params.put("path", path);
        params.put("content", content);
        if (overwrite) {
            params.put("overwrite", Boolean.TRUE);
        }
        Map<String, Object> result = call("host/fs/write", params);
        return Json.lng(result.get("bytes"), -1L);
    }

    /** 诊断摘要转成可复制的文本（Host 侧已脱敏；这里再截断长度）。 */
    public static String diagnosticsText() throws HostApiException {
        Map<String, Object> result = call("host/diagnostics/summary", Json.emptyObject());
        String text = Json.write(result);
        return text.length() > 8000 ? text.substring(0, 8000) + "\n…（已截断）" : text;
    }

    // ---------------- 会话创建 / 搜索（host/1 新增） ----------------

    /** host/session/create {cwd} → {id,cwd}；cwd 为空时交给运行时当前目录。 */
    public static SessionCreateResult createSession(String cwd) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        if (cwd != null && !cwd.trim().isEmpty()) {
            params.put("cwd", cwd.trim());
        }
        Map<String, Object> result = call("host/session/create", params);
        String id = Json.str(result.get("id"), null);
        if (id == null || id.isEmpty()) {
            throw new HostApiException(HostApiException.INTERNAL,
                    "host/session/create 返回缺少 id", "internal", "sessions", false);
        }
        return new SessionCreateResult(id, Json.str(result.get("cwd"), null));
    }

    /** 带 mode/note 的搜索：fulltext 是真全文；filter 是本地过滤（如实显示 note）。 */
    public static SearchResult searchSessionsDetailed(String query, int limit) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("q", query == null ? "" : query);
        if (limit > 0) {
            params.put("limit", limit);
        }
        Map<String, Object> result = call("host/session/search", params);
        List<SessionItem> items = parseSessions(result, "items");
        if (items.isEmpty()) {
            items = parseSessions(result, "hits");
        }
        if (items.isEmpty()) {
            items = parseSessions(result, "results");
        }
        return new SearchResult(items,
                Json.str(result.get("mode"), null),
                Json.str(result.get("note"), null));
    }

    // ---------------- 文件改名 / 删除（host/1 新增） ----------------

    /** host/fs/rename {root,from,to,overwrite?}；目标已存在且未 overwrite 时返回 CONFLICT。 */
    public static boolean renameEntry(String root, String from, String to, boolean overwrite)
            throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("root", root);
        params.put("from", from);
        params.put("to", to);
        if (overwrite) {
            params.put("overwrite", Boolean.TRUE);
        }
        Map<String, Object> result = call("host/fs/rename", params);
        return Json.bool(result.get("moved"), true);
    }

    /** host/fs/delete {root,path,recursive?} → removed 是 "file" 或 "directory"。 */
    public static String deleteEntry(String root, String path, boolean recursive)
            throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("root", root);
        params.put("path", path);
        if (recursive) {
            params.put("recursive", Boolean.TRUE);
        }
        Map<String, Object> result = call("host/fs/delete", params);
        return Json.str(result.get("removed"), "");
    }

    // ---------------- 插件 / 技能（host/1 新增） ----------------

    public static List<PluginItem> listPlugins() throws HostApiException {
        Map<String, Object> result = call("host/plugins/list", Json.emptyObject());
        List<PluginItem> items = new ArrayList<PluginItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String id = firstString(row, "id", "entryId");
            if (id == null) {
                continue;
            }
            items.add(new PluginItem(id,
                    firstString(row, "name", "moduleName", "label"),
                    Json.bool(row.get("enabled"), false),
                    firstString(row, "phase", "fiberPhase"),
                    firstString(row, "readOnlyReason"),
                    row));
        }
        return items;
    }

    /** host/plugins/set-enabled {id,enabled}；失败按 HostApiException 语义上报。 */
    public static void setPluginEnabled(String id, boolean enabled) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("id", id);
        params.put("enabled", Boolean.valueOf(enabled));
        call("host/plugins/set-enabled", params);
    }

    public static List<SkillItem> listSkills() throws HostApiException {
        Map<String, Object> result = call("host/skills/list", Json.emptyObject());
        List<SkillItem> items = new ArrayList<SkillItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String name = firstString(row, "name", "id");
            if (name == null) {
                continue;
            }
            items.add(new SkillItem(name,
                    firstString(row, "description", "summary"),
                    firstString(row, "source", "provider"),
                    row));
        }
        return items;
    }

    /** host/skills/get {name}；运行时没挂载 get 时抛 UNAVAILABLE，页面要如实说明。 */
    public static Map<String, Object> getSkill(String name) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("name", name);
        return call("host/skills/get", params);
    }

    // ---------------- 终端（host/terminal/*，一次性执行，不是 PTY） ----------------

    public static TerminalCapabilities terminalCapabilities() throws HostApiException {
        Map<String, Object> result = call("host/terminal/capabilities", Json.emptyObject());
        return new TerminalCapabilities(
                Json.bool(result.get("exec"), false),
                Json.bool(result.get("pty"), false),
                Json.str(result.get("cwd"), null),
                Json.str(result.get("note"), null),
                Json.lng(result.get("maxOutputBytes"), -1L),
                Json.lng(result.get("maxTimeoutMs"), -1L));
    }

    /** 在运行时（guest）里真实执行一次命令；stdout/stderr 可能被截断。 */
    public static TerminalResult terminalExec(String command, String cwd, long timeoutMs)
            throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("command", command);
        if (cwd != null && !cwd.trim().isEmpty()) {
            params.put("cwd", cwd.trim());
        }
        if (timeoutMs > 0) {
            params.put("timeoutMs", Long.valueOf(timeoutMs));
        }
        Map<String, Object> result = call("host/terminal/exec", params);
        Integer exitCode = null;
        Object rawExit = result.get("exitCode");
        if (rawExit instanceof Number) {
            exitCode = ((Number) rawExit).intValue();
        }
        return new TerminalResult(exitCode,
                Json.str(result.get("signal"), null),
                Json.str(result.get("stdout"), ""),
                Json.str(result.get("stderr"), ""),
                Json.bool(result.get("truncated"), false),
                Json.bool(result.get("timedOut"), false),
                Json.lng(result.get("durationMs"), -1L),
                Json.str(result.get("cwd"), null),
                Json.str(result.get("command"), null),
                Json.bool(result.get("spawnError"), false),
                result);
    }

    // ---------------- 插件市场（host/plugins/bundles|registries|install|remove） ----------------

    public static List<BundleItem> pluginBundles() throws HostApiException {
        Map<String, Object> result = call("host/plugins/bundles", Json.emptyObject());
        List<BundleItem> items = new ArrayList<BundleItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String id = firstString(row, "id", "name");
            if (id == null) {
                continue;
            }
            items.add(new BundleItem(id,
                    firstString(row, "name", "id"),
                    firstString(row, "version"),
                    Json.bool(row.get("installed"), true),
                    Json.bool(row.get("enabled"), false),
                    firstString(row, "kind"),
                    row));
        }
        return items;
    }

    /** 当前渠道列表；运行时没有可用渠道时抛 UNAVAILABLE，页面必须如实显示。 */
    public static List<RegistryItem> pluginRegistries() throws HostApiException {
        Map<String, Object> result = call("host/plugins/registries", Json.emptyObject());
        List<RegistryItem> items = new ArrayList<RegistryItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String id = firstString(row, "id", "name");
            if (id == null) {
                continue;
            }
            items.add(new RegistryItem(id, firstString(row, "url", "registry"), row));
        }
        return items;
    }

    public static Map<String, Object> installBundle(String spec) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("spec", spec);
        return call("host/plugins/install", params);
    }

    public static boolean removeBundle(String spec) throws HostApiException {
        Map<String, Object> params = new LinkedHashMap<String, Object>();
        params.put("spec", spec);
        Map<String, Object> result = call("host/plugins/remove", params);
        return Json.bool(result.get("removed"), true);
    }

    // ---------------- 工具 / 斜杠命令 / 凭据状态（host/1 新增） ----------------

    public static List<ToolItem> listTools() throws HostApiException {
        Map<String, Object> result = call("host/tools/list", Json.emptyObject());
        List<ToolItem> items = new ArrayList<ToolItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String name = firstString(row, "name", "id");
            if (name == null) {
                continue;
            }
            items.add(new ToolItem(name, firstString(row, "description", "summary"), row));
        }
        return items;
    }

    public static List<CommandItem> listCommands() throws HostApiException {
        Map<String, Object> result = call("host/commands/list", Json.emptyObject());
        List<CommandItem> items = new ArrayList<CommandItem>();
        List<Object> raw = Json.asArray(result.get("items"));
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String name = firstString(row, "name", "id");
            if (name == null) {
                continue;
            }
            items.add(new CommandItem(name,
                    firstString(row, "description", "summary"),
                    firstString(row, "argumentHint"),
                    row));
        }
        return items;
    }

    /** 只返回凭据名（refs），运行时不会返回密钥；页面也不显示任何密钥。 */
    public static CredentialStatus credentialsStatus() throws HostApiException {
        Map<String, Object> result = call("host/credentials/status", Json.emptyObject());
        List<String> refs = new ArrayList<String>();
        List<Object> raw = Json.asArray(result.get("refs"));
        if (raw != null) {
            for (Object item : raw) {
                String name = Json.str(item, null);
                if (name != null && !name.isEmpty()) {
                    refs.add(name);
                }
            }
        }
        int count = (int) Json.lng(result.get("count"), refs.size());
        return new CredentialStatus(refs, count, result);
    }

    // ---------------- 宽松解析工具 ----------------

    private static List<SessionItem> parseSessions(Map<String, Object> result, String arrayKey) {
        List<SessionItem> items = new ArrayList<SessionItem>();
        if (result == null) {
            return items;
        }
        List<Object> raw = Json.asArray(result.get(arrayKey));
        if (raw == null && "items".equals(arrayKey)) {
            // 有的实现直接返回数组
            List<Object> direct = Json.asArray(result.get("sessions"));
            if (direct != null) {
                raw = direct;
            }
        }
        if (raw == null) {
            return items;
        }
        for (Object item : raw) {
            Map<String, Object> row = Json.asObject(item);
            if (row == null) {
                continue;
            }
            String id = firstString(row, "id", "sessionId", "session_id");
            if (id == null) {
                continue;
            }
            String title = firstString(row, "title", "name", "displayTitle");
            String updated = firstString(row, "updatedAt", "updated", "mtime", "lastActivity", "createdAt");
            String workspace = firstString(row, "workspaceId", "workspace", "directory", "cwd");
            items.add(new SessionItem(id, title, updated, workspace, row));
        }
        return items;
    }

    private static List<String> stringList(Object value) {
        List<String> out = new ArrayList<String>();
        List<Object> raw = Json.asArray(value);
        if (raw == null) {
            return out;
        }
        for (Object item : raw) {
            if (item instanceof String && !((String) item).isEmpty()) {
                out.add((String) item);
            }
        }
        return out;
    }

    private static String firstString(Map<String, Object> row, String... keys) {
        for (String key : keys) {
            Object value = row.get(key);
            if (value instanceof String && !((String) value).isEmpty()) {
                return (String) value;
            }
            if (value instanceof Number) {
                return String.valueOf(value);
            }
        }
        return null;
    }
}
