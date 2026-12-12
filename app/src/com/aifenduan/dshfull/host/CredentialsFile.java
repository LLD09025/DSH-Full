package com.aifenduan.dshfull.host;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * DSH 凭据文件（{@code <DSH_HOME>/.credentials.yaml}）的最小读写。
 *
 * <p>文件契约来自 {@code @deepseek-ai/dsh-credentials-local}：</p>
 * <pre>
 * version: 1
 *
 * refs:
 *   DEEPSEEK_API_KEY: sk-…
 * </pre>
 * <ul>
 *   <li>只改 {@code refs} 下的一条键值，其它行（comments/records/未知顶层键）原样保留；</li>
 *   <li>写入后把权限收紧到仅本用户可读写（0600）；</li>
 *   <li>**任何方法都不打印、不返回、不记录 Key 值**；错误信息只含键名；</li>
 *   <li>文件存在但不是 {@code version: 1} 时拒绝改写（避免把 DSH 的旧格式/别家内容写坏）。</li>
 * </ul>
 */
public final class CredentialsFile {

    public static final String FILE_NAME = ".credentials.yaml";

    private static final Pattern SAFE_BARE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._~+/=:@-]*$");
    private static final Pattern REF_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,127}$");

    private CredentialsFile() {
    }

    /** 自检信息：只报路径/大小/ref 名，不含任何密钥。 */
    public static String diagnose(File dshHome) {
        File file = fileFor(dshHome);
        StringBuilder builder = new StringBuilder();
        builder.append("路径：").append(file.getAbsolutePath());
        builder.append("\n存在：").append(file.isFile());
        if (file.isFile()) {
            builder.append("\n大小：").append(file.length()).append(" 字节");
            builder.append("\n可读：").append(file.canRead());
            try {
                java.util.List<String> refs = listRefs(dshHome);
                builder.append("\nrefs（").append(refs.size()).append("）：");
                for (int i = 0; i < refs.size(); i++) {
                    if (i > 0) builder.append("、");
                    builder.append(refs.get(i));
                }
            } catch (Exception error) {
                builder.append("\n解析失败：").append(error.getMessage());
            }
            java.io.File patch = new java.io.File(dshHome, "custom-provider.patch.yml");
            builder.append("\n\n自定义渠道 patch：").append(patch.isFile() ? "存在" : "不存在");
        }
        return builder.toString();
    }

    /** 读出 refs 的名字（不返回值）。 */
    public static java.util.List<String> listRefs(File dshHome) throws IOException {
        java.util.List<String> names = new java.util.ArrayList<String>();
        File file = fileFor(dshHome);
        if (!file.isFile()) return names;
        java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file), "UTF-8"));
        try {
            String line;
            boolean inRefs = false;
            while ((line = reader.readLine()) != null) {
                if (line.trim().startsWith("refs:")) { inRefs = true; continue; }
                if (!inRefs) continue;
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                int colon = trimmed.indexOf(':');
                if (colon > 0 && line.startsWith("  ")) names.add(trimmed.substring(0, colon).trim());
                else if (colon > 0) inRefs = false;
            }
        } finally {
            try { reader.close(); } catch (IOException ignored) { }
        }
        return names;
    }

    public static File fileFor(File dshHome) {
        return new File(dshHome, FILE_NAME);
    }

    /**
     * 写入/覆盖一个 ref。只接受非空 Key；值不会被打印。
     *
     * @return 写入的文件（权限已收紧）
     */
    public static File writeRef(File dshHome, String refName, String secret) throws IOException {
        if (dshHome == null) {
            throw new IOException("DSH_HOME 未配置");
        }
        if (refName == null || !REF_NAME.matcher(refName).matches()) {
            throw new IOException("凭据名不合法（只允许字母/数字/下划线）：" + refName);
        }
        if (secret == null || secret.isEmpty()) {
            throw new IOException("Key 为空：请填写后再保存");
        }
        if (secret.indexOf('\n') >= 0 || secret.indexOf('\r') >= 0 || secret.indexOf('\0') >= 0) {
            throw new IOException("Key 含有换行或无效字符，拒绝写入");
        }
        if (!dshHome.isDirectory() && !dshHome.mkdirs() && !dshHome.isDirectory()) {
            throw new IOException("无法创建 DSH_HOME：" + dshHome.getAbsolutePath());
        }
        File target = fileFor(dshHome);
        String existing = target.isFile() ? readUtf8(target) : null;
        String updated = patch(existing, refName, secret);
        atomicWrite(target, updated);
        harden(target);
        return target;
    }

    /** 只检查是否已有该键（不读取、不返回 Key 值）。 */
    /**
     * 读回已保存的 ref 值（只在内存里用，绝不打印/落日志）。
     * 用于"输入框留空时复用已保存的 Key"。
     */
    public static String readRef(File dshHome, String refName) {
        File file = fileFor(dshHome);
        if (!file.isFile()) {
            return null;
        }
        try {
            String text = readUtf8(file);
            String body = refsSection(text);
            if (body == null) {
                return null;
            }
            for (String line : body.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith(refName + ":")) {
                    String value = trimmed.substring(refName.length() + 1).trim();
                    if (value.length() >= 2 && ((value.startsWith("'") && value.endsWith("'"))
                            || (value.startsWith("\"") && value.endsWith("\"")))) {
                        value = value.substring(1, value.length() - 1);
                    }
                    return value.isEmpty() ? null : value;
                }
            }
            return null;
        } catch (IOException error) {
            return null;
        }
    }

    public static boolean hasRef(File dshHome, String refName) {
        File file = fileFor(dshHome);
        if (!file.isFile()) {
            return false;
        }
        try {
            String text = readUtf8(file);
            String body = refsSection(text);
            if (body == null) {
                return false;
            }
            for (String line : body.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith(refName + ":")) {
                    return true;
                }
            }
            return false;
        } catch (IOException error) {
            return false;
        }
    }

    /** 文件是否存在且看起来是 version 1 的凭据文档（不含内容）。 */
    public static boolean isVersion1(File dshHome) {
        File file = fileFor(dshHome);
        if (!file.isFile()) {
            return false;
        }
        try {
            String text = readUtf8(file);
            for (String line : text.split("\n")) {
                if (line.trim().equals("version: 1")) {
                    return true;
                }
            }
            return false;
        } catch (IOException error) {
            return false;
        }
    }

    // ---------------- YAML 最小补丁 ----------------

    static String patch(String existing, String refName, String secret) throws IOException {
        String value = yamlValue(secret);
        if (existing == null || existing.trim().isEmpty()) {
            return "version: 1\n\nrefs:\n  " + refName + ": " + value + "\n";
        }
        String text = normalizeNewlines(existing);
        if (!text.contains("version: 1")) {
            throw new IOException("现有凭据文件不是 version: 1，拒绝改写（避免破坏 DSH 凭据格式）");
        }
        List<String> lines = new ArrayList<String>();
        for (String line : text.split("\n", -1)) {
            lines.add(line);
        }
        int refsIndex = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).equals("refs:")) {
                refsIndex = i;
                break;
            }
        }
        String newLine = "  " + refName + ": " + value;
        if (refsIndex < 0) {
            // 没有 refs 段：在文件末尾追加（保留原有内容）
            if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) {
                lines.add(newLine);
            } else {
                lines.add("");
                lines.add("refs:");
                lines.add(newLine);
            }
            return join(lines);
        }
        // 在 refs 块内找同名键；块的范围 = 后续缩进行，直到下一个顶层键
        int blockEnd = lines.size();
        for (int i = refsIndex + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isEmpty()) {
                continue;
            }
            if (!line.startsWith(" ") && !line.startsWith("\t")) {
                blockEnd = i;
                break;
            }
        }
        for (int i = refsIndex + 1; i < blockEnd; i++) {
            String line = lines.get(i);
            if (line.trim().startsWith(refName + ":")) {
                lines.set(i, newLine);
                return join(lines);
            }
        }
        lines.add(blockEnd, newLine);
        return join(lines);
    }

    private static String join(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 能裸写就裸写，否则用单引号（YAML 单引号转义是重复引号）。 */
    static String yamlValue(String secret) {
        if (SAFE_BARE.matcher(secret).matches()
                && !secret.startsWith("-")
                && !secret.startsWith("?")
                && !secret.startsWith(":")
                && !secret.contains(" #")) {
            return secret;
        }
        return "'" + secret.replace("'", "''") + "'";
    }

    private static String refsSection(String text) {
        String[] lines = normalizeNewlines(text).split("\n");
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].equals("refs:")) {
                start = i + 1;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            String line = lines[i];
            if (!line.isEmpty() && !line.startsWith(" ") && !line.startsWith("\t")) {
                break;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    // ---------------- 文件 IO ----------------

    private static void atomicWrite(File target, String content) throws IOException {
        File dir = target.getParentFile();
        File tmp = new File(dir, target.getName() + ".tmp-" + System.currentTimeMillis());
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
        harden(tmp);
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("原子写入凭据文件失败");
        }
        harden(target);
    }

    /** 权限收紧到 0600（仅本用户读写，无执行位）。 */
    static void harden(File file) {
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setExecutable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(true, true);
    }

    private static String readUtf8(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}
