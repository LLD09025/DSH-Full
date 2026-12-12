package com.aifenduan.dshfull;

import com.aifenduan.dshfull.host.FirstRunTest;
import com.aifenduan.dshfull.host.HostApiExtTest;
import com.aifenduan.dshfull.host.UpdateCheckerTest;
import com.aifenduan.dshfull.host.WebUiServerPatchTest;
import com.aifenduan.dshfull.host.ProviderPatchTest;
import com.aifenduan.dshfull.host.ProotLaunchPlanTest;
import com.aifenduan.dshfull.hostapi.HostApiClientTest;
import com.aifenduan.dshfull.hostapi.HostHandshakeTest;
import com.aifenduan.dshfull.runtime.RuntimeInstallerTest;
import com.aifenduan.dshfull.runtime.RuntimeManagerTest;
import com.aifenduan.dshfull.sdk.SdkJsonRpcClientTest;

/**
 * 单元式 main 入口（不依赖 JUnit / Gradle）。
 *
 * 用法：java -cp build/test-classes com.aifenduan.dshfull.TestMain
 * 退出码：0 = 全通过，1 = 有失败。
 */
public final class TestMain {

    private TestMain() {
    }

    public static void main(String[] args) {
        System.out.println("DSH 完整版 · 宿主骨架测试（fixtures 来自 dsh-full-probe 真实帧）");
        System.out.println("fixtures: " + TestSupport.fixturesDir().getAbsolutePath());
        try {
            SdkJsonRpcClientTest.run();
            RuntimeManagerTest.run();
            RuntimeInstallerTest.run();
            ProotLaunchPlanTest.run();
            FirstRunTest.run();
            HostApiExtTest.run();
            ProviderPatchTest.run();
            UpdateCheckerTest.run();
            WebUiServerPatchTest.run();
            HostHandshakeTest.run();
            HostApiClientTest.run();
        } catch (Throwable error) {
            System.out.println();
            System.out.println("!! 测试执行中断：" + error);
            error.printStackTrace(System.out);
            TestSupport.failures++;
        }
        int failures = TestSupport.failures;
        System.out.println();
        if (failures == 0) {
            System.out.println("PASS · " + TestSupport.checks + " 项检查全部通过");
            System.exit(0);
        } else {
            System.out.println("FAIL · " + TestSupport.checks + " 项检查，" + failures + " 项失败");
            System.exit(1);
        }
    }
}
