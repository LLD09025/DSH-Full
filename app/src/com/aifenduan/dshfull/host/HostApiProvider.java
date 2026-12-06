package com.aifenduan.dshfull.host;

import java.util.Map;

/**
 * Host API 实现的持有者：UI 通过它拿到当前通道。
 *
 * <p>默认是"未连接"实现；task-19 的 HostApiClient 就绪后由其在 {@code DshApp}
 * 或 RuntimeManager 里调用 {@link #install(HostApi)} 换掉默认实现。页面在拿到
 * 不可用错误时显示真实原因，而不是空列表冒充"没有会话"。</p>
 */
public final class HostApiProvider {

    private static volatile HostApi current = new UnavailableHostApi("Host 通道尚未初始化");

    private HostApiProvider() {
    }

    public static HostApi get() {
        return current;
    }

    public static boolean isReady() {
        return current.isReady();
    }

    public static void install(HostApi api) {
        current = api == null ? new UnavailableHostApi("Host 通道尚未初始化") : api;
    }

    /** 测试用：恢复未连接状态。 */
    public static void reset() {
        current = new UnavailableHostApi("Host 通道尚未初始化");
    }

    /** 通道未连接/已断开时的实现：所有调用都抛结构化 unavailable。 */
    public static final class UnavailableHostApi implements HostApi {
        private final String reason;

        public UnavailableHostApi(String reason) {
            this.reason = reason;
        }

        @Override
        public boolean isReady() {
            return false;
        }

        @Override
        public String describe() {
            return reason == null ? "Host 通道不可用" : reason;
        }

        @Override
        public Map<String, Object> call(String method, Map<String, Object> params) throws HostApiException {
            throw new HostApiException(HostApiException.UNAVAILABLE,
                    "Host 通道不可用：" + (reason == null ? "未连接" : reason), "unavailable", "host", false);
        }
    }
}
