package com.aifenduan.dshfull.runtime;

import com.aifenduan.dshfull.TestSupport;
import com.aifenduan.dshfull.sdk.SdkEvents;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** RuntimeManager 状态机 + FakeProcessLauncher 的 JVM 测试。 */
public final class RuntimeManagerTest {

    private RuntimeManagerTest() {
    }

    public static void run() throws Exception {
        System.out.println();
        System.out.println("== RuntimeManager 状态机（FakeProcessLauncher + 真实帧） ==");
        testNotInstalled();
        testHappyPath();
        testInitializeError();
        testInstallFlow();
    }

    private static void testNotInstalled() throws Exception {
        FakePayloadProvider payload = new FakePayloadProvider(false);
        RuntimeManager manager = new RuntimeManager(payload, new FakeProcessLauncher(false));
        manager.refresh();
        TestSupport.eq("not-installed", manager.state().wire(), "状态机：未安装 → not-installed");
        manager.start(new RuntimeManager.LaunchOptions("deepseek-official", "deepseek-chat", "/tmp/ws"));
        Thread.sleep(200);
        TestSupport.eq("not-installed", manager.state().wire(), "状态机：未安装时 start 不假装启动");
        manager.shutdown();
    }

    private static void testHappyPath() throws Exception {
        FakePayloadProvider payload = new FakePayloadProvider(true);
        RuntimeManager manager = new RuntimeManager(payload, new FakeProcessLauncher(false));
        final List<String> states = new CopyOnWriteArrayList<String>();
        final CountDownLatch assistant = new CountDownLatch(1);
        final AtomicReference<String> assistantText = new AtomicReference<String>();
        manager.addListener(new RuntimeManager.Listener() {
            @Override
            public void onStateChanged(RuntimeManager.State state, String detail) {
                states.add(state.wire());
            }

            @Override
            public void onSessionEvent(SdkEvents.Event event) {
                if (event.assistantText != null) {
                    assistantText.set(event.assistantText);
                    assistant.countDown();
                }
            }
        });
        manager.refresh();
        TestSupport.eq("stopped", manager.state().wire(), "状态机：已安装 → stopped");

        manager.start(new RuntimeManager.LaunchOptions("deepseek-official", "deepseek-chat", "/tmp/ws"));
        TestSupport.check(awaitState(manager, RuntimeManager.State.READY, 5_000),
                "状态机：start → starting → ready");
        TestSupport.check(states.contains("starting"), "状态机：经历过 starting");

        Map<String, Object> receipt = manager.sendQuery("请只回复三个字符：OK。");
        TestSupport.eq("prompt", receipt.get("kind"), "聊天：sendQuery 返回 prompt 回执");
        TestSupport.check(receipt.get("messageId") != null, "聊天：回执带 messageId");
        TestSupport.check(assistant.await(3, TimeUnit.SECONDS), "聊天：收到 assistant/message 事件");
        TestSupport.eq("OK", assistantText.get(), "聊天：助手文本是 OK");

        manager.stop();
        TestSupport.check(awaitState(manager, RuntimeManager.State.STOPPED, 5_000),
                "状态机：stop → stopped");
        TestSupport.check(states.contains("ready"), "状态机：经历过 ready");
        manager.shutdown();
    }

    private static void testInitializeError() throws Exception {
        FakePayloadProvider payload = new FakePayloadProvider(true);
        RuntimeManager manager = new RuntimeManager(payload, new FakeProcessLauncher(true));
        manager.refresh();
        manager.start(new RuntimeManager.LaunchOptions("fake", "fake-model", "/tmp/ws"));
        TestSupport.check(awaitState(manager, RuntimeManager.State.ERROR, 5_000),
                "状态机：initialize 失败 → error");
        TestSupport.check(manager.detail().contains("启动失败"),
                "状态机：error 详情说明是启动失败（" + manager.detail() + "）");
        manager.shutdown();
    }

    private static void testInstallFlow() throws Exception {
        final FakePayloadProvider payload = new FakePayloadProvider(false);
        RuntimeManager manager = new RuntimeManager(payload, new FakeProcessLauncher(false));
        manager.refresh();
        TestSupport.eq("not-installed", manager.state().wire(), "安装：初始 not-installed");
        final AtomicBoolean installed = new AtomicBoolean(false);
        manager.install(new RuntimeManager.PayloadInstaller() {
            @Override
            public void install(RuntimeManager.Progress progress) {
                progress.report("解压 payload");
                payload.installed = true;
                installed.set(true);
            }
        });
        TestSupport.check(awaitState(manager, RuntimeManager.State.STOPPED, 5_000),
                "安装：成功 → stopped");
        TestSupport.check(installed.get(), "安装：安装器被调用");
        manager.shutdown();

        RuntimeManager failing = new RuntimeManager(new FakePayloadProvider(false),
                new FakeProcessLauncher(false));
        failing.refresh();
        failing.install(new RuntimeManager.PayloadInstaller() {
            @Override
            public void install(RuntimeManager.Progress progress) throws Exception {
                throw new java.io.IOException("磁盘空间不足");
            }
        });
        TestSupport.check(awaitState(failing, RuntimeManager.State.ERROR, 5_000),
                "安装：失败 → error");
        failing.shutdown();
    }

    // ---------------- 工具 ----------------

    private static boolean awaitState(RuntimeManager manager, RuntimeManager.State expected,
                                      long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (manager.state() == expected) {
                return true;
            }
            Thread.sleep(25);
        }
        return manager.state() == expected;
    }

    /** 假 payload：installed 可切换，启动命令是假的。 */
    static final class FakePayloadProvider implements PayloadProvider {
        volatile boolean installed;

        FakePayloadProvider(boolean installed) {
            this.installed = installed;
        }

        @Override
        public boolean isInstalled() {
            return installed;
        }

        @Override
        public String runtimeDir() {
            return "/tmp/fake-runtime";
        }

        @Override
        public List<String> launchCommand() {
            return java.util.Arrays.asList("fake-runtime", "--profile", "dsh-full");
        }

        @Override
        public Map<String, String> environment() {
            return java.util.Collections.emptyMap();
        }
    }
}
