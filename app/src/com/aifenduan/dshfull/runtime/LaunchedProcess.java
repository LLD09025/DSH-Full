package com.aifenduan.dshfull.runtime;

import java.io.InputStream;
import java.io.OutputStream;

/** 一个已启动的运行时进程的三个流与生命周期。 */
public interface LaunchedProcess {

    /** runtime → client 的 stdout（只应该是 JSON-RPC 帧）。 */
    InputStream stdout();

    /** client → runtime 的 stdin。 */
    OutputStream stdin();

    /** 诊断用 stderr；调用方负责持续读走，避免管道堵死。 */
    InputStream stderr();

    boolean isAlive();

    /** 强制结束进程；幂等。 */
    void destroy();
}
