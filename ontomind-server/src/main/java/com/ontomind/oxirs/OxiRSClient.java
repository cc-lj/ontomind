package com.ontomind.oxirs;

import com.google.protobuf.util.JsonFormat;
import com.ontomind.oxirs.grpc.*;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * High-level client for OxiRS reasoning engine gRPC service.
 * Wraps generated gRPC stubs with business-level methods and error handling.
 */
public class OxiRSClient {

    private static final Logger log = LoggerFactory.getLogger(OxiRSClient.class);
    private static final JsonFormat.Printer JSON_PRINTER = JsonFormat.printer().preservingProtoFieldNames();

    // gRPC deadlines to prevent indefinite hangs
    private static final long FORWARD_CHAIN_DEADLINE_SEC = 600;
    private static final long BACKWARD_CHAIN_DEADLINE_SEC = 5;
    private static final long INCREMENTAL_UPDATE_DEADLINE_SEC = 30;
    private static final long RULE_MGMT_DEADLINE_SEC = 10;
    private static final long HEALTH_CHECK_DEADLINE_SEC = 5;

    /** 服务端 gRPC frame 默认上限（未从 HealthCheck 拿到时回退到此契约值）。 */
    /** 服务端未上报 HealthCheck 时的兜底契约；与 OxiRS MAX_MESSAGE_BYTES(1GB) 对齐。 */
    private static final long DEFAULT_SERVER_MAX_MESSAGE_BYTES = 1024L * 1024 * 1024;

    private final OxiRSReasonerGrpc.OxiRSReasonerBlockingStub blockingStub;
    private final ManagedChannel channel;
    private final boolean enabled;

    /** 服务端通过 HealthCheck 上报的推理请求硬上限缓存（0=未上报/旧版服务端）。 */
    private volatile long serverMaxBaseTriples = 0;
    private volatile long serverMaxMessageBytes = 0;

