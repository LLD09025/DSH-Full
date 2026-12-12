package com.aifenduan.dshfull.host;

/**
 * 合并 profile 的 cordis patch 层。纯字符串逻辑，不依赖 Android，便于单元测试。
 *
 * <p>坑：profile 模板里的 {@code []} 是「空数组」标记，直接和条目拼接会变成非法 YAML，
 * 上游启动时会直接拒绝（实测报 "failed to parse overlay"）。这里把注释与 {@code []} 清掉。</p>
 */
final class PatchMerge {

    private PatchMerge() {
    }

    static String merge(String existing, String addition) {
        String add = addition == null ? "" : addition;
        StringBuilder entries = new StringBuilder();
        if (existing != null) {
            for (String line : existing.split("\n", -1)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.equals("[]")) continue;
                entries.append(line).append('\n');
            }
        }
        String body = entries.length() == 0 ? add : entries + add;
        body = body.replace("\r\n", "\n");
        if (!body.endsWith("\n")) body = body + "\n";
        return body;
    }
}
