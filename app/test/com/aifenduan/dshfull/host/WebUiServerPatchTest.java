package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;

/** patch 合并：必须产出合法 YAML（回归 dsh web 启动失败）。 */
public final class WebUiServerPatchTest {

    private WebUiServerPatchTest() {
    }

    private static final String ADD =
            "- id: llm-pi-ai\n  name: \"@deepseek-ai/dsh-llm-pi-ai\"\n";

    public static void run() {
        String emptyMerged = PatchMerge.merge("", ADD);
        TestSupport.check(!emptyMerged.contains("[]"), "空文件不残留 []");
        TestSupport.check(emptyMerged.startsWith("- id: llm-pi-ai"), "空文件直接写入条目");

        String placeholder = PatchMerge.merge("# patch layer\n[]\n", ADD);
        TestSupport.check(!placeholder.contains("[]"), "占位 [] 被清掉");
        TestSupport.check(!placeholder.contains("# patch layer"), "注释被清掉");
        TestSupport.check(placeholder.startsWith("- id: llm-pi-ai"), "占位文件写入条目");

        String existing = PatchMerge.merge("- id: other\n  name: x\n", ADD);
        TestSupport.check(existing.contains("- id: other"), "保留原有条目");
        TestSupport.check(existing.contains("- id: llm-pi-ai"), "追加新条目");
        TestSupport.check(existing.indexOf("- id: other") < existing.indexOf("- id: llm-pi-ai"),
                "原有条目在前");

        String nullMerged = PatchMerge.merge(null, ADD);
        TestSupport.check(nullMerged.startsWith("- id: llm-pi-ai"), "null 也能处理");
    }
}
