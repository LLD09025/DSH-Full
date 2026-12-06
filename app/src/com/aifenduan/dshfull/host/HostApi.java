package com.aifenduan.dshfull.host;

import java.util.Map;

/**
 * 宿主第二通道（Host API `host/1`）的 UI 侧抽象。
 *
 * <p>页面只依赖这个接口，真实实现由 task-19 的 HostApiClient 适配进来
 * （见 HostApiProvider）；在通道未就绪时返回 {@link HostApiException}，
 * 页面必须显式显示 unavailable，不能造假数据。</p>
 */
public interface HostApi {

    /** 握手文件已读到、连接可用。 */
    boolean isReady();

    /** 给状态栏用的一行描述（不含 token）。 */
    String describe();

    /**
     * 发一条 JSON-RPC 请求。
     *
     * @param method 如 {@code host/session/list}
     * @param params 该方法参数（auth 由真实实现注入）
     * @return result 对象
     */
    Map<String, Object> call(String method, Map<String, Object> params) throws HostApiException;
}
