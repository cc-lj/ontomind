package com.ontomind.common.exception;

import org.apache.catalina.connector.ClientAbortException;

import java.io.IOException;

/**
 * 客户端连接中断判定工具。
 *
 * <p>Broken pipe / Connection reset 均表示客户端在服务端写完响应前主动断开
 * （关闭页面、点击停止生成、网络中断、网关/负载均衡超时等），属于正常现象而非服务端错误。
 * 调用方应据此做日志降噪（debug 级、不打印堆栈），避免 ERROR 刷屏掩盖真实故障。</p>
 */
public final class ClientAbortUtils {

    private ClientAbortUtils() {
    }

    /**
     * 递归判断异常（或其 cause 链）是否由客户端主动断开连接引起。
     */
    public static boolean isClientAbort(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof ClientAbortException) {
                return true;
            }
            if (cause instanceof IOException
                    && cause.getMessage() != null
                    && (cause.getMessage().contains("Broken pipe")
                        || cause.getMessage().contains("Connection reset")
                        || cause.getMessage().contains("Connection reset by peer"))) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }
}
