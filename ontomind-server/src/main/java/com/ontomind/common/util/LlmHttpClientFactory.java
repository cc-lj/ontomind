package com.ontomind.common.util;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.http.HttpClient;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;

/**
 * LLM 直连调用的 HttpClient 工厂。
 *
 * 「模型管理」里供应商可勾选「忽略 HTTPS 证书校验」（私有化部署自签名证书场景）。
 * 该开关原先只作用于 /test 与 /proxy-chat 两个入口（ModelConfigServiceImpl 内），
 * 其余直连 LLM 的调用点（语义发现、本体抽取、SWRL 补全、实例化、文件转 MD/OCR 等）
 * 各自 new 了一个共享 HttpClient，导致开关在这些场景失效（PKIX / Connection error）。
 *
 * 统一收敛到这里，按 provider 的 ignoreSslErrors 选择对应客户端，避免各处重复实现。
 */
public final class LlmHttpClientFactory {

    private LlmHttpClientFactory() {}

    /** 正常校验证书的共享客户端（默认，安全） */
    private static final HttpClient SHARED = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .version(HttpClient.Version.HTTP_1_1)  // 使用 HTTP/1.1 避免大请求/自签名代理的兼容性问题
            .build();

    /** 跳过证书与主机名校验的客户端（仅用于开启 ignoreSslErrors 的供应商） */
    private static final HttpClient INSECURE = buildInsecure();

    private static HttpClient buildInsecure() {
        try {
            TrustManager trustAll = new X509TrustManager() {
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{ trustAll }, new SecureRandom());
            SSLParameters params = new SSLParameters();
            params.setEndpointIdentificationAlgorithm(null);  // 关闭主机名校验，兼容 IP 直连的自签名证书
            return HttpClient.newBuilder()
                    .sslContext(ctx)
                    .sslParameters(params)
                    .connectTimeout(Duration.ofSeconds(30))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .version(HttpClient.Version.HTTP_1_1)
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("构建忽略证书校验的 HTTP 客户端失败", e);
        }
    }

    /** 按供应商是否开启「忽略 HTTPS 证书校验」选择对应客户端 */
    public static HttpClient clientFor(Boolean ignoreSslErrors) {
        return Boolean.TRUE.equals(ignoreSslErrors) ? INSECURE : SHARED;
    }
}
