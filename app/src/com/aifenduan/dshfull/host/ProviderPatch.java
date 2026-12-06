package com.aifenduan.dshfull.host;

/**
 * 生成自定义模型渠道的 cordis patch（OpenAI 兼容：中转站 / 自建网关 / 第三方 API）。
 *
 * <p>写进 {@code dsh-home/custom-provider.patch.yml}，启动时通过 {@code --patch} 交给运行时，
 * 由 {@code @deepseek-ai/dsh-llm-pi-ai} 按 openai-completions 协议调用。
 * 只写 provider 结构，密钥永远走 credentials 文件的 ref 名，不落在这里。</p>
 */
final class ProviderPatch {

    private ProviderPatch() {
    }

    /** provider 名做 YAML key 安全化：只留字母数字与 - _ 。 */
    static String safeId(String provider) {
        String value = provider == null ? "" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        value = value.replaceAll("[^a-z0-9_-]", "-");
        if (value.isEmpty()) value = "custom-relay";
        return value;
    }

    /** 生成 patch 文本；baseURL 为空时返回 null（表示用内置 DeepSeek 官方渠道）。 */
    static String build(String provider, String model, String baseUrl, String apiKeyRef) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            return null;
        }
        String id = safeId(provider);
        String url = baseUrl.trim();
        String modelId = model == null ? "" : model.trim();
        StringBuilder builder = new StringBuilder();
        builder.append("# 由 DSH 完整版生成：自定义 OpenAI 兼容渠道（中转站/自建网关）\n");
        builder.append("- id: llm-pi-ai\n");
        builder.append("  name: \"@deepseek-ai/dsh-llm-pi-ai\"\n");
        builder.append("  config:\n");
        builder.append("    providers:\n");
        builder.append("      ").append(id).append(":\n");
        builder.append("        displayName: 自定义渠道\n");
        builder.append("        api: openai-completions\n");
        builder.append("        baseURL: ").append(url).append('\n');
        builder.append("        apiKeyEnv: ").append(apiKeyRef).append('\n');
        builder.append("        models:\n");
        builder.append("          - id: ").append(modelId).append('\n');
        builder.append("            input: [text, image]\n");
        return builder.toString();
    }
}
