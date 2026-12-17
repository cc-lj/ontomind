package com.ontomind.ha.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手动切主信号客户端：server 把「切换请求」写进 k8s ConfigMap {@code ha-failover-request}，
 * 由 failover 控制器（有 k8s RBAC）每轮 poll 读取后执行翻转。
 *
 * <p>这是 server 对 k8s API 的<b>唯一</b>触点——只写一个 namespaced ConfigMap（merge-patch），
 * 不 scale / 不 patch StatefulSet / 不碰 Lease，切主动作仍在控制器手里。相对设计 §6.4.1 的
 * 「server 不直连 k8s API」做了一处克制的放宽：给 server 授予「写单个 ConfigMap」的最小权限，
 * 换取免给 bash 控制器加 HTTP sidecar / psql 的复杂度（见 deploy/k8s/README.md 已知局限）。</p>
 *
 * <p>仅在 k8s 部署生效（有 ServiceAccount token 文件）。compose 单机无主备，本类始终返回「不在 k8s」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class K8sFailoverSignalClient {

    private static final String SA_DIR = "/var/run/secrets/kubernetes.io/serviceaccount";
    private static final String CONFIGMAP_NAME = "ha-failover-request";

    private final ObjectMapper objectMapper;

    private volatile HttpClient httpClient;
    private volatile String namespace;
    private volatile String token;
    private volatile String apiBase;

    /** 是否运行在 k8s 内（有 ServiceAccount token 文件）。compose 单机返回 false。 */
    public boolean isInKubernetes() {
        return Files.isRegularFile(Path.of(SA_DIR, "token"));
    }

    /** 写切换请求信号（幂等：controller 按 nonce 去重）。非 k8s 环境直接抛异常，由上层拦成友好提示。 */
    public void writeFailoverRequest(String nonce, String triggeredBy) {
        ensureInitialized();

        Map<String, String> data = Map.of(
                "request", nonce,
                "triggeredBy", triggeredBy == null ? "" : triggeredBy,
                "requestedAt", LocalDateTime.now().toString()
        );

        String patchBody = toJson(Map.of("data", data));
        int status = send("PATCH", configMapPath(), patchBody, "application/merge-patch+json", true);

        // ConfigMap 若尚未被 apply（未走 deploy/k8s/60-failover.yaml），补一个 create 兜底
        if (status == 404) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("name", CONFIGMAP_NAME);
            metadata.put("namespace", namespace);
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("apiVersion", "v1");
            cm.put("kind", "ConfigMap");
            cm.put("metadata", metadata);
            cm.put("data", data);
            send("POST", "/api/v1/namespaces/" + namespace + "/configmaps", toJson(cm), "application/json", false);
        }
    }

    private String configMapPath() {
        return "/api/v1/namespaces/" + namespace + "/configmaps/" + CONFIGMAP_NAME;
    }

    /** 发送请求；返回 HTTP 状态码。失败抛 {@link IllegalStateException}，由上层写 FAILED 历史。 */
    private int send(String method, String path, String body, String contentType, boolean tolerateNotFound) {
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(apiBase + path))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", contentType)
                    .timeout(Duration.ofSeconds(15));
            if ("POST".equals(method)) {
                rb.POST(HttpRequest.BodyPublishers.ofString(body));
            } else {
                rb.method(method, HttpRequest.BodyPublishers.ofString(body));
            }
            HttpResponse<String> resp = httpClient.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            int status = resp.statusCode();
            if (status >= 200 && status < 300) {
                return status;
            }
            if (tolerateNotFound && status == 404) {
                return status;
            }
            throw new IllegalStateException("k8s API 返回 " + status + ": " + truncate(resp.body()));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("写切换信号 ConfigMap 失败: " + e.getMessage(), e);
        }
    }

    /** 懒初始化：读 SA token / namespace / ca.crt，构建信任集群 CA 的 HttpClient。 */
    private void ensureInitialized() {
        if (httpClient != null) {
            return;
        }
        synchronized (this) {
            if (httpClient != null) {
                return;
            }
            try {
                token = Files.readString(Path.of(SA_DIR, "token")).trim();
                namespace = Files.readString(Path.of(SA_DIR, "namespace")).trim();
                // 用集群内 DNS 短名（apiserver 证书 SAN 必含 kubernetes.default.svc），
                // 比 KUBERNETES_SERVICE_HOST（ClusterIP）更稳：托管集群未必把该 IP 写进证书 SAN。
                apiBase = "https://kubernetes.default.svc:443";

                byte[] ca = Files.readAllBytes(Path.of(SA_DIR, "ca.crt"));
                SSLContext sslContext = buildSslContext(ca);
                httpClient = HttpClient.newBuilder()
                        .sslContext(sslContext)
                        .connectTimeout(Duration.ofSeconds(10))
                        .version(HttpClient.Version.HTTP_1_1)
                        .build();
                log.info("k8s failover 信号客户端就绪: namespace={}, api={}", namespace, apiBase);
            } catch (Exception e) {
                throw new IllegalStateException("初始化 k8s 信号客户端失败: " + e.getMessage(), e);
            }
        }
    }

    private SSLContext buildSslContext(byte[] caPem) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        var certs = cf.generateCertificates(new ByteArrayInputStream(caPem));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        for (var cert : certs) {
            ks.setCertificateEntry("k8s-ca-" + i++, cert);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("序列化切换信号失败: " + e.getMessage(), e);
        }
    }

    private String truncate(String s) {
        return s == null ? "" : (s.length() > 300 ? s.substring(0, 300) : s);
    }
}
