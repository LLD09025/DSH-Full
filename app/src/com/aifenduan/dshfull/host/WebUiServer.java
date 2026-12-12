package com.aifenduan.dshfull.host;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本机 Web 工作台：在同一个 proot 运行时里启动 {@code dsh web}，把打印出来的
 * {@code http://127.0.0.1:PORT/?token=…} 交给 WebView 加载。
 *
 * <p>完全本地：只监听 127.0.0.1，不联网、不跳转其它 App。停止时销毁子进程。</p>
 */
final class WebUiServer {

    /** 单行上限：避免异常输出把内存吃光。 */
    private static final int MAX_LINE = 8192;

    private static final Pattern URL_PATTERN =
            Pattern.compile("(http://127\\.0\\.0\\.1:\\d+/\\?token=[A-Za-z0-9_-]+)");

    private final FilePayloadProvider provider;
    private Process process;
    private Thread reader;
    private volatile boolean stopped;
    private final AtomicReference<String> url = new AtomicReference<String>();
    private final AtomicReference<String> error = new AtomicReference<String>();

    WebUiServer(FilePayloadProvider provider) {
        this.provider = provider;
    }

    /** 子进程是否仍在运行。 */
    boolean isAlive() {
        Process current = process;
        return current != null && current.isAlive();
    }

    String url() {
        return url.get();
    }

    String error() {
        return error.get();
    }

    /** 启动并等待 URL（最多 timeoutMs）。返回 URL 或 null。 */
    String start(long timeoutMs) {
        try {
            syncProviderConfig();
            java.util.List<String> command = provider.webCommand();
            Map<String, String> env = provider.environment();
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.environment().putAll(env);
            process = builder.start();
            LogFile.write("webui", "已启动 dsh web（pid=" + "?" + "），命令长度 " + command.size());
            reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        BufferedReader in = new BufferedReader(
                                new InputStreamReader(process.getInputStream(), "UTF-8"));
                        String line;
                        int logged = 0;
                        while (!stopped && (line = in.readLine()) != null) {
                            if (line.length() > MAX_LINE) {
                                line = line.substring(0, MAX_LINE);
                            }
                            Matcher matcher = URL_PATTERN.matcher(line);
                            if (matcher.find()) {
                                url.set(matcher.group(1));
                                LogFile.write("webui", "Web UI 就绪：" + matcher.group(1));
                            } else if (line.contains("startup failed") || line.contains("Error:")
                                    || line.startsWith("dsh:") || line.contains("unknown option")) {
                                error.set(line.trim());
                                LogFile.write("webui", "启动报错：" + line.trim());
                            } else if (logged < 40) {
                                logged++;
                                LogFile.write("webui", "输出：" + line.trim());
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }, "dsh-web-ui");
            reader.setDaemon(true);
            reader.start();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (url.get() != null) return url.get();
                if (error.get() != null) return null;
                if (!process.isAlive()) return null;
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            return url.get();
        } catch (Exception failure) {
            error.set(failure.getMessage());
            LogFile.write("webui", "启动失败：" + failure.getMessage());
            return null;
        }
    }

    /**
     * dsh web 不接受 --patch，自定义渠道只能写进 web profile 的 patch 层。
     * 把 dsh-home/custom-provider.patch.yml 的内容合并进去（已存在则不重复写）。
     */
    /** Android 没有系统目录选择框：把 picker 换成应用内浏览后端。 */
    private static final String PICKER_OVERRIDE =
            "\n- id: directory-picker\n  name: \"@deepseek-ai/dsh-host-directory-picker-browse\"\n";

    private void syncProviderConfig() {
        try {
            java.io.File home = provider.dshHomeDir();
            if (home == null) return;
            java.io.File source = new java.io.File(home, "custom-provider.patch.yml");
            if (!source.isFile()) {
                source = null;
            }
            java.io.File target = new java.io.File(home, "profiles/web/cordis.patch.yml");
            java.io.File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            String existing = target.isFile() ? readAll(target) : "";
            String addition = source == null ? "" : readAll(source);
            boolean hasProvider = existing.contains("llm-pi-ai");
            boolean hasPicker = existing.contains("directory-picker-browse");
            if (hasProvider && hasPicker) {
                return;
            }
            if (hasProvider) {
                addition = "";
            }
            if (!existing.contains("directory-picker-browse")) {
                addition = addition + PICKER_OVERRIDE;
            }
            String merged = PatchMerge.merge(existing, addition);
            java.io.FileOutputStream out = new java.io.FileOutputStream(target);
            try {
                out.write(merged.getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
            LogFile.write("webui", "已把自定义渠道写入 web profile patch");
        } catch (Throwable error) {
            LogFile.write("webui", "写入渠道配置失败：" + error.getMessage());
        }
    }

    private static String readAll(java.io.File file) throws java.io.IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
        } finally {
            in.close();
        }
        return new String(buffer.toByteArray(), "UTF-8");
    }

    void stop() {
        stopped = true;
        Process current = process;
        process = null;
        if (current != null) {
            try {
                current.destroy();
                if (current.isAlive()) {
                    current.destroyForcibly();
                }
            } catch (RuntimeException ignored) {
            }
        }
        url.set(null);
        LogFile.write("webui", "已停止 Web UI");
    }
}
