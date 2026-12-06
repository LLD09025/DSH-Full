package com.aifenduan.dshfull.host;

import com.aifenduan.dshfull.TestSupport;

/** Pure-Java task-17 test entrypoint, isolated from parallel installer tests. */
public final class ProotLaunchPlanTestMain {
    private ProotLaunchPlanTestMain() {}

    public static void main(String[] args) throws Exception {
        ProotLaunchPlanTest.run();
        if (TestSupport.failures != 0) {
            System.out.println("FAIL · " + TestSupport.failures + " 项失败");
            System.exit(1);
        }
        System.out.println("PASS · proot command/environment " + TestSupport.checks + " 项检查通过");
    }
}
