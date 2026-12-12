package com.aifenduan.dshfull.host;

import android.content.Context;

/**
 * 进程内常驻的 Web UI 服务：开机/进入前台时预热，打开界面即可秒进，
 * 不必每次等 node 冷启动。
 */
final class WebUiHolder {

    private static final Object LOCK = new Object();
    private static WebUiServer server;
    private static volatile String url;
    private static volatile String error;
    private static volatile boolean starting;

    private WebUiHolder() {
    }

    /** 预热：已在启动或已就绪时直接返回。 */
    static void warm(Context context) {
        final Context app = context.getApplicationContext();
        synchronized (LOCK) {
            if (url != null || starting) return;
            starting = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    WebUiServer instance = new WebUiServer(new FilePayloadProvider(app));
                    String ready = instance.start(90_000L);
                    synchronized (LOCK) {
                        server = instance;
                        url = ready;
                        error = ready == null ? (instance.error() == null ? "启动超时" : instance.error()) : null;
                        starting = false;
                    }
                    LogFile.write("webui", ready == null ? "预热失败：" + error : "预热就绪：" + ready);
                } catch (Throwable failure) {
                    synchronized (LOCK) {
                        error = String.valueOf(failure.getMessage());
                        starting = false;
                    }
                    LogFile.write("webui", "预热异常：" + error);
                }
            }
        }, "dsh-web-warm").start();
    }

    /** Web 进程是否还活着（用于前台自愈）。 */
    static boolean alive() {
        WebUiServer current = server;
        return current != null && current.isAlive();
    }

    static String url() {
        return url;
    }

    static String error() {
        return error;
    }

    static boolean starting() {
        return starting;
    }

    /** 清空失败状态（运行时刚装好、或用户点重试时）。 */
    static void reset() {
        synchronized (LOCK) {
            if (server != null && url == null) {
                server.stop();
                server = null;
            }
            error = null;
            starting = false;
        }
    }

    static void stop() {
        synchronized (LOCK) {
            if (server != null) server.stop();
            server = null;
            url = null;
            starting = false;
        }
    }
}
