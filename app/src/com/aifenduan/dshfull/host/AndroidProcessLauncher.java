package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.runtime.LaunchedProcess;
import com.aifenduan.dshfull.runtime.ProcessLauncher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

/**
 * 真机实现：用 ProcessBuilder 拉起运行时 payload 里的可执行文件。
 *
 * <p>stdout 只交给 SDK 通道；stderr 由 RuntimeManager 持续读走（诊断用）。
 * 不做任何跨 App 跳转或 Intent 调用。</p>
 */
public final class AndroidProcessLauncher implements ProcessLauncher {

    @Override
    public LaunchedProcess launch(List<String> command, Map<String, String> environment)
            throws IOException {
        if (command == null || command.isEmpty()) {
            throw new IOException("启动命令为空");
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        if (environment != null) {
            builder.environment().putAll(environment);
        }
        Process process = builder.start();
        return new AndroidLaunchedProcess(process);
    }

    private static final class AndroidLaunchedProcess implements LaunchedProcess {
        private final Process process;

        AndroidLaunchedProcess(Process process) {
            this.process = process;
        }

        @Override
        public InputStream stdout() {
            return process.getInputStream();
        }

        @Override
        public OutputStream stdin() {
            return process.getOutputStream();
        }

        @Override
        public InputStream stderr() {
            return process.getErrorStream();
        }

        @Override
        public boolean isAlive() {
            // Process.isAlive() 是 API 26+；minSdk 24 用 exitValue 探测
            try {
                process.exitValue();
                return false;
            } catch (IllegalThreadStateException stillRunning) {
                return true;
            }
        }

        @Override
        public void destroy() {
            try {
                process.destroy();
            } catch (RuntimeException ignored) {
                // 已退出
            }
        }
    }
}
