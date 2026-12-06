package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.hostapi.HostApiClient;

import java.util.Map;

/**
 * 把 task-19 的 {@link HostApiClient} 适配成 UI 侧 {@link HostApi}。
 *
 * <p>两个包的异常语义一致（host/1 错误码 + data.kind/service），适配只做类型转换与
 * "本地连接态错误 → UNAVAILABLE" 的归一化，页面因此只需要一种错误文案逻辑。</p>
 */
public final class HostApiClientAdapter implements HostApi {

    private final HostApiClient client;

    public HostApiClientAdapter(HostApiClient client) {
        this.client = client;
    }

    public HostApiClient client() {
        return client;
    }

    @Override
    public boolean isReady() {
        return client != null && client.isReady();
    }

    @Override
    public String describe() {
        if (client == null) {
            return "Host 通道未初始化";
        }
        return client.statusLine();
    }

    @Override
    public Map<String, Object> call(String method, Map<String, Object> params) throws HostApiException {
        if (client == null) {
            throw new HostApiException(HostApiException.UNAVAILABLE, "Host 通道未初始化",
                    "unavailable", "host", false);
        }
        try {
            return client.call(method, params);
        } catch (com.aifenduan.dshfull.hostapi.HostApiException error) {
            throw translate(error);
        }
    }

    private static HostApiException translate(com.aifenduan.dshfull.hostapi.HostApiException error) {
        String kind = null;
        String service = null;
        Object data = error.data();
        if (data instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) data;
            Object kindValue = map.get("kind");
            if (kindValue instanceof String) {
                kind = (String) kindValue;
            }
            Object serviceValue = map.get("service");
            if (serviceValue instanceof String) {
                service = (String) serviceValue;
            }
        }
        int code = error.code();
        // 本地连接态（未连接/断开/超时/握手缺失）统一成 UNAVAILABLE，页面只说"通道不可用"
        if (code <= -33000) {
            code = HostApiException.UNAVAILABLE;
            if (kind == null) {
                kind = "unavailable";
            }
        }
        return new HostApiException(code, error.describe(), kind, service, error.retryable());
    }
}
