package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;

/** ProviderPatch：中转站/自建网关的 patch 生成规则。 */
public final class ProviderPatchTest {

    private ProviderPatchTest() {
    }

    public static void run() {
        TestSupport.check(ProviderPatch.build("x", "m", "", "REF") == null, "空 baseURL 不生成 patch");
        TestSupport.check(ProviderPatch.build("x", "m", null, "REF") == null, "null baseURL 不生成 patch");

        String text = ProviderPatch.build("My Relay", "gpt-4o-mini",
                "https://relay.example.com/v1", "MY_RELAY_API_KEY");
        TestSupport.check(text != null, "有 baseURL 生成 patch");
        TestSupport.check(text.contains("baseURL: https://relay.example.com/v1"), "patch 写入 baseURL");
        TestSupport.check(text.contains("apiKeyEnv: MY_RELAY_API_KEY"), "patch 只写 ref 名");
        TestSupport.check(text.contains("my-relay:"), "provider id 安全化");
        TestSupport.check(text.contains("- id: gpt-4o-mini"), "patch 写入模型");
        TestSupport.check(text.contains("api: openai-completions"), "OpenAI 兼容协议");
        TestSupport.check(!text.toLowerCase().contains("sk-"), "patch 不含密钥");
    }
}