    public OxiRSClient(ManagedChannel channel, boolean enabled) {
        this.channel = channel;
        this.enabled = enabled;
        this.blockingStub = enabled ? OxiRSReasonerGrpc.newBlockingStub(channel) : null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 服务端上报的 ForwardChain 单请求三元组上限（0=未上报）。 */
    public long serverMaxBaseTriples() { return serverMaxBaseTriples; }

    /** 服务端上报的 ForwardChain 单请求消息字节上限（0=未上报）。 */
    public long serverMaxMessageBytes() { return serverMaxMessageBytes; }

    // ============================================================
    // Forward Chain
    // ============================================================

    public ForwardChainResponse forwardChain(List<Triple> baseTriples, List<Rule> fcRules,
                                              int maxIterations, boolean incrementalMode,
                                              long maxBindingsPerRule) {
        return forwardChain(baseTriples, fcRules, maxIterations, incrementalMode,
                maxBindingsPerRule, FORWARD_CHAIN_DEADLINE_SEC);
    }

    /**
     * 前向链请求（可指定 deadline）。推理服务按「块大小/服务端能力」动态给超时，
     * 并与推理锁等待超时对齐（锁等待 ≥ deadline），避免锁超时先于 gRPC deadline 打断在途推理。
     */
    public ForwardChainResponse forwardChain(List<Triple> baseTriples, List<Rule> fcRules,
                                              int maxIterations, boolean incrementalMode,
                                              long maxBindingsPerRule, long deadlineSec) {
        checkEnabled("forwardChain");
        ForwardChainRequest.Builder builder = ForwardChainRequest.newBuilder()
                .addAllBaseTriples(baseTriples)
                .addAllFcRules(fcRules)
                .setMaxIterations(maxIterations > 0 ? maxIterations : 100)
                .setIncrementalMode(incrementalMode);
        if (maxBindingsPerRule > 0) {
            builder.setMaxBindingsPerRule(maxBindingsPerRule);
        }
        ForwardChainRequest request = builder.build();
        // 发送边界守卫：请求体超过服务端 frame 上限时拒绝发送并返回明确错误，而非让 gRPC 抛 OUT_OF_RANGE
        // 后静默兜底 Jena（丢失 builtin 语义）。上限优先取 healthCheck 上报值，未上报回退 1GB 契约默认。
        // 这是兜底防线：切块逻辑（ReasoningService 精确字节预算）应保证不触发；一旦触发说明切块漏了。
        long requestBytes = request.getSerializedSize();
        long maxBytes = serverMaxMessageBytes > 0 ? serverMaxMessageBytes : DEFAULT_SERVER_MAX_MESSAGE_BYTES;
        if (requestBytes > maxBytes) {
            log.warn("ForwardChain 请求 {} bytes 超服务端上限 {} bytes，拒绝发送（应提前切块）", requestBytes, maxBytes);
            return ForwardChainResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("request too large: " + requestBytes + " bytes > server limit " + maxBytes)
                    .build();
        }
        long effectiveDeadlineSec = deadlineSec > 0 ? deadlineSec : FORWARD_CHAIN_DEADLINE_SEC;
        try {
            ForwardChainResponse resp = blockingStub
                    .withDeadlineAfter(effectiveDeadlineSec, TimeUnit.SECONDS)
                    .forwardChain(request);
            log.debug("ForwardChain completed: iterations={}, inferred={}, perRuleInferred={}, elapsedMs={}",
                    resp.getIterations(), resp.getInferredTriplesCount(),
                    resp.getPerRuleInferredCount(), resp.getElapsedMs());
            return resp;
        } catch (StatusRuntimeException e) {
            log.warn("ForwardChain gRPC failed: {}", e.getMessage());
            return ForwardChainResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("gRPC error: " + e.getMessage())
                    .build();
        }
    }

    // ============================================================
    // Backward Chain
    // ============================================================

    public BackwardChainResponse backwardChain(List<String> goals, List<Triple> baseFacts,
                                                List<Rule> bcRules,
                                                int maxDepth, int timeoutMs) {
        checkEnabled("backwardChain");
        BackwardChainRequest.Builder builder = BackwardChainRequest.newBuilder()
                .addAllGoals(goals)
                .addAllBaseFacts(baseFacts)
                .addAllBcRules(bcRules)
                .setMaxDepth(maxDepth > 0 ? maxDepth : 10)
                .setTimeoutMs(timeoutMs > 0 ? timeoutMs : 500);
        try {
            BackwardChainResponse resp = blockingStub
                    .withDeadlineAfter(BACKWARD_CHAIN_DEADLINE_SEC, TimeUnit.SECONDS)
                    .backwardChain(builder.build());
            log.debug("BackwardChain completed: results={}, elapsedMs={}",
                    resp.getResultsCount(), resp.getElapsedMs());
            return resp;
        } catch (StatusRuntimeException e) {
            log.warn("BackwardChain gRPC failed: {}", e.getMessage());
            return BackwardChainResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("gRPC error: " + e.getMessage())
                    .build();
        }
    }

    // ============================================================
    // Incremental Update
    // ============================================================

    public IncrementalUpdateResponse incrementalAdd(List<Triple> triples, String graphUri) {
        return incrementalUpdate(IncrementalUpdateRequest.UpdateType.ADD, triples, graphUri);
    }

    public IncrementalUpdateResponse incrementalRemove(List<Triple> triples, String graphUri) {
        return incrementalUpdate(IncrementalUpdateRequest.UpdateType.REMOVE, triples, graphUri);
    }

    private IncrementalUpdateResponse incrementalUpdate(IncrementalUpdateRequest.UpdateType type,
                                                         List<Triple> triples, String graphUri) {
        checkEnabled("incrementalUpdate");
        IncrementalUpdateRequest request = IncrementalUpdateRequest.newBuilder()
                .setType(type)
                .addAllTriples(triples)
                .setGraphUri(graphUri != null ? graphUri : "")
                .build();
        try {
            IncrementalUpdateResponse resp = blockingStub
                    .withDeadlineAfter(INCREMENTAL_UPDATE_DEADLINE_SEC, TimeUnit.SECONDS)
                    .incrementalUpdate(request);
            log.debug("IncrementalUpdate({}) completed: fcInferred={}, bcAffected={}, elapsedMs={}",
                    type, resp.getFcInferredCount(), resp.getBcRulesAffected(), resp.getElapsedMs());
            return resp;
        } catch (StatusRuntimeException e) {
            log.warn("IncrementalUpdate gRPC failed: {}", e.getMessage());
            return IncrementalUpdateResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("gRPC error: " + e.getMessage())
                    .build();
        }
    }

    // ============================================================
    // Rule Management
    // ============================================================

    public RegisterRulesResponse registerRules(List<Rule> rules, String graphUri) {
        checkEnabled("registerRules");
        RegisterRulesRequest request = RegisterRulesRequest.newBuilder()
                .addAllRules(rules)
                .setGraphUri(graphUri != null ? graphUri : "")
                .build();
        try {
            RegisterRulesResponse resp = blockingStub
                    .withDeadlineAfter(RULE_MGMT_DEADLINE_SEC, TimeUnit.SECONDS)
                    .registerRules(request);
            log.info("Registered {} rules to OxiRS", resp.getRegisteredCount());
            return resp;
        } catch (StatusRuntimeException e) {
            log.warn("RegisterRules gRPC failed: {}", e.getMessage());
            return RegisterRulesResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("gRPC error: " + e.getMessage())
                    .build();
        }
    }

    public RemoveRulesResponse removeRules(List<String> ruleIds, String graphUri) {
        checkEnabled("removeRules");
        RemoveRulesRequest request = RemoveRulesRequest.newBuilder()
                .addAllRuleIds(ruleIds)
                .setGraphUri(graphUri != null ? graphUri : "")
                .build();
        try {
            RemoveRulesResponse resp = blockingStub
                    .withDeadlineAfter(RULE_MGMT_DEADLINE_SEC, TimeUnit.SECONDS)
                    .removeRules(request);
            log.info("Removed {} rules from OxiRS", resp.getRemovedCount());
            return resp;
        } catch (StatusRuntimeException e) {
            log.warn("RemoveRules gRPC failed: {}", e.getMessage());
            return RemoveRulesResponse.newBuilder()
                    .setSuccess(false)
                    .setErrorMessage("gRPC error: " + e.getMessage())
                    .build();
        }
    }

    // ============================================================
    // Health Check
    // ============================================================

    public HealthCheckResponse healthCheck() {
        if (!enabled) {
            return HealthCheckResponse.newBuilder().setHealthy(false).build();
        }
        try {
            HealthCheckResponse resp = blockingStub
                    .withDeadlineAfter(HEALTH_CHECK_DEADLINE_SEC, TimeUnit.SECONDS)
                    .healthCheck(HealthCheckRequest.getDefaultInstance());
            serverMaxBaseTriples = resp.getMaxBaseTriples();
            serverMaxMessageBytes = resp.getMaxMessageBytes();
            return resp;
        } catch (StatusRuntimeException e) {
            io.grpc.Status status = e.getStatus();
            String hint = status.getCode() == io.grpc.Status.Code.UNIMPLEMENTED
                    ? "（UNIMPLEMENTED 通常表示客户端与服务端 proto package 不一致，请核对两侧 oxirs.proto）"
                    : "";
            log.warn("OxiRS health check failed: code={}, description={}{}",
                    status.getCode(), status.getDescription(), hint);
            return HealthCheckResponse.newBuilder()
                    .setHealthy(false)
                    .build();
        }
    }

    // ============================================================
    // Lifecycle
    // ============================================================

    public void shutdown() {
        if (channel != null && !channel.isShutdown()) {
            try {
                channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
        }
    }

    private void checkEnabled(String method) {
        if (!enabled) {
            throw new IllegalStateException("OxiRS is disabled — " + method + " called but oxirs.enabled=false");
        }
    }
}
