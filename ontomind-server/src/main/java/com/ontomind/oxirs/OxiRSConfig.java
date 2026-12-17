package com.ontomind.oxirs;

import com.ontomind.oxirs.grpc.HealthCheckResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OxiRSConfig {

    private static final Logger log = LoggerFactory.getLogger(OxiRSConfig.class);

    @Value("${oxirs.enabled:true}")
    private boolean enabled;

    @Value("${oxirs.grpc.host:localhost}")
    private String grpcHost;

    @Value("${oxirs.grpc.port:50051}")
    private int grpcPort;

    // 1GB：与 OxiRS 端 MAX_MESSAGE_BYTES 对齐，允许数百 MB 分量单发。
    @Value("${oxirs.grpc.max-inbound-message-size:1073741824}")
    private int maxInboundMessageSize;

    @Bean
    public ManagedChannel oxirsManagedChannel() {
        if (!enabled) {
            log.info("OxiRS is disabled — creating no-op channel");
            return ManagedChannelBuilder.forAddress("localhost", 50051)
                    .maxInboundMessageSize(maxInboundMessageSize)
                    .build();
        }
        log.info("OxiRS gRPC channel configured: {}:{}", grpcHost, grpcPort);
        return ManagedChannelBuilder.forAddress(grpcHost, grpcPort)
                .maxInboundMessageSize(maxInboundMessageSize)
                .usePlaintext()
                // 长推理（forwardChain 最长 600s，见 OxiRSClient.FORWARD_CHAIN_DEADLINE_SEC）期间，
                // OxiRS 单线程 tokio 被 CPU 计算占满，无法应答 keepalive 探活。把 keepAliveTimeout
                // 放宽到超过 FC deadline，避免长计算在 ~3 分钟时被误判为连接已死（"Keepalive failed"）。
                .keepAliveTime(60, java.util.concurrent.TimeUnit.SECONDS)
                .keepAliveTimeout(660, java.util.concurrent.TimeUnit.SECONDS)
                .keepAliveWithoutCalls(true)
                .build();
    }

    @Bean
    public OxiRSClient oxirsClient(ManagedChannel oxirsManagedChannel) {
        return new OxiRSClient(oxirsManagedChannel, enabled);
    }

    @Bean
    public QueryStatsCollector queryStatsCollector() {
        return new QueryStatsCollector(3600000); // 1 hour window
    }

    @Bean
    public RulePromotionScheduler rulePromotionScheduler(QueryStatsCollector statsCollector,
                                                          OxiRSClient oxirsClient) {
        return new RulePromotionScheduler(statsCollector, oxirsClient);
    }

    /**
     * 启动时对 OxiRS 做健康探活（重试 3 次），尽早暴露服务不可用或 gRPC 协议契约错位
     * （如两侧 proto package 不一致导致的 UNIMPLEMENTED），避免直到实例化 step5 才报错。
     * 重试间隔用于容忍 OxiRS 容器与 server 同时启动时的竞态。
     */
    @Bean
    public ApplicationRunner oxirsStartupHealthProbe(OxiRSClient oxirsClient) {
        return args -> {
            if (!enabled) {
                log.info("OxiRS 未启用（oxirs.enabled=false），跳过启动健康探活");
                return;
            }
            HealthCheckResponse resp = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                resp = oxirsClient.healthCheck();
                if (resp.getHealthy()) {
                    log.info("OxiRS 启动健康探活成功（第 {} 次）: version={}, fcRules={}, bcRules={}, facts={}",
                            attempt, resp.getVersion(), resp.getFcRulesCount(),
                            resp.getBcRulesCount(), resp.getFactCount());
                    return;
                }
                if (attempt < 3) {
                    try {
                        Thread.sleep(2000); // 等待 OxiRS 容器就绪
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            log.warn("OxiRS 启动健康探活失败（已重试 3 次）：推理引擎不可用，SWRL 推理将兜底到 Jena GenericRuleReasoner。"
                    + " 请检查：1) OxiRS 服务是否已启动；2) oxirs.grpc.host/port 配置；"
                    + " 3) 客户端 proto package 是否与服务端一致（当前应为 'oxirs'，"
                    + " 若日志出现 UNIMPLEMENTED 即为两侧 package 不一致）。");
        };
    }
}
