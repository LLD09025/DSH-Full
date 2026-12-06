package com.aifenduan.dshfull.runtime;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** 启动外部命令的抽象：真机用 Android ProcessBuilder，测试用 FakeProcessLauncher 回放 fixture。 */
public interface ProcessLauncher {

    LaunchedProcess launch(List<String> command, Map<String, String> environment) throws IOException;
}
