package com.aifenduan.dshfull.runtime;

import java.util.List;
import java.util.Map;

/**
 * 运行时 payload 的来源抽象（真正的下载/解压/校验在 runtime-host.md 与后续任务里）。
 *
 * <p>App 骨架只关心：装好了没有、目录在哪、怎么启动。这样 500MB 的 Node+DSH 运行时
 * 不必塞进 APK，也不会把安装逻辑耦合进 UI。</p>
 */
public interface PayloadProvider {

    /** payload 是否已就位（标记清单 + 可执行文件都在）。 */
    boolean isInstalled();

    /** payload 根目录（绝对路径）。 */
    String runtimeDir();

    /** 启动命令；未安装时不会被调用。 */
    List<String> launchCommand();

    /** 额外环境变量（DSH_HOME、时区、locale 等）。 */
    Map<String, String> environment();
}
