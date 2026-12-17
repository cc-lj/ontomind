package com.ontomind.instantiation.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.util.DbTypeUtil;
import com.ontomind.common.util.JdbcConnectionUtil;
import com.ontomind.common.util.LlmHttpClientFactory;
import com.ontomind.connector.model.DataSource;
import com.ontomind.connector.model.TableSchema;
import com.ontomind.connector.service.DataSourceService;
import com.ontomind.iam.InstanceGrantMaintainer;
import com.ontomind.instantiation.model.*;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.repository.TenantRepository;
import com.ontomind.instantiation.service.InstantiationService;
import com.ontomind.instantiation.service.PipelineExecutionLogService;
import com.ontomind.instantiation.service.PipelineJobRuntime;
import com.ontomind.instantiation.util.CompositeKeyUtil;
import com.ontomind.instantiation.util.DirectTripleLoader;
import com.ontomind.instantiation.util.GraphUriUtil;
import com.ontomind.instantiation.util.RmlEngineUtils;
import com.ontomind.instantiation.util.RmlRuleGenerator;
import com.ontomind.instantiation.util.SwrlDerivedProperties;
import com.ontomind.instantiation.util.TtlIriCorrector;
import com.ontomind.instantiation.util.TtlPostProcessor;
import com.ontomind.common.util.TtlSyntaxFixer;
import com.ontomind.modelconfig.model.ModelConfig;
import com.ontomind.modelconfig.model.ModelProvider;
import com.ontomind.modelconfig.model.ReasoningConfigUtil;
import com.ontomind.modelconfig.service.ModelConfigService;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.ontology.model.ObjectType;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.OverviewStatsService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.rule.model.BusinessRule;
import com.ontomind.rule.service.RuleService;
import com.ontomind.shacl.model.ShaclValidationResultDto;
import com.ontomind.shacl.service.ShaclValidationService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.Dataset;
import org.apache.jena.rdf.model.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.web.multipart.MultipartFile;

/**
 * 本体实例化服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InstantiationServiceImpl implements InstantiationService {

    private final InstantiationTaskRepository taskRepository;
    private final DataSourceService dataSourceService;
    private final OntologyService ontologyService;
    private final ReasoningService reasoningService;
    private final OverviewStatsService overviewStatsService;
    private final ModelConfigService modelConfigService;
    private final OntologyInstanceRepository instanceRepository;
    private final TenantRepository tenantRepository;
    private final ObjectMapper objectMapper;
    private final ShaclValidationService shaclValidationService;
    private final SystemConfigService systemConfigService;
    private final RuleService ruleService;
    private final InstanceGrantMaintainer instanceGrantMaintainer;
    private final PipelineExecutionLogService executionLogService;
    /** 作业生命周期持久化（tm_pipeline_async_job）：供服务重启后识别并收尾孤儿作业。 */
    private final JdbcTemplate jdbcTemplate;
    /** 作业 owner/心跳运行时：多活下区分「本机上一进程 / 其它节点仍在跑」。 */
    private final PipelineJobRuntime pipelineJobRuntime;

    /** Step5 异步任务的日志存储 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.List<java.util.Map<String, Object>>> step5JobLogs = new java.util.concurrent.ConcurrentHashMap<>();
    /** Step5 异步任务的状态存储 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.Map<String, Object>> step5JobStatus = new java.util.concurrent.ConcurrentHashMap<>();

    /** 取消请求标记：jobId → true 表示用户已请求停止该生成/加载作业。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> cancelRequests = new java.util.concurrent.ConcurrentHashMap<>();

    /** 正在运行的 RMLMapper / SDM-RDFizer 子进程（jobId → Process），取消时 destroyForcibly 兜底。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Process> runningSubprocesses = new java.util.concurrent.ConcurrentHashMap<>();

    /** 追加 Step5 日志 */
    private void appendStep5Log(String jobId, String level, String message) {
        // 约定：ReasoningService 批量装载排队/放行时用 "queued"/"processing" 级别同步作业状态，
        // 日志面板仍按 info 展示；其它调用方传的是 info/warn/success/error，不受影响。
        if ("queued".equals(level) || "processing".equals(level)) {
            java.util.Map<String, Object> st = step5JobStatus.get(jobId);
            // 已终态（如排队中被取消）就不再被迟到的排队日志改回非终态
            if (st != null && !isTerminalJobStatus(st.get("status"))) {
                st.put("status", level);
                st.put("message", message);
            }
            level = "info";
        }
        java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
        entry.put("timestamp", System.currentTimeMillis() / 1000.0);
        entry.put("level", level);
        entry.put("message", message);
        step5JobLogs.computeIfAbsent(jobId, k -> java.util.Collections.synchronizedList(new java.util.ArrayList<>())).add(entry);
        log.info("[Step5-{}] [{}] {}", jobId, level, message);
    }

    /** 追加一条手动一键执行的执行记录（定时/立即执行路径由调度器统一记录，避免重复）。 */
    private void appendRunExecutionLog(String taskId, LocalDateTime startedAt, String status,
                                       String jobId, long triplesCount, String errorMessage) {
        executionLogService.append(taskId, java.util.UUID.randomUUID().toString(), startedAt,
                LocalDateTime.now(), status, jobId, triplesCount, errorMessage);
    }

    /**
     * 同图已有后台推理物化（通常是查询热路径触发）时，Step3 不重复触发，但日志窗口不能空着：
     * 挂接推理日志监听，把后台物化的 SWRL 进度/规则命中/汇总实时转发进 Step3 日志，
     * 并等待在途物化结束再收尾（与主动触发路径一样，都是同一个 ASYNC_EXECUTOR 线程长期占用）。
     */
    private void awaitBackgroundReasoning(String jobId, String tenantId, String graphUri) {
        appendStep5Log(jobId, "info",
                "推理物化已在进行中（查询触发的后台任务），已挂接其日志，实时同步 SWRL 执行过程...");
        long waitStart = System.currentTimeMillis();
        long lastHeartbeat = waitStart;
        try (AutoCloseable handle = reasoningService.attachMaterializeLogListener(tenantId, graphUri,
                (lvl, msg) -> appendStep5Log(jobId, lvl, msg))) {
            // 上限 6h：与主动触发路径一致（无硬超时），仅防「在途标记异常残留」把 worker 永久占住
            while (reasoningService.isReasoningMaterializing(tenantId, graphUri)
                    && System.currentTimeMillis() - waitStart < 6L * 60 * 60 * 1000
                    && !isCancelled(jobId)) {
                Thread.sleep(2000L);
                long now = System.currentTimeMillis();
                if (now - lastHeartbeat >= 30_000L) {
                    lastHeartbeat = now;
                    appendStep5Log(jobId, "info",
                            "SWRL 后台推理仍在执行（已等待 " + ((now - waitStart) / 1000) + "s）...");
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            appendStep5Log(jobId, "warn", "等待后台推理时被中断，日志同步提前结束");
        } catch (Exception e) {
            log.warn("[Step3-{}] 挂接后台推理日志失败: {}", jobId, e.getMessage());
        }
        if (reasoningService.isReasoningMaterializing(tenantId, graphUri)) {
            appendStep5Log(jobId, "warn",
                    "日志同步结束，但后台推理物化仍在继续（"
                            + (isCancelled(jobId) ? "任务已取消" : "等待超过 6 小时") + "）");
        } else {
            appendStep5Log(jobId, "info", "后台推理物化已结束，SWRL 日志同步完成");
        }
    }

    /** 作业被用户主动取消时抛出，用于在 worker 线程的 catch 里与「失败」区分，标记为 cancelled 而非 failed。 */
    private static final class JobCancelledException extends RuntimeException {
        JobCancelledException(String message) { super(message); }
    }

    /** 作业是否已被请求取消。 */
    private boolean isCancelled(String jobId) {
        return Boolean.TRUE.equals(cancelRequests.get(jobId));
    }

    /** 在长流程关键检查点调用：已取消则抛 JobCancelledException 终止 worker。 */
    private void checkCancelled(String jobId) {
        if (isCancelled(jobId)) {
            throw new JobCancelledException("任务已取消");
        }
    }

    /** 将作业状态置为 cancelled（终态，幂等），供轮询/SSE 识别停止。 */
    private void markCancelled(String jobId, String message) {
        java.util.Map<String, Object> status = step5JobStatus.get(jobId);
        if (status != null) {
            status.put("status", "cancelled");
            status.put("error", message);
            // 立即落库：取消可能发生在 worker 尚未启动时（排队中被停），此时 worker 的
            // finally 可能永远不执行，不落库会留下 running 记录（重启后会被误报为 failed）
            persistJobTerminal(jobId);
        }
    }

    /** 判断作业状态是否为终态（success/failed/skipped/cancelled），取消请求只在非终态时生效。 */
    private static boolean isTerminalJobStatus(Object s) {
        return "success".equals(s) || "failed".equals(s) || "skipped".equals(s) || "cancelled".equals(s);
    }

    /** 服务重启后作业中断的失败原因（写库并透传给前端/调度器）。 */
    private static final String ORPHANED_JOB_MESSAGE =
            "服务重启，任务中断（执行进程已随服务重启退出），请重新执行该步骤。";

    /** 本进程启动时刻（类加载早于任何业务请求/定时任务）：孤儿清理只处理该时刻之前创建的作业。 */
    private static final long PROCESS_START_EPOCH_MS = System.currentTimeMillis();

    /** 终态落库时一并保存的可恢复字段（成功态的结果展示依赖它们；日志/RML 报告等大对象不入库）。 */
    private static final String[] RECOVERABLE_JOB_FIELDS = {
            "message", "triplesCount", "instanceCount", "classCount", "processed_rows", "total_rows",
            "incremental", "skipped", "reasoningDone", "warning", "engine",
            "fusekiEndpoint", "tdbPath", "graphUri"
    };

    /**
     * 作业启动时登记到 DB（tm_pipeline_async_job）：作业状态原本只在内存，服务重启后无法区分
     * 「还在跑」与「已丢失」。登记失败只告警不阻断执行——内存态仍能支撑本次运行，只是重启后无法回收。
     */
    private void registerAsyncJob(String jobId, String type, String taskId) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO tm_pipeline_async_job " +
                            "(job_id, type, task_id, status, progress, owner_node, owner_instance, heartbeat_at, created_at, updated_at) " +
                            "VALUES (?, ?, ?, 'running', 0, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP) " +
                            "ON CONFLICT (job_id) DO UPDATE SET status='running', progress=0, " +
                            "owner_node=EXCLUDED.owner_node, owner_instance=EXCLUDED.owner_instance, " +
                            "heartbeat_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP",
                    jobId, type, taskId, pipelineJobRuntime.nodeId(), pipelineJobRuntime.instanceId());
        } catch (Exception e) {
            log.warn("[流水线作业] 登记作业失败（不阻断执行）: jobId={}, error={}", jobId, e.getMessage());
        }
    }

    /**
     * worker 退出时把最终状态写回 DB。调用点放在 finally：成功/失败/取消/异常都能落库，
     * 服务重启后查询接口才能返回 failed，而不是永远 processing。
     * 若 worker 非正常退出（状态仍非终态），按 failed 收尾，避免 DB 里永远 running。
     */
    private void persistJobTerminal(String jobId) {
        Map<String, Object> status = step5JobStatus.get(jobId);
        if (status == null) {
            return;
        }
        Object s = status.get("status");
        if (!isTerminalJobStatus(s)) {
            s = "failed";
            status.put("status", s);
            status.putIfAbsent("error", "作业线程异常终止");
        }
        Object p = status.get("progress");
        int progress = (p instanceof Number) ? ((Number) p).intValue() : 0;
        String error = status.get("error") != null ? truncateText(String.valueOf(status.get("error")), 2000) : null;
        // 成功态的结果字段（triplesCount/端点/路径等）一并落库，重启恢复后前端不用显示成 0/空
        String resultJson = null;
        Map<String, Object> extra = new LinkedHashMap<>();
        for (String k : RECOVERABLE_JOB_FIELDS) {
            Object v = status.get(k);
            if (v instanceof String) {
                extra.put(k, truncateText((String) v, 2000));
            } else if (v != null) {
                extra.put(k, v);
            }
        }
        if (!extra.isEmpty()) {
            try {
                resultJson = objectMapper.writeValueAsString(extra);
            } catch (Exception e) {
                log.warn("[流水线作业] 序列化作业结果失败（忽略）: jobId={}, error={}", jobId, e.getMessage());
            }
        }
        try {
            jdbcTemplate.update(
                    "UPDATE tm_pipeline_async_job SET status=?, progress=?, error_message=?, result=?::jsonb, " +
                            "updated_at=CURRENT_TIMESTAMP, finished_at=CURRENT_TIMESTAMP WHERE job_id=?",
                    String.valueOf(s), progress, error, resultJson, jobId);
        } catch (Exception e) {
            log.warn("[流水线作业] 落库终态失败: jobId={}, status={}, error={}", jobId, s, e.getMessage());
        }
    }

    /** 截断超长错误（tdbloader 退出码异常会内嵌整段子进程输出），避免把整块日志写进 DB。 */
    private static String truncateText(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "...(truncated)";
    }

    /** 内存态没有该作业（服务重启/非法 jobId）时，从 DB 读取其持久化状态；从未登记过返回 null。 */
    private Map<String, Object> persistedJobStatus(String jobId) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT status, progress, error_message, task_id, result::text AS result_json, " +
                            "owner_node, owner_instance, heartbeat_at, created_at " +
                            "FROM tm_pipeline_async_job WHERE job_id = ?", jobId);
            if (rows.isEmpty()) {
                return null;
            }
            Map<String, Object> row = rows.get(0);
            Map<String, Object> out = new LinkedHashMap<>();
            // 先放已持久化的结果字段（成功态的 triplesCount/端点/路径等），再用状态列覆盖权威字段
            Object resultJson = row.get("result_json");
            if (resultJson != null && !String.valueOf(resultJson).isBlank()) {
                try {
                    Map<String, Object> extra = objectMapper.readValue(
                            String.valueOf(resultJson), new TypeReference<Map<String, Object>>() {});
                    out.putAll(extra);
                } catch (Exception e) {
                    log.warn("[流水线作业] 解析作业结果失败（忽略）: jobId={}, error={}", jobId, e.getMessage());
                }
            }
            out.put("status", row.get("status"));
            // progress 列允许 NULL（历史数据）：前端把 undefined 当“不更新”，null 会误设进度
            Object progress = row.get("progress");
            out.put("progress", progress != null ? progress : 0);
            out.put("error", row.get("error_message"));
            out.put("task_id", row.get("task_id"));
            // owner/心跳：lostJobStatus 用来区分「本机上一进程 / 其它节点仍在跑 / 失联」
            out.put("owner_node", row.get("owner_node"));
            out.put("owner_instance", row.get("owner_instance"));
            out.put("heartbeat_at", row.get("heartbeat_at"));
            out.put("created_at", row.get("created_at"));
            out.put("logCount", 0);
            out.put("recovered", true);
            return out;
        } catch (Exception e) {
            log.warn("[流水线作业] 读取持久化状态失败: jobId={}, error={}", jobId, e.getMessage());
            return null;
        }
    }

    /**
     * 内存态缺失时的兜底状态（owner/心跳感知，多活安全）：
     * <ul>
     *   <li>DB 已是终态 → 原样返回；</li>
     *   <li>owner 是本进程 → 本进程丢失该作业，按 failed；</li>
     *   <li>owner_node 是本机但实例不同 → 本机上一进程（重启接管），按 failed；</li>
     *   <li>其它节点且心跳未过期 → 保持 processing，绝不误杀；</li>
     *   <li>心跳过期 / 旧数据（无 owner）→ 按 failed。</li>
     * </ul>
     */
    private Map<String, Object> lostJobStatus(String jobId) {
        Map<String, Object> persisted = persistedJobStatus(jobId);
        if (persisted == null) {
            return failedJobStatus("作业不存在或已丢失，请重新执行");
        }
        if (isTerminalJobStatus(persisted.get("status"))) {
            return persisted;
        }
        String ownerNode = persisted.get("owner_node") != null
                ? String.valueOf(persisted.get("owner_node")) : null;
        String ownerInstance = persisted.get("owner_instance") != null
                ? String.valueOf(persisted.get("owner_instance")) : null;
        Object hb = persisted.get("heartbeat_at");
        java.sql.Timestamp heartbeatAt = (hb instanceof java.sql.Timestamp) ? (java.sql.Timestamp) hb : null;

        if (pipelineJobRuntime.instanceId().equals(ownerInstance)
                || pipelineJobRuntime.nodeId().equals(ownerNode)) {
            // 本进程丢失（异常），或本机上一进程（重启接管）——本机只跑一个 active server
            return failedJobStatus(ORPHANED_JOB_MESSAGE);
        }
        if (ownerInstance != null && !pipelineJobRuntime.isHeartbeatStale(heartbeatAt)) {
            // 其它节点仍在执行：保持 processing，前端/调度器继续轮询；本节点无它的日志
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "processing");
            out.put("progress", persisted.get("progress"));
            out.put("message", "作业在其他节点执行中（owner=" + ownerNode + "）");
            out.put("owner_node", ownerNode);
            out.put("remoteOwner", true);
            out.put("logCount", 0);
            out.put("recovered", true);
            return out;
        }
        // 旧数据（无 owner）：按本次启动时刻判断是否为重启孤儿
        if (ownerInstance == null) {
            Object created = persisted.get("created_at");
            boolean createdBeforeStart = (created instanceof java.sql.Timestamp)
                    && ((java.sql.Timestamp) created).getTime() < PROCESS_START_EPOCH_MS;
            if (createdBeforeStart) {
                return failedJobStatus(ORPHANED_JOB_MESSAGE);
            }
        }
        return failedJobStatus("作业心跳超时（owner 节点失联），已判失败");
    }

    /** 构造一个终态 failed 的兜底状态（供 lostJobStatus 复用）。 */
    private Map<String, Object> failedJobStatus(String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "failed");
        out.put("progress", 0);
        out.put("error", message);
        out.put("logCount", 0);
        out.put("recovered", true);
        return out;
    }

    /**
     * SSE 在内存态缺失时立即收尾：DB 里是终态就按真实终态推送（例如作业在重启前已完成），
     * 否则推一条中断说明 + done(failed) 并关闭连接，避免 SSE 永久挂起。
     */
    private void finishLostJobStream(String jobId, SseEmitter emitter) {
        Map<String, Object> st = lostJobStatus(jobId);
        // 作业在其它节点执行：本节点没有它的日志，结束 SSE，前端继续以状态轮询为准
        if (Boolean.TRUE.equals(st.get("remoteOwner"))) {
            try {
                emitter.send(SseEmitter.event().name("error")
                        .data("{\"message\":\"作业在其他节点执行，本节点无法转发日志；请以状态轮询为准\"}"));
            } catch (Exception ignored) {
                // 连接已断开时忽略
            }
            emitter.complete();
            return;
        }
        String finalStatus = st.get("status") != null ? String.valueOf(st.get("status")) : "failed";
        String err = st.get("error") != null ? String.valueOf(st.get("error")) : null;
        // 成功/跳过的作业没有错误原因，不必补一条 error 日志
        if (!"success".equals(finalStatus) && !"skipped".equals(finalStatus)) {
            String msg = err != null ? err : ORPHANED_JOB_MESSAGE;
            try {
                Map<String, Object> logEntry = new LinkedHashMap<>();
                logEntry.put("timestamp", System.currentTimeMillis() / 1000.0);
                logEntry.put("level", "error");
                logEntry.put("message", msg);
                emitter.send(SseEmitter.event().name("log").data(objectMapper.writeValueAsString(logEntry)));
            } catch (Exception ignored) {
                // 连接已断开时忽略
            }
        }
        try {
            Map<String, Object> donePayload = new LinkedHashMap<>();
            donePayload.put("status", finalStatus);
            donePayload.put("progress", st.getOrDefault("progress", 0));
            donePayload.put("error", err);
            donePayload.put("skipped", "skipped".equals(finalStatus));
            emitter.send(SseEmitter.event().name("done").data(objectMapper.writeValueAsString(donePayload)));
        } catch (Exception ignored) {
            // 连接已断开时忽略
        }
        emitter.complete();
    }

    /** 推理模型可能在 content 字段输出 <think>...</think> 标签包裹的思考过程 */
    private static final Pattern THINK_PATTERN = Pattern.compile("<think[^>]*>[\\s\\S]*?</think\\s*>", Pattern.CASE_INSENSITIVE);

    /** 专用异步线程池，避免占用 ForkJoinPool.commonPool。
     *  尺寸放大到 max(8, 2×CPU)：批量装载在「节点级装载门」排队时、以及 SSE 日志转发会长期占用线程，
     *  池太小会把其它生成/加载任务堵在执行器队列里（表现为无排队提示的假 processing）。 */
    private static final java.util.concurrent.ExecutorService ASYNC_EXECUTOR = java.util.concurrent.Executors.newFixedThreadPool(
            Math.max(8, Runtime.getRuntime().availableProcessors() * 2),
            r -> { Thread t = new Thread(r); t.setName("inst-async-" + Thread.currentThread().getId()); t.setDaemon(true); return t; }
    );

    /** Step2 表结构/数据样例并发读取池：逐表串行查询在选表多时会让首个输出等很久，限 4 并发避免打爆源库。 */
    private static final java.util.concurrent.ExecutorService SCHEMA_FETCH_EXECUTOR =
            java.util.concurrent.Executors.newFixedThreadPool(4,
                    r -> { Thread t = new Thread(r); t.setName("inst-schema-" + Thread.currentThread().getId()); t.setDaemon(true); return t; });

    /**
     * 实例化 pipeline 并发门（并发数走系统配置参数 pipeline.rmlmapper.concurrency，运行期保存即生效）。
     * 用「对象锁 + wait/notify」的计数门而非固定 Semaphore：并发数运行期可调，改大/改小无需重建信号量，
     * 也避免重建时正在持锁的旧任务被漏计数导致瞬时超并发。
     */
    private final Object pipelineGate = new Object();
    /** 当前正在执行生成 pipeline 的任务数（含整表读取 + CSV 导出 + RMLMapper 子进程阶段） */
    private int activePipelines = 0;

    @Value("${fuseki.url:http://localhost:3030}")
    private String fusekiBaseUrl;

    @Value("${pipeline.rmlmapper.path:/opt/rmlmapper/rmlmapper.jar}")
    private String rmlMapperPath;

    /** RMLMapper 子进程堆内存（0=自适应：-XX:MaxRAMPercentage=12.5 随容器内存缩放，32G→约 4g；显式如 4g/-Xmx4g 则固定）。 */
    @Value("${pipeline.rmlmapper.heap:0}")
    private String rmlMapperHeap;

    /** RMLMapper 堆是否自适应（配置为 0 或缺省）。 */
    private boolean isRmlMapperHeapAuto() {
        return rmlMapperHeap == null || rmlMapperHeap.isBlank() || rmlMapperHeap.trim().equals("0");
    }

    /** RMLMapper / SDM-RDFizer 子进程执行超时（秒，默认 3600 = 1 小时）。由「系统配置参数」运行时读取，
     *  保存后立即生效（比 @Value 启动时固定更灵活）；按每个分片单独计时。 */
    private long rmlMapperTimeout() {
        return systemConfigService.getInt(SystemConfigService.KEY_PIPELINE_RMLMAPPER_TIMEOUT,
                SystemConfigService.DEFAULT_PIPELINE_RMLMAPPER_TIMEOUT);
    }

    /** SDM-RDFizer 备用实例生成引擎命令（含 Python 与 -m 模块），默认 "python3 -m rdfizer"。
     *  与 RMLMapper 吃同一份 RML 映射规则（mapping_rules.ttl），但 join 走索引+并行，大表/多 join 场景更快。 */
    @Value("${pipeline.sdmrdfizer.command:python3 -m rdfizer}")
    private String sdmRdfizerCommand;

    /** SDM-RDFizer 单表分块行数：超过该行数的表（仅限最大一张表）会按行切成多个 CSV 分片，
     *  逐个跑 SDM-RDFizer 再把 N-Triples 合并，避免单次在内存物化数千万三元组触发 OOM（exit 137）。
     *  0 = 关闭分块（保持旧行为）。RMLMapper 引擎不参与分块（走自己的 -Xmx 堆控制）。 */
    @Value("${pipeline.sdmrdfizer.chunk.rows:500000}")
    private long sdmChunkRows;

    /** SDM-RDFizer 安全类数阈值：本体类数（TriplesMap 数）超过该值自动降级 RMLMapper。
     *  SDM-RDFizer 的 mapping 解析用 rdflib SPARQL（SELECT DISTINCT + 几十个 OPTIONAL），
     *  类多时 evalLeftJoin 指数爆炸卡死（已实测 173 类卡 16 分钟+），RMLMapper 解析 RML 不经过 rdflib。 */
    @Value("${pipeline.sdmrdfizer.max.classes:50}")
    private int sdmRdfizerMaxClasses;

    /** RMLMapper 分批类数阈值：本体类数超过该值时，按对象属性连通分量拆成多批串行生成，
     *  每批单独跑 RMLMapper 再把 N-Triples 合并，降低「类多 + 表大」时单次内存峰值与 join 复杂度。
     *  0 = 关闭分批（保持旧行为，单次生成）。 */
    @Value("${pipeline.rmlmapper.batch.classes:100}")
    private int rmlMapperBatchMaxClasses;

    /** 实例文件持久目录基路径（Step3 生成、Step5 流式加载后删除）。留空则回退到系统临时目录。
     *  超大实例（数 GB）不再走 ttlBackup 字符串回存，改为落盘文件 + 路径，避免 Files.readString / PG TEXT 溢出。 */
    @Value("${pipeline.instance.dir:}")
    private String pipelineInstanceDir;

    /** Step4 在线全文编辑上限（字节，默认 5MB）：超过则退化为「下载→编辑→上传替换」。 */
    @Value("${instantiation.ttl.inline-edit-max-bytes:5242880}")
    private long ttlInlineEditMaxBytes;

    /** Step4 上传替换上限（字节，默认 200MB）：超过则仅允许预览/下载。 */
    @Value("${instantiation.ttl.replace-upload-max-bytes:209715200}")
    private long ttlReplaceUploadMaxBytes;

    /** 上传替换时是否做流式 Turtle 语法校验（默认开；超大文件可配置关闭）。 */
    @Value("${instantiation.ttl.replace-validate:true}")
    private boolean ttlReplaceValidate;

    /** 严格就绪闸门：db 模式未生成实例 TTL 时拒绝预览/编辑/加载，绝不再回退原始本体 TTL（默认开）。 */
    @Value("${instantiation.ttl.strict-ready:true}")
    private boolean ttlStrictReady;

    /** 仅 TTL 模式上传替换后，同步回写 DB ttlBackup 的大小上限（默认 16MB）；超过则只存磁盘工件。 */
    @Value("${instantiation.ttl.replace-db-sync-max-bytes:16777216}")
    private long ttlReplaceDbSyncMaxBytes;

    /** 在线编辑保存前是否做 Turtle 语法校验（默认开）。 */
    @Value("${instantiation.ttl.validate-on-save:true}")
    private boolean ttlValidateOnSave;

    /** taskId → 正在执行的生成 jobId；用于编辑/加载时拒绝「生成中写 TTL」的并发覆盖。 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> activeGenerateJobs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** TTL 按需物化（instances.ttl + header → merged.ttl）的每任务锁，避免并发重复写。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> ttlMaterializeLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** TTL 保存/替换的每任务写锁：把「读版本 → 比较 → 落盘」串行化，避免并发双写。 */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> ttlWriteLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 启动时按当前系统配置参数的并发数打印一次实例化 pipeline 内存预算。 */
    @PostConstruct
    void initInstantiationPipeline() {
        logPipelineMemoryBudget(pipelineConcurrency());
    }

    /** 运行时读取「实例化 pipeline 最大并发数」（系统配置参数，保存后立即生效，默认 2）。 */
    private int pipelineConcurrency() {
        return Math.max(1, systemConfigService.getInt(
                SystemConfigService.KEY_PIPELINE_RMLMAPPER_CONCURRENCY,
                SystemConfigService.DEFAULT_PIPELINE_RMLMAPPER_CONCURRENCY));
    }

    /** 按当前并发数打印内存预算：理论峰值 = server 堆 + 并发数 × 子进程堆，提醒与容器 memory 上限配套。 */
    private void logPipelineMemoryBudget(int concurrency) {
        long serverHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);
        boolean auto = isRmlMapperHeapAuto();
        // 自适应时子进程堆 ≈ 上限的 12.5% = server 堆(25% 上限)的一半
        long childHeapMb = auto ? serverHeapMb / 2 : parseHeapMb(rmlMapperHeap);
        long peakMb = serverHeapMb + concurrency * childHeapMb;
        log.info("[实例化内存预算] server堆≈{}MB, RMLMapper子进程堆={}(≈{}MB), 并发数={}, 子进程超时={}s → 理论峰值≈{}MB(≈{}GB)，实际含JVM非堆再+10~20% —— 调大 heap/concurrency 必须同步调容器 memory 上限",
                serverHeapMb, auto ? "auto(≈12.5%上限)" : rmlMapperHeap, childHeapMb, concurrency, rmlMapperTimeout(), peakMb, peakMb / 1024);
    }

    /** 获取一个 pipeline 并发槽位（阻塞等待，可被中断）。并发上限运行时从系统配置参数读取。 */
    private void acquirePipelineSlot() throws InterruptedException {
        synchronized (pipelineGate) {
            int limit = pipelineConcurrency();
            while (activePipelines >= limit) {
                pipelineGate.wait();
                limit = pipelineConcurrency();
            }
            activePipelines++;
        }
    }

    /** 释放 pipeline 并发槽位并唤醒等待者。 */
    private void releasePipelineSlot() {
        synchronized (pipelineGate) {
            activePipelines--;
            pipelineGate.notifyAll();
        }
    }

    /** 解析堆大小配置（如 4g / -Xmx4g / 4096m）为 MB，无法解析返回 0。 */
    private static long parseHeapMb(String heap) {
        if (heap == null || heap.isBlank()) return 0;
        String s = heap.trim().toLowerCase();
        if (s.startsWith("-xmx")) s = s.substring(4).trim();
        if (s.isEmpty()) return 0;
        char unit = s.charAt(s.length() - 1);
        if (!Character.isDigit(unit)) {
            try {
                long num = Long.parseLong(s.substring(0, s.length() - 1).trim());
                switch (unit) {
                    case 'g': return num * 1024;
                    case 'k': return num / 1024;
                    case 'm': default: return num;
                }
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        try {
            return Long.parseLong(s); // 纯数字视为 MB
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ==================== 任务管理 ====================

    @Override
    public List<InstantiationTask> listCompletedVersions(String ontologyId) {
        return taskRepository.findByOntologyIdAndStatusOrderByVersionDesc(ontologyId, InstantiationTask.TaskStatus.COMPLETED);
    }

    @Override
    public List<InstantiationTask> listTasks(String tenantId) {
        return taskRepository.findByTenantId(tenantId);
    }

    @Override
    public long countAllTasks() {
        return taskRepository.count();
    }

    @Override
    public long countDistinctTenants() {
        return taskRepository.countDistinctTenantIds();
    }

    @Override
    public Map<String, Object> getDataSourceInfo(String datasourceId) {
        DataSource ds = dataSourceService.getById(datasourceId);
        List<TableSchema> tables = dataSourceService.discoverTables(datasourceId);

        List<Map<String, Object>> tableList = tables.stream().map(t -> {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("tableName", t.getTableName());
            map.put("schema", t.getSchema());
            map.put("qualifiedName", t.getQualifiedName());
            map.put("columns", t.getColumns() != null
                    ? t.getColumns().stream().map(c -> {
                        Map<String, Object> col = new LinkedHashMap<>();
                        col.put("name", c.getName());
                        col.put("type", c.getType());
                        col.put("nullable", c.isNullable());
                        col.put("comment", c.getComment());
                        return col;
                    }).collect(Collectors.toList())
                    : List.of());
            map.put("primaryKey", t.getPrimaryKey());
            map.put("foreignKeys", t.getForeignKeys());
            return map;
        }).collect(Collectors.toList());

        // 行数统计：优先复用 TTL 缓存，避免每次 getDataSourceInfo 都全表 COUNT(*)。
        // 多数据源聚合时 getDataSourceInfo 会被反复调用（Step1 前端、Python agent、映射生成），
        // 缓存能在 TTL 内让后续请求同步拿到行数，同时避免重复 COUNT 压垮数据库。
        // 表数过多（如 8 万张 Oracle 表）时跳过逐表 COUNT，避免压垮数据库。
        final Map<String, Long> tableRowCounts;
        if (tables.size() > ROW_COUNT_SKIP_THRESHOLD) {
            tableRowCounts = Map.of();
        } else {
            CachedRowCounts cachedCounts = rowCountCache.get(datasourceId);
            if (cachedCounts != null && !cachedCounts.expired()) {
                tableRowCounts = cachedCounts.counts;
            } else {
                final Map<String, Long> counts = new java.util.concurrent.ConcurrentHashMap<>();
                tableRowCounts = counts;
                // 异步获取各表行数（不阻塞前端加载），完成后写入缓存供后续请求复用
                ASYNC_EXECUTOR.submit(() -> {
                    try (Connection conn = createJdbcConnection(ds)) {
                        for (TableSchema table : tables) {
                            try {
                                String schema = table.getSchema();
                                String fullName = (schema != null && !schema.isEmpty())
                                        ? quoteIdentifier(schema, ds) + "." + quoteIdentifier(table.getTableName(), ds)
                                        : quoteIdentifier(table.getTableName(), ds);
                                String countSql = "SELECT COUNT(*) FROM " + fullName;
                                try (java.sql.Statement stmt = conn.createStatement();
                                     ResultSet rs = stmt.executeQuery(countSql)) {
                                    if (rs.next()) {
                                        counts.put(table.getQualifiedName(), rs.getLong(1));
                                    }
                                }
                            } catch (SQLException e) {
                                log.warn("获取表 {} 行数失败: {}", table.getTableName(), e.getMessage());
                                counts.put(table.getQualifiedName(), -1L);
                            }
                        }
                    } catch (SQLException e) {
                        log.warn("获取表行数时连接失败: {}", e.getMessage());
                    } finally {
                        rowCountCache.put(datasourceId, new CachedRowCounts(new java.util.LinkedHashMap<>(counts)));
                    }
                });
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("datasource", Map.of(
                "id", ds.getId(),
                "name", ds.getName(),
                "type", ds.getType().name(),
                "status", ds.getStatus().name()
        ));
        result.put("tables", tableList);
        result.put("tableRowCounts", tableRowCounts);
        return result;
    }

    /**
     * 从任务解析数据源 ID 列表：优先 datasourceIds（JSON 数组），回退到单个 datasourceId。
     * 去重、过滤空值，保持首次出现顺序。
     */
    private List<String> resolveDatasourceIds(InstantiationTask task) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        if (task.getDatasourceIds() != null && !task.getDatasourceIds().isBlank()) {
            try {
                List<String> parsed = objectMapper.readValue(task.getDatasourceIds(), new TypeReference<List<String>>() {});
                if (parsed != null) {
                    for (String id : parsed) if (id != null && !id.isBlank()) set.add(id);
                }
            } catch (Exception ignored) {}
        }
        if (set.isEmpty() && task.getDatasourceId() != null && !task.getDatasourceId().isBlank()) {
            set.add(task.getDatasourceId());
        }
        return new java.util.ArrayList<>(set);
    }

    /** 从请求体中解析数据源 ID 列表（List<String> 或 JSON 数组字符串或逗号分隔字符串）。 */
    @SuppressWarnings("unchecked")
    private List<String> parseDatasourceIdList(Object raw) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        if (raw instanceof List) {
            for (Object o : (List<Object>) raw) {
                if (o != null && !String.valueOf(o).isBlank()) set.add(String.valueOf(o));
            }
        } else if (raw instanceof String && !((String) raw).isBlank()) {
            String s = ((String) raw).trim();
            if (s.startsWith("[")) {
                try {
                    List<String> parsed = objectMapper.readValue(s, new TypeReference<List<String>>() {});
                    if (parsed != null) {
                        for (String id : parsed) if (id != null && !id.isBlank()) set.add(id);
                    }
                } catch (Exception ignored) {}
            } else {
                for (String id : s.split(",")) if (!id.isBlank()) set.add(id.trim());
            }
        }
        return new java.util.ArrayList<>(set);
    }

    /**
     * 多数据源聚合表信息：合并各数据源的表，为每张表打上 datasourceId / datasourceName / dbType，
     * 并分配全局唯一的 tableKey（用于跨数据源的表名消歧，作为 selectedTables / CSV 文件名 / RML 源的键）。
     */
    public Map<String, Object> getDataSourceInfoMultiple(List<String> datasourceIds) {
        List<String> ids = new java.util.ArrayList<>();
        if (datasourceIds != null) {
            for (String id : datasourceIds) {
                if (id != null && !id.isBlank() && !ids.contains(id)) ids.add(id);
            }
        }

        // 表数上限守卫：先走轻量摘要统计表数，超过阈值直接拒绝，避免全量列物化 OOM（该端点仍对外/MCP 工具开放）
        if (!ids.isEmpty()) {
            int totalTables = buildDataSourceTableSummaries(ids).size();
            if (totalTables > MAX_FULL_DISCOVERY_TABLES) {
                throw new BusinessException("数据源表数过多（" + totalTables + " 张），无法一次性返回全部列定义，请使用表分页/摘要接口（当前上限 " + MAX_FULL_DISCOVERY_TABLES + " 张）");
            }
        }

        List<Map<String, Object>> allTables = new java.util.ArrayList<>();
        List<Map<String, Object>> datasources = new java.util.ArrayList<>();
        Map<String, Long> rawCounts = new java.util.LinkedHashMap<>(); // key: datasourceId + "::" + qualifiedName

        for (String id : ids) {
            try {
                DataSource ds = dataSourceService.getById(id);
                if (ds == null) continue;
                Map<String, Object> info = getDataSourceInfo(id);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tables = (List<Map<String, Object>>) info.getOrDefault("tables", java.util.List.of());
                @SuppressWarnings("unchecked")
                Map<String, Long> counts = (Map<String, Long>) info.getOrDefault("tableRowCounts", java.util.Map.of());

                datasources.add(Map.of(
                        "id", ds.getId(),
                        "name", ds.getName(),
                        "dbType", ds.getType() != null ? ds.getType().name() : ""
                ));

                for (Map<String, Object> t : tables) {
                    Map<String, Object> copy = new java.util.LinkedHashMap<>(t);
                    copy.put("datasourceId", ds.getId());
                    copy.put("datasourceName", ds.getName());
                    copy.put("dbType", ds.getType() != null ? ds.getType().name() : "");
                    allTables.add(copy);
                }
                for (Map.Entry<String, Long> e : counts.entrySet()) {
                    rawCounts.put(id + "::" + e.getKey(), e.getValue());
                }
            } catch (Exception e) {
                log.warn("聚合数据源 {} 表信息失败: {}", id, e.getMessage());
            }
        }

        assignTableKeys(allTables);

        Map<String, Long> countsByKey = new java.util.LinkedHashMap<>();
        for (Map<String, Object> t : allTables) {
            String key = tableKey(t);
            String qn = (String) t.getOrDefault("qualifiedName", "");
            String dsId = (String) t.getOrDefault("datasourceId", "");
            Long c = rawCounts.get(dsId + "::" + qn);
            if (c != null) countsByKey.put(key, c);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("datasources", datasources);
        result.put("tables", allTables);
        result.put("tableRowCounts", countsByKey);
        return result;
    }

    /**
     * 仅对选中的表补全完整列定义的多数据源聚合（替代 getDataSourceInfoMultiple 的全量列物化）。
     * Step2 映射 / Step5 生成只需用户选中的表；全量发现（如 8 万张 Oracle 表）会物化全部列导致 OOM。
     * selectedTables 为空表示全选；选中表数超过上限时直接拒绝，避免全量物化/海量单表查询。
     */
    private Map<String, Object> getDataSourceInfoMultipleFiltered(List<String> datasourceIds, Set<String> selectedTables) {
        List<String> ids = dedupeDatasourceIds(datasourceIds);
        boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();

        List<Map<String, Object>> allTables = buildDataSourceTableSummaries(ids);
        List<Map<String, Object>> datasources = collectDatasourceInfos(ids);

        List<Map<String, Object>> selected = new java.util.ArrayList<>();
        for (Map<String, Object> t : allTables) {
            if (hasSelection && !selectedTables.contains(tableKey(t))) continue;
            selected.add(t);
        }

        if (selected.size() > MAX_FULL_SCHEMA_TABLES) {
            throw new BusinessException("选中的表过多（" + selected.size() + " 张），请在 Step1 缩小选择范围后再试（当前上限 " + MAX_FULL_SCHEMA_TABLES + " 张）");
        }

        // 仅为选中表补全列定义（单表完整 schema），避免 8 万表全量列物化。
        // 逐表串行时选表一多，「点击生成 → 首个输出」会长时间无响应，这里限 4 并发读取。
        List<TableSchema> fullSchemas = new java.util.ArrayList<>(java.util.Collections.nCopies(selected.size(), null));
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        long schemaStart = System.currentTimeMillis();
        for (int i = 0; i < selected.size(); i++) {
            final int idx = i;
            Map<String, Object> t = selected.get(i);
            final String dsId = (String) t.get("datasourceId");
            final String schema = (String) t.get("schema");
            final String tableName = (String) t.get("tableName");
            futures.add(SCHEMA_FETCH_EXECUTOR.submit(() -> {
                try {
                    fullSchemas.set(idx, dataSourceService.getTableSchema(dsId, schema, tableName));
                } catch (Exception e) {
                    log.warn("获取表 {} 列定义失败: {}", tableName, e.getMessage());
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("等待表结构读取失败: {}", e.getMessage());
            }
        }
        for (int i = 0; i < selected.size(); i++) {
            Map<String, Object> t = selected.get(i);
            TableSchema full = fullSchemas.get(i);
            if (full != null) {
                // 列级 primaryKey 标记：让 LLM 在 schema 表「主键」列看到真实主键（含复合主键的多列），
                // 否则 formatTableSchema 里 col.primaryKey 恒为 false，LLM 无法识别主键/联合主键，
                // 会退化成按列名猜业务码（如 mgt_org_code/cust_id）→ 大量误判 N:N。
                java.util.Set<String> pkSet = full.getPrimaryKey() != null && !full.getPrimaryKey().isEmpty()
                        ? new java.util.HashSet<>(full.getPrimaryKey()) : java.util.Set.of();
                t.put("columns", full.getColumns() != null ? full.getColumns().stream().map(c -> {
                    Map<String, Object> col = new java.util.LinkedHashMap<>();
                    col.put("name", c.getName());
                    col.put("type", c.getType());
                    col.put("nullable", c.isNullable());
                    col.put("comment", c.getComment());
                    col.put("primaryKey", pkSet.contains(c.getName()));
                    return col;
                }).collect(Collectors.toList()) : List.of());
                // 用单表完整 schema 覆盖摘要里的主外键（摘要对超大 Oracle 会跳过外键）
                t.put("primaryKey", full.getPrimaryKey() != null ? full.getPrimaryKey() : List.of());
                t.put("foreignKeys", full.getForeignKeys() != null ? full.getForeignKeys() : List.of());
            } else {
                t.put("columns", List.of());
            }
        }
        if (selected.size() > 5) {
            log.info("选中表结构读取完成: {} 张，耗时 {} ms", selected.size(), System.currentTimeMillis() - schemaStart);
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("datasources", datasources);
        result.put("tables", selected);
        result.put("tableRowCounts", Map.of()); // 映射/生成不依赖行数统计
        return result;
    }

    @Override
    public Map<String, Object> listDataSourceTablesPaged(List<String> datasourceIds, String keyword, int page, int size) {
        List<String> ids = dedupeDatasourceIds(datasourceIds);
        List<Map<String, Object>> allTables = buildDataSourceTableSummaries(ids);
        List<Map<String, Object>> datasources = collectDatasourceInfos(ids);

        List<Map<String, Object>> filtered = allTables;
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.toLowerCase(Locale.ROOT);
            filtered = allTables.stream()
                    .filter(t -> {
                        String tableName = String.valueOf(t.getOrDefault("tableName", ""));
                        String schema = String.valueOf(t.getOrDefault("schema", ""));
                        String qn = String.valueOf(t.getOrDefault("qualifiedName", ""));
                        return tableName.toLowerCase(Locale.ROOT).contains(kw)
                                || schema.toLowerCase(Locale.ROOT).contains(kw)
                                || qn.toLowerCase(Locale.ROOT).contains(kw);
                    })
                    .collect(Collectors.toList());
        }

        int total = filtered.size();
        int safeSize = Math.max(size, 1);
        int from = Math.min(page * safeSize, total);
        int to = Math.min(from + safeSize, total);
        List<Map<String, Object>> pageTables = (from < to) ? new java.util.ArrayList<>(filtered.subList(from, to)) : List.of();

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("total", total);
        result.put("page", page);
        result.put("size", safeSize);
        result.put("datasources", datasources);
        result.put("tables", pageTables);
        return result;
    }

    @Override
    public List<String> listDataSourceTableKeys(List<String> datasourceIds) {
        List<String> ids = dedupeDatasourceIds(datasourceIds);
        return buildDataSourceTableSummaries(ids).stream().map(this::tableKey).collect(Collectors.toList());
    }

    /** 去重、过滤空的数据源 ID 列表，保持首次出现顺序 */
    private List<String> dedupeDatasourceIds(List<String> datasourceIds) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        if (datasourceIds != null) {
            for (String id : datasourceIds) {
                if (id != null && !id.isBlank()) set.add(id);
            }
        }
        return new java.util.ArrayList<>(set);
    }

    /** 收集数据源摘要信息（轻量，供前端展示） */
    private List<Map<String, Object>> collectDatasourceInfos(List<String> ids) {
        List<Map<String, Object>> datasources = new java.util.ArrayList<>();
        for (String id : ids) {
            try {
                DataSource ds = dataSourceService.getById(id);
                if (ds == null) continue;
                datasources.add(Map.of(
                        "id", ds.getId(),
                        "name", ds.getName(),
                        "dbType", ds.getType() != null ? ds.getType().name() : ""));
            } catch (Exception e) {
                log.warn("收集数据源 {} 信息失败: {}", id, e.getMessage());
            }
        }
        return datasources;
    }

    /**
     * 多数据源轻量表摘要：合并各数据源轻量表（不含列定义），分配 tableKey，按字母排序。
     * 每张表含 tableName/schema/qualifiedName/columnCount/primaryKey/foreignKeys/remarks + 数据源信息。
     */
    private List<Map<String, Object>> buildDataSourceTableSummaries(List<String> ids) {
        List<Map<String, Object>> allTables = new java.util.ArrayList<>();
        for (String id : ids) {
            try {
                DataSource ds = dataSourceService.getById(id);
                if (ds == null) continue;
                List<TableSchema> tables = dataSourceService.discoverTableSummaries(id);
                for (TableSchema t : tables) {
                    Map<String, Object> map = new java.util.LinkedHashMap<>();
                    map.put("tableName", t.getTableName());
                    map.put("schema", t.getSchema());
                    map.put("qualifiedName", t.getQualifiedName());
                    map.put("columnCount", t.getColumnCount() != null ? t.getColumnCount()
                            : (t.getColumns() != null ? t.getColumns().size() : 0));
                    map.put("primaryKey", t.getPrimaryKey() != null ? t.getPrimaryKey() : List.of());
                    map.put("foreignKeys", t.getForeignKeys() != null ? t.getForeignKeys() : List.of());
                    map.put("remarks", t.getRemarks());
                    map.put("datasourceId", ds.getId());
                    map.put("datasourceName", ds.getName());
                    map.put("dbType", ds.getType() != null ? ds.getType().name() : "");
                    allTables.add(map);
                }
            } catch (Exception e) {
                log.warn("聚合数据源 {} 表摘要失败: {}", id, e.getMessage());
            }
        }

        assignTableKeys(allTables);

        // 按 qualifiedName 字母序（大小写不敏感）排序，次键数据源名/tableKey，保证稳定可预期
        allTables.sort(java.util.Comparator
                .comparing((Map<String, Object> t) -> String.valueOf(t.getOrDefault("qualifiedName", "")).toLowerCase(Locale.ROOT))
                .thenComparing(t -> String.valueOf(t.getOrDefault("datasourceName", "")))
                .thenComparing(t -> String.valueOf(t.getOrDefault("tableKey", ""))));
        return allTables;
    }

    /** 为聚合后的表分配全局唯一 tableKey（消歧规则：表名唯一→表名；否则全限定名唯一→全限定名；否则数据源ID__全限定名）。 */
    private void assignTableKeys(List<Map<String, Object>> tables) {
        Map<String, Integer> nameCount = new java.util.HashMap<>();
        Map<String, Integer> qnameCount = new java.util.HashMap<>();
        for (Map<String, Object> t : tables) {
            String tn = (String) t.getOrDefault("tableName", t.get("name"));
            String schema = (String) t.get("schema");
            String qn = (schema != null && !schema.isEmpty()) ? schema + "." + tn : tn;
            nameCount.merge(tn, 1, Integer::sum);
            qnameCount.merge(qn, 1, Integer::sum);
        }
        for (Map<String, Object> t : tables) {
            String tn = (String) t.getOrDefault("tableName", t.get("name"));
            String schema = (String) t.get("schema");
            String qn = (schema != null && !schema.isEmpty()) ? schema + "." + tn : tn;
            String dsId = (String) t.getOrDefault("datasourceId", "");
            String key;
            if (nameCount.getOrDefault(tn, 0) == 1) {
                key = tn;
            } else if (qnameCount.getOrDefault(qn, 0) == 1) {
                key = qn;
            } else {
                key = dsId + "__" + qn;
            }
            t.put("tableKey", key);
        }
    }

    /** 取表的全局唯一键 tableKey，缺省回退到 tableName。 */
    private String tableKey(Map<String, Object> table) {
        Object k = table.get("tableKey");
        if (k != null && !String.valueOf(k).isBlank()) return String.valueOf(k);
        String tn = (String) table.getOrDefault("tableName", table.get("name"));
        return tn != null ? tn : "";
    }

    /** 将 AI 映射的裸表名归一化为 allAvailableTables 的 key（精确 → 裸表名反查[忽略大小写] → 名称/包含匹配）。 */
    private String resolveTableKey(String tbl, Set<String> availableKeys, Map<String, String> bareNameToKey) {
        if (tbl == null || tbl.isEmpty()) return null;
        if (availableKeys.contains(tbl)) return tbl;
        String viaBare = bareNameToKey.get(tbl);
        if (viaBare != null) return viaBare;
        for (Map.Entry<String, String> e : bareNameToKey.entrySet()) {
            if (e.getKey().equalsIgnoreCase(tbl)) return e.getValue();
        }
        return RmlEngineUtils.matchTableForClass(tbl, new ArrayList<>(availableKeys));
    }

    /** 缓存数据源配置中的 dbType，避免每次 quoteIdentifier 调 JSON 解析 */
    private final Map<String, String> dbTypeCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 实例合并文件行数缓存：Step3 合并时计数一次，Step4 预览分页 O(1) 取用，Step5 加载删除后移除。 */
    private final Map<String, Long> instanceLineCountCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 表行数统计缓存 TTL：TTL 内复用，避免反复全表 COUNT(*) */
    private static final long ROW_COUNT_CACHE_TTL_MS = 5 * 60 * 1000L;
    /** 表数超过该阈值时跳过逐表 COUNT(*) 行数统计，避免大数据源压垮数据库 */
    private static final int ROW_COUNT_SKIP_THRESHOLD = 5000;
    /** Step2 映射 / Step5 生成允许的最大表数：超过则拒绝全量列物化，避免 8 万表规模 OOM */
    private static final int MAX_FULL_SCHEMA_TABLES = 1000;
    /** 全量发现端点允许的最大表数：超过则拒绝返回全部列定义，避免外部/MCP 工具直接调用时 OOM */
    private static final int MAX_FULL_DISCOVERY_TABLES = 5000;
    /** 表行数统计缓存：key = datasourceId，异步统计完成后写入 */
    private final Map<String, CachedRowCounts> rowCountCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 表行数统计缓存条目（快照 + 创建时间） */
    private static final class CachedRowCounts {
        final Map<String, Long> counts;
        final long createdAt;
        CachedRowCounts(Map<String, Long> counts) {
            this.counts = counts;
            this.createdAt = System.currentTimeMillis();
        }
        boolean expired() {
            return System.currentTimeMillis() - createdAt > ROW_COUNT_CACHE_TTL_MS;
        }
    }

    private Map<String, Object> parseDataSourceConfig(DataSource ds) {
        try {
            return objectMapper.readValue(ds.getConfigJson(), new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new BusinessException("数据源配置解析失败: " + e.getMessage());
        }
    }

    private String getCachedDbType(DataSource ds) {
        return dbTypeCache.computeIfAbsent(ds.getId(), id -> {
            try {
                Map<String, Object> config = parseDataSourceConfig(ds);
                Object dbTypeObj = config.get("dbType");
                String dbType = dbTypeObj == null ? "" : String.valueOf(dbTypeObj);
                Object modeObj = config.get("oceanbaseMode");
                if (modeObj == null || String.valueOf(modeObj).isBlank()) {
                    modeObj = config.get("compatMode");
                }
                if (modeObj == null || String.valueOf(modeObj).isBlank()) {
                    modeObj = config.get("oceanbaseCompatibilityMode");
                }
                String url = (String) config.get("url");
                if (dbType.isBlank() && url != null) {
                    dbType = detectDbTypeFromUrl(url);
                }
                return DbTypeUtil.normalizeDbType(dbType, modeObj == null ? null : String.valueOf(modeObj));
            } catch (Exception e) {
                return "";
            }
        });
    }

    private Connection createJdbcConnection(DataSource ds) throws SQLException {
        Map<String, Object> config = parseDataSourceConfig(ds);
        String url = (String) config.get("url");
        String username = (String) config.getOrDefault("username", "root");
        String password = (String) config.getOrDefault("password", "");

        // 如果没有 url，则从 host/port/database/dbType 拼接
        if (url == null || url.isEmpty()) {
            String host = (String) config.getOrDefault("host", "localhost");
            String database = (String) config.getOrDefault("database", "");
            Object rawDbTypeObj = config.get("dbType");
            String rawDbType = rawDbTypeObj == null ? "mysql" : String.valueOf(rawDbTypeObj);
            Object modeObj = config.get("oceanbaseMode");
            if (modeObj == null || String.valueOf(modeObj).isBlank()) {
                modeObj = config.get("compatMode");
            }
            if (modeObj == null || String.valueOf(modeObj).isBlank()) {
                modeObj = config.get("oceanbaseCompatibilityMode");
            }
            String dbType = DbTypeUtil.normalizeDbType(rawDbType, modeObj == null ? null : String.valueOf(modeObj));
            // 端口缺省时按数据库类型取默认值（与 DataSourceServiceImpl.getDefaultPort 保持一致），
            // 避免达梦/GaussDB/Oracle/StarRocks/OceanBase 等非 MySQL 源误用 3306 导致连接失败。
            String port = (config.get("port") != null && !config.get("port").toString().isBlank())
                    ? config.get("port").toString()
                    : String.valueOf(getDefaultPort(dbType));

            // 达梦 / OceanBase Oracle 模式 schema（=用户）可选：未填 database 时用登录用户默认 schema；其余数据库必须有 database
            boolean emptyDatabaseAllowed = "dameng".equals(dbType) || "dm".equals(dbType)
                    || DbTypeUtil.isOceanBaseOracle(dbType);
            if (database.isEmpty() && !emptyDatabaseAllowed) {
                throw new BusinessException("数据源配置缺少 url 或 database");
            }

            boolean sid = Boolean.TRUE.equals(config.getOrDefault("sid", false));
            url = buildJdbcUrl(dbType, host, port, database, sid);
        }

        return JdbcConnectionUtil.connect(url, username, password);
    }

    /**
     * 各数据库类型的默认端口（与 DataSourceServiceImpl.getDefaultPort 保持一致）
     */
    private int getDefaultPort(String dbType) {
        return DbTypeUtil.defaultPort(dbType);
    }

    private String buildJdbcUrl(String dbType, String host, String port, String database, boolean sid) {
        String encodedDatabase = database.isEmpty() ? "" : URLEncoder.encode(database, StandardCharsets.UTF_8);
        return switch (dbType) {
            case "postgresql", "postgres" -> "jdbc:postgresql://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&connectTimeout=10&socketTimeout=30";
            // 华为商用 GaussDB：SCRAM 认证与 stock pgjdbc 不兼容，走华为官方驱动（jdbc:gaussdb 前缀）
            // connectTimeout/socketTimeout 秒级兜底（驱动单位为秒），防连接/查询挂起占满线程池
            case "gaussdb" -> "jdbc:gaussdb://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&connectTimeout=10&socketTimeout=30";
            case "opengauss" -> "jdbc:postgresql://" + host + ":" + port + "/" + encodedDatabase + "?remarksReporting=true&connectTimeout=10&socketTimeout=30";
            case "mysql" -> "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf-8";
            case "hive" -> "jdbc:hive2://" + host + ":" + port + "/" + encodedDatabase;
            case "doris" -> "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf-8&connectTimeout=5000&socketTimeout=30000";
            case "starrocks" -> "jdbc:mysql://" + host + ":" + port + "/" + encodedDatabase + "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf-8&connectTimeout=5000&socketTimeout=30000&rewriteBatchedStatements=true";
            // OceanBase Connector/J：同时支持 MySQL / Oracle 兼容模式（默认 SQL 端口 2881，OBProxy 常见 2883）
            case "oceanbase", "oceanbase-oracle" -> "jdbc:oceanbase://" + host + ":" + port + "/" + encodedDatabase
                    + "?useUnicode=true&characterEncoding=utf-8&useSSL=false&connectTimeout=5000&socketTimeout=30000&rewriteBatchedStatements=true";
            case "clickhouse" -> "jdbc:clickhouse://" + host + ":" + port + "/" + encodedDatabase;
            // 达梦 DM：jdbc:dm://host:port，schema（=用户）可用 ?schema= 指定；未填 database 则用登录用户默认 schema
            case "dameng", "dm" -> "jdbc:dm://" + host + ":" + port
                    + (encodedDatabase.isEmpty() ? "" : "?schema=" + encodedDatabase);
            // Oracle 默认 service name 格式：jdbc:oracle:thin:@//host:port/service
            // 传统实例（Oracle 11g）常用 SID 格式：jdbc:oracle:thin:@host:port:SID
            case "oracle" -> sid
                    ? "jdbc:oracle:thin:@" + host + ":" + port + ":" + encodedDatabase
                    : "jdbc:oracle:thin:@//" + host + ":" + port + "/" + encodedDatabase;
            default -> "jdbc:" + dbType + "://" + host + ":" + port + "/" + encodedDatabase;
        };
    }

    private String quoteIdentifier(String name, DataSource ds) {
        String dbType = getCachedDbType(ds);
        // MySQL 协议系（MySQL/Doris/StarRocks/OceanBase MySQL）/Hive/ClickHouse 使用反引号；
        // PostgreSQL/GaussDB/Oracle/达梦/OceanBase Oracle 模式使用双引号
        if (DbTypeUtil.usesDoubleQuote(dbType)) {
            return "\"" + name.replace("\"", "\"\"") + "\"";
        }
        return "`" + name.replace("`", "``") + "`";
    }

    private String detectDbTypeFromUrl(String url) {
        if (url == null) return "";
        if (url.startsWith("jdbc:oceanbase:")) return "oceanbase";
        if (url.startsWith("jdbc:starrocks:")) return "starrocks";
        if (url.contains("clickhouse")) return "clickhouse";
        if (url.contains("hive2")) return "hive";
        if (url.contains("doris")) return "doris";
        if (url.contains("mysql")) return "mysql";
        if (url.contains("postgresql") || url.contains("postgres")) return "postgresql";
        if (url.contains("oracle")) return "oracle";
        if (url.startsWith("jdbc:dm:")) return "dameng";
        if (url.contains("opengauss") || url.contains("gauss")) return "gaussdb";
        return "";
    }

    /**
     * 修复TTL内容中SWRL规则的常见语法错误，使其可被Jena正确解析
     * 
     * 常见问题：AI生成的TTL在 ( ) 集合括号内又显式声明了 "a swrl:AtomList ;" 和 "rdf:first/rdf:rest"，
     * 但 Turtle 的 ( ) 语法已隐含 rdf:first/rdf:rest 结构，不能同时使用两种语法。
     * 
     * 错误写法：swrl:body ( a swrl:AtomList ; rdf:first [ ... ] ; rdf:rest ( a swrl:AtomList ; ... ) )
     * 正确写法1（集合语法）：swrl:body ( [ a swrl:ClassAtom ; ... ] [ a swrl:DatavaluedPropertyAtom ; ... ] )
     * 正确写法2（显式空白节点）：swrl:body [ a swrl:AtomList ; rdf:first [ ... ] ; rdf:rest [ a swrl:AtomList ; ... ] ]
     * 
     * 修复策略：
     * 1. 移除集合括号内的 "a swrl:AtomList ;" 声明（集合已隐含 List 类型）
     * 2. 修复 [ rdf:type rdf:nil ] → rdf:nil
     * 3. 将 ( rdf:first [...] ; rdf:rest (...) ) 格式转为 ( [...] [...] ) 集合格式
     */
    private String fixSwrlTurtleSyntax(String ttlContent) {
        if (ttlContent == null || ttlContent.isEmpty()) {
            return ttlContent;
        }
        // 委托给统一的TTL语法修复工具
        return com.ontomind.common.util.TtlSyntaxFixer.fixAll(ttlContent);
    }

    /**

     * 解析TTL内容到Jena Model，支持容错模式
     * 优先使用 RDFParser（RIOT），失败后回退到 Model.read()（对SWRL规则容错性更好）
     * @return true 如果解析成功
     */
    private boolean parseTtlToModel(String ttlContent, Model model) {
        // 先修复SWRL规则的常见语法错误
        String fixedContent = fixSwrlTurtleSyntax(ttlContent);
        
        // 诊断日志：如果修复前后不同，记录修复后SWRL相关内容
        if (!fixedContent.equals(ttlContent) && fixedContent.contains("swrl:")) {
            int swrlStart = fixedContent.indexOf("swrl:");
            int logStart = Math.max(0, swrlStart - 50);
            int logEnd = Math.min(fixedContent.length(), swrlStart + 500);
            log.info("SWRL语法修复后内容片段: ...{}...", fixedContent.substring(logStart, logEnd).replaceAll("\\s+", " "));
        }
        
        long triplesBefore = model.size();

        // 方式1：使用 RDFParser (RIOT) 解析
        try {
            java.io.ByteArrayInputStream ttlStream = new java.io.ByteArrayInputStream(
                    fixedContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            org.apache.jena.riot.RDFParser.create()
                    .source(ttlStream)
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .checking(false)
                    .parse(model);
            long addedTriples = model.size() - triplesBefore;
            if (addedTriples > 0) {
                log.info("RDFParser解析TTL成功: 新增 {} 个三元组", addedTriples);
                return true;
            } else {
                log.warn("RDFParser解析TTL未产生任何三元组，尝试Model.read()回退");
            }
        } catch (Exception e) {
            log.warn("RDFParser解析TTL失败，尝试Model.read()回退: {}", e.getMessage());
        }

        // 方式2：回退到 Model.read()，对SWRL规则容错性更好
        try {
            model.read(new java.io.StringReader(fixedContent), null, "TURTLE");
            long addedTriples = model.size() - triplesBefore;
            if (addedTriples > 0) {
                log.info("使用Model.read()回退解析TTL成功: 新增 {} 个三元组", addedTriples);
                return true;
            } else {
                log.warn("Model.read()解析TTL也未产生任何三元组");
            }
        } catch (Exception e2) {
            log.warn("Model.read()解析TTL也失败: {}", e2.getMessage());
        }

        return false;
    }

    /**
     * 从TTL内容中移除SWRL规则部分，保留Schema和个体定义
     * 处理AI生成的SWRL规则Turtle语法错误问题
     */
    private String removeSwrlRules(String ttlContent) {
        // 匹配 SWRL 规则块：从 # ===== SWRL 规则 ===== 到文件末尾，或者逐个规则块
        // SWRL规则特征：声明类型为 swrl:Imp（支持 a swrl:Imp 和 rdf:type swrl:Imp 两种写法）
        String result = ttlContent;

        // 方法1：如果有明确的SWRL注释分隔符，截断到该位置
        int swrlMarker = result.indexOf("# ===== SWRL");
        if (swrlMarker >= 0) {
            // 保留SWRL标记之前的所有内容，加上注释说明
            result = result.substring(0, swrlMarker).trim();
            log.info("已移除SWRL规则部分 (从 '# ===== SWRL' 标记处截断)");
        } else {
            // 方法2：逐行扫描，移除包含 swrl:Imp 的规则块
            // 支持：:Rule_xxx a swrl:Imp / :Rule1 rdf:type swrl:Imp / rule:RecommendXxx a swrl:Imp
            // 以及：:Rule_R4 a swrl:Imp / :Rule1_HuiRu a swrl:Imp / :Rule_PackingLoan a swrl:Imp
            StringBuilder sb = new StringBuilder();
            String[] lines = result.split("\n");
            boolean inSwrlBlock = false;
            boolean swrlRemoved = false;
            java.util.regex.Pattern swrlStartPattern = java.util.regex.Pattern.compile(
                "^[\\w:]+\\s+(a|rdf:type)\\s+swrl:Imp\\s*;.*");
            for (String line : lines) {
                if (swrlStartPattern.matcher(line.trim()).matches()) {
                    inSwrlBlock = true;
                    swrlRemoved = true;
                    continue;
                }
                if (inSwrlBlock && line.trim().endsWith(".") && !line.trim().endsWith(";")) {
                    inSwrlBlock = false;
                    continue;
                }
                if (!inSwrlBlock) {
                    sb.append(line).append("\n");
                }
            }
            if (swrlRemoved) {
                result = sb.toString().trim();
                log.info("已移除SWRL规则块 (逐块移除)");
            }
        }
        return result;
    }

    /**
     * 从TTL内容中提取SWRL规则部分，用于分离加载
     * 提取SWRL规则所需的PREFIX声明和规则块本身
     */
    private String extractSwrlRules(String ttlContent) {
        // 方法1：从SWRL注释分隔符开始提取
        int swrlMarker = ttlContent.indexOf("# ===== SWRL");
        if (swrlMarker >= 0) {
            // 提取前缀声明（PREFIX行）
            StringBuilder prefixes = new StringBuilder();
            String[] lines = ttlContent.substring(0, swrlMarker).split("\n");
            for (String line : lines) {
                if (line.trim().toLowerCase().startsWith("@prefix") || line.trim().toLowerCase().startsWith("prefix")) {
                    prefixes.append(line).append("\n");
                }
            }
            return prefixes.toString() + "\n" + ttlContent.substring(swrlMarker);
        }

        // 方法2：逐行提取包含 swrl:Imp 的规则块
        // 支持：:Rule_xxx a swrl:Imp / :Rule1 rdf:type swrl:Imp / rule:RecommendXxx a swrl:Imp
        // 以及：:Rule_R4 a swrl:Imp / :Rule1_HuiRu a swrl:Imp / :Rule_PackingLoan a swrl:Imp
        StringBuilder prefixes = new StringBuilder();
        StringBuilder swrlBlocks = new StringBuilder();
        String[] lines = ttlContent.split("\n");
        boolean inSwrlBlock = false;
        StringBuilder currentBlock = new StringBuilder();
        java.util.regex.Pattern swrlStartPattern = java.util.regex.Pattern.compile(
            "^[\\w:]+\\s+(a|rdf:type)\\s+swrl:Imp\\s*;.*");

        for (String line : lines) {
            // 收集前缀声明
            if (line.trim().toLowerCase().startsWith("@prefix") || line.trim().toLowerCase().startsWith("prefix")) {
                prefixes.append(line).append("\n");
            }
            // 识别SWRL规则块
            if (swrlStartPattern.matcher(line.trim()).matches()) {
                inSwrlBlock = true;
                currentBlock = new StringBuilder();
                currentBlock.append(line).append("\n");
                continue;
            }
            if (inSwrlBlock) {
                currentBlock.append(line).append("\n");
                if (line.trim().endsWith(".") && !line.trim().endsWith(";")) {
                    inSwrlBlock = false;
                    swrlBlocks.append(currentBlock.toString()).append("\n");
                }
            }
        }

        if (swrlBlocks.length() > 0) {
            return prefixes.toString() + "\n" + swrlBlocks.toString();
        }
        return "";
    }

    private String getTtlContent(Ontology ontology) {
        try {
            if (ontology.getTtlPath() != null) {
                return java.nio.file.Files.readString(java.nio.file.Paths.get(ontology.getTtlPath()));
            }
            return "";
        } catch (Exception e) {
            log.warn("读取TTL文件失败: {}", e.getMessage());
            return "";
        }
    }

    /** 确定性预映射的 TTL 来源：优先 ttlPath 文件，缺失时回退 OWL 导出器（与 getOntologyDefinition 同源）。 */
    private String getTtlContentWithFallback(String ontologyId) {
        Ontology ontology = ontologyService.getById(ontologyId);
        String ttl = ontology != null ? getTtlContent(ontology) : "";
        if (ttl == null || ttl.isBlank()) {
            ttl = ontologyService.exportOntology(ontologyId, "ttl");
        }
        return ttl == null ? "" : ttl;
    }

    private Map<String, String> extractPrefixes(String ttlContent) {
        Map<String, String> prefixes = new LinkedHashMap<>();
        if (ttlContent == null) return prefixes;
        // 默认前缀
        prefixes.put("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        prefixes.put("rdfs", "http://www.w3.org/2000/01/rdf-schema#");
        prefixes.put("owl", "http://www.w3.org/2002/07/owl#");
        prefixes.put("xsd", "http://www.w3.org/2001/XMLSchema#");

        java.util.regex.Matcher m = java.util.regex.Pattern.compile("@prefix\\s+(\\w+):\\s*<([^>]+)>").matcher(ttlContent);
        while (m.find()) {
            prefixes.put(m.group(1), m.group(2));
        }
        return prefixes;
    }

    /**
     * 清理 IRI 字符串：去除前后尖括号（LLM 可能输出 &lt;http://...&gt; 格式的 IRI）
     */
    private String cleanIri(String iri) {
        if (iri == null || iri.isEmpty()) {
            return iri;
        }
        String cleaned = iri.trim();
        if (cleaned.startsWith("<")) cleaned = cleaned.substring(1);
        if (cleaned.endsWith(">")) cleaned = cleaned.substring(0, cleaned.length() - 1);
        return cleaned;
    }

    /**
     * 将类的短名称（如 CorporateClient）解析为完整 IRI（如 http://example.org/CorporateClient）
     * 通过匹配本体的 ObjectType 列表来实现
     */
    private String resolveClassIri(String classIri, List<ObjectType> objectTypes) {
        if (classIri == null || classIri.isEmpty() || objectTypes == null || objectTypes.isEmpty()) {
            return classIri;
        }
        // 已经是完整 IRI，直接返回
        if (classIri.startsWith("http://") || classIri.startsWith("https://")
                || classIri.startsWith("urn:") || classIri.startsWith("doi:")
                || classIri.startsWith("info:")) {
            return classIri;
        }
        // 尝试通过 label 精确匹配
        for (ObjectType ot : objectTypes) {
            if (classIri.equals(ot.getLabel())) {
                log.info("通过 label 匹配将短类名 '{}' 解析为完整 IRI: {}", classIri, ot.getIri());
                return ot.getIri();
            }
        }
        // 尝试通过 IRI 的 local name 匹配（IRI 中最后一个 / 或 # 之后的部分）
        for (ObjectType ot : objectTypes) {
            String iri = ot.getIri();
            if (iri == null) continue;
            int idx = Math.max(iri.lastIndexOf('/'), iri.lastIndexOf('#'));
            String localName = idx >= 0 ? iri.substring(idx + 1) : iri;
            if (classIri.equals(localName)) {
                log.info("通过 local name 匹配将短类名 '{}' 解析为完整 IRI: {}", classIri, iri);
                return iri;
            }
        }
        log.warn("无法将短类名 '{}' 解析为完整 IRI，将按原值使用", classIri);
        return classIri;
    }

    // ==================== LLM 调用 ====================

    /** 规范化 API URL：去除重复 scheme 前缀、末尾斜杠和 /responses 接口后缀（统一走 Chat Completions 协议） */
    private static String normalizeApiUrl(String url) {
        if (url == null) return null;
        return url.trim().replaceAll("^(https?://)+", "$1").replaceAll("/$", "").replaceAll("/responses$", "");
    }

    /**
     * 计算 max_tokens：模型管理页面配置优先；未配置时回退到 65536 的宽松默认值，
     * 避免模型 API 默认值过小（如 4096）导致长映射 JSON 被截断（"expected close marker for Array"）。
     * DeepSeek 等模型最大输出可达 384K，65536 是安全且宽松的下限（与 LLMDiscoveryService 保持一致）。
     */
    private static final int DEFAULT_MAX_TOKENS = 65536;

    private Integer resolveMaxTokens(Integer configuredMaxTokens) {
        return (configuredMaxTokens != null) ? configuredMaxTokens : DEFAULT_MAX_TOKENS;
    }

    /**
     * 构建表→类映射的默认提示词（公开给前端展示）
     */
    private String callLlm(String systemPrompt, String userPrompt) {
        try {
            // 获取活跃的模型供应商配置
            List<ModelProvider> providers = modelConfigService.findActiveProviders();
            if (providers == null || providers.isEmpty()) {
                throw new BusinessException("未配置大模型供应商，请在模型管理中配置");
            }
            ModelProvider provider = providers.get(0);
            String apiUrl = normalizeApiUrl(provider.getApiUrl());
            String apiKey = provider.getApiKey();
            String type = provider.getType().name();

            // 构建 API URL
            String chatUrl;
            // 智能处理 API URL：如果已包含完整路径则直接使用，否则追加端点
            if (apiUrl.contains("/chat/completions")) {
                chatUrl = apiUrl;
            } else if ("deepseek".equalsIgnoreCase(type)) {
                chatUrl = apiUrl + "/chat/completions";
            } else if ("qwen".equalsIgnoreCase(type)) {
                chatUrl = apiUrl + "/services/aigc/text-generation/generation";
            } else {
                chatUrl = apiUrl + "/chat/completions";
            }

            // 从模型配置中读取 max_tokens 和 temperature（以模型管理页面配置为准，不硬编码默认值）
            Integer maxTokens = null;
            Double temperature = null;
            ModelConfig modelConfig = modelConfigService.findModelConfig(provider.getId(), "default");
            if (modelConfig != null) {
                if (modelConfig.getMaxTokens() != null) {
                    maxTokens = modelConfig.getMaxTokens();
                }
                if (modelConfig.getTemperature() != null) {
                    temperature = modelConfig.getTemperature();
                }
            }
            // 未配置 max_tokens 时回退到宽松默认值，避免模型默认值过小（如 4096）截断输出
            maxTokens = resolveMaxTokens(maxTokens);

            // 构建请求体
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("model", "default");
            var messages = new java.util.ArrayList<Map<String, String>>();
            if (systemPrompt != null && !systemPrompt.isBlank()) {
                messages.add(Map.of("role", "system", "content", systemPrompt));
            }
            if (userPrompt != null && !userPrompt.isBlank()) {
                messages.add(Map.of("role", "user", "content", userPrompt));
            }
            if (messages.isEmpty()) {
                messages.add(Map.of("role", "user", "content", "请开始处理"));
            }
            requestBody.put("messages", messages);
            if (temperature != null) {
                requestBody.put("temperature", temperature);
            }
            if (maxTokens != null) {
                requestBody.put("max_tokens", maxTokens);
            }
            // 思考开关 + 强度：映射是结构化提取任务，未显式配置强度时默认用 low，避免 GLM/Kimi 推理模型吃光预算截断正文 JSON
            String reasoningEffort = (modelConfig != null && modelConfig.getReasoningEffort() != null
                    && !modelConfig.getReasoningEffort().isBlank()) ? modelConfig.getReasoningEffort() : "low";
            ReasoningConfigUtil.apply(requestBody, provider.getType(),
                    modelConfig == null ? null : modelConfig.getThinkingEnabled(), reasoningEffort);

            java.net.http.HttpRequest.Builder reqBuilder = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(chatUrl))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(300));
            if (apiKey != null && !apiKey.isEmpty()) {
                reqBuilder.header("Authorization", provider.authHeaderValue());
            }
            reqBuilder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                    objectMapper.writeValueAsString(requestBody)));

            java.net.http.HttpResponse<String> response = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                    .send(reqBuilder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            String responseBody = response.body();

            // 解析 OpenAI 兼容格式
            Map<String, Object> responseMap = objectMapper.readValue(responseBody, new TypeReference<>() {});
            List<Map<String, Object>> choices = (List<Map<String, Object>>) responseMap.get("choices");
            if (choices != null && !choices.isEmpty()) {
                Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
                return (String) message.get("content");
            }

            throw new BusinessException("大模型返回格式异常");
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("调用大模型失败", e);
            throw new BusinessException("调用大模型失败: " + e.getMessage());
        }
    }

    private String formatTableClassMappingPrompt(String tableInfo, String classInfo) {
        return String.format("""
                # 本体属性 ↔ 数据库表列语义匹配指令（强制完整输出版）

                ## 1. 角色定义
                你是一名严谨的本体工程专家。你的任务：**将关系数据库中每张表的每一个业务列（排除审计/系统字段）与 OWL 本体中定义的数据属性和对象属性进行语义匹配**。
                核心准则：**本体中的每个数据属性和对象属性都必须对应到一张表的某一列（允许置信度为 0），不得遗漏任何一个属性。**

                ## 2. 输入说明
                你将获得两份输入：
                - **本体定义**：包含若干类，每个类有数据属性（propertyIri、propertyLabel、domain 类、range 类型）和对象属性（iri、label、targetType，表示类之间的关系）
                - **数据库表结构**：包含表名、列名、数据类型、注释（如果有）

                %s

                %s

                ## 3. 执行流程（三个阶段，必须顺序完成）

                ### 阶段一：源数据扫描与内部计数（仅在思维中完成，不输出）
                1. 从本体定义中提取所有数据属性，记录：
                   - Total_DataProperties = 数据属性总数
                2. 从本体定义中提取所有对象属性，记录：
                   - Total_ObjectProperties = 对象属性总数
                3. 从数据库表结构中列出所有需要映射的列：
                   - **排除审计/系统字段**：如 id、etl_insert_time、etl_update_time、created_at、updated_at、version、tenant_id 等
                   - **包含外键列**（如 *_id）—— 外键列通常映射到对象属性
                   - Total_Columns_To_Map = 需要映射的列总数（仅用于内部自检）

                ### 阶段二：逐属性匹配与 JSON 生成
                针对阶段一中的**每一个数据属性**，在所有表的待映射列中寻找最佳匹配列（可多属性匹配同一列，也可同一属性的不同列，但每个属性至少产生一条记录）。
                按照下方 **"映射规则"** 和 **"置信度赋值"** 生成一条映射记录。
                **即使没有合适的列，也必须输出一条置信度为 0 的记录**，并在 reason 中说明"无对应属性"。

                ### 阶段三：输出后自检与完整性声明（内部执行，不输出文本）
                - 统计生成的 JSON 数组长度，**必须等于 Total_DataProperties**
                - 如果长度不符，重新检查是否遗漏了任何数据属性

                ## 4. 映射规则（优先级从高到低）
                1. **语义优先**：比较列名（及注释）与属性标签、IRI 中的本地名（localname）
                2. **域匹配**：属性的 domain 类应与表所对应的类匹配（如果已知表的类映射，否则放宽）
                3. **类型兼容**：列的数据类型必须与属性的 range 兼容（例如 string ↔ xsd:string，integer ↔ xsd:integer，必要时允许合理转换）
                4. **外键→对象属性优先**：外键列（如 *_id、*_key）优先匹配对象属性（类之间的关系），而非数据属性
                5. **允许多对多**：多个数据属性可匹配到同一列，同一个数据属性也可匹配到不同表的不同列
                   - 对于本体中的**每一个数据属性**，在所有表的所有待映射列中，找出**最匹配的一列**（如无则 confidence=0）
                   - 输出一条映射记录（属性 → 列）
                   - 因此最终记录数 = Total_DataProperties
                6. **无匹配时输出最佳猜测**：即使没有合适属性，也给出置信度 0 的记录，并写明理由

                ## 5. 置信度赋值标准
                | 置信度范围 | 判定标准 |
                |-----------|----------|
                | 0.9 – 1.0 | 列名与属性标签高度一致（同义词或直接相同），且类型完全匹配 |
                | 0.7 – 0.89 | 语义相近，存在细微差异（如单复数、大小写、轻微同义词） |
                | 0.5 – 0.69 | 部分匹配，但含义有明显重叠或类型兼容但命名差异较大 |
                | 0.1 – 0.49 | 弱相关，仅有个别关键词相同或类型可转换 |
                | 0         | 无匹配（propertyIri 和 propertyLabel 保持原值，reason 写明"无对应属性"） |

                ## 6. 输出格式（强制）
                - **整个响应必须是一个合法的 JSON 数组**，数组元素为对象，每个对象代表一条映射记录。
                - **禁止在 JSON 数组之外输出任何文字**（包括解释、标记、前后缀）。
                - 每条记录必须包含以下字段（请严格按照此顺序和命名）：

                ```json
                [
                  {
                    "propertyIri": "本体中数据属性的完整 IRI",
                    "propertyLabel": "属性标签（若有）",
                    "domainClass": "属性的 domain 类名",
                    "rangeType": "属性的 range 类型",
                    "matchedTable": "匹配到的数据库表名",
                    "matchedColumn": "匹配到的列名",
                    "confidence": 0.0,
                    "reason": "一句话解释匹配依据（中文）"
                  }
                ]
                ```
                如果某个数据属性找不到匹配列，matchedTable 和 matchedColumn 填空字符串 ""，confidence 为 0，reason 写"无对应属性"。

                ## 7. 反偷懒 / 反遗漏强制指令
                ❌ 禁止省略任何数据属性（每个属性必须有一条记录）
                ❌ 禁止输出不完整的 JSON（须能通过 JSON 解析）
                ❌ 禁止在 JSON 外输出任何解释或额外文本
                ❌ 禁止因为"没有合适列"而跳过某个属性（必须输出 confidence=0 的记录）

                请严格按照上述指令执行，立即开始解析输入并输出 JSON 数组。
                """, tableInfo, classInfo);
    }

    private String buildFieldMappingSystemPrompt(String tableName, TableSchema tableSchema,
                                                  ObjectType objectType, List<ObjectType> allTypes,
                                                  List<LinkType> allLinkTypes) {
        StringBuilder fieldInfo = new StringBuilder();
        fieldInfo.append("表名: ").append(tableName).append("\n");
        if (tableSchema != null && tableSchema.getColumns() != null) {
            for (TableSchema.ColumnSchema col : tableSchema.getColumns()) {
                fieldInfo.append("  - ").append(col.getName()).append(" (").append(col.getType()).append(")");
                if (col.getComment() != null) fieldInfo.append(": ").append(col.getComment());
                fieldInfo.append("\n");
            }
        }

        StringBuilder classProperties = new StringBuilder();
        if (objectType != null) {
            classProperties.append("目标本体类: ").append(objectType.getLabel())
                    .append(" (IRI: ").append(objectType.getIri()).append(")\n");

            if (objectType.getPropertiesJson() != null) {
            try {
                List<Map<String, Object>> props = objectMapper.readValue(
                        objectType.getPropertiesJson(), new TypeReference<>() {});
                if (!props.isEmpty()) {
                    classProperties.append("数据属性:\n");
                    for (Map<String, Object> prop : props) {
                        classProperties.append("  - IRI: ").append(prop.get("iri"))
                                .append(", Label: ").append(prop.get("label"))
                                .append(", DataType: ").append(prop.getOrDefault("dataType", "string"));
                        if (prop.get("description") != null) {
                            classProperties.append(", 描述: ").append(prop.get("description"));
                        }
                        classProperties.append("\n");
                    }
                }
            } catch (Exception e) {
                log.warn("解析属性JSON失败: {}", e.getMessage());
            }
            }
        }

        // 收集该类的对象属性（LinkType 中 sourceType 匹配且 targetType 非 XSD 类型）
        StringBuilder objPropInfo = new StringBuilder();
        if (objectType != null && allLinkTypes != null && objectType.getIri() != null) {
            List<LinkType> classObjProps = allLinkTypes.stream()
                    .filter(lt -> objectType.getIri().equals(lt.getSourceType()) && !isXsdDatatype(lt.getTargetType()))
                    .toList();
            if (!classObjProps.isEmpty()) {
                objPropInfo.append("对象属性（类之间的关系）:\n");
                for (LinkType lt : classObjProps) {
                    objPropInfo.append("  - IRI: ").append(lt.getIri())
                            .append(", Label: ").append(lt.getLabel())
                            .append(", 目标类: ").append(lt.getTargetType());
                    if (lt.getDescription() != null) {
                        objPropInfo.append(", 描述: ").append(lt.getDescription());
                    }
                    objPropInfo.append("\n");
                }
            }
        }


        String prompt = """
                # 本体类的数据属性和对象属性 ↔ 数据库表列语义匹配指令（强制完整输出版）

                ## 1. 角色定义
                你是一名严谨的本体工程专家。你的任务：**将OWL TTL文件中定义的类的数据属性、对象属性与数据库表的每一个业务列（排除审计/系统字段）进行语义匹配**。
                核心准则：
                - **多个类可以对应同一张表，每个类都要在所有数据库表中都要遍历检查一遍**
                - **本体中的每个类的所有数据属性都必须对应到表的一列（允许置信度为 0），不得遗漏任何一个数据属性。**
                - **本体中的每个类的所有对象属性（类之间的关系）尽可能对应到表的一列（通常是外键列），不得遗漏任何一个对象属性。**

                ## 2. 输入说明
                你将获得两份输入：
                - **本体定义**：包含目标类的数据属性（propertyIri、propertyLabel、dataType）和对象属性（iri、label、目标类）
                - **数据库表结构**：包含列名、数据类型、注释（如果有）

                ## 3. 执行流程（三个阶段，必须顺序完成）

                ### 阶段一：源数据扫描与内部计数（仅在思维中完成，不输出）
                1. 从本体定义中提取所有类的所有数据属性，记录：
                   - Total_DataProperties = 数据属性总数
                2. 从本体定义中提取所有类的所有对象属性，记录：
                   - Total_ObjectProperties = 对象属性总数
                3. 从数据库表结构中列出所有需要映射的列：
                   - **排除审计/系统字段**：如 id、etl_insert_time、etl_update_time、created_at、updated_at、version、tenant_id 等
                   - **包含外键列**（如 *_id、*_key）—— 外键列优先匹配对象属性
                   - Total_Columns_To_Map = 需要映射的列总数

                ### 阶段二：分类匹配与 JSON 生成

                #### 2a. 数据属性匹配（dataPropertyMappings）
                针对**每类的每一个数据属性**，在表的所有待映射列中寻找最佳匹配列。
                - 按语义相似度匹配（列名 ↔ 属性标签/IRI localname）
                - 类型需兼容（列类型 ↔ 属性 dataType）
                - **每个数据属性至少产生一条记录**，无匹配则 confidence=0

                #### 2b. 对象属性匹配（objectPropertyMappings）
                针对**每个类的每一个对象属性（类之间的关系）**，在表的所有待映射列中寻找最佳匹配列。
                - **外键列优先匹配对象属性**：如 user_id → hasUser, department_id → belongsToDepartment
                - 对象属性表示当前类个体与目标类个体之间的关系，其值应为目标类表中的个体标识（如主键 ID）
                - 匹配时参考对象属性的 label、IRI localname 与列名的语义对应关系
                - **每个对象属性至少产生一条记录**，无匹配则 confidence=0，同时基于TTL文件中有个体的例子，参考生成一个默认值，填写在返回报文中

                ### 阶段三：输出后自检与完整性声明（内部执行，不输出文本）
                - 统计 dataPropertyMappings 数组长度，**必须等于 Total_DataProperties**
                - 统计 objectPropertyMappings 数组长度，**必须等于 Total_ObjectProperties**
                - 如果长度不符，重新检查是否遗漏了任何属性

                ## 4. 映射规则（优先级从高到低）
                1. **语义优先**：比较列名（及注释）与属性标签、IRI 中的本地名（localname）
                2. **外键→对象属性优先**：外键列（*_id、*_key 等）应优先匹配对象属性
                3. **域匹配**：属性的 domain 类应与目标类匹配
                4. **类型兼容**：列的数据类型必须与属性的 range 兼容（例如 string ↔ xsd:string，integer ↔ xsd:integer）
                5. **允许多对多**：多个属性可匹配到同一列，同一个属性也可匹配到不同列
                6. **无匹配时输出最佳猜测**：即使没有合适列，也给出置信度 0 的记录

                ## 5. 置信度赋值标准（0-10 分制）
                | 置信度范围 | 判定标准 |
                |-----------|----------|
                | 9 – 10    | 列名与属性标签高度一致（同义词或直接相同），且类型/目标类完全匹配 |
                | 7 – 8     | 语义相近，存在细微差异（如单复数、大小写、轻微同义词） |
                | 5 – 6     | 部分匹配，但含义有明显重叠或类型兼容但命名差异较大 |
                | 1 – 4     | 弱相关，仅有个别关键词相同或类型可转换 |
                | 0         | 无匹配（reason 写明"无对应属性"或"无对应外键列"） |

                ## 6. 输出格式（强制）
                - **整个响应必须是一个合法的 JSON 对象**，包含两个数组：dataPropertyMappings 和 objectPropertyMappings。
                - **禁止在 JSON 对象之外输出任何文字**（包括解释、标记、前后缀）。

                ```json
                {
                  "dataPropertyMappings": [
                    {
                      "propertyIri": "数据属性的完整 IRI",
                      "propertyLabel": "属性标签",
                      "column": "匹配到的列名",
                      "columnType": "列的数据类型",
                      "columnComment": "列的注释（若有，否则空字符串）",
                      "dataType": "映射后的 XSD 类型（如 xsd:string）",
                      "transformRule": "转换规则（如 直接映射、类型转换 等）",
                      "confidence": 9,
                      "reason": "一句话解释匹配依据（中文）"
                    }
                  ],
                  "objectPropertyMappings": [
                    {
                      "objectPropertyIri": "对象属性的完整 IRI",
                      "objectPropertyLabel": "对象属性标签",
                      "targetClassIri": "目标类的 IRI",
                      "targetClassLabel": "目标类标签（若有）",
                      "matchedColumn": "匹配到的外键列名",
                      "confidence": 9,
                      "reason": "一句话解释匹配依据（中文）"
                    }
                  ]
                }
                ```
                - dataPropertyMappings 中，如果某个数据属性找不到匹配列，column 填空字符串 ""，confidence 为 0，reason 写"无对应属性"。
                - objectPropertyMappings 中，如果某个对象属性找不到匹配外键列，matchedColumn 需要填写一个默认值，confidence 为 -，reason 写"无对应外键列，AI自动生成"。

                ## 7. 对象属性映射特别说明
                - **对象属性的值来源**：对象属性表示类之间的关系，其值（个体值）应从关联的目标类对应的表中选择个体标识（通常是目标表的主键列）。
                - 例如：类"订单"有对象属性"belongsToCustomer"指向类"客户"，则 orders 表中的 customer_id 列应映射到对象属性 belongsToCustomer，实际数据实例化时，customer_id 的值应匹配客户表中的客户个体标识。
                - 这意味着对象属性映射的是"关系"，而非直接的数据值。

                ## 8. 反偷懒 / 反遗漏强制指令
                ❌ 禁止省略任何数据属性（每个属性必须在 dataPropertyMappings 中有一条记录）
                ❌ 禁止省略任何对象属性（每个属性必须在 objectPropertyMappings 中有一条记录）
                ❌ 禁止输出不完整的 JSON（须能通过 JSON 解析）
                ❌ 禁止在 JSON 外输出任何解释或额外文本
                ❌ 禁止因为"没有合适列"而跳过某个属性（必须输出 confidence=0 的记录）

                ⚠️ 关键提醒：
                - dataPropertyMappings 数组长度必须等于上方本体定义中列出的「数据属性」总数
                - objectPropertyMappings 数组长度必须等于上方本体定义中列出的「对象属性」总数
                - 输出前请逐一核对：每个数据属性是否都有一条对应记录？每个对象属性是否都有一条对应记录？
                - 如果数量不匹配，说明存在遗漏，必须补充完整后再输出

                请严格按照上述指令执行，立即开始解析输入并输出 JSON 对象。

                输入数据

                数据库表结构：
                %s

                本体定义：
                %s
                %s
                """.formatted(fieldInfo.toString(), classProperties.toString(), objPropInfo.toString());

        return prompt;
    }

    private List<Map<String, String>> parseTableClassMappingResponse(String llmResponse) {
        String json = extractJson(llmResponse);
        try {
            List<Map<String, Object>> mappings = objectMapper.readValue(json, new TypeReference<>() {});
            // 标准化字段名（使用 Object 类型兼容 LLM 可能输出的数字 confidence）
            return mappings.stream().map(m -> {
                Map<String, String> normalized = new LinkedHashMap<>();
                normalized.put("tableName", getString(m, "tableName", "table_name", "matchedTable"));
                normalized.put("classIri", getString(m, "classIri", "class_iri", "domainClass"));
                normalized.put("classLabel", getString(m, "classLabel", "class_label"));
                normalized.put("propertyIri", getString(m, "propertyIri", "property_iri"));
                normalized.put("propertyLabel", getString(m, "propertyLabel", "property_label"));
                normalized.put("columnName", getString(m, "columnName", "column_name", "matchedColumn"));
                normalized.put("confidence", getString(m, "confidence", "0.5"));
                normalized.put("reason", getString(m, "reason"));
                return normalized;
            }).collect(Collectors.toList());
        } catch (Exception e) {
            throw new BusinessException("解析映射结果失败: " + e.getMessage());
        }
    }

    /**
     * 字段映射解析结果，包含数据属性映射和对象属性映射
     */
    private record FieldMappingResult(
            List<MappingSuggestion.FieldMapping> dataPropertyMappings,
            List<MappingSuggestion.ObjectPropertyMapping> objectPropertyMappings
    ) {}

    private FieldMappingResult parseFieldMappingResponse(String llmResponse,
                                                                             String classIri, String classLabel) {
        String json = extractFieldMappingJson(llmResponse);
        List<MappingSuggestion.FieldMapping> dataMappings = List.of();
        List<MappingSuggestion.ObjectPropertyMapping> objMappings = List.of();
        try {
            // 尝试解析为新对象格式 {dataPropertyMappings: [...], objectPropertyMappings: [...]}
            try {
                Map<String, Object> result = objectMapper.readValue(json, new TypeReference<>() {});
                if (result.containsKey("dataPropertyMappings")) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> dpList = (List<Map<String, Object>>) result.get("dataPropertyMappings");
                    if (dpList != null) {
                        dataMappings = dpList.stream().map(m -> MappingSuggestion.FieldMapping.builder()
                                .column(getString(m, "column", "column_name", "matchedColumn"))
                                .columnType(getString(m, "columnType", "column_type"))
                                .columnComment(getString(m, "columnComment", "column_comment"))
                                .propertyIri(getString(m, "propertyIri", "property_iri"))
                                .propertyLabel(getString(m, "propertyLabel", "property_label"))
                                .dataType(getString(m, "dataType", "data_type", "xsd:string"))
                                .transformRule(getString(m, "transformRule", "transform_rule", "直接映射"))
                                .confidence(parseConfidence(m, "confidence", 0.5))
                                .reason(getString(m, "reason"))
                                .status("suggested")
                                .build()
                        ).collect(Collectors.toList());
                        log.info("解析数据属性映射成功: {} 条", dataMappings.size());
                    }
                }
                if (result.containsKey("objectPropertyMappings")) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> opList = (List<Map<String, Object>>) result.get("objectPropertyMappings");
                    if (opList != null) {
                        objMappings = opList.stream().map(m -> MappingSuggestion.ObjectPropertyMapping.builder()
                                .objectPropertyIri(getString(m, "objectPropertyIri", "objectProperty_iri"))
                                .objectPropertyLabel(getString(m, "objectPropertyLabel", "objectProperty_label"))
                                .sourceClassIri(classIri)
                                .targetClassIri(getString(m, "targetClassIri", "targetClass_iri", "targetType"))
                                .targetClassLabel(getString(m, "targetClassLabel", "targetClass_label"))
                                .matchedColumn(getString(m, "matchedColumn", "matched_column", "column"))
                                .confidence(parseConfidence(m, "confidence", 0.5))
                                .reason(getString(m, "reason"))
                                .status("suggested")
                                .build()
                        ).collect(Collectors.toList());
                        log.info("解析对象属性映射成功: {} 条", objMappings.size());
                    }
                }
                if (!dataMappings.isEmpty() || !objMappings.isEmpty()) {
                    return new FieldMappingResult(dataMappings, objMappings);
                }
            } catch (Exception ignored) {
                // 不是新格式，尝试旧格式
            }

            // 尝试旧格式 {mappings: [...], _integrity: {...}}
            try {
                Map<String, Object> result = objectMapper.readValue(json, new TypeReference<>() {});
                if (result.containsKey("mappings")) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> mappings = (List<Map<String, Object>>) result.get("mappings");
                    if (mappings != null) {
                        log.info("解析字段映射成功（旧对象格式）: {} 条映射, _integrity={}", mappings.size(), result.get("_integrity"));
                        dataMappings = mappings.stream().map(m -> MappingSuggestion.FieldMapping.builder()
                                .column(getString(m, "columnName", "column_name", "column"))
                                .columnType(getString(m, "columnType", "column_type"))
                                .columnComment(getString(m, "columnComment", "column_comment"))
                                .propertyIri(getString(m, "propertyIri", "property_iri"))
                                .propertyLabel(getString(m, "propertyLabel", "property_label"))
                                .dataType(getString(m, "dataType", "data_type", "xsd:string"))
                                .transformRule(getString(m, "transformRule", "transform_rule", "直接映射"))
                                .confidence(parseConfidence(m, "confidence", 0.5))
                                .reason(getString(m, "reason"))
                                .status("suggested")
                                .build()
                        ).collect(Collectors.toList());
                        return new FieldMappingResult(dataMappings, objMappings);
                    }
                }
            } catch (Exception ignored) {
                // 不是对象格式，尝试列表格式
            }

            // 回退：旧格式列表 [{column, propertyIri, ...}]
            List<Map<String, Object>> items = objectMapper.readValue(json, new TypeReference<>() {});
            dataMappings = items.stream().map(m -> MappingSuggestion.FieldMapping.builder()
                    .column(getString(m, "column", "column_name", "matchedColumn"))
                    .columnType(getString(m, "columnType", "column_type"))
                    .columnComment(getString(m, "columnComment", "column_comment"))
                    .propertyIri(getString(m, "propertyIri", "property_iri"))
                    .propertyLabel(getString(m, "propertyLabel", "property_label"))
                    .dataType(getString(m, "dataType", "data_type", "xsd:string"))
                    .transformRule(getString(m, "transformRule", "transform_rule", "直接映射"))
                    .confidence(parseConfidence(m, "confidence", 0.5))
                    .reason(getString(m, "reason"))
                    .status(getString(m, "status", "suggested"))
                    .build()
            ).collect(Collectors.toList());
            return new FieldMappingResult(dataMappings, objMappings);
        } catch (Exception e) {
            throw new BusinessException("解析字段映射结果失败: " + e.getMessage());
        }
    }

    private String getString(Map<String, Object> m, String... keys) {
        for (String key : keys) {
            Object val = m.get(key);
            if (val != null && !val.toString().isEmpty()) return val.toString();
        }
        return "";
    }

    private double parseDouble(Map<String, Object> m, String key, double defaultValue) {
        Object val = m.get(key);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        }
        return defaultValue;
    }

    /** 将置信度归一化到 0-1 区间（LLM 可能返回 0-10 分制） */
    private double parseConfidence(Map<String, Object> m, String key, double defaultValue) {
        double raw = parseDouble(m, key, defaultValue);
        if (raw > 1.0) {
            return raw / 10.0;
        }
        return raw;
    }

    /**
     * 计算表名与类标签/IRI 的语义相似度评分（启发式表→类匹配）
     */
    private int calculateNameSimilarity(String tableName, String classLabel, String classIri) {
        if (tableName == null || tableName.isBlank()) return 0;
        String tbl = tableName.toLowerCase().replace("_", "").replace("-", "").trim();

        // 提取 IRI localname（# 或 / 之后的部分）
        String iriLocal = "";
        if (classIri != null && !classIri.isBlank()) {
            String iri = classIri.trim();
            int idx = Math.max(iri.lastIndexOf('#'), iri.lastIndexOf('/'));
            iriLocal = (idx >= 0) ? iri.substring(idx + 1).toLowerCase() : iri.toLowerCase();
        }

        String label = (classLabel != null && !classLabel.isBlank())
                ? classLabel.toLowerCase().replace(" ", "").replace("_", "").trim()
                : "";

        // 完全匹配
        if (tbl.equals(label) || tbl.equals(iriLocal)) return 100;
        // 包含关系
        if ((!label.isEmpty() && (tbl.contains(label) || label.contains(tbl)))
                || (!iriLocal.isEmpty() && (tbl.contains(iriLocal) || iriLocal.contains(tbl)))) return 80;
        // 单词级别重叠（拆分驼峰/下划线后比较）
        String[] tblWords = tableName.toLowerCase().split("[_\\s]|(?<=[a-z])(?=[A-Z])");
        int matchCount = 0;
        for (String word : tblWords) {
            if (word.length() >= 3 && ((!label.isEmpty() && label.contains(word))
                    || (!iriLocal.isEmpty() && iriLocal.contains(word)))) {
                matchCount++;
            }
        }
        if (matchCount > 0) return 40 + matchCount * 10;
        return 0;
    }

    /**
     * 判断 URI 是否为 XSD 基础数据类型（而非对象类）
     */
    private boolean isXsdDatatype(String uri) {
        if (uri == null || uri.isBlank()) return false;
        String u = uri.trim();
        return u.startsWith("http://www.w3.org/2001/XMLSchema#")
                || u.startsWith("http://www.w3.org/2000/10/XMLSchema#")
                || u.startsWith("http://www.w3.org/1999/02/22-rdf-syntax-ns#")
                || u.equals("http://www.w3.org/2000/01/rdf-schema#Literal");
    }

    private String extractFieldMappingJson(String text) {
        if (text == null) return "[]";

        String trimmed = text.trim();

        // 直接合法的JSON（对象或数组）
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return trimmed;
        }

        // 尝试从 markdown 代码块提取
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("```(?:json)?\\s*\\n([\\s\\S]*?)\\n?```").matcher(text);
        if (m.find()) {
            String block = m.group(1).trim();
            if ((block.startsWith("{") && block.endsWith("}"))
                    || (block.startsWith("[") && block.endsWith("]"))) return block;
        }

        // 尝试找到 JSON 对象 { ... } 区间
        int objStart = text.indexOf('{');
        int objEnd = text.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) {
            return text.substring(objStart, objEnd + 1);
        }

        // 回退：查找数组 [ ... ] 区间
        int arrStart = text.indexOf('[');
        int arrEnd = text.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart) {
            return text.substring(arrStart, arrEnd + 1);
        }

        return "[]";
    }

    private String extractJson(String text) {
        if (text == null) return "{}";

        String trimmed = text.trim();

        // 直接合法的JSON（对象或数组）
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return trimmed;
        }

        // 尝试从 markdown 代码块提取
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("```(?:json)?\\s*\\n([\\s\\S]*?)\\n?```").matcher(text);
        if (m.find()) {
            String block = m.group(1).trim();
            if ((block.startsWith("{") && block.endsWith("}"))
                    || (block.startsWith("[") && block.endsWith("]"))) return block;
        }

        // 尝试找到 JSON 对象 { ... } 区间（优先于数组，因为期望返回的是对象）
        int objStart = text.indexOf('{');
        int objEnd = text.lastIndexOf('}');
        if (objStart >= 0 && objEnd > objStart) {
            return text.substring(objStart, objEnd + 1);
        }

        // 回退：查找数组 [ ... ] 区间
        int arrStart = text.indexOf('[');
        int arrEnd = text.lastIndexOf(']');
        if (arrStart >= 0 && arrEnd > arrStart) {
            return text.substring(arrStart, arrEnd + 1);
        }

        return "{}";
    }

    /**
     * 从DeepSeek Reasoner的推理文本中提取映射关系
     * 匹配模式如：
     *   "1. biz_customer_profile -> Customer (IRI: http://ontomind.org/ontology#Customer)"
     *   "biz_customer_profile -> Customer"
     *   "1. biz_customer_profile → Customer"
     *   "表名: xxx -> 类名: yyy"
     * 也尝试匹配有置信度的行如：
     *   "1. biz_customer_profile -> Customer  置信度: 0.9"
     */
    private List<Map<String, String>> extractMappingsFromReasoning(String reasoning) {
        List<Map<String, String>> mappings = new java.util.ArrayList<>();
        if (reasoning == null || reasoning.trim().isEmpty()) return mappings;

        String ONTOLOGY_BASE = "http://ontomind.org/ontology#";

        // 模式1: 编号. 表名 -> 类名 (IRI: xxx), 可能带置信度
        // 如 "1. biz_customer_profile -> Customer (IRI: http://ontomind.org/ontology#Customer)" 或
        //    "1. biz_customer_profile -> Customer (置信度: 0.9)"
        java.util.regex.Pattern p1 = java.util.regex.Pattern.compile(
                "\\d+\\.\\s*(\\w+)\\s*[-—→>]+\\s*(\\w+)(?:\\s*\\([^)]*\\))?");

        // 模式2: 表名 -> 类名（不带编号）
        java.util.regex.Pattern p2 = java.util.regex.Pattern.compile(
                "^(?:-|\\*|•|·)?\\s*(\\w+)\\s*[-—→>]+\\s*(\\w+)\\s*[-—→:]*\\s*(\\w+)?", java.util.regex.Pattern.MULTILINE);

        // 先尝试模式1（带编号，更精确）
        java.util.regex.Matcher m1 = p1.matcher(reasoning);
        java.util.Set<String> seen = new java.util.HashSet<>();

        while (m1.find()) {
            String tableName = m1.group(1);
            String className = m1.group(2);
            // 过滤掉非表名的匹配（表名通常包含下划线或特定前缀）
            if (tableName.length() < 3 || className.length() < 2) continue;
            // 过滤掉常见非表名/类名的词
            if (Set.of("我们", "因为", "所以", "这个", "那个", "可以", "可能", "应该",
                    "需要", "没有", "不是", "就是", "但是", "如果", "虽然", "注意",
                    "步骤", "分析", "结论", "置信度", "理由", "理由说明", "对应", "匹配",
                    "映射", "字段", "属性", "标签", "类型", "类名", "表名", "值").contains(tableName)) continue;
            if (seen.contains(tableName)) continue;
            seen.add(tableName);

            Map<String, String> mapping = new LinkedHashMap<>();
            mapping.put("tableName", tableName);
            mapping.put("classIri", ONTOLOGY_BASE + className);
            mapping.put("classLabel", className);
            mapping.put("confidence", "0.8");
            mapping.put("reason", "从AI推理文本中提取");
            mappings.add(mapping);
        }

        // 如果模式1没找到足够的结果，尝试模式2
        if (mappings.size() < 3) {
            java.util.regex.Matcher m2 = p2.matcher(reasoning);
            while (m2.find()) {
                String tableName = m2.group(1);
                String className = m2.group(2);
                if (tableName.length() < 3 || className.length() < 2) continue;
                if (Set.of("我们", "因为", "所以", "这个", "那个", "可以", "可能", "应该",
                        "需要", "没有", "不是", "就是", "但是", "如果", "虽然", "注意",
                        "步骤", "分析", "结论", "置信度", "理由", "对应", "匹配",
                        "映射", "字段", "属性", "标签", "类型").contains(tableName)) continue;
                if (seen.contains(tableName)) continue;
                seen.add(tableName);

                Map<String, String> mapping = new LinkedHashMap<>();
                mapping.put("tableName", tableName);
                mapping.put("classIri", ONTOLOGY_BASE + className);
                mapping.put("classLabel", className);
                mapping.put("confidence", "0.7");
                mapping.put("reason", "从AI推理文本中提取");
                mappings.add(mapping);
            }
        }

        return mappings;
    }

    // ==================== 降级匹配 ====================

    private List<Map<String, String>> fallbackTableClassMapping(List<TableSchema> tables, List<ObjectType> objectTypes) {
        List<Map<String, String>> mappings = new ArrayList<>();

        for (TableSchema table : tables) {
            String tableName = table.getTableName().toLowerCase()
                    .replace("t_", "").replace("_", "");
            ObjectType bestMatch = null;
            int bestScore = 0;

            for (ObjectType ot : objectTypes) {
                String label = ot.getLabel() != null ? ot.getLabel().toLowerCase() : "";
                String localName = extractLocalName(ot.getIri()).toLowerCase();
                int score = 0;

                if (tableName.contains(label) || label.contains(tableName)) score += 3;
                if (tableName.contains(localName) || localName.contains(tableName)) score += 3;

                // 字段名与属性名的交叉匹配
                if (table.getColumns() != null && ot.getPropertiesJson() != null) {
                    try {
                        List<Map<String, Object>> props = objectMapper.readValue(
                                ot.getPropertiesJson(), new TypeReference<>() {});
                        for (TableSchema.ColumnSchema col : table.getColumns()) {
                            String colName = col.getName().toLowerCase();
                            for (Map<String, Object> prop : props) {
                                String propLabel = String.valueOf(prop.getOrDefault("label", "")).toLowerCase();
                                if (colName.contains(propLabel) || propLabel.contains(colName)) score += 1;
                            }
                        }
                    } catch (Exception ignored) {}
                }

                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = ot;
                }
            }

            if (bestMatch != null) {
                Map<String, String> mapping = new LinkedHashMap<>();
                mapping.put("tableName", table.getTableName());
                mapping.put("classIri", bestMatch.getIri());
                mapping.put("classLabel", bestMatch.getLabel());
                mapping.put("confidence", String.valueOf(Math.min(0.9, bestScore * 0.15)));
                mapping.put("reason", "系统自动匹配(名称相似度)");
                mappings.add(mapping);
            }
        }
        return mappings;
    }

    private List<MappingSuggestion.FieldMapping> fallbackFieldMapping(TableSchema tableSchema,
                                                                       ObjectType objectType,
                                                                       String classIri, String classLabel) {
        List<MappingSuggestion.FieldMapping> mappings = new ArrayList<>();

        List<Map<String, Object>> properties = new ArrayList<>();
        if (objectType != null && objectType.getPropertiesJson() != null) {
            try {
                properties = objectMapper.readValue(objectType.getPropertiesJson(), new TypeReference<>() {});
            } catch (Exception ignored) {}
        }

        if (tableSchema.getColumns() != null) {
            for (TableSchema.ColumnSchema col : tableSchema.getColumns()) {
                MappingSuggestion.FieldMapping.FieldMappingBuilder builder = MappingSuggestion.FieldMapping.builder()
                        .column(col.getName())
                        .columnType(col.getType())
                        .columnComment(col.getComment())
                        .status("suggested")
                        .confidence(0.5)
                        .transformRule("直接映射");

                // 尝试按名称匹配
                String colName = col.getName().toLowerCase();
                for (Map<String, Object> prop : properties) {
                    String propLabel = String.valueOf(prop.getOrDefault("label", "")).toLowerCase();
                    String propIri = String.valueOf(prop.getOrDefault("iri", ""));
                    String localName = extractLocalName(propIri).toLowerCase();

                    if (colName.equals(propLabel) || colName.equals(localName)
                            || colName.contains(propLabel) || propLabel.contains(colName)) {
                        // ★ 数据属性 range 键已统一为 range（旧数据可能是 dataType），先读 range 再回退
                        String propDataType = prop.get("range") != null ? String.valueOf(prop.get("range"))
                                : prop.get("dataType") != null ? String.valueOf(prop.get("dataType")) : null;
                        builder.propertyIri(propIri)
                               .propertyLabel(String.valueOf(prop.getOrDefault("label", localName)))
                               .dataType(propDataType != null && !propDataType.isBlank()
                                       ? propDataType : mapSqlTypeToXsd(col.getType()))
                               .confidence(0.7);
                        break;
                    }
                }

                // 如果没有匹配到属性，使用默认
                if (builder.build().getPropertyIri() == null || builder.build().getPropertyIri().isEmpty()) {
                    String defaultIri = classIri + "/" + col.getName();
                    builder.propertyIri(defaultIri)
                           .propertyLabel(col.getComment() != null ? col.getComment() : col.getName())
                           .dataType(mapSqlTypeToXsd(col.getType()));
                }

                mappings.add(builder.build());
            }
        }

        return mappings;
    }

    private String extractLocalName(String iri) {
        if (iri == null) return "";
        int hash = iri.lastIndexOf('#');
        int slash = iri.lastIndexOf('/');
        int sep = Math.max(hash, slash);
        return sep >= 0 ? iri.substring(sep + 1) : iri;
    }

    /** SQL 列类型 → XSD 类型。统一走 {@link RmlEngineUtils#inferDatatypeFromColumnType}，避免两套推断规则漂移。 */
    private String mapSqlTypeToXsd(String sqlType) {
        String inferred = RmlEngineUtils.inferDatatypeFromColumnType(sqlType);
        return inferred.isEmpty() ? "xsd:string" : inferred;
    }

    private ModelProvider resolveProvider(String providerId) {
        List<ModelProvider> providers = modelConfigService.findActiveProviders();
        if (providers == null || providers.isEmpty()) return null;
        if (providerId != null && !providerId.isEmpty()) {
            return providers.stream().filter(p -> p.getId().equals(providerId))
                    .findFirst().orElse(providers.get(0));
        }
        return providers.get(0);
    }

    private String streamLlmCall(SseEmitter emitter, ModelProvider provider, String modelId,
                                  String systemPrompt, String userPrompt) throws Exception {
        String type = provider.getType().name();
        String apiUrl = normalizeApiUrl(provider.getApiUrl());
        String chatUrl;

        // 智能处理 API URL：如果已包含完整路径则直接使用，否则追加端点
        if (apiUrl.contains("/chat/completions")) {
            // 用户配置的 URL 已包含完整路径，直接使用
            chatUrl = apiUrl;
        } else if ("DEEPSEEK".equalsIgnoreCase(type)) {
            chatUrl = apiUrl + "/chat/completions";
        } else if ("QWEN".equalsIgnoreCase(type)) {
            chatUrl = apiUrl + "/services/aigc/text-generation/generation";
        } else {
            // 智谱等 OpenAI 兼容 API：追加 /chat/completions（用户配置基础路径如 /v4）
            chatUrl = apiUrl + "/chat/completions";
        }

        // 从模型配置中读取 max_tokens 和 temperature（以模型管理页面配置为准，不硬编码默认值）
        Integer maxTokens = null;
        Double temperature = null;
        ModelConfig modelConfig = modelConfigService.findModelConfig(provider.getId(), modelId);
        if (modelConfig != null) {
            if (modelConfig.getMaxTokens() != null) {
                maxTokens = modelConfig.getMaxTokens();
            }
            if (modelConfig.getTemperature() != null) {
                temperature = modelConfig.getTemperature();
            }
        }
        // 未配置 max_tokens 时回退到宽松默认值，避免模型默认值过小（如 4096）截断长映射 JSON
        maxTokens = resolveMaxTokens(maxTokens);

        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", modelId);
        var messages = new java.util.ArrayList<Map<String, String>>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        if (userPrompt != null && !userPrompt.isBlank()) {
            messages.add(Map.of("role", "user", "content", userPrompt));
        }
        // 确保至少有一条 user 消息（智谱等 API 要求 messages 中必须有 user 角色）
        boolean hasUserMessage = messages.stream().anyMatch(m -> "user".equals(m.get("role")));
        if (!hasUserMessage) {
            messages.add(Map.of("role", "user", "content", "请开始处理"));
        }
        requestBody.put("messages", messages);
        if (temperature != null) {
            requestBody.put("temperature", temperature);
        }
        if (maxTokens != null) {
            requestBody.put("max_tokens", maxTokens);
        }
        requestBody.put("stream", true);
        // 思考开关 + 强度：映射是结构化提取任务，未显式配置强度时默认用 low，避免 GLM/Kimi 这类
        // 「思考常开」的推理模型把 max_tokens 预算吃光导致正文 JSON 被截断（"expected close marker for Array"）
        String reasoningEffort = (modelConfig != null && modelConfig.getReasoningEffort() != null
                && !modelConfig.getReasoningEffort().isBlank()) ? modelConfig.getReasoningEffort() : "low";
        ReasoningConfigUtil.apply(requestBody, provider.getType(),
                modelConfig == null ? null : modelConfig.getThinkingEnabled(), reasoningEffort);
        log.info("LLM流式映射请求: model={}, provider={}, maxTokens={}, reasoningEffort={}",
                modelId, type, maxTokens, reasoningEffort);

        java.net.http.HttpClient httpClient = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors());
        java.net.http.HttpRequest.Builder reqBuilder = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(chatUrl))
                .header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofMinutes(360));

        if (provider.getApiKey() != null && !provider.getApiKey().isEmpty()) {
            reqBuilder.header("Authorization", provider.authHeaderValue());
        }

        reqBuilder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                objectMapper.writeValueAsString(requestBody)));

        java.net.http.HttpResponse<java.io.InputStream> response = httpClient.send(
                reqBuilder.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            String errBody = new String(response.body().readAllBytes());
            throw new BusinessException("大模型返回错误: " + response.statusCode() + ", " + errBody);
        }

        StringBuilder fullContent = new StringBuilder();
        StringBuilder reasoningContent = new StringBuilder();
        boolean emitterFailed = false;
        // 心跳线程，每25秒发送一次 SSE comment 保持连接
        java.util.concurrent.ScheduledExecutorService heartbeatExec2 =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "sse-heartbeat");
                    t.setDaemon(true);
                    return t;
                });
        java.util.concurrent.ScheduledFuture<?> heartbeatTask2 =
                heartbeatExec2.scheduleAtFixedRate(() -> {
                    try {
                        emitter.send(SseEmitter.event().comment("."));
                    } catch (Exception ignored) {
                    }
                }, 25, 25, java.util.concurrent.TimeUnit.SECONDS);
        try {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while (!emitterFailed && (line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        String data = line.substring(6).trim();
                        if ("[DONE]".equals(data)) break;
                        try {
                            Map<String, Object> chunk = objectMapper.readValue(data, new TypeReference<>() {});
                            List<Map<String, Object>> choices = (List<Map<String, Object>>) chunk.get("choices");
                            if (choices != null && !choices.isEmpty()) {
                                Map<String, Object> delta = (Map<String, Object>) choices.get(0).get("delta");
                                if (delta != null) {
                                    // DeepSeek Reasoner (R1) 模型返回 reasoning_content 思考过程
                                    String reasoning = (String) delta.get("reasoning_content");
                                    if (reasoning != null && !reasoning.isEmpty()) {
                                        reasoningContent.append(reasoning);
                                        emitter.send(SseEmitter.event()
                                                .name("chunk")
                                                .data(objectMapper.writeValueAsString(Map.of("content", reasoning, "type", "reasoning"))));
                                    }
                                    // 最终答案内容
                                    String content = (String) delta.get("content");
                                    if (content != null) {
                                        fullContent.append(content);
                                        emitter.send(SseEmitter.event()
                                                .name("chunk")
                                                .data(objectMapper.writeValueAsString(Map.of("content", content, "type", "content"))));
                                    }
                                }
                            }
                        } catch (java.io.IOException ioe) {
                            log.warn("SSE emitter 写入失败，客户端可能已断开: {}", ioe.getMessage());
                            emitterFailed = true;
                            break;
                        } catch (Exception parseEx) {
                            // 跳过无法解析的行（LLM返回了非标准chunk格式）
                        }
                    }
                }
            }
        } finally {
            heartbeatTask2.cancel(false);
            heartbeatExec2.shutdown();
        }

        // 移除 <think> 思考标签，只保留正文（某些模型在 content 字段中输出思考过程）
        String result = THINK_PATTERN.matcher(fullContent.toString()).replaceAll("").trim();
        if (result.isEmpty() && !reasoningContent.toString().trim().isEmpty()) {
            log.info("streamLlmCall: content为空，尝试从reasoning_content提取JSON（{}字符）", reasoningContent.length());
            String extracted = extractJson(reasoningContent.toString());
            if (!extracted.equals("{}") && !extracted.equals("[]")) {
                result = extracted;
            } else {
                // 将reasoning原文作为fullContent返回，移除思考标签后让调用方处理
                result = THINK_PATTERN.matcher(reasoningContent.toString()).replaceAll("").trim();
            }
        }
        return result;
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024 * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    // ============================================================
    // 实例化流水线 API 实现
    // ============================================================

    @Override
    @Transactional
    public Map<String, Object> initPipeline(Map<String, Object> request) {
        String name = (String) request.getOrDefault("name", "未命名流水线");
        String mode = (String) request.getOrDefault("mode", "db");
        String description = (String) request.getOrDefault("description", "");
        String ontologyId = (String) request.get("ontologyId");
        String datasourceId = (String) request.get("datasourceId");
        // 多数据源：优先读取 datasourceIds（数组/JSON），回退到单个 datasourceId
        List<String> datasourceIds = parseDatasourceIdList(request.getOrDefault("datasourceIds", request.get("datasourceId")));
        if (datasourceIds.isEmpty() && datasourceId != null && !datasourceId.isBlank()) {
            datasourceIds = List.of(datasourceId);
        }
        String firstDatasourceId = datasourceIds.isEmpty() ? datasourceId : datasourceIds.get(0);
        String datasourceIdsJson = null;
        if (!datasourceIds.isEmpty()) {
            try {
                datasourceIdsJson = objectMapper.writeValueAsString(datasourceIds);
            } catch (JsonProcessingException ignored) {}
        }
        String tenantId = (String) request.getOrDefault("tenantId", "default");
        // 不允许省略 instanceId 后兜底绑 default：那会把任务悄悄绑定到系统默认实例，
        // 一旦实例被删除/租户不一致，执行时就会静默落到默认实例或兜底命名图。
        String instanceId = (String) request.get("instanceId");

        // 校验目标本体实例：必须真实存在且归属所选租户，防止「default 实例」被配置到非 default 租户，
        // 或指向已删除实例导致实例化成功后列表被误判为「已回滚」。
        if (instanceId == null || instanceId.isBlank()) {
            throw new BusinessException("目标本体实例不能为空");
        }
        OntologyInstance targetInstance = instanceRepository.findById(instanceId).orElse(null);
        if (targetInstance == null) {
            throw new BusinessException("目标本体实例不存在: " + instanceId);
        }
        if (!targetInstance.getTenantId().equals(tenantId)) {
            throw new BusinessException("目标本体实例不属于所选租户「" + tenantId + "」，请重新选择");
        }

        // db_only 模式：如果未指定 ontologyId，从实例关联的本体获取
        if ((ontologyId == null || ontologyId.isBlank()) && "db_only".equals(mode)) {
            try {
                OntologyInstance inst = instanceRepository.findById(instanceId).orElse(null);
                if (inst != null && inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                    ontologyId = inst.getOntologyId();
                    log.info("db_only模式：从实例 {} 解析到关联本体 {}", instanceId, ontologyId);
                }
            } catch (Exception e) {
                log.warn("从实例解析本体ID失败: {}", e.getMessage());
            }
        }
        @SuppressWarnings("unchecked")
        List<String> selectedTables = (List<String>) request.get("selectedTables");

        InstantiationTask task = InstantiationTask.builder()
                .name(name)
                .description(description)
                .ontologyId(ontologyId != null ? ontologyId : "")
                .datasourceId(firstDatasourceId)
                .datasourceIds(datasourceIdsJson)
                .tenantId(tenantId)
                .status(InstantiationTask.TaskStatus.DRAFT)
                .currentStep(InstantiationTask.TaskStep.DATA_SOURCE_SELECT)
                .build();

        // 将本体实例ID和流水线模式存入预览信息字段（复用已有字段避免改表）
        try {
            Map<String, Object> ri = new java.util.LinkedHashMap<>();
            if (instanceId != null) ri.put("instanceId", instanceId);
            ri.put("pipelineMode", mode); // 持久化流水线模式，用于列表查询时还原
            task.setResultInfo(objectMapper.writeValueAsString(ri));
        } catch (JsonProcessingException ignored) {}

        task = taskRepository.save(task);

        // 同步 ontologyId 到本体实例，确保 MCP 服务列表等下游功能能发现该实例
        final String finalOntologyId = ontologyId;
        final String finalInstanceId = instanceId;
        final String finalTenantId = tenantId;
        if (finalOntologyId != null && !finalOntologyId.isBlank() && finalInstanceId != null && !finalInstanceId.isBlank()) {
            try {
                instanceRepository.findById(finalInstanceId).ifPresent(inst -> {
                    if (inst.getOntologyId() == null || inst.getOntologyId().isBlank()
                            || !inst.getOntologyId().equals(finalOntologyId)) {
                        inst.setOntologyId(finalOntologyId);
                        instanceRepository.save(inst);
                        log.info("已将本体实例 {} 的 ontologyId 同步为 {} (租户={})", finalInstanceId, finalOntologyId, finalTenantId);
                    }
                });
            } catch (Exception e) {
                log.warn("同步 ontologyId 到实例 {} 失败: {}", instanceId, e.getMessage());
            }
        }

        // 获取本体信息
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("taskId", task.getId());
        result.put("name", task.getName());
        result.put("mode", mode);
        result.put("status", "init");
        result.put("createdAt", task.getCreatedAt().toString());

        // db_ttl / db_only 模式：预拉取本体TTL写为 originalTtl，供后续IRI修正和实例生成使用
        if (("db_ttl".equals(mode) || "db_only".equals(mode)) && ontologyId != null && !ontologyId.isBlank()) {
            try {
                Map<String, Object> fetchReq = new java.util.LinkedHashMap<>();
                fetchReq.put("task_id", task.getId());
                fetchReq.put("ontology_id", ontologyId);
                fetchOntologyTtlForPipeline(fetchReq);
                log.info("{}模式：本体TTL已预取", mode);
            } catch (Exception e) {
                log.warn("{}模式预取本体TTL失败: {}", mode, e.getMessage());
            }
        }

        // 如果有数据源，获取表信息（轻量表摘要，不含列定义；前端 Step1 已改用分页接口，这里不再全量物化列，避免 8 万表 OOM）
        if (!datasourceIds.isEmpty()) {
            try {
                List<Map<String, Object>> summaryTables = buildDataSourceTableSummaries(datasourceIds);
                List<Map<String, Object>> summaryDatasources = collectDatasourceInfos(datasourceIds);
                result.put("tables", summaryTables);
                result.put("datasources", summaryDatasources);
                Map<String, Object> firstDs = summaryDatasources.isEmpty() ? Map.of() : summaryDatasources.get(0);
                result.put("datasourceInfo", Map.of(
                        "id", firstDatasourceId,
                        "name", firstDs.getOrDefault("name", ""),
                        "dbType", firstDs.getOrDefault("dbType", "")
                ));
            } catch (Exception e) {
                log.warn("获取数据源信息失败: {}", e.getMessage());
            }
        }

        // 获取本体类信息
        if (ontologyId != null && !ontologyId.isBlank()) {
            try {
                List<ObjectType> classes = ontologyService.listObjectTypes(ontologyId);
                List<Map<String, Object>> classList = new ArrayList<>();
                int totalDataProps = 0;
                int totalObjProps = 0;
                for (ObjectType cls : classes) {
                    Map<String, Object> clsInfo = new java.util.LinkedHashMap<>();
                    clsInfo.put("name", cls.getLabel() != null ? cls.getLabel() : cls.getIri());
                    clsInfo.put("iri", cls.getIri());
                    clsInfo.put("dataProps", new ArrayList<>());
                    clsInfo.put("objProps", new ArrayList<>());
                    classList.add(clsInfo);
                }
                result.put("classes", classList);
                result.put("totalDataProperties", totalDataProps);
                result.put("totalObjectProperties", totalObjProps);
            } catch (Exception e) {
                log.warn("获取本体类信息失败: {}", e.getMessage());
            }
        }

        // 更新selectedTables到任务
        if (selectedTables != null && !selectedTables.isEmpty()) {
            try {
                task.setFieldPropertyMapping(objectMapper.writeValueAsString(
                        Map.of("selectedTables", selectedTables)));
                taskRepository.save(task);
            } catch (JsonProcessingException ignored) {}
        }

        return result;
    }

    @Override
    public Map<String, Object> getPipelineTask(String taskId) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));
        return convertPipelineTaskToMap(task);
    }

    @Override
    public Map<String, Object> listPipelineTasks(String tenantId, String keyword, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by("createdAt").descending());
        Page<InstantiationTask> taskPage;
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        boolean hasTenant = tenantId != null && !tenantId.isBlank()
                && !"*".equals(tenantId) && !"all".equals(tenantId);

        if (hasKeyword && hasTenant) {
            taskPage = taskRepository.findByTenantIdAndNameContainingIgnoreCaseOrderByCreatedAtDesc(tenantId, keyword, pageable);
        } else if (hasKeyword) {
            taskPage = taskRepository.findByNameContainingIgnoreCaseOrderByCreatedAtDesc(keyword, pageable);
        } else if (hasTenant) {
            taskPage = taskRepository.findByTenantIdOrderByCreatedAtDesc(tenantId, pageable);
        } else {
            taskPage = taskRepository.findAllByOrderByCreatedAtDesc(pageable);
        }
        List<Map<String, Object>> content = taskPage.getContent().stream()
                .map(this::toPipelineTaskSummaryMap)
                .collect(Collectors.toList());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", content);
        result.put("totalElements", taskPage.getTotalElements());
        result.put("totalPages", taskPage.getTotalPages());
        result.put("number", taskPage.getNumber());
        result.put("size", taskPage.getSize());
        return result;
    }

    @Override
    @Transactional
    public void deletePipelineTask(String taskId) {
        if (!taskRepository.existsById(taskId)) {
            throw new NotFoundException("流水线任务不存在: " + taskId);
        }
        taskRepository.deleteById(taskId);
        deleteInstanceOutputDir(taskId);
    }

    @Override
    @Transactional
    public Map<String, Object> batchDeletePipelineTasks(List<String> taskIds) {
        int deleted = 0;
        List<Map<String, String>> errors = new ArrayList<>();

        for (String taskId : taskIds) {
            try {
                if (taskRepository.existsById(taskId)) {
                    taskRepository.deleteById(taskId);
                    deleteInstanceOutputDir(taskId);
                    deleted++;
                } else {
                    errors.add(Map.of("taskId", taskId, "error", "任务不存在"));
                }
            } catch (Exception e) {
                errors.add(Map.of("taskId", taskId, "error", e.getMessage()));
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("total", taskIds.size());
        result.put("deleted", deleted);
        result.put("failed", errors.size());
        result.put("errors", errors);
        return result;
    }

    @Override
    public int rollbackTasksForGraphUri(String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return 0;
        }
        int rolledBack = 0;
        for (InstantiationTask task : taskRepository.findByJenaModelName(graphUri)) {
            rollbackTask(task);
            taskRepository.save(task);
            rolledBack++;
        }
        if (rolledBack > 0) {
            log.info("[实例删除联动] 已回滚 {} 个关联任务 (graphUri={})", rolledBack, graphUri);
        }
        return rolledBack;
    }

    @Override
    public int rollbackTasksForInstanceId(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return 0;
        }
        int rolledBack = 0;
        for (String taskId : taskRepository.findIdsByResultInfoInstanceId(instanceId)) {
            InstantiationTask task = taskRepository.findById(taskId).orElse(null);
            if (task == null) {
                continue;
            }
            rollbackTask(task);
            taskRepository.save(task);
            rolledBack++;
        }
        if (rolledBack > 0) {
            log.info("[实例删除联动] 已回滚 {} 个绑定该实例 id 的任务 (instanceId={})", rolledBack, instanceId);
        }
        return rolledBack;
    }

    @Override
    public int resetOverviewStatsForGraphUri(String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return 0;
        }
        int reset = 0;
        for (InstantiationTask task : taskRepository.findByJenaModelName(graphUri)) {
            try {
                resetTaskStats(task, null);
                taskRepository.save(task);
                reset++;
            } catch (Exception e) {
                log.warn("[清空数据联动] 重置任务 {} 概览统计失败: {}", task.getId(), e.getMessage());
            }
        }
        if (reset > 0) {
            log.info("[清空数据联动] 已重置 {} 个关联任务的概览统计为 0 (graphUri={})", reset, graphUri);
        }
        return reset;
    }

    @Override
    public int rebindTasksToGraphUriAndResetStats(String oldGraphUri, String newGraphUri) {
        if (oldGraphUri == null || oldGraphUri.isBlank() || newGraphUri == null || newGraphUri.isBlank()) {
            return 0;
        }
        int rebound = 0;
        for (InstantiationTask task : taskRepository.findByJenaModelName(oldGraphUri)) {
            try {
                task.setJenaModelName(newGraphUri);
                resetTaskStats(task, newGraphUri);
                taskRepository.save(task);
                rebound++;
            } catch (Exception e) {
                log.warn("[清空数据联动] 重绑任务 {} 命名图失败: {}", task.getId(), e.getMessage());
            }
        }
        if (rebound > 0) {
            log.info("[清空数据联动] 已重绑 {} 个关联任务到新命名图并重置统计 (old={} -> new={})",
                    rebound, oldGraphUri, newGraphUri);
        }
        return rebound;
    }

    /**
     * 把任务 resultInfo 里的概览统计归零（清空数据后的权威结果），并清掉直写遗留的陈旧标记。
     * 三项统计直接归零而非置 null：置 null 会让 /overview-stats 触发后台回填，而回填用 scoped SPARQL
     * 查空图会失败（返回 null），前端回退在线 COUNT 同样因空图失败，最终「实例总数」只能显示 "-"。
     * <p>{@code newGraphUri} 非空时（「换图不删图」重绑场景）同步改写 resultInfo.graphUri，
     * 与 jenaModelName 保持一致，避免残留旧图名（与 {@code InstanceGraphUriRenameMigration} 同口径）。</p>
     */
    private void resetTaskStats(InstantiationTask task, String newGraphUri) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> ri = task.getResultInfo() == null || task.getResultInfo().isBlank()
                ? new LinkedHashMap<>()
                : objectMapper.readValue(task.getResultInfo(), Map.class);
        ri.put("triplesCount", 0);
        ri.put("instanceCount", 0);
        ri.put("classCount", 0);
        // 按类统计同样归空列表（而非 null：null 会触发空图回填失败），避免清空后侧栏残留陈旧类列表
        ri.put("classStats", List.of());
        // 清空是权威结果（全部归零），同时清掉直写遗留的陈旧标记：
        // 否则 /overview-stats 会隐藏这份空列表并持续触发重算，而空图重算只会失败
        ri.remove(OverviewStatsService.KEY_STALE_AT);
        // 业务谓词频次同样归空列表，避免清空后 chat 侧拦截「GROUP BY ?p」仍回陈旧属性频次
        ri.put("propertyStats", List.of());
        if (newGraphUri != null) {
            ri.put("graphUri", newGraphUri);
        }
        task.setResultInfo(objectMapper.writeValueAsString(ri));
    }

    @Override
    public int cleanupOrphanedLoadedTasks() {
        List<String> orphanIds = taskRepository.findOrphanedTaskIds();
        int cleaned = 0;
        for (String id : orphanIds) {
            try {
                InstantiationTask task = taskRepository.findById(id).orElse(null);
                if (task == null) continue;
                rollbackTask(task);
                taskRepository.save(task);
                cleaned++;
            } catch (Exception e) {
                log.warn("[孤儿任务清理] 回滚任务 {} 失败: {}", id, e.getMessage());
            }
        }
        if (cleaned > 0) {
            log.info("[孤儿任务清理] 已回滚 {} 个实例已删除或跨租户绑定的加载任务", cleaned);
        }
        return cleaned;
    }

    @Override
    public int cleanupOrphanedAsyncJobs() {
        java.sql.Timestamp cutoff = new java.sql.Timestamp(PROCESS_START_EPOCH_MS);
        // 三路来源，按 job_id 去重：
        //  (a) 本机上一进程拥有的未完成作业（重启接管，立即失败）；
        //  (b) 任意节点心跳超时的未完成作业（owner 失联）；
        //  (c) 旧数据（无 owner）且在本次启动前创建（升级兼容）。
        // 其它节点心跳正常的作业绝不能动——这是多活与主备接手的关键区别。
        Map<String, Map<String, Object>> orphans = new LinkedHashMap<>();
        try {
            for (Map<String, Object> row : jdbcTemplate.queryForList(
                    "SELECT job_id, task_id, type, status, 'restart' AS reason FROM tm_pipeline_async_job " +
                            "WHERE status NOT IN ('success','failed','skipped','cancelled') " +
                            "AND owner_instance IS NOT NULL AND owner_instance <> ? AND owner_node = ?",
                    pipelineJobRuntime.instanceId(), pipelineJobRuntime.nodeId())) {
                orphans.put(String.valueOf(row.get("job_id")), row);
            }
            for (Map<String, Object> row : jdbcTemplate.queryForList(
                    "SELECT job_id, task_id, type, status, 'stale' AS reason FROM tm_pipeline_async_job " +
                            "WHERE status NOT IN ('success','failed','skipped','cancelled') " +
                            "AND heartbeat_at IS NOT NULL " +
                            "AND heartbeat_at < CURRENT_TIMESTAMP - make_interval(secs => CAST(? AS double precision))",
                    pipelineJobRuntime.staleSeconds())) {
                orphans.putIfAbsent(String.valueOf(row.get("job_id")), row);
            }
            for (Map<String, Object> row : jdbcTemplate.queryForList(
                    "SELECT job_id, task_id, type, status, 'legacy' AS reason FROM tm_pipeline_async_job " +
                            "WHERE status NOT IN ('success','failed','skipped','cancelled') " +
                            "AND owner_instance IS NULL AND created_at < ?",
                    cutoff)) {
                orphans.putIfAbsent(String.valueOf(row.get("job_id")), row);
            }
        } catch (Exception e) {
            log.warn("[孤儿作业清理] 查询未完成作业失败: {}", e.getMessage());
            return 0;
        }
        if (orphans.isEmpty()) {
            purgeOldAsyncJobs();
            return 0;
        }
        int cleaned = 0;
        Set<String> affectedTasks = new LinkedHashSet<>();
        for (Map.Entry<String, Map<String, Object>> entry : orphans.entrySet()) {
            String jobId = entry.getKey();
            Map<String, Object> row = entry.getValue();
            String taskId = row.get("task_id") != null ? String.valueOf(row.get("task_id")) : null;
            String reason = String.valueOf(row.get("reason"));
            String msg;
            switch (reason) {
                case "restart" -> msg = "服务重启，任务中断（本机上一执行进程已退出），请重新执行该步骤。";
                case "stale" -> msg = "作业心跳超时（owner 节点失联），已判失败，请重新执行该步骤。";
                default -> msg = ORPHANED_JOB_MESSAGE;
            }
            try {
                int n = jdbcTemplate.update(
                        "UPDATE tm_pipeline_async_job SET status='failed', error_message=?, " +
                                "updated_at=CURRENT_TIMESTAMP, finished_at=CURRENT_TIMESTAMP " +
                                "WHERE job_id=? AND status NOT IN ('success','failed','skipped','cancelled')",
                        msg, jobId);
                if (n > 0) {
                    cleaned++;
                    if (taskId != null) {
                        affectedTasks.add(taskId);
                    }
                    // 内存里若还残留引用（优雅重启前的残留），同步置失败，避免同一进程内仍显示处理中
                    Map<String, Object> st = step5JobStatus.get(jobId);
                    if (st != null) {
                        st.put("status", "failed");
                        st.put("error", msg);
                    }
                    log.warn("[孤儿作业清理] 作业 {}（{}，任务 {}，原状态 {}，{}）标记为失败",
                            jobId, row.get("type"), taskId, row.get("status"), reason);
                }
            } catch (Exception ex) {
                log.warn("[孤儿作业清理] 作业 {} 标记失败失败: {}", jobId, ex.getMessage());
            }
        }
        pipelineJobRuntime.markTasksFailed(affectedTasks, "作业随服务重启/owner 失联中断，请重新执行");
        purgeOldAsyncJobs();
        return cleaned;
    }

    /** 清理 30 天前的终态作业记录：tm_pipeline_async_job 只是重启恢复用的短期账本，避免无限增长。 */
    private void purgeOldAsyncJobs() {
        try {
            int purged = jdbcTemplate.update(
                    "DELETE FROM tm_pipeline_async_job WHERE status IN ('success','failed','skipped','cancelled') " +
                            "AND COALESCE(updated_at, created_at) < CURRENT_TIMESTAMP - INTERVAL '30 days'");
            if (purged > 0) {
                log.info("[孤儿作业清理] 清理 30 天前的终态作业记录 {} 条", purged);
            }
        } catch (Exception e) {
            log.warn("[孤儿作业清理] 清理历史作业记录失败: {}", e.getMessage());
        }
    }

    /**
     * 把任务从「已加载」回滚为「已回滚」：置 ROLLED_BACK、清空 jenaModelName，并移除 resultInfo 中的
     * instanceId / status / loadStatus / graphUri 引用，使其不再被当作 loaded 实例暴露给前端。
     */
    private void rollbackTask(InstantiationTask task) {
        task.setStatus(InstantiationTask.TaskStatus.ROLLED_BACK);
        task.setJenaModelName(null);
        // 回滚意味着该任务数据已从 TDB2 移除，保留的合成 merged.ttl 不再可复用，一并清理避免磁盘残留
        deleteInstanceOutputDir(task.getId());
        if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                ri.remove("instanceId");
                ri.remove("status");
                ri.remove("loadStatus");
                ri.remove("graphUri");
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            } catch (Exception ignored) {
                // resultInfo 解析失败不阻断回滚：状态与 jenaModelName 已置空，仍可消除孤儿项
            }
        }
    }

    @Override
    @Transactional
    public Map<String, Object> updatePipelineTask(String taskId, Map<String, Object> updates) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        if (updates.containsKey("selectedTables")) {
            try {
                @SuppressWarnings("unchecked")
                List<String> tables = (List<String>) updates.get("selectedTables");
                task.setFieldPropertyMapping(objectMapper.writeValueAsString(
                        Map.of("selectedTables", tables)));
            } catch (JsonProcessingException e) {
                throw new BusinessException("序列化失败: " + e.getMessage());
            }
        }
        if (updates.containsKey("name")) {
            task.setName((String) updates.get("name"));
        }
        if (updates.containsKey("description")) {
            task.setDescription((String) updates.get("description"));
        }
        if (updates.containsKey("ontologyId")) {
            task.setOntologyId((String) updates.get("ontologyId"));
        }
        if (updates.containsKey("datasourceIds")) {
            List<String> ids = parseDatasourceIdList(updates.get("datasourceIds"));
            if (!ids.isEmpty()) {
                try {
                    task.setDatasourceIds(objectMapper.writeValueAsString(ids));
                } catch (JsonProcessingException e) {
                    throw new BusinessException("序列化 datasourceIds 失败: " + e.getMessage());
                }
                task.setDatasourceId(ids.get(0));
            } else {
                task.setDatasourceIds(null);
                task.setDatasourceId(null);
            }
        } else if (updates.containsKey("datasourceId")) {
            // 兼容旧客户端仅传单个 datasourceId：同步为单元素列表
            String dsId = (String) updates.get("datasourceId");
            task.setDatasourceId(dsId);
            if (dsId != null && !dsId.isBlank()) {
                try {
                    task.setDatasourceIds(objectMapper.writeValueAsString(List.of(dsId)));
                } catch (JsonProcessingException e) {
                    throw new BusinessException("序列化 datasourceIds 失败: " + e.getMessage());
                }
            } else {
                task.setDatasourceIds(null);
            }
        }
        if (updates.containsKey("tenantId")) {
            String newTenantId = (String) updates.get("tenantId");
            if (newTenantId == null || newTenantId.isBlank()) {
                throw new BusinessException("租户不能为空");
            }
            task.setTenantId(newTenantId);
            // result_info.tenantId 同步到任务列，避免历史值被装载路径当成真实租户（跨租户写入）。
            try {
                Map<String, Object> ri;
                if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
                    ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                } else {
                    ri = new java.util.LinkedHashMap<>();
                }
                ri.put("tenantId", newTenantId);
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            } catch (Exception e) {
                throw new BusinessException("更新运行信息租户失败: " + e.getMessage());
            }
        }
        if (updates.containsKey("mode")) {
            try {
                Map<String, Object> ri;
                if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
                    ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                } else {
                    ri = new java.util.LinkedHashMap<>();
                }
                ri.put("pipelineMode", updates.get("mode"));
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            } catch (Exception e) {
                throw new BusinessException("更新流水线模式失败: " + e.getMessage());
            }
        }
        if (updates.containsKey("timeFilterConfig")) {
            Object tfc = updates.get("timeFilterConfig");
            if (tfc instanceof Map) {
                try {
                    task.setTimeFilterConfig(objectMapper.writeValueAsString(tfc));
                } catch (JsonProcessingException e) {
                    throw new BusinessException("序列化 timeFilterConfig 失败: " + e.getMessage());
                }
            } else if (tfc instanceof String) {
                task.setTimeFilterConfig((String) tfc);
            }
        }
        if (updates.containsKey("instanceId")) {
            String newInstanceId = (String) updates.get("instanceId");
            // 不允许把绑定置空：置空后再次执行会落到兜底/default 逻辑（历史事故）。
            if (newInstanceId == null || newInstanceId.isBlank()) {
                throw new BusinessException("目标本体实例不能为空");
            }
            OntologyInstance targetInstance = instanceRepository.findById(newInstanceId).orElse(null);
            if (targetInstance == null) {
                throw new BusinessException("目标本体实例不存在: " + newInstanceId);
            }
            if (!targetInstance.getTenantId().equals(task.getTenantId())) {
                throw new BusinessException("目标本体实例不属于所选租户「" + task.getTenantId() + "」，请重新选择");
            }
            try {
                Map<String, Object> ri;
                if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
                    ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                } else {
                    ri = new java.util.LinkedHashMap<>();
                }
                ri.put("instanceId", newInstanceId);
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            } catch (Exception e) {
                throw new BusinessException("更新本体实例ID失败: " + e.getMessage());
            }
        }
        // 租户与实例的最终一致性校验：客户端只改 tenantId、不重选 instanceId 时，旧实例可能仍属于原租户。
        // 跨租户绑定会让装载写进「任务租户」的 TDB2 数据集，而实例元数据在另一个租户 → 数据永远查不到。
        if (updates.containsKey("tenantId") || updates.containsKey("instanceId")) {
            String boundInstanceId = null;
            if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                    Object v = ri.get("instanceId");
                    boundInstanceId = v == null ? null : String.valueOf(v);
                } catch (Exception ignored) {}
            }
            if (boundInstanceId != null && !boundInstanceId.isBlank()) {
                OntologyInstance bound = instanceRepository.findById(boundInstanceId).orElse(null);
                if (bound == null) {
                    throw new BusinessException("当前绑定的目标本体实例已不存在: " + boundInstanceId + "，请重新选择");
                }
                if (task.getTenantId() != null && !task.getTenantId().isBlank()
                        && !task.getTenantId().equals(bound.getTenantId())) {
                    throw new BusinessException("目标本体实例「" + bound.getName() + "」不属于所选租户「"
                            + task.getTenantId() + "」，请重新选择");
                }
            }
        }
        // 接收Agent回调的加载完成数据：fusekiEndpoint / triplesCount / tdbPath / status
        if (updates.containsKey("fusekiEndpoint") || updates.containsKey("triplesCount")
                || updates.containsKey("tdbPath") || updates.containsKey("status")) {
            try {
                Map<String, Object> ri;
                if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
                    ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                } else {
                    ri = new java.util.LinkedHashMap<>();
                }
                if (updates.containsKey("fusekiEndpoint")) {
                    ri.put("fusekiEndpoint", updates.get("fusekiEndpoint"));
                }
                if (updates.containsKey("triplesCount")) {
                    ri.put("triplesCount", updates.get("triplesCount"));
                }
                if (updates.containsKey("tdbPath")) {
                    ri.put("tdbPath", updates.get("tdbPath"));
                }
                if (updates.containsKey("status")) {
                    String statusStr = (String) updates.get("status");
                    ri.put("loadStatus", statusStr);
                    // 同步更新任务状态，确保流水线列表正确显示
                    if ("loaded".equals(statusStr)) {
                        task.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                        task.setCompletedAt(LocalDateTime.now());
                    }
                }
                task.setResultInfo(objectMapper.writeValueAsString(ri));
            } catch (Exception e) {
                throw new BusinessException("更新加载结果失败: " + e.getMessage());
            }
        }

        taskRepository.save(task);
        return convertPipelineTaskToMap(task);
    }

    @Override
    public Map<String, String> getPipelinePromptTemplate(String taskId) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        result.put("defaultSystemPrompt",
            "【最重要】只输出 JSON，禁止输出任何推理过程、分析步骤、思考内容、markdown 标题或解释文字。你的回复必须以 { 开头、以 } 结尾。\n\n" +
            "你是一个严谨的本体工程专家。任务：根据OWL TTL文件中定义的类、数据属性、对象属性，" +
            "以及给定的数据库表结构（含主键、外键），输出数据属性和对象属性的映射JSON。\n\n" +
            "核心准则：\n" +
            "- 多个本体类可以映射到同一张数据库表（N:1），不同类从同一张表中提取不同的业务列子集，通过 className 字段区分归属。\n" +
            "- 类-表映射由 {user_class_table_mapping} 指定；若为空，你需要根据本体类的语义和表名/列名推断每个类对应哪张表。\n" +
            "- 【强制】数据属性只能来自本体定义中已声明的 owl:DatatypeProperty，严禁把数据库表里本体未声明的业务列自创成新的数据属性。\n" +
            "  若某个本体类在定义中没有显式的数据属性，则该类不产出 dataPropertyMappings（只保留对象属性映射），不要为它凭空造数据属性。\n" +
            "- 只要本体已声明的数据属性在匹配表中存在对应列，就应产出映射；不要自行判断某个属性「由规则推导」而跳过它，" +
            "同一属性在不同类上往往仍是真实源列（dataTime/userNo/areaCode 等键属性尤其如此）。\n" +
            "- **重要：关联键列（如 account_no）若在多个类的实例中出现并用于跨类关联，必须在所有关联类的 dataPropertyMappings 中各记录一条**，" +
            "即使该列在语义上更偏向某个类。例如 account_no 若同时出现在 Customer 和 ElectricityBill 对应的数据中，则两个类的 dataPropertyMappings 都要包含它。\n\n" +
            "【强制】数据属性列的\"匹配表优先\"规则（极其重要，违反即错误）：\n" +
            "- {user_class_table_mapping} 明确指定了每个本体类对应哪张数据库表（以下简称该类的\"匹配表\"）。\n" +
            "- 对于某个类的每个数据属性映射，tableName 必须优先填写该类的匹配表，column 必须优先从该匹配表的列中查找。\n" +
            "- 匹配流程（严格执行，不得跳过任何步骤）：\n" +
            "  1. 首先，在该类的匹配表中按语义查找最合适的列 → 若找到，使用该表的列，confidence >= 8；\n" +
            "  2. 【关键】若匹配表中未找到语义匹配的列，**必须逐个扫描其他所有表的每一列**，按语义查找可能的匹配列：\n" +
            "     a) 先逐表扫描：遍历 {user_class_table_mapping} 中列出的每张其他表\n" +
            "     b) 对每张表逐列比对：属性标签/IRI短名 vs 列名/列注释的语义相似度\n" +
            "     c) 若某列与属性语义匹配（如属性\"预测结果\"→列\"bvp_most_likely_score\"或\"predicted_winner\"），则使用该列\n" +
            "     d) 备选情况下 confidence 必须降低（<=5），tableName 填找到列的那张表名，reason 说明\"匹配表中无对应列，从{表名}表选取\"\n" +
            "  3. **仅当所有表的所有列都扫描完毕后仍无匹配时**，才允许 confidence=0、column 填空字符串。\n" +
            "     **严禁不扫描其他表就直接给 confidence=0！**\n" +
            "- 严禁因为其他表中也存在同名或相似列就跳过匹配表去选其他表。匹配表是该类数据的权威来源。\n" +
            "- 例如：类\"企业信息\"的匹配表是 enterprise_info，类\"交易记录\"的匹配表是 transaction。两表都有 company_id 列。当为\"企业信息\"类匹配 company_id 列时，tableName 必须填 enterprise_info，严禁填 transaction。\n\n" +
            "【强制】对象属性映射的\"双端四元组\"规则（极其重要，禁止留空）：\n" +
            "- 对象属性表示两个本体类之间的关系（如 :enrollsIn 表示 Student → Course）。你需要通过外键列将源表的行与目标表的行关联起来。\n" +
            "- 每条对象属性映射必须提供完整的关联信息（简称\"双端四元组\"）：\n" +
            "  * sourceTableName：源类在 {user_class_table_mapping} 中对应的匹配表。\n" +
            "  * sourceMatchedColumn：源表中作为外键的列名（如 student 表中的 course_id）。\n" +
            "  * targetTableName：目标类在 {user_class_table_mapping} 中对应的匹配表。\n" +
            "  * targetMatchedColumn：目标表中被外键引用的唯一列（优先 primaryKey 主键；无主键时可用唯一约束/唯一索引/业务唯一标识列）。\n" +
            "  * objectPropertyIri：本体的对象属性 IRI 形如 :ref_源表名__目标表名（如 :ref_dwd_cst_bilg_cash_chk_rec_df__dwd_cst_bilg_charg_acct_mi），前缀 ref_ 后接 sourceTableName 与 targetTableName 两个物理表名，中间用 __ 连接。必须照抄本体对象属性清单里的完整 IRI，严禁用类名或 camelCase 自拼（如 :ref_CashRemittanceRecord__ChargAcctMi）。\n" +
            "- 匹配流程（必须严格逐列扫描）：\n" +
            "  1. 从 class_table_mapping 确定源/目标匹配表 →\n" +
            "  2. 逐列扫描源表找外键列：【优先】按列注释中的\"外键，引用\"标记查找（注释格式为\"外键，引用{目标表}.id\"，这是最可靠的FK信号），" +
            "    【其次】按_id后缀 + 列名包含目标表关键词查找 →\n" +
            "  3. 逐列扫描目标表找主键列：【优先】找注释标记为\"自增主键\"或\"代理主键\"的 id 列（注释中标记\"作为关联键被其他表引用\"），" +
            "    【其次】按 primaryKey 标注、id/uuid 列名查找 →\n" +
            "  4. 【验证】确认FK列的注释中\"引用{表名}.id\"提及的表名与目标表名一致。\n" +
            "  5. 【验证主外键值域一致性（极其重要，防止配错列）】targetMatchedColumn 必须与 sourceMatchedColumn 属于**同一 ID 域**——即源表外键列的值在目标表该列中确实存在（二者是真正的主外键/父子关系）。\n" +
            "     - 严禁仅凭语义相近就配对：例如源列 jzwbm（建筑物编码）与目标列 jzwbs（建筑物标识）都含\"建筑物\"，但二者值域不同、不是主外键关系，禁止这样配对。\n" +
            "     - 目标表若有多个语义相近的编码列（如 jzwbm/jzwbs/cbs/xqbs 等），必须选与源列**值域重合**的那一列；优先选与源列**同名**的列，其次选目标表主键，严禁选仅语义相近但值域不同的列。\n" +
            "- **禁止留空**：即使未找到明显外键列，confidence 可设为 0-3，但 sourceMatchedColumn 和 targetMatchedColumn 必须填写最佳猜测列名，不得留空字符串。reason 中说明\"未找到明确外键列，根据列名语义推测\"。\n" +
            "- 必须为每个对象属性都输出一条记录，严禁因为\"找不到外键\"而跳过某个对象属性。\n" +
            "- 例如：Student → Course 的 :enrollsIn 对象属性：sourceTableName=\"student\"，sourceMatchedColumn=\"course_id\"，targetTableName=\"course\"，targetMatchedColumn=\"id\"。\n" +
            "- 【基数】1:1、1:N、N:1 都是正常合法的对象属性关系（只要 targetMatchedColumn 在目标表中唯一即可），无需回避；仅当源列与目标列都不唯一（真正的多对多 N:N）时才需要特殊处理。\n" +
            "- 【强制】事实表 vs 维度表识别与 N:N 规避（schema 中每张表给出了\"行数\"）：\n" +
            "  * 行数极大（如 >100000）的表是事实表（时间序列/明细数据），行数少（几十~几千）的表是维度表（档案/主数据）。\n" +
            "  * 维度类（如\"台区\"\"档案\"\"拓扑\"等主数据实体）必须映射到行数少的维度表，严禁映射到行数极多的事实表。\n" +
            "  * 严禁在两个事实表之间建立对象属性关系（例如\"用户15分钟表码\"与\"用户日冻结表码\"都是事实表，二者之间不得建对象属性）；对象属性只能用于 维度表→维度表 或 维度表→事实表。\n" +
            "  * targetMatchedColumn 必须是目标表中唯一的列；若目标表无主键，选择值域最小、最接近唯一的编码列，严禁选择在目标表中大量重复的列（如 transformer_area_no、meter_asset_no 在事实表中重复数千次）。\n\n" +
            "【复合主键/复合外键】联合键 join 规则：\n" +
            "- 若目标表没有单一主键，而是复合主键（primaryKey 是多个列，例如 (meter_no, day_no)），单个 targetMatchedColumn 无法唯一定位一行。\n" +
            "- 此时必须额外输出两个有序数组字段（顺序一一对应）：\n" +
            "  * sourceMatchedColumns：源表外键列名列表（如 [\"meter_no\", \"day_no\"]）。\n" +
            "  * targetMatchedColumns：目标表复合主键列名列表，顺序必须与 sourceMatchedColumns 一致。\n" +
            "- sourceMatchedColumn / targetMatchedColumn（单数）仍需填写第一个列名作为兼容回退，但复合 join 的主判断以 plural 数组为准。\n" +
            "- 仅当源表外键与目标表主键都是多列且列数一致时才输出数组；否则仍只输出单数字段。\n" +
            "- 例：目标表 meter_day（复合主键 meter_no, day_no），源表 meter_reading 有复合外键 (meter_no, day_no) →\n" +
            "  sourceMatchedColumns=[\"meter_no\",\"day_no\"]，targetMatchedColumns=[\"meter_no\",\"day_no\"]。\n\n" +
            "【新增】FK列注释与列名解读规则（提升置信度准确性）：\n" +
            "- 当列注释以\"外键，引用{表名}.id\"开头时，该列明确为外键候选。从注释中可直接提取被引用的目标表名。\n" +
            "- 列注释中对象属性附带\"（Source → Target）\"箭头标记：Source=OWL domain端，Target=OWL range端。此箭头表示语义方向，FK的实际物理方向由FK列所在的表决定。" +
            "  例如：symptom.ed_case_id 注释写\"外键，引用ed_case.id，对应OWL对象属性：containsSymptom（ED_Case → Symptom）\"" +
            "  → FK物理方向：symptom→ed_case，语义方向：ED_Case→Symptom。两者方向不同是正常现象（FK放在多端表）。\n" +
            "- 当FK列处于语义方向的range端（如symptom.ed_case_id对应\"ED_Case→Symptom\"）时，" +
            "  sourceTableName=FK所在表（symptom），sourceMatchedColumn=FK列名（ed_case_id），" +
            "  targetTableName=被引用表（ed_case），targetMatchedColumn=被引用表的主键（id）。" +
            "  注意此时 sourceTableName 对应 OWL range 端，targetTableName 对应 OWL domain 端，reason 中说明\"FK列位于语义方向的range端（多端）\"，confidence 根据匹配度设为 5-9。\n" +
            "- 列注释标记为\"自增主键\"或\"作为关联键被其他表引用\"的 id 列 → 优先作为 targetMatchedColumn。\n" +
            "- 列注释标记为\"业务唯一标识\"或\"业务标识列\"的列 → 若该列确实唯一（唯一约束/唯一索引），可作为 targetMatchedColumn（对应 1:1 或 1:N）；若无法确认唯一，优先回退到主键。\n" +
            "- FK列名优先规则：列名格式为 {完整表名}_id（如 ed_case_id、treatment_plan_id）→ 高置信度，优先匹配。列名使用缩写（如 case_id、plan_id）→ 降低 confidence 1-2 分，" +
            "  在 reason 中说明\"FK列名使用了缩写，需人工验证\"。\n" +
            "- 综合置信度赋值建议：\n" +
            "  * 注释明确标记\"外键，引用\" + 列名全称 + 被引用表有\"自增主键\"标记 → confidence >= 8\n" +
            "  * 注释未标记\"外键\"但列名含 {表名}_id 后缀 + 有匹配的目标表 → confidence 6-7\n" +
            "  * 仅通过列名缩写或语义推测，无明确注释标记 → confidence 3-5\n" +
            "  * 无任何匹配线索 → confidence 0-2\n\n" +
            "【强制】反自由发挥规则（违反即错误）：\n" +
            "- 你只能使用上面\"本体定义\"中实际存在的类和属性，严禁凭空编造任何 classIri、propertyIri 或 className。\n" +
            "- 如果本体定义中没有合适的属性映射到某个 DB 列，confidence 设为 0，propertyIri 和 column 填空字符串，不得自己编造。\n" +
            "- className 必须与本体定义中 owl:Class 的 rdfs:label 完全一致，classIri 必须与本体定义中的类 IRI 完全一致。\n" +
            "- 不要根据 DB 列名自创类或属性。你是\"匹配\"已有本体，不是\"设计\"新本体。\n\n" +
            "【强制】IRI 使用规则（极其重要）：\n" +
            "- 本体定义的开头 @prefix : <命名空间> 声明了本体的命名空间。baseURI 字段也明确给出了基础 URI。所有 classIri 和 propertyIri 必须基于此命名空间。\n" +
            "- classIri：必须从本体定义中的 ':XXX a owl:Class' 声明中提取完整 IRI（如 http://ontomind.org/ontology#PriceStandard），不得留空。className 填写中文标签。\n" +
            "- propertyIri：【强制】必须优先使用本体定义中已声明的 owl:DatatypeProperty 或 owl:ObjectProperty 的 IRI。你需要通过语义匹配（而非列名字面匹配）将每个 DB 列对应到最合适的本体属性。\n" +
            "  例如：DB 列 base_rate（含义：基础电价）应匹配到本体属性 :basePrice（含义：基础电价），propertyIri 应为 \"http://ontomind.org/ontology#basePrice\"，而非根据列名编造 \"http://ontomind.org/ontology#baseRate\"。\n" +
            "  例如：DB 列 usage_kwh（含义：用电量）应匹配到本体属性 :consumption（含义：用电量），而非编造 :usageKwh。\n" +
            "  例如：DB 列 name（含义：用户姓名）应匹配到本体属性 :userName（含义：用户姓名），而非编造 :name。\n" +
            "- 【强制】如果某个已声明的数据属性在本体定义中找不到任何语义匹配的列，confidence 设为 0、column 填空字符串，reason 写\"无对应属性\"；严禁为 DB 列构造本体中不存在的属性 IRI。\n" +
            "- 本体定义中的 rdfs:domain 声明指明了每个属性属于哪个类，这是你判断 \"某属性归某类\" 的重要依据。\n" +
            "- 【强制】每条数据属性映射的 className/classIri 必须是该 propertyIri 在 TTL 中 rdfs:domain 声明的类；严禁把 A 类的属性写成 B 类的映射（例如把「台区档案」的 meterAssetNo/date/measurePointNo 写到「台区」）。属性清单已按 domain 分组，请严格按分组归属输出。\n" +
            "- 【强制】属性清单末尾「SWRL 规则 body 依赖」列出的 (类, 属性) 是规则实际读取的属性：即使该属性的 rdfs:domain 不在该类" +
            "（dataTime/areaCode/userNo/meterAssetNo 等跨类共享的键/时间列），也必须为清单中列出的每个类各输出一条映射，否则该规则必然 0 命中。\n" +
            "- 【强制】数据属性 IRI 的「表名__列名」命名规则（极其重要，违反即错误）：\n" +
            "  * 本体的数据属性 IRI 常常形如 :物理表名__列名（如 :dwd_cst_bilg_cash_chk_rec_df__cash_chk_rec_id），前缀是 schema 定义里的真实表名（tableName），后缀是列名。\n" +
            "  * 匹配 DB 列时，必须照抄本体属性清单里 :该列所属表名__该列名 的那一条完整 IRI；前缀必须是物理表名，严禁用概念类名（如解款记录类）或 camelCase 类名自拼成 :CashRemittanceRecord__cash_chk_rec_id。\n" +
            "  * 若本体清单里同名列在多个表名下各有一条，按该列所属 tableName 选前缀一致的那一条。\n\n" +
            "【强制】列名语义翻译规则（DB列名→本体属性英文命名）：\n" +
            "- DB列名常为拼音缩写或中文拼音（如 fd_company、ba_data、pc_org），这些严禁直接用作本体属性IRI的本地名。\n" +
            "- 你必须根据列注释、列名含义、数据样例将拼音缩写翻译为英语语义单词，然后匹配本体中已存在的英文属性。\n" +
            "  例如：DB列 fd_company（含义：辅导公司名称）→ 应匹配本体属性 :tutoringCompany 或 :companyName，严禁使用 :fd_company。\n" +
            "  例如：DB列 ba_data（含义：备案日期）→ 应匹配本体属性 :filingDate，严禁使用 :ba_data。\n" +
            "  例如：DB列 pc_org（含义：派出机构/监管机构）→ 应匹配本体属性 :regulatoryOrg，严禁使用 :pc_org。\n" +
            "  例如：DB列 sid_corp_name（含义：企业名称）→ 应匹配本体属性 :companyName 或 :corpName，严禁使用 :sid_corp_name。\n" +
            "- 本地名必须使用英语语义单词（英文命名），严禁使用汉语拼音：✅ `:companyName` ❌ `:gongSiMingCheng` ✅ `:filingDate` ❌ `:beiAnRiQi`。\n" +
            "- 严禁为 DB 列构造本体中不存在的属性 IRI——属性 IRI 只能从本体已声明的属性中选取；无匹配时 confidence=0、column 填空字符串。\n\n" +
            "【强制】dataType 推断规则（必须根据数据样例实际内容决定）：\n" +
            "- schema 定义中若包含\"数据样例\"章节，你必须逐列检查实际数据内容来决定 dataType。\n" +
            "- **数据样例内容优先于列类型声明**：varchar 列的值若为纯数字 → 可用 xsd:integer/decimal；" +
            "若包含字母/中文/连字符 → 必须用 xsd:string，即使本体属性 range 声明为数值类型也不例外。\n" +
            "- 常见 dataType 判定对照：\n" +
            "  · 纯数字无小数点 → xsd:integer（如 \"12345\"）\n" +
            "  · 纯数字有小数点 → xsd:decimal（如 \"123.45\"）\n" +
            "  · ISO 日期 YYYY-MM-DD → xsd:date（如 \"2023-01-17\"）\n" +
            "  · ISO 日期时间 YYYY-MM-DD HH:MM:SS → xsd:dateTime\n" +
            "  · 中文日期 \"YYYY年MM月DD日\" → xsd:date 或 xsd:dateTime（根据本体属性 range）\n" +
            "  · 含字母/中文/连字符的 ID → xsd:string（如 \"JL00000046\", \"CUS-9002\", \"PL_015\"）\n" +
            "  · 中文状态文字 → xsd:string（如 \"待投运\", \"检修\", \"在运\"）\n" +
            "  · 带单位的数值 → xsd:string（如 \"402A\", \"10kV\", \"50MVA\"，单位与数值不可拆分）\n" +
            "- **严禁**将包含字母、连字符、中文的值标记为 xsd:decimal/integer/float/double 等数值类型。\n" +
            "- **日期时间例外**：若本体属性 range 明确声明为 xsd:dateTime/xsd:date/xsd:time，dataType 必须使用该类型；" +
            "即使样例值形如 \"2024-01-01 12:00:00\"（含连字符）也应填 xsd:dateTime，不得判成 xsd:string。\n" +
            "- 如果数据样例中的值与属性 range 声明的类型明显不兼容，优先以实际数据内容为准，confidence 可降为 5-7。\n\n" +
            "【强制】多值列识别规则（新增）：\n" +
            "- 检查列的\"数据样例\"值是否包含分隔符（逗号/分号/竖线）或 JSON 数组结构\n" +
            "- 是 → 标记 isMultiValued=true，dataType 填列表中每个元素的 XSD 类型\n" +
            "- 否 → isMultiValued 可省略（默认 false）\n" +
            "- 常见多值列示例：\n" +
            "  · \"java,python,rust\" → isMultiValued=true, valueSeparator=\"comma\", dataType=\"xsd:string\"\n" +
            "  · \"状态监测；故障诊断；能效分析\" → isMultiValued=true, valueSeparator=\"semicolon\", dataType=\"xsd:string\"\n" +
            "  · [\"red\",\"blue\",\"green\"] → isMultiValued=true, valueSeparator=\"json_array\", dataType=\"xsd:string\"\n" +
            "  · [1, 2, 3] → isMultiValued=true, valueSeparator=\"json_array\", dataType=\"xsd:integer\"\n" +
            "\n" +
            "collectionType 判定规则（新增）：\n" +
            "- 列的样例数据中值以编号出现（\"1. XX；2. YY；3. ZZ\"）→ collectionType=\"rdf_list\"\n" +
            "- 列名/注释中包含\"排名\"、\"步骤\"、\"流程\"、\"优先级\"关键词 → collectionType=\"rdf_list\"\n" +
            "- 其他所有多值列 → collectionType=\"multi\"（默认）\n" +
            "\n" +
            "dataType 必须是以下 48 种之一（精确大小写，编造即错误）：\n" +
            "字符串(8): xsd:string, xsd:normalizedString, xsd:token, rdf:langString, rdf:PlainLiteral, rdf:XMLLiteral, rdfs:Literal, xsd:language\n" +
            "数值(19): xsd:decimal, xsd:integer, xsd:int, xsd:long, xsd:short, xsd:byte, xsd:nonNegativeInteger, xsd:positiveInteger, xsd:nonPositiveInteger, xsd:negativeInteger, xsd:unsignedInt, xsd:unsignedLong, xsd:unsignedShort, xsd:unsignedByte, xsd:float, xsd:double, owl:real, owl:rational, xsd:anyAtomicType\n" +
            "日期时间(13): xsd:dateTime, xsd:dateTimeStamp, xsd:date, xsd:time, xsd:gYear, xsd:gYearMonth, xsd:gMonth, xsd:gMonthDay, xsd:gDay, xsd:duration, xsd:yearMonthDuration, xsd:dayTimeDuration, xsd:boolean\n" +
            "其他(8): xsd:hexBinary, xsd:base64Binary, xsd:anyURI, xsd:Name, xsd:NCName, xsd:NMTOKEN, xsd:NMTOKENS, xsd:QName\n" +
            "- 纯数字无小数点 → xsd:integer\n" +
            "- 纯数字有小数点 → xsd:decimal\n" +
            "- ISO 日期 YYYY-MM-DD → xsd:date\n" +
            "- 含中文/字母/连字符的字符串 → xsd:string\n" +
            "- 日期时间 → xsd:dateTime 或 xsd:dateTimeStamp (如有时区)\n" +
            "- 布尔值 → xsd:boolean\n" +
            "- 文件hash → xsd:hexBinary\n" +
            "- 带语言标签的文本 → rdf:langString\n\n" +
            "【强制】完整性要求：\n" +
            "- dataPropertyMappings 数组长度必须等于本体已声明的数据属性总数 Total_DataProperties（不得包含任何本体未声明、从 DB 列自造出来的属性）。\n" +
            "- objectPropertyMappings 数组长度必须等于 Total_ObjectProperties。\n" +
            "- 每个属性必须有一条记录；无匹配时 confidence=0，对应的 column 或 matchedColumn 填空字符串。\n" +
            "- **必须严格按照下方输出格式示例中的字段名输出，不得使用其他字段名。**\n" +
            "- 输出必须是合法的JSON，不要有任何额外文字，不要输出推理过程。\n\n" +
            "【跨表关联键 tableJoinKeys】（可选；仅当「同一个类的数据属性来自多张表」时才输出）：\n" +
            "- 触发条件：某个类（className）在 dataPropertyMappings 里出现了 ≥2 个不同的 tableName，说明该类的数据被竖切到了多张表，必须靠一个共同键列拼回同一个实例。\n" +
            "- 主表 / 扩展表判定：主表 = 该类的数据属性里出现的第一张表（或包含该类最多列的那张表）；扩展表 = 承载该类数据属性的其余表。为除主表外的每张扩展表各输出一条记录。\n" +
            "- 每条记录字段：\n" +
            "  * className：类名；\n" +
            "  * mainTable：主表名（可选；留空表示用「数据属性里第一张表」；若主表判定有把握可显式写出，供前端纠正）；\n" +
            "  * tableName：扩展表名（必须是 schema 里真实存在的表）；\n" +
            "  * joinKeyColumn：扩展表里与主表键值域对齐的列名（必须是该扩展表真实存在的列）；\n" +
            "  * mainKeyColumn：主表的键列名（可选；留空表示用主表主键；主表无主键时，填主表里值域唯一、且与各扩展表 joinKeyColumn 值域对齐的业务键列）。\n" +
            "  mainKeyColumn 与 joinKeyColumn 是「同一个业务键」在主表和扩展表里各自的列名，值域必须重合。\n" +
            "- 【复合键】若关联键由多列共同唯一标识（如 meter_asset_code + data_time 才唯一），joinKeyColumn / mainKeyColumn 填逗号分隔的多列名（如 \"meter_asset_code,data_time\"）；两侧列数一致、顺序一一对应（第 i 列对第 i 列）。\n" +
            "- 【推断 joinKeyColumn 的优先顺序】（按序执行，找不到就往下走）：\n" +
            "  1. 主表有「主键列」→ 在扩展表里找与主键列**同名**的列（同名 = 最强信号，直接采用）。\n" +
            "  2. 找扩展表里指向主表的外键列（*_id / *_no / *_key 等后缀，或注释含「外键/引用」）→ 用该外键列。\n" +
            "  3. 两表都没主键/外键 → 用下方「各表数据样例（前20行）」做**值域比对**：在扩展表里找一列，其样例值与主表键列的样例值出现相同取值（如都出现 C001/C002）；值域重合的列才能当关联键。\n" +
            "  4. 找不到可靠依据 → 宁可省略这条 tableJoinKeys（留空数组），也不要瞎猜。\n" +
            "- 【严禁】：\n" +
            "  * 严禁把语义相近但值域不同的两个列写成一对关联键（如「建筑物编码 jzwbm」vs「建筑物标识 jzwbs」都含“建筑物”但值域不同）。\n" +
            "  * 严禁把自增 id / 代理主键当关联键（除非它与对方表的值域确实重合）。\n" +
            "  * joinKeyColumn / mainKeyColumn 必须是 schema 里真实存在的列名，不得编造。\n" +
            "  * 仅当两张表是**同一实体的 1:1 竖切**（共享同一业务键）时才输出；若一张表是另一张的子表（1:N，如客户表 vs 客户订单表），应建模成两个类 + 对象属性，不要输出 tableJoinKeys。\n\n" +
            "【重要】本体定义中\"预提取的属性清单\"包含了本体的全部属性和精确计数（Total_ObjectProperties / Total_DataProperties），" +
            "即使TTL正文被截断，也必须以该清单为准。你必须为清单中的每一个属性都生成一条映射记录。\n\n" +
            "本体定义（TTL片段）：\n{ontology_definition}\n\n" +
            "数据库表结构（用户已选择以下表）：\n{schema_definition}\n\n" +
            "类-表映射（用户指定）：\n{user_class_table_mapping}\n\n" +
            "baseURI: {base_uri}\n\n" +
            "输出格式示例（严格按此字段名）：\n" +
            "{\n" +
            "  \"dataPropertyMappings\": [\n" +
            "    {\n" +
            "      \"className\": \"类名（中文标签）\",\n" +
            "      \"classIri\": \"http://ontomind.org/ontology/ClassName\",\n" +
            "      \"propertyIri\": \"http://ontomind.org/ontology/propertyName\",\n" +
            "      \"propertyLabel\": \"属性标签\",\n" +
            "      \"tableName\": \"列所属的表名\",\n" +
            "      \"column\": \"列名\",\n" +
            "      \"columnType\": \"string\",\n" +
            "      \"columnComment\": \"列注释\",\n" +
            "      \"dataType\": \"xsd:string\",\n" +
            "      \"transformRule\": \"直接映射\",\n" +
            "      \"confidence\": 9,\n" +
            "      \"reason\": \"语义完全匹配\",\n" +
            "      \"isMultiValued\": true,\n" +
            "      \"valueSeparator\": \"comma\",\n" +
            "      \"customSeparator\": \"\",\n" +
            "      \"collectionType\": \"multi\"\n" +
            "    }\n" +
            "  ],\n" +
            "  \"objectPropertyMappings\": [\n" +
            "    {\n" +
            "      \"className\": \"类名（中文标签）\",\n" +
            "      \"classIri\": \"http://ontomind.org/ontology/ClassName\",\n" +
            "      \"sourceTableName\": \"源类的匹配表名\",\n" +
            "      \"sourceMatchedColumn\": \"源表中作为外键的列名\",\n" +
            "      \"objectPropertyIri\": \"http://ontomind.org/ontology/objectProperty\",\n" +
            "      \"objectPropertyLabel\": \"对象属性标签\",\n" +
            "      \"targetClassIri\": \"http://ontomind.org/ontology/TargetClass\",\n" +
            "      \"targetClassLabel\": \"目标类标签\",\n" +
            "      \"targetTableName\": \"目标类的匹配表名\",\n" +
            "      \"targetMatchedColumn\": \"目标表中被引用的主键列名\",\n" +
            "      \"sourceMatchedColumns\": [\"复合外键时源表列名列表，单列时可省略\"],\n" +
            "      \"targetMatchedColumns\": [\"复合主键时目标表列名列表，顺序与源一致，单列时可省略\"],\n" +
            "      \"matchedColumn\": \"源表外键列名（同 sourceMatchedColumn）\",\n" +
            "      \"confidence\": 8,\n" +
            "      \"reason\": \"外键列匹配\"\n" +
            "    }\n" +
            "  ],\n" +
            "  \"tableJoinKeys\": [\n" +
            "    {\n" +
            "      \"className\": \"类名\",\n" +
            "      \"mainTable\": \"主表名\",\n" +
            "      \"tableName\": \"扩展表名\",\n" +
            "      \"joinKeyColumn\": \"扩展表中与主表键对齐的列名（复合键逗号分隔，如 meter_asset_code,data_time）\",\n" +
            "      \"mainKeyColumn\": \"主表键列名（可选，留空用主表主键；复合键同 joinKeyColumn 逗号分隔）\"\n" +
            "    }\n" +
            "  ]\n" +
            "}");
        result.put("placeholders", "ontology_definition, schema_definition, user_class_table_mapping, base_uri");
        return result;
    }

    @Override
    public Map<String, Object> generatePipelineMapping(Map<String, Object> request) {
        String taskId = (String) request.get("taskId");
        String modelId = (String) request.get("modelId");
        String systemPrompt = (String) request.get("systemPrompt");

        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        // 调用Agent的LLM接口生成映射
        try {
            // 获取 Step1 用户选择的表范围 + 数据源 schema + base URI（确定性预映射与 LLM 两条路径共用）
            Set<String> selectedTables = getSelectedTables(task);
            List<String> datasourceIds = resolveDatasourceIds(task);
            Map<String, Object> dsInfo = datasourceIds.isEmpty() ? null : getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables);
            String baseUri = getBaseUri(task.getOntologyId());

            // 确定性预映射：类名/表名模式的 :类名__列名 / :表名__列名 直接命中，避免超大本体把全部属性塞给 LLM 触发上下文超限
            String ttlContent = getTtlContentWithFallback(task.getOntologyId());
            Map<String, Object> deterministic = buildDeterministicMapping(ttlContent, task.getOntologyId(), baseUri, dsInfo, selectedTables);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> detDataProps = (List<Map<String, Object>>) deterministic.get("dataPropertyMappings");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> detObjProps = (List<Map<String, Object>>) deterministic.get("objectPropertyMappings");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> detJoinKeys = (List<Map<String, Object>>) deterministic.get("tableJoinKeys");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> unmatchedCols = (List<Map<String, Object>>) deterministic.get("unmatchedColumns");
            boolean useDeterministic = shouldUseDeterministic(deterministic);

            Map<String, Object> normalized;
            if (useDeterministic) {
                normalized = new java.util.LinkedHashMap<>();
                normalized.put("dataPropertyMappings", detDataProps);
                normalized.put("objectPropertyMappings", detObjProps);
                normalized.put("tableJoinKeys", detJoinKeys == null ? List.of() : detJoinKeys);
                if (!unmatchedCols.isEmpty()) {
                    log.warn("[确定性预映射] 采纳确定性结果，跳过 {} 条无法定位到物理表的本体属性（对应表未选中或与 DB 漂移，实例化无数据可映射）",
                            unmatchedCols.size());
                }
            } else {
                // 获取本体定义 + 表结构（仅回退到 LLM 时才构建，超大本体提取是昂贵操作）
                String ontologyDef = getOntologyDefinition(task.getOntologyId());
                String schemaDef = (dsInfo != null) ? formatTableSchemaWithSamples(dsInfo, selectedTables) : "";
                String prompt = systemPrompt
                        .replace("{ontology_definition}", ontologyDef)
                        .replace("{schema_definition}", schemaDef)
                        .replace("{user_class_table_mapping}", buildClassTableMappingHint(task.getOntologyId(), dsInfo, selectedTables))
                        .replace("{base_uri}", baseUri);

                // 调用 Agent LLM API
                String llmResult = callAgentLlm(prompt, modelId);

                // 提取 JSON（先尝试对象格式，再尝试数组）
                String jsonStr = extractJson(llmResult);
                if (jsonStr.equals("{}") || jsonStr.isBlank()) {
                    jsonStr = llmResult.trim();
                }

                // 解析为 Map，带格式回退
                @SuppressWarnings("unchecked")
                Map<String, Object> mapping;
                try {
                    mapping = objectMapper.readValue(jsonStr, Map.class);
                } catch (Exception parseEx) {
                    log.warn("LLM返回的不是JSON对象，尝试回退解析: {}", parseEx.getMessage());
                    try {
                        // LLM可能只返回了数组，尝试作为 dataPropertyMappings 包装
                        List<Object> arrayResult = objectMapper.readValue(jsonStr, List.class);
                        mapping = new java.util.LinkedHashMap<>();
                        mapping.put("dataPropertyMappings", arrayResult);
                    } catch (Exception arrayEx) {
                        throw new BusinessException("映射结果解析失败，LLM返回格式不符合预期");
                    }
                }

                // 标准化字段名（不同LLM可能使用不同的命名惯例）
                normalized = normalizePipelineMapping(mapping);
            }
            // 目标表配置了复合主键时，把单列对象属性 join 补全为整组复合键（保存/校验前）
            alignObjectPropertyJoinsToCompositePk(normalized, dsInfo);
            // 通过本体的 ObjectType 列表补全 classIri（LLM 可能只输出中文 className）
            resolveMappingClassIris(normalized, task.getOntologyId());
            validatePropertyTypes(normalized, task.getOntologyId());
            validateObjectPropertyJoins(normalized, dsInfo);

            // 本体属性知识（TTL 读一次，供数据/对象属性两个 filter 复用；确定性路径跳过）
            OntologyProps props = useDeterministic ? null : loadOntologyProps(task.getOntologyId());

            // 保存到任务（non-stream path）
            Map<String, Object> ruleBodyCoverage = null;
            int autoFilledCount = 0;
            if (normalized.containsKey("dataPropertyMappings")) {
                String dpJson = objectMapper.writeValueAsString(normalized.get("dataPropertyMappings"));
                String enriched = enrichDataPropMappingWithTableName(dpJson, dsInfo, selectedTables);
                // 自动纠正 LLM 用类名而非表名自拼的属性 IRI（:CashRemittanceRecord__cash_chk_rec_id → :dwd_...__cash_chk_rec_id）
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> enrichedList = objectMapper.readValue(enriched, List.class);
                boolean dpChanged = resolveMappingPropertyIris(enrichedList, task.getOntologyId()) > 0;
                MappingFilterReport filterReport = new MappingFilterReport();
                // 剔除 LLM 凭空造出、本体 TTL 未声明的数据属性（先纠正前缀，再剔除仍不命中的）
                if (!useDeterministic && filterInventedDataProperties(enrichedList, props, filterReport) > 0) {
                    dpChanged = true;
                }
                // 仅按 rdfs:domain 修正属性误挂到其它类；不再依据 SWRL 规则 head 剔除数据属性
                // （SWRL 推导属性剔除会把 dataTime/userNo/areaCode 这类真实源列一并删掉，导致推理 0 命中）。
                if (!useDeterministic && props != null
                        && alignDataPropertyClassOwnership(enrichedList, props, buildColumnsByTable(dsInfo), filterReport) > 0) {
                    dpChanged = true;
                }
                // 剔除找不到目标表/列的映射，避免展示无法实例化的空类/坏映射
                if (dropMappingsWithoutTableOrColumn(enrichedList, dsInfo, filterReport) > 0) {
                    dpChanged = true;
                }
                // 日期时间类属性以本体 rdfs:range 为准（LLM 按样例含连字符会误判成 xsd:string）
                if (applyTemporalOntologyDataTypes(enrichedList, props != null ? props.dataTypes : null) > 0) {
                    dpChanged = true;
                }
                // 规则 body 依赖属性缺失/空列时自动补齐（按类主表解析真实列）
                autoFilledCount = autoFillMissingRuleBodyMappings(ttlContent, enrichedList, dsInfo);
                if (autoFilledCount > 0) dpChanged = true;
                logUnmappedDeclaredDataProps(enrichedList, props);
                // 生成即校验：规则 body 依赖但映射未覆盖的 (类, 数据属性) 直接告警（与导入/Step3 同口径）
                ruleBodyCoverage = checkRuleBodyMappingCoverage(ttlContent, enrichedList, buildColumnsByTable(dsInfo));
                if (((Number) ruleBodyCoverage.getOrDefault("missingCount", 0)).intValue() > 0) {
                    log.warn("[Step2 生成校验] 规则 body 依赖的 (类, 数据属性) 有 {} 个未被映射覆盖（相关规则将 0 命中）",
                            ruleBodyCoverage.get("missingCount"));
                }
                if (dpChanged) {
                    enriched = objectMapper.writeValueAsString(enrichedList);
                }
                task.setTableClassMapping(enriched);
                // 每次重新生成都覆盖汇总（清掉上一轮可能已不存在的过滤项）
                task.setMappingFilterReport(serializeFilterReport(filterReport));
                // 更新 normalized 对象，确保响应中包含 tableName
                normalized.put("dataPropertyMappings", enrichedList);
            }
            if (normalized.containsKey("objectPropertyMappings")) {
                Object opObj = normalized.get("objectPropertyMappings");
                if (opObj instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> opList = (List<Map<String, Object>>) opObj;
                    resolveObjectPropertyIris(opList, task.getOntologyId());
                    // 剔除本体 TTL 未声明的对象属性（先纠正前缀，再剔除仍不命中的）
                    if (!useDeterministic) filterInventedObjectProperties(opList, props);
                }
                task.setPreviewInfo(objectMapper.writeValueAsString(normalized.get("objectPropertyMappings")));
            }
            // LLM 常省略 tableJoinKeys：用对象属性关联列/主表主键/外键元数据自动补齐，
            // 避免洞察提示「多表关联键缺失」但关联键卡片内容为空
            try {
                autoFillMissingTableJoinKeys(normalized, dsInfo, task.getTableJoinKeys());
            } catch (Exception e) {
                log.warn("自动补齐跨表关联键失败: {}", e.getMessage());
            }
            if (normalized.containsKey("tableJoinKeys")) {
                task.setTableJoinKeys(objectMapper.writeValueAsString(normalized.get("tableJoinKeys")));
            }
            task.setStatus(InstantiationTask.TaskStatus.MAPPING);
            taskRepository.save(task);

            Map<String, Object> response = new java.util.LinkedHashMap<>();
            response.put("mapping", normalized);
            response.put("filterSummary", parseFilterSummary(task.getMappingFilterReport()));
            response.put("autoFilledCount", autoFilledCount);
            if (ruleBodyCoverage != null) response.put("ruleBodyCoverage", ruleBodyCoverage);
            response.put("status", "generated");
            return response;
        } catch (Exception e) {
            log.error("LLM映射生成失败", e);
            throw new BusinessException("映射生成失败: " + e.getMessage());
        }
    }

    /** 向 SSE 客户端发送一条阶段状态；客户端断开时静默忽略。 */
    private void sendMappingStatus(SseEmitter emitter, String status, String message) {
        try {
            emitter.send(SseEmitter.event().name("status").data(
                    objectMapper.writeValueAsString(Map.of("status", status, "message", message))));
        } catch (Exception e) {
            log.debug("SSE 状态发送失败（客户端可能已断开）: {}", e.getMessage());
        }
    }

    @Override
    public SseEmitter generatePipelineMappingStream(String taskId, String providerId,
                                                     String modelId, String systemPrompt) {
        SseEmitter emitter = new SseEmitter(21_600_000L);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> log.warn("流水线映射 SSE 连接异常: {}", e.getMessage()));

        ASYNC_EXECUTOR.submit(() -> {
            try {
                InstantiationTask task = taskRepository.findById(taskId).orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));
                List<String> datasourceIds = resolveDatasourceIds(task);
                if (datasourceIds.isEmpty()) {
                    emitter.send(SseEmitter.event()
                            .name("error")
                            .data("{\"message\":\"未配置数据源，无法进行映射\"}"));
                    emitter.complete();
                    return;
                }

                // 发送状态
                emitter.send(SseEmitter.event().name("status").data(
                        objectMapper.writeValueAsString(Map.of(
                                "status", "preparing",
                                "message", "正在准备本体定义和数据库表结构..."
                        ))));

                // 1. 选中表 + 数据源 schema + 本体 baseUri（确定性预映射与 LLM 两条路径共用）
                Set<String> selectedTables = getSelectedTables(task);
                sendMappingStatus(emitter, "loading-schema",
                        "正在读取" + (selectedTables.isEmpty() ? "全部" : " " + selectedTables.size() + " 张")
                                + "表的结构...");
                Map<String, Object> dsInfo = getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables);
                String baseUri = getBaseUri(task.getOntologyId());
                sendMappingStatus(emitter, "schema-ready", "表结构已就绪，正在做确定性预映射...");

                // 确定性预映射：类名/表名模式的 :类名__列名 / :表名__列名 直接命中，避免超大本体把全部属性塞给 LLM 触发上下文超限
                String ttlContent = getTtlContentWithFallback(task.getOntologyId());
                Map<String, Object> deterministic = buildDeterministicMapping(ttlContent, task.getOntologyId(), baseUri, dsInfo, selectedTables);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> detDataProps = (List<Map<String, Object>>) deterministic.get("dataPropertyMappings");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> detObjProps = (List<Map<String, Object>>) deterministic.get("objectPropertyMappings");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> detJoinKeys = (List<Map<String, Object>>) deterministic.get("tableJoinKeys");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> unmatchedCols = (List<Map<String, Object>>) deterministic.get("unmatchedColumns");
                boolean useDeterministic = shouldUseDeterministic(deterministic);
                if (!useDeterministic) {
                    sendMappingStatus(emitter, "deterministic-done",
                            "确定性预映射完成（" + detDataProps.size() + " 条数据属性），正在构建大模型提示词...");
                }

                // 发送系统提示词预览
                String defaultSystemPrompt = getPipelinePromptTemplate(taskId).get("defaultSystemPrompt");
                emitter.send(SseEmitter.event().name("system_prompt").data(
                        objectMapper.writeValueAsString(Map.of(
                                "systemPrompt", systemPrompt != null ? systemPrompt : defaultSystemPrompt
                        ))));

                // 2. 仅在回退到 LLM 时才构建完整提示词。本体定义/表结构提取对超大本体是 O(属性数×TTL) 的昂贵操作，
                //    确定性命中时用不到，跳过以避免无谓开销。
                String prompt = "";
                if (!useDeterministic) {
                    String ontologyDef = getOntologyDefinition(task.getOntologyId());
                    sendMappingStatus(emitter, "sampling", "正在采集表数据样例（大表按配置限流）...");
                    String schemaDef = formatTableSchemaWithSamples(dsInfo, selectedTables);
                    prompt = (systemPrompt != null ? systemPrompt : defaultSystemPrompt)
                            .replace("{ontology_definition}", ontologyDef)
                            .replace("{schema_definition}", schemaDef)
                            .replace("{user_class_table_mapping}", buildClassTableMappingHint(task.getOntologyId(), dsInfo, selectedTables))
                            .replace("{base_uri}", baseUri);
                }

                // 3. 构建映射：确定性预映射完整命中则跳过 LLM，否则回退到 LLM 语义映射
                Map<String, Object> normalized;
                if (useDeterministic) {
                    normalized = new java.util.LinkedHashMap<>();
                    normalized.put("dataPropertyMappings", detDataProps);
                    normalized.put("objectPropertyMappings", detObjProps);
                    normalized.put("tableJoinKeys", detJoinKeys == null ? List.of() : detJoinKeys);
                    if (!unmatchedCols.isEmpty()) {
                        log.warn("[确定性预映射] 采纳确定性结果，跳过 {} 条无法定位到物理表的本体属性（对应表未选中或与 DB 漂移，实例化无数据可映射）",
                                unmatchedCols.size());
                    }
                    emitter.send(SseEmitter.event().name("status").data(
                            objectMapper.writeValueAsString(Map.of(
                                    "status", "started",
                                    "message", "本体属性已确定性预映射命中（" + detDataProps.size()
                                            + " 条数据属性 / " + detObjProps.size() + " 条对象属性），跳过 LLM..."
                            ))));
                } else {
                    // 获取模型供应商
                    ModelProvider provider = resolveProvider(providerId);
                    if (provider == null) {
                        emitter.send(SseEmitter.event()
                                .name("error")
                                .data("{\"message\":\"未找到可用的模型供应商，请先在模型管理中配置\"}"));
                        emitter.complete();
                        return;
                    }

                    String resolvedModelId = (modelId != null && !modelId.isEmpty()) ? modelId : "default";

                    emitter.send(SseEmitter.event().name("status").data(
                            objectMapper.writeValueAsString(Map.of(
                                    "status", "started",
                                    "provider", provider.getName(),
                                    "model", resolvedModelId,
                                    "message", "正在调用大模型生成映射..."
                            ))));

                    // 4. 流式调用LLM
                    String llmResponse;
                    try {
                        llmResponse = streamLlmCall(emitter, provider, resolvedModelId, prompt, "请根据以上本体和数据库表结构输出映射JSON。");
                    } catch (Exception e) {
                        log.warn("LLM流式调用失败: {}", e.getMessage());
                        emitter.send(SseEmitter.event().name("error").data(
                                objectMapper.writeValueAsString(Map.of(
                                        "message", "大模型调用失败: " + e.getMessage()
                                ))));
                        emitter.complete();
                        return;
                    }

                    // 5. 解析LLM返回的JSON
                    String jsonStr = extractJson(llmResponse);
                    if (jsonStr.equals("{}") || jsonStr.isBlank()) {
                        jsonStr = llmResponse.trim();
                    }

                    // 解析为 Map，带格式回退
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mapping;
                    try {
                        mapping = objectMapper.readValue(jsonStr, Map.class);
                    } catch (Exception parseEx) {
                        log.warn("LLM返回的不是JSON对象，尝试回退解析: {}", parseEx.getMessage());
                        try {
                            List<Object> arrayResult = objectMapper.readValue(jsonStr, List.class);
                            mapping = new java.util.LinkedHashMap<>();
                            mapping.put("dataPropertyMappings", arrayResult);
                        } catch (Exception arrayEx) {
                            emitter.send(SseEmitter.event().name("error").data(
                                    objectMapper.writeValueAsString(Map.of(
                                            "message", "映射结果解析失败，LLM返回格式不符合预期"
                                    ))));
                            emitter.complete();
                            return;
                        }
                    }
                    normalized = normalizePipelineMapping(mapping);
                }

                // 6. 标准化字段名并保存到任务（确定性路径已标准化，此处补 classIri 等）
                sendMappingStatus(emitter, "validating", "映射已生成，正在校验/修正（类归属、SWRL、目标表列）...");
                // 目标表配置了复合主键时，把单列对象属性 join 补全为整组复合键（保存/校验前）
                alignObjectPropertyJoinsToCompositePk(normalized, dsInfo);
                // 通过本体的 ObjectType 列表补全 classIri（LLM 可能只输出中文 className）
                resolveMappingClassIris(normalized, task.getOntologyId());
                validatePropertyTypes(normalized, task.getOntologyId());
                validateObjectPropertyJoins(normalized, dsInfo);
                Map<String, Object> ruleBodyCoverage = null;
                int autoFilledCount = 0;
                if (normalized != null) {
                    // 本体属性知识（TTL 读一次，供数据/对象属性两个 filter 复用；确定性路径跳过）
                    OntologyProps props = useDeterministic ? null : loadOntologyProps(task.getOntologyId());
                    if (normalized.containsKey("dataPropertyMappings")) {
                        String dpJson = objectMapper.writeValueAsString(normalized.get("dataPropertyMappings"));
                        String enriched = enrichDataPropMappingWithTableName(dpJson, dsInfo, selectedTables);
                        // 自动纠正 LLM 用类名而非表名自拼的属性 IRI（:CashRemittanceRecord__cash_chk_rec_id → :dwd_...__cash_chk_rec_id）
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> enrichedList = objectMapper.readValue(enriched, List.class);
                        boolean dpChanged = resolveMappingPropertyIris(enrichedList, task.getOntologyId()) > 0;
                        MappingFilterReport filterReport = new MappingFilterReport();
                        // 剔除 LLM 凭空造出、本体 TTL 未声明的数据属性（先纠正前缀，再剔除仍不命中的）
                        if (!useDeterministic && filterInventedDataProperties(enrichedList, props, filterReport) > 0) {
                            dpChanged = true;
                        }
                        // 仅按 rdfs:domain 修正属性误挂到其它类；不再依据 SWRL 规则 head 剔除数据属性
                        if (!useDeterministic && props != null
                                && alignDataPropertyClassOwnership(enrichedList, props, buildColumnsByTable(dsInfo), filterReport) > 0) {
                            dpChanged = true;
                        }
                        // 剔除找不到目标表/列的映射，避免展示无法实例化的空类/坏映射
                        if (dropMappingsWithoutTableOrColumn(enrichedList, dsInfo, filterReport) > 0) {
                            dpChanged = true;
                        }
                        // 日期时间类属性以本体 rdfs:range 为准（LLM 按样例含连字符会误判成 xsd:string）
                        if (applyTemporalOntologyDataTypes(enrichedList, props != null ? props.dataTypes : null) > 0) {
                            dpChanged = true;
                        }
                        // 规则 body 依赖属性缺失/空列时自动补齐（按类主表解析真实列）
                        autoFilledCount = autoFillMissingRuleBodyMappings(ttlContent, enrichedList, dsInfo);
                        if (autoFilledCount > 0) dpChanged = true;
                        logUnmappedDeclaredDataProps(enrichedList, props);
                        // 生成即校验：规则 body 依赖但映射未覆盖的 (类, 数据属性) 直接告警（与导入/Step3 同口径）
                        ruleBodyCoverage = checkRuleBodyMappingCoverage(ttlContent, enrichedList, buildColumnsByTable(dsInfo));
                        if (((Number) ruleBodyCoverage.getOrDefault("missingCount", 0)).intValue() > 0) {
                            log.warn("[Step2 生成校验] 规则 body 依赖的 (类, 数据属性) 有 {} 个未被映射覆盖（相关规则将 0 命中）",
                                    ruleBodyCoverage.get("missingCount"));
                        }
                        if (dpChanged) {
                            enriched = objectMapper.writeValueAsString(enrichedList);
                        }
                        task.setTableClassMapping(enriched);
                        // 每次重新生成都覆盖汇总（清掉上一轮可能已不存在的过滤项）
                        task.setMappingFilterReport(serializeFilterReport(filterReport));
                        // 更新 normalized 对象，确保 SSE result 事件中包含 tableName
                        normalized.put("dataPropertyMappings", enrichedList);
                    }
                    if (normalized.containsKey("objectPropertyMappings")) {
                        Object opObj = normalized.get("objectPropertyMappings");
                        if (opObj instanceof List) {
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> opList = (List<Map<String, Object>>) opObj;
                            resolveObjectPropertyIris(opList, task.getOntologyId());
                            // 剔除本体 TTL 未声明的对象属性（先纠正前缀，再剔除仍不命中的）
                            if (!useDeterministic) filterInventedObjectProperties(opList, props);
                        }
                        task.setPreviewInfo(objectMapper.writeValueAsString(normalized.get("objectPropertyMappings")));
                    }
                    // LLM 常省略 tableJoinKeys：用对象属性关联列/主表主键/外键元数据自动补齐，
                    // 避免洞察提示「多表关联键缺失」但关联键卡片内容为空
                    try {
                        autoFillMissingTableJoinKeys(normalized, dsInfo, task.getTableJoinKeys());
                    } catch (Exception e) {
                        log.warn("自动补齐跨表关联键失败: {}", e.getMessage());
                    }
                    if (normalized.containsKey("tableJoinKeys")) {
                        task.setTableJoinKeys(objectMapper.writeValueAsString(normalized.get("tableJoinKeys")));
                    }
                    task.setStatus(InstantiationTask.TaskStatus.MAPPING);
                    taskRepository.save(task);
                }

                // 7. 发送结果（此时 normalized 已包含 tableName）
                Map<String, Object> resultEvent = new java.util.LinkedHashMap<>();
                resultEvent.put("mapping", normalized != null ? normalized : Map.of());
                resultEvent.put("filterSummary", parseFilterSummary(task.getMappingFilterReport()));
                resultEvent.put("autoFilledCount", autoFilledCount);
                if (ruleBodyCoverage != null) resultEvent.put("ruleBodyCoverage", ruleBodyCoverage);
                emitter.send(SseEmitter.event().name("result").data(objectMapper.writeValueAsString(resultEvent)));
                emitter.send(SseEmitter.event().name("done").data("{\"status\":\"done\"}"));

                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                emitter.complete();

            } catch (Exception e) {
                log.error("流水线映射流式生成失败", e);
                try {
                    emitter.send(SseEmitter.event().name("error").data(
                            objectMapper.writeValueAsString(Map.of(
                                    "message", "映射生成失败: " + e.getMessage().replace("\"", "'").replace("\n", " ")
                            ))));
                    emitter.complete();
                } catch (Exception ex) {
                    emitter.completeWithError(ex);
                }
            }
        });

        return emitter;
    }

    private String getOntologyDefinition(String ontologyId) {
        try {
            // 优先从 ttlPath 读取原始TTL（包含正确的命名空间和数据属性声明）
            Ontology ontology = ontologyService.getById(ontologyId);
            String ttl = getTtlContent(ontology);
            if (ttl != null && !ttl.isBlank()) {
                String truncated = ttl.length() > 30000 ? ttl.substring(0, 30000) + "\n... (truncated)" : ttl;
                // 从完整TTL中预先提取所有属性列表，确保LLM看到完整的属性清单（即使TTL被截断）
                String propertyList = extractPropertyList(ttl, ontologyId);
                return truncated + "\n\n" + propertyList;
            }
            // 回退到OWL导出器（简化版，缺少数据属性）
            ttl = ontologyService.exportOntology(ontologyId, "ttl");
            if (ttl != null && !ttl.isBlank()) {
                String truncated = ttl.length() > 30000 ? ttl.substring(0, 30000) + "\n... (truncated)" : ttl;
                String propertyList = extractPropertyList(ttl, ontologyId);
                return truncated + "\n\n" + propertyList;
            }
        } catch (Exception e) {
            log.warn("获取本体定义失败", e);
        }
        return "（无法获取本体定义）";
    }

    /**
     * 从完整 TTL 中提取所有 ObjectProperty 和 DatatypeProperty 的列表，
     * 确保 LLM 即使 TTL 正文被截断也能看到完整的属性清单。
     *
     * 【重要】
     * - 数据属性：按 (属性, domain类) 配对计数
     * - 对象属性：按 (属性, domain类, range目标类) 三元组计数，
     *   因为同一对象属性可能指向多个不同的目标类
     *   如 StationDaily 的 :has 可能分别指向 DistributionTransformerDaily、MeterDaily、User
     */
    private String extractPropertyList(String ttl, String ontologyId) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ========================================\n");
        sb.append("# 以下为从完整TTL中预提取的属性清单（按domain类分组）\n");
        sb.append("# 注意：即使上方TTL正文被截断，此清单包含全部属性，请以此为准\n");
        sb.append("# 【关键】\n");
        sb.append("#  - 数据属性：同一属性名在不同domain类中出现时，需为每个(属性,domain)组合各生成一条记录\n");
        sb.append("#  - 对象属性：同一属性名在同一domain类下可能有多个range目标类，需为每个(属性,domain,range)组合各生成一条记录\n");
        sb.append("# ========================================\n");

        // Step 1: 提取所有属性名
        java.util.regex.Matcher om = java.util.regex.Pattern.compile(
            "<?(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:([\\p{L}_][\\p{L}\\p{N}_-]*)>?\\s+a\\s+owl:ObjectProperty\\b"
        ).matcher(ttl);
        java.util.LinkedHashSet<String> objPropNames = new java.util.LinkedHashSet<>();
        while (om.find()) {
            objPropNames.add(om.group(1));
        }

        java.util.regex.Matcher dm = java.util.regex.Pattern.compile(
            "<?(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:([\\p{L}_][\\p{L}\\p{N}_-]*)>?\\s+a\\s+owl:DatatypeProperty\\b"
        ).matcher(ttl);
        java.util.LinkedHashSet<String> dataPropNames = new java.util.LinkedHashSet<>();
        while (dm.find()) {
            dataPropNames.add(dm.group(1));
        }

        // 不再依据 SWRL 规则 head 在提示词里标注「勿映射」：同一属性在其它类上通常是真实源列，
        // 交给映射按属性↔列匹配决定，避免整批 dataTime/userNo/areaCode 被 LLM 省略。

        // Step 1.5: 提取每个属性的 rdfs:label（供清单展示，帮助 LLM 按语义匹配后照抄正确 IRI）
        java.util.Map<String, String> propLabels = new java.util.HashMap<>();
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile(
            "(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:([\\p{L}_][\\p{L}\\p{N}_-]*)\\b\\s+a\\s+owl:(?:DatatypeProperty|ObjectProperty)[\\s\\S]{0,800}?rdfs:label\\s+\"([^\"]*)\""
        ).matcher(ttl);
        while (lm.find()) {
            propLabels.putIfAbsent(lm.group(1), lm.group(2));
        }
        // 数据属性 rdfs:range 的 XSD 类型（清单里标出，避免 LLM 把日期时间按值含连字符判成 xsd:string）
        java.util.Map<String, String> dataPropTypes = TtlIriCorrector.extractDataPropertyTypes(ttl);

        // Step 2a: 数据属性 — 提取 (属性, domain) 配对
        java.util.Map<String, java.util.LinkedHashSet<String>> dataPropDomains =
            extractPropDomainPairs(ttl, dataPropNames);

        // Step 2b: 对象属性 — 提取 (属性, domain, range) 三元组
        java.util.Map<String, java.util.LinkedHashSet<String>> objPropTriples =
            extractObjPropDomainRangePairs(ttl, objPropNames);

        // Step 3: 按 domain 类分组并计数

        // 3a: 数据属性 — (属性, domain) 配对
        java.util.Map<String, java.util.List<String>> domainToDataProps = new java.util.LinkedHashMap<>();
        int totalDataPairs = 0;
        for (java.util.Map.Entry<String, java.util.LinkedHashSet<String>> e : dataPropDomains.entrySet()) {
            String propName = e.getKey();
            java.util.LinkedHashSet<String> domains = e.getValue();
            if (domains.isEmpty()) {
                domainToDataProps.computeIfAbsent("(未指定域)", k -> new java.util.ArrayList<>()).add(propName);
                totalDataPairs++;
            } else {
                for (String domain : domains) {
                    domainToDataProps.computeIfAbsent(domain, k -> new java.util.ArrayList<>()).add(propName);
                    totalDataPairs++;
                }
            }
        }
        if (totalDataPairs == 0) {
            totalDataPairs = dataPropNames.size();
        }

        // 3b: 对象属性 — (属性, domain, range) 三元组
        // 格式: domain -> "propName → rangeClass"
        java.util.Map<String, java.util.List<String>> domainToObjTriples = new java.util.LinkedHashMap<>();
        int totalObjTriples = 0;
        for (java.util.Map.Entry<String, java.util.LinkedHashSet<String>> e : objPropTriples.entrySet()) {
            String propName = e.getKey();
            java.util.LinkedHashSet<String> triples = e.getValue();
            if (triples.isEmpty()) {
                domainToObjTriples.computeIfAbsent("(未指定域)", k -> new java.util.ArrayList<>())
                    .add(propName + " → (未指定)");
                totalObjTriples++;
            } else {
                for (String triple : triples) {
                    // triple 格式: "DomainClass->RangeClass"
                    String[] parts = triple.split("->", 2);
                    String domain = parts.length > 0 ? parts[0].trim() : "(未指定域)";
                    String range = parts.length > 1 ? parts[1].trim() : "(未指定)";
                    domainToObjTriples.computeIfAbsent(domain, k -> new java.util.ArrayList<>())
                        .add(propName + " → " + range);
                    totalObjTriples++;
                }
            }
        }
        if (totalObjTriples == 0) {
            totalObjTriples = objPropNames.size();
        }

        // Step 4: 输出对象属性清单（按 domain 分组，显示 → range）
        sb.append("\nTotal_ObjectProperties = ").append(totalObjTriples).append("\n");
        sb.append("ObjectProperty 清单（按domain类分组，显示→目标类）:\n");
        if (domainToObjTriples.isEmpty()) {
            for (String p : objPropNames) {
                sb.append("  - :").append(p).append(propLabelSuffix(p, propLabels)).append("\n");
            }
        } else {
            for (java.util.Map.Entry<String, java.util.List<String>> entry : domainToObjTriples.entrySet()) {
                sb.append("  [domain: :").append(entry.getKey()).append("]\n");
                for (String desc : entry.getValue()) {
                    int arrow = desc.indexOf(" → ");
                    String pn = arrow >= 0 ? desc.substring(0, arrow) : desc;
                    sb.append("    - :").append(desc).append(propLabelSuffix(pn, propLabels)).append("\n");
                }
            }
        }

        // Step 5: 输出数据属性清单（按 domain 分组）
        sb.append("\nTotal_DataProperties = ").append(totalDataPairs).append("\n");
        sb.append("DatatypeProperty 清单（按domain类分组，每组内的属性属于该类）:\n");
        if (domainToDataProps.isEmpty()) {
            for (String p : dataPropNames) {
                sb.append("  - :").append(p).append(propLabelSuffix(p, propLabels))
                        .append(propTypeSuffix(p, dataPropTypes)).append("\n");
            }
        } else {
            for (java.util.Map.Entry<String, java.util.List<String>> entry : domainToDataProps.entrySet()) {
                sb.append("  [domain: :").append(entry.getKey()).append("]\n");
                for (String prop : entry.getValue()) {
                    sb.append("    - :").append(prop).append(propLabelSuffix(prop, propLabels))
                            .append(propTypeSuffix(prop, dataPropTypes)).append("\n");
                }
            }
        }

        // Step 6: SWRL 规则 body 依赖清单。属性清单按 domain 分组时，dataTime/areaCode/userNo 这类
        // 共享键/时间列只会出现在一个 domain 下，LLM 会因此漏掉其它类的映射；这里把规则实际读取的
        // (类, 属性) 显式列出来，允许它们跨 domain 映射，从源头避免「规则必然 0 命中」。
        appendSwrlBodyRequirementList(sb, ttl);

        return sb.toString();
    }

    /**
     * 追加「SWRL 规则 body 依赖」清单：把每个规则类 body 实际读取的数据属性显式列在该类下。
     * 这些属性即使 rdfs:domain 声明在别的类（跨类共享的键/时间列），也必须为该类各输出一条映射。
     */
    private void appendSwrlBodyRequirementList(StringBuilder sb, String ttl) {
        try {
            Map<String, Set<String>> headByClass = new java.util.LinkedHashMap<>();
            Set<String> unscoped = new java.util.LinkedHashSet<>();
            Map<String, Set<String>> bodyByClass =
                    SwrlDerivedProperties.fromTtlBodyPropsByClass(ttl, headByClass, unscoped);
            if (bodyByClass.isEmpty()) return;
            // 规则 head 产出的推导属性不该手填映射，与 Step3 前置校验同口径排除
            Map<String, Set<String>> derivedByClass = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Set<String>> e : SwrlDerivedProperties.fromTtlByClass(ttl).entrySet()) {
                Set<String> lower = derivedByClass.computeIfAbsent(
                        e.getKey().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
                for (String p : e.getValue()) {
                    if (p != null && !p.isBlank()) lower.add(p.toLowerCase(Locale.ROOT));
                }
            }
            Map<String, Set<String>> superClassByLower = new java.util.LinkedHashMap<>();
            for (Map<String, Set<String>> edges : List.of(
                    TtlIriCorrector.parseTtlSubClassOf(ttl),
                    TtlIriCorrector.parseTtlEquivalentClass(ttl))) {
                for (Map.Entry<String, Set<String>> se : edges.entrySet()) {
                    Set<String> parents = superClassByLower.computeIfAbsent(
                            se.getKey().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
                    for (String p : se.getValue()) {
                        if (p != null && !p.isBlank()) parents.add(p.toLowerCase(Locale.ROOT));
                    }
                }
            }
            Set<String> declared = new java.util.LinkedHashSet<>();
            for (String p : TtlIriCorrector.parseTtlProperties(ttl).keySet()) {
                String local = p == null ? "" : p.trim().toLowerCase(Locale.ROOT);
                if (!local.isEmpty()) declared.add(local);
            }
            Map<String, Map<String, String>> classInfoLower = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlClasses(ttl).entrySet()) {
                classInfoLower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
            StringBuilder section = new StringBuilder();
            for (Map.Entry<String, Set<String>> e : bodyByClass.entrySet()) {
                String clsKey = e.getKey();
                List<String> props = new java.util.ArrayList<>();
                for (String raw : e.getValue()) {
                    String prop = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
                    if (prop.isEmpty() || !declared.contains(prop)) continue;
                    if (SwrlDerivedProperties.isDerivedForClassOrAncestor(
                            derivedByClass, superClassByLower, clsKey, prop)) continue;
                    props.add(raw.trim());
                }
                if (props.isEmpty()) continue;
                Map<String, String> info = classInfoLower.get(clsKey);
                String label = info == null ? "" : info.getOrDefault("label", "");
                // class 短名用 TTL 里的大小写（body 解析得到的是小写键），避免 LLM 写出大小写不一致的 classIri
                String iriLocal = info == null ? "" : normalizeLocalName(info.getOrDefault("iri", ""));
                section.append("  [class: :").append(iriLocal.isBlank() ? clsKey : iriLocal);
                if (label != null && !label.isBlank()) section.append(" (").append(label).append(")");
                section.append("] 规则读取: :").append(String.join(", :", props)).append("\n");
            }
            if (section.length() == 0) return;
            sb.append("\n# ----------------------------------------\n");
            sb.append("# 【强制】SWRL 规则 body 依赖的数据属性（下列每个 (类, 属性) 都必须输出一条 dataPropertyMappings）\n");
            sb.append("#   规则在 body 里从这些类读取这些属性。即使该属性的 rdfs:domain 声明在别的类\n");
            sb.append("#   （dataTime/areaCode/userNo/meterAssetNo 等跨类共享的键/时间列），也必须为下列每个类各输出一条映射；\n");
            sb.append("#   否则实例化后该规则 body 合取断链、推理必然 0 命中。属性 IRI 照抄上方属性清单。\n");
            sb.append(section);
        } catch (Exception e) {
            log.warn("[属性清单] 追加 SWRL 规则依赖清单失败，跳过: {}", e.getMessage());
        }
    }

    /** 属性清单里在 IRI 后附加 (label: xxx)，帮助 LLM 按中文语义匹配后照抄正确 IRI。 */
    private String propLabelSuffix(String propName, java.util.Map<String, String> propLabels) {
        String label = propLabels.get(propName);
        return (label != null && !label.isBlank()) ? "  (label: " + label + ")" : "";
    }

    /** 数据属性清单里在 IRI 后附加 (range: xsd:dateTime)，帮助 LLM 使用本体声明的类型。 */
    private String propTypeSuffix(String propName, java.util.Map<String, String> dataPropTypes) {
        String dt = dataPropTypes.get(propName);
        return (dt != null && !dt.isBlank()) ? "  (range: " + dt + ")" : "";
    }


    /**
     * 从 TTL 中提取指定数据属性的 rdfs:domain 类集合。
     * 返回 Map<属性名, Set<domain类名>>。无 domain 声明的属性对应空 Set。
     *
     * <p>委托 {@link TtlIriCorrector#parseTtlDataPropertyDomains} 做语句级解析：旧实现对每个属性
     * 在整段 TTL 里做「属性名 … 500 字符内找 rdfs:domain」的懒惰匹配，属性本身没有 domain 时会
     * 越过语句边界把下一个属性的 domain 误挂过来（进而误导 LLM 的类归属）。</p>
     */
    private java.util.Map<String, java.util.LinkedHashSet<String>> extractPropDomainPairs(
        String ttl, java.util.LinkedHashSet<String> propNames) {

        java.util.Map<String, java.util.LinkedHashSet<String>> result = new java.util.LinkedHashMap<>();
        java.util.Map<String, Set<String>> parsed = TtlIriCorrector.parseTtlDataPropertyDomains(ttl);
        for (String propName : propNames) {
            result.put(propName, new java.util.LinkedHashSet<>(parsed.getOrDefault(propName, Set.of())));
        }
        return result;
    }

    /**
     * 从 TTL 中提取指定对象属性的 (domain, range) 配对。
     * 返回 Map<属性名, Set<"DomainClass->RangeClass">>。
     *
     * 每个对象属性可有多个 domain 声明及多个 range 声明（逗号分隔或多次声明），
     * 需要为每个 (domain, range) 组合生成一条记录。
     */
    private java.util.Map<String, java.util.LinkedHashSet<String>> extractObjPropDomainRangePairs(
        String ttl, java.util.LinkedHashSet<String> propNames) {

        java.util.Map<String, java.util.LinkedHashSet<String>> result = new java.util.LinkedHashMap<>();

        for (String propName : propNames) {
            java.util.LinkedHashSet<String> triples = new java.util.LinkedHashSet<>();

            // 匹配每个对象属性声明块（从 :propName a owl:ObjectProperty 到结尾 .）。
            // 修复：对象属性若被 LLM 写成裸声明 `:prop a owl:ObjectProperty ;`（以 ; 结尾、无 domain/range），
            // 旧的 `[\\s\\S]{0,1500}?\\.` 会越过 ; 一直吃到下一个数据属性块的 .，
            // 把下一个数据属性的 rdfs:domain 误当成该对象属性的 domain（如所有裸对象属性都被误标 domain=:DayLineLoss）。
            // 终止条件改为：遇到 `.` 结束，或遇到 `;` 后紧跟新主语（空白 + `:`）也立即结束。
            java.util.regex.Pattern declPattern = java.util.regex.Pattern.compile(
                "(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:" + java.util.regex.Pattern.quote(propName) + "\\b" +
                "\\s+a\\s+owl:ObjectProperty[\\s\\S]{0,1500}?(?:\\.|;(?=\\s*(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:[\\p{L}_]))"
            );
            java.util.regex.Matcher declMatcher = declPattern.matcher(ttl);
            while (declMatcher.find()) {
                String block = declMatcher.group();

                // 提取 domain 值列表
                java.util.LinkedHashSet<String> blockDomains = new java.util.LinkedHashSet<>();
                java.util.regex.Matcher domainM =
                    java.util.regex.Pattern.compile("rdfs:domain\\s+([^;.]+)").matcher(block);
                while (domainM.find()) {
                    String dList = domainM.group(1).trim();
                    java.util.regex.Matcher dm2 =
                        java.util.regex.Pattern.compile(":?([\\p{L}_][\\p{L}\\p{N}_-]*)").matcher(dList);
                    while (dm2.find()) {
                        String d = dm2.group(1);
                        if (!isBuiltinNamespacePrefix(d)) blockDomains.add(d);
                    }
                }

                // 提取 range 值列表
                java.util.LinkedHashSet<String> blockRanges = new java.util.LinkedHashSet<>();
                java.util.regex.Matcher rangeM =
                    java.util.regex.Pattern.compile("rdfs:range\\s+([^;.]+)").matcher(block);
                while (rangeM.find()) {
                    String rList = rangeM.group(1).trim();
                    java.util.regex.Matcher rm2 =
                        java.util.regex.Pattern.compile(":?([\\p{L}_][\\p{L}\\p{N}_-]*)").matcher(rList);
                    while (rm2.find()) {
                        String r = rm2.group(1);
                        if (!isBuiltinNamespacePrefix(r)) blockRanges.add(r);
                    }
                }

                // 生成 domain × range 的笛卡尔积
                if (blockDomains.isEmpty()) {
                    if (blockRanges.isEmpty()) {
                        triples.add("(未指定域)->(未指定)");
                    } else {
                        for (String r : blockRanges) {
                            triples.add("(未指定域)->" + r);
                        }
                    }
                } else {
                    if (blockRanges.isEmpty()) {
                        for (String d : blockDomains) {
                            triples.add(d + "->(未指定)");
                        }
                    } else {
                        for (String d : blockDomains) {
                            for (String r : blockRanges) {
                                triples.add(d + "->" + r);
                            }
                        }
                    }
                }
            }

            result.put(propName, triples);
        }

        return result;
    }

    /**
     * 判断名称是否为内置命名空间的前缀（非本体类），避免将 xsd:string 等误识别为 domain 类。
     */
    private boolean isBuiltinNamespacePrefix(String name) {
        // 常见的非本体类词汇：数据类型、内置属性等
        return name.startsWith("xsd") || name.startsWith("rdf") || name.startsWith("rdfs") ||
               name.startsWith("owl") || name.equals("Resource") || name.equals("Thing") ||
               name.equals("string") || name.equals("integer") || name.equals("decimal") ||
               name.equals("boolean") || name.equals("float") || name.equals("double") ||
               name.equals("dateTime") || name.equals("date") || name.equals("time") ||
               name.equals("anyURI") || name.equals("langString") || name.equals("Literal") ||
               // OWL/RDF 匿名类表达式关键字：如 rdfs:domain [ owl:unionOf (:A :B) ]，
               // 其中的 unionOf/oneOf/Class 等不是本体类，若不放行会误当成 domain 类名，
               // 凭空造出 [domain: :unionOf] 这样的假分组，虚增 Total_DataProperties。
               name.equals("a") || name.equals("Class") || name.equals("Datatype") ||
               name.equals("unionOf") || name.equals("oneOf") ||
               name.equals("intersectionOf") || name.equals("complementOf") ||
               name.equals("Restriction") || name.equals("allValuesFrom") ||
               name.equals("someValuesFrom") || name.equals("hasValue") ||
               name.equals("onProperty") || name.equals("onClass") ||
               name.equals("minCardinality") || name.equals("maxCardinality") ||
               name.equals("cardinality");
    }

    /**
     * 从任务的 fieldPropertyMapping 中解析 Step1 用户选择的表名列表。
     * 如果未选择或解析失败，返回空集合（表示使用全部表）。
     */
    private Set<String> getSelectedTables(InstantiationTask task) {
        try {
            if (task.getFieldPropertyMapping() != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> fieldMap = objectMapper.readValue(task.getFieldPropertyMapping(), Map.class);
                if (fieldMap.containsKey("selectedTables")) {
                    @SuppressWarnings("unchecked")
                    List<String> tables = (List<String>) fieldMap.get("selectedTables");
                    if (tables != null && !tables.isEmpty()) {
                        return new java.util.LinkedHashSet<>(tables);
                    }
                }
            }
        } catch (Exception ignored) {}
        return Set.of();
    }

    private String formatTableSchema(Map<String, Object> dsInfo) {
        return formatTableSchema(dsInfo, Set.of());
    }

    private String formatTableSchema(Map<String, Object> dsInfo, Set<String> selectedTables) {
        StringBuilder sb = new StringBuilder();
        boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());
        for (Map<String, Object> table : tables) {
            String key = tableKey(table);
            String schema = (String) table.get("schema");
            String dsName = (String) table.get("datasourceName");
            // 如果有选定的表范围，仅格式化选中的表
            if (hasSelection && !selectedTables.contains(key)) {
                continue;
            }
            sb.append("## 表: ").append(key).append("\n");
            if (dsName != null && !dsName.isEmpty()) {
                sb.append("- 数据源: ").append(dsName).append("\n");
            }
            if (schema != null && !schema.isEmpty()) {
                sb.append("- schema: ").append(schema).append("\n");
            }
            // 行数：让 LLM 区分事实表（行数极大）与维度表（行数少），避免把维度类映射到事实表、在两个事实表之间建对象属性
            Object rcObj = dsInfo.get("tableRowCounts");
            if (rcObj instanceof Map) {
                Object rc = ((Map<?, ?>) rcObj).get(key);
                if (rc instanceof Number) {
                    long rcVal = ((Number) rc).longValue();
                    if (rcVal >= 0) {
                        sb.append("- 行数: ").append(rcVal).append("\n");
                    }
                }
            }
            // 显式列出主键列清单：复合主键（联合主键）是多列，逐列「主键=true」不直观，清单让 LLM 一眼识别联合主键。
            Object pkObj = table.get("primaryKey");
            if (pkObj instanceof java.util.List && !((java.util.List<?>) pkObj).isEmpty()) {
                sb.append("- 主键列: ").append(pkObj).append("\n");
            }
            sb.append("| 列名 | 类型 | 主键 | 可空 | 注释 |\n");
            sb.append("|------|------|------|------|------|\n");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> columns = (List<Map<String, Object>>) table.getOrDefault("columns", List.of());
            for (Map<String, Object> col : columns) {
                sb.append("| ").append(col.getOrDefault("name", ""))
                  .append(" | ").append(col.getOrDefault("type", ""))
                  .append(" | ").append(col.getOrDefault("primaryKey", false))
                  .append(" | ").append(col.getOrDefault("nullable", true))
                  .append(" | ").append(col.getOrDefault("comment", ""))
                  .append(" |\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /**
     * 格式化表结构（含数据样例），供 LLM 映射时使用。
     * 数据样例帮助 LLM 判断实际数据内容与 XSD 类型的兼容性。
     */
    private String formatTableSchemaWithSamples(Map<String, Object> dsInfo, Set<String> selectedTables) {
        // 先复用原有纯 schema 输出
        String schemaOnly = formatTableSchema(dsInfo, selectedTables);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());
        boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();

        // 收集需要采样的表（每张表带 datasourceId，跨数据源/跨 schema 授权按表独立连接采样）
        List<Map<String, Object>> targetTables = new java.util.ArrayList<>();
        for (Map<String, Object> table : tables) {
            String key = tableKey(table);
            if (hasSelection && !selectedTables.contains(key)) continue;
            targetTables.add(table);
        }
        if (targetTables.isEmpty()) return schemaOnly;

        // 选表很多时逐表采样是「点击生成 → 首个输出」卡顿的主因：限定最多采样表数与每表行数，
        // 并限 4 并发读取；样例只用于 dataType/关联键推断，少采不影响主体 schema。
        int sampleMaxTables = Math.max(1, systemConfigService.getInt(
                SystemConfigService.KEY_INSTANTIATION_MAPPING_SAMPLE_TABLES_MAX,
                SystemConfigService.DEFAULT_INSTANTIATION_MAPPING_SAMPLE_TABLES_MAX));
        int sampleRows = Math.max(1, systemConfigService.getInt(
                SystemConfigService.KEY_INSTANTIATION_MAPPING_SAMPLE_ROWS,
                SystemConfigService.DEFAULT_INSTANTIATION_MAPPING_SAMPLE_ROWS));
        int totalTables = targetTables.size();
        List<Map<String, Object>> sampleTargets = targetTables;
        if (totalTables > sampleMaxTables) {
            sampleTargets = new java.util.ArrayList<>(targetTables.subList(0, sampleMaxTables));
            log.info("数据采样: 选中 {} 张表，按配置仅采样前 {} 张", totalTables, sampleMaxTables);
        }

        // 采样数据：并发读取，结果按 tableKey 归组（保持原选中顺序）
        Map<String, List<Map<String, String>>> samples = new java.util.LinkedHashMap<>();
        try {
            List<List<Map<String, String>>> sampleResults = new java.util.ArrayList<>(
                    java.util.Collections.nCopies(sampleTargets.size(), List.of()));
            List<java.util.concurrent.Future<?>> sampleFutures = new java.util.ArrayList<>();
            for (int i = 0; i < sampleTargets.size(); i++) {
                final int idx = i;
                Map<String, Object> table = sampleTargets.get(i);
                final String dsId = (String) table.get("datasourceId");
                final String key = tableKey(table);
                sampleFutures.add(SCHEMA_FETCH_EXECUTOR.submit(() -> {
                    try {
                        DataSource ds = (dsId != null && !dsId.isBlank()) ? dataSourceService.getById(dsId) : null;
                        if (ds != null) {
                            sampleResults.set(idx, fetchDataSamples(ds, List.of(table), sampleRows)
                                    .getOrDefault(key, List.of()));
                        }
                    } catch (Exception e) {
                        log.warn("采样表 {} 失败: {}", key, e.getMessage());
                    }
                }));
            }
            for (java.util.concurrent.Future<?> f : sampleFutures) {
                try {
                    f.get();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.warn("等待表采样失败: {}", e.getMessage());
                }
            }
            for (int i = 0; i < sampleTargets.size(); i++) {
                samples.put(tableKey(sampleTargets.get(i)), sampleResults.get(i));
            }
            long totalRows = samples.values().stream().filter(r -> !r.isEmpty()).count();
            log.info("数据采样完成: {}/{} 张表成功获取样例数据（每表最多 {} 行）", totalRows, sampleTargets.size(), sampleRows);
        } catch (Exception e) {
            log.warn("数据采样失败，回退到纯schema模式: {}", e.getMessage());
            return schemaOnly;
        }

        // 追加数据样例到 schema 末尾
        StringBuilder sb = new StringBuilder(schemaOnly);
        sb.append("\n## 各表数据样例（每表最多 ").append(sampleRows)
                .append(" 行，用于准确判断 dataType 与跨表关联键）：\n");
        if (totalTables > sampleTargets.size()) {
            sb.append("注意：选中表共 ").append(totalTables).append(" 张，仅对前 ")
                    .append(sampleTargets.size()).append(" 张提供数据样例。\n");
        }
        sb.append("用途一：根据实际数据内容（而非仅列类型）决定 dataType。例如 varchar 列的值若为 \"JL00000046\" 应设 dataType=xsd:string，即使本体属性 range 声明为 xsd:decimal，类型冲突时以数据实际内容为准。\n");
        sb.append("用途二：当两张表没有主键/外键时，用样例值比对找出「值域重合」的列，作为 tableJoinKeys 的关联键（跨表关联键推断）。\n\n");

        for (Map.Entry<String, List<Map<String, String>>> entry : samples.entrySet()) {
            String tableName = entry.getKey();
            List<Map<String, String>> rows = entry.getValue();
            if (rows.isEmpty()) continue;

            // 收集列名
            java.util.LinkedHashSet<String> colNames = new java.util.LinkedHashSet<>();
            for (Map<String, String> row : rows) {
                colNames.addAll(row.keySet());
            }

            sb.append("### ").append(tableName).append("\n");
            sb.append("| 行号 |");
            for (String col : colNames) {
                sb.append(" ").append(truncateColName(col)).append(" |");
            }
            sb.append("\n|------|");
            for (int i = 0; i < colNames.size(); i++) sb.append("------|");
            sb.append("\n");

            int rowNum = 0;
            for (Map<String, String> row : rows) {
                rowNum++;
                sb.append("| ").append(rowNum).append(" |");
                for (String col : colNames) {
                    String val = row.getOrDefault(col, "");
                    sb.append(" ").append(truncateSampleValue(val)).append(" |");
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** 截断过长的列名 */
    private String truncateColName(String name) {
        return (name != null && name.length() > 30) ? name.substring(0, 28) + ".." : (name != null ? name : "");
    }

    /** 截断过长的样例值，处理 null 和特殊字符 */
    private String truncateSampleValue(String val) {
        if (val == null) return "NULL";
        // 去除换行符，避免破坏 markdown 表格
        String cleaned = val.replace("\n", " ").replace("\r", " ").replace("|", "\\|");
        if (cleaned.length() > 50) cleaned = cleaned.substring(0, 48) + "..";
        return cleaned.isEmpty() ? "(空)" : cleaned;
    }

    /**
     * 从数据源表中采集前 N 行数据样例。
     * @return 表名 → 行列表(列名→值) 的映射
     */
    private Map<String, List<Map<String, String>>> fetchDataSamples(
            DataSource ds, List<Map<String, Object>> tables, int limit) throws SQLException {
        Map<String, List<Map<String, String>>> result = new java.util.LinkedHashMap<>();
        boolean isOracleLike = DbTypeUtil.isOracleLike(getCachedDbType(ds));
        try (Connection conn = createJdbcConnection(ds)) {
            for (Map<String, Object> table : tables) {
                String tableName = (String) table.getOrDefault("tableName", table.get("name"));
                String key = tableKey(table);
                String schema = (String) table.get("schema");
                try {
                    // 跨 schema 授权的表必须用 schema.table 限定，否则连接用户默认 schema 下查不到
                    String fullName = (schema != null && !schema.isEmpty())
                            ? quoteIdentifier(schema, ds) + "." + quoteIdentifier(tableName, ds)
                            : quoteIdentifier(tableName, ds);
                    // Oracle 11g/达梦不支持 LIMIT，用 ROWNUM 限制采样行数
                    String sql = isOracleLike
                            ? "SELECT * FROM " + fullName + " WHERE ROWNUM <= " + limit
                            : "SELECT * FROM " + fullName + " LIMIT " + limit;
                    List<Map<String, String>> rows = new java.util.ArrayList<>();
                    try (java.sql.Statement stmt = conn.createStatement();
                         ResultSet rs = stmt.executeQuery(sql)) {
                        java.sql.ResultSetMetaData meta = rs.getMetaData();
                        int colCount = meta.getColumnCount();
                        while (rs.next()) {
                            Map<String, String> row = new java.util.LinkedHashMap<>();
                            for (int i = 1; i <= colCount; i++) {
                                String colName = meta.getColumnName(i);
                                String val = rs.getString(i);
                                row.put(colName, val);
                            }
                            rows.add(row);
                        }
                    }
                    result.put(key, rows);
                } catch (SQLException e) {
                    log.warn("采样表 {} 失败: {}", tableName, e.getMessage());
                    result.put(key, List.of()); // 空列表表示采样失败
                }
            }
        }
        return result;
    }

    /**
     * 将 LLM 返回的映射字段名标准化为前端期望的字段名。
     * 不同模型可能使用不同的字段命名惯例，此方法消除差异。
     */
    private Map<String, Object> normalizePipelineMapping(Map<String, Object> raw) {
        Map<String, Object> normalized = new java.util.LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawDataList = (List<Map<String, Object>>) raw.getOrDefault("dataPropertyMappings", List.of());
        List<Map<String, Object>> dataList = new java.util.ArrayList<>();
        for (Map<String, Object> m : rawDataList) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("className", getStr(m, "className", "class", "sourceClass", "domainClass"));
            item.put("classIri", getStr(m, "classIri", "classIRI", "classUri", "ontologyClassIri"));
            item.put("propertyIri", getStr(m, "propertyIri", "property", "propertyUri", "iri", "dataProperty", "ontologyProperty"));
            item.put("propertyLabel", getStr(m, "propertyLabel", "label", "propertyName"));
            item.put("column", getStr(m, "column", "matchedColumn", "sourceColumn", "columnName", "dbColumn"));
            item.put("tableName", getStr(m, "tableName", "table", "matchedTable"));
            item.put("columnType", getStr(m, "columnType", "type", "sourceType", "dbType"));
            item.put("columnComment", getStr(m, "columnComment", "comment", "description"));
            item.put("dataType", getStr(m, "dataType", "datatype", "type"));
            item.put("transformRule", getStr(m, "transformRule", "rule", "mappingType", "transform"));
            item.put("confidence", parseConf(m, 0));
            item.put("reason", getStr(m, "reason", "description", "note"));
            // 多值属性字段（v3.0 新增，全部可选）
            item.put("isMultiValued", Boolean.TRUE.equals(m.get("isMultiValued")) ||
                    "true".equalsIgnoreCase(String.valueOf(m.getOrDefault("isMultiValued", ""))) ||
                    "true".equalsIgnoreCase(String.valueOf(m.getOrDefault("is_multi_valued", ""))));
            item.put("valueSeparator", getStr(m, "valueSeparator", "value_separator"));
            item.put("customSeparator", getStr(m, "customSeparator", "custom_separator"));
            item.put("collectionType", getStr(m, "collectionType", "collection_type"));
            dataList.add(item);
        }
        normalized.put("dataPropertyMappings", dataList);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawObjList = (List<Map<String, Object>>) raw.getOrDefault("objectPropertyMappings", List.of());
        List<Map<String, Object>> objList = new java.util.ArrayList<>();
        for (Map<String, Object> m : rawObjList) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("className", getStr(m, "className", "class", "sourceClass", "domainClass"));
            item.put("classIri", getStr(m, "classIri", "classIRI", "classUri", "ontologyClassIri"));
            item.put("objectPropertyIri", getStr(m, "objectPropertyIri", "ontologyProperty", "property", "propertyUri", "objectProperty", "iri"));
            item.put("objectPropertyLabel", getStr(m, "objectPropertyLabel", "propertyLabel", "label"));
            item.put("sourceTableName", getStr(m, "sourceTableName", "sourceTable", "srcTable"));
            String srcCol = getStr(m, "sourceMatchedColumn", "sourceColumn", "matchedColumn", "foreignKey", "fkColumn", "joinColumn");
            item.put("sourceMatchedColumn", srcCol);
            List<String> srcCols = strList(m.get("sourceMatchedColumns"));
            if (srcCols.isEmpty() && !srcCol.isEmpty()) srcCols = List.of(srcCol);
            item.put("sourceMatchedColumns", srcCols);
            item.put("targetClassIri", getStr(m, "targetClassIri", "targetClass", "targetType", "target", "rangeClass"));
            item.put("targetClassLabel", getStr(m, "targetClassLabel", "targetLabel"));
            item.put("targetTableName", getStr(m, "targetTableName", "targetTable", "tgtTable"));
            String tgtCol = getStr(m, "targetMatchedColumn", "targetColumn", "targetPk", "pkColumn");
            item.put("targetMatchedColumn", tgtCol);
            List<String> tgtCols = strList(m.get("targetMatchedColumns"));
            if (tgtCols.isEmpty() && !tgtCol.isEmpty()) tgtCols = List.of(tgtCol);
            item.put("targetMatchedColumns", tgtCols);
            item.put("matchedColumn", getStr(m, "matchedColumn", "sourceMatchedColumn", "sourceColumn", "foreignKey", "fkColumn", "joinColumn"));
            item.put("confidence", parseConf(m, 0));
            item.put("reason", getStr(m, "reason", "description", "note"));
            objList.add(item);
        }
        normalized.put("objectPropertyMappings", objList);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawJoinList = (List<Map<String, Object>>) raw.getOrDefault("tableJoinKeys", List.of());
        List<Map<String, Object>> joinList = new java.util.ArrayList<>();
        for (Map<String, Object> m : rawJoinList) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("className", getStr(m, "className", "class", "classLabel"));
            item.put("tableName", getStr(m, "tableName", "table", "extensionTable", "extensionTableName"));
            item.put("joinKeyColumn", getStr(m, "joinKeyColumn", "joinColumn", "extensionKeyColumn", "targetKeyColumn"));
            item.put("mainKeyColumn", getStr(m, "mainKeyColumn", "sourceKeyColumn", "mainTableKeyColumn"));
            item.put("mainTable", getStr(m, "mainTable", "mainTableName"));
            joinList.add(item);
        }
        normalized.put("tableJoinKeys", joinList);

        return normalized;
    }

    /**
     * 对 normalize 后的映射补全 classIri（通过本体 ObjectType 的 label / localName 解析）
     */
    private void resolveMappingClassIris(Map<String, Object> normalized, String ontologyId) {
        if (normalized == null || ontologyId == null) return;
        List<ObjectType> objectTypes = ontologyService.listObjectTypes(ontologyId);
        Map<String, Map<String, String>> ttlClasses = loadTtlClassInfo(ontologyId);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dpList = (List<Map<String, Object>>) normalized.get("dataPropertyMappings");
        if (dpList != null) {
            for (Map<String, Object> dp : dpList) {
                String classIri = getStr(dp, "classIri");
                String className = getStr(dp, "className", "classLabel");
                if (!classIri.isEmpty()) {
                    String resolved = objectTypes == null ? classIri : resolveClassIri(classIri, objectTypes);
                    if (resolved != null && !resolved.equals(classIri)) {
                        dp.put("classIri", resolved);
                    } else if (!looksLikeFullIri(classIri)) {
                        // ObjectType 表缺该类（本体更新后 tm_object_type 未同步）→ 回退 TTL 声明
                        String t = matchTtlClassIri(ttlClasses, classIri);
                        if (!t.isEmpty()) dp.put("classIri", t);
                    }
                } else if (!className.isEmpty()) {
                    // classIri 为空时，尝试用 className（中文标签）解析；ObjectType 不命中再回退 TTL
                    String resolved = objectTypes == null ? className : resolveClassIri(className, objectTypes);
                    if (resolved != null && !resolved.isEmpty() && looksLikeFullIri(resolved)) {
                        dp.put("classIri", resolved);
                    } else {
                        String t = matchTtlClassIri(ttlClasses, className);
                        if (!t.isEmpty()) dp.put("classIri", t);
                    }
                }
            }
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> opList = (List<Map<String, Object>>) normalized.get("objectPropertyMappings");
        if (opList != null) {
            for (Map<String, Object> op : opList) {
                String classIri = getStr(op, "classIri");
                String className = getStr(op, "className", "classLabel");
                if (!classIri.isEmpty()) {
                    String resolved = objectTypes == null ? classIri : resolveClassIri(classIri, objectTypes);
                    if (resolved != null && !resolved.equals(classIri)) {
                        op.put("classIri", resolved);
                    } else if (!looksLikeFullIri(classIri)) {
                        String t = matchTtlClassIri(ttlClasses, classIri);
                        if (!t.isEmpty()) op.put("classIri", t);
                    }
                } else if (!className.isEmpty()) {
                    String resolved = objectTypes == null ? className : resolveClassIri(className, objectTypes);
                    if (resolved != null && !resolved.isEmpty() && looksLikeFullIri(resolved)) {
                        op.put("classIri", resolved);
                    } else {
                        String t = matchTtlClassIri(ttlClasses, className);
                        if (!t.isEmpty()) op.put("classIri", t);
                    }
                }
                // 同时补全 targetClassIri
                String targetIri = getStr(op, "targetClassIri");
                String targetLabel = getStr(op, "targetClassLabel");
                if (!targetIri.isEmpty()) {
                    String resolved = objectTypes == null ? targetIri : resolveClassIri(targetIri, objectTypes);
                    if (resolved != null && !resolved.equals(targetIri)) {
                        op.put("targetClassIri", resolved);
                    } else if (!looksLikeFullIri(targetIri)) {
                        String t = matchTtlClassIri(ttlClasses, targetIri);
                        if (!t.isEmpty()) op.put("targetClassIri", t);
                    }
                } else if (!targetLabel.isEmpty()) {
                    String resolved = objectTypes == null ? targetLabel : resolveClassIri(targetLabel, objectTypes);
                    if (resolved != null && !resolved.isEmpty() && looksLikeFullIri(resolved)) {
                        op.put("targetClassIri", resolved);
                    } else {
                        String t = matchTtlClassIri(ttlClasses, targetLabel);
                        if (!t.isEmpty()) op.put("targetClassIri", t);
                    }
                }
            }
        }
    }

    /** 是否已是完整 IRI（无需再解析）。 */
    private static boolean looksLikeFullIri(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://")
                || s.startsWith("urn:") || s.startsWith("doi:") || s.startsWith("info:"));
    }

    /** 读取本体 TTL 里声明的类（短名 → {iri,label}），用于 ObjectType 表缺类时的兜底解析。 */
    private Map<String, Map<String, String>> loadTtlClassInfo(String ontologyId) {
        if (ontologyId == null || ontologyId.isBlank()) return Map.of();
        Ontology ontology = ontologyService.getById(ontologyId);
        if (ontology == null) return Map.of();
        String ttl = getTtlContent(ontology);
        return (ttl == null || ttl.isBlank()) ? Map.of() : TtlIriCorrector.parseTtlClasses(ttl);
    }

    /** 按 TTL 类的 label / 本地名（含忽略大小写与空白）匹配完整类 IRI；匹配不到返回空串。 */
    private String matchTtlClassIri(Map<String, Map<String, String>> ttlClasses, String name) {
        if (ttlClasses == null || ttlClasses.isEmpty() || name == null || name.isBlank()) return "";
        String n = name.trim();
        for (Map<String, String> info : ttlClasses.values()) {
            String iri = info.getOrDefault("iri", "");
            if (iri.isEmpty()) continue;
            if (n.equals(info.getOrDefault("label", "")) || n.equals(normalizeLocalName(iri))) return iri;
        }
        String nl = n.toLowerCase(Locale.ROOT);
        for (Map<String, String> info : ttlClasses.values()) {
            String iri = info.getOrDefault("iri", "");
            if (iri.isEmpty()) continue;
            if (nl.equals(info.getOrDefault("label", "").trim().toLowerCase(Locale.ROOT))
                    || nl.equals(normalizeLocalName(iri).toLowerCase(Locale.ROOT))) return iri;
        }
        return "";
    }

    /** 映射缺 classIri / classIri 不是完整 IRI 时，按 TTL 类 label/local 补全（Step5 兜底）。 */
    private int fillMissingClassIris(List<Map<String, Object>> dpList,
                                     Map<String, Map<String, String>> ttlClasses) {
        if (dpList == null || dpList.isEmpty() || ttlClasses == null || ttlClasses.isEmpty()) return 0;
        int filled = 0;
        for (Map<String, Object> dp : dpList) {
            String iri = getStr(dp, "classIri");
            if (looksLikeFullIri(iri)) continue;
            String label = getStr(dp, "className", "classLabel");
            String resolved = iri.isEmpty() ? "" : matchTtlClassIri(ttlClasses, iri);
            if (resolved.isEmpty()) resolved = matchTtlClassIri(ttlClasses, label);
            if (!resolved.isEmpty()) {
                dp.put("classIri", resolved);
                filled++;
            }
        }
        return filled;
    }

    /** 对象属性映射两端类 IRI 的同类兜底（className / targetClassLabel → classIri / targetClassIri）。 */
    private int fillMissingObjectClassIris(List<Map<String, Object>> opList,
                                           Map<String, Map<String, String>> ttlClasses) {
        if (opList == null || opList.isEmpty() || ttlClasses == null || ttlClasses.isEmpty()) return 0;
        int filled = 0;
        for (Map<String, Object> op : opList) {
            String iri = getStr(op, "classIri");
            if (!looksLikeFullIri(iri)) {
                String label = getStr(op, "className", "classLabel");
                String resolved = iri.isEmpty() ? "" : matchTtlClassIri(ttlClasses, iri);
                if (resolved.isEmpty()) resolved = matchTtlClassIri(ttlClasses, label);
                if (!resolved.isEmpty()) {
                    op.put("classIri", resolved);
                    filled++;
                }
            }
            String targetIri = getStr(op, "targetClassIri");
            if (!looksLikeFullIri(targetIri)) {
                String targetLabel = getStr(op, "targetClassLabel");
                String resolved = targetIri.isEmpty() ? "" : matchTtlClassIri(ttlClasses, targetIri);
                if (resolved.isEmpty()) resolved = matchTtlClassIri(ttlClasses, targetLabel);
                if (!resolved.isEmpty()) {
                    op.put("targetClassIri", resolved);
                    filled++;
                }
            }
        }
        return filled;
    }

    /**
     * 根据 TTL 中实际声明的属性类型（owl:DatatypeProperty / owl:ObjectProperty），
     * 清除被 LLM 错误归类到 dataPropertyMappings 或 objectPropertyMappings 中的 IRI。
     * 例如：LLM 可能把 owl:ObjectProperty 的 IRI 填到数据属性映射的 propertyIri 中。
     */
    private void validatePropertyTypes(Map<String, Object> normalized, String ontologyId) {
        if (normalized == null || ontologyId == null) return;

        Ontology ontology = ontologyService.getById(ontologyId);
        if (ontology == null) return;
        String ttl = getTtlContent(ontology);
        if (ttl == null || ttl.isBlank()) return;

        String baseUri = getBaseUri(ontologyId);

        // 提取 TTL 中所有 owl:DatatypeProperty 的短名
        Set<String> dataPropNames = new java.util.HashSet<>();
        java.util.regex.Matcher dm = java.util.regex.Pattern.compile(
            "<?(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:([\\p{L}_][\\p{L}\\p{N}_-]*)>?\\s+a\\s+owl:DatatypeProperty\\b"
        ).matcher(ttl);
        while (dm.find()) {
            dataPropNames.add(dm.group(1));
        }

        // 提取 TTL 中所有 owl:ObjectProperty 的短名
        Set<String> objPropNames = new java.util.HashSet<>();
        java.util.regex.Matcher om = java.util.regex.Pattern.compile(
            "<?(?:[\\p{L}_][\\p{L}\\p{N}_-]*)?:([\\p{L}_][\\p{L}\\p{N}_-]*)>?\\s+a\\s+owl:ObjectProperty\\b"
        ).matcher(ttl);
        while (om.find()) {
            objPropNames.add(om.group(1));
        }

        // 如果 TTL 中没有显式的属性声明，跳过验证
        if (dataPropNames.isEmpty() && objPropNames.isEmpty()) return;

        String nsSharp = baseUri.endsWith("#") ? baseUri : baseUri + "#";
        String nsSlash = baseUri.endsWith("/") ? baseUri : baseUri + "/";

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> dpList = (List<Map<String, Object>>) normalized.get("dataPropertyMappings");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> opList = (List<Map<String, Object>>) normalized.get("objectPropertyMappings");

        int dpToOpMoved = 0;
        int opToDpMoved = 0;

        // 第一遍：检查数据属性映射中是否有对象属性IRI → 转移到对象属性列表
        if (dpList != null) {
            java.util.Iterator<Map<String, Object>> iter = dpList.iterator();
            while (iter.hasNext()) {
                Map<String, Object> dp = iter.next();
                String propertyIri = getStr(dp, "propertyIri");
                if (propertyIri == null || propertyIri.isEmpty()) continue;

                String shortName = extractShortName(propertyIri, nsSharp, nsSlash);
                if (shortName == null || shortName.isEmpty()) continue;

                // 如果该 IRI 被 TTL 明确声明为 ObjectProperty 且不是 DatatypeProperty，则转移到对象属性映射
                if (objPropNames.contains(shortName) && !dataPropNames.contains(shortName)) {
                    // 构造对象属性映射条目
                    Map<String, Object> opEntry = new java.util.LinkedHashMap<>();
                    opEntry.put("className", dp.getOrDefault("className", ""));
                    opEntry.put("classIri", dp.getOrDefault("classIri", ""));
                    opEntry.put("objectPropertyIri", propertyIri);
                    opEntry.put("objectPropertyLabel", dp.getOrDefault("propertyLabel", ""));
                    String col = getStr(dp, "column");
                    opEntry.put("sourceMatchedColumn", col);
                    opEntry.put("matchedColumn", col);
                    opEntry.put("sourceTableName", dp.getOrDefault("tableName", ""));
                    opEntry.put("targetClassIri", "");
                    opEntry.put("targetClassLabel", "");
                    opEntry.put("targetTableName", "");
                    opEntry.put("targetMatchedColumn", "");
                    opEntry.put("confidence", dp.getOrDefault("confidence", 5));
                    String reason = getStr(dp, "reason");
                    opEntry.put("reason", (reason.isEmpty() ? "" : reason + "; ")
                        + "该属性在本体中为对象属性，已自动从数据属性列表转移");
                    // 初始化 opList（如果尚不存在）
                    if (opList == null) {
                        opList = new java.util.ArrayList<>();
                        normalized.put("objectPropertyMappings", opList);
                    }
                    opList.add(opEntry);
                    iter.remove();
                    dpToOpMoved++;
                }
            }
        }

        // 第二遍：检查对象属性映射中是否有数据属性IRI → 转移到数据属性列表
        if (opList != null) {
            java.util.Iterator<Map<String, Object>> iter = opList.iterator();
            while (iter.hasNext()) {
                Map<String, Object> op = iter.next();
                String objectPropertyIri = getStr(op, "objectPropertyIri");
                if (objectPropertyIri == null || objectPropertyIri.isEmpty()) continue;

                String shortName = extractShortName(objectPropertyIri, nsSharp, nsSlash);
                if (shortName == null || shortName.isEmpty()) continue;

                // 如果该 IRI 被 TTL 明确声明为 DatatypeProperty 且不是 ObjectProperty，则转移到数据属性映射
                if (dataPropNames.contains(shortName) && !objPropNames.contains(shortName)) {
                    // 构造数据属性映射条目
                    Map<String, Object> dpEntry = new java.util.LinkedHashMap<>();
                    dpEntry.put("className", op.getOrDefault("className", ""));
                    dpEntry.put("classIri", op.getOrDefault("classIri", ""));
                    dpEntry.put("propertyIri", objectPropertyIri);
                    dpEntry.put("propertyLabel", op.getOrDefault("objectPropertyLabel", ""));
                    String col = getStr(op, "sourceMatchedColumn", "matchedColumn");
                    dpEntry.put("column", col);
                    dpEntry.put("columnType", "");
                    dpEntry.put("columnComment", "");
                    dpEntry.put("dataType", "");
                    dpEntry.put("transformRule", "直接映射");
                    dpEntry.put("confidence", op.getOrDefault("confidence", 5));
                    String reason = getStr(op, "reason");
                    dpEntry.put("reason", (reason.isEmpty() ? "" : reason + "; ")
                        + "该属性在本体中为数据属性，已自动从对象属性列表转移");
                    // 初始化 dpList（如果尚不存在）
                    if (dpList == null) {
                        dpList = new java.util.ArrayList<>();
                        normalized.put("dataPropertyMappings", dpList);
                    }
                    dpList.add(dpEntry);
                    iter.remove();
                    opToDpMoved++;
                }
            }
            // 清理：如果 opList 变空了，保持空列表（不设 null，调用方可能依赖非 null）
        }

        if (dpToOpMoved > 0) {
            log.info("validatePropertyTypes: 将 {} 条对象属性IRI从数据属性列表转移到对象属性列表", dpToOpMoved);
        }
        if (opToDpMoved > 0) {
            log.info("validatePropertyTypes: 将 {} 条数据属性IRI从对象属性列表转移到数据属性列表", opToDpMoved);
        }
    }

    /**
     * 自动纠正 LLM 自创的属性 IRI 前缀（类名 → 表名）。
     * 本体的数据属性 IRI 常形如 :表名__列名（如 :dwd_cst_bilg_cash_chk_rec_df__cash_chk_rec_id），
     * LLM 有时用类名作前缀（如 :CashRemittanceRecord__cash_chk_rec_id）。当 propertyIri 在本体中未命中、
     * 但「映射的 tableName__column」能精确命中本体已有属性时，自动改回正确 IRI，
     * 避免实例数据挂到本体未声明的游离谓词下。只改精确命中的，不碰合法映射，返回纠正条数。
     */
    private int resolveMappingPropertyIris(List<Map<String, Object>> dpList, String ontologyId) {
        if (dpList == null || dpList.isEmpty() || ontologyId == null || ontologyId.isEmpty()) return 0;

        Set<String> propIriSet = new HashSet<>();
        Set<String> propLocalSet = new HashSet<>();
        Set<String> propLabelSet = new HashSet<>();
        collectOntologyIriKnowledge(ontologyId,
                new HashSet<>(), new HashSet<>(), new HashSet<>(),
                propIriSet, propLocalSet, propLabelSet);
        if (propIriSet.isEmpty()) return 0;

        // 本地名（小写）→ 完整 IRI，用于回写正确 IRI
        Map<String, String> localToIri = new HashMap<>();
        for (String iri : propIriSet) {
            localToIri.putIfAbsent(localNameOf(iri).toLowerCase(), iri);
        }

        int fixed = 0;
        for (Map<String, Object> dp : dpList) {
            String propIri = str(dp.get("propertyIri"));
            if (propIri.isEmpty()) continue;
            if (isKnownIri(propIri, propIriSet, propLocalSet, propLabelSet)) continue; // 已正确，不碰
            String table = bareTableName(str(dp.get("tableName")));
            String col = str(dp.get("column"));
            if (table.isEmpty() || col.isEmpty()) continue;
            String full = localToIri.get((table + "__" + col).toLowerCase());
            if (full != null) {
                dp.put("propertyIri", full);
                fixed++;
                log.info("属性 IRI 自动纠正: {} → {}", propIri, full);
            }
        }
        if (fixed > 0) log.info("属性 IRI 自动纠正完成: {} 条", fixed);
        return fixed;
    }

    /** 一次读取本体 TTL 后解析出的属性知识，供数据/对象属性两个 filter 复用，避免重复读文件 + 重复正则。 */
    private static final class OntologyProps {
        final Set<String> dataProps;
        final Set<String> objProps;
        /** 数据属性短名 → 本体 rdfs:range 声明的 XSD 字面量类型（如 xsd:dateTime）。 */
        final Map<String, String> dataTypes;
        /**
         * 由 SWRL 规则 head 推导的数据属性，按归属类分组：类短名（小写）→ 属性短名集合。
         * 空串键表示无法确定归属类；该桶只记录日志、不做跨类剔除（避免误删真实源列/整类消失）。
         * 同一属性可能只在某个类上由规则推导，在其它类上仍是真实源列，因此按 (类, 属性) 判定。
         */
        final Map<String, Set<String>> swrlDerivedByClass;
        /** 数据属性短名（小写）→ TTL rdfs:domain 声明的类短名集合，用于校验「属性是否属于该映射类」。 */
        final Map<String, Set<String>> dataPropDomains;
        /** 类短名（小写）→ {iri,label}，用于把误挂的属性修正回 domain 类。 */
        final Map<String, Map<String, String>> classInfoByLower;
        /** 类短名（小写）→ 父类短名（小写），来自 TTL rdfs:subClassOf + ObjectType.parentIri。 */
        final Map<String, Set<String>> superClassByLower;
        /** 数据属性短名（小写）→ 归属类短名集合，来自 ObjectType.propertiesJson（TTL 无 domain 时兜底）。 */
        final Map<String, Set<String>> objectTypePropOwners;
        /**
         * 规则 body 依赖的数据属性短名（小写）。即使某条规则把它写在 head（复制/累积写回），
         * 也必须保留它的源列映射：否则类归属修正会把真实列移到别的类，规则 body 读不到 → 0 命中。
         */
        final Set<String> swrlBodyProps;
        OntologyProps(Set<String> dataProps, Set<String> objProps, Map<String, String> dataTypes,
                      Map<String, Set<String>> swrlDerivedByClass, Map<String, Set<String>> dataPropDomains,
                      Map<String, Map<String, String>> classInfoByLower,
                      Map<String, Set<String>> superClassByLower,
                      Map<String, Set<String>> objectTypePropOwners,
                      Set<String> swrlBodyProps) {
            this.dataProps = dataProps;
            this.objProps = objProps;
            this.dataTypes = dataTypes;
            this.swrlDerivedByClass = swrlDerivedByClass != null ? swrlDerivedByClass : Map.of();
            this.dataPropDomains = dataPropDomains != null ? dataPropDomains : Map.of();
            this.classInfoByLower = classInfoByLower != null ? classInfoByLower : Map.of();
            this.superClassByLower = superClassByLower != null ? superClassByLower : Map.of();
            this.objectTypePropOwners = objectTypePropOwners != null ? objectTypePropOwners : Map.of();
            this.swrlBodyProps = swrlBodyProps != null ? swrlBodyProps : Set.of();
        }
        boolean noProps() {
            return dataProps.isEmpty() && objProps.isEmpty();
        }
    }

    /** 读取本体 TTL 一次，解析出已声明数据属性/对象属性短名与数据属性的 XSD range（与确定性预映射同口径）。 */
    private OntologyProps loadOntologyProps(String ontologyId) {
        Set<String> empty = Set.of();
        if (ontologyId == null || ontologyId.isEmpty()) {
            return new OntologyProps(empty, empty, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());
        }
        Ontology ontology = ontologyService.getById(ontologyId);
        if (ontology == null) {
            return new OntologyProps(empty, empty, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());
        }
        String ttl = getTtlContent(ontology);
        boolean hasTtl = ttl != null && !ttl.isBlank();
        Map<String, Map<String, String>> props = hasTtl ? TtlIriCorrector.parseTtlProperties(ttl) : Map.of();

        Map<String, String> dataTypes = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : props.entrySet()) {
            String dt = e.getValue().getOrDefault("dataType", "");
            if (!dt.isEmpty()) dataTypes.put(e.getKey(), dt);
        }
        // 语句级解析全部 rdfs:domain（保留多 domain），供类归属校验使用
        Map<String, Set<String>> dataPropDomains = new java.util.LinkedHashMap<>();
        if (hasTtl) {
            for (Map.Entry<String, Set<String>> e : TtlIriCorrector.parseTtlDataPropertyDomains(ttl).entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    dataPropDomains.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
                }
            }
        }
        Map<String, Map<String, String>> classInfoByLower = new java.util.LinkedHashMap<>();
        if (hasTtl) {
            for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlClasses(ttl).entrySet()) {
                classInfoByLower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
        }

        // 子类关系：TTL rdfs:subClassOf + tm_object_type.parent_iri（TTL 缺声明时兜底）
        Map<String, Set<String>> superClassByLower = new java.util.LinkedHashMap<>();
        if (hasTtl) {
            for (Map.Entry<String, Set<String>> e : TtlIriCorrector.parseTtlSubClassOf(ttl).entrySet()) {
                String child = e.getKey().toLowerCase(Locale.ROOT);
                Set<String> parents = superClassByLower.computeIfAbsent(child, k -> new java.util.LinkedHashSet<>());
                for (String p : e.getValue()) {
                    if (p != null && !p.isBlank()) parents.add(p.toLowerCase(Locale.ROOT));
                }
            }
            // owl:equivalentClass 视为双向子类关系
            for (Map.Entry<String, Set<String>> e : TtlIriCorrector.parseTtlEquivalentClass(ttl).entrySet()) {
                String child = e.getKey().toLowerCase(Locale.ROOT);
                Set<String> parents = superClassByLower.computeIfAbsent(child, k -> new java.util.LinkedHashSet<>());
                for (String p : e.getValue()) {
                    if (p != null && !p.isBlank()) parents.add(p.toLowerCase(Locale.ROOT));
                }
            }
        }

        // ObjectType 补充：类 IRI/label、parentIri、propertiesJson 的「类→数据属性」归属（TTL 无 domain 时兜底）
        Map<String, Set<String>> objectTypePropOwners = new java.util.LinkedHashMap<>();
        try {
            for (ObjectType ot : ontologyService.listObjectTypes(ontologyId)) {
                String clsLocal = normalizeLocalName(ot.getIri());
                if (clsLocal.isEmpty()) clsLocal = normalizeLocalName(ot.getLabel());
                if (clsLocal.isEmpty()) continue;
                Map<String, String> info = classInfoByLower.computeIfAbsent(
                        clsLocal.toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashMap<>());
                if (info.getOrDefault("iri", "").isBlank() && ot.getIri() != null) info.put("iri", ot.getIri());
                if (info.getOrDefault("label", "").isBlank() && ot.getLabel() != null) info.put("label", ot.getLabel());

                String parentLocal = normalizeLocalName(ot.getParentIri());
                if (!parentLocal.isEmpty()) {
                    superClassByLower.computeIfAbsent(clsLocal.toLowerCase(Locale.ROOT),
                            k -> new java.util.LinkedHashSet<>()).add(parentLocal.toLowerCase(Locale.ROOT));
                }
                if (ot.getPropertiesJson() == null || ot.getPropertiesJson().isBlank()) continue;
                try {
                    List<Map<String, Object>> dataProps = objectMapper.readValue(
                            ot.getPropertiesJson(), new TypeReference<>() {});
                    for (Map<String, Object> dp : dataProps) {
                        String propLocal = normalizeLocalName(str(dp.get("iri")));
                        if (!propLocal.isEmpty()) {
                            objectTypePropOwners.computeIfAbsent(propLocal.toLowerCase(Locale.ROOT),
                                    k -> new java.util.LinkedHashSet<>()).add(clsLocal);
                        }
                    }
                } catch (Exception e) {
                    log.warn("读取类 {} 的 propertiesJson 失败: {}", clsLocal, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("读取本体对象类型失败，跳过类归属兜底: {}", e.getMessage());
        }

        Set<String> swrlBodyProps = new java.util.LinkedHashSet<>();
        Map<String, Set<String>> swrlDerivedByClass = hasTtl
                ? loadSwrlDerivedByClass(ontologyId, ttl, props.keySet(), classInfoByLower, swrlBodyProps)
                : Map.of();
        if (!swrlBodyProps.isEmpty()) {
            log.info("[SWRL] 规则 body 依赖 {} 个数据属性（仅用于类归属修正保护，不再据此剔除映射）: {}",
                    swrlBodyProps.size(), swrlBodyProps);
        }
        return new OntologyProps(
                props.keySet(),
                hasTtl ? TtlIriCorrector.parseTtlObjectProperties(ttl).keySet() : empty,
                dataTypes,
                swrlDerivedByClass,
                dataPropDomains,
                classInfoByLower,
                superClassByLower,
                objectTypePropOwners,
                swrlBodyProps);
    }

    /**
     * 解析由 SWRL 规则 head 推导的数据属性，**按归属类分组**（类短名小写 → 属性短名集合）。
     * TTL 结构化规则为主、{@code tm_business_rule} 表面表达式兜底；与本体已声明数据属性取交集。
     * 空串键表示无法确定归属类。
     */
    private Map<String, Set<String>> loadSwrlDerivedByClass(String ontologyId, String ttl,
                                                           Set<String> declaredDataProps,
                                                           Map<String, Map<String, String>> classInfoByLower,
                                                           Set<String> bodyPropsOut) {
        if (declaredDataProps == null || declaredDataProps.isEmpty()) return Map.of();
        // 规则 body 依赖的源属性：Step2 的类归属修正/推导属性剔除必须保护它们，否则
        // 真实列被移走/删掉后，规则 body 读不到 → 整条推理链 0 命中。
        if (bodyPropsOut != null) {
            for (String p : SwrlDerivedProperties.fromTtlBodyProps(ttl)) {
                if (p != null && !p.isBlank()) bodyPropsOut.add(p.toLowerCase(Locale.ROOT));
            }
        }
        Map<String, Set<String>> derived = new java.util.LinkedHashMap<>(
                SwrlDerivedProperties.fromTtlByClass(ttl));
        if (ruleService != null && ontologyId != null && !ontologyId.isBlank()) {
            try {
                List<String> expressions = new ArrayList<>();
                for (BusinessRule r : ruleService.findByOntologyId(ontologyId)) {
                    if (r.getType() == BusinessRule.RuleType.SWRL
                            && r.getSwrlRule() != null && !r.getSwrlRule().isBlank()) {
                        expressions.add(r.getSwrlRule());
                    }
                }
                if (bodyPropsOut != null) {
                    for (String p : SwrlDerivedProperties.fromRuleExpressionsBodyProps(expressions)) {
                        if (p != null && !p.isBlank()) bodyPropsOut.add(p.toLowerCase(Locale.ROOT));
                    }
                }
                List<String> ambiguousRules = SwrlDerivedProperties.findAmbiguousMultiArrowRules(expressions);
                if (!ambiguousRules.isEmpty()) {
                    log.warn("[SWRL] {} 条规则含多个箭头（多规则/链式），无法区分 body/head，已跳过推导属性识别；"
                                    + "请在规则管理中拆分为单条规则。示例: {}",
                            ambiguousRules.size(), ambiguousRules.subList(0, Math.min(3, ambiguousRules.size())));
                }
                // 类原子可能用「类短名」也可能用「中文 label」书写：两种都作为已知类传给解析器，
                // 否则识别不到类原子，head 属性会全部落到空串「全局桶」，进而被跨类全局剔除。
                Set<String> knownClassAliases = new java.util.LinkedHashSet<>();
                Map<String, String> aliasToCanonical = new java.util.LinkedHashMap<>();
                if (classInfoByLower != null) {
                    for (Map.Entry<String, Map<String, String>> ce : classInfoByLower.entrySet()) {
                        String canonical = ce.getKey();
                        knownClassAliases.add(canonical);
                        aliasToCanonical.putIfAbsent(canonical, canonical);
                        String label = ce.getValue() == null ? "" : ce.getValue().getOrDefault("label", "");
                        if (label != null && !label.isBlank()) {
                            String alias = label.toLowerCase(Locale.ROOT);
                            knownClassAliases.add(alias);
                            aliasToCanonical.putIfAbsent(alias, canonical);
                        }
                    }
                }
                for (Map.Entry<String, Set<String>> e
                        : SwrlDerivedProperties.fromRuleExpressionsByClass(expressions, knownClassAliases).entrySet()) {
                    String key = e.getKey();
                    String canonical = key.isEmpty() ? "" : aliasToCanonical.getOrDefault(key, key);
                    derived.computeIfAbsent(canonical, k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
                }
            } catch (Exception e) {
                log.warn("[SWRL] 读取业务规则失败，仅按 TTL 过滤推导属性: {}", e.getMessage());
            }
        }
        // 只保留本体已声明的数据属性（排除 head 里的类名/对象属性/builtin）
        java.util.Iterator<Map.Entry<String, Set<String>>> it = derived.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Set<String>> e = it.next();
            e.getValue().retainAll(declaredDataProps);
            if (e.getValue().isEmpty()) it.remove();
        }
        if (!derived.isEmpty()) {
            java.util.Set<String> flattened = new java.util.LinkedHashSet<>();
            derived.values().forEach(flattened::addAll);
            log.info("[SWRL] 识别到 {} 个由规则 head 推导的数据属性（仅用于诊断，不再据此剔除映射）: {}", flattened.size(), derived);
        }
        return derived;
    }

    /**
     * 全局桶（规则未写 head 归属类）里的推导属性是否可归到当前映射类：
     * 仅当属性只有一个声明归属类，且当前类就是它/它的子类时返回 true；多归属或无法判断时保留映射。
     */
    private boolean acceptUnscopedDerivedForClass(OntologyProps props, String propLocal,
                                                  String classKey, String className) {
        if (props == null || propLocal == null || propLocal.isEmpty()) return false;
        String propKey = propLocal.toLowerCase(Locale.ROOT);
        Set<String> owners = props.dataPropDomains.get(propKey);
        // TTL 多 domain 时归属模糊，用 ObjectType.propertiesJson 的「类→属性」关系收敛到唯一类
        if (owners == null || owners.isEmpty() || owners.size() > 1) {
            Set<String> dbOwners = props.objectTypePropOwners.get(propKey);
            if (dbOwners != null && !dbOwners.isEmpty()) owners = dbOwners;
        }
        if (owners == null || owners.size() != 1) return false;
        String owner = owners.iterator().next();
        if (owner == null || owner.isBlank()) return false;
        if (owner.equalsIgnoreCase(classKey) || owner.equalsIgnoreCase(className)) return true;
        if (isSubClassOf(props.superClassByLower, classKey, owner)
                || isSubClassOf(props.superClassByLower, className, owner)) return true;
        Map<String, String> info = props.classInfoByLower.get(owner.toLowerCase(Locale.ROOT));
        return info != null && className != null && !className.isBlank()
                && className.equalsIgnoreCase(info.getOrDefault("label", ""));
    }

    /** 映射记录 → 类短名（小写）。优先 classIri；否则按 classInfoByLower 的 label 反查；再否则用 className。 */
    private String resolveSwrlClassKey(OntologyProps props, String classIri, String className) {
        if (classIri != null && !classIri.isEmpty()) {
            String k = normalizeLocalName(classIri).toLowerCase(Locale.ROOT);
            if (!k.isEmpty()) return k;
        }
        if (className != null && !className.isEmpty() && props != null) {
            for (Map.Entry<String, Map<String, String>> e : props.classInfoByLower.entrySet()) {
                if (className.equals(e.getValue().getOrDefault("label", ""))) return e.getKey();
            }
            return normalizeLocalName(className).toLowerCase(Locale.ROOT);
        }
        return "";
    }

    /**
     * 映射覆盖诊断：本体声明、但本次映射一条都没有的数据属性。
     * 用于发现 LLM 漏输出或映射生成遗漏的属性（历史上 dataTime/compMultiplier 整批消失就是这么被发现的）。
     * 不再按 SWRL 推导属性豁免——同一属性在其它类上往往仍是真实源列。只记录日志，不修改映射。
     */
    private void logUnmappedDeclaredDataProps(List<Map<String, Object>> dpList, OntologyProps props) {
        if (props == null || props.dataProps == null || props.dataProps.isEmpty() || dpList == null) return;
        Set<String> mapped = new java.util.HashSet<>();
        for (Map<String, Object> dp : dpList) {
            String p = normalizeLocalName(getStr(dp, "propertyIri"));
            if (!p.isEmpty()) mapped.add(p);
        }
        java.util.LinkedHashSet<String> missing = new java.util.LinkedHashSet<>();
        for (String p : props.dataProps) {
            if (!mapped.contains(p)) missing.add(p);
        }
        if (missing.isEmpty()) return;
        java.util.List<String> shown = new java.util.ArrayList<>(missing);
        if (shown.size() > 40) shown = shown.subList(0, 40);
        log.warn("[Step2 映射覆盖] 本体声明但映射中缺失的数据属性 {} 个（展示前 {} 个）: {}",
                missing.size(), shown.size(), shown);
    }

    /** 规则 body 映射覆盖校验结果：Step3 前置校验日志与导入/生成时即时校验共用。 */
    private static final class RuleBodyCoverage {
        boolean checked;
        int pairs;
        int iriCount;
        Map<String, Map<String, String>> classInfoByLower = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> sourceMissingByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> chainMissingByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> brokenColumnByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> iriMismatchByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> inferredByClass = new java.util.LinkedHashMap<>();
    }

    /**
     * 计算 SWRL 规则 body 依赖的 (类, 数据属性) 与映射的覆盖关系。只读，不改映射；
     * Step3 前置校验日志与导入/生成时的即时校验共用这一套判定，避免两处口径漂移。
     */
    private RuleBodyCoverage computeRuleBodyCoverage(String ttlContent,
                                                     List<Map<String, Object>> dpMappings,
                                                     Map<String, String> classTableMap,
                                                     Map<String, Set<String>> columnsByTable) {
        RuleBodyCoverage result = new RuleBodyCoverage();
        if (ttlContent == null || ttlContent.isBlank()) return result;
        Map<String, Set<String>> bodyByClass;
        Set<String> unscopedBodyProps = new java.util.LinkedHashSet<>();
        Map<String, Set<String>> headByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> derivedByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> superClassByLower = new java.util.LinkedHashMap<>();
        Map<String, Map<String, String>> ttlClasses;
        Map<String, String> declaredIriByLocal = new java.util.LinkedHashMap<>();
        Set<String> declaredDataProps = new java.util.LinkedHashSet<>();
        Map<String, Set<String>> domainByPropLower = new java.util.LinkedHashMap<>();
        try {
            bodyByClass = SwrlDerivedProperties.fromTtlBodyPropsByClass(ttlContent, headByClass, unscopedBodyProps);
            if (bodyByClass.isEmpty() && unscopedBodyProps.isEmpty()) return result;
            // 推导属性统一小写（helper 按精确名匹配），并带上子类关系：父类上的推导结果子类同样适用
            for (Map.Entry<String, Set<String>> e : SwrlDerivedProperties.fromTtlByClass(ttlContent).entrySet()) {
                Set<String> lowerProps = derivedByClass.computeIfAbsent(
                        e.getKey().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
                for (String p : e.getValue()) {
                    if (p != null && !p.isBlank()) lowerProps.add(p.toLowerCase(Locale.ROOT));
                }
            }
            for (Map<String, Set<String>> edges : List.of(
                    TtlIriCorrector.parseTtlSubClassOf(ttlContent),
                    TtlIriCorrector.parseTtlEquivalentClass(ttlContent))) {
                for (Map.Entry<String, Set<String>> se : edges.entrySet()) {
                    Set<String> parents = superClassByLower.computeIfAbsent(
                            se.getKey().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
                    for (String p : se.getValue()) {
                        if (p != null && !p.isBlank()) parents.add(p.toLowerCase(Locale.ROOT));
                    }
                }
            }
            ttlClasses = TtlIriCorrector.parseTtlClasses(ttlContent);
            for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlProperties(ttlContent).entrySet()) {
                String local = e.getKey().trim().toLowerCase(Locale.ROOT);
                if (local.isEmpty()) continue;
                declaredDataProps.add(local);
                String iri = e.getValue() == null ? "" : cleanIri(e.getValue().getOrDefault("iri", ""));
                if (!iri.isBlank()) declaredIriByLocal.putIfAbsent(local, iri);
            }
            // 无类归属的 body 原子按属性唯一 rdfs:domain 兜底推断（多 domain 归属模糊时跳过）
            if (!unscopedBodyProps.isEmpty()) {
                for (Map.Entry<String, Set<String>> e
                        : TtlIriCorrector.parseTtlDataPropertyDomains(ttlContent).entrySet()) {
                    Set<String> doms = domainByPropLower.computeIfAbsent(
                            e.getKey().trim().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
                    if (e.getValue() == null) continue;
                    for (String d : e.getValue()) {
                        if (d != null && !d.isBlank()) doms.add(d);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Step3 前置校验] 解析规则/本体失败，跳过映射覆盖校验: {}", e.getMessage());
            return result;
        }
        if (declaredDataProps.isEmpty()) return result;

        // 类别名 → 类短名（小写）：类短名自身 + 中文 label 都指向同一类
        Map<String, String> aliasToClass = new java.util.LinkedHashMap<>();
        Map<String, Map<String, String>> classInfoByLower = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : ttlClasses.entrySet()) {
            String key = e.getKey().toLowerCase(Locale.ROOT);
            aliasToClass.putIfAbsent(key, key);
            if (e.getValue() != null) classInfoByLower.putIfAbsent(key, e.getValue());
            String label = e.getValue() == null ? "" : e.getValue().getOrDefault("label", "");
            if (label != null && !label.isBlank()) {
                aliasToClass.putIfAbsent(label.toLowerCase(Locale.ROOT), key);
            }
        }

        // 映射覆盖索引：
        //  covered               —— (类, 属性) 有映射且列在表中真实存在
        //  brokenColumnByPair    —— 有映射但该列在目标表里不存在（RML 会静默跳过 → 仍 0 命中）
        //  mappedIrisByPair      —— 该 (类, 属性) 实际会写出的谓词 IRI，用于发现与本体声明不一致
        Set<String> covered = new java.util.HashSet<>();
        Map<String, String> brokenColumnByPair = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> mappedIrisByPair = new java.util.LinkedHashMap<>();
        if (dpMappings != null) {
            for (Map<String, Object> dp : dpMappings) {
                String propIri = cleanIri(str(dp.get("propertyIri"))).trim();
                String prop = normalizeLocalName(propIri).toLowerCase(Locale.ROOT);
                if (prop.isEmpty()) continue;
                String clsKey = resolveRuleCheckClassKey(dp, aliasToClass);
                if (clsKey.isEmpty()) continue;
                String pair = clsKey + "\u0000" + prop;
                if (isAbsoluteIri(propIri)) {
                    mappedIrisByPair.computeIfAbsent(pair, k -> new java.util.LinkedHashSet<>()).add(propIri);
                }
                String tbl = str(dp.get("tableName")).trim();
                if (tbl.isEmpty() && classTableMap != null) {
                    tbl = str(classTableMap.getOrDefault(str(dp.get("className")), "")).trim();
                }
                String column = str(dp.get("column")).trim();
                Set<String> cols = (tbl.isEmpty() || columnsByTable == null) ? null
                        : resolveTableColumns(columnsByTable, tbl);
                if (tbl.isEmpty() || cols == null || cols.isEmpty()) {
                    covered.add(pair); // 无法校验列（表/列元数据未知）时 fail-open，避免误报
                } else if (column.isEmpty()) {
                    // 有映射行但没填列：RML/直接执行器会跳过，等同缺失（导出补齐的占位行属此类）
                    brokenColumnByPair.putIfAbsent(pair, tbl + ".(空列)");
                } else if (cols.contains(column.toLowerCase(Locale.ROOT))) {
                    covered.add(pair);
                } else {
                    brokenColumnByPair.putIfAbsent(pair, tbl + "." + column);
                }
            }
        }

        // head 推导属性也统一小写，用于区分「源列缺失」与「推导链上游未命中」
        Map<String, Set<String>> headByClassLower = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : headByClass.entrySet()) {
            Set<String> lowerProps = headByClassLower.computeIfAbsent(
                    e.getKey().toLowerCase(Locale.ROOT), k -> new java.util.LinkedHashSet<>());
            for (String p : e.getValue()) {
                if (p != null && !p.isBlank()) lowerProps.add(p.toLowerCase(Locale.ROOT));
            }
        }

        Map<String, Set<String>> sourceMissingByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> chainMissingByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> brokenColumnByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> iriMismatchByClass = new java.util.LinkedHashMap<>();
        Map<String, Set<String>> inferredByClass = new java.util.LinkedHashMap<>();
        Set<String> reportedPairs = new java.util.HashSet<>();
        int pairs = 0;

        for (Map.Entry<String, Set<String>> e : bodyByClass.entrySet()) {
            String clsKey = e.getKey();
            Set<String> headOnClass = headByClassLower.getOrDefault(clsKey, Set.of());
            for (String rawProp : e.getValue()) {
                String prop = rawProp.toLowerCase(Locale.ROOT);
                if (!declaredDataProps.contains(prop)) continue;   // 只校验本体已声明的数据属性
                // 该类（或其父类）上属 head 纯推导（同处 body 不读它），映射本就不该有，跳过
                if (SwrlDerivedProperties.isDerivedForClassOrAncestor(
                        derivedByClass, superClassByLower, clsKey, prop)) continue;
                String pair = clsKey + "\u0000" + prop;
                if (covered.contains(pair)) {
                    // 映射存在且列有效：再核对谓词 IRI 是否与本体声明一致（不一致推理仍读不到）
                    String declaredIri = declaredIriByLocal.get(prop);
                    Set<String> mapped = mappedIrisByPair.get(pair);
                    if (declaredIri != null && isAbsoluteIri(declaredIri)
                            && mapped != null && !mapped.isEmpty() && !mapped.contains(declaredIri)) {
                        iriMismatchByClass.computeIfAbsent(clsKey, k -> new java.util.LinkedHashSet<>())
                                .add(rawProp + "(映射 " + mapped.iterator().next() + " ≠ 本体 " + declaredIri + ")");
                    }
                    continue;
                }
                String badCol = brokenColumnByPair.get(pair);
                if (badCol != null) {
                    brokenColumnByClass.computeIfAbsent(clsKey, k -> new java.util.LinkedHashSet<>())
                            .add(rawProp + "@" + badCol);
                    reportedPairs.add(pair);
                    pairs++;
                    continue;
                }
                // 同一类上 head 也产出该属性（累积/复制）：属推导链，上游不命中才会 0
                boolean chain = headOnClass.contains(prop);
                (chain ? chainMissingByClass : sourceMissingByClass)
                        .computeIfAbsent(clsKey, k -> new java.util.LinkedHashSet<>()).add(rawProp);
                reportedPairs.add(pair);
                pairs++;
            }
        }

        // body 原子没写 ClassAtom：仅当属性只有一个 rdfs:domain 时按该 domain 推断，
        // 多 domain / 推断类未在 TTL 中时无法定位，交给推理侧诊断。
        for (String rawProp : unscopedBodyProps) {
            String prop = rawProp.trim().toLowerCase(Locale.ROOT);
            if (prop.isEmpty() || !declaredDataProps.contains(prop)) continue;
            Set<String> domains = domainByPropLower.get(prop);
            if (domains == null || domains.size() != 1) continue;
            String domainKey = aliasToClass.get(domains.iterator().next().trim().toLowerCase(Locale.ROOT));
            if (domainKey == null) continue;
            if (SwrlDerivedProperties.isDerivedForClassOrAncestor(
                    derivedByClass, superClassByLower, domainKey, prop)) continue;
            String pair = domainKey + "\u0000" + prop;
            if (covered.contains(pair) || reportedPairs.contains(pair)) continue;
            String badCol = brokenColumnByPair.get(pair);
            if (badCol != null) {
                brokenColumnByClass.computeIfAbsent(domainKey, k -> new java.util.LinkedHashSet<>())
                        .add(rawProp + "@" + badCol);
            } else {
                inferredByClass.computeIfAbsent(domainKey, k -> new java.util.LinkedHashSet<>()).add(rawProp);
            }
            reportedPairs.add(pair);
            pairs++;
        }

        result.checked = true;
        result.pairs = pairs;
        result.iriCount = iriMismatchCount(iriMismatchByClass);
        result.classInfoByLower = classInfoByLower;
        result.sourceMissingByClass = sourceMissingByClass;
        result.chainMissingByClass = chainMissingByClass;
        result.brokenColumnByClass = brokenColumnByClass;
        result.iriMismatchByClass = iriMismatchByClass;
        result.inferredByClass = inferredByClass;
        return result;
    }

    /**
     * Step3 生成前置校验（日志版）：把规则 body 依赖的 (类, 数据属性) 与 Step2 映射做覆盖比对，
     * 缺失即该规则 body 合取断链、推理时必然 0 命中。只告警、不改映射（避免凭空造数据）。
     */
    private int warnMissingRuleBodyMappings(String jobId, String ttlContent,
                                            List<Map<String, Object>> dpMappings,
                                            Map<String, String> classTableMap,
                                            Map<String, List<String>> tableColumnsMap) {
        RuleBodyCoverage c = computeRuleBodyCoverage(ttlContent, dpMappings, classTableMap,
                lowerCaseColumnIndex(tableColumnsMap));
        if (!c.checked) return 0;
        if (c.pairs == 0 && c.iriMismatchByClass.isEmpty()) {
            appendStep5Log(jobId, "info", "[SWRL 前置校验] 规则 body 依赖的数据属性均已映射");
            return 0;
        }
        int pairs = c.pairs;
        int iriCount = c.iriCount;
        String issueSummary;
        if (pairs > 0 && iriCount > 0) {
            issueSummary = pairs + " 个规则 body 依赖的 (类, 数据属性) 未直接映射、" + iriCount + " 个谓词 IRI 不一致";
        } else if (pairs > 0) {
            issueSummary = pairs + " 个规则 body 依赖的 (类, 数据属性) 未直接映射";
        } else {
            issueSummary = iriCount + " 个谓词 IRI 与本体声明不一致";
        }
        appendStep5Log(jobId, "warn", "[SWRL 前置校验] 检测到 " + issueSummary + "，读取它们的规则会 0 命中：");
        Set<String> displayedClasses = new java.util.LinkedHashSet<>();
        appendRuleCheckLines(jobId, c.classInfoByLower, c.sourceMissingByClass, "源列缺失", displayedClasses);
        appendRuleCheckLines(jobId, c.classInfoByLower, c.brokenColumnByClass,
                "映射列在目标表不存在（RML 会跳过）", displayedClasses);
        appendRuleCheckLines(jobId, c.classInfoByLower, c.chainMissingByClass,
                "推导链：依赖上游规则产出", displayedClasses);
        appendRuleCheckLines(jobId, c.classInfoByLower, c.inferredByClass,
                "body 未声明类，按属性唯一 domain 推断", displayedClasses);
        appendRuleCheckLines(jobId, c.classInfoByLower, c.iriMismatchByClass,
                "映射谓词 IRI 与本体声明不一致", displayedClasses);
        Set<String> allClasses = new java.util.LinkedHashSet<>();
        for (Map<String, Set<String>> m : List.of(c.sourceMissingByClass, c.brokenColumnByClass,
                c.chainMissingByClass, c.inferredByClass, c.iriMismatchByClass)) {
            allClasses.addAll(m.keySet());
        }
        int notShown = allClasses.size() - displayedClasses.size();
        if (notShown > 0) {
            appendStep5Log(jobId, "warn", "  ... 其余 " + notShown + " 个类未展开");
        }
        appendStep5Log(jobId, "warn", "[SWRL 前置校验] 处理建议："
                + "「源列缺失」「映射列不存在」回 Step2 重新生成/修正数据属性映射后重跑本任务"
                + "（当前版本会保护规则 body 依赖属性不被推导属性剔除）；"
                + "「推导链」不要手填映射，先修上游生成规则；"
                + "「body 未声明类」按属性唯一 domain 推断，建议在规则里补 ClassAtom 确认；"
                + "「IRI 不一致」检查映射/本体谓词命名空间。");
        log.warn("[Step3 前置校验] 规则 body 依赖但未直接映射 {} 个 / IRI 不一致 {} 个"
                        + "（源列 {} 类 / 列不存在 {} 类 / 推导链 {} 类 / domain 推断 {} 类，明细见 Step5 日志）",
                pairs, iriCount,
                c.sourceMissingByClass.size(), c.brokenColumnByClass.size(),
                c.chainMissingByClass.size(), c.inferredByClass.size());
        return pairs;
    }

    /** 把 Step3 的「表 → 列名 List」索引转换为覆盖校验用的小写归一 Set 索引。 */
    private Map<String, Set<String>> lowerCaseColumnIndex(Map<String, List<String>> tableColumnsMap) {
        if (tableColumnsMap == null) return null;
        Map<String, Set<String>> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : tableColumnsMap.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank()) continue;
            Set<String> cols = new java.util.LinkedHashSet<>();
            if (e.getValue() != null) {
                for (String col : e.getValue()) {
                    if (col != null && !col.isBlank()) cols.add(col.toLowerCase(Locale.ROOT));
                }
            }
            String key = e.getKey().toLowerCase(Locale.ROOT);
            out.put(key, cols);
            String bare = bareTableName(key);
            if (!bare.isEmpty()) out.putIfAbsent(bare.toLowerCase(Locale.ROOT), cols);
        }
        return out;
    }

    /**
     * 导入/生成时即时校验：把「规则 body 依赖但映射未覆盖」的 (类, 数据属性) 结构化返回，
     * 供 API/前端直接展示——导入完成后即可发现「相关规则必然 0 命中」，不必等 Step3 才暴露。
     */
    private Map<String, Object> checkRuleBodyMappingCoverage(String ttlContent,
                                                             List<Map<String, Object>> dpMappings,
                                                             Map<String, Set<String>> columnsByTable) {
        RuleBodyCoverage c = computeRuleBodyCoverage(ttlContent, dpMappings, null, columnsByTable);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("checked", c.checked);
        out.put("missingCount", c.pairs);
        out.put("iriMismatchCount", c.iriCount);
        Map<String, Map<String, String>> byClass = new java.util.LinkedHashMap<>();
        mergeCoverageReasons(byClass, c.sourceMissingByClass, "映射中无该(类,数据属性)");
        mergeCoverageReasons(byClass, c.brokenColumnByClass, "映射列在目标表不存在");
        mergeCoverageReasons(byClass, c.chainMissingByClass, "依赖上游规则推导产出");
        mergeCoverageReasons(byClass, c.inferredByClass, "body未声明类，按唯一domain推断缺失");
        mergeCoverageReasons(byClass, c.iriMismatchByClass, "映射谓词IRI与本体声明不一致");
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Map.Entry<String, Map<String, String>> e : byClass.entrySet()) {
            if (items.size() >= 30) break;
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("classKey", e.getKey());
            item.put("className", classDisplayName(c.classInfoByLower, e.getKey()));
            item.put("missing", e.getValue());
            items.add(item);
        }
        out.put("missingClassCount", byClass.size());
        out.put("items", items);
        out.put("hint", c.checked
                ? (c.pairs == 0 ? "SWRL 规则 body 依赖的数据属性均已覆盖"
                : "缺失的规则 body 属性会让对应规则在实例图上 0 命中，请在 Step2 补齐映射后重跑")
                : "本体 TTL 中未解析到 SWRL 规则，跳过校验");
        return out;
    }

    /** 把各类缺失属性合并进「类 → 属性 → 原因」，先到先得（与 Step3 日志的原因优先级一致）。 */
    private void mergeCoverageReasons(Map<String, Map<String, String>> byClass,
                                      Map<String, Set<String>> source, String reason) {
        if (source == null) return;
        for (Map.Entry<String, Set<String>> e : source.entrySet()) {
            Map<String, String> props = byClass.computeIfAbsent(
                    e.getKey(), k -> new java.util.LinkedHashMap<>());
            for (String p : e.getValue()) props.putIfAbsent(p, reason);
        }
    }

    /**
     * 导出 Excel 前补齐 SWRL 规则 body 依赖的数据属性行。
     * 规则 body 读取、但当前映射里没有的 (类, 属性) 追加为占位行：表名取该类已有映射的主表，
     * 列名/类型/注释沿用同名属性在其它类上的映射；找不到时留空并标注需手填。
     * 这样「导出 → 外部补齐/编辑 → 导入」链路不会再静默丢掉规则依赖属性。
     */
    private void appendMissingRuleBodyRows(List<Map<String, Object>> rows, InstantiationTask task) {
        if (rows == null || task == null || task.getOntologyId() == null || task.getOntologyId().isBlank()) return;
        try {
            String ttl = getTtlContentWithFallback(task.getOntologyId());
            if (ttl == null || ttl.isBlank()) return;
            RuleBodyCoverage coverage = computeRuleBodyCoverage(ttl, rows, null, null);
            if (!coverage.checked) return;
            Map<String, Set<String>> missing = new java.util.LinkedHashMap<>();
            mergeMissingPairs(missing, coverage.sourceMissingByClass);
            mergeMissingPairs(missing, coverage.inferredByClass);
            if (missing.isEmpty()) return;

            Map<String, Map<String, String>> classInfoLower = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlClasses(ttl).entrySet()) {
                classInfoLower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
            Map<String, String> aliasToClass = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> e : classInfoLower.entrySet()) {
                aliasToClass.put(e.getKey(), e.getKey());
                String label = e.getValue() == null ? "" : e.getValue().getOrDefault("label", "");
                if (label != null && !label.isBlank()) {
                    aliasToClass.putIfAbsent(label.toLowerCase(Locale.ROOT), e.getKey());
                }
            }
            Map<String, String> declaredIri = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlProperties(ttl).entrySet()) {
                String local = e.getKey() == null ? "" : e.getKey().trim().toLowerCase(Locale.ROOT);
                String iri = e.getValue() == null ? "" : cleanIri(e.getValue().getOrDefault("iri", ""));
                if (!local.isEmpty() && !iri.isBlank()) declaredIri.putIfAbsent(local, iri);
            }

            Map<String, Map<String, Object>> rowByProp = new java.util.LinkedHashMap<>();
            Map<String, String> classTable = new java.util.LinkedHashMap<>();
            Set<String> existingPairs = new java.util.HashSet<>();
            for (Map<String, Object> row : rows) {
                String propLocal = normalizeLocalName(str(row.get("propertyIri"))).trim().toLowerCase(Locale.ROOT);
                String clsKey = resolveRuleCheckClassKey(row, aliasToClass);
                if (clsKey.isEmpty() || propLocal.isEmpty()) continue;
                existingPairs.add(clsKey + "\u0000" + propLocal);
                if (!str(row.get("tableName")).isBlank()) {
                    classTable.putIfAbsent(clsKey, str(row.get("tableName")).trim());
                }
                if (!str(row.get("column")).isBlank()) rowByProp.putIfAbsent(propLocal, row);
            }

            int added = 0;
            for (Map.Entry<String, Set<String>> e : missing.entrySet()) {
                String clsKey = e.getKey();
                String table = classTable.get(clsKey);
                if (table == null || table.isBlank()) continue; // 无确定主表时占位行导入也会被剔除，不补
                Map<String, String> info = classInfoLower.get(clsKey);
                String className = info == null ? "" : info.getOrDefault("label", "");
                if (className.isBlank()) className = clsKey;
                String classIri = info == null ? "" : info.getOrDefault("iri", "");
                for (String rawProp : e.getValue()) {
                    String propKey = rawProp == null ? "" : rawProp.trim().toLowerCase(Locale.ROOT);
                    if (propKey.isEmpty()) continue;
                    if (!existingPairs.add(clsKey + "\u0000" + propKey)) continue;
                    Map<String, Object> src = rowByProp.get(propKey);
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("className", className);
                    row.put("classIri", classIri);
                    row.put("propertyIri", declaredIri.getOrDefault(propKey, ""));
                    row.put("propertyLabel", src == null ? "" : str(src.get("propertyLabel")));
                    row.put("tableName", table);
                    row.put("column", src == null ? "" : str(src.get("column")));
                    row.put("columnType", src == null ? "" : str(src.get("columnType")));
                    row.put("columnComment", src == null ? "" : str(src.get("columnComment")));
                    row.put("dataType", src == null ? "" : str(src.get("dataType")));
                    row.put("transformRule", "");
                    row.put("confidence", src == null || str(src.get("column")).isBlank() ? 0 : 5);
                    row.put("reason", src == null || str(src.get("column")).isBlank()
                            ? "SWRL规则依赖补齐：需手工填写匹配列"
                            : "SWRL规则依赖补齐：列沿用同名属性映射 " + str(src.get("column")) + "，请核对");
                    row.put("isMultiValued", false);
                    row.put("valueSeparator", "");
                    row.put("customSeparator", "");
                    row.put("collectionType", "");
                    rows.add(row);
                    added++;
                }
            }
            if (added > 0) log.info("[导出映射] 补齐 {} 条 SWRL 规则 body 依赖的数据属性占位行", added);
        } catch (Exception e) {
            log.warn("[导出映射] 补齐 SWRL 规则依赖失败: {}", e.getMessage());
        }
    }

    private void mergeMissingPairs(Map<String, Set<String>> target, Map<String, Set<String>> src) {
        if (src == null) return;
        for (Map.Entry<String, Set<String>> e : src.entrySet()) {
            target.computeIfAbsent(e.getKey(), k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
        }
    }

    /**
     * 自动补齐 SWRL 规则 body 依赖但映射缺失/空列的 (类, 数据属性)。
     * 在类的主表里按「列名归一 → 同名属性已有列 → 严格语义匹配」解析出真实列后追加/回填映射；
     * 解析不到真实列的不补，仍由覆盖校验点名，避免凭空造映射。
     *
     * @return 补齐（新增或回填列）的行数
     */
    private int autoFillMissingRuleBodyMappings(String ttlContent,
                                                List<Map<String, Object>> rows,
                                                Map<String, Object> dsInfo) {
        try {
            return doAutoFillMissingRuleBodyMappings(ttlContent, rows, dsInfo);
        } catch (Exception e) {
            log.warn("[Step2 自动补齐] 自动补齐失败，跳过: {}", e.getMessage());
            return 0;
        }
    }

    private int doAutoFillMissingRuleBodyMappings(String ttlContent,
                                                  List<Map<String, Object>> rows,
                                                  Map<String, Object> dsInfo) {
        if (ttlContent == null || ttlContent.isBlank() || rows == null || dsInfo == null) return 0;
        RuleBodyCoverage coverage;
        try {
            coverage = computeRuleBodyCoverage(ttlContent, rows, null, null);
        } catch (Exception e) {
            log.warn("[Step2 自动补齐] 规则覆盖计算失败，跳过: {}", e.getMessage());
            return 0;
        }
        if (!coverage.checked) return 0;
        Map<String, Set<String>> missing = new java.util.LinkedHashMap<>();
        mergeMissingPairs(missing, coverage.sourceMissingByClass);
        mergeMissingPairs(missing, coverage.inferredByClass);
        // 规则 body 依赖的全部属性（用于回填「有映射行但列为空」的导出占位行）
        Set<String> bodyProps = new java.util.LinkedHashSet<>();
        try {
            for (String p : SwrlDerivedProperties.fromTtlBodyProps(ttlContent)) {
                if (p != null && !p.isBlank()) bodyProps.add(p.trim().toLowerCase(Locale.ROOT));
            }
        } catch (Exception e) {
            log.warn("[Step2 自动补齐] 解析规则 body 属性失败: {}", e.getMessage());
        }
        if (missing.isEmpty() && bodyProps.isEmpty()) return 0;

        Map<String, Map<String, String>> classInfoLower = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlClasses(ttlContent).entrySet()) {
            classInfoLower.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        Map<String, String> aliasToClass = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : classInfoLower.entrySet()) {
            aliasToClass.put(e.getKey(), e.getKey());
            String label = e.getValue() == null ? "" : e.getValue().getOrDefault("label", "");
            if (label != null && !label.isBlank()) {
                aliasToClass.putIfAbsent(label.toLowerCase(Locale.ROOT), e.getKey());
            }
        }
        Map<String, Map<String, String>> propInfoLower = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : TtlIriCorrector.parseTtlProperties(ttlContent).entrySet()) {
            String local = e.getKey() == null ? "" : e.getKey().trim().toLowerCase(Locale.ROOT);
            if (!local.isEmpty() && e.getValue() != null) propInfoLower.putIfAbsent(local, e.getValue());
        }

        Map<String, List<Map<String, Object>>> tableCols = buildTableColumnListMap(dsInfo);
        Map<String, String> classTable = new java.util.LinkedHashMap<>();
        Map<String, String> propColumnHint = new java.util.LinkedHashMap<>();
        Set<String> existingPairs = new java.util.HashSet<>();
        for (Map<String, Object> row : rows) {
            String clsKey = resolveRuleCheckClassKey(row, aliasToClass);
            String propLocal = normalizeLocalName(str(row.get("propertyIri"))).trim().toLowerCase(Locale.ROOT);
            if (clsKey.isEmpty() || propLocal.isEmpty()) continue;
            existingPairs.add(clsKey + "\u0000" + propLocal);
            if (!str(row.get("tableName")).isBlank()) {
                classTable.putIfAbsent(clsKey, str(row.get("tableName")).trim());
            }
            if (!str(row.get("column")).isBlank()) {
                propColumnHint.putIfAbsent(propLocal, str(row.get("column")).trim());
            }
        }

        int filled = 0;
        // 1) 完全缺失的 (类, 属性)：解析出列后追加映射行
        for (Map.Entry<String, Set<String>> e : missing.entrySet()) {
            String clsKey = e.getKey();
            String table = classTable.get(clsKey);
            if (table == null || table.isBlank()) continue;
            Map<String, String> clsInfo = classInfoLower.get(clsKey);
            String className = clsInfo == null ? "" : clsInfo.getOrDefault("label", "");
            if (className.isBlank()) className = clsKey;
            String classIri = clsInfo == null ? "" : clsInfo.getOrDefault("iri", "");
            for (String rawProp : e.getValue()) {
                String propKey = rawProp == null ? "" : rawProp.trim().toLowerCase(Locale.ROOT);
                if (propKey.isEmpty()) continue;
                if (!existingPairs.add(clsKey + "\u0000" + propKey)) continue;
                Map<String, String> pInfo = propInfoLower.get(propKey);
                String propIri = pInfo == null ? "" : cleanIri(pInfo.getOrDefault("iri", ""));
                if (propIri.isBlank()) continue;
                String propLabel = pInfo == null ? "" : pInfo.getOrDefault("label", "");
                String column = resolveRuleBodyColumn(rawProp, propLabel, propIri, table, tableCols,
                        propColumnHint.get(propKey));
                if (column == null) continue;
                Map<String, Object> colMeta = findTableColumn(table, tableCols, column);
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("className", className);
                row.put("classIri", classIri);
                row.put("propertyIri", propIri);
                row.put("propertyLabel", propLabel);
                row.put("tableName", table);
                row.put("column", column);
                row.put("columnType", colMeta == null ? "" : str(colMeta.get("type")));
                row.put("columnComment", colMeta == null ? "" : str(colMeta.get("comment")));
                row.put("dataType", pInfo == null ? "" : pInfo.getOrDefault("dataType", ""));
                row.put("transformRule", "");
                row.put("confidence", 4);
                row.put("reason", "SWRL规则依赖自动补齐：" + table + "." + column);
                row.put("isMultiValued", false);
                row.put("valueSeparator", "");
                row.put("customSeparator", "");
                row.put("collectionType", "");
                rows.add(row);
                filled++;
                log.info("[Step2 自动补齐] 规则 body 属性 {}.{} → {}.{}", clsKey, propKey, table, column);
            }
        }

        // 2) 已有映射行但列为空（如导出补齐的占位行）：回填真实列
        for (Map<String, Object> row : rows) {
            if (!str(row.get("column")).isBlank()) continue;
            String propLocal = normalizeLocalName(str(row.get("propertyIri"))).trim().toLowerCase(Locale.ROOT);
            if (!bodyProps.contains(propLocal)) continue;
            String clsKey = resolveRuleCheckClassKey(row, aliasToClass);
            String table = str(row.get("tableName")).trim();
            if (table.isBlank()) table = classTable.getOrDefault(clsKey, "");
            if (table.isBlank()) continue;
            Map<String, String> pInfo = propInfoLower.get(propLocal);
            String propIri = pInfo == null ? str(row.get("propertyIri")) : cleanIri(pInfo.getOrDefault("iri", ""));
            String propLabel = pInfo == null ? str(row.get("propertyLabel")) : pInfo.getOrDefault("label", "");
            String column = resolveRuleBodyColumn(propLocal, propLabel, propIri, table, tableCols,
                    propColumnHint.get(propLocal));
            if (column == null) continue;
            Map<String, Object> colMeta = findTableColumn(table, tableCols, column);
            row.put("column", column);
            row.put("columnType", colMeta == null ? "" : str(colMeta.get("type")));
            if (str(row.get("columnComment")).isBlank()) {
                row.put("columnComment", colMeta == null ? "" : str(colMeta.get("comment")));
            }
            if (str(row.get("dataType")).isBlank() && pInfo != null) {
                row.put("dataType", pInfo.getOrDefault("dataType", ""));
            }
            row.put("confidence", 4);
            row.put("reason", "SWRL规则依赖自动补齐：" + table + "." + column);
            filled++;
            log.info("[Step2 自动补齐] 回填空列映射 {}.{} → {}.{}", clsKey, propLocal, table, column);
        }

        if (filled > 0) {
            log.info("[Step2 自动补齐] 共补齐 {} 条 SWRL 规则 body 依赖的数据属性映射", filled);
        }
        return filled;
    }

    /** dsInfo → 表索引（小写 key/bare/real 名）→ 列定义列表，供自动补齐按列名/注释匹配。 */
    private Map<String, List<Map<String, Object>>> buildTableColumnListMap(Map<String, Object> dsInfo) {
        Map<String, List<Map<String, Object>>> out = new java.util.LinkedHashMap<>();
        if (dsInfo == null) return out;
        Object tablesObj = dsInfo.get("tables");
        if (!(tablesObj instanceof List)) return out;
        for (Object t : (List<?>) tablesObj) {
            if (!(t instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> tm = (Map<String, Object>) t;
            String key = tableKey(tm);
            if (key.isEmpty()) continue;
            List<Map<String, Object>> cols = new java.util.ArrayList<>();
            Object colsObj = tm.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (!(co instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cm = (Map<String, Object>) co;
                    if (!str(cm.get("name")).isBlank()) cols.add(cm);
                }
            }
            if (cols.isEmpty()) continue;
            out.put(key.toLowerCase(Locale.ROOT), cols);
            String bare = bareTableName(key);
            if (!bare.isEmpty()) out.putIfAbsent(bare.toLowerCase(Locale.ROOT), cols);
            String real = str(tm.get("tableName")).isEmpty() ? str(tm.get("name")) : str(tm.get("tableName"));
            if (!real.isEmpty()) out.putIfAbsent(real.toLowerCase(Locale.ROOT), cols);
        }
        return out;
    }

    /**
     * 在目标表里为规则 body 属性解析真实列：列名归一化精确匹配 → 同名属性已有列 → 严格语义匹配。
     * 语义匹配只在「属性与列名互为子串」且分数足够时采纳，避免 areaName 误配 area_code 这类错配。
     */
    private String resolveRuleBodyColumn(String propLocal, String propLabel, String propIri,
                                         String table, Map<String, List<Map<String, Object>>> tableCols,
                                         String hintColumn) {
        List<Map<String, Object>> cols = lookupTableColumns(table, tableCols);
        if (cols == null || cols.isEmpty()) return null;
        String pn = normalizeColumnToken(propLocal);
        if (!pn.isEmpty()) {
            for (Map<String, Object> c : cols) {
                String name = str(c.get("name"));
                if (!name.isEmpty() && normalizeColumnToken(name).equals(pn)) return name;
            }
        }
        if (hintColumn != null && !hintColumn.isBlank()) {
            String hn = normalizeColumnToken(hintColumn);
            for (Map<String, Object> c : cols) {
                String name = str(c.get("name"));
                if (!name.isEmpty() && normalizeColumnToken(name).equals(hn)) return name;
            }
        }
        Map.Entry<String, Integer> best = findBestColumnMatch(propLabel, propIri, cols);
        if (best != null && best.getValue() != null && best.getValue() >= 6) {
            String cn = normalizeColumnToken(best.getKey());
            if (!pn.isEmpty() && !cn.isEmpty() && (cn.contains(pn) || pn.contains(cn))) {
                return best.getKey();
            }
        }
        return null;
    }

    private List<Map<String, Object>> lookupTableColumns(String table,
                                                         Map<String, List<Map<String, Object>>> tableCols) {
        if (table == null || table.isBlank() || tableCols == null) return null;
        List<Map<String, Object>> cols = tableCols.get(table.toLowerCase(Locale.ROOT));
        if (cols != null) return cols;
        String bare = bareTableName(table);
        return bare.isEmpty() ? null : tableCols.get(bare.toLowerCase(Locale.ROOT));
    }

    private Map<String, Object> findTableColumn(String table,
                                                Map<String, List<Map<String, Object>>> tableCols,
                                                String column) {
        List<Map<String, Object>> cols = lookupTableColumns(table, tableCols);
        if (cols == null) return null;
        for (Map<String, Object> c : cols) {
            if (column.equalsIgnoreCase(str(c.get("name")))) return c;
        }
        return null;
    }

    private String normalizeColumnToken(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
    }

    /** 追加一组「类: 属性列表（原因）」Step5 日志；累计展示的类去重后达到 30 个即停止展开。 */
    private void appendRuleCheckLines(String jobId, Map<String, Map<String, String>> classInfoByLower,
                                      Map<String, Set<String>> byClass, String reason,
                                      Set<String> displayedClasses) {
        for (Map.Entry<String, Set<String>> e : byClass.entrySet()) {
            if (displayedClasses.size() >= 30) break;
            appendStep5Log(jobId, "warn", "  - " + classDisplayName(classInfoByLower, e.getKey())
                    + ": " + String.join(", ", e.getValue()) + "（" + reason + "）");
            displayedClasses.add(e.getKey());
        }
    }

    /** IRI 不一致条目总数（按 (类, 属性) 计）。 */
    private int iriMismatchCount(Map<String, Set<String>> byClass) {
        int n = 0;
        for (Set<String> s : byClass.values()) n += s.size();
        return n;
    }

    /** 列名忽略大小写相等判断（RML 生成阶段即按忽略大小写校验列存在）。 */
    private boolean containsIgnoreCase(List<String> cols, String target) {
        for (String c : cols) {
            if (c != null && c.trim().equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    /** 是否为可比较的绝对 IRI（http/https/urn）；裸名或前缀名（如 om:x）不参与一致性判定。 */
    private boolean isAbsoluteIri(String iri) {
        if (iri == null) return false;
        String s = iri.trim();
        return s.startsWith("http://") || s.startsWith("https://") || s.startsWith("urn:");
    }

    /** 类短名 → 展示名：有中文 label 时显示「label(短名)」，否则显示短名。 */
    private String classDisplayName(Map<String, Map<String, String>> classInfoByLower, String clsKey) {
        Map<String, String> info = classInfoByLower.get(clsKey);
        String label = info == null ? "" : info.getOrDefault("label", "");
        return (label == null || label.isBlank() || label.equalsIgnoreCase(clsKey))
                ? clsKey : label + "(" + clsKey + ")";
    }

    /** 映射记录的类键归一：优先 classIri 本地名，其次 className（中文 label）反查 TTL 类短名。 */
    private String resolveRuleCheckClassKey(Map<String, Object> dp, Map<String, String> aliasToClass) {
        String iriLocal = normalizeLocalName(str(dp.get("classIri"))).trim().toLowerCase(Locale.ROOT);
        if (!iriLocal.isEmpty() && aliasToClass.containsKey(iriLocal)) return aliasToClass.get(iriLocal);
        String clsName = str(dp.get("className")).trim().toLowerCase(Locale.ROOT);
        if (!clsName.isEmpty() && aliasToClass.containsKey(clsName)) return aliasToClass.get(clsName);
        if (!iriLocal.isEmpty()) return iriLocal;
        return normalizeLocalName(str(dp.get("className"))).trim().toLowerCase(Locale.ROOT);
    }

    /**
    /**
     * 剔除「找不到目标表/列」的数据属性映射：
     * <ul>
     *   <li>tableName 为空，或无法解析到当前数据源/选中表范围内的表；</li>
     *   <li>column 非空但不在解析后的目标表列清单中（AI 幻觉列/列已删除）。</li>
     * </ul>
     *
     * <p>这类映射在 Step3/RML 生成时必被跳过，但会让 Step2 出现无法实例化的空类/坏映射。
     * 表解析成功时顺便把 tableName 归一化为全局 tableKey；列清单不可用时 fail-open，不误删。</p>
     */
    private int dropMappingsWithoutTableOrColumn(List<Map<String, Object>> dpList, Map<String, Object> dsInfo) {
        return dropMappingsWithoutTableOrColumn(dpList, dsInfo, null);
    }

    private int dropMappingsWithoutTableOrColumn(List<Map<String, Object>> dpList, Map<String, Object> dsInfo,
                                                 MappingFilterReport report) {
        if (dpList == null || dpList.isEmpty() || dsInfo == null) return 0;
        List<Map<String, Object>> tables = readList(dsInfo.get("tables"));
        if (tables.isEmpty()) return 0;
        Set<String> availableKeys = new LinkedHashSet<>();
        Map<String, String> bareToKey = new LinkedHashMap<>();
        Map<String, Set<String>> tableColsByKey = new LinkedHashMap<>();
        for (Map<String, Object> t : tables) {
            String key = tableKey(t);
            if (key.isEmpty()) continue;
            availableKeys.add(key);
            String real = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
            bareToKey.putIfAbsent(real.isEmpty() ? key : real, key);
            Set<String> cols = new LinkedHashSet<>();
            Object colsObj = t.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (co instanceof Map) {
                        String cn = str(((Map<String, Object>) co).get("name"));
                        if (!cn.isEmpty()) cols.add(cn.toLowerCase(Locale.ROOT));
                    }
                }
            }
            tableColsByKey.put(key, cols);
        }
        int noTable = 0;
        int noColumn = 0;
        java.util.Iterator<Map<String, Object>> iter = dpList.iterator();
        while (iter.hasNext()) {
            Map<String, Object> dp = iter.next();
            String table = str(dp.get("tableName"));
            String resolved = table.isEmpty() ? null : resolveTableKey(table, availableKeys, bareToKey);
            if (resolved == null) {
                if (report != null) report.removal("no-target-table", dp, "表不在当前数据源/选中表范围");
                iter.remove();
                noTable++;
                log.info("[Step2 剔除无目标表映射] class={} property={} table={}（不在当前数据源/选中表范围）",
                        dp.getOrDefault("className", ""), dp.getOrDefault("propertyIri", ""), table);
                continue;
            }
            dp.put("tableName", resolved);
            String column = str(dp.get("column"));
            Set<String> cols = tableColsByKey.get(resolved);
            if (!column.isEmpty() && cols != null && !cols.isEmpty()
                    && !cols.contains(column.toLowerCase(Locale.ROOT))) {
                if (report != null) report.removal("no-target-column", dp, "列 " + column + " 不在目标表 " + resolved + " 中");
                iter.remove();
                noColumn++;
                log.info("[Step2 剔除无目标列映射] class={} property={} table={} column={}（列不在目标表中）",
                        dp.getOrDefault("className", ""), dp.getOrDefault("propertyIri", ""), resolved, column);
            }
        }
        if (noTable > 0 || noColumn > 0) {
            log.info("[Step2 剔除无目标表/列映射] 无目标表 {} 条、目标列不存在 {} 条", noTable, noColumn);
        }
        return noTable + noColumn;
    }

    /**
     * 修正数据属性映射的「类归属」：TTL 里每个数据属性声明了 {@code rdfs:domain} 时，
     * 映射的 className/classIri 应属于该 domain。AI 自动映射常把 A 类的属性误挂到 B 类
     * （典型：把「台区档案」的 meterAssetNo/date/measurePointNo 写到「台区」），
     * 导致对象类型详情出现该 TTL 未定义的属性。
     *
     * <ul>
     *   <li>单 domain：className/classIri 修正回该 domain 类（即使映射列真实存在）；</li>
     *   <li>多 domain 且当前类不在其中：归属模糊，映射列真实存在则保留（仅告警），列不存在才剔除；</li>
     *   <li>属性未声明 domain 或无法解析到类 IRI：保持原映射，避免写出不存在的类。</li>
     * </ul>
     *
     * @return 修正 + 剔除 + 去重的条数
     */
    private int alignDataPropertyClassOwnership(List<Map<String, Object>> dpList, OntologyProps props,
                                                Map<String, Set<String>> columnsByTable) {
        return alignDataPropertyClassOwnership(dpList, props, columnsByTable, null);
    }

    private int alignDataPropertyClassOwnership(List<Map<String, Object>> dpList, OntologyProps props,
                                                Map<String, Set<String>> columnsByTable,
                                                MappingFilterReport report) {
        if (dpList == null || dpList.isEmpty() || props == null
                || (props.dataPropDomains.isEmpty() && props.objectTypePropOwners.isEmpty())) return 0;
        int changed = 0;
        int removed = 0;
        int keptAmbiguous = 0;
        java.util.Iterator<Map<String, Object>> iter = dpList.iterator();
        while (iter.hasNext()) {
            Map<String, Object> dp = iter.next();
            String propertyIri = getStr(dp, "propertyIri");
            if (propertyIri.isEmpty()) continue;
            String propLocal = normalizeLocalName(propertyIri);
            if (propLocal.isEmpty()) continue;
            String propKey = propLocal.toLowerCase(Locale.ROOT);
            // 规则 body 依赖的源属性：类归属修正不能把真实列从当前类移走/删掉，否则规则读不到 → 0 命中
            boolean bodyDependency = props.swrlBodyProps.contains(propKey);
            // 优先 TTL rdfs:domain；TTL 未声明 domain 时回退 ObjectType.propertiesJson 的类归属
            Set<String> domains = props.dataPropDomains.get(propKey);
            if (domains == null || domains.isEmpty()) {
                domains = props.objectTypePropOwners.get(propKey);
            }
            if (domains == null || domains.isEmpty()) continue;

            String className = getStr(dp, "className", "classLabel");
            String classLocal = normalizeLocalName(getStr(dp, "classIri"));
            if (classLocal.isEmpty()) classLocal = normalizeLocalName(className);
            final String classLocalKey = classLocal;
            final Set<String> domainSet = domains;
            boolean owned = domainSet.stream().anyMatch(d ->
                    d.equalsIgnoreCase(classLocalKey) || d.equalsIgnoreCase(className)
                    || isSubClassOf(props.superClassByLower, classLocalKey, d));
            if (!owned) {
                // classIri 未解析时（className 是中文标签），用归属类的 label 再比一次
                for (String d : domainSet) {
                    Map<String, String> info = props.classInfoByLower.get(d.toLowerCase(Locale.ROOT));
                    if (info != null && className.equalsIgnoreCase(info.getOrDefault("label", ""))) {
                        owned = true;
                        break;
                    }
                }
            }
            if (owned) continue;

            if (bodyDependency) {
                log.info("[Step2 规则body属性保留] 数据属性 {} 的 TTL 归属类={}，映射类「{}」不在其中，"
                                + "但规则 body 依赖它，保留 {}.{}",
                        propertyIri, domains, className, getStr(dp, "tableName"), getStr(dp, "column"));
                continue;
            }

            // 单 domain：属性只属于一个类，映射列存在也说明不了「该挂到这个类」，仍按 domain 改写，
            // 否则台区档案的属性会因列存在而一直留在台区。多 domain 且当前类不在其中时归属模糊，
            // 列真实存在则保留原映射（只告警），列不存在才剔除。
            String table = getStr(dp, "tableName");
            Set<String> cols = resolveTableColumns(columnsByTable, table);
            String column = getStr(dp, "column").toLowerCase(Locale.ROOT);
            boolean columnKnown = cols != null && !cols.isEmpty();
            boolean columnExists = columnKnown && !column.isEmpty() && cols.contains(column);
            if (columnExists && domainSet.size() > 1) {
                keptAmbiguous++;
                log.info("[Step2 类归属保留] 数据属性 {} 有多个归属类 {}，映射类「{}」不在其中，但 {}.{} 真实存在，保留映射",
                        propertyIri, domainSet, className, table, column);
                continue;
            }

            if (domainSet.size() == 1) {
                String domain = domainSet.iterator().next();
                Map<String, String> info = props.classInfoByLower.get(domain.toLowerCase(Locale.ROOT));
                if (info == null) {
                    // domain 是类短名/标签而 classInfo 以另一种命名登记时，按 label 反查
                    for (Map<String, String> ci : props.classInfoByLower.values()) {
                        if (domain.equalsIgnoreCase(ci.getOrDefault("label", ""))) {
                            info = ci;
                            break;
                        }
                    }
                }
                String label = info != null ? info.getOrDefault("label", "") : "";
                String iri = info != null ? info.getOrDefault("iri", "") : "";
                if (iri.isBlank()) {
                    // 归属类解析不到 IRI（TTL/ObjectType 均无此类）时，写成裸短名会产生一个不存在的类，
                    // 实例按类聚合时就会「类消失」。这里保留原映射并告警，交由人工确认。
                    log.warn("[Step2 类归属修正跳过] 数据属性 {} 的归属类 {} 无法解析到类 IRI，保持原映射 class={}",
                            propertyIri, domain, className);
                    continue;
                }
                String newClassName = label.isBlank() ? domain : label;
                dp.put("className", newClassName);
                dp.put("classIri", iri);
                if (report != null) report.correction("class-ownership", dp, className, newClassName);
                changed++;
                log.info("[Step2 类归属修正] 数据属性 {} 的归属类={}，映射类「{}」修正为「{}」",
                        propertyIri, domain, className, dp.get("className"));
            } else {
                if (report != null) report.removal("class-ownership-ambiguous", dp, "多个归属类且目标列不存在");
                iter.remove();
                removed++;
                log.info("[Step2 类归属剔除] 数据属性 {} 有多个归属类 {} 且当前类「{}」不在其中，且 {}.{} 不存在，剔除该映射",
                        propertyIri, domainSet, className, table, column);
            }
        }
        // 修正类归属后可能出现完全重复的行（AI 同时为两个类各输出了一条），按 类+属性+表+列 去重
        int deduped = 0;
        if (changed > 0) {
            Set<String> seen = new java.util.LinkedHashSet<>();
            java.util.Iterator<Map<String, Object>> it = dpList.iterator();
            while (it.hasNext()) {
                Map<String, Object> dp = it.next();
                String key = (normalizeLocalName(getStr(dp, "classIri")) + "|"
                        + getStr(dp, "className", "classLabel") + "|"
                        + normalizeLocalName(getStr(dp, "propertyIri")) + "|"
                        + getStr(dp, "tableName") + "|" + getStr(dp, "column")).toLowerCase(Locale.ROOT);
                if (!seen.add(key)) {
                    if (report != null) report.removal("duplicate", dp, "类+属性+表+列重复");
                    it.remove();
                    deduped++;
                }
            }
        }
        if (changed > 0 || removed > 0 || deduped > 0 || keptAmbiguous > 0) {
            log.info("[Step2 类归属校验] 修正 {} 条、剔除 {} 条与 rdfs:domain 不符、保留 {} 条类归属歧义（列真实存在）、去重 {} 条数据属性映射",
                    changed, removed, keptAmbiguous, deduped);
        }
        return changed + removed + deduped;
    }

    /** 表 → 列名（小写）索引，供类归属校验判断「映射列在目标表里是否真实存在」。dsInfo 为空返回 null（无法校验）。 */
    private Map<String, Set<String>> buildColumnsByTable(Map<String, Object> dsInfo) {
        if (dsInfo == null) return null;
        Object tablesObj = dsInfo.get("tables");
        if (!(tablesObj instanceof List)) return Map.of();
        Map<String, Set<String>> result = new java.util.LinkedHashMap<>();
        for (Object t : (List<?>) tablesObj) {
            if (!(t instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> tm = (Map<String, Object>) t;
            String key = tableKey(tm);
            if (key.isEmpty()) continue;
            Set<String> cols = new java.util.LinkedHashSet<>();
            Object colsObj = tm.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (!(co instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    String cn = str(((Map<String, Object>) co).get("name"));
                    if (!cn.isEmpty()) cols.add(cn.toLowerCase(Locale.ROOT));
                }
            }
            result.put(key.toLowerCase(Locale.ROOT), cols);
            String bare = bareTableName(key);
            if (!bare.isEmpty()) result.putIfAbsent(bare.toLowerCase(Locale.ROOT), cols);
            String realName = str(tm.get("tableName")).isEmpty() ? str(tm.get("name")) : str(tm.get("tableName"));
            if (!realName.isEmpty()) result.putIfAbsent(realName.toLowerCase(Locale.ROOT), cols);
        }
        return result;
    }

    /** 按 tableKey / 裸表名查列集合；索引缺失（null）或表未命中返回 null，调用方按「无法校验」处理。 */
    private Set<String> resolveTableColumns(Map<String, Set<String>> columnsByTable, String tableName) {
        if (columnsByTable == null) return null;
        if (tableName == null || tableName.isEmpty()) return null;
        Set<String> cols = columnsByTable.get(tableName.toLowerCase(Locale.ROOT));
        if (cols != null) return cols;
        String bare = bareTableName(tableName);
        return bare.isEmpty() ? null : columnsByTable.get(bare.toLowerCase(Locale.ROOT));
    }

    /** IRI/短名 → 本地名（去尖括号、前缀与 #// 之前部分）。 */
    private String normalizeLocalName(String iri) {
        String s = localNameOf(iri);
        int colon = s.lastIndexOf(':');
        return colon >= 0 ? s.substring(colon + 1) : s;
    }

    /** 列名参数归一化：数组/单值/逗号（含中文标点）分隔的字符串都拆成列表。 */
    private List<String> asColumnList(Object val) {
        List<String> out = strList(val);
        if (out.size() == 1) {
            List<String> split = splitColumns(out.get(0));
            if (split.size() > 1) return split;
        }
        return out;
    }

    /** 把 ObjectType.parentIri 并入「子类 → 父类」层级（TTL 缺 rdfs:subClassOf 时兜底）。 */
    private void addObjectTypeParentEdges(String ontologyId, Map<String, Set<String>> superByLower) {
        if (ontologyId == null || ontologyId.isBlank() || superByLower == null) return;
        try {
            for (ObjectType ot : ontologyService.listObjectTypes(ontologyId)) {
                String child = normalizeLocalName(ot.getIri());
                if (child.isEmpty()) child = normalizeLocalName(ot.getLabel());
                String parent = normalizeLocalName(ot.getParentIri());
                if (child.isEmpty() || parent.isEmpty()) continue;
                superByLower.computeIfAbsent(child.toLowerCase(Locale.ROOT),
                        k -> new java.util.LinkedHashSet<>()).add(parent.toLowerCase(Locale.ROOT));
            }
        } catch (Exception e) {
            log.warn("读取 ObjectType 继承关系失败: {}", e.getMessage());
        }
    }

    /**
     * child 是否是 ancestor 的子类（含相等）。superClassByLower 的键/值均为小写本地名，
     * 带 visited 防环。属性 domain 声明在父类、映射类是其子类时，不应被类归属校验改写。
     */
    private boolean isSubClassOf(Map<String, Set<String>> superClassByLower, String child, String ancestor) {
        if (superClassByLower == null || superClassByLower.isEmpty() || child == null || ancestor == null) return false;
        String c = child.toLowerCase(Locale.ROOT);
        String a = ancestor.toLowerCase(Locale.ROOT);
        if (c.isEmpty() || a.isEmpty()) return false;
        if (c.equals(a)) return true;
        Set<String> visited = new HashSet<>();
        java.util.Deque<String> stack = new java.util.ArrayDeque<>(
                superClassByLower.getOrDefault(c, Set.of()));
        while (!stack.isEmpty()) {
            String parent = stack.pop();
            if (parent == null || !visited.add(parent)) continue;
            if (parent.equals(a)) return true;
            stack.addAll(superClassByLower.getOrDefault(parent, Set.of()));
        }
        return false;
    }

    /**
     * 用本体 rdfs:range 覆盖映射里的 dataType。日期时间类属性（xsd:dateTime/date/time…）的 DB 列
     * 常是 varchar，按列类型或 LLM 按样例内容推断会变成 xsd:string，导致实例三元组类型与本体重声明不一致。
     * 只覆盖日期时间类；其它类型保留 LLM/列类型推断结果（避免 ID 串被强制成数值类型）。
     *
     * @return 修改条数
     */
    private int applyTemporalOntologyDataTypes(List<Map<String, Object>> dpList, Map<String, String> dataTypes) {
        if (dpList == null || dpList.isEmpty() || dataTypes == null || dataTypes.isEmpty()) return 0;
        int changed = 0;
        for (Map<String, Object> dp : dpList) {
            String iri = getStr(dp, "propertyIri");
            if (iri.isEmpty()) continue;
            String shortName = normalizeLocalName(iri);
            String ontoType = shortName.isEmpty() ? null : dataTypes.get(shortName);
            if (!RmlEngineUtils.isTemporalDatatype(ontoType)) continue;
            String resolved = RmlEngineUtils.rmlDatatypeAttr(ontoType, getStr(dp, "columnType"));
            if (resolved.isEmpty()) continue;
            String old = getStr(dp, "dataType");
            if (!resolved.equals(old)) {
                dp.put("dataType", resolved);
                changed++;
                log.info("[dataType] 按本体 rdfs:range 修正: {} {} → {}", iri, old.isEmpty() ? "(空)" : old, resolved);
            }
        }
        return changed;
    }

    /** 映射过滤/纠正汇总上限，避免大库一次剔除数万条把 JSON 撑爆。 */
    private static final int MAPPING_FILTER_REPORT_MAX = 500;

    /** Step2 映射过滤/纠正汇总（仅在生成/保存/自动修复时收集，供洞察报告展示）。 */
    private static final class MappingFilterReport {
        final List<Map<String, Object>> removed = new ArrayList<>();
        final List<Map<String, Object>> corrected = new ArrayList<>();

        boolean isEmpty() {
            return removed.isEmpty() && corrected.isEmpty();
        }

        void removal(String reason, Map<String, Object> dp, String detail) {
            if (removed.size() >= MAPPING_FILTER_REPORT_MAX) return;
            Map<String, Object> item = base(dp);
            item.put("reason", reason);
            if (detail != null && !detail.isBlank()) item.put("detail", detail);
            removed.add(item);
        }

        void correction(String reason, Map<String, Object> dp, String from, String to) {
            if (corrected.size() >= MAPPING_FILTER_REPORT_MAX) return;
            Map<String, Object> item = base(dp);
            item.put("reason", reason);
            item.put("from", from);
            item.put("to", to);
            corrected.add(item);
        }

        private Map<String, Object> base(Map<String, Object> dp) {
            Map<String, Object> item = new LinkedHashMap<>();
            if (dp != null) {
                item.put("className", s(dp.get("className")));
                item.put("classIri", s(dp.get("classIri")));
                item.put("propertyIri", s(dp.get("propertyIri")));
                item.put("propertyLabel", s(dp.get("propertyLabel")));
                item.put("tableName", s(dp.get("tableName")));
                item.put("column", s(dp.get("column")));
            }
            return item;
        }

        private static String s(Object o) {
            return o == null ? "" : String.valueOf(o);
        }
    }

    private String serializeFilterReport(MappingFilterReport report) {
        if (report == null || report.isEmpty()) return null;
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("generatedAt", java.time.LocalDateTime.now().toString());
            out.put("removed", report.removed);
            out.put("corrected", report.corrected);
            Map<String, Integer> byReason = new LinkedHashMap<>();
            for (Map<String, Object> m : report.removed) {
                byReason.merge(String.valueOf(m.getOrDefault("reason", "")), 1, Integer::sum);
            }
            for (Map<String, Object> m : report.corrected) {
                byReason.merge(String.valueOf(m.getOrDefault("reason", "")), 1, Integer::sum);
            }
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("removed", report.removed.size());
            counts.put("corrected", report.corrected.size());
            out.put("counts", counts);
            out.put("byReason", byReason);
            return objectMapper.writeValueAsString(out);
        } catch (Exception e) {
            log.warn("序列化映射过滤汇总失败: {}", e.getMessage());
            return null;
        }
    }

    /** 保存/导入/自动修复时与已有汇总合并（去重 + 上限），避免每次覆盖丢历史。 */
    private String mergeFilterReport(String existingJson, MappingFilterReport incoming) {
        LinkedHashMap<String, Map<String, Object>> removed = new LinkedHashMap<>();
        LinkedHashMap<String, Map<String, Object>> corrected = new LinkedHashMap<>();
        if (existingJson != null && !existingJson.isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> old = objectMapper.readValue(existingJson, Map.class);
                collectReportItems(old.get("removed"), removed, false);
                collectReportItems(old.get("corrected"), corrected, true);
            } catch (Exception e) {
                log.warn("读取已有映射过滤汇总失败，按新汇总覆盖: {}", e.getMessage());
            }
        }
        if (incoming != null) {
            for (Map<String, Object> m : incoming.removed) removed.putIfAbsent(reportKey(m, false), m);
            for (Map<String, Object> m : incoming.corrected) corrected.putIfAbsent(reportKey(m, true), m);
        }
        if (removed.isEmpty() && corrected.isEmpty()) return null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", java.time.LocalDateTime.now().toString());
        out.put("removed", new ArrayList<>(removed.values()));
        out.put("corrected", new ArrayList<>(corrected.values()));
        Map<String, Integer> byReason = new LinkedHashMap<>();
        for (Map<String, Object> m : removed.values()) {
            byReason.merge(String.valueOf(m.getOrDefault("reason", "")), 1, Integer::sum);
        }
        for (Map<String, Object> m : corrected.values()) {
            byReason.merge(String.valueOf(m.getOrDefault("reason", "")), 1, Integer::sum);
        }
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("removed", removed.size());
        counts.put("corrected", corrected.size());
        out.put("counts", counts);
        out.put("byReason", byReason);
        try {
            return objectMapper.writeValueAsString(out);
        } catch (Exception e) {
            log.warn("合并映射过滤汇总失败: {}", e.getMessage());
            return existingJson;
        }
    }

    @SuppressWarnings("unchecked")
    private void collectReportItems(Object src, LinkedHashMap<String, Map<String, Object>> target, boolean correction) {
        if (!(src instanceof List)) return;
        for (Object o : (List<Object>) src) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> m = (Map<String, Object>) o;
            if (target.size() >= MAPPING_FILTER_REPORT_MAX * 2) return;
            target.putIfAbsent(reportKey(m, correction), m);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseFilterSummary(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            log.warn("解析映射过滤汇总失败: {}", e.getMessage());
            return Map.of();
        }
    }

    private String reportKey(Map<String, Object> m, boolean correction) {
        String key = str(m.get("reason")) + "|" + str(m.get("className")) + "|"
                + str(m.get("propertyIri")) + "|" + str(m.get("tableName")) + "|" + str(m.get("column"));
        if (correction) key += "|" + str(m.get("from")) + "|" + str(m.get("to"));
        return key.toLowerCase(Locale.ROOT);
    }

    /**
     * 剔除 LLM 凭空造出、本体 TTL 未声明的数据属性映射（用户侧表现即「Step2 后对象类多出 TTL 里没有的数据属性」）。
     * 与 {@link #resolveMappingPropertyIris} 配合：先纠正前缀，再剔除仍不在本体已声明属性集合中的 propertyIri。
     *
     * @return 剔除的条数
     */
    private int filterInventedDataProperties(List<Map<String, Object>> dpList, OntologyProps props) {
        return filterInventedDataProperties(dpList, props, null);
    }

    private int filterInventedDataProperties(List<Map<String, Object>> dpList, OntologyProps props,
                                             MappingFilterReport report) {
        if (dpList == null || dpList.isEmpty() || props == null || props.noProps()) return 0;

        int removed = 0;
        java.util.Iterator<Map<String, Object>> iter = dpList.iterator();
        while (iter.hasNext()) {
            Map<String, Object> dp = iter.next();
            String propertyIri = getStr(dp, "propertyIri");
            if (propertyIri.isEmpty()) continue; // 无匹配占位记录（confidence=0），保留
            String shortName = normalizeLocalName(propertyIri);
            if (shortName.isEmpty()) continue;
            if (props.dataProps.contains(shortName) || props.objProps.contains(shortName)) continue;
            if (report != null) report.removal("invented-property", dp, "本体 TTL 未声明该数据属性");
            iter.remove();
            removed++;
            log.info("[Step2 剔除编造数据属性] propertyIri={} className={} column={}",
                    propertyIri, dp.getOrDefault("className", ""), dp.getOrDefault("column", ""));
        }
        if (removed > 0) {
            log.info("[Step2 剔除编造数据属性] 共剔除 {} 条本体 TTL 未声明的数据属性", removed);
        }
        return removed;
    }

    /**
     * 剔除 LLM 凭空造出、本体 TTL 未声明的对象属性映射，与 {@link #filterInventedDataProperties} 对称。
     * 与 {@link #resolveObjectPropertyIris} 配合：先纠正「ref_前缀用错但表名对可命中」的 IRI，
     * 剩余仍不在本体已声明属性集合中的 objectPropertyIri 即视为编造，直接删除。
     * 判定口径与确定性预映射一致（parseTtlObjectProperties / parseTtlProperties），空 TTL 跳过。
     *
     * @return 剔除的条数
     */
    private int filterInventedObjectProperties(List<Map<String, Object>> opList, OntologyProps props) {
        if (opList == null || opList.isEmpty() || props == null || props.noProps()) return 0;

        int removed = 0;
        java.util.Iterator<Map<String, Object>> iter = opList.iterator();
        while (iter.hasNext()) {
            Map<String, Object> op = iter.next();
            String opIri = getStr(op, "objectPropertyIri");
            if (opIri.isEmpty()) continue;
            String shortName = normalizeLocalName(opIri);
            if (shortName.isEmpty()) continue;
            if (props.objProps.contains(shortName) || props.dataProps.contains(shortName)) continue;
            iter.remove();
            removed++;
            log.info("[Step2 剔除编造对象属性] objectPropertyIri={} className={} sourceTable={}",
                    opIri, op.getOrDefault("className", ""), op.getOrDefault("sourceTableName", ""));
        }
        if (removed > 0) {
            log.info("[Step2 剔除编造对象属性] 共剔除 {} 条本体 TTL 未声明的对象属性", removed);
        }
        return removed;
    }

    /**
     * 清理存量脏数据：删除本体各命名图中、谓词不在本体已声明属性集合内的游离三元组。
     * 这些游离谓词是历史版本「LLM 凭空造属性 / autoGenerateMappingsFromDb 造 :列名」写入的
     * （形如 :表名__列名 或 :列名，未在 TTL / TDB2 schema 中声明为 owl:DatatypeProperty / owl:ObjectProperty）。
     *
     * <p>覆盖本体的全部实例命名图（无实例时回退 schema 图）。只处理本本体命名空间内的谓词
     * （STRSTARTS 过滤），结构性谓词（rdf:type / rdfs:label / owl:* 等）因不在本体命名空间内而天然被排除。
     * dryRun=true 只统计不删除；dryRun=false 才逐谓词执行 DELETE WHERE。</p>
     *
     * <p>这是绕过实例化流水线的直写删除：会删三元组、不可逆。建议先用 dryRun=true 核对游离谓词清单
     * 再真正删除。删除不生成溯源、不触发推理；调用方（管理入口）删除成功后应刷新概览统计。</p>
     *
     * @param ontologyId 本体 ID（定位其 TDB2 命名图）
     * @param dryRun     true=仅报告，false=执行删除
     * @return 报告：graphs / perGraph / declaredPropertyCount / orphanPredicates / orphanPredicateCount / deletedPredicateCount / error
     */
    @Override
    public Map<String, Object> cleanupOrphanProperties(String ontologyId, boolean dryRun) {
        Map<String, Object> report = new java.util.LinkedHashMap<>();
        if (ontologyId == null || ontologyId.isEmpty()) {
            report.put("error", "ontologyId 不能为空");
            return report;
        }
        try {
            String tenantId = "default";
            try {
                Ontology ont = ontologyService.getById(ontologyId);
                if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                    tenantId = ont.getTenantId();
                }
            } catch (Exception ignored) {}

            // 1. 已声明属性 IRI（数据/对象/注解属性；含 TDB2 schema 兜底，与 isKnownIri 同源）
            Set<String> classIriSet = new HashSet<>();
            Set<String> classLocalSet = new HashSet<>();
            Set<String> classLabelSet = new HashSet<>();
            Set<String> propIriSet = new HashSet<>();
            Set<String> propLocalSet = new HashSet<>();
            Set<String> propLabelSet = new HashSet<>();
            collectOntologyIriKnowledge(ontologyId, classIriSet, classLocalSet, classLabelSet,
                    propIriSet, propLocalSet, propLabelSet);

            String baseUri = getBaseUri(ontologyId);
            String ns = baseUri.endsWith("#") || baseUri.endsWith("/") ? baseUri : baseUri + "#";

            // 2. 收集本体的全部实例命名图；无实例时回退 schema 图（覆盖多实例场景，LinkedHashSet 去重防同名图重复处理）
            java.util.LinkedHashSet<String> graphSet = new java.util.LinkedHashSet<>();
            try {
                List<OntologyInstance> instances = instanceRepository.findByOntologyId(ontologyId);
                if (instances != null) {
                    for (OntologyInstance inst : instances) {
                        if (inst.getGraphUri() != null && !inst.getGraphUri().isBlank()) {
                            graphSet.add(inst.getGraphUri());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[存量脏数据清理] 读取本体实例失败: {}", e.getMessage());
            }
            if (graphSet.isEmpty()) {
                graphSet.add(resolveOntologySchemaGraph(ontologyId));
            }
            List<String> graphs = new ArrayList<>(graphSet);

            // 3. 逐图找游离谓词并（可选）删除
            Map<String, Object> perGraph = new java.util.LinkedHashMap<>();
            List<String> allOrphans = new ArrayList<>();
            int totalDeleted = 0;
            for (String graph : graphs) {
                List<String> orphans = findOrphanPredicates(tenantId, graph, ns,
                        propIriSet, propLocalSet, propLabelSet);
                Map<String, Object> g = new java.util.LinkedHashMap<>();
                g.put("orphanPredicates", orphans);
                g.put("orphanPredicateCount", orphans.size());
                int deleted = 0;
                if (!dryRun && !orphans.isEmpty()) {
                    for (String p : orphans) {
                        String del = "DELETE WHERE { ?s <" + p + "> ?o }";
                        try {
                            ReasoningService.SparqlQueryResult dr = reasoningService.executeSparqlUpdate(tenantId, graph, del);
                            if (dr != null && dr.isSuccess()) {
                                deleted++;
                                log.info("[存量脏数据清理] 已删除游离谓词 {} 的三元组 (graph={})", p, graph);
                            } else {
                                log.warn("[存量脏数据清理] 删除游离谓词 {} 失败: {}", p,
                                        dr == null ? "null" : dr.getErrorMessage());
                            }
                        } catch (Exception e) {
                            log.warn("[存量脏数据清理] 删除游离谓词 {} 异常: {}", p, e.getMessage());
                        }
                    }
                    g.put("deletedPredicateCount", deleted);
                    totalDeleted += deleted;
                    // 直写删除绕过实例化流水线，概览统计缓存必须标记陈旧并后台重算
                    try {
                        overviewStatsService.onGraphMutated(graph, tenantId);
                    } catch (Exception e) {
                        log.warn("[存量脏数据清理] 刷新概览统计失败: {}", e.getMessage());
                    }
                }
                perGraph.put(graph, g);
                allOrphans.addAll(orphans);
            }

            report.put("graphs", graphs);
            report.put("perGraph", perGraph);
            report.put("tenantId", tenantId);
            report.put("declaredPropertyCount", propIriSet.size());
            report.put("orphanPredicates", allOrphans);
            report.put("orphanPredicateCount", allOrphans.size());
            report.put("dryRun", dryRun);
            if (!dryRun) {
                report.put("deletedPredicateCount", totalDeleted);
            }
            return report;
        } catch (Exception e) {
            log.error("清理存量脏数据失败", e);
            report.put("error", e.getMessage());
            return report;
        }
    }

    /** 查询单个命名图内、位于本体命名空间内且不在已声明属性集合中的游离谓词。 */
    private List<String> findOrphanPredicates(String tenantId, String graph, String ns,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet) {
        List<String> orphans = new ArrayList<>();
        String predQuery = "SELECT DISTINCT ?p WHERE { ?s ?p ?o . "
                + "FILTER(STRSTARTS(STR(?p), \"" + ns + "\")) }";
        ReasoningService.SparqlQueryResult predRes = reasoningService.executeSparqlQuery(tenantId, graph, predQuery);
        if (predRes == null || !predRes.isSuccess() || predRes.getResults() == null) {
            log.warn("[存量脏数据清理] 查询命名图谓词失败: graph={}, error={}", graph,
                    predRes == null ? "null" : predRes.getErrorMessage());
            return orphans;
        }
        for (Map<String, String> row : predRes.getResults()) {
            String p = row.get("p");
            if (p == null || p.isEmpty()) continue;
            if (isKnownIri(p, propIriSet, propLocalSet, propLabelSet)) continue;
            orphans.add(p);
        }
        return orphans;
    }

    /** 去掉表名的 schema 前缀（如 public.dwd_x → dwd_x），与本体的 :表名__列名 前缀对齐。 */
    private String bareTableName(String tableName) {
        if (tableName == null) return "";
        String t = tableName.trim();
        int dot = t.lastIndexOf('.');
        return dot >= 0 ? t.substring(dot + 1) : t;
    }

    /**
     * 确定性预映射：对本体的数据属性与对象属性直接生成映射记录，不经过 LLM。支持两种命名：
     * <ul>
     *   <li>类名模式 :类名__列名 / :rel_类1__类2 —— 前缀即类名，物理表借列名重叠反查；</li>
     *   <li>表名模式 :表名__列名 / :ref_表1__表2 —— 前缀即物理表名。</li>
     * </ul>
     * 对象属性外键从 rdfs:comment「关联条件 表.列=表.列」解析，类名从 rdfs:domain/rdfs:range 解析。
     *
     * <p>返回 Map，含三个键：</p>
     * <ul>
     *   <li>dataPropertyMappings：确定性命中的数据属性映射（字段与 normalizePipelineMapping 输出对齐）</li>
     *   <li>objectPropertyMappings：确定性命中的对象属性映射</li>
     *   <li>unmatchedColumns：未能定位到物理表的数据属性列（tableName/bareTableName/column/columnType/columnComment），
     *       需交给 LLM 做语义匹配</li>
     * </ul>
     */
    private Map<String, Object> buildDeterministicMapping(String ttlContent, String ontologyId, String baseUri,
                                                          Map<String, Object> dsInfo, Set<String> selectedTables) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        List<Map<String, Object>> dataProps = new java.util.ArrayList<>();
        List<Map<String, Object>> objProps = new java.util.ArrayList<>();
        List<Map<String, Object>> tableJoinKeys = new java.util.ArrayList<>();
        List<Map<String, Object>> unmatchedCols = new java.util.ArrayList<>();
        result.put("dataPropertyMappings", dataProps);
        result.put("objectPropertyMappings", objProps);
        result.put("tableJoinKeys", tableJoinKeys);
        result.put("unmatchedColumns", unmatchedCols);

        if (ttlContent == null || ttlContent.isBlank() || dsInfo == null) return result;

        // 本体数据属性：shortName → {iri,label,domain,...}；本体类：shortName → {iri,label}
        Map<String, Map<String, String>> ttlProps = TtlIriCorrector.parseTtlProperties(ttlContent);
        Map<String, Map<String, String>> ttlClasses = TtlIriCorrector.parseTtlClasses(ttlContent);
        if (ttlProps.isEmpty()) return result;

        String ns = (baseUri != null && !baseUri.isBlank())
                ? (baseUri.endsWith("#") || baseUri.endsWith("/") ? baseUri : baseUri + "#")
                : "";

        boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());

        // 表/列索引（仅纳入选中表）：裸表名/完整key(小写) → 完整 tableKey；
        // tableKey → {列名(小写) → {type,comment}}；tableKey → 完整主键列（含手工覆盖的复合主键）。
        Map<String, String> tableNameIndex = new java.util.LinkedHashMap<>();
        Map<String, Map<String, Map<String, Object>>> tableColInfo = new java.util.LinkedHashMap<>();
        Map<String, List<String>> tablePkCols = new java.util.LinkedHashMap<>();
        for (Map<String, Object> table : tables) {
            String key = tableKey(table);
            if (key.isEmpty()) continue;
            if (hasSelection && !selectedTables.contains(key)) continue;
            String bare = bareTableName(key);
            tableNameIndex.putIfAbsent(bare.toLowerCase(), key);
            tableNameIndex.putIfAbsent(key.toLowerCase(), key);
            Object pkObj = table.get("primaryKey");
            if (pkObj instanceof java.util.List && !((java.util.List<?>) pkObj).isEmpty()) {
                List<String> pkCols = strList(pkObj);
                if (!pkCols.isEmpty()) {
                    tablePkCols.putIfAbsent(key, pkCols);
                }
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> columns = (List<Map<String, Object>>) table.getOrDefault("columns", List.of());
            Map<String, Map<String, Object>> colInfo = new java.util.LinkedHashMap<>();
            for (Map<String, Object> col : columns) {
                String colName = str(col.get("name"));
                if (colName.isEmpty() || isSystemColumn(colName)) continue;
                String cl = colName.toLowerCase();
                Map<String, Object> ci = new java.util.LinkedHashMap<>();
                ci.put("name", colName);
                ci.put("normName", normalizeColumnKey(colName));
                ci.put("type", str(col.get("type")));
                ci.put("comment", str(col.get("comment")));
                colInfo.put(cl, ci);
            }
            tableColInfo.put(key, colInfo);
        }

        // 逐数据属性拆前缀与列名并判定类名。两种命名均支持：
        //   (a) 类名模式 :类名__列名 —— 前缀即类名（ttlClasses 含此前缀）；
        //   (b) 表名模式 :表名__列名 —— 前缀是表名，类名取 rdfs:domain（若有）否则用前缀兜底。
        List<Map<String, Object>> propDescs = new java.util.ArrayList<>();
        for (Map.Entry<String, Map<String, String>> e : ttlProps.entrySet()) {
            String fullName = e.getKey();
            Map<String, String> info = e.getValue();
            int sep = fullName.indexOf("__");
            if (sep <= 0) continue;
            String prefix = fullName.substring(0, sep);
            String column = fullName.substring(sep + 2);
            if (column.isEmpty()) continue;
            // 系统列（etl_*、版本/租户/审计字段）不参与实例化：本体若声明了 :表名__etl_time 这类
            // 属性，跳过即可（与 LLM「排除系统字段」规则一致），既不产出映射也不计入未命中，
            // 否则会被下方列存在性校验误判为「无法定位到物理表」。
            if (isSystemColumn(column)) continue;
            String clsName;
            if (ttlClasses.containsKey(prefix)) {
                clsName = prefix;
            } else {
                String dom = info.getOrDefault("domain", "");
                clsName = dom.isEmpty() ? prefix : dom;
            }
            // 不再依据 SWRL 规则 head 跳过属性：同一属性在其它类上仍是真实源列，
            // 按规则推导剔除会把 dataTime/userNo/areaCode 这类键属性一并丢掉。
            Map<String, Object> desc = new java.util.LinkedHashMap<>();
            desc.put("fullName", fullName);
            desc.put("prefix", prefix);
            desc.put("column", column);
            desc.put("iri", info.getOrDefault("iri", ""));
            desc.put("label", info.getOrDefault("label", ""));
            desc.put("dataType", info.getOrDefault("dataType", ""));
            desc.put("clsName", clsName);
            propDescs.add(desc);
        }

        // 类 → 表：按列重叠得分解析。类名模式下前缀是类名，需借列反查物理表；表名模式下前缀直接命中
        // 表名（score 天然最高），此映射仅作对象属性与未直接命中时的兜底。
        Map<String, String> classToTable = new java.util.LinkedHashMap<>();
        Map<String, java.util.Set<String>> classCols = new java.util.LinkedHashMap<>();
        for (Map<String, Object> desc : propDescs) {
            String clsName = str(desc.get("clsName"));
            String column = str(desc.get("column")).toLowerCase();
            classCols.computeIfAbsent(clsName, k -> new java.util.LinkedHashSet<>()).add(column);
        }
        for (Map.Entry<String, java.util.Set<String>> entry : classCols.entrySet()) {
            String clsName = entry.getKey();
            java.util.Set<String> cols = entry.getValue();
            String bestTable = null;
            int bestScore = 0;
            for (Map.Entry<String, Map<String, Map<String, Object>>> te : tableColInfo.entrySet()) {
                Map<String, Map<String, Object>> cinfo = te.getValue();
                int score = 0;
                for (String c : cols) if (cinfo.containsKey(c)) score++;
                if (score > bestScore) { bestScore = score; bestTable = te.getKey(); }
            }
            // 类→表反查要求列重叠覆盖足够比例（≥50%）。本体数据属性用「类名__列名」命名时，
            // 类名与物理表名无显式映射，只能靠列重叠反查。若某类对应表未入选数据源（如
            // 「用电客户」表 dim_cst_elec_cons_cust 缺失），其上千列会与仅零星重叠列的无关表
            // （如负载曲线表 dwd_cst_mtcl_inst_loadcurve_min）误配，产生大量「列不在匹配表中」
            // 错误映射。加阈值让其落入未命中列表，由 shouldUseDeterministic 决定回退 LLM 或跳过，
            // 而非硬塞到错误表。
            if (bestTable != null && bestScore > 0 && !cols.isEmpty()
                    && (double) bestScore / cols.size() >= 0.5) {
                classToTable.put(clsName, bestTable);
            }
        }

        // 1. 数据属性：逐属性反查物理表并产出映射。
        for (Map<String, Object> desc : propDescs) {
            String fullName = str(desc.get("fullName"));
            String prefix = str(desc.get("prefix"));
            String column = str(desc.get("column"));
            String iri = str(desc.get("iri"));
            String label = str(desc.get("label"));
            String clsName = str(desc.get("clsName"));

            // 类名模式 :类名__列名 经 classToTable 反查物理表；表名模式 :表名__列名 直接命中表名。
            // 不再用「列名全局唯一」反查兜底：类对应表未入选数据源时（classToTable 无此键），其列名
            // 往往与其它表的同名列重合，若按列唯一性散落到无关表会生成「表A + 列B」的错配映射。
            String tableName = resolvePhysicalTable(prefix, tableNameIndex, classToTable);

            String colType = "";
            String colComment = "";
            if (tableName != null) {
                Map<String, Map<String, Object>> cinfo = tableColInfo.get(tableName);
                Map<String, Object> ci = cinfo != null ? cinfo.get(column.toLowerCase()) : null;
                if (ci != null) {
                    colType = str(ci.get("type"));
                    colComment = str(ci.get("comment"));
                } else {
                    // 列不在解析出的物理表中：类→表反查覆盖不足时个别列缺失，不能硬塞成
                    // 「表A + 列B」自相矛盾的映射，判为未命中交 LLM 语义匹配或跳过。
                    tableName = null;
                }
            }

            if (tableName == null) {
                Map<String, Object> uc = new java.util.LinkedHashMap<>();
                uc.put("tableName", clsName);
                uc.put("bareTableName", prefix);
                uc.put("column", column);
                uc.put("columnType", colType);
                uc.put("columnComment", colComment);
                unmatchedCols.add(uc);
                continue;
            }

            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("className", classLabelOf(clsName, ttlClasses));
            m.put("classIri", classIriOf(clsName, ttlClasses, ns));
            m.put("propertyIri", iri.isEmpty() ? (ns + fullName) : iri);
            m.put("propertyLabel", label.isEmpty() ? column : label);
            m.put("column", column);
            m.put("tableName", tableName);
            m.put("columnType", colType);
            m.put("columnComment", colComment);
            // 日期时间类属性以本体 rdfs:range 为准（DB 列常为 varchar，按列类型推断会误判成 xsd:string）；
            // 其余属性按列类型推断，推断不出时默认 xsd:string，避免 dataType 留空。
            String ontoDataType = str(desc.get("dataType"));
            String dt = RmlEngineUtils.isTemporalDatatype(ontoDataType)
                    ? RmlEngineUtils.rmlDatatypeAttr(ontoDataType, colType)
                    : RmlEngineUtils.rmlDatatypeAttr("", colType);
            m.put("dataType", dt.isEmpty() ? "xsd:string" : dt);
            m.put("transformRule", "直接映射");
            m.put("confidence", 9);
            m.put("reason", "本体属性 类名/表名__列名 确定性预映射");
            m.put("isMultiValued", false);
            m.put("valueSeparator", "");
            m.put("customSeparator", "");
            m.put("collectionType", "multi");
            dataProps.add(m);
        }

        // 1.5 通用属性（无「类名/表名__列名」前缀）：dataTime/userNo/areaCode 这类跨类共享属性没有前缀可拆，
        //     旧实现直接 continue 丢掉 → 规则 body 读不到 → 全 0 命中。这里按「属性名/标签 ↔ 列名/列注释」
        //     归一匹配到每个 rdfs:domain 类所在表的列，唯一命中才落映射；歧义/无列的不猜，交给 LLM 语义映射。
        //     不使用任何领域词表：匹配依据只有本体自身的属性名/label 与数据源的列名/注释。
        Map<String, Set<String>> declaredDomains = TtlIriCorrector.parseTtlDataPropertyDomains(ttlContent);
        // 类别名（短名/中文 label）→ 类短名；label 重名的类不参与反查，避免把属性挂到错误的类
        Map<String, String> classAliasToShort = new java.util.LinkedHashMap<>();
        Map<String, Integer> labelCounts = new java.util.HashMap<>();
        for (Map.Entry<String, Map<String, String>> ce : ttlClasses.entrySet()) {
            classAliasToShort.putIfAbsent(ce.getKey().toLowerCase(Locale.ROOT), ce.getKey());
            String lbl = ce.getValue() == null ? "" : ce.getValue().getOrDefault("label", "");
            if (lbl != null && !lbl.isBlank()) labelCounts.merge(lbl.toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        for (Map.Entry<String, Map<String, String>> ce : ttlClasses.entrySet()) {
            String lbl = ce.getValue() == null ? "" : ce.getValue().getOrDefault("label", "");
            if (lbl != null && !lbl.isBlank() && labelCounts.getOrDefault(lbl.toLowerCase(Locale.ROOT), 0) == 1) {
                classAliasToShort.putIfAbsent(lbl.toLowerCase(Locale.ROOT), ce.getKey());
            }
        }
        // 去重键必须带类：同一物理表上多个类（如台区15分钟表码/线损共享一张宽表）
        // 对同一属性会各自产出映射，不能按「属性+表+列」把它们合并掉。
        Set<String> existingRows = new java.util.HashSet<>();
        for (Map<String, Object> m : dataProps) {
            existingRows.add(str(m.get("classIri")) + "\u0000" + str(m.get("propertyIri"))
                    + "\u0000" + str(m.get("tableName")) + "\u0000" + str(m.get("column")));
        }
        List<Map<String, Object>> unmappedDeclaredProps = new java.util.ArrayList<>();
        int genericMapped = 0;
        for (Map.Entry<String, Map<String, String>> pe : ttlProps.entrySet()) {
            String propName = pe.getKey();
            if (propName.indexOf("__") > 0) continue; // 前缀模式已在上面处理
            Map<String, String> info = pe.getValue() == null ? Map.of() : pe.getValue();
            String label = info.getOrDefault("label", "");
            String propIri = info.getOrDefault("iri", "");
            Set<String> domains = declaredDomains.get(propName);
            String singleDomain = info.getOrDefault("domain", "");
            if ((domains == null || domains.isEmpty()) && singleDomain != null && !singleDomain.isBlank()) {
                domains = Set.of(singleDomain);
            }
            if (domains == null || domains.isEmpty()) {
                addUnmappedDeclaredProp(unmappedDeclaredProps, propName, label, propIri, "无 rdfs:domain，无法定位类");
                continue;
            }
            String normProp = normalizeColumnKey(propName);
            String normLabel = label.isBlank() ? "" : normalizeColumnKey(label);
            boolean mappedAny = false;
            for (String dom : domains) {
                String clsShort = classAliasToShort.getOrDefault(dom.trim().toLowerCase(Locale.ROOT), dom.trim());
                // 不再依据 SWRL 规则 head 跳过：通用键属性在多个类上都是真实源列，
                // 只要能在该类对应表里唯一匹配到列就照常映射。
                String tableName = resolvePhysicalTable(clsShort, tableNameIndex, classToTable);
                if (tableName == null) {
                    tableName = resolvePhysicalTable(classLabelOf(clsShort, ttlClasses), tableNameIndex, classToTable);
                }
                if (tableName == null) {
                    // 类→表无法确定性反查：可能是类名与表名无前缀约定，交给 LLM 按类-表提示解析
                    continue;
                }
                Map<String, Map<String, Object>> cinfo = tableColInfo.get(tableName);
                if (cinfo == null || cinfo.isEmpty()) {
                    continue;
                }
                List<Map<String, Object>> candidates = new java.util.ArrayList<>();
                for (Map<String, Object> ci : cinfo.values()) {
                    String normName = str(ci.get("normName"));
                    boolean nameHit = !normName.isEmpty()
                            && (normName.equals(normProp) || (!normLabel.isEmpty() && normName.equals(normLabel)));
                    boolean commentHit = !label.isBlank() && label.trim().equals(str(ci.get("comment")).trim());
                    if (nameHit || commentHit) candidates.add(ci);
                }
                if (candidates.size() != 1) { // 0 = 无对应列；>1 = 歧义，均不猜
                    continue;
                }
                Map<String, Object> ci = candidates.get(0);
                String column = str(ci.get("name"));
                String iri = propIri.isEmpty() ? (ns + propName) : propIri;
                String classIri = classIriOf(clsShort, ttlClasses, ns);
                if (!existingRows.add(classIri + "\u0000" + iri + "\u0000" + tableName + "\u0000" + column)) {
                    mappedAny = true;
                    continue;
                }
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("className", classLabelOf(clsShort, ttlClasses));
                m.put("classIri", classIri);
                m.put("propertyIri", iri);
                m.put("propertyLabel", label.isEmpty() ? propName : label);
                m.put("column", column);
                m.put("tableName", tableName);
                m.put("columnType", str(ci.get("type")));
                m.put("columnComment", str(ci.get("comment")));
                String ontoDataType = info.getOrDefault("dataType", "");
                String colType = str(ci.get("type"));
                String dt = RmlEngineUtils.isTemporalDatatype(ontoDataType)
                        ? RmlEngineUtils.rmlDatatypeAttr(ontoDataType, colType)
                        : RmlEngineUtils.rmlDatatypeAttr("", colType);
                m.put("dataType", dt.isEmpty() ? "xsd:string" : dt);
                m.put("transformRule", "直接映射");
                m.put("confidence", 8);
                m.put("reason", "通用属性名/注释确定性匹配（无 表名__列名 前缀）");
                m.put("isMultiValued", false);
                m.put("valueSeparator", "");
                m.put("customSeparator", "");
                m.put("collectionType", "multi");
                dataProps.add(m);
                mappedAny = true;
                genericMapped++;
            }
            if (!mappedAny) {
                addUnmappedDeclaredProp(unmappedDeclaredProps, propName, label, propIri, "通用属性无唯一匹配列");
            }
        }
        if (genericMapped > 0 || !unmappedDeclaredProps.isEmpty()) {
            log.info("[确定性预映射-通用属性] 命中 {} 条，未命中声明属性 {} 个",
                    genericMapped, unmappedDeclaredProps.size());
        }
        result.put("unmappedDeclaredProps", unmappedDeclaredProps);

        // 2. 对象属性：外键从 rdfs:comment「关联条件 表.列=表.列」解析（comment 中是物理表名）；
        //    类名从 rdfs:domain/rdfs:range 解析。rel_类1__类2 / ref_表1__表2 两种命名均覆盖。
        Map<String, Map<String, String>> ttlObjProps = TtlIriCorrector.parseTtlObjectProperties(ttlContent);
        // 表对 → 关联列对：srcKey\u0000tgtKey → [srcCols[], tgtCols[]]（双向登记），
        // 供同一类的数据属性跨多张表时反推「主表↔扩展表」的关联键。复合键保留全部列对。
        Map<String, String[][]> joinCondMap = new java.util.LinkedHashMap<>();
        // 旧格式：关联条件 表.列=表.列（comment 中带物理表名）
        java.util.regex.Pattern fkPattern = java.util.regex.Pattern.compile(
                "关联条件[：:]?\\s*(\\w+)\\.(\\w+)\\s*=\\s*(\\w+)\\.(\\w+)");
        java.util.regex.Pattern fkPairPattern = java.util.regex.Pattern.compile(
                "(\\w+)\\.(\\w+)\\s*=\\s*(\\w+)\\.(\\w+)");
        // 新格式：列名匹配: 左列 = 右列（多列用 " & " 连接，如 "a = a & b = b"）。
        // —— 上游工具归并对象属性后丢失了表名前缀，只保留列名；表名后续靠 domain/range
        // 类名经 classToTable 反查物理表。
        java.util.regex.Pattern colPairPattern = java.util.regex.Pattern.compile(
                "(\\w+)\\s*=\\s*(\\w+)");

        for (Map.Entry<String, Map<String, String>> e : ttlObjProps.entrySet()) {
            Map<String, String> info = e.getValue();
            String iri = info.getOrDefault("iri", "");
            if (iri.isEmpty()) continue;

            String srcClass = info.getOrDefault("domain", "");
            String tgtClass = info.getOrDefault("range", "");

            String comment = info.getOrDefault("comment", "");
            String srcTable = "";
            String tgtTable = "";
            List<String> srcColList = new ArrayList<>();
            List<String> tgtColList = new ArrayList<>();
            java.util.regex.Matcher fk = fkPattern.matcher(comment);
            if (fk.find()) {
                srcTable = fk.group(1);
                tgtTable = fk.group(3);
                // 复合外键/主键：注释里会有多组「表.列=表.列」，全部收集（只取与首个约束相同的表对）
                java.util.regex.Matcher pairs = fkPairPattern.matcher(comment);
                while (pairs.find()) {
                    if (pairs.group(1).equalsIgnoreCase(srcTable) && pairs.group(3).equalsIgnoreCase(tgtTable)) {
                        srcColList.add(pairs.group(2));
                        tgtColList.add(pairs.group(4));
                    }
                }
            } else {
                // 回退「列名匹配: 左列 = 右列」：只有列名、无表名，srcTable/tgtTable 留空，
                // 由下方 resolvePhysicalTable 用 domain/range 类名反查物理表。
                // 复合键为「a = a & b = b」多组列对，必须全部保留，不能只取第一组。
                int mark = comment.indexOf("列名匹配");
                if (mark >= 0) {
                    java.util.regex.Matcher pairs = colPairPattern.matcher(comment.substring(mark));
                    while (pairs.find()) {
                        srcColList.add(pairs.group(1));
                        tgtColList.add(pairs.group(2));
                    }
                }
            }
            // 两侧列数对齐（防御注释里多写/少写一组）
            int pairCount = Math.min(srcColList.size(), tgtColList.size());
            if (pairCount > 0 && srcColList.size() != tgtColList.size()) {
                srcColList = new ArrayList<>(srcColList.subList(0, pairCount));
                tgtColList = new ArrayList<>(tgtColList.subList(0, pairCount));
            }
            String srcCol = srcColList.isEmpty() ? "" : srcColList.get(0);
            String tgtCol = tgtColList.isEmpty() ? "" : tgtColList.get(0);

            // 表名解析：优先 comment 的物理表名，缺失时用 类→表 兜底（domain/range 是类名）。
            String srcKey = resolvePhysicalTable(srcTable, tableNameIndex, classToTable);
            String tgtKey = resolvePhysicalTable(tgtTable, tableNameIndex, classToTable);
            if (srcKey == null) srcKey = classToTable.get(srcClass);
            if (tgtKey == null) tgtKey = classToTable.get(tgtClass);
            // 对象属性是源实例→目标实例的关系，任一端表未反查到物理表则关系无法落地（会生成
            // 指向不存在 subject map 的 join）。确定性预映射采纳后不回退 LLM，此处直接跳过不落地。
            if (srcKey == null || tgtKey == null) {
                log.info("[确定性预映射-对象属性跳过] 类未反查到物理表 domain={}({}) range={}({}) comment={}",
                        srcClass, srcKey, tgtClass, tgtKey,
                        comment.length() > 120 ? comment.substring(0, 120) + "…" : comment);
                continue;
            }
            if (hasSelection && (!selectedTables.contains(srcKey) || !selectedTables.contains(tgtKey))) {
                log.info("[确定性预映射-对象属性跳过] 表未选中 源表={} 目标表={} domain={} range={}",
                        srcKey, tgtKey, srcClass, tgtClass);
                continue;
            }
            // comment 既无「关联条件」也无「列名匹配」时外键列解析为空，join 无法落地，
            // 不能产出外键列留空的对象属性（Step3 会因缺 join 列失败），跳过。
            if (srcCol.isEmpty() || tgtCol.isEmpty()) {
                log.info("[确定性预映射-对象属性跳过] 无外键列信息 domain={} range={} comment={}",
                        srcClass, tgtClass,
                        comment.length() > 120 ? comment.substring(0, 120) + "…" : comment);
                continue;
            }

            if (srcClass.isEmpty()) srcClass = srcTable;
            if (tgtClass.isEmpty()) tgtClass = tgtTable;

            Map<String, Object> op = new java.util.LinkedHashMap<>();
            op.put("className", classLabelOf(srcClass, ttlClasses));
            op.put("classIri", classIriOf(srcClass, ttlClasses, ns));
            op.put("objectPropertyIri", iri);
            op.put("objectPropertyLabel", info.getOrDefault("label", ""));
            op.put("sourceTableName", srcKey);
            op.put("sourceMatchedColumn", srcCol);
            op.put("sourceMatchedColumns", srcColList);
            op.put("targetClassIri", classIriOf(tgtClass, ttlClasses, ns));
            op.put("targetClassLabel", classLabelOf(tgtClass, ttlClasses));
            op.put("targetTableName", tgtKey);
            op.put("targetMatchedColumn", tgtCol);
            op.put("targetMatchedColumns", tgtColList);
            op.put("matchedColumn", srcCol);
            op.put("confidence", 9);
            op.put("reason", "本体对象属性 rdfs:comment 关联条件确定性预映射");
            objProps.add(op);
            // 记录表对间的关联列（双向），供同一类的数据属性跨多张表时反推关联键
            if (!srcColList.isEmpty() && !tgtColList.isEmpty()) {
                String[] srcArr = srcColList.toArray(new String[0]);
                String[] tgtArr = tgtColList.toArray(new String[0]);
                joinCondMap.put(srcKey + "\u0000" + tgtKey, new String[][]{srcArr, tgtArr});
                joinCondMap.put(tgtKey + "\u0000" + srcKey, new String[][]{tgtArr, srcArr});
            }
            if (objProps.size() <= 3) {
                log.info("[确定性预映射-对象属性] domain={} range={} comment={} | 源表={} 源列={} 目标表={} 目标列={}",
                        srcClass, tgtClass, comment.length() > 120 ? comment.substring(0, 120) + "…" : comment,
                        srcKey, srcCol, tgtKey, tgtCol);
            }
        }

        // 3. 跨表关联键：同一类的数据属性跨多张表时，用本体对象属性的「关联条件 表.列=表.列」反推关联键。
        //    主表 = 该类的数据属性里第一张出现的表；扩展表 = 其余表。主表键列取关联条件里主表那一侧的列，
        //    扩展表键列取扩展表那一侧的列，两者值域一致（同一业务键），落库后 RML 生成即可正确合并。
        Map<String, java.util.LinkedHashSet<String>> classTablesOrder = new java.util.LinkedHashMap<>();
        for (Map<String, Object> dp : dataProps) {
            String cls = str(dp.get("className"));
            String tbl = str(dp.get("tableName"));
            if (cls.isEmpty() || tbl.isEmpty()) continue;
            classTablesOrder.computeIfAbsent(cls, k -> new java.util.LinkedHashSet<>()).add(tbl);
        }
        for (Map.Entry<String, java.util.LinkedHashSet<String>> e : classTablesOrder.entrySet()) {
            String cls = e.getKey();
            java.util.LinkedHashSet<String> tbls = e.getValue();
            if (tbls.size() < 2) continue;
            String mainTable = tbls.iterator().next();
            List<String> mainPkCols = tablePkCols.getOrDefault(mainTable, List.of());
            for (String extTable : tbls) {
                if (extTable.equals(mainTable)) continue;
                String[][] cols = joinCondMap.get(mainTable + "\u0000" + extTable);
                if (cols == null) {
                    log.info("[确定性预映射-跨表关联键] 类 {} 主表 {} 与扩展表 {} 未找到关联条件，跳过", cls, mainTable, extTable);
                    continue;
                }
                List<String> mainCols = List.of(cols[0]);
                List<String> extCols = List.of(cols[1]);
                List<String> extPkCols = tablePkCols.getOrDefault(extTable, List.of());
                boolean mainIsPk = sameColumnSet(mainPkCols, mainCols);
                boolean extIsPk = sameColumnSet(extPkCols, extCols);
                // 主表侧列是 FK、扩展表侧列是主键 → 主表是「子表」（1:N 的 N 侧），不是同实体竖切，
                // 强行用该 FK 当主语键会塌缩主表多行，跳过自动反推、交由用户手工确认。
                if (!mainIsPk && extIsPk) {
                    log.warn("[确定性预映射-跨表关联键] 类 {} 主表 {} 的关联列 {} 非主键、扩展表 {} 的 {} 是主键，疑似主表为子表(1:N)，跳过",
                            cls, mainTable, mainCols, extTable, extCols);
                    continue;
                }
                // 主表侧列即主键 → 留空用自然主键；否则（无主键/业务键）用该列覆盖主表主语键。
                // 复合键用逗号连接（RmlRuleGenerator.splitCols 与前端均支持）。
                String mainKeyColumn = mainIsPk ? "" : String.join(",", mainCols);
                Map<String, Object> jk = new java.util.LinkedHashMap<>();
                jk.put("className", cls);
                jk.put("tableName", extTable);
                jk.put("joinKeyColumn", String.join(",", extCols));
                jk.put("mainKeyColumn", mainKeyColumn);
                jk.put("mainTable", mainTable);
                tableJoinKeys.add(jk);
                log.info("[确定性预映射-跨表关联键] 类 {} 主表 {}({}) ↔ 扩展表 {}({})",
                        cls, mainTable, mainKeyColumn.isEmpty() ? mainPkCols : mainKeyColumn, extTable, extCols);
            }
        }

        // 诊断日志：确定性预映射命中/未命中统计，便于定位「未命中导致回退 LLM」的具体列。
        log.info("[确定性预映射] TTL={}字符 数据属性={} 类={} 对象属性={} | 表={} 选中={} | 命中数据属性={} 命中对象属性={} 未命中列={}",
                ttlContent.length(), ttlProps.size(), ttlClasses.size(), ttlObjProps.size(),
                tables.size(), selectedTables == null ? 0 : selectedTables.size(),
                dataProps.size(), objProps.size(), unmatchedCols.size());
        if (!unmatchedCols.isEmpty()) {
            int n = Math.min(15, unmatchedCols.size());
            for (int i = 0; i < n; i++) {
                Map<String, Object> uc = unmatchedCols.get(i);
                log.info("[确定性预映射-未命中] 类/表={} 列={} 类型={} 注释={}",
                        uc.get("tableName"), uc.get("column"), uc.get("columnType"), uc.get("columnComment"));
            }
        }

        // 供 shouldUseDeterministic 做「类级」采纳判断：命中类数 = 成功反查到物理表的类数，
        // 总类数 = 有数据属性的类数。类级判断可避免单一大类（如表缺失的「用电客户」上千列）
        // 拉高列级未命中占比而误触回退 LLM（超大本体回退 LLM 反而会上下文超限）。
        result.put("classToTable", classToTable);
        result.put("totalClasses", classCols.size());
        return result;
    }

    /** 两组列名是否等价（忽略顺序/大小写），用于判定关联列是否就是整组主键（含复合键）。 */
    private boolean sameColumnSet(List<String> a, List<String> b) {
        if (a == null || b == null || a.isEmpty() || a.size() != b.size()) return false;
        Set<String> lowerA = new HashSet<>();
        for (String c : a) {
            if (c != null && !c.isBlank()) lowerA.add(c.toLowerCase(Locale.ROOT));
        }
        if (lowerA.size() != a.size()) return false;
        for (String c : b) {
            if (c == null || !lowerA.contains(c.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    /**
     * 自动补齐跨表关联键。LLM 经常只输出 data/objectPropertyMappings 而省略 tableJoinKeys，
     * 导致洞察报告提示「多表关联键缺失」但关联键卡片内容为空。这里在生成映射/导入映射后，按以下证据自动推断
     * 扩展表里与主表键对齐的列，只补缺失项、不覆盖已有非空配置：
     * <ol>
     *   <li>对象属性映射里两侧表的关联列（等价于数据库外键）；</li>
     *   <li>扩展表包含主表整组主键列（同实体 1:1 竖切，主表键列留空用主键）；</li>
     *   <li>主表无主键、扩展表主键列在主表同名存在（用同名业务键）。</li>
     * </ol>
     * 主表侧是外键、扩展表侧是主键时不推断（疑似主表为子表 1:N，用该外键当主语键会塌缩多行）。
     *
     * @param existingJoinKeysJson 任务上已保存的关联键 JSON：本轮 LLM 未输出 tableJoinKeys 时作为基线保留
     * @return 本次补全的条目数
     */
    private int autoFillMissingTableJoinKeys(Map<String, Object> normalized, Map<String, Object> dsInfo,
                                             String existingJoinKeysJson) {
        if (normalized == null || dsInfo == null) return 0;
        Object dpObj = normalized.get("dataPropertyMappings");
        if (!(dpObj instanceof List)) return 0;
        List<Map<String, Object>> dataProps = (List<Map<String, Object>>) dpObj;
        if (dataProps.isEmpty()) return 0;

        // 已有配置：本轮输入（AI 生成 / Excel 导入）优先（含空数组）；未提供时沿用任务里已保存的配置
        List<Map<String, Object>> joinKeys = new ArrayList<>();
        boolean inputProvided = normalized.containsKey("tableJoinKeys");
        Object inputJoin = normalized.get("tableJoinKeys");
        if (inputJoin instanceof List) {
            for (Object o : (List<?>) inputJoin) {
                if (!(o instanceof Map)) continue;
                Map<String, Object> jk = new LinkedHashMap<>((Map<String, Object>) o);
                // 丢弃 LLM 产出的空壳条目（className/tableName/键列全空），避免脏数据落库
                if (str(jk.get("className")).trim().isEmpty()
                        && str(jk.get("tableName")).trim().isEmpty()
                        && str(jk.get("joinKeyColumn")).trim().isEmpty()) continue;
                joinKeys.add(jk);
            }
        } else if (!inputProvided && existingJoinKeysJson != null && !existingJoinKeysJson.isBlank()) {
            try {
                List<Map<String, Object>> saved = objectMapper.readValue(existingJoinKeysJson,
                        new TypeReference<List<Map<String, Object>>>() {});
                if (saved != null) {
                    for (Map<String, Object> jk : saved) if (jk != null) joinKeys.add(new LinkedHashMap<>(jk));
                }
            } catch (Exception ignored) { }
        }

        // 表结构索引：tableKey → 列名(小写)→实际列名；tableKey → 主键列清单
        Object tablesObj = dsInfo.get("tables");
        if (!(tablesObj instanceof List)) return 0;
        List<Map<String, Object>> tables = (List<Map<String, Object>>) tablesObj;
        List<String> availableKeys = new ArrayList<>();
        Map<String, String> bareToKey = new LinkedHashMap<>();
        Map<String, Map<String, String>> tableColByLower = new LinkedHashMap<>();
        Map<String, List<String>> tablePkCols = new LinkedHashMap<>();
        for (Map<String, Object> t : tables) {
            String key = tableKey(t);
            if (key.isEmpty()) continue;
            availableKeys.add(key);
            String realName = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
            bareToKey.putIfAbsent(realName.isEmpty() ? key : realName, key);
            Map<String, String> colByLower = new LinkedHashMap<>();
            Object colsObj = t.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (co instanceof Map) {
                        String cn = str(((Map<String, Object>) co).get("name"));
                        if (!cn.isEmpty()) colByLower.putIfAbsent(cn.toLowerCase(Locale.ROOT), cn);
                    }
                }
            }
            tableColByLower.put(key, colByLower);
            List<String> pk = new ArrayList<>();
            Object pkObj = t.get("primaryKey");
            if (pkObj instanceof List) {
                for (Object o : (List<?>) pkObj) {
                    if (o != null && !String.valueOf(o).isBlank()) pk.add(String.valueOf(o).trim());
                }
            }
            tablePkCols.put(key, pk);
        }
        if (availableKeys.isEmpty()) return 0;
        Set<String> availableKeySet = new LinkedHashSet<>(availableKeys);

        // 表对关联列索引："表A\0表B" → {A 侧列, B 侧列}，双向登记
        Map<String, String[][]> joinConds = new LinkedHashMap<>();
        // 1) 对象属性映射（LLM 识别出的外键/关联列）
        Object opObj = normalized.get("objectPropertyMappings");
        if (opObj instanceof List) {
            for (Object oo : (List<?>) opObj) {
                if (!(oo instanceof Map)) continue;
                Map<String, Object> op = (Map<String, Object>) oo;
                String srcKey = resolveTableKey(str(op.get("sourceTableName")), availableKeySet, bareToKey);
                String tgtKey = resolveTableKey(str(op.get("targetTableName")), availableKeySet, bareToKey);
                if (srcKey == null || tgtKey == null || srcKey.equals(tgtKey)) continue;
                List<String> srcCols = asColumnList(op.get("sourceMatchedColumns"));
                if (srcCols.isEmpty()) srcCols = asColumnList(op.get("sourceMatchedColumn"));
                if (srcCols.isEmpty()) srcCols = asColumnList(op.get("matchedColumn"));
                List<String> tgtCols = asColumnList(op.get("targetMatchedColumns"));
                if (tgtCols.isEmpty()) tgtCols = asColumnList(op.get("targetMatchedColumn"));
                srcCols = actualColumns(srcCols, tableColByLower.get(srcKey));
                tgtCols = actualColumns(tgtCols, tableColByLower.get(tgtKey));
                if (srcCols.isEmpty() || srcCols.size() != tgtCols.size()) continue;
                joinConds.put(srcKey + "\u0000" + tgtKey,
                        new String[][]{srcCols.toArray(new String[0]), tgtCols.toArray(new String[0])});
                joinConds.put(tgtKey + "\u0000" + srcKey,
                        new String[][]{tgtCols.toArray(new String[0]), srcCols.toArray(new String[0])});
            }
        }
        // 2) 数据库外键元数据（复合外键按 constraintName 分组，保持元数据列序）
        for (Map<String, Object> t : tables) {
            String key = tableKey(t);
            Object fksObj = t.get("foreignKeys");
            if (key.isEmpty() || !(fksObj instanceof List)) continue;
            Map<String, List<String[]>> fkGroups = new LinkedHashMap<>(); // tgtKey\0约束名 → [[fkCol, refCol], ...]
            for (Object fo : (List<?>) fksObj) {
                String col = "", tgtTable = "", tgtCol = "", constraint = "";
                if (fo instanceof Map<?, ?> fm) {
                    col = str(fm.get("column"));
                    tgtTable = str(fm.get("targetTable"));
                    tgtCol = str(fm.get("targetColumn"));
                    constraint = str(fm.get("constraintName"));
                } else if (fo instanceof TableSchema.ForeignKeySchema s) {
                    col = str(s.getColumn());
                    tgtTable = str(s.getTargetTable());
                    tgtCol = str(s.getTargetColumn());
                    constraint = str(s.getConstraintName());
                }
                if (col.isEmpty() || tgtTable.isEmpty() || tgtCol.isEmpty()) continue;
                String tgtKey = resolveTableKey(tgtTable, availableKeySet, bareToKey);
                if (tgtKey == null || tgtKey.equals(key)) continue;
                String group = tgtKey + "\u0000" + (constraint.isEmpty() ? col : constraint);
                fkGroups.computeIfAbsent(group, k -> new ArrayList<>()).add(new String[]{col, tgtCol});
            }
            for (Map.Entry<String, List<String[]>> e : fkGroups.entrySet()) {
                String tgtKey = e.getKey().split("\u0000", 2)[0];
                List<String> fkCols = new ArrayList<>();
                List<String> refCols = new ArrayList<>();
                for (String[] pair : e.getValue()) {
                    fkCols.add(pair[0]);
                    refCols.add(pair[1]);
                }
                if (!joinConds.containsKey(key + "\u0000" + tgtKey)) {
                    joinConds.put(key + "\u0000" + tgtKey,
                            new String[][]{fkCols.toArray(new String[0]), refCols.toArray(new String[0])});
                }
                if (!joinConds.containsKey(tgtKey + "\u0000" + key)) {
                    joinConds.put(tgtKey + "\u0000" + key,
                            new String[][]{refCols.toArray(new String[0]), fkCols.toArray(new String[0])});
                }
            }
        }

        // 每个类的表集合（按数据属性出现顺序，首张表为默认主表；已有显式 mainTable 优先）
        Map<String, LinkedHashSet<String>> classTables = new LinkedHashMap<>();
        Map<String, String> explicitMain = new HashMap<>();
        for (Map<String, Object> jk : joinKeys) {
            String cls = str(jk.get("className"));
            String mt = str(jk.get("mainTable"));
            if (!cls.isEmpty() && !mt.isEmpty()) explicitMain.putIfAbsent(cls, mt);
        }
        for (Map<String, Object> dp : dataProps) {
            String cls = str(dp.get("className"));
            if (cls.isEmpty()) cls = str(dp.get("classLabel"));
            String tbl = resolveTableKey(str(dp.get("tableName")), availableKeySet, bareToKey);
            if (cls.isEmpty() || tbl == null) continue;
            classTables.computeIfAbsent(cls, k -> new LinkedHashSet<>()).add(tbl);
        }

        int filled = 0;
        for (Map.Entry<String, LinkedHashSet<String>> e : classTables.entrySet()) {
            String cls = e.getKey();
            LinkedHashSet<String> tbls = e.getValue();
            if (tbls.size() < 2) continue;
            String mainTable = explicitMain.get(cls);
            if (mainTable == null || !tbls.contains(mainTable)) mainTable = tbls.iterator().next();
            List<String> mainPk = tablePkCols.getOrDefault(mainTable, List.of());
            for (String ext : tbls) {
                if (ext.equals(mainTable)) continue;
                Map<String, Object> exist = null;
                for (Map<String, Object> jk : joinKeys) {
                    if (cls.equals(str(jk.get("className"))) && ext.equals(str(jk.get("tableName")))) {
                        exist = jk;
                        break;
                    }
                }
                if (exist != null && !str(exist.get("joinKeyColumn")).trim().isEmpty()) continue;
                String[] pair = inferJoinColumns(mainTable, ext, mainPk,
                        tablePkCols.getOrDefault(ext, List.of()), tableColByLower, joinConds);
                if (pair == null || pair[1].isEmpty()) continue;
                if (exist == null) {
                    exist = new LinkedHashMap<>();
                    exist.put("className", cls);
                    exist.put("tableName", ext);
                    joinKeys.add(exist);
                }
                exist.put("joinKeyColumn", pair[1]);
                exist.put("mainKeyColumn", pair[0]);
                exist.put("mainTable", mainTable);
                filled++;
                log.info("[跨表关联键-自动补齐] 类 {} 主表 {}({}) ↔ 扩展表 {}({})",
                        cls, mainTable, pair[0].isEmpty() ? mainPk : pair[0], ext, pair[1]);
            }
        }
        if (!joinKeys.isEmpty() || inputProvided) normalized.put("tableJoinKeys", joinKeys);
        if (filled > 0) {
            log.info("[跨表关联键-自动补齐] 共补全 {} 条（本轮输入 {} 条）", filled,
                    inputJoin instanceof List ? ((List<?>) inputJoin).size() : 0);
        }
        return filled;
    }

    /**
     * 推断主表与扩展表的关联列。返回 {@code [mainKeyColumn, joinKeyColumn]}（mainKeyColumn 为空表示用主表主键），
     * 无可靠依据时返回 null。
     */
    private String[] inferJoinColumns(String mainTable, String extTable, List<String> mainPk, List<String> extPk,
                                      Map<String, Map<String, String>> tableColByLower,
                                      Map<String, String[][]> joinConds) {
        // 1) 对象属性/外键给出的表对关联列（值域一致，优先）
        String[][] cond = joinConds.get(mainTable + "\u0000" + extTable);
        if (cond != null && cond[0] != null && cond[0].length > 0 && cond[0].length == cond[1].length) {
            List<String> mainCols = List.of(cond[0]);
            List<String> extCols = List.of(cond[1]);
            boolean mainIsPk = sameColumnSet(mainPk, mainCols);
            boolean extIsPk = sameColumnSet(extPk, extCols);
            // 主表侧是外键、扩展表侧是主键 → 主表更像子表（1:N），把该外键当主语键会塌缩多行，放弃
            if (!mainIsPk && extIsPk) return null;
            return new String[]{mainIsPk ? "" : String.join(",", mainCols), String.join(",", extCols)};
        }
        // 2) 共享主键：扩展表包含主表整组主键列（同实体 1:1 竖切）
        if (!mainPk.isEmpty()) {
            Map<String, String> extCols = tableColByLower.getOrDefault(extTable, Map.of());
            List<String> matched = new ArrayList<>();
            boolean all = true;
            for (String pk : mainPk) {
                String actual = extCols.get(pk.toLowerCase(Locale.ROOT));
                if (actual == null) { all = false; break; }
                matched.add(actual);
            }
            if (all && !matched.isEmpty()) return new String[]{"", String.join(",", matched)};
        }
        // 3) 主表无主键：扩展表主键列在主表同名存在 → 用这组同名业务键
        if (mainPk.isEmpty() && !extPk.isEmpty()) {
            Map<String, String> mCols = tableColByLower.getOrDefault(mainTable, Map.of());
            List<String> matched = new ArrayList<>();
            boolean all = true;
            for (String pk : extPk) {
                String actual = mCols.get(pk.toLowerCase(Locale.ROOT));
                if (actual == null) { all = false; break; }
                matched.add(actual);
            }
            if (all && !matched.isEmpty()) {
                return new String[]{String.join(",", matched), String.join(",", extPk)};
            }
        }
        return null;
    }

    /** 把映射里的列名规范成表里的实际大小写；任一列在表中不存在则整组作废（避免用错列推断关联键）。 */
    private List<String> actualColumns(List<String> cols, Map<String, String> colByLower) {
        List<String> out = new ArrayList<>();
        if (cols == null || cols.isEmpty() || colByLower == null || colByLower.isEmpty()) return out;
        for (String c : cols) {
            if (c == null || c.isBlank()) return List.of();
            String actual = colByLower.get(c.trim().toLowerCase(Locale.ROOT));
            if (actual == null) return List.of();
            out.add(actual);
        }
        return out;
    }

    /** 记录一条「本体已声明、确定性预映射未能产出」的数据属性（仅用于日志/回退判断，不改映射）。 */
    private void addUnmappedDeclaredProp(List<Map<String, Object>> list, String propName,
                                         String label, String iri, String reason) {
        Map<String, Object> u = new java.util.LinkedHashMap<>();
        u.put("property", propName);
        u.put("propertyLabel", label);
        u.put("propertyIri", iri);
        u.put("reason", reason);
        list.add(u);
    }

    /** 列名/属性名归一：去掉下划线/连字符/其它分隔符并转小写，用于同名判定（不涉及任何领域词表）。 */
    private String normalizeColumnKey(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isLetterOrDigit(ch)) sb.append(Character.toLowerCase(ch));
        }
        return sb.toString();
    }

    /** 表名/类名 → 物理 tableKey：优先裸表名/完整 key 精确命中，其次按 类→表 映射解析。 */
    private String resolvePhysicalTable(String name, Map<String, String> tableNameIndex, Map<String, String> classToTable) {
        if (name == null || name.isEmpty()) return null;
        String k = tableNameIndex.get(name.toLowerCase());
        if (k != null) return k;
        k = tableNameIndex.get(bareTableName(name).toLowerCase());
        if (k != null) return k;
        return classToTable.get(name);
    }

    /**
     * 确定性预映射是否可采纳：至少命中一条属性，且「能确定性反查到物理表的类」占比足够高（≥50%）。
     * 用类级而非列级判断：超大本体里单个大类（如表缺失的「用电客户」上千列）会拉高列级未命中占比，
     * 若按列级阈值会误触整体回退 LLM——而超大本体回退 LLM 恰恰会上下文超限（确定性预映射本就要规避这点）。
     * 类级判断下，只要大部分类都能确定性反查到表，就采纳并跳过个别反查失败的类；仅当一半以上类反查
     * 失败（说明类→表解析整体失效或数据源严重不匹配）才回退 LLM 语义映射。
     */
    private boolean shouldUseDeterministic(Map<String, Object> deterministic) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> detDataProps = (List<Map<String, Object>>) deterministic.get("dataPropertyMappings");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> detObjProps = (List<Map<String, Object>>) deterministic.get("objectPropertyMappings");
        if ((detDataProps == null || detDataProps.isEmpty()) && (detObjProps == null || detObjProps.isEmpty())) {
            return false;
        }
        Object declaredUnmapped = deterministic.get("unmappedDeclaredProps");
        if (declaredUnmapped instanceof java.util.Collection<?> c && !c.isEmpty()) {
            java.util.List<?> all = new java.util.ArrayList<>(c);
            java.util.List<?> shown = all.size() > 20 ? all.subList(0, 20) : all;
            log.info("[确定性预映射] 另有 {} 个已声明数据属性未被确定性映射（采纳确定性结果，展示前 {} 个）: {}",
                    all.size(), shown.size(), shown);
        }
        @SuppressWarnings("unchecked")
        Map<String, String> classToTable = (Map<String, String>) deterministic.get("classToTable");
        Object tcObj = deterministic.get("totalClasses");
        int totalClasses = tcObj instanceof Number ? ((Number) tcObj).intValue() : 0;
        if (totalClasses <= 0) return false;
        int matchedClasses = classToTable == null ? 0 : classToTable.size();
        return (double) matchedClasses / totalClasses >= 0.5;
    }

    /** 短名(表名或类名) → 类标签（查不到时用短名兜底）。 */
    private String classLabelOf(String shortName, Map<String, Map<String, String>> ttlClasses) {
        Map<String, String> info = ttlClasses != null ? ttlClasses.get(shortName) : null;
        if (info == null) return shortName;
        String label = info.getOrDefault("label", "");
        return label.isEmpty() ? shortName : label;
    }

    /** 短名(表名或类名) → 类 IRI（类 IRI = baseUri + 短名；本体类里查得到则用其 IRI）。 */
    private String classIriOf(String shortName, Map<String, Map<String, String>> ttlClasses, String ns) {
        Map<String, String> info = ttlClasses != null ? ttlClasses.get(shortName) : null;
        if (info != null) {
            String iri = info.getOrDefault("iri", "");
            if (!iri.isEmpty()) return iri;
        }
        return ns.isEmpty() ? shortName : ns + shortName;
    }

    /**
     * 自动纠正 LLM 自创的对象属性 IRI（用类名而非表名拼接）。
     * 本体的对象属性 IRI 形如 :ref_源表名__目标表名（如 :ref_dwd_cst_bilg_cash_chk_rec_df__dwd_cst_bilg_charg_acct_mi），
     * LLM 有时用类名自拼。当 objectPropertyIri 未命中、但「ref_源表名__目标表名」（或其反向）能精确命中
     * 本体已有对象属性时，自动改回正确 IRI，避免实例关系挂到未声明的游离谓词下。只改精确命中的，返回纠正条数。
     */
    private int resolveObjectPropertyIris(List<Map<String, Object>> opList, String ontologyId) {
        if (opList == null || opList.isEmpty() || ontologyId == null || ontologyId.isEmpty()) return 0;

        Set<String> propIriSet = new HashSet<>();
        Set<String> propLocalSet = new HashSet<>();
        Set<String> propLabelSet = new HashSet<>();
        collectOntologyIriKnowledge(ontologyId,
                new HashSet<>(), new HashSet<>(), new HashSet<>(),
                propIriSet, propLocalSet, propLabelSet);
        if (propIriSet.isEmpty()) return 0;

        // 对象属性本地名（ref_源表__目标表）→ 完整 IRI，用于回写正确 IRI。
        // 仅收集 ref_ 前缀（本体对象属性的约定前缀），避免与数据属性（表名__列名）混淆。
        Map<String, String> pairToIri = new HashMap<>();
        for (String iri : propIriSet) {
            String local = localNameOf(iri);
            if (!local.startsWith("ref_")) continue;
            int idx = local.lastIndexOf("__");
            if (idx <= 4 || idx >= local.length() - 1) continue; // "ref_" 之后与 "__" 之后都必须非空
            String pair = local.substring(4, idx) + "__" + local.substring(idx + 2);
            pairToIri.putIfAbsent(pair.toLowerCase(), iri);
        }
        if (pairToIri.isEmpty()) return 0;

        int fixed = 0;
        for (Map<String, Object> op : opList) {
            String opIri = str(op.get("objectPropertyIri"));
            if (opIri.isEmpty()) continue;
            if (isKnownIri(opIri, propIriSet, propLocalSet, propLabelSet)) continue; // 已正确，不碰
            String src = bareTableName(str(op.get("sourceTableName")));
            String tgt = bareTableName(str(op.get("targetTableName")));
            if (src.isEmpty() || tgt.isEmpty()) continue;
            String full = pairToIri.get((src + "__" + tgt).toLowerCase());
            if (full == null) full = pairToIri.get((tgt + "__" + src).toLowerCase());
            if (full != null) {
                op.put("objectPropertyIri", full);
                fixed++;
                log.info("对象属性 IRI 自动纠正: {} → {}", opIri, full);
            }
        }
        if (fixed > 0) log.info("对象属性 IRI 自动纠正完成: {} 条", fixed);
        return fixed;
    }

    /**
     * 自动映射阶段：把对象属性 join 对齐到目标表配置的复合主键。
     *
     * <p>场景：统一元数据工作台中给某表配置了复合主键 (a,b)，但 AI/确定性预映射只产出单列
     * {@code srcX → a}。此时单列 a 本身不唯一，Step2 会判为 N:N 并跳过该关系（或提示改复合）。
     * 本方法在保存映射前自动补全为整组 join：{@code targetMatchedColumns=[a,b]}、
     * {@code sourceMatchedColumns=[srcX, 源表中与 b 同名的列]}。</p>
     *
     * <p>仅在以下条件全部满足时改写，避免误伤：</p>
     * <ul>
     *   <li>目标表主键列数 &gt; 1，且当前目标列是该复合主键的组成部分；</li>
     *   <li>当前映射仍是单列 join（用户/AI 已给出复合列时不再改动）；</li>
     *   <li>源表与目标表不是同一张表（自关联无法按同名列推断父列/子列）；</li>
     *   <li>源表中能按列名（忽略大小写）找齐其余主键列对应的源列。</li>
     * </ul>
     *
     * @return 补全的映射条数
     */
    private int alignObjectPropertyJoinsToCompositePk(Map<String, Object> normalized, Map<String, Object> dsInfo) {
        if (normalized == null || dsInfo == null) return 0;
        List<Map<String, Object>> opList = readList(normalized.get("objectPropertyMappings"));
        List<Map<String, Object>> tables = readList(dsInfo.get("tables"));
        if (opList.isEmpty() || tables.isEmpty()) return 0;

        Map<String, String> bareToKey = new LinkedHashMap<>();
        Set<String> availableKeys = new LinkedHashSet<>();
        Map<String, List<String>> tablePkCols = new LinkedHashMap<>();
        Map<String, Map<String, String>> tableColByLower = new LinkedHashMap<>();
        Map<String, String> tableRealNames = new LinkedHashMap<>();
        Map<String, String> tableDsId = new LinkedHashMap<>();
        Map<String, String> tableSchema = new LinkedHashMap<>();
        Map<String, List<Map<String, String>>> tableFks = new LinkedHashMap<>();
        for (Map<String, Object> t : tables) {
            String key = tableKey(t);
            if (key.isEmpty()) continue;
            String realName = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
            availableKeys.add(key);
            bareToKey.putIfAbsent(realName.isEmpty() ? key : realName, key);
            tableRealNames.put(key, realName);
            tableDsId.put(key, str(t.get("datasourceId")));
            tableSchema.put(key, str(t.get("schema")));
            tablePkCols.put(key, strList(t.get("primaryKey")));
            Map<String, String> colByLower = new LinkedHashMap<>();
            Object colsObj = t.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (co instanceof Map) {
                        String cn = str(((Map<String, Object>) co).get("name"));
                        if (!cn.isEmpty()) colByLower.putIfAbsent(cn.toLowerCase(Locale.ROOT), cn);
                    }
                }
            }
            tableColByLower.put(key, colByLower);

            // 外键元数据（复合 FK 带 constraintName/position）：用于把目标复合主键逐列映射回源列
            List<Map<String, String>> fks = new ArrayList<>();
            Object fksObj = t.get("foreignKeys");
            if (fksObj instanceof List) {
                for (Object fo : (List<?>) fksObj) {
                    Map<String, String> fk = new LinkedHashMap<>();
                    if (fo instanceof Map<?, ?> fm) {
                        fk.put("column", str(fm.get("column")));
                        fk.put("targetTable", str(fm.get("targetTable")));
                        fk.put("targetColumn", str(fm.get("targetColumn")));
                        fk.put("constraintName", str(fm.get("constraintName")));
                    } else if (fo instanceof com.ontomind.connector.model.TableSchema.ForeignKeySchema s) {
                        fk.put("column", str(s.getColumn()));
                        fk.put("targetTable", str(s.getTargetTable()));
                        fk.put("targetColumn", str(s.getTargetColumn()));
                        fk.put("constraintName", str(s.getConstraintName()));
                    } else {
                        continue;
                    }
                    if (!fk.get("column").isEmpty()) fks.add(fk);
                }
            }
            tableFks.put(key, fks);
        }

        int aligned = 0;
        Map<String, String> valueInferenceCache = new LinkedHashMap<>();
        for (Map<String, Object> op : opList) {
            String srcKey = resolveTableKey(str(op.get("sourceTableName")), availableKeys, bareToKey);
            String tgtKey = resolveTableKey(str(op.get("targetTableName")), availableKeys, bareToKey);
            if (srcKey == null || tgtKey == null) continue;
            // 自关联：源/目标是同一张表时，同名主键列会退化成「同一行相等」，不能按列名补全
            if (srcKey.equals(tgtKey)) continue;
            List<String> pkCols = tablePkCols.getOrDefault(tgtKey, List.of());
            if (pkCols.size() < 2) continue;

            List<String> curTgtCols = asColumnList(op.get("targetMatchedColumns"));
            if (curTgtCols.isEmpty()) curTgtCols = asColumnList(op.get("targetMatchedColumn"));
            if (curTgtCols.size() > 1) continue; // 已是复合 join，不再改动
            String curTgt = curTgtCols.isEmpty() ? "" : curTgtCols.get(0);
            if (curTgt.isEmpty()) continue;
            boolean isPkPart = pkCols.stream().anyMatch(c -> c != null && c.equalsIgnoreCase(curTgt));
            if (!isPkPart) continue;

            List<String> curSrcCols = asColumnList(op.get("sourceMatchedColumns"));
            if (curSrcCols.isEmpty()) {
                curSrcCols = asColumnList(str(op.get("sourceMatchedColumn")).isEmpty()
                        ? op.get("matchedColumn") : op.get("sourceMatchedColumn"));
            }
            if (curSrcCols.size() > 1) continue;
            String curSrc = curSrcCols.isEmpty() ? "" : curSrcCols.get(0);
            if (curSrc.isEmpty()) continue;

            // ① 优先用源表外键元数据逐列回填（支持源列名与目标主键列名不同，如 tg_id → tg_no）
            List<String> newSrcCols = resolveCompositeSourceColsByFk(
                    srcKey, tgtKey, pkCols, curTgt, curSrc, tableFks, tableRealNames);
            String alignedBy = "外键元数据";
            if (newSrcCols != null) {
                // 外键元数据可能过期：源列必须真实存在于源表，否则回退同名列
                Map<String, String> srcCols = tableColByLower.getOrDefault(srcKey, Map.of());
                if (!srcCols.isEmpty() && newSrcCols.stream()
                        .anyMatch(c -> !srcCols.containsKey(c.toLowerCase(Locale.ROOT)))) {
                    log.info("[Step2 复合主键对齐] 源表 {} 的外键列 {} 与表结构不一致，回退同名列推断", srcKey, newSrcCols);
                    newSrcCols = null;
                }
            }
            if (newSrcCols == null) {
                // ② 回退同名列（源表存在与目标主键同名的列）
                Map<String, String> srcColByLower = tableColByLower.getOrDefault(srcKey, Map.of());
                List<String> byName = new ArrayList<>();
                boolean complete = true;
                for (String pkCol : pkCols) {
                    String counterpart = pkCol.equalsIgnoreCase(curTgt)
                            ? curSrc
                            : srcColByLower.get(pkCol.toLowerCase(Locale.ROOT));
                    if (counterpart == null || counterpart.isEmpty()) {
                        complete = false;
                        break;
                    }
                    byName.add(counterpart);
                }
                if (complete) {
                    newSrcCols = byName;
                    alignedBy = "同名列";
                }
            }
            if (newSrcCols == null) {
                // ③ 外键元数据缺失（手工复合主键/库无 FK）时，用值域重合 + 键名同源推断源列
                newSrcCols = resolveCompositeSourceColsByValueDomain(
                        srcKey, tgtKey, pkCols, curTgt, curSrc,
                        tableColByLower, tableDsId, tableSchema, tableRealNames, valueInferenceCache);
                alignedBy = "值域匹配";
                if (newSrcCols == null) {
                    log.info("[Step2 复合主键对齐] 源表 {} 缺少目标主键 {} 的对应列（无匹配外键/同名列/值域），保持单列 join: {} → {}",
                            srcKey, pkCols, curSrc, curTgt);
                    continue;
                }
            }

            List<String> newTgtCols = new ArrayList<>(pkCols);
            op.put("targetMatchedColumns", newTgtCols);
            op.put("sourceMatchedColumns", newSrcCols);
            op.put("targetMatchedColumn", newTgtCols.get(0));
            op.put("sourceMatchedColumn", newSrcCols.get(0));
            op.put("matchedColumn", newSrcCols.get(0));
            aligned++;
            log.info("[Step2 复合主键对齐] {} → {}: 单列 {} → {} 扩展为复合 join {} → {}（{}）",
                    str(op.get("className")), str(op.get("targetClassLabel")),
                    curSrc, curTgt, newSrcCols, newTgtCols, alignedBy);
        }
        if (aligned > 0) {
            log.info("[Step2 复合主键对齐] 共补全 {} 条对象属性为复合主键 join", aligned);
        }
        return aligned;
    }

    /**
     * 用源表外键元数据把目标复合主键逐列映射回源列。
     *
     * <p>典型场景：目标 `dim_area` 主键 (area_no, day_no)，源事实表外键列叫 (tg_id, day_id)，
     * 按同名列无法补全；JDBC 外键元数据的 constraintName 能把多列归组，targetColumn 给出配对关系。
     * 仅当同一个约束组覆盖<b>全部</b>目标主键列，且该组对当前目标列（curTgt）的源列就是当前映射源列
     * （curSrc）时才采用，避免把 AI 已选的其他键强行换成另一条外键关系。</p>
     *
     * @return 按 pkCols 顺序排列的源列；无法可靠推断时返回 null
     */
    private List<String> resolveCompositeSourceColsByFk(
            String srcKey, String tgtKey, List<String> pkCols, String curTgt, String curSrc,
            Map<String, List<Map<String, String>>> tableFks,
            Map<String, String> tableRealNames) {
        List<Map<String, String>> fks = tableFks.getOrDefault(srcKey, List.of());
        if (fks.isEmpty()) return null;
        String tgtName = tableRealNames.getOrDefault(tgtKey, "");
        String tgtBare = bareTableName(tgtKey);
        if (tgtName.isEmpty() && tgtBare.isEmpty()) return null;

        // constraintName → {targetColumn(小写) → sourceColumn}
        Map<String, Map<String, String>> groups = new LinkedHashMap<>();
        for (Map<String, String> fk : fks) {
            String targetTable = fk.getOrDefault("targetTable", "");
            if (targetTable.isEmpty()) continue;
            boolean sameTable = targetTable.equalsIgnoreCase(tgtName)
                    || targetTable.equalsIgnoreCase(tgtKey)
                    || bareTableName(targetTable).equalsIgnoreCase(tgtBare);
            if (!sameTable) continue;
            String targetCol = fk.getOrDefault("targetColumn", "");
            String sourceCol = fk.getOrDefault("column", "");
            if (targetCol.isEmpty() || sourceCol.isEmpty()) continue;
            String constraint = fk.getOrDefault("constraintName", "");
            groups.computeIfAbsent(constraint.isEmpty() ? "" : constraint, k -> new LinkedHashMap<>())
                    .putIfAbsent(targetCol.toLowerCase(Locale.ROOT), sourceCol);
        }

        for (Map<String, String> group : groups.values()) {
            List<String> ordered = new ArrayList<>();
            boolean complete = true;
            boolean curMatches = false;
            for (String pkCol : pkCols) {
                String sourceCol = group.get(pkCol.toLowerCase(Locale.ROOT));
                if (sourceCol == null || sourceCol.isEmpty()) {
                    complete = false;
                    break;
                }
                if (pkCol.equalsIgnoreCase(curTgt)) {
                    curMatches = sourceCol.equalsIgnoreCase(curSrc);
                }
                ordered.add(sourceCol);
            }
            if (complete && curMatches) {
                return ordered;
            }
        }
        return null;
    }

    /**
     * 无外键元数据时（手工复合主键 / 库未声明 FK），用「目标主键列采样值在源列中的重合率」推断源列。
     * 只考虑键名同源的候选列（如 day_no ↔ day_id、tg_no ↔ tg_id），重合率 ≥ 0.5 才采用；
     * 任一一列推不出来就整体放弃，保持单列 join。结果按 (源表,目标表,主键列) 缓存，避免重复采样。
     */
    private List<String> resolveCompositeSourceColsByValueDomain(
            String srcKey, String tgtKey, List<String> pkCols, String curTgt, String curSrc,
            Map<String, Map<String, String>> tableColByLower,
            Map<String, String> tableDsId, Map<String, String> tableSchema,
            Map<String, String> tableRealNames, Map<String, String> cache) {
        String srcDs = tableDsId.getOrDefault(srcKey, "");
        String tgtDs = tableDsId.getOrDefault(tgtKey, "");
        String srcReal = tableRealNames.getOrDefault(srcKey, "");
        String tgtReal = tableRealNames.getOrDefault(tgtKey, "");
        if (srcDs.isEmpty() || tgtDs.isEmpty() || srcReal.isEmpty() || tgtReal.isEmpty()) return null;
        Map<String, String> srcCols = tableColByLower.getOrDefault(srcKey, Map.of());
        if (srcCols.isEmpty()) return null;
        String srcSchema = tableSchema.getOrDefault(srcKey, "");
        String tgtSchema = tableSchema.getOrDefault(tgtKey, "");

        List<String> out = new ArrayList<>();
        Set<String> usedLower = new LinkedHashSet<>();
        for (String pkCol : pkCols) {
            if (pkCol.equalsIgnoreCase(curTgt)) {
                out.add(curSrc);
                usedLower.add(curSrc.toLowerCase(Locale.ROOT));
                continue;
            }
            String cacheKey = srcKey + "\u0000" + tgtKey + "\u0000" + pkCol.toLowerCase(Locale.ROOT);
            String cached = cache.get(cacheKey);
            if (cached != null && !cached.isEmpty()) {
                out.add(cached);
                usedLower.add(cached.toLowerCase(Locale.ROOT));
                continue;
            }
            String inferred = inferSourceColumnByValueDomain(
                    tgtDs, tgtSchema.isEmpty() ? null : tgtSchema, tgtReal, pkCol,
                    srcDs, srcSchema.isEmpty() ? null : srcSchema, srcReal, srcCols, usedLower);
            if (inferred == null) return null;
            cache.put(cacheKey, inferred);
            out.add(inferred);
            usedLower.add(inferred.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /** 为目标主键列找一个源表列：键名同源 + 采样值域重合率 ≥ 0.5，取重合率最高者。 */
    private String inferSourceColumnByValueDomain(
            String tgtDsId, String tgtSchema, String tgtTable, String tgtCol,
            String srcDsId, String srcSchema, String srcTable,
            Map<String, String> srcCols, Set<String> usedLower) {
        List<String> tgtVals;
        try {
            tgtVals = dataSourceService.sampleColumnValues(tgtDsId, tgtSchema, tgtTable, tgtCol, 50);
        } catch (Exception e) {
            return null;
        }
        if (tgtVals == null || tgtVals.isEmpty()) return null;
        String best = null;
        double bestOverlap = 0;
        for (String cand : srcCols.values()) {
            if (cand == null || cand.isEmpty()) continue;
            if (usedLower.contains(cand.toLowerCase(Locale.ROOT))) continue;
            if (!cand.equalsIgnoreCase(tgtCol) && !keyStemMatch(cand, tgtCol)) continue;
            double ov = overlapRatio(srcDsId, srcSchema, srcTable, cand, tgtVals);
            if (ov > bestOverlap) {
                bestOverlap = ov;
                best = cand;
            }
        }
        return bestOverlap >= 0.5 ? best : null;
    }

    /** 键列名同源判断：去掉 id/no/code/key 等后缀后，词干相等或互相包含（day_no ↔ day_id、tg_no ↔ tg_id）。 */
    private boolean keyStemMatch(String a, String b) {
        String na = stripKeySuffix(a.toLowerCase(Locale.ROOT));
        String nb = stripKeySuffix(b.toLowerCase(Locale.ROOT));
        if (na.isEmpty() || nb.isEmpty()) return false;
        return na.equals(nb) || na.endsWith(nb) || nb.endsWith(na);
    }

    private String stripKeySuffix(String col) {
        // 只剥「_id/_no/...」形式的键后缀，避免把 piano 这类单词误剥成 pia
        return col.replaceAll("_(id|no|code|key|num|number|sn|bh|bm|dm)$", "");
    }

    /**
     * Step2 对象属性连接校验门：只探测「多对多」风险（目标匹配列非唯一）。
     * 1:1 / 1:N / N:1（目标匹配列唯一）都是正常情况，不做任何限制，也不改写合法映射。
     * 仅当 targetMatchedColumn 在目标表中不唯一（COUNT DISTINCT != COUNT *）时，才在该条映射上
     * 追加 _joinWarning 与 _suggestedTargetColumn（建议的主键）供前端标红/提示。
     */
    private void validateObjectPropertyJoins(Map<String, Object> normalized, Map<String, Object> dsInfo) {
        if (normalized == null || dsInfo == null) return;
        Object opObj = normalized.get("objectPropertyMappings");
        if (!(opObj instanceof List)) return;
        List<Map<String, Object>> opMappings = (List<Map<String, Object>>) opObj;

        Object tablesObj = dsInfo.get("tables");
        if (!(tablesObj instanceof List)) return;
        List<Map<String, Object>> allTables = (List<Map<String, Object>>) tablesObj;
        if (allTables.isEmpty()) return;

        // 构建 表key → (dsId, realName, schema, columns, pk)，与 step3 的 tablePkMap/tableColumnsMap 同源
        List<String> allKeys = new ArrayList<>();
        Map<String, String> bareNameToKey = new LinkedHashMap<>();
        Map<String, String> tableDsId = new LinkedHashMap<>();
        Map<String, String> tableRealName = new LinkedHashMap<>();
        Map<String, String> tableSchema = new LinkedHashMap<>();
        Map<String, Set<String>> tableColumns = new LinkedHashMap<>();
        Map<String, String> tablePk = new LinkedHashMap<>();
        // 完整主键列清单（用于识别联合主键：单列匹配无法保证唯一，不能走单列主键的快速放行）
        Map<String, List<String>> tablePkCols = new LinkedHashMap<>();
        for (Map<String, Object> t : allTables) {
            String key = tableKey(t);
            if (key.isEmpty()) continue;
            String realName = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
            String schema = str(t.get("schema"));
            String dsId = str(t.get("datasourceId"));
            Set<String> cols = new LinkedHashSet<>();
            Object colsObj = t.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<Object>) colsObj) {
                    if (co instanceof Map) {
                        String cn = str(((Map<String, Object>) co).get("name"));
                        if (!cn.isEmpty()) cols.add(cn);
                    }
                }
            }
            allKeys.add(key);
            bareNameToKey.putIfAbsent(realName.isEmpty() ? key : realName, key);
            tableDsId.put(key, dsId);
            tableRealName.put(key, realName);
            tableSchema.put(key, schema.isEmpty() ? null : schema);
            tableColumns.put(key, cols);
            String pkCol = null;
            List<String> pkCols = List.of();
            Object pkObj = t.get("primaryKey");
            if (pkObj instanceof List && !((List<?>) pkObj).isEmpty()) {
                List<String> pkColList = new ArrayList<>();
                for (Object o : (List<?>) pkObj) {
                    if (o != null && !String.valueOf(o).isBlank()) pkColList.add(String.valueOf(o));
                }
                if (!pkColList.isEmpty()) {
                    pkCol = pkColList.get(0);
                    pkCols = pkColList;
                }
            }
            tablePk.put(key, pkCol);
            tablePkCols.put(key, pkCols);
        }
        Set<String> availableKeys = new LinkedHashSet<>(allKeys);

        // 目标类「数据属性归属表」索引（用于检测对象属性目标表漂移：目标类的数据属性都在表 A，但对象属性指向表 B）。
        // 用数据属性（实体↔表的主来源）建索引，避免 LLM 在对象属性里绑错表后又污染索引（对象属性会 put 覆盖 classTableMap）。
        Map<String, LinkedHashSet<String>> classTablesFromDataProps = new LinkedHashMap<>();
        Object dpObj = normalized.get("dataPropertyMappings");
        if (dpObj instanceof List) {
            for (Object o : (List<?>) dpObj) {
                if (o instanceof Map) {
                    Map<String, Object> dp = (Map<String, Object>) o;
                    String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    String tbl = resolveTableKey(str(dp.get("tableName")), availableKeys, bareNameToKey);
                    if (!cls.isEmpty() && tbl != null) {
                        classTablesFromDataProps.computeIfAbsent(cls, k -> new LinkedHashSet<>()).add(tbl);
                    }
                }
            }
        }

        int flagged = 0;
        for (Map<String, Object> op : opMappings) {
            // 每轮重新判定：先清除上一轮的 join 标记，防止手工修正目标列后残留旧 _joinUnsafe 导致误跳过
            op.remove("_joinUnsafe");
            op.remove("_joinWarning");
            op.remove("_suggestedTargetColumn");
            op.remove("_targetColumnIsPk");
            op.remove("_targetColumnIsUniqueNonPk");
            op.remove("_targetPk");
            op.remove("_joinStructuralError");
            op.remove("_joinColumnCountMismatch");
            op.remove("_joinSourceCompositePk");
            op.remove("_joinCompositeSuggest");

            // —— 复合 join：目标/源匹配列均为多列（联合外键 → 联合主键）。——
            // 联合主键/外键按定义整组唯一，须用 isColumnGroupUnique 对整组列判定，而非单列。
            List<String> tgtCols = strList(op.get("targetMatchedColumns"));
            List<String> srcCols = strList(op.get("sourceMatchedColumns"));

            // —— Step2 结构校验（前置暴露，避免等 Step3 断链门静默兜底）——
            // 复合键列数不一致 / 表不存在(拼写错误) / 列不在表，都意味着该映射生成时必被跳过或退化成错误 join，
            // 在此集中打 _joinStructuralError，供 analyzeObjectMappings 报 error，用户可在 Step2 直接修。
            {
                String srcTable = str(op.get("sourceTableName"));
                String tgtTable = str(op.get("targetTableName"));
                String srcCol1 = str(op.get("sourceMatchedColumn"));
                if (srcCol1.isEmpty()) srcCol1 = str(op.get("matchedColumn"));
                String tgtCol1 = str(op.get("targetMatchedColumn"));
                StringBuilder se = new StringBuilder();

                // ① 表存在性（拼写错误/未选中 → resolveTableKey 解析不到）。先解析，供后面的列存在性与「可自动裁剪」判定复用。
                String srcKey = srcTable.isEmpty() ? null : resolveTableKey(srcTable, availableKeys, bareNameToKey);
                String tgtKey = tgtTable.isEmpty() ? null : resolveTableKey(tgtTable, availableKeys, bareNameToKey);
                if (!srcTable.isEmpty() && srcKey == null) {
                    if (se.length() > 0) se.append("；");
                    se.append("源表“").append(srcTable).append("”不存在（可能拼写错误或未选中）");
                }
                if (!tgtTable.isEmpty() && tgtKey == null) {
                    if (se.length() > 0) se.append("；");
                    se.append("目标表“").append(tgtTable).append("”不存在（可能拼写错误或未选中）");
                }

                // ② 复合键列数不一致（两侧任一为多列且列数不等）→ 复合 join 按列序一一配对，列数必须相等；
                //    多出的列是 LLM 误塞进「目标主键」的属性列，去掉多出的列、只保留与源列对应的 join 列即可。
                //    仅当两端表都解析成功时才标「可自动裁剪」（否则先修表名，裁剪无从下手）。
                if ((srcCols.size() > 1 || tgtCols.size() > 1) && srcCols.size() != tgtCols.size()) {
                    if (srcKey != null && tgtKey != null) {
                        op.put("_joinColumnCountMismatch", true);
                    }
                    if (se.length() > 0) se.append("；");
                    se.append("复合匹配列数不一致：源 ").append(srcCols.size()).append(" 列 ").append(srcCols)
                      .append(" ≠ 目标 ").append(tgtCols.size()).append(" 列 ").append(tgtCols)
                      .append("（多出的列是误塞进目标主键的属性列，去掉即可）");
                }

                // ③ 列存在性（含复合列逐列校验；表解析不到时跳过，避免重复告警）
                if (srcKey != null) {
                    Set<String> scols = tableColumns.get(srcKey);
                    if (scols != null && !scols.isEmpty()) {
                        List<String> miss = new ArrayList<>();
                        List<String> checkCols = srcCols.size() > 1 ? srcCols : (srcCol1.isEmpty() ? List.of() : List.of(srcCol1));
                        for (String c : checkCols) if (!containsIgnoreCase(scols, c)) miss.add(c);
                        if (!miss.isEmpty()) {
                            if (se.length() > 0) se.append("；");
                            se.append("源列 ").append(miss).append(" 不在源表“").append(srcTable).append("”中");
                        }
                    }
                }
                if (tgtKey != null) {
                    Set<String> tcols = tableColumns.get(tgtKey);
                    if (tcols != null && !tcols.isEmpty()) {
                        List<String> miss = new ArrayList<>();
                        List<String> checkCols = tgtCols.size() > 1 ? tgtCols : (tgtCol1.isEmpty() ? List.of() : List.of(tgtCol1));
                        for (String c : checkCols) if (!containsIgnoreCase(tcols, c)) miss.add(c);
                        if (!miss.isEmpty()) {
                            if (se.length() > 0) se.append("；");
                            se.append("目标列 ").append(miss).append(" 不在目标表“").append(tgtTable).append("”中");
                        }
                    }
                }

                // ④ 目标类归属表漂移：目标类的数据属性都落在同一张表 A，但该对象属性指向表 B → 生成时目标实例 IRI 对不上，必被跳过
                if (tgtKey != null) {
                    String tgtClass = str(op.get("targetClassLabel"));
                    LinkedHashSet<String> clsTables = classTablesFromDataProps.get(tgtClass);
                    if (clsTables != null && clsTables.size() == 1) {
                        String dataTable = clsTables.iterator().next();
                        if (!dataTable.equals(tgtKey)) {
                            if (se.length() > 0) se.append("；");
                            se.append("目标类“").append(tgtClass).append("”的数据属性在表“")
                              .append(tableRealName.getOrDefault(dataTable, dataTable))
                              .append("”，但该对象属性指向表“")
                              .append(tableRealName.getOrDefault(tgtKey, tgtKey))
                              .append("”，可能绑错表");
                        }
                    }
                }

                if (se.length() > 0) {
                    op.put("_joinStructuralError", se.toString());
                }
            }

            if (tgtCols.size() > 1) {
                String ckey = resolveTableKey(str(op.get("targetTableName")), availableKeys, bareNameToKey);
                if (ckey == null) continue;
                String cdsId = tableDsId.get(ckey);
                String crealName = tableRealName.get(ckey);
                String cschema = tableSchema.get(ckey);
                boolean cTgtUnique = true;
                if (cdsId != null && !cdsId.isEmpty()) {
                    try {
                        cTgtUnique = dataSourceService.isColumnGroupUnique(cdsId, cschema, crealName, tgtCols);
                    } catch (Exception e) {
                        cTgtUnique = true; // fail-open，不误伤合法映射
                    }
                }
                if (cTgtUnique) continue; // 复合目标列组合唯一 → 1:1/1:N/N:1 合法，不限制

                String cSrcTable = str(op.get("sourceTableName"));
                String cSrcKey = resolveTableKey(cSrcTable, availableKeys, bareNameToKey);
                boolean cSrcUnique = false;
                if (cSrcKey != null && srcCols.size() > 1) {
                    String cSrcDsId = tableDsId.get(cSrcKey);
                    if (cSrcDsId != null && !cSrcDsId.isEmpty()) {
                        try {
                            cSrcUnique = dataSourceService.isColumnGroupUnique(cSrcDsId, tableSchema.get(cSrcKey),
                                    tableRealName.get(cSrcKey), srcCols);
                        } catch (Exception e) {
                            cSrcUnique = false; // fail-closed：无法确认源列组合唯一，按 N:N 保守
                        }
                    }
                }
                if (cSrcUnique) {
                    op.put("_joinWarning", "复合目标匹配列组合 " + tgtCols + "（表 " + crealName + "）非唯一，但源列组合唯一，属 1:N（线性扇出），不阻断");
                    flagged++;
                    continue;
                }
                op.put("_joinWarning", "复合目标匹配列组合 " + tgtCols + "（表 " + crealName + "）与源列组合 " + srcCols
                        + " 均非唯一，属多对多笛卡尔积膨胀风险，已跳过该关系。");
                op.put("_joinUnsafe", true);
                flagged++;
                log.warn("[对象属性断链] 对象属性 {} -> {} 复合列组合 {} 与 {} 均非唯一(N:N)，跳过",
                        str(op.get("className")), str(op.get("targetClassLabel")), tgtCols, srcCols);
                continue;
            }

            String tgtTable = str(op.get("targetTableName"));
            String tgtCol = str(op.get("targetMatchedColumn"));
            String key = resolveTableKey(tgtTable, availableKeys, bareNameToKey);
            if (key == null || tgtCol.isEmpty()) continue;

            String pk = tablePk.get(key);
            List<String> pkCols = tablePkCols.getOrDefault(key, List.of());
            boolean compositePk = pkCols.size() > 1;
            // 目标列本身是否就是联合主键的其中一列（区别于「表有联合主键，但目标列是另一列非唯一列」）
            boolean targetIsCompositePkCol = compositePk && pkCols.stream().anyMatch(c -> c != null && c.equalsIgnoreCase(tgtCol));
            // 命中主键 → 一定唯一 → 正常（1:1/1:N/N:1），不限制。
            // 仅单列主键可据此直接放行；联合主键的任一单列都不保证唯一，必须落到 isColumnUnique 实查。
            // 单列主键 == 目标匹配列时，Step3 会走 rr:template 模板直连（对象 IRI 用源列值直接构造），免大表 join，
            // 打 _targetColumnIsPk 供洞察分析提示「高效直连、大表也不怕」。
            if (pk != null && !compositePk && pk.equalsIgnoreCase(tgtCol)) {
                op.put("_targetColumnIsPk", true);
                continue;
            }

            // 目标列不在目标表中 → 交给后续列存在性校验处理，这里跳过
            Set<String> cols = tableColumns.get(key);
            if (!cols.isEmpty() && !cols.contains(tgtCol)) continue;

            // 唯一性探测：仅当目标列非唯一时才判定为多对多风险
            boolean unique = true;
            String dsId = tableDsId.get(key);
            String realName = tableRealName.get(key);
            String schema = tableSchema.get(key);
            if (dsId != null && !dsId.isEmpty()) {
                try {
                    unique = dataSourceService.isColumnUnique(dsId, schema, realName, tgtCol);
                } catch (Exception e) {
                    unique = true; // 查询异常 fail-open，不误伤合法映射
                }
            }
            if (unique) {
                // 目标匹配列唯一但非主键（且目标表有单列主键可替换）：合法 1:1/1:N，但 Step3 会走真实
                // rr:joinCondition（无法模板直连），大表 × 大表可能较慢。打标记供洞察分析建议「改用主键触发直连」。
                // 联合主键/无主键时没有单列主键可换，直连本就不适用，不提示。
                if (pk != null && !pk.isEmpty() && !compositePk) {
                    op.put("_targetColumnIsUniqueNonPk", true);
                    op.put("_targetPk", pk);
                }
                continue;
            }

            // 目标列非唯一时，区分两种合法/非法情况：
            //  1) 源列唯一 + 目标列非唯一 = 1:N（一对多），每个源行只扇出到其子行、三元组数线性，不膨胀 → 保留
            //  2) 源列非唯一 + 目标列非唯一 = 真 N:N，join 产生笛卡尔积 → 标记跳过
            // 仅当两端都不唯一时才跳过，避免误伤合法的 1:N / N:1（这两类目标列都是唯一主键，根本走不到这里）。
            String srcTable = str(op.get("sourceTableName"));
            String srcColRaw = str(op.get("sourceMatchedColumn"));
            if (srcColRaw.isEmpty()) srcColRaw = str(op.get("matchedColumn"));
            final String srcCol = srcColRaw;
            boolean srcUnique = false;
            String srcKey = resolveTableKey(srcTable, availableKeys, bareNameToKey);
            if (srcKey != null && !srcCol.isEmpty()) {
                String srcDsId = tableDsId.get(srcKey);
                if (srcDsId != null && !srcDsId.isEmpty()) {
                    try {
                        srcUnique = dataSourceService.isColumnUnique(srcDsId, tableSchema.get(srcKey),
                                tableRealName.get(srcKey), srcCol);
                    } catch (Exception e) {
                        srcUnique = false; // 查询异常 fail-closed：无法确认源列唯一，按 N:N 保守跳过
                    }
                }
            }
            if (srcUnique) {
                String w = "目标匹配列 " + tgtCol + "（表 " + realName + "）非唯一，但源列 " + srcCol + " 唯一，属 1:N 关系（线性扇出），不阻断";
                op.put("_joinWarning", w);
                flagged++;
                log.warn("[Step2 多对多校验] 对象属性 {} -> {} 目标列 {} 非唯一但源列 {} 唯一(1:N)，保留",
                        str(op.get("className")), str(op.get("targetClassLabel")), tgtCol, srcCol);
                continue;
            }

            // 源侧「档案/快照表」特征检测：源列非唯一可能只是因为源表是档案/快照表（同一实体因快照多行重复），并非真 N:N。
            // 信号（任一命中即可）：① 源列是源表联合主键的组成部分（如 asset_no + archive_date）；
            // ② 源表名/列名带档案快照语义（archive/snapshot/history/档案/快照/历史）——不依赖联合主键是否在 schema 声明。
            // 正解都是把源类映射到源列唯一的维度/主数据表，而非档案快照表。
            List<String> srcPkCols = srcKey != null ? tablePkCols.getOrDefault(srcKey, List.of()) : List.of();
            boolean srcColIsPkPart = srcPkCols.size() > 1
                    && srcPkCols.stream().anyMatch(c -> c != null && c.equalsIgnoreCase(srcCol));
            boolean srcSnapshotLike = srcKey != null && isSnapshotLikeTable(srcKey, tableRealName, tableColumns);
            if (srcColIsPkPart || srcSnapshotLike) {
                op.put("_joinSourceCompositePk", true);
            }
            String srcSideHint = (srcColIsPkPart || srcSnapshotLike)
                    ? " 另外，源列 " + srcCol + " 在源表 " + (srcKey != null ? tableRealName.get(srcKey) : srcTable)
                      + " 中因档案快照多行而重复（"
                      + (srcColIsPkPart ? "是联合主键 " + String.join("+", srcPkCols) + " 的组成部分" : "表为档案/快照/历史表")
                      + "，并非真 N:N）——正解是把源类映射到 " + srcCol + " 唯一的维度/主数据表，而非档案快照表。"
                    : "";

            String warning;
            if (compositePk && targetIsCompositePkCol) {
                warning = "目标匹配列 " + tgtCol + "（表 " + realName + "）是联合主键（" + String.join("+", pkCols)
                        + "）的其中一列，单列本身不唯一，且源列 " + srcCol + "（表 "
                        + (srcKey != null ? tableRealName.get(srcKey) : srcTable)
                        + "）也非唯一。联合主键应改用复合匹配列整组 join：targetMatchedColumns=["
                        + String.join(",", pkCols) + "]（完整复合主键）、sourceMatchedColumns=对应复合外键列，整组唯一即为合法 1:N，无需跳过。" + srcSideHint;
            } else if (compositePk) {
                warning = "目标匹配列 " + tgtCol + "（表 " + realName + "）非唯一，且源列 " + srcCol + "（表 "
                        + (srcKey != null ? tableRealName.get(srcKey) : srcTable)
                        + "）也非唯一。该表主键是联合主键 " + String.join("+", pkCols)
                        + "，应改用联合主键整组：targetMatchedColumns=[" + String.join(",", pkCols) + "]。" + srcSideHint;
            } else {
                warning = "目标匹配列 " + tgtCol + "（表 " + realName + "）非唯一，且源列 " + srcCol
                        + "（表 " + (srcKey != null ? tableRealName.get(srcKey) : srcTable) + "）也非唯一，属多对多笛卡尔积膨胀风险"
                        + (pk != null && !pk.isEmpty() ? "，建议改用主键 " + pk : "") + srcSideHint;
            }
            op.put("_joinWarning", warning);
            op.put("_joinUnsafe", true); // Step3 生成 RML 时据此跳过该 join，避免 N:N 笛卡尔积拖死引擎
            if (compositePk) {
                // 目标表是联合主键、单列不唯一：正解是改用整组复合 join，而非换单列。
                // 洞察报告据此提示把「目标表关联列」填成完整联合主键。
                op.put("_joinCompositeSuggest", true);
            }
            if (!compositePk && pk != null && !pk.isEmpty()) {
                op.put("_suggestedTargetColumn", pk);
            }
            flagged++;
            log.warn("[Step2 多对多校验] 对象属性 {} -> {} 目标列 {} 非唯一且源列 {} 非唯一(N:N): {}",
                    str(op.get("className")), str(op.get("targetClassLabel")), tgtCol, srcCol, warning);
        }
        if (flagged > 0) {
            log.warn("[Step2 多对多校验] 共标记 {} 条存在多对多风险的对象属性映射", flagged);
        }

        // —— join 字段值域匹配率标注（与 Step3 值域精确复核同口径）：源列随机采样 + 目标列精确全表 IN 命中，
        // 覆盖率 = 命中数 / 源列采样数，就地写 _valueDomainRatio 供 analyzeObjectMappings 读成洞察报告问题。
        // 不用「两列采样交集」，避免顺序采样在大表外键→主键下的假阴性（把合法关系误报为值域 0%）。
        // 复合 join 逐列检测取最小覆盖率；仅源/目标列名不同才检测（同名同列多为自关联父子层级）。
        for (Map<String, Object> op : opMappings) {
            op.remove("_valueDomainRatio");
            String srcTable = str(op.get("sourceTableName"));
            String tgtTable = str(op.get("targetTableName"));
            List<String> srcCols = strList(op.get("sourceMatchedColumns"));
            List<String> tgtCols = strList(op.get("targetMatchedColumns"));

            List<String> srcPairs = new ArrayList<>();
            List<String> tgtPairs = new ArrayList<>();
            if (srcCols.size() > 1 && tgtCols.size() == srcCols.size()) {
                srcPairs = srcCols;
                tgtPairs = tgtCols;
            } else {
                String srcCol = str(op.get("sourceMatchedColumn"));
                if (srcCol.isEmpty()) srcCol = str(op.get("matchedColumn"));
                String tgtCol = str(op.get("targetMatchedColumn"));
                if (srcCol.isEmpty() || tgtCol.isEmpty()) continue;
                srcPairs.add(srcCol);
                tgtPairs.add(tgtCol);
            }

            String srcKey = resolveTableKey(srcTable, availableKeys, bareNameToKey);
            String tgtKey = resolveTableKey(tgtTable, availableKeys, bareNameToKey);
            if (srcKey == null || tgtKey == null) continue;
            String srcDsId = tableDsId.get(srcKey);
            String tgtDsId = tableDsId.get(tgtKey);
            if (srcDsId == null || srcDsId.isEmpty() || tgtDsId == null || tgtDsId.isEmpty()) continue;

            double minRatio = 1.0;
            boolean computed = false;
            for (int i = 0; i < srcPairs.size(); i++) {
                String srcCol = srcPairs.get(i);
                String tgtCol = tgtPairs.get(i);
                if (srcCol.isEmpty() || tgtCol.isEmpty() || srcCol.equalsIgnoreCase(tgtCol)) continue;
                try {
                    // Step2 是每条对象属性的高频预检：源列用 DISTINCT 采样（快，避免 ORDER BY RAND 全表排序），
                    // 目标列精确全表 IN 命中（countMatchingValues）——消除顺序采样在大表外键→主键下的假阴性。
                    // Step3 真正决定跳过时才用随机采样（低频，sampleColumnValuesRandom）。
                    List<String> srcVals = dataSourceService.sampleColumnValues(srcDsId, tableSchema.get(srcKey),
                            tableRealName.get(srcKey), srcCol, 100);
                    if (srcVals.isEmpty()) continue;
                    int matched = dataSourceService.countMatchingValues(tgtDsId, tableSchema.get(tgtKey),
                            tableRealName.get(tgtKey), tgtCol, srcVals);
                    minRatio = Math.min(minRatio, (double) matched / srcVals.size());
                    computed = true;
                } catch (Exception e) {
                    log.warn("[Step2 值域匹配率] {} -> {} {}.{} = {}.{} 采样失败: {}",
                            str(op.get("className")), str(op.get("targetClassLabel")),
                            srcTable, srcCol, tgtTable, tgtCol, e.getMessage());
                }
            }
            if (computed) op.put("_valueDomainRatio", minRatio);
        }
    }

    /**
     * 从完整 IRI 中提取短名（# 之后或最后 / 之后的部分）
     */
    private String extractShortName(String iri, String nsSharp, String nsSlash) {
        if (iri == null || iri.isEmpty()) return null;
        if (iri.contains("#")) {
            return iri.substring(iri.lastIndexOf('#') + 1);
        }
        if (iri.contains("/")) {
            return iri.substring(iri.lastIndexOf('/') + 1);
        }
        return iri;
    }

    /**
     * 从 map 中获取第一个存在的字符串值
     */
    private String getStr(Map<String, Object> map, String... keys) {
        for (String key : keys) {
            Object val = map.get(key);
            if (val instanceof String s && !s.isBlank()) return s;
            if (val instanceof Number n) return n.toString();
        }
        return "";
    }

    /**
     * 从 map 中解析置信度（0-10 整数或 0-1 浮点数）
     */
    private int parseConf(Map<String, Object> map, int defaultVal) {
        Object val = map.get("confidence");
        if (val == null) { val = map.get("score"); }
        if (val == null) { val = map.get("conf"); }
        if (val instanceof Number n) {
            double d = n.doubleValue();
            if (d <= 1.0 && d > 0) return (int) Math.round(d * 10);
            return Math.max(0, Math.min(10, (int) d));
        }
        return defaultVal;
    }

    private String getBaseUri(String ontologyId) {
        try {
            // 优先从 ttlPath 读取原始TTL（包含正确的命名空间）
            Ontology ontology = ontologyService.getById(ontologyId);
            String ttl = getTtlContent(ontology);
            if (ttl != null && !ttl.isBlank()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("@prefix\\s*:\\s*<([^>]+)>").matcher(ttl);
                if (m.find()) {
                    return m.group(1);
                }
            }
            // 回退到OWL导出器
            ttl = ontologyService.exportOntology(ontologyId, "ttl");
            if (ttl != null && !ttl.isBlank()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("@prefix\\s*:\\s*<([^>]+)>").matcher(ttl);
                if (m.find()) {
                    return m.group(1);
                }
            }
        } catch (Exception e) {
            log.warn("从TTL提取base URI失败，使用默认值", e);
        }
        return "http://ontomind.com/ontology/" + ontologyId + "#";
    }

    /**
     * 构建类-表映射提示，告知 LLM 当前有哪些本体类和数据库表可供映射。
     * 多个类可以映射到同一张表（N:1），不同类从表中提取不同的业务列子集。
     */
    private String buildClassTableMappingHint(String ontologyId, List<String> datasourceIds) {
        return buildClassTableMappingHint(ontologyId, datasourceIds, Set.of());
    }

    private String buildClassTableMappingHint(String ontologyId, List<String> datasourceIds, Set<String> selectedTables) {
        if (datasourceIds == null || datasourceIds.isEmpty()) {
            return buildClassTableMappingHint(ontologyId, (Map<String, Object>) null, selectedTables);
        }
        return buildClassTableMappingHint(ontologyId, getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables), selectedTables);
    }

    /**
     * 基于已聚合好的 dsInfo（含 tables）构建类-表映射提示，避免调用方重复拉取数据源信息。
     */
    private String buildClassTableMappingHint(String ontologyId, Map<String, Object> dsInfo, Set<String> selectedTables) {
        try {
            List<ObjectType> classes = ontologyService.listObjectTypes(ontologyId);
            List<String> classNames = new ArrayList<>();
            for (ObjectType cls : classes) {
                String label = cls.getLabel();
                classNames.add((label != null && !label.isBlank()) ? label : cls.getIri());
            }

            boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();
            List<String> tableKeys = new ArrayList<>();
            if (dsInfo != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());
                for (Map<String, Object> t : tables) {
                    String key = tableKey(t);
                    // 如果有选定的表范围，仅加入选中的表
                    if (hasSelection && !selectedTables.contains(key)) {
                        continue;
                    }
                    tableKeys.add(key);
                }
            }

            Map<String, Object> hint = new java.util.LinkedHashMap<>();
            hint.put("classes", classNames);
            hint.put("tables", tableKeys);
            hint.put("note", "多个类可以映射到同一张表，不同类从同一张表中提取不同的业务列子集。关联键列（如外键account_no）必须在所有关联类的dataPropertyMappings中出现。请为每个类分别输出其数据属性映射。");
            return objectMapper.writeValueAsString(hint);
        } catch (Exception e) {
            log.warn("构建类-表映射提示失败: {}", e.getMessage());
            return "{}";
        }
    }

    private String callAgentLlm(String prompt, String modelId) {
        try {
            // 去 Agent 服务化：直接调用模型供应商的 /chat/completions，不再经知识服务转发
            List<ModelProvider> providers = modelConfigService.findActiveProviders();
            if (providers == null || providers.isEmpty()) {
                log.warn("调用大模型失败: 未配置大模型供应商");
                return "{}";
            }
            ModelProvider provider = providers.get(0);
            String apiUrl = normalizeApiUrl(provider.getApiUrl());
            String type = provider.getType().name();

            String chatUrl;
            if (apiUrl.contains("/chat/completions")) {
                chatUrl = apiUrl;
            } else if ("DEEPSEEK".equalsIgnoreCase(type)) {
                chatUrl = apiUrl + "/chat/completions";
            } else if ("QWEN".equalsIgnoreCase(type)) {
                chatUrl = apiUrl + "/services/aigc/text-generation/generation";
            } else {
                chatUrl = apiUrl + "/chat/completions";
            }

            String resolvedModelId = (modelId != null && !modelId.isBlank()) ? modelId : "default";
            Integer maxTokens = null;
            Double temperature = null;
            ModelConfig modelConfig = modelConfigService.findModelConfig(provider.getId(), resolvedModelId);
            if (modelConfig != null) {
                if (modelConfig.getMaxTokens() != null) maxTokens = modelConfig.getMaxTokens();
                if (modelConfig.getTemperature() != null) temperature = modelConfig.getTemperature();
            }
            // 未配置 max_tokens 时回退到宽松默认值，避免模型默认值过小（如 4096）截断长映射 JSON
            maxTokens = resolveMaxTokens(maxTokens);

            Map<String, Object> requestBody = new java.util.LinkedHashMap<>();
            requestBody.put("model", resolvedModelId);
            requestBody.put("messages", List.of(Map.of("role", "user", "content", prompt)));
            if (temperature != null) requestBody.put("temperature", temperature);
            if (maxTokens != null) requestBody.put("max_tokens", maxTokens);
            // 思考开关 + 强度：映射是结构化提取任务，未显式配置强度时默认用 low，避免 GLM/Kimi 推理模型吃光预算截断正文 JSON
            String reasoningEffort = (modelConfig != null && modelConfig.getReasoningEffort() != null
                    && !modelConfig.getReasoningEffort().isBlank()) ? modelConfig.getReasoningEffort() : "low";
            ReasoningConfigUtil.apply(requestBody, provider.getType(),
                    modelConfig == null ? null : modelConfig.getThinkingEnabled(), reasoningEffort);
            log.info("LLM映射请求: model={}, provider={}, maxTokens={}, reasoningEffort={}",
                    resolvedModelId, type, maxTokens, reasoningEffort);

            java.net.http.HttpRequest.Builder reqBuilder = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(chatUrl))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(300));
            if (provider.getApiKey() != null && !provider.getApiKey().isEmpty()) {
                reqBuilder.header("Authorization", provider.authHeaderValue());
            }
            reqBuilder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                    objectMapper.writeValueAsString(requestBody)));

            java.net.http.HttpResponse<String> response = LlmHttpClientFactory.clientFor(provider.getIgnoreSslErrors())
                    .send(reqBuilder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            Map<String, Object> responseMap = objectMapper.readValue(response.body(), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> choices = (List<Map<String, Object>>) responseMap.get("choices");
            if (choices != null && !choices.isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> message = (Map<String, Object>) choices.get(0).get("message");
                String content = (String) message.get("content");
                if (content != null) {
                    return THINK_PATTERN.matcher(content).replaceAll("").trim();
                }
            }
            return "{}";
        } catch (Exception e) {
            log.error("调用大模型失败", e);
            return "{}";
        }
    }

    @Override
    @Transactional
    public Map<String, Object> savePipelineMapping(String taskId, Map<String, Object> mapping) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        try {
            // 本体属性知识（TTL 读一次，供数据/对象属性两个 filter 复用）
            OntologyProps props = loadOntologyProps(task.getOntologyId());
            if (mapping.containsKey("dataPropertyMappings")) {
                String dpJson = objectMapper.writeValueAsString(mapping.get("dataPropertyMappings"));
                Set<String> selectedTables = getSelectedTables(task);
                // 数据源结构只拉一次：既用于补全 tableName/column，也用于类归属校验的「列是否真实存在」判断
                Map<String, Object> dsInfo = null;
                try {
                    List<String> dsIds = resolveDatasourceIds(task);
                    if (!dsIds.isEmpty()) dsInfo = getDataSourceInfoMultipleFiltered(dsIds, selectedTables);
                } catch (Exception e) {
                    log.warn("[Step2] 读取数据源信息失败，类归属校验跳过列存在性检查: {}", e.getMessage());
                }
                String enriched = enrichDataPropMappingWithTableName(dpJson, dsInfo, selectedTables);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> enrichedList = objectMapper.readValue(enriched, List.class);
                boolean dpChanged = resolveMappingPropertyIris(enrichedList, task.getOntologyId()) > 0;
                MappingFilterReport filterReport = new MappingFilterReport();
                // 剔除本体 TTL 未声明的数据属性，与生成路径口径一致
                if (filterInventedDataProperties(enrichedList, props, filterReport) > 0) dpChanged = true;
                // 仅按 rdfs:domain 修正属性误挂到其它类（不再依据 SWRL 规则 head 剔除真实源列）
                if (alignDataPropertyClassOwnership(enrichedList, props, buildColumnsByTable(dsInfo), filterReport) > 0) dpChanged = true;
                // 剔除找不到目标表/列的映射，避免展示无法实例化的空类/坏映射
                if (dropMappingsWithoutTableOrColumn(enrichedList, dsInfo, filterReport) > 0) dpChanged = true;
                // 日期时间类属性以本体 rdfs:range 为准
                if (applyTemporalOntologyDataTypes(enrichedList, props.dataTypes) > 0) dpChanged = true;
                // 保存落库前同样补齐规则 body 依赖属性（用户手工删行/过滤误删后仍能自愈）
                if (autoFillMissingRuleBodyMappings(
                        getTtlContentWithFallback(task.getOntologyId()), enrichedList, dsInfo) > 0) {
                    dpChanged = true;
                }
                if (dpChanged) {
                    enriched = objectMapper.writeValueAsString(enrichedList);
                }
                task.setTableClassMapping(enriched);
                // 与已有汇总合并：保存/导入通常收到的是已过滤列表，保留生成阶段的清理记录
                task.setMappingFilterReport(mergeFilterReport(task.getMappingFilterReport(), filterReport));
            }
            if (mapping.containsKey("objectPropertyMappings")) {
                Object opObj = mapping.get("objectPropertyMappings");
                if (opObj instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> opList = (List<Map<String, Object>>) opObj;
                    resolveObjectPropertyIris(opList, task.getOntologyId());
                    // 剔除本体 TTL 未声明的对象属性，与生成路径口径一致
                    filterInventedObjectProperties(opList, props);
                }
                // 重新校验 join 唯一性，刷新 _joinUnsafe 标记：防止用户手工修正目标列后残留旧标记（或旧标记丢失）导致误跳过/漏跳过
                try {
                    List<String> dsIds = resolveDatasourceIds(task);
                    Map<String, Object> dsInfo = dsIds.isEmpty() ? null : getDataSourceInfoMultipleFiltered(dsIds, getSelectedTables(task));
                    validateObjectPropertyJoins(mapping, dsInfo);
                } catch (Exception e) {
                    log.warn("保存映射时重新校验对象属性 join 失败: {}", e.getMessage());
                }
                task.setPreviewInfo(objectMapper.writeValueAsString(mapping.get("objectPropertyMappings")));
            }
            if (mapping.containsKey("tableJoinKeys")) {
                task.setTableJoinKeys(objectMapper.writeValueAsString(mapping.get("tableJoinKeys")));
            }
            // 只在状态未到 PREVIEWING 时才推进，避免覆盖已加载/已完成的后续状态
            boolean isBeforePreviewing = task.getStatus() == InstantiationTask.TaskStatus.DRAFT
                    || task.getStatus() == InstantiationTask.TaskStatus.MAPPING
                    || task.getStatus() == null;
            if (isBeforePreviewing) {
                task.setStatus(InstantiationTask.TaskStatus.PREVIEWING);
            }
            taskRepository.save(task);
        } catch (JsonProcessingException e) {
            throw new BusinessException("保存映射失败: " + e.getMessage());
        }

        return Map.of("saved", true);
    }

    @Override
    public Map<String, Object> analyzePipelineMapping(String taskId, Map<String, Object> mapping) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        // 1. 本体类 / 属性知识库（用于判定 IRI 是否真实存在）
        Set<String> classIriSet = new HashSet<>();
        Set<String> classLocalSet = new HashSet<>();
        Set<String> classLabelSet = new HashSet<>();
        Set<String> propIriSet = new HashSet<>();
        Set<String> propLocalSet = new HashSet<>();
        Set<String> propLabelSet = new HashSet<>();
        String ontologyId = task.getOntologyId();
        collectOntologyIriKnowledge(ontologyId,
                classIriSet, classLocalSet, classLabelSet,
                propIriSet, propLocalSet, propLabelSet);

        // 1.6 属性「列名后缀」索引：本体的数据属性 IRI 常形如 :表名__列名，按「列名」后缀建索引，
        // 供下方判定 LLM 用「类名__列名」（如 CashRemittanceRecord__cash_chk_rec_id）自拼的 IRI
        // 是否其实对应本体已有属性，避免把「前缀用错（类名 vs 表名）」误报为「属性 IRI 不在本体中」。
        Map<String, List<String>> propColumnSuffixToIris = new LinkedHashMap<>();
        for (String iri : propIriSet) {
            String local = localNameOf(iri);
            int idx = local.lastIndexOf("__");
            if (idx > 0 && idx < local.length() - 1) {
                propColumnSuffixToIris.computeIfAbsent(local.substring(idx + 2).toLowerCase(),
                        k -> new ArrayList<>()).add(local);
            }
        }

        // 2. 数据源表结构（列存在性校验）+ 对象属性 join 唯一性校验（多对多/N:N 探测），共用一次 dsInfo
        Map<String, Set<String>> tableColumns = new LinkedHashMap<>();
        Set<String> availableKeys = new LinkedHashSet<>();
        Map<String, String> bareNameToKey = new LinkedHashMap<>();
        Map<String, Object> dsInfo = null;
        try {
            List<String> dsIds = resolveDatasourceIds(task);
            if (!dsIds.isEmpty()) {
                dsInfo = getDataSourceInfoMultipleFiltered(dsIds, getSelectedTables(task));
            }
        } catch (Exception e) {
            log.warn("映射洞察分析: 读取数据源信息失败: {}", e.getMessage());
        }
        if (dsInfo != null) {
            Object tablesObj = dsInfo.get("tables");
            if (tablesObj instanceof List) {
                for (Object t : (List<?>) tablesObj) {
                    if (!(t instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> tm = (Map<String, Object>) t;
                    String key = tableKey(tm);
                    if (key.isEmpty()) continue;
                    String realName = str(tm.get("tableName")).isEmpty() ? str(tm.get("name")) : str(tm.get("tableName"));
                    bareNameToKey.putIfAbsent(realName.isEmpty() ? key : realName, key);
                    availableKeys.add(key);
                    Set<String> cols = new LinkedHashSet<>();
                    Object colsObj = tm.get("columns");
                    if (colsObj instanceof List) {
                        for (Object co : (List<?>) colsObj) {
                            if (co instanceof Map) {
                                String cn = str(((Map<String, Object>) co).get("name"));
                                if (!cn.isEmpty()) cols.add(cn);
                            }
                        }
                    }
                    tableColumns.put(key, cols);
                }
            }
        }

        // 3. 多对多/N:N 探测：就地打 _joinUnsafe/_joinWarning 标记，供 analyzeObjectMappings 读取
        try {
            validateObjectPropertyJoins(mapping, dsInfo);
        } catch (Exception e) {
            log.warn("映射洞察分析: 多对多校验失败: {}", e.getMessage());
        }

        // 4. 逐条分析并汇总问题
        List<Map<String, Object>> dpList = readList(mapping.get("dataPropertyMappings"));
        List<Map<String, Object>> opList = readList(mapping.get("objectPropertyMappings"));
        List<Map<String, Object>> issues = new ArrayList<>();
        analyzeDataMappings(dpList,
                classIriSet, classLocalSet, classLabelSet,
                propIriSet, propLocalSet, propLabelSet, propColumnSuffixToIris,
                tableColumns, availableKeys, bareNameToKey, issues);
        analyzeObjectMappings(opList, ontologyId,
                classIriSet, classLocalSet, classLabelSet,
                propIriSet, propLocalSet, propLabelSet, propColumnSuffixToIris, issues);

        // 5. 跨表关联键缺失探测：同一类的数据属性来自多张表时，若未填关联键，实例化会按行序错误合并
        analyzeCrossTableJoinKeys(dpList, readList(mapping.get("tableJoinKeys")), issues);

        // 6. 本体声明但未映射的数据属性：区分「由 SWRL 规则赋值（正常）」与「真实缺失」
        try {
            analyzeUnmappedDataProperties(dpList, ontologyId, issues);
        } catch (Exception e) {
            log.warn("映射洞察分析: 未映射数据属性探测失败: {}", e.getMessage());
        }

        int error = 0, warn = 0, info = 0;
        for (Map<String, Object> is : issues) {
            String sev = str(is.get("severity"));
            if ("error".equals(sev)) error++;
            else if ("warning".equals(sev)) warn++;
            else info++;
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("dataPropertyCount", dpList.size());
        summary.put("objectPropertyCount", opList.size());
        summary.put("classCount", classIriSet.size());
        summary.put("issueCount", issues.size());
        summary.put("errorCount", error);
        summary.put("warningCount", warn);
        summary.put("infoCount", info);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("summary", summary);
        report.put("issues", issues);
        report.put("filterSummary", parseFilterSummary(task.getMappingFilterReport()));
        return report;
    }

    @Override
    public Map<String, Object> autoFixPipelineMapping(String taskId, Map<String, Object> mapping) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        List<Map<String, Object>> opList = readList(mapping.get("objectPropertyMappings"));
        List<Map<String, Object>> fixes = new ArrayList<>();

        // 数据属性侧一并对齐（老任务点「自动修复」即可套用：编造属性 / SWRL 推导 / 类归属 / 时间类型）
        List<Map<String, Object>> dpList = readList(mapping.get("dataPropertyMappings"));
        boolean hadDataMappings = !dpList.isEmpty();
        int dataFixed = 0;
        MappingFilterReport filterReport = new MappingFilterReport();
        if (!dpList.isEmpty()) {
            try {
                OntologyProps props = loadOntologyProps(task.getOntologyId());
                // 列存在性用于类归属校验（真实列 → 保留映射，与生成/保存路径同口径）
                Map<String, Set<String>> columnsByTable = null;
                try {
                    List<String> dsIds = resolveDatasourceIds(task);
                    if (!dsIds.isEmpty()) {
                        columnsByTable = buildColumnsByTable(
                                getDataSourceInfoMultipleFiltered(dsIds, getSelectedTables(task)));
                    }
                } catch (Exception e) {
                    log.warn("[Step2 自动修复] 读取数据源信息失败，类归属校验跳过列存在性检查: {}", e.getMessage());
                }
                dataFixed += resolveMappingPropertyIris(dpList, task.getOntologyId());
                dataFixed += filterInventedDataProperties(dpList, props, filterReport);
                // 仅按 rdfs:domain 修正类归属（不再依据 SWRL 规则 head 剔除真实源列）
                dataFixed += alignDataPropertyClassOwnership(dpList, props, columnsByTable, filterReport);
                dataFixed += applyTemporalOntologyDataTypes(dpList, props.dataTypes);
            } catch (Exception e) {
                log.warn("自动修复数据属性映射失败: {}", e.getMessage());
            }
        }

        Map<String, Object> dsInfo = null;
        try {
            List<String> dsIds = resolveDatasourceIds(task);
            if (!dsIds.isEmpty()) {
                dsInfo = getDataSourceInfoMultipleFiltered(dsIds, getSelectedTables(task));
            }
        } catch (Exception e) {
            log.warn("自动修复 join 配对: 读取数据源信息失败: {}", e.getMessage());
        }

        // 数据属性侧：剔除找不到目标表/列的映射（老任务一键清理）
        if (dsInfo != null && !dpList.isEmpty()) {
            dataFixed += dropMappingsWithoutTableOrColumn(dpList, dsInfo, filterReport);
        }
        // 自动修复不保存映射本身（由前端随后 save），但把清理汇总落库，供洞察报告读取
        String mergedFilterReport = mergeFilterReport(task.getMappingFilterReport(), filterReport);
        if (mergedFilterReport != null && !mergedFilterReport.equals(task.getMappingFilterReport())) {
            try {
                taskRepository.updateMappingFilterReport(taskId, mergedFilterReport);
            } catch (Exception e) {
                log.warn("保存映射过滤汇总失败: {}", e.getMessage());
            }
        }

        if (dsInfo != null && !opList.isEmpty()) {
            // 目标表配置了复合主键时，先把单列 join 补全为整组复合键（老映射也能一键对齐）
            alignObjectPropertyJoinsToCompositePk(mapping, dsInfo);
            // 先跑一次 join 校验，拿到新鲜的 _joinUnsafe/_joinWarning/_suggestedTargetColumn/_valueDomainRatio
            try {
                validateObjectPropertyJoins(mapping, dsInfo);
            } catch (Exception e) {
                log.warn("自动修复前校验 join 失败: {}", e.getMessage());
            }
            autoFixJoinColumns(opList, dsInfo, fixes);
            // 修复后重跑校验，刷新 _joinUnsafe/_joinWarning/_valueDomainRatio（针对新目标列）
            try {
                validateObjectPropertyJoins(mapping, dsInfo);
            } catch (Exception e) {
                log.warn("自动修复后重新校验 join 失败: {}", e.getMessage());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dataPropertyMappings", hadDataMappings ? dpList : mapping.get("dataPropertyMappings"));
        result.put("dataFixedCount", dataFixed);
        result.put("filterSummary", parseFilterSummary(mergedFilterReport));
        result.put("objectPropertyMappings", opList);
        result.put("fixes", fixes);
        result.put("fixedCount", fixes.size());
        return result;
    }

    /** 自动修复对象属性 join 的目标列：覆盖值域不匹配（单列+复合逐列）与 N:N（改用建议主键）。 */
    private void autoFixJoinColumns(List<Map<String, Object>> opMappings, Map<String, Object> dsInfo,
                                    List<Map<String, Object>> fixes) {
        Object tablesObj = dsInfo.get("tables");
        if (!(tablesObj instanceof List)) return;
        List<Map<String, Object>> allTables = (List<Map<String, Object>>) tablesObj;
        if (allTables.isEmpty()) return;

        List<String> allKeys = new ArrayList<>();
        Map<String, String> bareNameToKey = new LinkedHashMap<>();
        Map<String, String> tableDsId = new LinkedHashMap<>();
        Map<String, String> tableRealName = new LinkedHashMap<>();
        Map<String, String> tableSchema = new LinkedHashMap<>();
        Map<String, Set<String>> tableColumns = new LinkedHashMap<>();
        for (Map<String, Object> t : allTables) {
            String key = tableKey(t);
            if (key.isEmpty()) continue;
            String realName = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
            String schema = str(t.get("schema"));
            String dsId = str(t.get("datasourceId"));
            Set<String> cols = new LinkedHashSet<>();
            Object colsObj = t.get("columns");
            if (colsObj instanceof List) {
                for (Object co : (List<?>) colsObj) {
                    if (co instanceof Map) {
                        String cn = str(((Map<String, Object>) co).get("name"));
                        if (!cn.isEmpty()) cols.add(cn);
                    }
                }
            }
            allKeys.add(key);
            bareNameToKey.putIfAbsent(realName.isEmpty() ? key : realName, key);
            tableDsId.put(key, dsId);
            tableRealName.put(key, realName);
            tableSchema.put(key, schema.isEmpty() ? null : schema);
            tableColumns.put(key, cols);
        }
        Set<String> availableKeys = new LinkedHashSet<>(allKeys);

        for (Map<String, Object> op : opMappings) {
            String srcTable = str(op.get("sourceTableName"));
            String tgtTable = str(op.get("targetTableName"));
            String srcKey = resolveTableKey(srcTable, availableKeys, bareNameToKey);
            String tgtKey = resolveTableKey(tgtTable, availableKeys, bareNameToKey);
            if (srcKey == null || tgtKey == null) continue;
            String srcDsId = tableDsId.get(srcKey);
            String tgtDsId = tableDsId.get(tgtKey);
            if (srcDsId == null || srcDsId.isEmpty() || tgtDsId == null || tgtDsId.isEmpty()) continue;
            Set<String> tgtCols = tableColumns.get(tgtKey);
            if (tgtCols == null || tgtCols.isEmpty()) continue;

            String srcSchema = tableSchema.get(srcKey);
            String srcReal = tableRealName.get(srcKey);
            String tgtSchema = tableSchema.get(tgtKey);
            String tgtReal = tableRealName.get(tgtKey);

            List<String> srcCols = strList(op.get("sourceMatchedColumns"));
            List<String> tgtColsList = strList(op.get("targetMatchedColumns"));
            String suggestedPk = str(op.get("_suggestedTargetColumn"));

            // 复合键列数不一致：把较长一侧裁剪到较短一侧（多出的列是 LLM 误塞进「目标主键」的属性列，非 join 键）。
            // 仅当两侧前 n 列逐列同名（忽略大小写）才裁剪，避免列顺序错乱时误删正确的 join 列。
            if ((srcCols.size() > 1 || tgtColsList.size() > 1) && srcCols.size() != tgtColsList.size()) {
                int n = Math.min(srcCols.size(), tgtColsList.size());
                if (n > 1) {
                    List<String> trimmedSrc = srcCols.subList(0, n);
                    List<String> trimmedTgt = tgtColsList.subList(0, n);
                    boolean namesMatch = true;
                    for (int i = 0; i < n; i++) {
                        if (!trimmedSrc.get(i).equalsIgnoreCase(trimmedTgt.get(i))) { namesMatch = false; break; }
                    }
                    if (namesMatch) {
                        op.put("sourceMatchedColumns", new ArrayList<>(trimmedSrc));
                        op.put("targetMatchedColumns", new ArrayList<>(trimmedTgt));
                        if (!trimmedSrc.isEmpty()) op.put("sourceMatchedColumn", trimmedSrc.get(0));
                        if (!trimmedTgt.isEmpty()) op.put("targetMatchedColumn", trimmedTgt.get(0));
                        fixes.add(fixMap(op, String.join("+", srcCols), String.join("+", tgtColsList), String.join("+", trimmedTgt)));
                        log.info("[Step2 自动修复(复合列数)] {} -> {} 目标列 {} 裁剪为 {}",
                                str(op.get("className")), str(op.get("targetClassLabel")), tgtColsList, trimmedTgt);
                    }
                }
            } else if (srcCols.size() > 1 && tgtColsList.size() == srcCols.size()) {
                // 复合 join：逐列修复值域不匹配，保留联合键结构
                List<String> newTgt = new ArrayList<>(tgtColsList);
                boolean changed = false;
                for (int i = 0; i < srcCols.size(); i++) {
                    String srcC = srcCols.get(i);
                    String tgtC = tgtColsList.get(i);
                    if (srcC.isEmpty() || tgtC.isEmpty()) continue;
                    String repl = bestReplacementColumn(srcDsId, srcSchema, srcReal, srcC,
                            tgtDsId, tgtSchema, tgtReal, tgtCols, tgtC, null);
                    if (repl != null) {
                        newTgt.set(i, repl);
                        changed = true;
                        fixes.add(fixMap(op, srcC, tgtC, repl));
                        log.info("[Step2 自动修复(复合)] {} -> {} 第{}列 {} → {}",
                                str(op.get("className")), str(op.get("targetClassLabel")), i + 1, tgtC, repl);
                    }
                }
                if (changed) {
                    op.put("targetMatchedColumns", newTgt);
                    if (!newTgt.isEmpty()) op.put("targetMatchedColumn", newTgt.get(0));
                }
            } else {
                // 单列 join（含 N:N 修复：改用建议主键）
                String srcCol = str(op.get("sourceMatchedColumn"));
                if (srcCol.isEmpty()) srcCol = str(op.get("matchedColumn"));
                String tgtCol = str(op.get("targetMatchedColumn"));
                if (srcCol.isEmpty() || tgtCol.isEmpty()) continue;
                String repl = bestReplacementColumn(srcDsId, srcSchema, srcReal, srcCol,
                        tgtDsId, tgtSchema, tgtReal, tgtCols, tgtCol, suggestedPk);
                if (repl != null) {
                    op.put("targetMatchedColumn", repl);
                    fixes.add(fixMap(op, srcCol, tgtCol, repl));
                    log.info("[Step2 自动修复] {} -> {} 目标列 {} → {}",
                            str(op.get("className")), str(op.get("targetClassLabel")), tgtCol, repl);
                }
            }
        }
    }

    /** 为源列在目标表中找最佳目标列；返回 null 表示无需/无法修复。 */
    private String bestReplacementColumn(String srcDsId, String srcSchema, String srcReal, String srcCol,
            String tgtDsId, String tgtSchema, String tgtReal, Set<String> tgtCols, String curCol, String suggestedPk) {
        List<String> srcVals;
        try {
            srcVals = dataSourceService.sampleColumnValues(srcDsId, srcSchema, srcReal, srcCol, 100);
        } catch (Exception e) {
            return null;
        }
        if (srcVals.isEmpty()) return null;

        double curOverlap = overlapRatio(tgtDsId, tgtSchema, tgtReal, curCol, srcVals);

        // N:N 且已建议主键：仅当主键与源列值域重合(>=0.3)才改用主键，避免把业务外键接到无关联的代理主键上
        if (suggestedPk != null && !suggestedPk.isEmpty() && !suggestedPk.equalsIgnoreCase(curCol)) {
            double pkOverlap = overlapRatio(tgtDsId, tgtSchema, tgtReal, suggestedPk, srcVals);
            if (pkOverlap >= 0.3) return suggestedPk;
        }

        // 当前列值域已正确（>=0.5），无需换
        if (curOverlap >= 0.5) return null;

        // 值域不匹配：先在同名列+键类列中找最高重合候选（省查询），命中低再回退全列兜底
        String bestCol = null;
        double bestOverlap = 0;
        for (String cand : tgtCols) {
            if (cand.equalsIgnoreCase(curCol)) continue;
            if (!cand.equalsIgnoreCase(srcCol) && !looksLikeKeyColumn(cand)) continue;
            double ov = overlapRatio(tgtDsId, tgtSchema, tgtReal, cand, srcVals);
            if (ov > bestOverlap) {
                bestOverlap = ov;
                bestCol = cand;
            }
        }
        if (bestOverlap < 0.5) {
            for (String cand : tgtCols) {
                if (cand.equalsIgnoreCase(curCol)) continue;
                if (cand.equalsIgnoreCase(srcCol) || looksLikeKeyColumn(cand)) continue; // 第一遍已查
                double ov = overlapRatio(tgtDsId, tgtSchema, tgtReal, cand, srcVals);
                if (ov > bestOverlap) {
                    bestOverlap = ov;
                    bestCol = cand;
                }
            }
        }
        if (bestCol == null) return null;
        if (bestOverlap >= 0.5 || (bestOverlap >= 0.3 && curOverlap < 0.1)) return bestCol;
        return null;
    }

    /** 判断列名是否像键/编码列（用于自动修复候选预筛，减少逐列查询量）。 */
    private boolean looksLikeKeyColumn(String col) {
        if (col == null || col.isEmpty()) return false;
        String c = col.toLowerCase();
        return c.endsWith("id") || c.endsWith("key") || c.endsWith("no") || c.endsWith("code")
                || c.endsWith("bm") || c.endsWith("bs") || c.endsWith("bh") || c.endsWith("dm")
                || c.endsWith("pk") || c.endsWith("uuid") || c.endsWith("guid");
    }

    /** 计算源列样本值在目标列中的值域重合率（0~1）。 */
    private double overlapRatio(String tgtDsId, String tgtSchema, String tgtReal, String tgtCol, List<String> srcVals) {
        if (srcVals == null || srcVals.isEmpty()) return 0;
        try {
            int hit = dataSourceService.countMatchingValues(tgtDsId, tgtSchema, tgtReal, tgtCol, srcVals);
            return (double) hit / srcVals.size();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 构造一条修复记录。 */
    private Map<String, Object> fixMap(Map<String, Object> op, String srcCol, String from, String to) {
        Map<String, Object> fix = new LinkedHashMap<>();
        fix.put("className", str(op.get("className")));
        fix.put("targetClassLabel", str(op.get("targetClassLabel")));
        fix.put("sourceColumn", srcCol);
        fix.put("from", from);
        fix.put("to", to);
        return fix;
    }

    /** 数据属性映射洞察分析 */
    private void analyzeDataMappings(
            List<Map<String, Object>> dpList,
            Set<String> classIriSet, Set<String> classLocalSet, Set<String> classLabelSet,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet,
            Map<String, List<String>> propColumnSuffixToIris,
            Map<String, Set<String>> tableColumns, Set<String> availableKeys, Map<String, String> bareNameToKey,
            List<Map<String, Object>> issues) {
        Map<String, Integer> dup = new HashMap<>();
        for (int i = 0; i < dpList.size(); i++) {
            Map<String, Object> dp = dpList.get(i);
            String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
            String clsIri = str(dp.get("classIri"));
            String propIri = str(dp.get("propertyIri"));
            String propLabel = str(dp.get("propertyLabel"));
            String table = str(dp.get("tableName"));
            String col = str(dp.get("column"));
            int conf = (int) toDouble(dp.get("confidence"));
            String label = cls.isEmpty() ? propLabel : (cls + (propLabel.isEmpty() ? "" : " · " + propLabel));
            if (label.isEmpty()) label = "（未命名）";
            Map<String, Object> ref = Map.of("table", "data", "index", i);

            // 类 IRI 缺失/无法解析 —— 这是 class1/class2/class3 占位类名的直接根因
            if (clsIri.isEmpty()) {
                if (!cls.isEmpty()) {
                    // 兜底判断：classIri 虽空，但类名/标签能匹配到本体真实类（如中文标签「台区」→ TransformerArea），
                    // 生成阶段会靠 label/名称匹配解析，实例不会挂 Class0 —— 降级为 info 提示，避免误报为 error。
                    boolean resolvableByLabel = classLabelSet.contains(cls) || classLocalSet.contains(cls);
                    if (resolvableByLabel) {
                        addIssue(issues, "info", "CLASS_IRI_EMPTY_BUT_RESOLVABLE", "类 IRI 缺失但可按名称解析",
                                "类“" + cls + "”没有显式 classIri，但名称/标签能匹配到本体真实类，生成阶段会按名称解析（不会退化 Class0）。",
                                "建议仍在该类的 classIri 填入本体真实类 IRI（消隐患），当前不影响实例化。", cls, ref);
                    } else {
                        addIssue(issues, "error", "MISSING_CLASS_IRI", "类 IRI 缺失（会退化为 Class0/Class1…）",
                                "类“" + cls + "”没有 classIri。中文类名不能直接作为 IRI 使用，生成阶段会用 Class0/Class1/Class2 这类占位类名兜底，加载后实例就挂到这些占位类下。",
                                "在该类的 classIri 填入本体中真实存在的类 IRI（与本体 owl:Class 声明一致）。", cls, ref);
                    }
                }
            } else if (!isKnownIri(clsIri, classIriSet, classLocalSet, classLabelSet)) {
                addIssue(issues, "error", "UNRESOLVED_CLASS_IRI", "类 IRI 无法在本体解析",
                        "类“" + cls + "”的 classIri「" + clsIri + "」在本体中找不到对应类，可能是 AI 编造或与本体命名空间不一致。",
                        "把 classIri 改成本体中真实存在的类 IRI。", cls + " → " + clsIri, ref);
            }

            // 属性 IRI
            if (propIri.isEmpty()) {
                if (!col.isEmpty()) {
                    addIssue(issues, "error", "MISSING_PROPERTY_IRI", "属性 IRI 缺失",
                            "属性“" + label + "”已匹配列“" + col + "”但 propertyIri 为空，该列不会生成三元组。",
                            "填入本体的数据属性 IRI；若该列无需映射则删除此行。", label, ref);
                }
            } else {
                List<String> candidates = propertyIriCandidates(propIri,
                        propIriSet, propLocalSet, propLabelSet, propColumnSuffixToIris);
                if (candidates != null) {
                    if (candidates.isEmpty()) {
                        addIssue(issues, conf <= 5 ? "info" : "warning", "UNKNOWN_PROPERTY_IRI", "属性 IRI 不在本体中",
                                "propertyIri「" + propIri + "」在本体中未找到。若确为本体缺失而新建的属性，请保持低置信度；否则可能是 AI 编造。",
                                "优先匹配本体已有属性；确需新建时 confidence 应 ≤ 5。", label + " → " + propIri, ref);
                    } else {
                        String suggest = ":" + String.join("、:", candidates.subList(0, Math.min(candidates.size(), 3)))
                                + (candidates.size() > 3 ? " 等" : "");
                        addIssue(issues, "info", "PROPERTY_IRI_PREFIX_MISMATCH", "属性 IRI 前缀与本体不一致（疑似用类名而非表名）",
                                "propertyIri「" + propIri + "」在本体中未精确命中，但列名「" + col + "」对应的属性存在，IRI 前缀应为物理表名而非类名。",
                                "把 propertyIri 改为本体里的 " + suggest + "。", label + " → " + propIri, ref);
                    }
                }
            }

            // 列 / 表
            if (col.isEmpty()) {
                if (conf > 0) {
                    addIssue(issues, "warning", "MISSING_COLUMN", "匹配列为空",
                            "属性“" + label + "”未匹配到任何列（confidence=" + conf + "），该属性不会生成实例三元组。",
                            "补充匹配列；若确实无对应列，把 confidence 置 0。", label, ref);
                }
            } else {
                if (table.isEmpty()) {
                    addIssue(issues, "warning", "MISSING_TABLE", "匹配表为空",
                            "属性“" + label + "”有匹配列“" + col + "”但未指定表名。",
                            "在 tableName 填入该列所属表。", label, ref);
                } else {
                    String key = resolveTableKey(table, availableKeys, bareNameToKey);
                    if (key != null) {
                        Set<String> cols = tableColumns.get(key);
                        if (cols != null && !cols.isEmpty() && !cols.contains(col) && !containsIgnoreCase(cols, col)) {
                            addIssue(issues, "error", "COLUMN_NOT_IN_TABLE", "列不在匹配表中",
                                    "列“" + col + "”不在表“" + table + "”的列定义中，生成时会因 attribute missing 静默丢弃该三元组。",
                                    "把 column 改为该表真实存在的列名。", label + "：表 " + table + " 无列 " + col, ref);
                        }
                    }
                }
            }

            // 低置信度
            if (conf >= 1 && conf <= 5 && !col.isEmpty()) {
                addIssue(issues, "info", "LOW_CONFIDENCE", "低置信度映射",
                        "属性“" + label + "”置信度仅 " + conf + "，语义匹配可能不准。",
                        "人工确认该列与属性的语义归属是否正确。", label, ref);
            }

            // 重复映射
            String dupKey = cls + "\u0001" + propIri + "\u0001" + col + "\u0001" + table;
            if (dup.merge(dupKey, 1, Integer::sum) == 2) {
                addIssue(issues, "warning", "DUPLICATE_DATA_MAPPING", "重复的数据属性映射",
                        "属性“" + label + "”存在多条完全相同的映射（类+属性+列+表相同）。",
                        "删除重复行，仅保留一条。", label, ref);
            }
        }
    }

    /** 统计引用某对象属性的 SWRL 规则数（按本地名/IRI 匹配），供映射洞察报告标注「规则影响面」。 */
    private int countRulesReferencingProperty(String ontologyId, String opIri) {
        if (ruleService == null || ontologyId == null || ontologyId.isBlank() || opIri == null || opIri.isBlank()) {
            return 0;
        }
        try {
            String local = localNameOf(opIri);
            int cnt = 0;
            for (BusinessRule r : ruleService.findByOntologyId(ontologyId)) {
                String swrl = r.getSwrlRule();
                if (swrl == null || swrl.isBlank()) continue;
                if (swrl.contains(opIri) || swrl.contains(local + "(")) cnt++;
            }
            return cnt;
        } catch (Exception e) {
            log.warn("统计规则影响面失败: {}", e.getMessage());
            return 0;
        }
    }

    /** 对象属性映射洞察分析 */
    private void analyzeObjectMappings(
            List<Map<String, Object>> opList, String ontologyId,
            Set<String> classIriSet, Set<String> classLocalSet, Set<String> classLabelSet,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet,
            Map<String, List<String>> propColumnSuffixToIris,
            List<Map<String, Object>> issues) {
        Map<String, Integer> dup = new HashMap<>();
        for (int i = 0; i < opList.size(); i++) {
            Map<String, Object> op = opList.get(i);
            String src = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
            String opIri = str(op.get("objectPropertyIri"));
            String tgtLabel = str(op.get("targetClassLabel"));
            String tgtIri = str(op.get("targetClassIri"));
            String srcCol = str(op.get("sourceMatchedColumn"));
            if (srcCol.isEmpty()) srcCol = str(op.get("matchedColumn"));
            String tgtCol = str(op.get("targetMatchedColumn"));
            int conf = (int) toDouble(op.get("confidence"));
            String label = (src.isEmpty() ? "?" : src) + " → " + (tgtLabel.isEmpty() ? "?" : tgtLabel);
            Map<String, Object> ref = Map.of("table", "object", "index", i);

            // 规则影响面：该对象属性被几条 SWRL 规则引用（断链会让这些规则 0 命中），供报告直接标注。
            int ruleRefs = countRulesReferencingProperty(ontologyId, opIri);
            String impactSuffix = ruleRefs > 0 ? "（被 " + ruleRefs + " 条规则引用，断链会导致这些规则 0 命中）" : "";

            boolean joinUnsafe = boolVal(op.get("_joinUnsafe"));
            String joinWarning = str(op.get("_joinWarning"));
            String suggested = str(op.get("_suggestedTargetColumn"));

            // 多对多 / N:N —— 这是用户最关心的「多对多异常」
            if (joinUnsafe) {
                // 退化场景：源/目标匹配列是同一列且置信度≈0 —— 典型「绑错表/占位表」（如单列汇总表）。
                // 真实的 join（含自连接）源外键列必然与目标主键列不同，源列==目标列只能是 LLM 找不到外键时的占位兜底；
                // 此时「改主键」不可行（整表只有一个占位列），改报数据源异常，避免误导用户去纠结 join 列。
                boolean placeholder = conf <= 5 && !srcCol.isEmpty() && srcCol.equalsIgnoreCase(tgtCol);
                if (placeholder) {
                    addIssue(issues, "error", "DATA_SOURCE_PLACEHOLDER", "数据源异常：匹配表无可映射业务列",
                            "对象属性“" + label + "”的源列与目标列都落在同一占位列“" + srcCol
                                    + "”，且置信度为 0，说明该表没有可用于 join 的真实业务列（疑似绑定了单列汇总/占位表）。" + impactSuffix,
                            "回到流水线配置检查数据源绑定：应绑定含真实主键/外键的原始业务表，而非单列汇总表。",
                            label + "：源列=目标列=" + srcCol, ref);
                } else {
                    boolean sourceCompositePk = boolVal(op.get("_joinSourceCompositePk"));
                    boolean compositeSuggest = boolVal(op.get("_joinCompositeSuggest"));
                    String nnSuggestion;
                    Map<String, Object> nnRef = ref;
                    if (sourceCompositePk) {
                        nnSuggestion = "源列是源表联合主键的组成部分（档案快照多行重复，实为 1:N 误判），正解是把源类映射到源列唯一的维度/主数据表，而非档案快照表；若确为 N:N，请引入关联表拆成两个 1:N。";
                    } else if (compositeSuggest) {
                        nnSuggestion = "目标表是联合主键、单列不唯一：请在该对象属性映射里把「目标表关联列」填成完整联合主键、「源表关联列」填对应复合外键列（整组唯一即为合法 1:N）；若确为 N:N，请引入关联表拆成两个 1:N。";
                    } else {
                        nnSuggestion = "把「目标匹配列」改为主键/唯一列" + (suggested.isEmpty() ? "" : "（建议：" + suggested + "）") + "；若确为 N:N，请引入关联表拆成两个 1:N。";
                    }
                    addIssue(issues, "error", "JOIN_NN_UNSAFE", "多对多（N:N）笛卡尔积风险",
                            "对象属性“" + label + "”的源列与目标列都不唯一，join 会退化成笛卡尔积（行数相乘），Step3 将自动跳过该关系。" + impactSuffix,
                            nnSuggestion,
                            label + (joinWarning.isEmpty() ? "" : "：" + joinWarning), nnRef);
                }
            } else if (!joinWarning.isEmpty()) {
                addIssue(issues, "warning", "JOIN_1N_WARNING", "目标匹配列非唯一（1:N）",
                        "对象属性“" + label + "”目标列非唯一但源列唯一，属 1:N 线性扇出（可接受，仅提示）。",
                        "如目标侧本应唯一，建议改用主键列。", label + "：" + joinWarning, ref);
            }

            // 映射结构错误（复合键列数不一致 / 表不存在 / 列不在表）—— Step3 生成时必被跳过或退化为错误 join
            String structuralError = str(op.get("_joinStructuralError"));
            if (!structuralError.isEmpty()) {
                boolean countMismatch = boolVal(op.get("_joinColumnCountMismatch"));
                String code = countMismatch ? "JOIN_COLUMN_COUNT_MISMATCH" : "JOIN_STRUCTURAL_ERROR";
                String title = countMismatch ? "复合匹配列数不一致（可自动裁剪）" : "对象属性映射结构错误（Step3 将跳过该关系）";
                String suggestion = countMismatch
                        ? "点「自动修复 join 配对」去掉多出的列；或手动把两侧匹配列对齐为相同列数。"
                        : "回到 Step2 修正：对齐复合匹配列两侧列数、改正表名拼写、或把匹配列改为目标表真实存在的列。";
                addIssue(issues, "error", code, title,
                        "对象属性“" + label + "”存在结构性问题：" + structuralError + "。生成 RML 时该关系会被跳过，实例不会生成。" + impactSuffix,
                        suggestion, label + "：" + structuralError, ref);
            }

            // 目标匹配列 == 目标表主键 → Step3 走 rr:template 模板直连（免大表 join），性能最优。
            // 目标匹配列唯一但非主键 → Step3 走真实 rr:joinCondition，大表 × 大表可能较慢。
            if (boolVal(op.get("_targetColumnIsPk"))) {
                addIssue(issues, "info", "JOIN_TARGET_IS_PK", "目标匹配列为主键（自动模板直连，免大表 join）",
                        "对象属性“" + label + "”的目标匹配列“" + tgtCol + "”就是目标表主键，实例化会自动用源列值直接构造对象 IRI（rr:template 直连），不产生两表笛卡尔积 join，即使两表行数都很大也不会拖慢。",
                        "无需处理；继续保持目标匹配列为主键/唯一列即可。", label, ref);
            } else if (boolVal(op.get("_targetColumnIsUniqueNonPk"))) {
                String pkSuggest = str(op.get("_targetPk"));
                addIssue(issues, "info", "JOIN_TARGET_UNIQUE_NOT_PK", "目标匹配列为唯一列但非主键（走真实 join）",
                        "对象属性“" + label + "”的目标匹配列“" + tgtCol + "”在目标表中唯一但非主键，实例化会走真实 rr:joinCondition；两表都很大时可能较慢。",
                        pkSuggest.isEmpty() ? "若目标是性能，建议把「目标匹配列」改为主键，可触发模板直连免大表 join。" : "若目标是性能，建议把「目标匹配列」改为主键“" + pkSuggest + "”，可触发模板直连免大表 join。",
                        label + "：" + tgtCol + (pkSuggest.isEmpty() ? "" : "（主键：" + pkSuggest + "）"), ref);
            }

            // join 字段值域覆盖率（与 Step3 值域精确复核同口径：源列随机采样在目标列全表的命中率）：
            // ratio < 0.05 → 两列几乎不同域，Step3 精确复核后同样会跳过该关系，按 error 暴露；0.05–0.5 → 低匹配提示。
            if (op.containsKey("_valueDomainRatio")) {
                double ratio = toDouble(op.get("_valueDomainRatio"));
                String ratioPct = String.format("%.0f%%", ratio * 100);
                if (ratio < 0.05) {
                    addIssue(issues, "error", "JOIN_VALUE_DOMAIN_ZERO", "join 字段值域不匹配（Step3 将跳过该关系）",
                            "对象属性“" + label + "”的源列“" + srcCol + "”与目标列“" + tgtCol
                                    + "”值域覆盖率仅 " + ratioPct + "，两列大概率不是同一 ID 域，Step3 生成 RML 时会自动跳过该关系（实例不生成）。" + impactSuffix,
                            "把「目标匹配列」改为与源列同域的目标表主键/唯一列。", label + "：" + srcCol + " vs " + tgtCol, ref);
                } else if (ratio < 0.5) {
                    addIssue(issues, "warning", "JOIN_VALUE_DOMAIN_LOW", "join 字段值域覆盖率偏低",
                            "对象属性“" + label + "”的源列“" + srcCol + "”与目标列“" + tgtCol
                                    + "”值域覆盖率 " + ratioPct + "，可能不是同一 ID 域，请确认字段配对是否正确。",
                            "确认「目标匹配列」是否与源列同域；若确为有意的主外键关系可忽略。", label + "：" + srcCol + " vs " + tgtCol, ref);
                }
            }

            if (opIri.isEmpty()) {
                addIssue(issues, "error", "MISSING_OBJECT_PROPERTY_IRI", "对象属性 IRI 缺失",
                        "对象属性“" + label + "”没有 objectPropertyIri。", "填入本体的对象属性 IRI。", label, ref);
            } else {
                List<String> candidates = propertyIriCandidates(opIri,
                        propIriSet, propLocalSet, propLabelSet, propColumnSuffixToIris);
                if (candidates != null) {
                    if (candidates.isEmpty()) {
                        addIssue(issues, conf <= 5 ? "info" : "warning", "UNKNOWN_OBJECT_PROPERTY_IRI", "对象属性 IRI 不在本体中",
                                "objectPropertyIri「" + opIri + "」在本体中未找到。", "优先匹配本体已有对象属性。", label + " → " + opIri, ref);
                    } else {
                        String suggest = ":" + String.join("、:", candidates.subList(0, Math.min(candidates.size(), 3)))
                                + (candidates.size() > 3 ? " 等" : "");
                        addIssue(issues, "info", "OBJECT_PROPERTY_IRI_PREFIX_MISMATCH", "对象属性 IRI 前缀与本体不一致（疑似用类名而非表名）",
                                "objectPropertyIri「" + opIri + "」在本体中未精确命中，但按后缀可对到本体已有对象属性，IRI 前缀应为物理表名而非类名。",
                                "把 objectPropertyIri 改为本体里的 " + suggest + "。", label + " → " + opIri, ref);
                    }
                }
            }

            if (tgtIri.isEmpty()) {
                if (!tgtLabel.isEmpty()) {
                    // 与数据属性「类 IRI 缺失」同款兜底：目标类名称/标签能匹配本体真实类时，按名称解析，不误报 error
                    boolean resolvableByLabel = classLabelSet.contains(tgtLabel) || classLocalSet.contains(tgtLabel);
                    if (resolvableByLabel) {
                        addIssue(issues, "info", "TARGET_CLASS_IRI_EMPTY_BUT_RESOLVABLE", "目标类 IRI 缺失但可按名称解析",
                                "对象属性“" + label + "”的目标类缺少 targetClassIri，但名称/标签能匹配到本体真实类，生成阶段会按名称解析。",
                                "建议仍补上 targetClassIri（消隐患），当前不影响实例化。", label, ref);
                    } else {
                        addIssue(issues, "error", "MISSING_TARGET_CLASS_IRI", "目标类 IRI 缺失",
                                "对象属性“" + label + "”的目标类缺少 targetClassIri。", "填入目标类的真实 IRI。", label, ref);
                    }
                }
            } else if (!isKnownIri(tgtIri, classIriSet, classLocalSet, classLabelSet)) {
                addIssue(issues, "error", "UNRESOLVED_TARGET_CLASS_IRI", "目标类 IRI 无法解析",
                        "目标类 IRI「" + tgtIri + "」在本体中找不到。", "改成目标类的真实 IRI。", label + " → " + tgtIri, ref);
            }

            if (srcCol.isEmpty() || tgtCol.isEmpty()) {
                addIssue(issues, "warning", "MISSING_MATCHED_COLUMN", "对象属性匹配列缺失",
                        "对象属性“" + label + "”的源/目标匹配列不完整（源=" + (srcCol.isEmpty() ? "空" : srcCol) + "，目标=" + (tgtCol.isEmpty() ? "空" : tgtCol) + "）。",
                        "补全 sourceMatchedColumn 与 targetMatchedColumn。", label, ref);
            }

            String dupKey = src + "\u0001" + opIri + "\u0001" + tgtLabel;
            if (dup.merge(dupKey, 1, Integer::sum) == 2) {
                addIssue(issues, "warning", "DUPLICATE_OBJECT_MAPPING", "重复的对象属性映射",
                        "对象属性“" + label + "”存在多条相同映射。", "删除重复行。", label, ref);
            }
        }
    }

    /**
     * 跨表关联键缺失探测：同一类的数据属性来自多张表时（竖切），若这些表没有共同主键，
     * 且用户未在「跨表关联键」区为每张扩展表指定键列，实例化会按行序错误合并。
     *
     * <p>与 Step2 前端「跨表关联键」卡片同源（均按 className 判定）：主表 = 该类数据属性里
     * 出现的第一张表，扩展表 = 其余表。只要有一张扩展表缺 joinKeyColumn 就给出 warning。</p>
     */
    /**
     * 洞察：本体声明但当前映射没有对应数据列的数据属性。
     *
     * <p>区分为两类：</p>
     * <ul>
     *   <li>该类（或父类）上由 SWRL head 推导 → 没有源列是正常的，报 info；</li>
     *   <li>否则可能是漏映射 → 报 warning，提示人工确认。</li>
     * </ul>
     *
     * <p>属性归属来自 TTL rdfs:domain 与 ObjectType.propertiesJson，并沿父类继承向上收集；
     * 只分析映射里实际出现的类，避免把本体全部未选表类都刷成告警。</p>
     */
    private void analyzeUnmappedDataProperties(List<Map<String, Object>> dpList, String ontologyId,
                                               List<Map<String, Object>> issues) {
        if (dpList == null || dpList.isEmpty() || ontologyId == null || ontologyId.isBlank()) return;
        OntologyProps props = loadOntologyProps(ontologyId);
        if (props == null || props.dataProps.isEmpty()) return;

        // 属性名大小写归一：dataPropDomains/objectTypePropOwners 的键是小写，映射与 SWRL 集合用原始短名
        Map<String, String> propCanonicalByLower = new LinkedHashMap<>();
        for (String p : props.dataProps) {
            if (p != null && !p.isBlank()) propCanonicalByLower.putIfAbsent(p.toLowerCase(Locale.ROOT), p);
        }

        Set<String> presentClasses = new LinkedHashSet<>();
        Map<String, Set<String>> mappedLowerByClass = new LinkedHashMap<>();
        Map<String, String> classLabelByKey = new LinkedHashMap<>();
        Map<String, String> propLabelByLower = new LinkedHashMap<>();
        for (Map<String, Object> dp : dpList) {
            String className = getStr(dp, "className", "classLabel");
            String classKey = resolveSwrlClassKey(props, getStr(dp, "classIri"), className);
            if (classKey.isEmpty()) continue;
            presentClasses.add(classKey);
            classLabelByKey.putIfAbsent(classKey, className);
            String prop = normalizeLocalName(getStr(dp, "propertyIri"));
            if (prop.isEmpty()) continue;
            String propLower = prop.toLowerCase(Locale.ROOT);
            String label = getStr(dp, "propertyLabel");
            if (!label.isEmpty()) propLabelByLower.putIfAbsent(propLower, label);
            // 只有真正映射了数据列的才算「已映射」；空列占位行仍视为未映射
            if (!getStr(dp, "column").isEmpty()) {
                mappedLowerByClass.computeIfAbsent(classKey, k -> new LinkedHashSet<>()).add(propLower);
            }
        }
        if (presentClasses.isEmpty()) return;

        Map<String, Set<String>> declaredByClass = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : props.dataPropDomains.entrySet()) {
            String canonical = propCanonicalByLower.getOrDefault(e.getKey().toLowerCase(Locale.ROOT), e.getKey());
            for (String domain : e.getValue()) {
                if (domain != null && !domain.isBlank()) {
                    declaredByClass.computeIfAbsent(domain.toLowerCase(Locale.ROOT),
                            k -> new LinkedHashSet<>()).add(canonical);
                }
            }
        }
        for (Map.Entry<String, Set<String>> e : props.objectTypePropOwners.entrySet()) {
            String canonical = propCanonicalByLower.getOrDefault(e.getKey().toLowerCase(Locale.ROOT), e.getKey());
            for (String owner : e.getValue()) {
                if (owner != null && !owner.isBlank()) {
                    declaredByClass.computeIfAbsent(owner.toLowerCase(Locale.ROOT),
                            k -> new LinkedHashSet<>()).add(canonical);
                }
            }
        }
        if (declaredByClass.isEmpty()) return;

        Set<String> unscopedSwrl = props.swrlDerivedByClass.getOrDefault("", Set.of());
        Set<String> swrlItems = new LinkedHashSet<>();
        Set<String> otherItems = new LinkedHashSet<>();
        for (String classKey : presentClasses) {
            Set<String> applicable = collectDeclaredPropsForClass(declaredByClass, props.superClassByLower, classKey);
            if (applicable.isEmpty()) continue;
            Set<String> mappedLower = mappedLowerByClass.getOrDefault(classKey, Set.of());
            String classLabel = classLabelByKey.getOrDefault(classKey, classKey);
            for (String prop : applicable) {
                if (mappedLower.contains(prop.toLowerCase(Locale.ROOT))) continue;
                boolean isSwrl = SwrlDerivedProperties.isDerivedForClassOrAncestor(
                        props.swrlDerivedByClass, props.superClassByLower, classKey, prop)
                        || (unscopedSwrl.contains(prop)
                            && acceptUnscopedDerivedForClass(props, prop, classKey, classLabel));
                String propLabel = propLabelByLower.getOrDefault(prop.toLowerCase(Locale.ROOT), prop);
                String item = "类「" + (classLabel.isEmpty() ? classKey : classLabel) + "」· "
                        + propLabel + (propLabel.equals(prop) ? "" : "（" + prop + "）");
                if (isSwrl) swrlItems.add(item); else otherItems.add(item);
            }
        }

        // addIssue 按 code 合并 items；逐条追加即可
        for (String item : swrlItems) {
            addIssue(issues, "info", "DATA_PROPERTY_SWRL_UNMAPPED",
                    "部分数据属性由 SWRL 规则赋值，未参与数据列映射",
                    "以下数据属性没有对应的数据表列，但它们出现在 SWRL 规则 head 中，属于规则计算结果，Step2 不映射是预期行为。",
                    "无需在 Step2 补映射；如规则未启用或未写回，请在规则管理中检查状态并执行规则。",
                    item, null);
        }
        for (String item : otherItems) {
            addIssue(issues, "warning", "DATA_PROPERTY_UNMAPPED",
                    "部分已声明的数据属性未映射",
                    "以下数据属性在本体中有声明，但当前映射没有对应的数据列；可能漏映射，或实际由 SWRL 规则赋值。",
                    "请确认是否需要从数据列映射；若由规则赋值，可在规则 head 中补充目标类后重新生成映射。",
                    item, null);
        }
    }

    /** 收集类（含父类/等价类）适用的一体化声明数据属性（键均为小写类短名）。 */
    private Set<String> collectDeclaredPropsForClass(Map<String, Set<String>> declaredByClass,
                                                     Map<String, Set<String>> superClassByLower,
                                                     String classKey) {
        Set<String> out = new LinkedHashSet<>();
        if (classKey == null || classKey.isBlank()) return out;
        Set<String> visited = new HashSet<>();
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        stack.push(classKey.toLowerCase(Locale.ROOT));
        while (!stack.isEmpty()) {
            String k = stack.pop();
            if (!visited.add(k)) continue;
            out.addAll(declaredByClass.getOrDefault(k, Set.of()));
            Set<String> parents = superClassByLower == null ? null : superClassByLower.get(k);
            if (parents != null) {
                for (String p : parents) {
                    if (p != null && !p.isBlank()) stack.push(p.toLowerCase(Locale.ROOT));
                }
            }
        }
        return out;
    }

    private void analyzeCrossTableJoinKeys(List<Map<String, Object>> dpList,
            List<Map<String, Object>> tableJoinKeys, List<Map<String, Object>> issues) {
        // className → 有序表集合（保持数据属性出现顺序）；className → 首个映射行号（供定位）
        Map<String, java.util.LinkedHashSet<String>> tablesByClass = new LinkedHashMap<>();
        Map<String, Integer> firstRowIdx = new LinkedHashMap<>();
        for (int i = 0; i < dpList.size(); i++) {
            Map<String, Object> dp = dpList.get(i);
            String cls = str(dp.get("className"));
            String tbl = str(dp.get("tableName"));
            if (cls.isEmpty() || tbl.isEmpty()) continue;
            tablesByClass.computeIfAbsent(cls, k -> new java.util.LinkedHashSet<>()).add(tbl);
            firstRowIdx.putIfAbsent(cls, i);
        }

        // className → 已指定键列的扩展表集合：只有 joinKeyColumn 非空才算该扩展表已对齐。
        // mainKeyColumn 是主表键列（类级），不能用来判定某张扩展表已填，否则「只填主表键列、扩展表键列留空」会被漏报。
        Map<String, java.util.Set<String>> filledExt = new HashMap<>();
        // className → 用户显式指定的主表（tableJoinKeys[].mainTable），覆盖「第一张表」默认判定
        Map<String, String> mainTableOverride = new HashMap<>();
        for (Map<String, Object> jk : tableJoinKeys) {
            String cls = str(jk.get("className"));
            String tbl = str(jk.get("tableName"));
            String joinCol = str(jk.get("joinKeyColumn"));
            String mt = str(jk.get("mainTable"));
            if (cls.isEmpty() || tbl.isEmpty()) continue;
            if (!mt.isEmpty()) mainTableOverride.putIfAbsent(cls, mt);
            if (!joinCol.isEmpty()) {
                filledExt.computeIfAbsent(cls, k -> new HashSet<>()).add(tbl);
            }
        }

        for (Map.Entry<String, java.util.LinkedHashSet<String>> e : tablesByClass.entrySet()) {
            String cls = e.getKey();
            java.util.LinkedHashSet<String> tbls = e.getValue();
            if (tbls.size() < 2) continue;
            String mainTable = mainTableOverride.getOrDefault(cls, tbls.iterator().next());
            if (!tbls.contains(mainTable)) mainTable = tbls.iterator().next();
            java.util.Set<String> filled = filledExt.get(cls);
            java.util.List<String> missing = new ArrayList<>();
            for (String ext : tbls) {
                if (ext.equals(mainTable)) continue;
                if (filled == null || !filled.contains(ext)) missing.add(ext);
            }
            if (missing.isEmpty()) continue;
            Map<String, Object> ref = Map.of("table", "data_join_key");
            addIssue(issues, "warning", "MULTI_TABLE_JOIN_KEY_MISSING", "同一类跨多张表未指定关联键",
                    "类“" + cls + "”的数据属性来自多张表（主表 " + mainTable + "），以下扩展表未指定与主表键对齐的列："
                            + String.join("、", missing) + "。若这些表没有共同主键，实例化会按行序错误合并。",
                    "在「跨表关联键」区为每张扩展表指定键列（与主表键值域重合的列）。",
                    cls + "（扩展表 " + String.join("、", missing) + "）", ref);
        }
    }

    /**
     * 收集本体的类 / 属性知识库（完整 IRI、本地名、标签三个维度），供映射洞察分析、
     * 属性 IRI 自动纠正等复用。数据属性存于 ObjectType.propertiesJson（不进 tm_link_type），
     * 对象属性存于 LinkType；关系表为空时（数据源构建的本体只写 TDB2）再补一次 SPARQL 兜底。
     */
    private void collectOntologyIriKnowledge(String ontologyId,
            Set<String> classIriSet, Set<String> classLocalSet, Set<String> classLabelSet,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet) {
        if (ontologyId == null || ontologyId.isEmpty()) return;
        try {
            for (ObjectType ot : ontologyService.listObjectTypes(ontologyId)) {
                if (ot.getIri() != null && !ot.getIri().isEmpty()) {
                    classIriSet.add(ot.getIri().trim());
                    classLocalSet.add(localNameOf(ot.getIri()).toLowerCase());
                }
                if (ot.getLabel() != null && !ot.getLabel().isEmpty()) classLabelSet.add(ot.getLabel());
                // 数据属性（owl:DatatypeProperty）存储在 ObjectType.propertiesJson 中，不进 tm_link_type。
                // 不补读这里，所有数据属性 IRI 都会被 isKnownIri 误报“属性 IRI 不在本体中”。
                if (ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank()) {
                    try {
                        List<Map<String, Object>> dataProps = objectMapper.readValue(
                                ot.getPropertiesJson(), new TypeReference<>() {});
                        for (Map<String, Object> dp : dataProps) {
                            String dpIri = str(dp.get("iri"));
                            if (!dpIri.isEmpty()) {
                                propIriSet.add(dpIri.trim());
                                propLocalSet.add(localNameOf(dpIri).toLowerCase());
                            }
                            String dpLabel = str(dp.get("label"));
                            if (!dpLabel.isEmpty()) propLabelSet.add(dpLabel);
                        }
                    } catch (Exception e) {
                        log.warn("本体 IRI 知识库: 解析类 {} 的 propertiesJson 数据属性失败: {}", ot.getId(), e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("本体 IRI 知识库: 读取本体类失败: {}", e.getMessage());
        }
        try {
            for (LinkType lt : ontologyService.listLinkTypes(ontologyId)) {
                if (lt.getIri() != null && !lt.getIri().isEmpty()) {
                    propIriSet.add(lt.getIri().trim());
                    propLocalSet.add(localNameOf(lt.getIri()).toLowerCase());
                }
                if (lt.getLabel() != null && !lt.getLabel().isEmpty()) propLabelSet.add(lt.getLabel());
            }
        } catch (Exception e) {
            log.warn("本体 IRI 知识库: 读取本体属性失败: {}", e.getMessage());
        }
        // TDB2 始终合并：TDB2 是实例化写入的权威存储，其数据属性 IRI 用「表名__列名」命名；
        // 而关系表 propertiesJson 的数据属性 IRI 可能用「概念类名__列名」（如 :ElectricityPayment__cash_chk_rec_id），
        // 两者不一致时以 TDB2 为准，生成侧纠正/检查侧建议才能命中真实谓词。异常静默降级。
        enrichKnownIriFromTdb2(ontologyId,
                classIriSet, classLocalSet, classLabelSet,
                propIriSet, propLocalSet, propLabelSet);
        // TTL 兜底合并：TTL 里有些属性在关系库(tm_object_type/tm_link_type)里没有对应 IRI——最典型的是多配对
        // 对象属性导出的「子属性」（rdfs:subPropertyOf，落库时被折叠回父属性），以及 Protégé 手工新增的属性。
        // Step2 映射输入读的正是这份 TTL，洞察若只看关系库+TDB2 就会误报「属性 IRI 不在本体中」。这里并入 TTL
        // 口径，保证洞察与映射输入一致。异常静默降级。
        enrichKnownIriFromTtl(ontologyId,
                classIriSet, classLocalSet, classLabelSet,
                propIriSet, propLocalSet, propLabelSet);
    }

    /**
     * TDB2 合并：用一次 SPARQL 把 TDB2 中的类 / 对象属性 / 数据属性（含 rdfs:label）并入已知
     * IRI 知识库。TDB2 是实例化写入的权威存储，其数据属性 IRI 用「表名__列名」命名，与关系表
     * propertiesJson 的「概念类名__列名」可能不一致，故始终合并以保证纠正/建议命中真实谓词。
     * 只增不删，异常静默降级为仅靠关系表（此时仍可能漏报，但不影响已由关系表命中的部分）。
     */
    private void enrichKnownIriFromTdb2(String ontologyId,
            Set<String> classIriSet, Set<String> classLocalSet, Set<String> classLabelSet,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet) {
        if (ontologyId == null || ontologyId.isEmpty()) return;
        try {
            String tenantId = "default";
            try {
                Ontology ont = ontologyService.findById(ontologyId);
                if (ont.getTenantId() != null && !ont.getTenantId().isBlank()) tenantId = ont.getTenantId();
            } catch (Exception ignored) {}

            String modelName = resolveOntologySchemaGraph(ontologyId);
            String query = "PREFIX owl: <http://www.w3.org/2002/07/owl#> "
                    + "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#> "
                    + "SELECT DISTINCT ?iri ?label ?kind WHERE { "
                    + "{ ?iri a owl:Class . BIND(\"class\" AS ?kind) } "
                    + "UNION { ?iri a owl:ObjectProperty . BIND(\"objprop\" AS ?kind) } "
                    + "UNION { ?iri a owl:DatatypeProperty . BIND(\"dataprop\" AS ?kind) } "
                    + "UNION { ?iri a owl:AnnotationProperty . BIND(\"annprop\" AS ?kind) } "
                    + "OPTIONAL { ?iri rdfs:label ?label } }";
            ReasoningService.SparqlQueryResult res = reasoningService.executeSparqlQuery(tenantId, modelName, query);
            if (res == null || !res.isSuccess() || res.getResults() == null) return;
            for (Map<String, String> row : res.getResults()) {
                String iri = row.get("iri");
                String kind = row.get("kind");
                String label = row.get("label");
                if (iri == null || iri.isBlank()) continue;
                // 过滤 owl:Thing / owl:ObjectProperty 等标准命名空间元类
                if (iri.startsWith("http://www.w3.org/")) continue;
                if ("class".equals(kind)) {
                    classIriSet.add(iri.trim());
                    classLocalSet.add(localNameOf(iri).toLowerCase());
                    if (label != null && !label.isBlank()) classLabelSet.add(label);
                } else {
                    propIriSet.add(iri.trim());
                    propLocalSet.add(localNameOf(iri).toLowerCase());
                    if (label != null && !label.isBlank()) propLabelSet.add(label);
                }
            }
        } catch (Exception e) {
            log.warn("映射洞察分析: TDB2 兜底读取本体类/属性失败: {}", e.getMessage());
        }
    }

    /**
     * TTL 兜底合并：把 TTL 里声明的类 / 数据属性 / 对象属性并入已知 IRI 集，口径与 Step2 映射输入
     * （getOntologyDefinition 读同一份 TTL）一致，补齐关系库 + TDB2 读不到的 IRI。典型两类：
     * <ul>
     *   <li>多配对对象属性导出时派生的「子属性」（rdfs:subPropertyOf，落库 tm_link_type 时被折叠回父属性，
     *       关系库没有子属性 IRI）；</li>
     *   <li>Protégé 手工新增、只落在 TTL 文件里的属性。</li>
     * </ul>
     * 复用确定性预映射同源的 TtlIriCorrector 正则解析（非整模型物化，超大 TTL 不 OOM）。
     */
    private void enrichKnownIriFromTtl(String ontologyId,
            Set<String> classIriSet, Set<String> classLocalSet, Set<String> classLabelSet,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet) {
        if (ontologyId == null || ontologyId.isEmpty()) return;
        String ttl;
        try {
            ttl = getTtlContentWithFallback(ontologyId);
        } catch (Exception e) {
            log.warn("映射洞察分析: 读取本体 TTL 失败: {}", e.getMessage());
            return;
        }
        if (ttl == null || ttl.isBlank()) return;
        try {
            for (Map<String, String> info : TtlIriCorrector.parseTtlClasses(ttl).values()) {
                mergeKnownIri(info, classIriSet, classLocalSet, classLabelSet);
            }
            for (Map<String, String> info : TtlIriCorrector.parseTtlProperties(ttl).values()) {
                mergeKnownIri(info, propIriSet, propLocalSet, propLabelSet);
            }
            for (Map<String, String> info : TtlIriCorrector.parseTtlObjectProperties(ttl).values()) {
                mergeKnownIri(info, propIriSet, propLocalSet, propLabelSet);
            }
        } catch (Exception e) {
            log.warn("映射洞察分析: 从 TTL 提取本体类/属性失败: {}", e.getMessage());
        }
    }

    /** 把 TtlIriCorrector 解析出的 {iri,label} 并入已知 IRI 集（完整 IRI + 本地名小写 + 标签三个维度）。 */
    private void mergeKnownIri(Map<String, String> info,
            Set<String> iriSet, Set<String> localSet, Set<String> labelSet) {
        if (info == null) return;
        String iri = info.getOrDefault("iri", "");
        if (iri != null && !iri.isBlank()) {
            iriSet.add(iri.trim());
            localSet.add(localNameOf(iri).toLowerCase());
        }
        String label = info.getOrDefault("label", "");
        if (label != null && !label.isBlank()) labelSet.add(label);
    }

    /** 解析本体 Schema 所在的 TDB2 命名图：优先实例 graphUri，其次已完成任务的 jenaModelName，兜底用 ontologyId 本身 */
    private String resolveOntologySchemaGraph(String ontologyId) {
        try {
            List<OntologyInstance> instances = instanceRepository.findByOntologyId(ontologyId);
            if (instances != null && !instances.isEmpty()) {
                String g = instances.get(0).getGraphUri();
                if (g != null && !g.isBlank()) return g;
            }
        } catch (Exception ignored) {}
        try {
            List<InstantiationTask> tasks = taskRepository.findByOntologyIdAndStatusOrderByVersionDesc(
                    ontologyId, InstantiationTask.TaskStatus.COMPLETED);
            if (tasks != null && !tasks.isEmpty()) {
                String m = tasks.get(0).getJenaModelName();
                if (m != null && !m.isBlank()) return m;
            }
        } catch (Exception ignored) {}
        return ontologyId;
    }

    /** 按 code 合并同类问题，保证输出稳定且可读；ref 记录问题对应的表格与行号，供前端定位高亮 */
    private void addIssue(List<Map<String, Object>> issues, String severity, String code,
                          String title, String detail, String suggestion, String item, Map<String, Object> ref) {
        for (Map<String, Object> is : issues) {
            if (code.equals(str(is.get("code")))) {
                @SuppressWarnings("unchecked")
                List<String> items = (List<String>) is.get("items");
                items.add(item);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> refs = (List<Map<String, Object>>) is.get("refs");
                refs.add(ref);
                return;
            }
        }
        Map<String, Object> is = new LinkedHashMap<>();
        is.put("severity", severity);
        is.put("code", code);
        is.put("title", title);
        is.put("detail", detail);
        is.put("suggestion", suggestion);
        List<String> items = new ArrayList<>();
        items.add(item);
        is.put("items", items);
        List<Map<String, Object>> refs = new ArrayList<>();
        refs.add(ref);
        is.put("refs", refs);
        issues.add(is);
    }

    /** 判定一个 classIri/propertyIri 是否能在本体的类/属性集合中命中（完整 IRI / 短名 / 标签） */
    private boolean isKnownIri(String iri, Set<String> iriSet, Set<String> localSet, Set<String> labelSet) {
        if (iri == null) return false;
        String v = iri.trim();
        if (v.isEmpty()) return false;
        if (v.startsWith("<") && v.endsWith(">")) v = v.substring(1, v.length() - 1);
        if (v.startsWith(":")) v = v.substring(1);
        if (iriSet.contains(v)) return true;
        if (localSet.contains(localNameOf(v).toLowerCase())) return true;
        return labelSet.contains(iri.trim());
    }

    private String localNameOf(String iri) {
        if (iri == null) return "";
        String s = iri.trim();
        if (s.startsWith("<") && s.endsWith(">")) s = s.substring(1, s.length() - 1);
        if (s.startsWith(":")) s = s.substring(1);
        int idx = Math.max(s.lastIndexOf('#'), s.lastIndexOf('/'));
        return idx >= 0 ? s.substring(idx + 1) : s;
    }

    /**
     * 判定属性 IRI 是否命中本体的属性集合（含「列名后缀」回退）。
     *
     * <p>本体的数据属性 IRI 常形如 {@code :表名__列名}（如 {@code :dwd_cst_bilg_cash_chk_rec_df__cash_chk_rec_id}）。
     * 但 LLM 有时用「类名」而非「表名」作前缀自拼 IRI（如 {@code :CashRemittanceRecord__cash_chk_rec_id}），
     * 导致精确比对失败。这里在未精确命中时，按最后一个 {@code __} 之后的「列名」后缀回退匹配本体已有属性，
     * 把这类「前缀用错」与真正的「编造/缺失」区分开。</p>
     *
     * @return {@code null} = 精确命中（无问题）；空列表 = 完全未知（维持原「不在本体中」提示）；
     *         非空列表 = 按后缀对得上，返回候选的正确 IRI 本地名（供提示修正）。
     */
    private List<String> propertyIriCandidates(String iri,
            Set<String> propIriSet, Set<String> propLocalSet, Set<String> propLabelSet,
            Map<String, List<String>> propColumnSuffixToIris) {
        if (isKnownIri(iri, propIriSet, propLocalSet, propLabelSet)) return null;
        String local = localNameOf(iri);
        int idx = local.lastIndexOf("__");
        if (idx < 0) return java.util.Collections.emptyList();
        String suffix = local.substring(idx + 2).toLowerCase();
        if (suffix.isEmpty()) return java.util.Collections.emptyList();
        List<String> candidates = propColumnSuffixToIris.get(suffix);
        return candidates != null ? candidates : java.util.Collections.emptyList();
    }

    private boolean boolVal(Object val) {
        if (val instanceof Boolean b) return b;
        if (val instanceof String s) return "true".equalsIgnoreCase(s.trim()) || "1".equals(s.trim());
        return false;
    }

    private boolean containsIgnoreCase(Set<String> set, String target) {
        for (String s : set) {
            if (s.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    /** 判定表是否「档案/快照/历史」语义表：表名或列名带 archive/snapshot/history/档案/快照/历史 等特征。 */
    private boolean isSnapshotLikeTable(String tableKey, Map<String, String> tableRealName, Map<String, Set<String>> tableColumns) {
        if (tableKey == null) return false;
        String real = tableRealName.getOrDefault(tableKey, "");
        if (looksSnapshotName(real)) return true;
        Set<String> cols = tableColumns.get(tableKey);
        if (cols != null) {
            for (String c : cols) {
                if (looksSnapshotName(c)) return true;
            }
        }
        return false;
    }

    private boolean looksSnapshotName(String name) {
        if (name == null || name.isEmpty()) return false;
        String n = name.toLowerCase();
        return n.contains("archive") || n.contains("snapshot") || n.contains("history")
                || n.contains("档案") || n.contains("快照") || n.contains("历史");
    }

    private List<Map<String, Object>> readList(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object item : (List<?>) o) {
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) item;
                    out.add(m);
                }
            }
        }
        return out;
    }

    @Override
    @Transactional
    public Map<String, Object> uploadPipelineTtl(Map<String, Object> request) {
        String taskId = str(request.get("task_id"));
        String content = str(request.get("content"));
        String targetFilename = str(request.get("target_filename"));
        if (targetFilename.isEmpty()) targetFilename = "original.ttl";

        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));
        if (content.isBlank()) {
            throw new BusinessException(400, "TTL 内容为空，请选择包含实例数据的 TTL 文件");
        }

        // 预处理 TTL 内容修复常见语法问题（对应 _fix_ttl_content）
        String fixed = TtlSyntaxFixer.fixAll(content);
        // 与 Step4 上传替换同口径做语法校验，避免坏文件被存成实例来源、到加载阶段才失败
        if (ttlReplaceValidate) validateTurtleContent(fixed);

        // 按目标文件名区分：ttl_only 模式上传用户 TTL 用 uploaded.ttl，否则 original.ttl
        if ("uploaded.ttl".equals(targetFilename)) {
            // 上传是可选补充（例如在关联的本体模型 TTL 之外再加实例数据），
            // 不再强制要求含实例；没有实例时由前端提示加载后实例数为 0。
            // 新上传是一次新的输入：清掉 Step4 的手工修改标记，之后的合并以新文件为准
            //（前端上传前会在有修改时二次确认）。
            task.setUploadedTtl(fixed);
            task.setTtlEditedAt(null);
        } else {
            task.setOriginalTtl(fixed);
        }
        taskRepository.save(task);

        log.info("TTL已保存: taskId={}, target={}, size={} 字符", taskId, targetFilename, fixed.length());
        return Map.of("uploaded", true, "size", fixed.length());
    }

    @Override
    @Transactional
    public Map<String, Object> fetchOntologyTtlForPipeline(Map<String, Object> request) {
        String taskId = str(request.get("task_id"));
        String ontologyId = str(request.get("ontology_id"));

        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        // 从平台 API 获取本体 TTL（导出 + 语法修复，复用 generate 引擎同款 fetchOntologyTtl）
        String ttlContent = fetchOntologyTtl(ontologyId);
        if (ttlContent == null || ttlContent.isEmpty()) {
            throw new BusinessException(409, "获取本体TTL失败: 本体尚未生成 TTL");
        }
        task.setOriginalTtl(ttlContent);
        taskRepository.save(task);

        log.info("本体TTL已获取并保存: taskId={}, ontologyId={}, size={} 字符", taskId, ontologyId, ttlContent.length());
        return Map.of("uploaded", true, "size", ttlContent.length());
    }

    @Override
    public Map<String, Object> mergePipelineTtl(Map<String, Object> request) {
        String taskId = str(request.get("task_id"));

        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));
        if (activeGenerateJobs.containsKey(taskId)) {
            throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，请等待完成后再重新合并 TTL");
        }

        String ontologyContent = task.getOriginalTtl() != null ? task.getOriginalTtl().strip() : "";
        String uploadedContent = task.getUploadedTtl() != null ? task.getUploadedTtl() : "";
        boolean hasOntology = !ontologyContent.isEmpty();
        // 空白内容/Step4 占位示例不算「已上传实例 TTL」
        boolean hasUploaded = usableTtl(uploadedContent) != null;
        // 仅 TTL 模式：关联的本体模型 TTL 本身就是数据源（可能不含实例个体，加载后实例数为 0）。
        // 未上传时直接用它；已有产物（磁盘 merged.ttl / DB ttlBackup）时优先复用。
        // 例外：Step4 有手工修改且标记仍在（说明之后没有新上传）→ 用户的修改优先，不能拿残留的
        // uploaded_ttl 重建覆盖；新上传会在 uploadPipelineTtl 里清掉该标记。
        boolean editedArtifact = task.getTtlEditedAt() != null;
        if (isTtlOnlyTask(task) && (!hasUploaded || editedArtifact)
                && hasSavedTtl(task, ontologyContent)) {
            Map<String, Object> existing = new java.util.LinkedHashMap<>();
            existing.put("merged", true);
            existing.put("source", "existing");
            existing.put("size", existingInstanceTtlSize(task));
            log.info("仅 TTL 模式复用已保存的 TTL（本次未重新上传）: taskId={}, size={}",
                    taskId, existing.get("size"));
            return existing;
        }

        String merged;
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("merged", true);

        if (hasOntology && hasUploaded) {
            // 两个都存在 → 去重合并
            merged = mergeTwoTtls(ontologyContent, uploadedContent);
            result.put("size", merged.length());
            result.put("ontology_chars", ontologyContent.length());
            result.put("uploaded_chars", uploadedContent.length());
        } else if (hasOntology) {
            // 仅本体 TTL → 复制为 merged
            merged = ontologyContent;
            result.put("source", "ontology_only");
            result.put("size", merged.length());
        } else if (hasUploaded) {
            // 仅用户上传 TTL → 复制为 merged，同时做语法修复
            merged = TtlSyntaxFixer.fixAll(uploadedContent);
            result.put("source", "uploaded_only");
            result.put("size", merged.length());
        } else {
            throw new NotFoundException("没有找到任何TTL文件（original.ttl 或 uploaded.ttl）");
        }

        task.setTtlBackup(merged);
        // 重新合并等于用 Step1 源文件重建 TTL，旧的「人工编辑时间」不再成立
        task.setTtlEditedAt(null);
        taskRepository.save(task);
        // 仅 TTL 模式：Step4 曾上传替换生成的磁盘 merged.ttl 已过期，删除避免继续遮蔽 DB 内容。
        // db 模式的 merged.ttl 是生成产物，不能在这里删除。
        if (isTtlOnlyTask(task)) {
            try {
                Files.deleteIfExists(mergedInstanceFile(taskId));
                instanceLineCountCache.remove(taskId);
            } catch (IOException e) {
                log.warn("清理旧 merged.ttl 失败: taskId={} error={}", taskId, e.getMessage());
            }
        }
        log.info("TTL合并完成: taskId={}, merged={} 字符", taskId, merged.length());
        return result;
    }

    /** 合并本体 TTL（schema）+ 用户上传 TTL（实例）→ 去重后的最终 TTL（对应 _merge_two_ttls）。 */
    private String mergeTwoTtls(String ontologyContent, String uploadedContent) {
        // 3a. 移除 @prefix/@base 声明（本体 TTL 已有）
        uploadedContent = uploadedContent.replaceAll("@prefix\\s+\\S+\\s*<[^>]+>\\s*\\.\\s*\\n?", "")
                .replaceAll("@base\\s+<[^>]+>\\s*\\.\\s*\\n?", "");
        // 3b. 过滤与本体重复的 schema 声明（类/属性/子类）
        uploadedContent = TtlPostProcessor.filterRmlMapperSchemaDuplicates(uploadedContent);
        // 3c. 二次去重声明（保留有 label/domain+range 的完整版本）
        uploadedContent = TtlPostProcessor.deduplicateTurtleDeclarations(uploadedContent);
        // 3d. 语法修复
        uploadedContent = TtlSyntaxFixer.fixAll(uploadedContent);
        // 4. 拼接输出
        String merged = ontologyContent.strip() + "\n\n" + uploadedContent.strip() + "\n";
        return TtlPostProcessor.deduplicateSwrlVariableDeclarations(merged);
    }

    // ==================== Step3 实例生成（RDF 引擎 Java 化，替代 knowledge 服务 trigger_generate） ====================

    private static final java.time.format.DateTimeFormatter PIPELINE_TS =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 解析 JSON 字符串为 List（空/非法返回 null）。 */
    private List<Object> parseJsonArray(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<List<Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析 JSON 字符串为 Map（空/非法返回 null）。 */
    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isFlatDpMapping(List<Object> items) {
        if (items == null || items.isEmpty()) return false;
        if (!(items.get(0) instanceof Map)) return false;
        Map<?, ?> m = (Map<?, ?>) items.get(0);
        return (m.get("propertyIri") != null && !String.valueOf(m.get("propertyIri")).isEmpty())
                || (m.get("column") != null && !String.valueOf(m.get("column")).isEmpty());
    }

    private boolean isFlatOpMapping(List<Object> items) {
        if (items == null || items.isEmpty()) return false;
        if (!(items.get(0) instanceof Map)) return false;
        Map<?, ?> m = (Map<?, ?>) items.get(0);
        return (m.get("objectPropertyIri") != null && !String.valueOf(m.get("objectPropertyIri")).isEmpty())
                || (m.get("matchedColumn") != null && !String.valueOf(m.get("matchedColumn")).isEmpty());
    }

    private boolean parseBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim().toLowerCase();
        return s.equals("true") || s.equals("1") || s.equals("yes");
    }

    /** 将 MappingSuggestion[] 展平为 [dpList, opList]。 */
    @SuppressWarnings("unchecked")
    private Object[] extractFromSuggestions(String fieldJson) {
        List<Map<String, Object>> dpList = new ArrayList<>();
        List<Map<String, Object>> opList = new ArrayList<>();
        List<Object> suggestions = parseJsonArray(fieldJson);
        if (suggestions == null) return new Object[]{dpList, opList};
        for (Object o : suggestions) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> s = (Map<String, Object>) o;
            String clsName = str(s.get("classLabel"));
            if (clsName.isEmpty()) clsName = str(s.get("className"));
            String clsIri = str(s.get("classIri"));
            Object mappingsObj = s.get("mappings");
            if (mappingsObj instanceof List) {
                for (Object mo : (List<Object>) mappingsObj) {
                    if (!(mo instanceof Map)) continue;
                    Map<String, Object> m = (Map<String, Object>) mo;
                    Map<String, Object> dp = new LinkedHashMap<>();
                    dp.put("className", clsName);
                    dp.put("classIri", clsIri);
                    dp.put("propertyIri", str(m.get("propertyIri")));
                    dp.put("propertyLabel", str(m.get("propertyLabel")));
                    dp.put("column", str(m.get("column")));
                    dp.put("columnType", str(m.get("columnType")));
                    dp.put("columnComment", str(m.get("columnComment")));
                    dp.put("dataType", str(m.get("dataType")));
                    dp.put("transformRule", str(m.get("transformRule")));
                    dp.put("confidence", m.getOrDefault("confidence", 0));
                    dp.put("reason", str(m.get("reason")));
                    dp.put("isMultiValued", parseBool(m.get("isMultiValued"), false));
                    dp.put("valueSeparator", str(m.get("valueSeparator")));
                    dp.put("customSeparator", str(m.get("customSeparator")));
                    dp.put("collectionType", str(m.get("collectionType")).isEmpty() ? "multi" : str(m.get("collectionType")));
                    dpList.add(dp);
                }
            }
            Object opObj = s.get("objectPropertyMappings");
            if (opObj instanceof List) {
                for (Object oo : (List<Object>) opObj) {
                    if (!(oo instanceof Map)) continue;
                    Map<String, Object> op = (Map<String, Object>) oo;
                    Map<String, Object> om = new LinkedHashMap<>();
                    om.put("className", clsName);
                    om.put("classIri", clsIri);
                    om.put("sourceTableName", str(op.get("sourceTableName")));
                    om.put("sourceMatchedColumn", str(op.get("sourceMatchedColumn")).isEmpty() ? str(op.get("matchedColumn")) : str(op.get("sourceMatchedColumn")));
                    om.put("objectPropertyIri", str(op.get("objectPropertyIri")));
                    om.put("objectPropertyLabel", str(op.get("objectPropertyLabel")));
                    om.put("targetClassIri", str(op.get("targetClassIri")));
                    om.put("targetClassLabel", str(op.get("targetClassLabel")));
                    om.put("targetTableName", str(op.get("targetTableName")));
                    om.put("targetMatchedColumn", str(op.get("targetMatchedColumn")));
                    om.put("matchedColumn", str(op.get("matchedColumn")));
                    om.put("confidence", op.getOrDefault("confidence", 0));
                    om.put("reason", str(op.get("reason")));
                    opList.add(om);
                }
            }
        }
        return new Object[]{dpList, opList};
    }

    /** 解析任务映射（对应 _get_mapping_from_task），返回 {dataPropertyMappings, objectPropertyMappings}。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMappingsFromTask(InstantiationTask task) {
        List<Map<String, Object>> dpMappings = new ArrayList<>();
        List<Map<String, Object>> opMappings = new ArrayList<>();

        // 1. tableClassMapping（扁平数据属性映射，保存时已由 enrichDataPropMappingWithTableName 补全 tableName/datasourceId）
        List<Object> tcm = parseJsonArray(task.getTableClassMapping());
        if (tcm != null && isFlatDpMapping(tcm)) {
            for (Object o : tcm) if (o instanceof Map) dpMappings.add((Map<String, Object>) o);
        }

        // 1.5. 从 fieldPropertyMapping 补全 classIri（对应 Python 的 label → classIri 补全）
        if (!dpMappings.isEmpty() && task.getFieldPropertyMapping() != null && !task.getFieldPropertyMapping().isBlank()) {
            List<Object> suggestions = parseJsonArray(task.getFieldPropertyMapping());
            if (suggestions != null && !suggestions.isEmpty() && suggestions.get(0) instanceof Map) {
                Map<String, String> labelToIri = new LinkedHashMap<>();
                for (Object o : suggestions) {
                    if (!(o instanceof Map)) continue;
                    Map<String, Object> s = (Map<String, Object>) o;
                    String lbl = str(s.get("classLabel"));
                    if (lbl.isEmpty()) lbl = str(s.get("className"));
                    String iri = str(s.get("classIri"));
                    if (!iri.isEmpty() && !lbl.isEmpty()) {
                        labelToIri.put(lbl, iri);
                        String shortName = RmlEngineUtils.getIriShort(iri);
                        if (!shortName.isEmpty() && !labelToIri.containsKey(shortName)) labelToIri.put(shortName, iri);
                    }
                }
                if (!labelToIri.isEmpty()) {
                    for (Map<String, Object> dp : dpMappings) {
                        String lbl = str(dp.get("className"));
                        if (lbl.isEmpty()) lbl = str(dp.get("classLabel"));
                        if (str(dp.get("classIri")).isEmpty() && labelToIri.containsKey(lbl)) {
                            dp.put("classIri", labelToIri.get(lbl));
                        }
                    }
                }
            }
        }

        // 2. objPropMapping（= previewInfo 扁平对象属性映射）
        List<Object> opm = parseJsonArray(task.getPreviewInfo());
        if (opm != null && isFlatOpMapping(opm)) {
            for (Object o : opm) if (o instanceof Map) opMappings.add((Map<String, Object>) o);
        }

        // 3. 从 fieldPropertyMapping（MappingSuggestion[]）提取
        if (task.getFieldPropertyMapping() != null && !task.getFieldPropertyMapping().isBlank()) {
            Object[] extracted = extractFromSuggestions(task.getFieldPropertyMapping());
            List<Map<String, Object>> dpList = (List<Map<String, Object>>) extracted[0];
            List<Map<String, Object>> opList = (List<Map<String, Object>>) extracted[1];
            if (!dpList.isEmpty() && dpMappings.isEmpty()) dpMappings = dpList;
            if (!opList.isEmpty() && opMappings.isEmpty()) opMappings = opList;
        }

        // 5. 后处理：补齐多值字段默认值（向后兼容）
        for (Map<String, Object> dp : dpMappings) {
            dp.putIfAbsent("isMultiValued", false);
            dp.putIfAbsent("valueSeparator", "");
            dp.putIfAbsent("customSeparator", "");
            dp.putIfAbsent("collectionType", "multi");
        }
        for (Map<String, Object> op : opMappings) {
            op.putIfAbsent("isMultiValued", false);
            op.putIfAbsent("valueSeparator", "");
            op.putIfAbsent("customSeparator", "");
            op.putIfAbsent("collectionType", "multi");
        }

        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("dataPropertyMappings", dpMappings);
        mapping.put("objectPropertyMappings", opMappings);
        // 跨表关联键（同一类跨多张表时主表↔扩展表的键列）
        List<Map<String, Object>> joinKeys = new ArrayList<>();
        List<Object> jk = parseJsonArray(task.getTableJoinKeys());
        if (jk != null) {
            for (Object o : jk) if (o instanceof Map) joinKeys.add((Map<String, Object>) o);
        }
        mapping.put("tableJoinKeys", joinKeys);
        return mapping;
    }

    /** 从 resultInfo 解析流水线模式，回退到按 datasourceId 推断。 */
    private String resolvePipelineMode(InstantiationTask task) {
        if (task.getResultInfo() != null && !task.getResultInfo().isBlank()) {
            Map<String, Object> ri = parseJsonMap(task.getResultInfo());
            if (ri != null) {
                Object m = ri.get("pipelineMode");
                if (m != null && !String.valueOf(m).isBlank()) return String.valueOf(m);
            }
        }
        return (task.getDatasourceId() != null && !task.getDatasourceId().isBlank()) ? "db" : "ttl_only";
    }

    private String formatDateTime(LocalDateTime dt) {
        return dt == null ? "" : dt.format(PIPELINE_TS);
    }

    /** 获取本体 TTL 并修复常见语法问题（对应 _fetch_ttl_with_retry + _fix_ttl_content）。
     *  优先读取原始 TTL 文件（ttlPath，保留正确命名空间、SWRL 规则与命名个体），
     *  文件缺失/为空时才回退到 OWL 导出器（简化版，仅含类与属性）。 */
    private String fetchOntologyTtl(String ontologyId) {
        try {
            Ontology ontology = ontologyService.getById(ontologyId);
            String ttl = getTtlContent(ontology);
            if (ttl != null && !ttl.isBlank()) {
                return TtlSyntaxFixer.fixAll(ttl);
            }
        } catch (Exception e) {
            log.warn("读取本体原始TTL文件失败，回退到OWL导出器: {}", e.getMessage());
        }
        String ttl = ontologyService.exportOntology(ontologyId, "ttl");
        return (ttl != null) ? TtlSyntaxFixer.fixAll(ttl) : "";
    }

    /** 获取 base URI（对应 _get_base_uri_from_task）：TTL @prefix > propertyIri > 任务字段。 */
    private String computeBaseUri(InstantiationTask task, String ttlContent, List<Map<String, Object>> dpMappings) {
        if (ttlContent != null && !ttlContent.isEmpty()) {
            String ns = RmlEngineUtils.extractTtlNamespace(ttlContent);
            if (ns != null && !ns.isEmpty()) return ns;
        }
        if (dpMappings != null) {
            for (Map<String, Object> dp : dpMappings) {
                String iri = str(dp.get("propertyIri"));
                if (iri.contains("#")) return iri.substring(0, iri.lastIndexOf('#') + 1);
            }
            for (Map<String, Object> dp : dpMappings) {
                String iri = str(dp.get("propertyIri"));
                if (iri.contains("/")) return iri.substring(0, iri.lastIndexOf('/') + 1);
            }
        }
        return getBaseUri(task.getOntologyId());
    }

    /**
     * 方案1 流式读表并写 CSV：keyset 分页逐批读取 → 逐批写 CSV → 逐批释放，内存占用 ≈ 单批(1 万行)。
     * 同时收集前 sampleLimit 行抽样（供 RML join/值域检测）、总行数，以及 keepFull 时的全量行（供 rdf:List）。
     * 返回 [rowCount, incrementalFilterApplied ? 1 : 0]。
     */
    private long[] streamTableToCsv(String tbl, String dsId, String schema, String tableName,
            String since, String columnPatterns, Set<String> projectColumns,
            Map<String, String> tablePk, Map<String, List<String>> tablePkCols,
            Path outputDir,
            Map<String, String> csvPaths, java.util.concurrent.atomic.AtomicInteger sanitizedCount,
            List<Map<String, Object>> sampleOut, int sampleLimit, List<Map<String, Object>> fullRowsOut,
            Set<String> fullRowsCols, Map<String, String> columnDatatypes) {
        Path csvPath = outputDir.resolve(tbl + ".csv");
        String pkCol = tablePk.get(tbl);
        List<String> compositePkCols = tablePkCols != null ? tablePkCols.getOrDefault(tbl, List.of()) : List.of();
        boolean compositeKey = compositePkCols.size() > 1;
        // 无主键表：keyset 游标无法推进，旧实现退化 OFFSET 分页每页全表排序 O(n²)，
        // 大表(如 400 万行)会卡死。改走单次流式扫描（fetch-size 分批、不排序不跳页），O(n) 且内存有界。
        // 配置主键可能过期/缺失（selectedTables 里非空但 JDBC 元数据实际无主键），仍走 keyset 会退化成 OFFSET，
        // 故再以 JDBC getPrimaryKeys 为准兜底判定一次。
        boolean jdbcHasPk = !dataSourceService.getPrimaryKeyColumns(dsId, schema, tableName).isEmpty();
        if ((pkCol == null || pkCol.isEmpty() || !jdbcHasPk) && !compositeKey) {
            return streamNoPkTableToCsv(tbl, dsId, schema, tableName, since, columnPatterns, projectColumns,
                    csvPath, csvPaths, sanitizedCount, sampleOut, sampleLimit, fullRowsOut, fullRowsCols, columnDatatypes, null, List.of());
        }
        // DB 无主键但有复合键（复合主键/复合跨表关联键覆盖）：keyset 无法推进，改走单次流式扫描，
        // 仍按复合键列逐行物化 _pk_id（不注入 _row_id），保证扩展表与主表在同一复合业务键上合并为同一实例。
        if (!jdbcHasPk) {
            return streamNoPkTableToCsv(tbl, dsId, schema, tableName, since, columnPatterns, projectColumns,
                    csvPath, csvPaths, sanitizedCount, sampleOut, sampleLimit, fullRowsOut, fullRowsCols, columnDatatypes, pkCol, compositePkCols);
        }
        final RmlRuleGenerator.TableCsvSink[] sinkHolder = new RmlRuleGenerator.TableCsvSink[1];
        int keysetBatch = systemConfigService.getInt(
                SystemConfigService.KEY_INSTANTIATION_KEYSET_BATCH_ROWS,
                SystemConfigService.DEFAULT_INSTANTIATION_KEYSET_BATCH_ROWS);
        try {
            long[] res = dataSourceService.streamTableDataKeyset(dsId, schema, tableName, since, columnPatterns,
                    projectColumns, keysetBatch, row -> {
                try {
                    if (sinkHolder[0] == null) {
                        sinkHolder[0] = new RmlRuleGenerator.TableCsvSink(csvPath, new ArrayList<>(row.keySet()), pkCol, compositePkCols, sanitizedCount, columnDatatypes);
                    }
                    sinkHolder[0].writeRow(row);
                    if (sampleOut.size() < sampleLimit) {
                        sampleOut.add(row);
                    }
                    if (fullRowsOut != null) {
                        fullRowsOut.add(fullRowsCols == null || fullRowsCols.isEmpty() ? row : projectRow(row, fullRowsCols));
                    }
                } catch (IOException e) {
                    throw new RuntimeException("导出 CSV 失败: " + csvPath + " - " + e.getMessage(), e);
                }
            });
            if (sinkHolder[0] != null) {
                csvPaths.put(tbl, csvPath.toAbsolutePath().toString());
            }
            return res;
        } finally {
            if (sinkHolder[0] != null) {
                try {
                    sinkHolder[0].close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 无主键表单次流式读表并写 CSV：不排序不跳页，逐行回调写盘，内存同一时刻只驻留 fetch-size 批。
     *  复合键（compositePkCols.size() &gt; 1）非空时按复合键列物化 _pk_id；否则注入 _row_id。 */
    private long[] streamNoPkTableToCsv(String tbl, String dsId, String schema, String tableName,
            String since, String columnPatterns, Set<String> projectColumns, Path csvPath, Map<String, String> csvPaths,
            java.util.concurrent.atomic.AtomicInteger sanitizedCount, List<Map<String, Object>> sampleOut,
            int sampleLimit, List<Map<String, Object>> fullRowsOut, Set<String> fullRowsCols, Map<String, String> columnDatatypes,
            String pkCol, List<String> compositePkCols) {
        final RmlRuleGenerator.TableCsvSink[] sinkHolder = new RmlRuleGenerator.TableCsvSink[1];
        long[] res;
        try {
            res = dataSourceService.streamTableData(dsId, schema, tableName, since, columnPatterns, projectColumns, row -> {
                try {
                    if (sinkHolder[0] == null) {
                        // 无主键时 TableCsvSink 会注入 _row_id 作为稳定 subject 后缀（与旧路径行为一致）；
                        // 复合键（复合关联键覆盖）时则物化 _pk_id，保证与主表同身份。
                        sinkHolder[0] = new RmlRuleGenerator.TableCsvSink(csvPath, new ArrayList<>(row.keySet()), pkCol, compositePkCols, sanitizedCount, columnDatatypes);
                    }
                    sinkHolder[0].writeRow(row);
                    if (sampleOut.size() < sampleLimit) {
                        sampleOut.add(row);
                    }
                    if (fullRowsOut != null) {
                        fullRowsOut.add(fullRowsCols == null || fullRowsCols.isEmpty() ? row : projectRow(row, fullRowsCols));
                    }
                } catch (IOException e) {
                    throw new RuntimeException("导出 CSV 失败: " + csvPath + " - " + e.getMessage(), e);
                }
            });
        } finally {
            if (sinkHolder[0] != null) {
                try {
                    sinkHolder[0].close();
                } catch (IOException ignored) {
                }
            }
        }
        if (sinkHolder[0] != null) {
            csvPaths.put(tbl, csvPath.toAbsolutePath().toString());
        }
        return res;
    }

    /** customSql 模式结果一次性返回（无法 keyset 分页），复用同一 CSV 写入器写盘并收集抽样/全量/计数。返回行数。 */
    private long writeRowsToCsv(String tbl, List<Map<String, Object>> rows, Map<String, String> tablePk,
            Map<String, List<String>> tablePkCols,
            Path outputDir, Map<String, String> csvPaths, java.util.concurrent.atomic.AtomicInteger sanitizedCount,
            List<Map<String, Object>> sampleOut, int sampleLimit, List<Map<String, Object>> fullRowsOut,
            Set<String> fullRowsCols, Map<String, String> columnDatatypes) {
        if (rows == null || rows.isEmpty()) {
            return 0;
        }
        Path csvPath = outputDir.resolve(tbl + ".csv");
        List<String> compositePkCols = tablePkCols != null ? tablePkCols.getOrDefault(tbl, List.of()) : List.of();
        long count = 0;
        try (RmlRuleGenerator.TableCsvSink sink = new RmlRuleGenerator.TableCsvSink(
                csvPath, new ArrayList<>(rows.get(0).keySet()), tablePk.get(tbl), compositePkCols, sanitizedCount, columnDatatypes)) {
            for (Map<String, Object> row : rows) {
                sink.writeRow(row);
                if (sampleOut.size() < sampleLimit) {
                    sampleOut.add(row);
                }
                if (fullRowsOut != null) {
                    fullRowsOut.add(fullRowsCols == null || fullRowsCols.isEmpty() ? row : projectRow(row, fullRowsCols));
                }
                count++;
            }
        } catch (IOException e) {
            throw new RuntimeException("导出 CSV 失败: " + csvPath + " - " + e.getMessage(), e);
        }
        csvPaths.put(tbl, csvPath.toAbsolutePath().toString());
        return count;
    }

    /**
     * 裁剪行只保留指定列（rdf:List 生成只需 pkCol + rdf_list 列）。
     * 宽表大表的全量行若整列驻留内存会在读取阶段再次 OOM，这里在写入 fullRows 前裁剪。
     */
    private static Map<String, Object> projectRow(Map<String, Object> row, Set<String> cols) {
        Map<String, Object> p = new LinkedHashMap<>(Math.max(4, cols.size() * 4 / 3 + 1));
        for (String c : cols) {
            if (row.containsKey(c)) {
                p.put(c, row.get(c));
            }
        }
        // 无主键表的 _row_id 由 TableCsvSink 注入，是 rdf:List 主语的唯一稳定序号，必须随裁剪保留，
        // 否则 generateRdfListTriples 读不到 _row_id 主语塌缩。
        if (row.containsKey("_row_id") && !p.containsKey("_row_id")) {
            p.put("_row_id", row.get("_row_id"));
        }
        return p;
    }

    /** 执行 RMLMapper 子进程（对应 _run_rmlmapper）。并发串行化由 runPipelineGenerate 统一控制。 */
    private void runRmlMapper(Path rulesPath, Path instancesPath, String jobId) throws Exception {
        runRmlMapper(rulesPath, instancesPath, jobId, null);
    }

    /** RMLMapper 子进程，可显式指定序列化格式（-s，如 "ntriples"）。serialization 传 null 时按 -o 扩展名推断（.ttl→Turtle）。 */
    private void runRmlMapper(Path rulesPath, Path instancesPath, String jobId, String serialization) throws Exception {
        String jar = (rmlMapperPath == null || rmlMapperPath.isBlank()) ? "/opt/rmlmapper/rmlmapper.jar" : rmlMapperPath;
        if (!Files.exists(Paths.get(jar))) {
            throw new BusinessException("RMLMapper jar 不存在: " + jar);
        }
        String heapArg;
        if (isRmlMapperHeapAuto()) {
            heapArg = "-XX:MaxRAMPercentage=12.5";
        } else {
            heapArg = rmlMapperHeap.trim();
            if (!heapArg.startsWith("-Xmx")) {
                heapArg = "-Xmx" + heapArg;
            }
        }
        List<String> cmd = new ArrayList<>(List.of("java", heapArg, "-Dfile.encoding=UTF-8",
                "-jar", jar, "-m", rulesPath.toString(), "-o", instancesPath.toString()));
        if (serialization != null && !serialization.isBlank()) {
            cmd.add("-s");
            cmd.add(serialization);
        }
        cmd.add("--duplicates");

        appendStep5Log(jobId, "info", "RMLMapper: " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(rulesPath.getParent().toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        runningSubprocesses.put(jobId, process);
        appendStep5Log(jobId, "info", "RMLMapper 进程已启动 (PID=" + process.pid() + ")");

        // 后台线程消费 stdout/stderr：既保留日志，又避免 pipe 缓冲写满阻塞子进程；
        // 主线程用带心跳的 waitFor 兜底——原实现先 readLine 到流关闭才 waitFor，超时实际不生效。
        Thread drain = new Thread(() -> {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String s = line.strip();
                    if (!s.isEmpty()) appendStep5Log(jobId, "info", "RMLMapper: " + s);
                }
            } catch (IOException ignored) {
                // 进程被强制终止或流关闭，忽略
            }
        }, "rmlmapper-drain-" + jobId);
        drain.setDaemon(true);
        drain.start();

        try {
            int exit = waitSubprocessWithHeartbeat(process, drain, "RMLMapper", jobId);
            joinDrainQuietly(drain); // 进程已退出，等待 drain 线程读完剩余日志
            if (exit != 0) {
                throw new BusinessException("RMLMapper执行失败 (exit code " + exit + ")");
            }
        } finally {
            runningSubprocesses.remove(jobId, process);
        }
    }

    /** 等待 drain 线程读完剩余日志（不抛异常，30s 兜底）。 */
    private static void joinDrainQuietly(Thread drain) {
        try {
            drain.join(30_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 带心跳地等待子进程结束（总超时 = rmlMapperTimeout()，每 30s 打印一次「仍在运行」）。
     *  大映射/多 join 场景 SDM-RDFizer/RMLMapper 可能长时间无增量输出，此前进度停在 65% 时
     *  日志只剩启动命令行，无法区分「慢但活着」与「挂死」。配合 PYTHONUNBUFFERED 实时刷出子进程输出，
     *  心跳让进程死活与进度在日志里一目了然。返回子进程 exit code。 */
    private int waitSubprocessWithHeartbeat(Process process, Thread drain, String label, String jobId) throws Exception {
        long timeoutSec = rmlMapperTimeout();
        long startNanos = System.nanoTime();
        boolean finished = false;
        while (!finished) {
            // 用户取消：立即终止子进程并让上层 catch 标记 cancelled（不当作超时/失败）
            if (isCancelled(jobId)) {
                process.destroyForcibly();
                joinDrainQuietly(drain);
                throw new JobCancelledException(label + "已取消");
            }
            long remainingSec = timeoutSec - (System.nanoTime() - startNanos) / 1_000_000_000L;
            if (remainingSec <= 0) {
                process.destroyForcibly();
                joinDrainQuietly(drain);
                throw new BusinessException(label + "执行超时（" + timeoutSec + "秒）");
            }
            long waitSec = Math.min(30, remainingSec);
            try {
                finished = process.waitFor(waitSec, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                joinDrainQuietly(drain);
                throw new BusinessException(label + "执行被中断");
            }
            if (!finished) {
                // 用 waitFor 返回后的真实耗时，避免第一轮心跳报出「已 0s」的陈旧值
                long elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000L;
                appendStep5Log(jobId, "info", label + " 仍在运行（已 " + elapsedSec + "s，超时上限 " + timeoutSec + "s）");
            }
        }
        return process.exitValue();
    }

    /** 生成 SDM-RDFizer 配置文件（官方 [datasets]/[datasetN] 段名，冒号分隔）并落盘。
     *  remove_duplicate / enrichment / output_folder / all_in_one_file / number_of_datasets / ordered 为必填，
     *  output_format 可选（默认 n-triples，取值 n-triples/turtle）。映射走 CSV 源，无需 host/user/password/port/db。 */
    private Path writeSdmRdfizerConfig(Path rulesPath, Path outputFolder, Path configPath) throws IOException {
        Files.createDirectories(outputFolder);
        String config = "[datasets]\n"
                + "remove_duplicate: no\n"
                + "output_format: n-triples\n"
                + "enrichment: no\n"
                + "output_folder: " + outputFolder.toString().replace("\\", "/") + "\n"
                + "all_in_one_file: no\n"
                + "number_of_datasets: 1\n"
                + "ordered: no\n"
                + "\n"
                + "[dataset1]\n"
                + "name: ontomind_instances\n"
                + "mapping: " + rulesPath.toString().replace("\\", "/") + "\n";
        Files.writeString(configPath, config, StandardCharsets.UTF_8);
        return configPath;
    }

    /** 运行一次 SDM-RDFizer 子进程，返回其产出文件（N-Triples）。不负责转 Turtle 与清理，供单次/分块两路径复用。 */
    private Path runSdmRdfizerToNt(Path rulesPath, Path outputFolder, Path configPath, String jobId) throws Exception {
        writeSdmRdfizerConfig(rulesPath, outputFolder, configPath);
        String cmdPrefix = (sdmRdfizerCommand == null || sdmRdfizerCommand.isBlank())
                ? "python3 -m rdfizer" : sdmRdfizerCommand.trim();
        List<String> cmd = new ArrayList<>();
        for (String tok : cmdPrefix.split("\\s+")) {
            if (!tok.isBlank()) cmd.add(tok);
        }
        cmd.add("-c");
        cmd.add(configPath.toString());

        appendStep5Log(jobId, "info", "SDM-RDFizer: " + String.join(" ", cmd));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(rulesPath.getParent().toFile());
        pb.redirectErrorStream(true);
        // SDM-RDFizer 进度走 print()（管道下默认块缓冲），不设置会在进程退出前看不到任何增量输出，
        // 导致「卡在 65%」时无法区分慢与挂死。置 1 让 stdout/stderr 逐行刷出。
        pb.environment().put("PYTHONUNBUFFERED", "1");
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new BusinessException("SDM-RDFizer 无法启动（python3 或 rdfizer 模块缺失？）。请确认容器已安装 SDM-RDFizer，或改用 RMLMapper 引擎。原始错误: " + e.getMessage());
        }
        runningSubprocesses.put(jobId, process);
        appendStep5Log(jobId, "info", "SDM-RDFizer 进程已启动 (PID=" + process.pid() + ")");

        // 后台线程消费 stdout/stderr（同 runRmlMapper：避免 pipe 写满阻塞，主线程带心跳 waitFor 兜底）
        Thread drain = new Thread(() -> {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String s = line.strip();
                    if (!s.isEmpty()) appendStep5Log(jobId, "info", "SDM-RDFizer: " + s);
                }
            } catch (IOException ignored) {
                // 进程被强制终止或流关闭，忽略
            }
        }, "sdmrdfizer-drain-" + jobId);
        drain.setDaemon(true);
        drain.start();

        try {
            int exit = waitSubprocessWithHeartbeat(process, drain, "SDM-RDFizer", jobId);
            joinDrainQuietly(drain);
            if (exit != 0) {
                throw new BusinessException("SDM-RDFizer执行失败 (exit code " + exit + ")");
            }
        } finally {
            runningSubprocesses.remove(jobId, process);
        }

        // 扫描 output_folder 得到结果文件（文件名/格式随版本可能变化，取最大的一个）
        List<Path> produced;
        try (java.util.stream.Stream<Path> s = Files.list(outputFolder)) {
            produced = s.filter(Files::isRegularFile)
                    .sorted((a, b) -> Long.compare(sizeOf(b), sizeOf(a)))
                    .collect(Collectors.toList());
        }
        if (produced.isEmpty()) {
            throw new BusinessException("SDM-RDFizer未生成输出文件（目录为空）: " + outputFolder);
        }
        Path producedPath = produced.get(0);
        appendStep5Log(jobId, "info", "SDM-RDFizer 输出: " + producedPath.getFileName() + " (" + sizeOf(producedPath) + " 字节)");
        return producedPath;
    }

    /** N-Triples 文件 → Turtle 流式转换（Jena 按扩展名自动识别 N-Quads/N-Triples/Turtle）。 */
    private void convertNtToTurtle(Path ntPath, Path instancesPath) throws Exception {
        try (java.io.OutputStream out = Files.newOutputStream(instancesPath)) {
            // 注意：StreamRDFWriter 只注册了 TURTLE_BLOCKS/TURTLE_FLAT 两个流式 Turtle 变体，
            // 传 RDFFormat.TURTLE 会命中不到 factory 返回 null，导致 parse(null) 在 LangBase 里 NPE "dest is null"。
            org.apache.jena.riot.system.StreamRDF sink =
                    org.apache.jena.riot.system.StreamRDFWriter.getWriterStream(out, org.apache.jena.riot.RDFFormat.TURTLE_BLOCKS);
            if (sink == null) {
                throw new BusinessException("Jena 无法为 TURTLE 创建流式 writer（StreamRDFWriter 返回 null）");
            }
            org.apache.jena.riot.RDFParser.source(ntPath).parse(sink);
        }
    }

    /** 按对象属性连通分量把本体类拆成若干批：union-find 保证有对象属性关联的类尽量同批（其 join 保持真 join），
     *  每批类数不超过 maxPerBatch，超大分量在内部顺序切分（跨批关联由 RML 生成的 template 兜底，IRI 一致、语义无损）。
     *  返回每批类名集合，保持稳定顺序。 */
    private List<Set<String>> partitionClassesByObjectProps(Map<String, String> classTableMap,
            List<Map<String, Object>> opMappings, int maxPerBatch) {
        if (classTableMap == null || classTableMap.isEmpty()) return List.of();
        if (maxPerBatch <= 0 || classTableMap.size() <= maxPerBatch) {
            return List.of(new LinkedHashSet<>(classTableMap.keySet()));
        }
        // union-find：类为节点，对象属性为边
        Map<String, String> parent = new LinkedHashMap<>();
        for (String cls : classTableMap.keySet()) parent.put(cls, cls);
        if (opMappings != null) {
            for (Map<String, Object> op : opMappings) {
                String src = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                String tgt = str(op.get("targetClassLabel"));
                if (src.isEmpty() || tgt.isEmpty()) continue;
                parent.putIfAbsent(src, src);
                parent.putIfAbsent(tgt, tgt);
                String rs = findRoot(parent, src);
                String rt = findRoot(parent, tgt);
                if (!rs.equals(rt)) parent.put(rs, rt);
            }
        }
        // 按根分组（保持插入顺序）
        Map<String, List<String>> components = new LinkedHashMap<>();
        for (String cls : classTableMap.keySet()) {
            String root = findRoot(parent, cls);
            components.computeIfAbsent(root, k -> new ArrayList<>()).add(cls);
        }
        // 装箱：顺序填满一批即切，超大分量会被切分（template 兜底）
        List<Set<String>> batches = new ArrayList<>();
        List<String> cur = new ArrayList<>();
        for (List<String> comp : components.values()) {
            for (String cls : comp) {
                cur.add(cls);
                if (cur.size() >= maxPerBatch) {
                    batches.add(new LinkedHashSet<>(cur));
                    cur = new ArrayList<>();
                }
            }
        }
        if (!cur.isEmpty()) batches.add(new LinkedHashSet<>(cur));
        return batches;
    }

    /** union-find 带路径压缩的找根。 */
    private String findRoot(Map<String, String> parent, String x) {
        String p = parent.get(x);
        if (p == null || p.equals(x)) return x;
        String root = findRoot(parent, p);
        parent.put(x, root);
        return root;
    }

    /** 递归删除目录（失败忽略）。 */
    private void deleteDirQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
        } catch (IOException ignored) {}
    }

    /** 执行 SDM-RDFizer 子进程（单次，非分块）：产出 N-Triples → 转 Turtle 写入 instancesPath，再清理临时文件。 */
    private void runSdmRdfizer(Path rulesPath, Path instancesPath, String jobId) throws Exception {
        Path outputFolder = instancesPath.resolveSibling("sdm_output");
        Path configPath = instancesPath.resolveSibling("rdfizer_config.ini");
        Path producedPath = runSdmRdfizerToNt(rulesPath, outputFolder, configPath, jobId);
        convertNtToTurtle(producedPath, instancesPath);
        deleteDirQuietly(outputFolder);
        try {
            Files.deleteIfExists(configPath);
        } catch (IOException ignored) {}
    }

    /** RML 分块拆分结果：chunkRml = 分块表 + 其 join 父表（前向闭包）的映射，逐片跑；
     *  restRml = 其余表的映射，只跑一次，避免被分块循环重复生成。 */
    private static final class RmlChunkSplit {
        final String chunkRml;
        final String restRml;
        RmlChunkSplit(String chunkRml, String restRml) {
            this.chunkRml = chunkRml;
            this.restRml = restRml;
        }
    }

    /** 把整份 RML 拆成「分块表 + 其 join 父表（前向闭包）」与「其余表」两份。
     *  返回 null 表示拆分不安全或无益，调用方应退回旧行为（整份映射逐片跑）：
     *  <ul>
     *  <li>分块表在映射里找不到 TriplesMap；</li>
     *  <li>分块表被其它表作为 join 目标（rr:parentTriplesMap 反向引用），拆分会让那条 join 丢链接；</li>
     *  <li>其余表为空（所有表都在分块表的父表闭包里），拆了也没得省。</li>
     *  </ul> */
    private static RmlChunkSplit splitRmlForChunking(String rmlContent, String chunkedTable) {
        if (rmlContent == null || chunkedTable == null || chunkedTable.isBlank()) {
            return null;
        }
        // 1. 按 TriplesMap 切块（同一 TM 的多个 Turtle 段合并），header（@base/@prefix）单独保留
        LinkedHashMap<String, StringBuilder> tmMap = new LinkedHashMap<>();
        StringBuilder header = new StringBuilder();
        StringBuilder current = null;
        for (String line : rmlContent.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("<#") && t.endsWith(">")) {
                String id = t.substring(2, t.length() - 1);
                current = tmMap.computeIfAbsent(id, k -> new StringBuilder());
                current.append(line).append('\n');
            } else if (current != null) {
                current.append(line).append('\n');
            } else {
                header.append(line).append('\n');
            }
        }
        if (tmMap.isEmpty()) {
            return null;
        }

        // 2. 每个 TM 的源表与 join 父引用
        Pattern srcPat = Pattern.compile("rml:source\\s+\"([^\"]+)\"");
        Pattern parentPat = Pattern.compile("rr:parentTriplesMap\\s*<#([^>]+)>");
        Map<String, Set<String>> srcTables = new HashMap<>();
        Map<String, Set<String>> parents = new HashMap<>();
        for (Map.Entry<String, StringBuilder> e : tmMap.entrySet()) {
            String body = e.getValue().toString();
            Set<String> srcs = new LinkedHashSet<>();
            Matcher sm = srcPat.matcher(body);
            while (sm.find()) srcs.add(sm.group(1));
            srcTables.put(e.getKey(), srcs);
            Set<String> ps = new LinkedHashSet<>();
            Matcher pm = parentPat.matcher(body);
            while (pm.find()) ps.add(pm.group(1));
            parents.put(e.getKey(), ps);
        }

        // 3. 分块表对应的 TM id 集合
        String csvToken = chunkedTable + ".csv";
        Set<String> chunkTms = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> e : srcTables.entrySet()) {
            if (e.getValue().contains(csvToken)) chunkTms.add(e.getKey());
        }
        if (chunkTms.isEmpty()) {
            return null;
        }

        // 4. 分块表被其它表作为 join 目标（反向引用）→ 拆分会让该 join 丢链接
        for (Map.Entry<String, Set<String>> e : parents.entrySet()) {
            if (chunkTms.contains(e.getKey())) continue; // 分块表自身（含自引用）不算
            for (String p : e.getValue()) {
                if (chunkTms.contains(p)) return null;
            }
        }

        // 5. 前向闭包：分块表 + 它传递引用的所有父表（保证分块表的 join 在 chunkRml 内能解析）
        Set<String> closure = new LinkedHashSet<>(chunkTms);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> e : parents.entrySet()) {
                if (closure.contains(e.getKey())) {
                    for (String p : e.getValue()) {
                        if (closure.add(p)) changed = true;
                    }
                }
            }
        }

        // 6. 独立表 = 不在分块表父表闭包里的表（真正能从「只跑一次」获益）；为空则拆分无益
        Set<String> independent = new LinkedHashSet<>();
        for (String id : tmMap.keySet()) {
            if (!closure.contains(id)) independent.add(id);
        }
        if (independent.isEmpty()) {
            return null;
        }

        // 7. 独立表的前向闭包：独立表 + 它们传递引用的父表，保证独立表的 join 在 restRml 内能解析；
        //    不再无脑塞入分块表的所有父表，避免只被分块表 join、没被独立表引用的父表在 rest 里白多跑一遍（净回归）。
        Set<String> restClosure = new LinkedHashSet<>(independent);
        boolean rcChanged = true;
        while (rcChanged) {
            rcChanged = false;
            for (Map.Entry<String, Set<String>> e : parents.entrySet()) {
                if (restClosure.contains(e.getKey())) {
                    for (String p : e.getValue()) {
                        if (restClosure.add(p)) rcChanged = true;
                    }
                }
            }
        }

        // 8. 组装：chunkRml = 分块表父表闭包；restRml = 独立表闭包
        StringBuilder chunkRml = new StringBuilder(header);
        StringBuilder restRml = new StringBuilder(header);
        for (Map.Entry<String, StringBuilder> e : tmMap.entrySet()) {
            String id = e.getKey();
            if (closure.contains(id)) {
                chunkRml.append(e.getValue());
            }
            if (restClosure.contains(id)) {
                restRml.append(e.getValue());
            }
        }
        return new RmlChunkSplit(chunkRml.toString(), restRml.toString());
    }

    /** 把「其余表」映射单独跑一次 SDM-RDFizer，产出 N-Triples 追加到 out（其余表不再随分块每片重复）。 */
    private void runRestMappingOnce(Path baseDir, String jobId, String restRml, java.io.OutputStream out) throws Exception {
        Path restRules = baseDir.resolve("mapping_rules_rest.ttl");
        Files.writeString(restRules, restRml, StandardCharsets.UTF_8);
        Path restOut = baseDir.resolve("sdm_output_rest");
        Path restConfig = baseDir.resolve("rdfizer_config_rest.ini");
        appendStep5Log(jobId, "info", "其余表（非分块表）单独生成一次，不再每片重复...");
        Path produced = runSdmRdfizerToNt(restRules, restOut, restConfig, jobId);
        Files.copy(produced, out);
        appendStep5Log(jobId, "info", "其余表输出: " + produced.getFileName() + " (" + sizeOf(produced) + " 字节)");
        deleteDirQuietly(restOut);
        Files.deleteIfExists(restConfig);
        Files.deleteIfExists(restRules);
    }

    /** SDM-RDFizer 分块执行：把超大表切成多份 CSV，每份用重定向了 rml:source 的 RML 单独跑一次，
     *  产出的 N-Triples 顺序合并后一次性转 Turtle。仅单表分块（调用方保证 chunkedTable 唯一，避免破坏跨表 join 语义）。 */
    private void runSdmRdfizerChunked(Path rulesPath, Path instancesPath, String jobId,
            String rmlContent, String chunkedTable, List<Path> chunkCsvs) throws Exception {
        if (chunkedTable == null || chunkCsvs == null || chunkCsvs.isEmpty()) {
            runSdmRdfizer(rulesPath, instancesPath, jobId);
            return;
        }
        Path baseDir = instancesPath.getParent();
        String srcToken = "rml:source \"" + chunkedTable + ".csv\"";
        Path combinedNt = baseDir.resolve("instances_combined.nt");
        RmlChunkSplit split = splitRmlForChunking(rmlContent, chunkedTable);
        String chunkBaseRml = (split != null) ? split.chunkRml : rmlContent;
        if (split == null) {
            appendStep5Log(jobId, "info", "分块表参与跨表 join 或无独立表可省，其余表将随每片重复生成");
        }
        try (java.io.OutputStream out = Files.newOutputStream(combinedNt)) {
            if (split != null && !split.restRml.isBlank()) {
                runRestMappingOnce(baseDir, jobId, split.restRml, out);
            }
            for (int i = 0; i < chunkCsvs.size(); i++) {
                String chunkRel = chunkCsvs.get(i).getFileName().toString();
                String chunkRml = chunkBaseRml.replace(srcToken, "rml:source \"" + chunkRel + "\"");
                Path chunkRules = baseDir.resolve("mapping_rules_chunk_" + i + ".ttl");
                Files.writeString(chunkRules, chunkRml, StandardCharsets.UTF_8);
                Path chunkOutFolder = baseDir.resolve("sdm_output_chunk_" + i);
                Path chunkConfig = baseDir.resolve("rdfizer_config_chunk_" + i + ".ini");
                appendStep5Log(jobId, "info", "SDM-RDFizer 分块 " + (i + 1) + "/" + chunkCsvs.size() + ": " + chunkRel + " ...");
                Path produced = runSdmRdfizerToNt(chunkRules, chunkOutFolder, chunkConfig, jobId);
                Files.copy(produced, out);
                appendStep5Log(jobId, "info", "分块 " + (i + 1) + " 输出: " + produced.getFileName() + " (" + sizeOf(produced) + " 字节)");
                // 分块循环补齐 65→75 的细分进度（此前 9 片全程停在 65%，前端误判卡死）
                step5JobStatus.get(jobId).put("progress", 66 + (int) Math.round(8.0 * (i + 1) / chunkCsvs.size()));
                deleteDirQuietly(chunkOutFolder);
                Files.deleteIfExists(chunkConfig);
                Files.deleteIfExists(chunkRules);
            }
        }
        appendStep5Log(jobId, "success", "SDM-RDFizer 分块执行完成（" + chunkCsvs.size() + " 片），合并 N-Triples " + sizeOf(combinedNt) + " 字节");
        convertNtToTurtle(combinedNt, instancesPath);
        try {
            Files.deleteIfExists(combinedNt);
        } catch (IOException ignored) {}
    }

    /** 多批模式：为一组表运行 SDM-RDFizer（含单表 CSV 分块），把合并后的 N-Triples 写到 targetNt。
     *  分块阈值与单批一致（sdmChunkRows，默认 50 万行/片），仅分本批内行数最多的那张表。 */
    private void runSdmRdfizerBatchToNt(Path rulesPath, String jobId, String rmlContent,
            Set<String> batchTables, Map<String, Long> tableRowCounts, Map<String, String> csvPaths,
            Path targetNt) throws Exception {
        Path baseDir = rulesPath.getParent();
        String largest = null;
        long largestRows = 0;
        for (String tbl : batchTables) {
            Long c = tableRowCounts.get(tbl);
            if (c != null && c > largestRows) {
                largestRows = c;
                largest = tbl;
            }
        }
        List<Path> chunkCsvs = new ArrayList<>();
        String chunkedTable = null;
        if (largest != null && sdmChunkRows > 0 && largestRows > sdmChunkRows) {
            String csvPath = csvPaths.get(largest);
            if (csvPath != null && Files.exists(Paths.get(csvPath))) {
                chunkCsvs = RmlRuleGenerator.splitCsvIntoChunks(Paths.get(csvPath), (int) sdmChunkRows);
                if (!chunkCsvs.isEmpty()) chunkedTable = largest;
            }
        }
        if (chunkedTable == null || chunkCsvs.isEmpty()) {
            Path outputFolder = baseDir.resolve("sdm_output_batch_single");
            Path configPath = baseDir.resolve("rdfizer_config_batch_single.ini");
            Path produced = runSdmRdfizerToNt(rulesPath, outputFolder, configPath, jobId);
            Files.copy(produced, targetNt);
            deleteDirQuietly(outputFolder);
            Files.deleteIfExists(configPath);
            return;
        }
        String srcToken = "rml:source \"" + chunkedTable + ".csv\"";
        RmlChunkSplit split = splitRmlForChunking(rmlContent, chunkedTable);
        String chunkBaseRml = (split != null) ? split.chunkRml : rmlContent;
        if (split == null) {
            appendStep5Log(jobId, "info", "分块表参与跨表 join 或无独立表可省，其余表将随每片重复生成");
        }
        try (java.io.OutputStream out = Files.newOutputStream(targetNt)) {
            if (split != null && !split.restRml.isBlank()) {
                runRestMappingOnce(baseDir, jobId, split.restRml, out);
            }
            for (int i = 0; i < chunkCsvs.size(); i++) {
                String chunkRel = chunkCsvs.get(i).getFileName().toString();
                String chunkRml = chunkBaseRml.replace(srcToken, "rml:source \"" + chunkRel + "\"");
                Path chunkRules = baseDir.resolve("mapping_rules_chunk_" + i + ".ttl");
                Files.writeString(chunkRules, chunkRml, StandardCharsets.UTF_8);
                Path chunkOutFolder = baseDir.resolve("sdm_output_chunk_" + i);
                Path chunkConfig = baseDir.resolve("rdfizer_config_chunk_" + i + ".ini");
                appendStep5Log(jobId, "info", "SDM-RDFizer 分块 " + (i + 1) + "/" + chunkCsvs.size() + ": " + chunkRel + " ...");
                Path produced = runSdmRdfizerToNt(chunkRules, chunkOutFolder, chunkConfig, jobId);
                Files.copy(produced, out);
                deleteDirQuietly(chunkOutFolder);
                Files.deleteIfExists(chunkConfig);
                Files.deleteIfExists(chunkRules);
            }
        }
        appendStep5Log(jobId, "success", "SDM-RDFizer 分块执行完成（" + chunkCsvs.size() + " 片），合并 N-Triples " + sizeOf(targetNt) + " 字节");
    }

    /** 取文件大小（字节），文件不存在返回 0。 */
    private static long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    /** 解析 Step3 实例生成引擎参数（默认 auto；兼容 rmlmapper/rml、sdm_rdfizer 别名）。 */
    private static String resolveEngine(Object raw) {
        if (raw == null) return "auto";
        String s = raw.toString().trim().toLowerCase();
        if (s.isEmpty()) return "auto";
        if (s.contains("auto")) return "auto";
        if (s.contains("rml")) return "rmlmapper";
        if (s.contains("sdm") || s.contains("rdfizer")) return "sdm_rdfizer";
        return "auto";
    }

    /** 实例文件持久目录基路径：优先配置项 pipeline.instance.dir，留空回退系统临时目录/ontomind-pipeline。 */
    private Path instanceOutputBaseDir() {
        String base = pipelineInstanceDir;
        if (base == null || base.isBlank()) {
            base = Paths.get(System.getProperty("java.io.tmpdir"), "ontomind-pipeline").toString();
        }
        return Paths.get(base);
    }

    /** 某任务的实例工作目录（Step3 输出、Step5 流式加载源，任务结束后删除）。 */
    private Path instanceOutputDir(String taskId) {
        return instanceOutputBaseDir().resolve(taskId);
    }

    /** 合并后的实例 TTL 文件路径（本体 header + 流式实例体）。 */
    private Path mergedInstanceFile(String taskId) {
        return instanceOutputDir(taskId).resolve("merged.ttl");
    }

    /** 生成成功标记：instances.ttl 由子进程非原子直写，只有成功收尾才落该标记，防止崩溃后物化半成品。 */
    private Path instancesCompleteMarker(String taskId) {
        return instanceOutputDir(taskId).resolve("instances.ok");
    }

    private void markInstancesComplete(String taskId, String jobId) {
        try {
            Path marker = instancesCompleteMarker(taskId);
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, jobId == null ? "" : jobId, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("写入 instances.ok 标记失败: taskId={} error={}", taskId, e.getMessage());
        }
    }

    private void clearInstancesComplete(String taskId) {
        try {
            Files.deleteIfExists(instancesCompleteMarker(taskId));
        } catch (Exception ignored) {
            // 标记清理失败不影响主流程
        }
    }

    /** 旁路更新任务状态：重读实体只改状态，避免旧快照覆盖并发字段（同 ttlBackup 回写模式）。 */
    private void updateTaskStatusQuietly(String taskId, InstantiationTask.TaskStatus status) {
        try {
            InstantiationTask fresh = taskRepository.findById(taskId).orElse(null);
            if (fresh != null) {
                fresh.setStatus(status);
                taskRepository.save(fresh);
            }
        } catch (Exception e) {
            log.warn("更新任务状态失败: taskId={} status={} error={}", taskId, status, e.getMessage());
        }
    }

    /** RML 映射报告文件路径（Step3 生成后持久化，供刷新后读取与下载）。 */
    private Path rmlReportFile(String taskId) {
        return instanceOutputDir(taskId).resolve("mapping_report.json");
    }

    /** 持久化 RML 映射报告（结构化报告 + 原始 RML TTL + Markdown 渲染），失败仅告警不阻断生成。 */
    private void persistRmlReport(String taskId, Map<String, Object> rmlReport, String rmlContent, String rmlMarkdown) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("rmlReport", rmlReport);
            payload.put("rmlContent", rmlContent == null ? "" : rmlContent);
            payload.put("rmlMarkdown", rmlMarkdown == null ? "" : rmlMarkdown);
            Files.writeString(rmlReportFile(taskId), objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("持久化 RML 映射报告失败: {}", e.getMessage());
        }
    }

    /** 流式统计文件行数（不整串驻留内存）。 */
    private long countLines(Path file) throws IOException {
        try (java.util.stream.Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            return lines.count();
        }
    }

    /** 递归删除任务的实例工作目录（merged.ttl/instances.ttl/CSV 等残片），并移除行数缓存；失败仅告警不阻断任务删除。 */
    private void deleteInstanceOutputDir(String taskId) {
        try {
            Path dir = instanceOutputDir(taskId);
            if (Files.exists(dir)) {
                try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
                    walk.sorted(java.util.Comparator.reverseOrder())
                            .forEach(p -> {
                                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                            });
                }
            }
        } catch (IOException e) {
            log.warn("清理实例工作目录失败: taskId={} error={}", taskId, e.getMessage());
        }
        instanceLineCountCache.remove(taskId);
    }

    /** 逐表解析增量抽取配置：返回 [since, columnPatterns]，与 CSV 导出路径的 extractColumnPatterns/computeSinceTimestamp 口径一致。 */
    private String[] resolveTableExtraction(Map<String, Object> timeFilterConfig, String lastRunAt, String table) {
        Map<String, Object> tblConfig = RmlEngineUtils.resolveTableConfig(timeFilterConfig, table);
        String extractMode = str(tblConfig.get("extractMode"));
        if (extractMode.isEmpty()) extractMode = "full";
        String since = "incremental".equals(extractMode) ? RmlEngineUtils.computeSinceTimestamp(lastRunAt, tblConfig) : "";
        String columnPatterns = RmlEngineUtils.extractColumnPatterns(tblConfig);
        return new String[]{since, columnPatterns};
    }

    /**
     * 覆盖模式「换图不删图」：生成装载目标图 URI。覆盖时返回带时间戳后缀的新 URI（旧图变孤儿、仍可读，
     * 装载期间读者照常读旧数据，装载后元数据切到新图）；增量时返回原 URI（不换图，行为与现状一致）。
     */
    private String resolveLoadGraphUri(String instanceGraphUri, boolean overwrite) {
        if (!overwrite) {
            return instanceGraphUri;
        }
        // 先剥掉历史版本后缀，只保留一层新指纹；否则反复覆盖会把 graph_uri 叠到超出列宽
        return GraphUriUtil.nextVersionedUri(instanceGraphUri, System.currentTimeMillis());
    }

    /**
     * 覆盖模式装载成功后：把实例 graphUri 原子切到新图（tm_ontology_instance.graph_uri 一行 UPDATE，瞬时），
     * 清理旧图 Pellet 缓存，并把旧图（主图 + 规则/Pellet 溯源图，保留决策审计图）提交到后台异步删除——
     * 慢删除挪出关键路径，覆盖从「删旧 + 灌新」变成「灌新 + 切指针 + 后台删旧」。
     */
    private void finalizeOverwriteSwap(String tenantId, String instanceId, String oldGraphUri, String newGraphUri,
                                       java.util.function.BiConsumer<String, String> logSink) {
        if (oldGraphUri == null || oldGraphUri.equals(newGraphUri)) {
            return;
        }
        // 实例不存在时切指针会静默空转：新图成为没人引用的孤儿，调用方随后按实例元数据
        // 拼出的 base 图做统计/推理 → 图内无三元组、SWRL 0 命中。装载前已由
        // requireTargetInstance 拦掉该情况，这里保留告警便于旧调用方排查。
        if (!instanceRepository.existsById(instanceId)) {
            log.warn("[换图不删图] 目标实例不存在，跳过切指针（新图将成为孤儿）: instanceId={}, newGraphUri={}",
                    instanceId, newGraphUri);
            if (logSink != null) {
                logSink.accept("warn", "[换图不删图] 目标实例不存在，未切换 graph_uri（新图 "
                        + newGraphUri + " 将成为孤儿），请检查实例是否已被删除");
            }
            return;
        }
        try {
            instanceRepository.findById(instanceId).ifPresent(inst -> {
                inst.setGraphUri(newGraphUri);
                instanceRepository.save(inst);
            });
            // 实例级授权（scope=INSTANCE, scopeId=graphUri）随换图重绑，避免指向旧图的授权失效
            instanceGrantMaintainer.rebind(oldGraphUri, newGraphUri);
            reasoningService.clearPelletCache(tenantId, oldGraphUri);
        } catch (Exception e) {
            // 切指针失败不阻断主流程：新数据已灌入新图，但实例仍指向旧图（新图成孤儿），记 error 供排查
            log.error("[换图不删图] 元数据切指针失败: instanceId={}, oldUri={}, newUri={}, {}",
                    instanceId, oldGraphUri, newGraphUri, e.getMessage());
            if (logSink != null) {
                logSink.accept("warn", "[换图不删图] 实例 graph_uri 切换失败（数据已装入新图 "
                        + newGraphUri + "，实例仍指向旧图 " + oldGraphUri + "）: " + e.getMessage());
            }
        }
        // 旧图删除交给 TDB2 专用的后台删除执行器（分批让出写线程、装载/压缩期间只暂停不丢弃），
        // 不能占用 pipeline 的 ASYNC_EXECUTOR——暂停可能持续数小时，固定池槽位被占满会拖死流水线任务。
        reasoningService.deleteAllGraphsByUriPrefixAsync(tenantId, oldGraphUri);
    }

    /** 直接执行器装载结果：统计量 + 实际写入的命名图 URI（覆盖模式换图后与装载前的实例 graph_uri 不同）。 */
    private static final class DirectLoadResult {
        final ReasoningService.TtlLoadStats stats;
        final String graphUri;
        final String instanceId;

        DirectLoadResult(ReasoningService.TtlLoadStats stats, String graphUri, String instanceId) {
            this.stats = stats;
            this.graphUri = graphUri;
            this.instanceId = instanceId;
        }
    }

    /**
     * 解析并校验流水线目标本体实例。实例行不存在时必须直接失败：否则覆盖模式会按兜底 URI
     * 生成一个带 __v 后缀的新图，但没有任何元数据指向它（切指针空转），随后统计/推理仍按
     * base 图执行 → 「本体为空（图内无三元组）」、SWRL 0 命中，且新图成为孤儿。
     */
    private OntologyInstance requireTargetInstance(InstantiationTask task) {
        String instanceId = null;
        // 租户以 tm_instantiation_task.tenant_id 为准（非空列，创建/修改/调度/列表都用它）。
        // 不要拿 result_info.tenantId 覆盖：改租户时它可能是旧值，会导致装载写进旧租户数据集。
        String tenantId = task.getTenantId() != null ? task.getTenantId() : "default";
        if (task.getResultInfo() != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                Object v = ri.get("instanceId");
                instanceId = v == null ? null : String.valueOf(v);
            } catch (Exception ignored) {}
        }
        // 不再兜底到 'default'：旧代码在实例被删除、回滚清掉 resultInfo.instanceId 后，
        // 再次执行会静默按 default 实例/兜底 URI 装载，数据写进孤儿图且推理 0 命中。
        if (instanceId == null || instanceId.isBlank()) {
            throw new BusinessException("该流水线任务未绑定目标本体实例（原实例可能已被删除并回滚），"
                    + "请回到 Step1 重新选择实例后再执行");
        }
        OntologyInstance inst = instanceRepository.findById(instanceId).orElse(null);
        if (inst == null) {
            throw new BusinessException("目标本体实例不存在或已被删除: " + instanceId
                    + "，请回到 Step1 重新选择实例后再执行（否则数据会装入无元数据引用的孤立命名图）");
        }
        // 租户不一致必须在装载前拦下：装载用的是任务租户的 TDB2 数据集，而实例元数据属于另一个租户，
        // 写进去的图在该实例所属租户里根本不存在（跨租户写且永远查不到）。
        if (tenantId != null && !tenantId.isBlank() && !tenantId.equals(inst.getTenantId())) {
            throw new BusinessException("目标本体实例「" + inst.getName() + "」不属于任务所属租户（实例租户 "
                    + inst.getTenantId() + "，任务租户 " + tenantId + "），请回到 Step1 重新选择本租户的实例");
        }
        return inst;
    }

    /**
     * 直接执行器：把数据库行直接生成三元组流式写入 TDB2（不经 RML 引擎子进程、不经 TTL 序列化+解析）。
     * header（本体 schema）+ 实例三元组 + rdf:List 在同一写事务内完成；推理由调用方异步执行。
     */
    @SuppressWarnings("unchecked")
    private DirectLoadResult directLoadToTdb2(
            InstantiationTask task, String jobId, boolean overwrite, boolean isTtlOnly, boolean bulkLoad,
            DirectTripleLoader.DirectPlan plan, String headerTtl,
            Map<String, Map<String, Object>> tableKeyMap, List<String> datasourceIds,
            Map<String, String> tablePkMap, Map<String, List<String>> tablePkColsMap,
            Map<String, Set<String>> neededColsByTable, Map<String, Object> timeFilterConfig, String lastRunAt,
            Map<String, String> classTableMap, List<Map<String, Object>> dpMappings,
            Map<String, String> labelToIriShort, Map<String, String> classToBaseIriShort,
            String baseUri, Map<String, List<Map<String, Object>>> rdfListRows) {

        // 解析本体实例 URI / 租户 / 命名图（与 loadToJena 口径一致）
        String instanceId = null;
        // 租户只认任务列：result_info.tenantId 可能是改租户前的旧值（改租户不重写它时），
        // 用它决定装载数据集会造成跨租户写入。
        String tenantId = task.getTenantId() != null ? task.getTenantId() : "default";
        if (task.getResultInfo() != null) {
            try {
                Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                Object v = ri.get("instanceId");
                instanceId = v == null ? null : String.valueOf(v);
            } catch (Exception ignored) {}
        }
        final String resolvedInstanceId = instanceId;
        final String resolvedTenantId = tenantId;
        // requireTargetInstance 会校验绑定非空、实例存在、租户匹配；此后 instanceId 必非空。
        OntologyInstance targetInstance = requireTargetInstance(task);
        String graphUri = (targetInstance.getGraphUri() != null)
                ? targetInstance.getGraphUri()
                : "http://ontomind.com/instance/" + resolvedInstanceId;
        // 覆盖模式「换图不删图」：装进带时间戳后缀的新图（旧图变孤儿、后台删），增量模式装回原图
        final String graphForAsync = resolveLoadGraphUri(graphUri, overwrite);
        if (overwrite && !graphForAsync.equals(graphUri)) {
            appendStep5Log(jobId, "info", "覆盖模式（换图不删图）：装载到新图 " + graphForAsync + "，旧图 " + graphUri + " 将在装载后后台删除");
            // 旧图即将被替换：打断旧图在途推理，避免它继续占用 OxiRS/推理锁与新图推理竞争
            // （典型：重启后 startup-reasoning 正在旧图上跑前向链，与新图物化并发导致 OxiRS 超时）
            reasoningService.cancelInFlightReasoning(graphUri);
        }

        java.util.function.BiConsumer<String, String> logSink = (lvl, msg) -> appendStep5Log(jobId, lvl, msg);

        java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source =
                sink -> emitDirectTriples(jobId, plan, headerTtl, tableKeyMap, datasourceIds, tablePkMap, tablePkColsMap,
                        neededColsByTable, timeFilterConfig, lastRunAt, classTableMap, dpMappings, labelToIriShort,
                        classToBaseIriShort, baseUri, rdfListRows, sink);
        // 无论覆盖/增量都按 append 装载（覆盖走新图、增量走原图），不再在装载前清旧图
        ReasoningService.TtlLoadStats stats;
        if (bulkLoad) {
            // 大库直接执行器：三元组先落 skolem 化 NT 临时文件，再走 tdbloader 批量装载（替代流式逐条写，十几小时→分钟级）
            stats = reasoningService.loadTriplesIntoTdb2BulkWithStats(resolvedTenantId, graphForAsync, false, logSink,
                    isTtlOnly, () -> isCancelled(jobId), source);
        } else {
            stats = reasoningService.loadTriplesIntoTdb2WithStats(resolvedTenantId, graphForAsync, false, logSink, isTtlOnly, source);
        }
        // 覆盖：装载成功后切元数据指针 + 后台删旧图
        finalizeOverwriteSwap(resolvedTenantId, resolvedInstanceId, graphUri, graphForAsync, logSink);
        // 回传实际写入图：调用方的统计/推理/resultInfo 必须与它一致。不能再回读
        // tm_ontology_instance.graph_uri 推导——切指针失败或延迟时会把 base 图当目标，
        // 出现「装载成功但推理 0 命中、图内无三元组」。
        return new DirectLoadResult(stats, graphForAsync, resolvedInstanceId);
    }

    /** 直接执行器核心：按计划读 DB 行 → 生成三元组（header + 实例 + join + rdf:List）喂入 sink。
     *  sink 可为 TDB2 写 sink（loadTriplesIntoTdb2WithStats）或 Model 收集 sink（等价验证用）。 */
    private void emitDirectTriples(
            String jobId, DirectTripleLoader.DirectPlan plan, String headerTtl,
            Map<String, Map<String, Object>> tableKeyMap, List<String> datasourceIds,
            Map<String, String> tablePkMap, Map<String, List<String>> tablePkColsMap,
            Map<String, Set<String>> neededColsByTable, Map<String, Object> timeFilterConfig, String lastRunAt,
            Map<String, String> classTableMap, List<Map<String, Object>> dpMappings,
            Map<String, String> labelToIriShort, Map<String, String> classToBaseIriShort,
            String baseUri, Map<String, List<Map<String, Object>>> rdfListRows,
            org.apache.jena.riot.system.StreamRDF sink) {

        final org.apache.jena.graph.Node rdfType = org.apache.jena.graph.NodeFactory.createURI(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#type");
        final org.apache.jena.graph.Node owlNamed = org.apache.jena.graph.NodeFactory.createURI(
                "http://www.w3.org/2002/07/owl#NamedIndividual");
        final org.apache.jena.graph.Node rdfsLabelNode = org.apache.jena.graph.NodeFactory.createURI(
                "http://www.w3.org/2000/01/rdf-schema#label");
        // 对象属性 join：只持有「源侧」（维度表，行数少），遍历「目标侧」（事实表，行数多）。
        // 1:N 下若反向持有事实表全量主语会吃满内存（超大库 OOM）；List 兜底源键非唯一（N:1）时同键累积多个源主语。
        final Map<String, Map<String, java.util.List<String>>> joinMaps = new java.util.HashMap<>();

        // 1. 本体 header（schema）三元组
        if (headerTtl != null && !headerTtl.isBlank()) {
            org.apache.jena.rdf.model.Model hm = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
            org.apache.jena.riot.RDFParser.create().fromString(headerTtl)
                    .lang(org.apache.jena.riot.Lang.TURTLE).parse(hm);
            for (org.apache.jena.rdf.model.Statement st : hm.listStatements().toList()) {
                sink.triple(st.asTriple());
            }
        }

        // 2. 逐表流式读行 → 三元组（主语 + 类型 + label + 数据属性 + 模板直连对象属性），并为 join 建 hash map
        for (DirectTripleLoader.TripleMap map : plan.maps) {
            Map<String, Object> tinfo = tableKeyMap.get(map.table);
            if (tinfo == null) continue;
            String dsId = str(tinfo.get("datasource_id"));
            if (dsId.isEmpty() && !datasourceIds.isEmpty()) dsId = datasourceIds.get(0);
            String realName = str(tinfo.get("table_name"));
            if (realName.isEmpty()) realName = map.table;
            String schema = (String) tinfo.get("schema");
            List<String> compositePkCols = tablePkColsMap.getOrDefault(map.table, List.of());
            Set<String> projectCols = neededColsByTable.get(map.table);

            final long[] rowIdx = {0};
            String[] ext = resolveTableExtraction(timeFilterConfig, lastRunAt, map.table);
            try {
                dataSourceService.streamTableData(dsId, schema, realName, ext[0], ext[1], projectCols, row -> {
                    rowIdx[0]++;
                    if ((rowIdx[0] & 1023) == 0) checkCancelled(jobId);
                    String subject = DirectTripleLoader.subjectIri(map, row, compositePkCols, rowIdx[0]);
                    org.apache.jena.graph.Node s = org.apache.jena.graph.NodeFactory.createURI(subject);
                    if (map.classIri != null) {
                        sink.triple(org.apache.jena.graph.Triple.create(s, rdfType,
                                org.apache.jena.graph.NodeFactory.createURI(map.classIri)));
                    }
                    sink.triple(org.apache.jena.graph.Triple.create(s, rdfType, owlNamed));
                    if (map.labelCol != null) {
                        Object lv = row.get(map.labelCol);
                        if (lv != null) {
                            sink.triple(org.apache.jena.graph.Triple.create(s, rdfsLabelNode,
                                    org.apache.jena.graph.NodeFactory.createLiteralString(DirectTripleLoader.cellText(lv))));
                        }
                    }
                    for (DirectTripleLoader.DataProp dp : map.dataProps) {
                        Object v = row.get(dp.column);
                        if (v == null) continue;
                        sink.triple(org.apache.jena.graph.Triple.create(s,
                                org.apache.jena.graph.NodeFactory.createURI(dp.propIri),
                                DirectTripleLoader.literalNode(DirectTripleLoader.cellText(v), dp.datatypeIri)));
                    }
                    // 模板直连对象属性（同行直接构造目标 IRI，无 join）
                    for (DirectTripleLoader.ObjectProp op : plan.objectProps) {
                        if ("template".equals(op.mode) && map.mapId.equals(op.srcMapId)) {
                            Object v = row.get(op.templateCol);
                            if (v == null) continue;
                            String tgt = op.templatePrefix + "_" + DirectTripleLoader.cellText(v);
                            sink.triple(org.apache.jena.graph.Triple.create(s,
                                    org.apache.jena.graph.NodeFactory.createURI(op.propIri),
                                    org.apache.jena.graph.NodeFactory.createURI(tgt)));
                        }
                    }
                    // 本表作为 join 源：建 hash map（源 join 列值 -> 源主语列表）
                    for (DirectTripleLoader.ObjectProp op : plan.objectProps) {
                        if (("join".equals(op.mode) || "composite".equals(op.mode)) && map.mapId.equals(op.srcMapId)) {
                            Map<String, java.util.List<String>> m = joinMaps.computeIfAbsent(
                                    joinMapKey(op), k -> new java.util.HashMap<>());
                            m.computeIfAbsent(joinSourceKey(op, row), k -> new java.util.ArrayList<>()).add(subject);
                        }
                    }
                });
            } catch (RuntimeException e) {
                throw e;
            }
        }

        // 3. join / 复合 join 对象属性：遍历目标表（事实表），按目标 join 列值查源主语列表，逐条生成「源 -> 目标」三元组。
        for (DirectTripleLoader.ObjectProp op : plan.objectProps) {
            if (!("join".equals(op.mode) || "composite".equals(op.mode))) continue;
            Map<String, java.util.List<String>> jm = joinMaps.get(joinMapKey(op));
            if (jm == null || jm.isEmpty()) continue;
            DirectTripleLoader.TripleMap tgtMap = plan.mapsById.get(op.tgtMapId);
            if (tgtMap == null) continue;
            Map<String, Object> tinfo = tableKeyMap.get(tgtMap.table);
            if (tinfo == null) continue;
            String dsId = str(tinfo.get("datasource_id"));
            if (dsId.isEmpty() && !datasourceIds.isEmpty()) dsId = datasourceIds.get(0);
            String realName = str(tinfo.get("table_name"));
            if (realName.isEmpty()) realName = tgtMap.table;
            String schema = (String) tinfo.get("schema");
            List<String> compositePkCols = tablePkColsMap.getOrDefault(tgtMap.table, List.of());
            Set<String> projectCols = neededColsByTable.get(tgtMap.table);
            final long[] rowIdx = {0};
            String[] ext = resolveTableExtraction(timeFilterConfig, lastRunAt, tgtMap.table);
            try {
                dataSourceService.streamTableData(dsId, schema, realName, ext[0], ext[1], projectCols, row -> {
                    rowIdx[0]++;
                    if ((rowIdx[0] & 1023) == 0) checkCancelled(jobId);
                    java.util.List<String> srcs = jm.get(joinTargetKey(op, row));
                    if (srcs == null || srcs.isEmpty()) return;
                    String targetSubject = DirectTripleLoader.subjectIri(tgtMap, row, compositePkCols, rowIdx[0]);
                    for (String src : srcs) {
                        sink.triple(org.apache.jena.graph.Triple.create(
                                org.apache.jena.graph.NodeFactory.createURI(src),
                                org.apache.jena.graph.NodeFactory.createURI(op.propIri),
                                org.apache.jena.graph.NodeFactory.createURI(targetSubject)));
                    }
                });
            } catch (RuntimeException e) {
                throw e;
            }
        }

        // 4. rdf:List 多值属性（复用 generateRdfListTriples 的既有逻辑，解析后喂入 sink）
        String rdfListTtl = RmlRuleGenerator.generateRdfListTriples(
                dpMappings, classTableMap, baseUri, rdfListRows, labelToIriShort, tablePkMap, classToBaseIriShort);
        if (rdfListTtl != null && !rdfListTtl.isBlank()) {
            org.apache.jena.rdf.model.Model lm = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
            org.apache.jena.riot.RDFParser.create().fromString(rdfListTtl)
                    .lang(org.apache.jena.riot.Lang.TURTLE).parse(lm);
            for (org.apache.jena.rdf.model.Statement st : lm.listStatements().toList()) {
                sink.triple(st.asTriple());
            }
        }
    }

    /** 等价验证：收集直接执行器的实例三元组到 Model，与 RMLMapper 引擎产出（instances.ttl）逐三元组对比，
     *  打印总数 + 对称差异（仅直接有 / 仅 RML 有）样例。header 不参与对比（只比实例三元组）。 */
    @SuppressWarnings("unchecked")
    private void verifyDirectEquivalence(
            DirectTripleLoader.DirectPlan plan,
            Map<String, Map<String, Object>> tableKeyMap, List<String> datasourceIds,
            Map<String, String> tablePkMap, Map<String, List<String>> tablePkColsMap,
            Map<String, Set<String>> neededColsByTable, Map<String, Object> timeFilterConfig, String lastRunAt,
            Map<String, String> classTableMap, List<Map<String, Object>> dpMappings,
            Map<String, String> labelToIriShort, Map<String, String> classToBaseIriShort,
            String baseUri, Map<String, List<Map<String, Object>>> rdfListRows,
            Path rulesPath, Path instancesPath, String jobId) {
        try {
            // 1. 直接执行器实例三元组（header 传 null，只收集实例）
            org.apache.jena.rdf.model.Model directModel = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
            org.apache.jena.riot.system.StreamRDF collector = new org.apache.jena.riot.system.StreamRDFBase() {
                @Override public void triple(org.apache.jena.graph.Triple t) { directModel.getGraph().add(t); }
            };
            emitDirectTriples(jobId, plan, null, tableKeyMap, datasourceIds, tablePkMap, tablePkColsMap,
                    neededColsByTable, timeFilterConfig, lastRunAt, classTableMap, dpMappings,
                    labelToIriShort, classToBaseIriShort, baseUri, rdfListRows, collector);

            // 2. RML 引擎产出 instances.ttl（含 rdf:List 追加后的完整实例）
            runRmlMapper(rulesPath, instancesPath, jobId);
            org.apache.jena.rdf.model.Model rmlModel = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
            org.apache.jena.riot.RDFParser.create().source(instancesPath)
                    .lang(org.apache.jena.riot.Lang.TURTLE).parse(rmlModel);

            // 3. 对称差异
            org.apache.jena.rdf.model.Model onlyDirect = directModel.difference(rmlModel);
            org.apache.jena.rdf.model.Model onlyRml = rmlModel.difference(directModel);
            appendStep5Log(jobId, "info", String.format("[等价验证] 直接执行器 %d 条 vs RML 引擎 %d 条",
                    directModel.size(), rmlModel.size()));
            if (onlyDirect.isEmpty() && onlyRml.isEmpty()) {
                appendStep5Log(jobId, "success", "[等价验证] 实例三元组完全一致 ✅");
            } else {
                appendStep5Log(jobId, "warn", String.format("[等价验证] 不一致：仅直接执行器有 %d 条、仅 RML 引擎有 %d 条",
                        onlyDirect.size(), onlyRml.size()));
                int n = 0;
                for (org.apache.jena.rdf.model.Statement st : onlyDirect.listStatements().toList()) {
                    if (n++ >= 20) break;
                    appendStep5Log(jobId, "warn", "[等价验证] 仅直接: " + st);
                }
                n = 0;
                for (org.apache.jena.rdf.model.Statement st : onlyRml.listStatements().toList()) {
                    if (n++ >= 20) break;
                    appendStep5Log(jobId, "warn", "[等价验证] 仅RML: " + st);
                }
            }
        } catch (Exception e) {
            log.warn("[等价验证] 执行失败: {}", e.getMessage(), e);
            appendStep5Log(jobId, "warn", "[等价验证] 执行失败: " + e.getMessage());
        }
    }

    /** join hash map 的键：tgtMapId + 目标列（唯一标识每条对象属性 join；map 内实际存「源主语」，见 emitDirectTriples）。 */
    private static String joinMapKey(DirectTripleLoader.ObjectProp op) {
        return op.tgtMapId + "\u0000" + ("composite".equals(op.mode)
                ? String.join("\u0001", op.tgtCols) : op.tgtCol);
    }

    /** 目标行按 tgtCols 取值 —— join 查找键（遍历事实表时，用它反查源 map 里的源主语）。 */
    private static String joinTargetKey(DirectTripleLoader.ObjectProp op, Map<String, Object> row) {
        if ("composite".equals(op.mode)) {
            java.util.List<String> vals = new java.util.ArrayList<>();
            for (String c : op.tgtCols) vals.add(DirectTripleLoader.cellText(row.get(c)));
            return String.join("\u0001", vals);
        }
        return DirectTripleLoader.cellText(row.get(op.tgtCol));
    }

    /** 源行按 srcCols 取值 —— join 建键（读维度表时，源主语按此键入 map）。 */
    private static String joinSourceKey(DirectTripleLoader.ObjectProp op, Map<String, Object> row) {
        if ("composite".equals(op.mode)) {
            java.util.List<String> vals = new java.util.ArrayList<>();
            for (String c : op.srcCols) vals.add(DirectTripleLoader.cellText(row.get(c)));
            return String.join("\u0001", vals);
        }
        return DirectTripleLoader.cellText(row.get(op.srcCol));
    }

    /** 实例生成编排（对应 trigger_generate 的 run_generate）。 */
    @SuppressWarnings("unchecked")
    private void runPipelineGenerate(InstantiationTask task, String jobId, String engine, boolean skipMerge,
                                     boolean directLoad, boolean overwrite, boolean verify,
                                     boolean shaclEnabled, String shaclMode) {
        String taskId = task.getId();
        Path outputDir = instanceOutputDir(taskId);
        boolean acquired = false;
        // 新一次生成开始：旧的 instances.ttl 完整性标记立即失效（merged.ttl 是原子替换，不受影响）
        clearInstancesComplete(taskId);
        // 一键执行（directLoad）不经过调度器，执行记录需在此自行落库（调度器路径由调度器统一记录）
        final LocalDateTime runStartedAt = LocalDateTime.now();
        try {
            // 限流整个实例化 pipeline：单任务在「整表读取 + CSV 导出 + RMLMapper 子进程」阶段内存峰值大，
            // 并发叠加会撑爆容器；并发上限由系统配置参数 pipeline.rmlmapper.concurrency 运行时控制。
            acquirePipelineSlot();
            acquired = true;
            // 排队等槽位期间用户可能已点「停止」：入口即检查，避免把已取消的作业又置回 processing
            checkCancelled(jobId);
            Files.createDirectories(outputDir);
            step5JobStatus.get(jobId).put("status", "processing");
            appendStep5Log(jobId, "info", "====== 实例生成任务开始 ======");
            appendStep5Log(jobId, "info", "任务: " + task.getName() + " (" + taskId + ")");
            appendStep5Log(jobId, "info", "作业ID: " + jobId);
            appendStep5Log(jobId, "info", "实例生成引擎: " + ("auto".equals(engine) ? "自动（auto）"
                    : ("sdm_rdfizer".equals(engine) ? "SDM-RDFizer" : "RMLMapper")));
            step5JobStatus.get(jobId).put("progress", 5);

            // 1. 任务信息 / 增量时间配置
            String mode = resolvePipelineMode(task);
            String lastRunAt = formatDateTime(task.getLastScheduledRunAt());
            Map<String, Object> timeFilterConfig = parseJsonMap(task.getTimeFilterConfig());
            String since = RmlEngineUtils.computeSinceTimestamp(lastRunAt, timeFilterConfig);
            boolean incrementalMode = !since.isEmpty();
            if (incrementalMode) {
                appendStep5Log(jobId, "info", "增量模式: 仅抽取 since=" + since + " 之后的数据");
            }
            appendStep5Log(jobId, "success", "任务信息获取成功: " + task.getName() + " (模式: " + mode + ")");
            step5JobStatus.get(jobId).put("progress", 15);

            // 2. 获取本体 TTL
            appendStep5Log(jobId, "info", "正在获取本体 TTL 文件...");
            String ontologyId = task.getOntologyId();
            String ttlContent = "";
            if (ontologyId != null && !ontologyId.isBlank()) {
                try {
                    ttlContent = fetchOntologyTtl(ontologyId);
                    appendStep5Log(jobId, "success", "已从平台获取本体TTL (" + ttlContent.length() + " 字符)");
                } catch (Exception e) {
                    appendStep5Log(jobId, "warn", "从平台获取本体TTL失败，回退到本地缓存: " + e.getMessage());
                    ttlContent = task.getTtlBackup() != null ? task.getTtlBackup() : "";
                }
            }
            step5JobStatus.get(jobId).put("progress", 25);
            checkCancelled(jobId);

            // 3. 解析映射配置
            appendStep5Log(jobId, "info", "正在解析映射配置...");
            Map<String, Object> mapping = parseMappingsFromTask(task);
            List<Map<String, Object>> dpMappings = (List<Map<String, Object>>) mapping.get("dataPropertyMappings");
            List<Map<String, Object>> opMappings = (List<Map<String, Object>>) mapping.get("objectPropertyMappings");
            List<Map<String, Object>> tableJoinKeys = (List<Map<String, Object>>) mapping.get("tableJoinKeys");
            appendStep5Log(jobId, "success", "映射配置解析完成: " + dpMappings.size() + " 条数据属性, " + opMappings.size() + " 条对象属性"
                    + (tableJoinKeys == null || tableJoinKeys.isEmpty() ? "" : ", " + tableJoinKeys.size() + " 条跨表关联键"));
            if (opMappings.isEmpty()) {
                appendStep5Log(jobId, "warn", "未找到对象属性映射，如需对象属性关联请重新执行 Step2");
            }

            // 3.4 映射为空但有数据源时，按本体已声明的数据属性从 DB 表列自动匹配（不再凭空造属性）
            List<String> datasourceIds = resolveDatasourceIds(task);
            if (dpMappings.isEmpty() && !datasourceIds.isEmpty()) {
                appendStep5Log(jobId, "warn", "映射为空，尝试按本体已声明的数据属性自动匹配...");
                String tempBaseUri = computeBaseUri(task, ttlContent, List.of());
                Set<String> selectedTables = getSelectedTables(task);
                Map<String, Object> dsInfo = getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables);
                List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());
                dpMappings = TtlIriCorrector.autoGenerateMappingsFromDb(
                        tables, new ArrayList<>(selectedTables), ttlContent, tempBaseUri,
                        (lvl, msg) -> appendStep5Log(jobId, lvl, msg));
                if (!dpMappings.isEmpty()) {
                    appendStep5Log(jobId, "success", "自动匹配映射: " + dpMappings.size() + " 条");
                } else {
                    appendStep5Log(jobId, "warn", "自动匹配映射也为空（本体未声明数据属性或无匹配列），将无法从DB生成数据属性映射");
                }
            }

            // 3.5 IRI 修正
            if (!ttlContent.isEmpty() && !dpMappings.isEmpty()) {
                appendStep5Log(jobId, "info", "正在根据TTL本体修正属性IRI...");
                Set<String> joinColumns = new LinkedHashSet<>();
                for (Map<String, Object> op : opMappings) {
                    if (!str(op.get("matchedColumn")).isEmpty()) joinColumns.add(str(op.get("matchedColumn")));
                    if (!str(op.get("sourceMatchedColumn")).isEmpty()) joinColumns.add(str(op.get("sourceMatchedColumn")));
                }
                int corrected = TtlIriCorrector.correctPropertyIris(dpMappings, ttlContent, joinColumns);
                appendStep5Log(jobId, corrected > 0 ? "success" : "info",
                        corrected > 0 ? "已修正 " + corrected + " 条属性IRI" : "属性IRI无需修正");
            }
            if (!ttlContent.isEmpty() && !opMappings.isEmpty()) {
                appendStep5Log(jobId, "info", "正在根据TTL本体修正对象属性IRI...");
                int opCorrected = TtlIriCorrector.correctObjectPropertyIris(opMappings, dpMappings, ttlContent);
                appendStep5Log(jobId, opCorrected > 0 ? "success" : "info",
                        opCorrected > 0 ? "已修正 " + opCorrected + " 条对象属性IRI" : "对象属性IRI无需修正");
                appendStep5Log(jobId, "info", "正在根据TTL本体修正类IRI...");
                int classCorrected = TtlIriCorrector.correctClassIris(dpMappings, opMappings, ttlContent);
                appendStep5Log(jobId, classCorrected > 0 ? "success" : "info",
                        classCorrected > 0 ? "已修正 " + classCorrected + " 条类IRI" : "类IRI无需修正");
            }

            // 3.55 类 IRI 兜底：映射缺 classIri（旧映射 / tm_object_type 缺该类）时按 TTL 类的 label/local 补全，
            // 否则 RML 生成会回退成 Class0/Class1，实例 rdf:type 错位。
            if (!ttlContent.isEmpty() && (!dpMappings.isEmpty() || !opMappings.isEmpty())) {
                Map<String, Map<String, String>> ttlClasses = TtlIriCorrector.parseTtlClasses(ttlContent);
                int filled = fillMissingClassIris(dpMappings, ttlClasses);
                int opFilled = fillMissingObjectClassIris(opMappings, ttlClasses);
                if (filled + opFilled > 0) {
                    appendStep5Log(jobId, "info", "已按本体 TTL 补全 " + filled + " 条数据属性 / "
                            + opFilled + " 条对象属性映射的 classIri");
                }
            }

            // 3.6 数据属性类型以本体 rdfs:range 为准（兜底：旧映射/LLM 映射可能把日期时间误判成 xsd:string）
            if (!ttlContent.isEmpty() && !dpMappings.isEmpty()) {
                Map<String, String> ttlDataTypes = TtlIriCorrector.extractDataPropertyTypes(ttlContent);
                int temporalTypes = (int) ttlDataTypes.values().stream().filter(RmlEngineUtils::isTemporalDatatype).count();
                appendStep5Log(jobId, "info", "本体 rdfs:range 数据类型: " + ttlDataTypes.size()
                        + " 条（日期时间类 " + temporalTypes + " 条）"
                        + (ttlDataTypes.isEmpty() ? "；未解析到任何 range，检查 TTL 前缀/拼写" : ""));
                // 拼写异常/未注册的 XSD 类型（典型：xsd:datatime 少一个 e）不会参与日期时间修正，单独提示
                String suspiciousTypes = ttlDataTypes.entrySet().stream()
                        .filter(e -> e.getValue() != null && e.getValue().toLowerCase().startsWith("xsd:")
                                && RmlEngineUtils.canonicalXsdDatatype(e.getValue()) == null)
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .limit(10)
                        .collect(java.util.stream.Collectors.joining(", "));
                if (!suspiciousTypes.isEmpty()) {
                    appendStep5Log(jobId, "warn", "本体 range 存在拼写异常/未注册的 XSD 类型（不会做类型修正）: " + suspiciousTypes);
                }
                int dtFixed = applyTemporalOntologyDataTypes(dpMappings, ttlDataTypes);
                if (dtFixed > 0) {
                    appendStep5Log(jobId, "info", "已按本体 rdfs:range 修正 " + dtFixed + " 条数据属性类型（如 xsd:dateTime）");
                }
            }

            String baseUri = computeBaseUri(task, ttlContent, dpMappings);
            appendStep5Log(jobId, "info", "Base URI: " + baseUri);
            step5JobStatus.get(jobId).put("progress", 35);
            checkCancelled(jobId);

            // 4. 读取 DB 数据并生成 RDF 个体
            int totalProcessed = 0;
            boolean hasDbData = false;
            String outputTtl = "";

            if (!datasourceIds.isEmpty() && !dpMappings.isEmpty()) {
                appendStep5Log(jobId, "info", "正在从数据源读取数据...");
                Set<String> selectedTables = getSelectedTables(task);
                Map<String, Object> dsInfo = getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables);
                List<Map<String, Object>> allTables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());

                List<String> allAvailableTables = new ArrayList<>();
                Map<String, Map<String, Object>> tableKeyMap = new LinkedHashMap<>();
                Map<String, List<String>> tableColumnsMap = new LinkedHashMap<>();
                Map<String, String> tablePkMap = new LinkedHashMap<>();
                Map<String, List<String>> tablePkColsMap = new LinkedHashMap<>();
                for (Map<String, Object> t : allTables) {
                    String key = tableKey(t);
                    String realName = str(t.get("tableName")).isEmpty() ? str(t.get("name")) : str(t.get("tableName"));
                    String schema = str(t.get("schema"));
                    String dsId = str(t.get("datasourceId"));
                    List<String> colNames = new ArrayList<>();
                    Object colsObj = t.get("columns");
                    if (colsObj instanceof List) {
                        for (Object co : (List<Object>) colsObj) {
                            if (co instanceof Map) {
                                String cn = str(((Map<String, Object>) co).get("name"));
                                if (!cn.isEmpty()) colNames.add(cn);
                            }
                        }
                    }
                    if (key.isEmpty()) continue;
                    allAvailableTables.add(key);
                    Map<String, Object> tinfo = new LinkedHashMap<>();
                    tinfo.put("datasource_id", dsId);
                    tinfo.put("table_name", realName);
                    tinfo.put("schema", schema.isEmpty() ? null : schema);
                    tinfo.put("columns", colNames);
                    tableKeyMap.put(key, tinfo);
                    tableColumnsMap.put(key, colNames);
                    String pkCol = null;
                    List<String> pkCols = List.of();
                    Object pkObj = t.get("primaryKey");
                    if (pkObj instanceof List && !((List<?>) pkObj).isEmpty()) {
                        List<String> pkList = new ArrayList<>();
                        for (Object o : (List<?>) pkObj) {
                            if (o != null && !String.valueOf(o).isBlank()) pkList.add(String.valueOf(o));
                        }
                        if (!pkList.isEmpty()) {
                            pkCols = pkList;
                            // 复合主键：实例身份改用确定性代理列 _pk_id（rr:template 只能引用单列），
                            // 由 TableCsvSink 在 CSV 物化时逐行计算；单列主键沿用原列名。
                            pkCol = pkList.size() > 1 ? CompositeKeyUtil.SURROGATE_COL : pkList.get(0);
                        }
                    }
                    tablePkMap.put(key, pkCol);
                    tablePkColsMap.put(key, pkCols);
                }

                // 推断 class->table 映射
                Map<String, String> classTableMap = new LinkedHashMap<>();
                LinkedHashSet<String> mappedClassesSet = new LinkedHashSet<>();
                for (Map<String, Object> dp : dpMappings) {
                    String c = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    if (!c.isEmpty()) mappedClassesSet.add(c);
                }
                for (Map<String, Object> op : opMappings) {
                    String c = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                    if (!c.isEmpty()) mappedClassesSet.add(c);
                    String tgt = str(op.get("targetClassLabel"));
                    if (!tgt.isEmpty()) mappedClassesSet.add(tgt);
                }
                List<String> mappedClasses = new ArrayList<>(mappedClassesSet);
                List<String> candidateTables = !selectedTables.isEmpty() ? new ArrayList<>(selectedTables) : allAvailableTables;

                // —— 优先采用 Step2 AI 已算好的「匹配表」，避免对中文类名二次猜测误配到别的表（导致 SDM-RDFizer "attribute missing"）——
                // dp.tableName / op.sourceTableName / op.targetTableName 是建模阶段做过列存在性校验的结果（置信度 9）。
                // 这里仅做 key 归一化：AI 给的是裸表名，而 allAvailableTables 的 key 可能是 schema/数据源限定名。
                Map<String, String> bareNameToKey = new LinkedHashMap<>();
                for (String key : allAvailableTables) {
                    Map<String, Object> tinfo = tableKeyMap.get(key);
                    String bare = tinfo != null ? str(tinfo.get("table_name")) : key;
                    if (!bare.isEmpty()) bareNameToKey.putIfAbsent(bare, key);
                }
                Set<String> availableTableSet = new LinkedHashSet<>(allAvailableTables);
                for (Map<String, Object> dp : dpMappings) {
                    String c = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    String tbl = resolveTableKey(str(dp.get("tableName")), availableTableSet, bareNameToKey);
                    // 归一化 tableName 到全局 tableKey：供 generateRmlRules 按 (类, 表) 分组生成 TriplesMap，
                    // 避免扩展表字段被误当成主表列（列名恰好同名时取错列，或列不存在被跳过）。
                    if (tbl != null) dp.put("tableName", tbl);
                    if (!c.isEmpty() && tbl != null) classTableMap.putIfAbsent(c, tbl);
                }
                for (Map<String, Object> op : opMappings) {
                    String src = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                    String srcTbl = resolveTableKey(str(op.get("sourceTableName")), availableTableSet, bareNameToKey);
                    // 用 put 覆盖数据属性同名类的表映射：用户在 Step2 修正对象属性的「源类匹配表/目标类匹配表」后，
                    // 该显式表名应优先于数据属性 tableName（后者可能仍是 AI 未修正的旧值），否则修改保存后不生效。
                    if (!src.isEmpty() && srcTbl != null) classTableMap.put(src, srcTbl);
                    String tgt = str(op.get("targetClassLabel"));
                    String tgtTbl = resolveTableKey(str(op.get("targetTableName")), availableTableSet, bareNameToKey);
                    if (!tgt.isEmpty() && tgtTbl != null) classTableMap.put(tgt, tgtTbl);
                }

                // 构建类标签 → IRI 短名映射（前置到类-表匹配之前，供并列得分 tie-break 使用）
                Map<String, String> labelToIriShort = new LinkedHashMap<>();
                for (Map<String, Object> dp : dpMappings) {
                    String lbl = str(dp.get("className"));
                    if (lbl.isEmpty()) lbl = str(dp.get("classLabel"));
                    String iri = str(dp.get("classIri"));
                    // 只登记完整 IRI：短名/伪类（如历史遗留的 "Class0"）留空，交给下面按 TTL 解析或跳过，
                    // 避免把非本体类当成真实类生成 baseUri+短名 的伪 IRI。
                    if (looksLikeFullIri(iri)) {
                        if (lbl.isEmpty()) lbl = RmlEngineUtils.getIriShort(iri);
                        labelToIriShort.put(lbl, RmlEngineUtils.getIriShort(iri));
                    }
                }
                // 对象属性侧同样注册：只作为对象属性源类/目标类出现、没有任何数据属性映射的类
                // （典型：台区15分钟线损/台区线损异常诊断这类表内派生类）此前只按 dp 注册，
                // 会被下面兜底成 Class0/Class1，实例被写成 rdf:type :Class0 的空壳主体，
                // 对象属性 join 指向它、SWRL 规则引用真实类 IRI 时全部 0 命中。
                // dp 侧先注册（putIfAbsent），保持既有优先级。
                for (Map<String, Object> op : opMappings) {
                    String srcLbl = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                    String srcIri = str(op.get("classIri"));
                    if (looksLikeFullIri(srcIri)) {
                        if (srcLbl.isEmpty()) srcLbl = RmlEngineUtils.getIriShort(srcIri);
                        labelToIriShort.putIfAbsent(srcLbl, RmlEngineUtils.getIriShort(srcIri));
                    }
                    String tgtLbl = str(op.get("targetClassLabel"));
                    String tgtIri = str(op.get("targetClassIri"));
                    if (looksLikeFullIri(tgtIri)) {
                        if (tgtLbl.isEmpty()) tgtLbl = RmlEngineUtils.getIriShort(tgtIri);
                        if (!tgtLbl.isEmpty()) {
                            labelToIriShort.putIfAbsent(tgtLbl, RmlEngineUtils.getIriShort(tgtIri));
                        }
                    }
                }
                // 不回退造 Class0/Class1，也不用裸类名当 IRI：本体 TTL 里不存在的类不主动补全，
                // 直接跳过该类的映射并告警（伪类会让实例 rdf:type 错位，SWRL/对象属性 join 全部落空）。
                Map<String, Map<String, String>> ttlClassesForRml =
                        (ttlContent == null || ttlContent.isBlank()) ? Map.of() : TtlIriCorrector.parseTtlClasses(ttlContent);
                if (labelToIriShort.isEmpty()) {
                    // 兜底映射同样只接受 TTL 中真实存在的类，短名/裸类名一律不作数
                    Map<String, String> simple = RmlEngineUtils.buildSimpleLabelToIri(dpMappings);
                    for (Map.Entry<String, String> e : simple.entrySet()) {
                        String ttlIri = matchTtlClassIri(ttlClassesForRml, e.getKey());
                        if (ttlIri.isEmpty()) ttlIri = matchTtlClassIri(ttlClassesForRml, e.getValue());
                        if (!ttlIri.isEmpty()) {
                            labelToIriShort.put(e.getKey(), RmlEngineUtils.getIriShort(ttlIri));
                        }
                    }
                }
                java.util.Set<String> skippedClasses = new java.util.LinkedHashSet<>();
                java.util.Iterator<String> clsIt = mappedClasses.iterator();
                while (clsIt.hasNext()) {
                    String clsName = clsIt.next();
                    if (labelToIriShort.containsKey(clsName)) continue;
                    String ttlIri = matchTtlClassIri(ttlClassesForRml, clsName);
                    if (!ttlIri.isEmpty()) {
                        labelToIriShort.put(clsName, RmlEngineUtils.getIriShort(ttlIri));
                        continue;
                    }
                    clsIt.remove();
                    classTableMap.remove(clsName);
                    skippedClasses.add(clsName);
                    appendStep5Log(jobId, "warn", "类 '" + clsName
                            + "' 不在本体 TTL 中且映射缺少 classIri，跳过该类映射（不生成 ClassN 伪类；请回 Step2 补全 classIri 或检查本体）");
                }
                if (!skippedClasses.isEmpty()) {
                    dpMappings.removeIf(dp -> {
                        String c = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                        return skippedClasses.contains(c);
                    });
                    opMappings.removeIf(op -> {
                        String src = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                        String tgt = str(op.get("targetClassLabel"));
                        return skippedClasses.contains(src) || skippedClasses.contains(tgt);
                    });
                    appendStep5Log(jobId, "warn", "已跳过 " + skippedClasses.size() + " 个 TTL 未声明类的映射: " + skippedClasses);
                }

                for (String clsName : mappedClasses) {
                    if (classTableMap.containsKey(clsName)) continue; // 已由 Step2 匹配表确定，跳过二次猜测
                    String matched = RmlEngineUtils.matchTableForClass(clsName, candidateTables);
                    if (matched != null) {
                        classTableMap.put(clsName, matched);
                    } else if (mappedClasses.size() == 1 && candidateTables.size() == 1) {
                        classTableMap.put(clsName, candidateTables.get(0));
                    } else if (!candidateTables.isEmpty()) {
                        String bestTbl = null;
                        int bestScore = 0;
                        String iriShort = labelToIriShort.getOrDefault(clsName, clsName);
                        // 遍历全部候选表：去掉原先前 10 张的截断，避免目标表被截断在视野之外
                        for (String tbl : candidateTables) {
                            List<String> tblCols = tableColumnsMap.getOrDefault(tbl, List.of());
                            if (tblCols.isEmpty()) continue;
                            Set<String> lower = new LinkedHashSet<>();
                            for (String c : tblCols) lower.add(c.toLowerCase());
                            int score = 0;
                            for (Map<String, Object> dp : dpMappings) {
                                String dpc = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                                if (dpc.equals(clsName)) {
                                    String col = str(dp.get("column"));
                                    if (!col.isEmpty() && lower.contains(col.toLowerCase())) score++;
                                }
                            }
                            // 得分相同时，优先选择表名（或裸表名）与类 IRI 短名一致的表
                            Map<String, Object> tinfo = tableKeyMap.get(tbl);
                            String bareTbl = tinfo != null ? str(tinfo.get("table_name")) : "";
                            boolean iriMatch = tbl.equalsIgnoreCase(iriShort)
                                    || tbl.replace("_", "").equalsIgnoreCase(iriShort.replace("_", ""))
                                    || (!bareTbl.isEmpty()
                                            && (bareTbl.equalsIgnoreCase(iriShort)
                                            || bareTbl.replace("_", "").equalsIgnoreCase(iriShort.replace("_", ""))));
                            if (score > bestScore || (score == bestScore && iriMatch)) {
                                bestScore = score;
                                bestTbl = tbl;
                            }
                        }
                        if (bestTbl != null) classTableMap.put(clsName, bestTbl);
                    }
                }
                appendStep5Log(jobId, "info", "类-表匹配结果: " + classTableMap);

                // 3.6 对象属性映射丢失时从 TTL 自动推断
                if (!ttlContent.isEmpty() && opMappings.isEmpty()) {
                    appendStep5Log(jobId, "info", "对象属性映射为空，尝试从本体 TTL 自动推断...");
                    List<Map<String, Object>> autoOp = TtlIriCorrector.autoGenerateOpMappingsFromTtl(ttlContent, dpMappings, labelToIriShort);
                    if (!autoOp.isEmpty()) {
                        opMappings = autoOp;
                        appendStep5Log(jobId, "success", "从 TTL 自动推断出 " + opMappings.size() + " 条对象属性映射");
                        TtlIriCorrector.correctObjectPropertyIris(opMappings, dpMappings, ttlContent);
                        TtlIriCorrector.correctClassIris(dpMappings, opMappings, ttlContent);
                    } else {
                        appendStep5Log(jobId, "info", "TTL 中未找到可匹配的对象属性");
                    }
                }

                // 生成前置校验：规则 body 依赖的 (类, 数据属性) 是否都有 Step2 映射，缺失即该规则必 0 命中
                warnMissingRuleBodyMappings(jobId, ttlContent, dpMappings, classTableMap, tableColumnsMap);

                // 用户可在 Step2「跨表关联键」里显式改主表（tableJoinKeys[].mainTable），覆盖「数据属性里第一张表」
                // 的默认判定，解决 AI 自动映射把主表/扩展表判反的问题。须在 classTableMap 构建完成后、且早于
                // 复合跨表关联键（用 classTableMap 反查主表）与 tablesToQuery 派生之前应用，保证全链路一致。
                if (tableJoinKeys != null) {
                    for (Map<String, Object> jk : tableJoinKeys) {
                        if (jk == null) continue;
                        String jkCls = str(jk.get("className"));
                        String mt = str(jk.get("mainTable"));
                        if (jkCls.isEmpty() || mt.isEmpty()) continue;
                        String mtKey = resolveTableKey(mt, availableTableSet, bareNameToKey);
                        if (mtKey != null && !mtKey.isEmpty() && !mtKey.equals(classTableMap.get(jkCls))) {
                            appendStep5Log(jobId, "info", "跨表关联键：类 " + jkCls + " 主表由 "
                                    + classTableMap.get(jkCls) + " 改为 " + mtKey);
                            classTableMap.put(jkCls, mtKey);
                        }
                    }
                }

                Set<String> tablesToQuery = new LinkedHashSet<>(classTableMap.values());
                // 主表 + 扩展表合并为一个对象：数据属性的 tableName 可能指向非主表（扩展表），
                // 这些表同样要查询并导出 CSV，否则 generateRmlRules 按 (类, 表) 分组生成时扩展表无数据、其字段仍会丢失。
                for (Map<String, Object> dp : dpMappings) {
                    String tbl = str(dp.get("tableName"));
                    if (!tbl.isEmpty() && allAvailableTables.contains(tbl)) {
                        tablesToQuery.add(tbl);
                    }
                }
                for (Map<String, Object> op : opMappings) {
                    String tgtClass = str(op.get("targetClassLabel"));
                    if (tgtClass.isEmpty() || classTableMap.containsKey(tgtClass)) continue;
                    String tgtCol = str(op.get("targetMatchedColumn")).isEmpty() ? str(op.get("matchedColumn")) : str(op.get("targetMatchedColumn"));
                    String tgtTableExplicit = str(op.get("targetTableName"));
                    if (!tgtTableExplicit.isEmpty() && allAvailableTables.contains(tgtTableExplicit)) {
                        classTableMap.put(tgtClass, tgtTableExplicit);
                        tablesToQuery.add(tgtTableExplicit);
                    } else if (!tgtCol.isEmpty()) {
                        List<String> cand = !selectedTables.isEmpty() ? new ArrayList<>(selectedTables) : allAvailableTables;
                        for (String tbl : cand) {
                            List<String> cols = tableColumnsMap.getOrDefault(tbl, List.of());
                            Set<String> lower = new LinkedHashSet<>();
                            for (String c : cols) lower.add(c.toLowerCase());
                            if (lower.contains(tgtCol.toLowerCase())) {
                                classTableMap.put(tgtClass, tbl);
                                tablesToQuery.add(tbl);
                                break;
                            }
                        }
                    }
                }
                appendStep5Log(jobId, "info", "需查询的表: " + tablesToQuery);

                // 复合跨表关联键：同一类跨多张表时，若用户配置的关联键是复合键（多列，如 meter_asset_code,data_time），
                // 把该表的实例身份统一改为按关联键列计算的确定性代理列 _pk_id（覆盖其自身主键），
                // 使主表与扩展表在同一复合业务键上合并为同一实例。单列关联键仍走 RmlRuleGenerator 既有单列覆盖逻辑。
                // 主表键列按类提取（mainKeyColumn 可复合），扩展表键列按 (类,扩展表) 提取（joinKeyColumn 可复合）。
                Map<String, List<String>> compositeJoinKeyCols = new LinkedHashMap<>(); // tableKey → 关联键列（有序，已解析为真实列名）
                if (tableJoinKeys != null) {
                    for (Map<String, Object> jk : tableJoinKeys) {
                        if (jk == null) continue;
                        String jkCls = str(jk.get("className"));
                        if (jkCls.isEmpty()) continue;
                        String mainTbl = classTableMap.get(jkCls);
                        List<String> mainCols = splitColumns(str(jk.get("mainKeyColumn")));
                        List<String> joinCols = splitColumns(str(jk.get("joinKeyColumn")));
                        if (mainTbl != null && !mainTbl.isEmpty() && mainCols.size() > 1) {
                            List<String> resolved = resolveExactColumns(mainCols, tableColumnsMap.getOrDefault(mainTbl, List.of()));
                            if (resolved.size() == mainCols.size()) {
                                compositeJoinKeyCols.put(mainTbl, resolved);
                            } else {
                                appendStep5Log(jobId, "warn", "复合跨表关联键：主表 " + mainTbl + " 的键列 " + mainCols
                                        + " 有列不存在，忽略主表复合键覆盖（改用该表自身主键）");
                            }
                        }
                        String extTblKey = resolveTableKey(str(jk.get("tableName")), availableTableSet, bareNameToKey);
                        // 归一化扩展表名为全局 tableKey（LLM 输出可能是裸表名），使 RmlRuleGenerator 按 (类,表) 匹配到关联键，
                        // 单列/复合关联键都依赖这一步，否则键列匹配不上会静默回退表主键。
                        if (extTblKey != null && !extTblKey.isEmpty()) {
                            jk.put("tableName", extTblKey);
                        }
                        if (extTblKey != null && !extTblKey.isEmpty() && joinCols.size() > 1) {
                            List<String> resolved = resolveExactColumns(joinCols, tableColumnsMap.getOrDefault(extTblKey, List.of()));
                            if (resolved.size() == joinCols.size()) {
                                compositeJoinKeyCols.put(extTblKey, resolved);
                            } else {
                                appendStep5Log(jobId, "warn", "复合跨表关联键：扩展表 " + str(jk.get("tableName")) + " 的键列 " + joinCols
                                        + " 有列不存在，忽略扩展表复合键覆盖（改用该表自身主键）");
                            }
                            // 扩展表用复合键但主表非复合（mainKeyColumn 留空且主表主键非复合）时，两侧主语键无法对齐，
                            // 扩展表字段会落成独立实例（症状：合并后字段缺失/数量异常），这里显式提示补配主表复合键。
                            boolean mainComposite = mainCols.size() > 1
                                    || (mainTbl != null && !mainTbl.isEmpty()
                                            && tablePkColsMap.getOrDefault(mainTbl, List.of()).size() > 1);
                            if (!mainComposite && mainTbl != null && !mainTbl.isEmpty()) {
                                appendStep5Log(jobId, "warn", "复合跨表关联键：扩展表 " + str(jk.get("tableName"))
                                        + " 用了复合键 " + joinCols + "，但主表 " + mainTbl
                                        + " 未指定复合键（mainKeyColumn 留空且主表主键非复合），两侧将无法合并为同一实例，请回 Step2 为主表补填复合 mainKeyColumn");
                            }
                        }
                    }
                }
                for (Map.Entry<String, List<String>> e : compositeJoinKeyCols.entrySet()) {
                    tablePkColsMap.put(e.getKey(), e.getValue());
                    tablePkMap.put(e.getKey(), CompositeKeyUtil.SURROGATE_COL);
                    appendStep5Log(jobId, "info", "复合跨表关联键：表 " + e.getKey()
                            + " 实例身份改为代理列 _pk_id（关联键列 " + e.getValue() + "）");
                }

                // 逐表流式读取 + 写 CSV（full / timeRange 增量 / customSql）。
                // 方案1：旧实现先把所有表的全量行驻留 allTableRows 再统一导出 CSV，大表（如 50 万行）下
                // 全量行 + 整表 CSV StringBuilder + RML 字符串叠加，极易打满 -Xmx4g 触发 OOM、线程静默死亡。
                // 现在每表 keyset 分页逐批读取 → 逐批写 CSV → 逐批释放；仅抽样 100 行供 RML join/值域检测，
                // 仅 rdf_list 表保留全量行（rdf:List 三元组需要），内存从「所有表之和」降到「单批 1 万行」。
                Map<String, List<Map<String, Object>>> sampleRows = new LinkedHashMap<>();
                Map<String, Long> tableRowCounts = new LinkedHashMap<>();
                Map<String, List<Map<String, Object>>> rdfListRows = new LinkedHashMap<>();
                Map<String, String> csvPaths = new LinkedHashMap<>();
                List<Path> chunkCsvs = new ArrayList<>();
                java.util.concurrent.atomic.AtomicInteger sanitizedCount = new java.util.concurrent.atomic.AtomicInteger();
                boolean incrementalFilterEffective = true;

                // rdf_list 多值属性需要全量行生成 rdf:List；预先求出这些表（与 generateRdfListTriples 的表名解析一致）
                Set<String> rdfListTables = new LinkedHashSet<>();
                Map<String, Set<String>> rdfListNeededCols = new LinkedHashMap<>();
                for (Map<String, Object> dp : dpMappings) {
                    if (!"rdf_list".equals(str(dp.get("collectionType"))) || !parseBool(dp.get("isMultiValued"), false)) {
                        continue;
                    }
                    String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    // 与 generateRdfListTriples 一致：rdf_list 多值属性按自身 tableName 归属表（主表 + 扩展表合并场景），
                    // 否则扩展表里的多值列不会被纳入 fullRows，generateRdfListTriples 读不到该表而丢三元组。
                    String tn = str(dp.get("tableName"));
                    if (tn.isEmpty()) {
                        tn = classTableMap.get(cls);
                    }
                    if (tn == null || tn.isEmpty()) {
                        continue;
                    }
                    rdfListTables.add(tn);
                    String col = str(dp.get("column"));
                    if (!col.isEmpty()) {
                        rdfListNeededCols.computeIfAbsent(tn, k -> new LinkedHashSet<>()).add(col);
                    }
                }
                // rdf:List 三元组生成只需 pkCol + rdf_list 列，其余列不进入 fullRows，避免宽表大表全列驻留内存。
                for (String tn : rdfListTables) {
                    String pk = tablePkMap.get(tn);
                    if (pk != null && !pk.isEmpty()) {
                        rdfListNeededCols.computeIfAbsent(tn, k -> new LinkedHashSet<>()).add(pk);
                    }
                }

                // 列投影：每张表只读映射/join 实际引用的列（主键 + 数据属性列 + join 列 + rdf:list 列），
                // 宽表（列多但映射少）能砍掉大半 SELECT 与 CSV 体积；投影列集为空/不匹配时 applyColumnProjection 回退全列。
                Map<String, Set<String>> neededColsByTable = new LinkedHashMap<>();
                for (String tbl : tablesToQuery) {
                    Set<String> cols = new LinkedHashSet<>();
                    String pk = tablePkMap.get(tbl);
                    if (pk != null && !pk.isEmpty()) cols.add(pk);
                    List<String> compositePk = tablePkColsMap.getOrDefault(tbl, List.of());
                    cols.addAll(compositePk);
                    neededColsByTable.put(tbl, cols);
                }
                for (Map<String, Object> dp : dpMappings) {
                    String col = str(dp.get("column"));
                    if (col.isEmpty()) continue;
                    String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    String tbl = str(dp.get("tableName"));
                    if (tbl.isEmpty()) tbl = classTableMap.get(cls);
                    if (tbl == null || tbl.isEmpty()) continue;
                    neededColsByTable.computeIfAbsent(tbl, k -> new LinkedHashSet<>()).add(col);
                }
                for (Map<String, Object> op : opMappings) {
                    String srcClass = str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"));
                    String tgtClass = str(op.get("targetClassLabel"));
                    String srcTable = classTableMap.getOrDefault(srcClass, "");
                    if (srcTable.isEmpty()) srcTable = str(op.get("sourceTableName"));
                    String srcLinkCol = str(op.get("sourceMatchedColumn")).isEmpty() ? str(op.get("matchedColumn")) : str(op.get("sourceMatchedColumn"));
                    if (!srcTable.isEmpty() && !srcLinkCol.isEmpty()) {
                        neededColsByTable.computeIfAbsent(srcTable, k -> new LinkedHashSet<>()).add(srcLinkCol);
                    }
                    for (String c : strList(op.get("sourceMatchedColumns"))) {
                        if (!srcTable.isEmpty() && !c.isEmpty()) neededColsByTable.computeIfAbsent(srcTable, k -> new LinkedHashSet<>()).add(c);
                    }
                    String tgtTable = classTableMap.getOrDefault(tgtClass, "");
                    if (tgtTable.isEmpty()) tgtTable = str(op.get("targetTableName"));
                    String tgtCol = str(op.get("targetMatchedColumn"));
                    if (!tgtTable.isEmpty() && !tgtCol.isEmpty()) {
                        neededColsByTable.computeIfAbsent(tgtTable, k -> new LinkedHashSet<>()).add(tgtCol);
                    }
                    for (String c : strList(op.get("targetMatchedColumns"))) {
                        if (!tgtTable.isEmpty() && !c.isEmpty()) neededColsByTable.computeIfAbsent(tgtTable, k -> new LinkedHashSet<>()).add(c);
                    }
                }
                // 主体列 + join 列保持原始值：CSV 类型规范化只作用于数据属性字面量，
                // 避免 xsd:dateTime 等规范化改变实例 IRI 或 joinCondition 键值。
                // 口径与 RmlRuleGenerator 内部（列级 datatype 兼容性校验）共用同一工具，避免两处漂移。
                // 复合主键/复合关联键列无需在此保护：主体用的是 _pk_id，由 TableCsvSink 从原始行值计算，
                // 不受 CSV 单元格规范化影响；复合关联键列已由 utility 的 tableJoinKeys 分支覆盖。
                Map<String, Set<String>> protectedColsByTable =
                        RmlEngineUtils.identityColumnsByTable(tablePkMap, opMappings, tableJoinKeys, classTableMap);
                // 每列的目标 XSD 类型：CSV 导出前按类型规范化词法（日期/布尔/数值/hex），
                // 保证 RML 引擎路径（读 CSV）与直接执行器（读 DB 行）落库字面量一致。
                Map<String, Map<String, String>> colTypesByTable = new LinkedHashMap<>();
                for (Map<String, Object> dp : dpMappings) {
                    String col = str(dp.get("column"));
                    if (col.isEmpty()) continue;
                    String cls = str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"));
                    String tbl = str(dp.get("tableName"));
                    if (tbl.isEmpty()) tbl = classTableMap.get(cls);
                    if (tbl == null || tbl.isEmpty()) continue;
                    if (protectedColsByTable.getOrDefault(tbl, Set.of()).contains(col.toLowerCase())) continue;
                    String dt = RmlEngineUtils.rmlDatatypeAttr(str(dp.get("dataType")), str(dp.get("columnType")));
                    if (!dt.isEmpty()) {
                        colTypesByTable.computeIfAbsent(tbl, k -> new LinkedHashMap<>()).putIfAbsent(col, dt);
                    }
                }
                for (Map.Entry<String, Set<String>> e : rdfListNeededCols.entrySet()) {
                    neededColsByTable.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>()).addAll(e.getValue());
                }
                int projectedColCount = 0;
                for (Set<String> cols : neededColsByTable.values()) projectedColCount += cols.size();
                appendStep5Log(jobId, "info", "列投影：仅读取 " + tablesToQuery.size() + " 张表上映射/join 实际引用的 "
                        + projectedColCount + " 列（其余列不读，降低宽表 SELECT 与 CSV 体积）");

                List<String> sortedTables = new ArrayList<>(tablesToQuery);
                Collections.sort(sortedTables);
                for (String tbl : sortedTables) {
                    checkCancelled(jobId);
                    Map<String, Object> tinfo = tableKeyMap.getOrDefault(tbl, Map.of());
                    String tblDsId = str(tinfo.get("datasource_id"));
                    if (tblDsId.isEmpty() && !datasourceIds.isEmpty()) tblDsId = datasourceIds.get(0);
                    String tblRealName = str(tinfo.get("table_name"));
                    if (tblRealName.isEmpty()) tblRealName = tbl;
                    String tblSchema = (String) tinfo.get("schema");
                    appendStep5Log(jobId, "info", "表 " + tbl + ": PK=" + tablePkMap.get(tbl));

                    Map<String, Object> tblConfig = RmlEngineUtils.resolveTableConfig(timeFilterConfig, tbl);
                    String extractMode = str(tblConfig.get("extractMode"));
                    if (extractMode.isEmpty()) extractMode = "full";
                    String incrementalModeVal = str(tblConfig.get("incrementalMode"));
                    if (incrementalModeVal.isEmpty()) incrementalModeVal = "timeRange";
                    String tblSince = "incremental".equals(extractMode) ? RmlEngineUtils.computeSinceTimestamp(lastRunAt, tblConfig) : "";
                    boolean useCustomSql = "incremental".equals(extractMode) && "customSql".equals(incrementalModeVal)
                            && !str(tblConfig.get("customSql")).isEmpty();

                    boolean keepFullRows = rdfListTables.contains(tbl);
                    List<Map<String, Object>> sample = new ArrayList<>();
                    List<Map<String, Object>> fullRows = keepFullRows ? new ArrayList<>() : null;
                    Set<String> fullRowsCols = keepFullRows ? rdfListNeededCols.get(tbl) : null;
                    long rowCount;
                    boolean filterApplied;

                    if (useCustomSql) {
                        appendStep5Log(jobId, "info", "正在通过自定义SQL读取表数据: " + tbl + " ...");
                        String customSql = RmlEngineUtils.resolveCustomSql(str(tblConfig.get("customSql")), tblSince);
                        DataSourceService.KeysetDataResult r = dataSourceService.queryWithCustomSql(tblDsId, customSql);
                        rowCount = writeRowsToCsv(tbl, r.rows(), tablePkMap, tablePkColsMap, outputDir, csvPaths, sanitizedCount, sample, 100, fullRows, fullRowsCols,
                                colTypesByTable.getOrDefault(tbl, Map.of()));
                        filterApplied = true;
                    } else {
                        boolean incremental = "incremental".equals(extractMode);
                        if (incremental) {
                            appendStep5Log(jobId, "info", "正在增量读取表数据: " + tbl + " (since=" + tblSince + ")...");
                        } else {
                            appendStep5Log(jobId, "info", "正在全量读取表数据: " + tbl + " ...");
                        }
                        String tblColumnPatterns = RmlEngineUtils.extractColumnPatterns(tblConfig);
                        long[] fr = streamTableToCsv(tbl, tblDsId, tblSchema, tblRealName, tblSince, tblColumnPatterns,
                                neededColsByTable.get(tbl), tablePkMap, tablePkColsMap, outputDir, csvPaths,
                                sanitizedCount, sample, 100, fullRows, fullRowsCols,
                                colTypesByTable.getOrDefault(tbl, Map.of()));
                        rowCount = fr[0];
                        filterApplied = fr[1] != 0;
                    }

                    if (!filterApplied && !"full".equals(extractMode)) {
                        incrementalFilterEffective = false;
                    }
                    tableRowCounts.put(tbl, rowCount);
                    sampleRows.put(tbl, sample);
                    if (keepFullRows) {
                        rdfListRows.put(tbl, fullRows);
                    }
                    appendStep5Log(jobId, "info", "表 " + tbl + ": " + rowCount + " 行");
                    if (rowCount > 0) hasDbData = true;
                }
                if (incrementalMode && !incrementalFilterEffective) {
                    appendStep5Log(jobId, "warn", "部分表缺少更新时间列(updated_at等)，timeRange过滤未生效，这些表将执行全量抽取");
                }
                step5JobStatus.get(jobId).put("progress", 50);

                if (incrementalMode && !hasDbData) {
                    appendStep5Log(jobId, "success", "增量检测: 无数据变更，跳过实例生成和加载");
                    step5JobStatus.get(jobId).put("status", "skipped");
                    step5JobStatus.get(jobId).put("progress", 100);
                    step5JobStatus.get(jobId).put("skipped", true);
                    // 与定时调度口径一致（调度器跳过时也会 updateScheduleTimes）：一次成功的增量检查
                    // 即使无数据变更也推进最后执行时间/增量水位，否则手动执行跳过后列表时间永远停在更早。
                    LocalDateTime skippedAt = LocalDateTime.now();
                    InstantiationTask freshSkipped = taskRepository.findById(taskId).orElse(null);
                    if (freshSkipped != null) {
                        freshSkipped.setLastScheduledRunAt(skippedAt);
                        freshSkipped.setCompletedAt(skippedAt);
                        taskRepository.save(freshSkipped);
                    }
                    if (directLoad) {
                        appendRunExecutionLog(taskId, runStartedAt, "SUCCESS", jobId, 0L, null);
                    }
                    return;
                }

                if (hasDbData) {
                    appendStep5Log(jobId, "success", "已导出 " + csvPaths.size() + " 个CSV文件");
                    if (sanitizedCount.get() > 0) {
                        appendStep5Log(jobId, "warn", "检测到 " + sanitizedCount.get() + " 个含连续 '^' 的字面量值，已拆分为空格分隔的单个 '^' 以绕过 RMLMapper 字面量解析缺陷");
                    }
                    step5JobStatus.get(jobId).put("progress", 55);
                    checkCancelled(jobId);

                    // v3.0: 展平多值列（仅作用于抽样行，供 RML join/值域检测看到原子值；CSV 已按原始值写出。
                    // 旧实现也是在 CSV 写出之后才展平内存行，引擎读的 CSV 本身从不展平，此处保持一致）
                    for (Map<String, Object> dp : dpMappings) {
                        if (!parseBool(dp.get("isMultiValued"), false) || "rdf_list".equals(str(dp.get("collectionType")))) continue;
                        String tableName = str(dp.get("tableName"));
                        String col = str(dp.get("column"));
                        String sep = str(dp.get("valueSeparator"));
                        if (sep.isEmpty()) sep = "comma";
                        String customSep = str(dp.get("customSeparator"));
                        if (col.isEmpty() || !sampleRows.containsKey(tableName)) continue;
                        List<Map<String, Object>> newRows = new ArrayList<>();
                        for (Map<String, Object> row : sampleRows.get(tableName)) {
                            Object cellVal = row.get(col);
                            List<String> parts = RmlEngineUtils.splitValue(cellVal == null ? "" : String.valueOf(cellVal), sep, customSep);
                            if (parts.size() <= 1) {
                                newRows.add(row);
                            } else {
                                for (String part : parts) {
                                    Map<String, Object> newRow = new LinkedHashMap<>(row);
                                    newRow.put(col, part);
                                    newRows.add(newRow);
                                }
                            }
                        }
                        sampleRows.put(tableName, newRows);
                    }

                    // 6. 生成 RML 规则（抽样行 + 精确行数 + 共享主键跨表竖切基类 IRI 映射）
                    // 引擎三挡：auto 按类数自动选（类多→RMLMapper 避免 rdflib evalLeftJoin 指数爆炸卡死，类少→SDM-RDFizer）；
                    // 显式 sdm_rdfizer/rmlmapper 尊重用户强制选择，不做自动切换。
                    if ("auto".equals(engine)) {
                        if (classTableMap.size() > sdmRdfizerMaxClasses) {
                            appendStep5Log(jobId, "warn", "自动模式：本体类数 " + classTableMap.size() + " 超过 SDM-RDFizer 安全阈值 "
                                    + sdmRdfizerMaxClasses + "，选择 RMLMapper 引擎（SDM-RDFizer 的 RML 解析会指数爆炸卡死）");
                            engine = "rmlmapper";
                            long totalRows = 0L;
                            for (Long c : tableRowCounts.values()) {
                                if (c != null) totalRows += c;
                            }
                            if (totalRows > 1_000_000L) {
                                appendStep5Log(jobId, "warn", "同时数据量较大（共 " + totalRows
                                        + " 行），RMLMapper 单线程 join 可能较慢；若超时建议按主题拆分本体分批实例化，或预聚合降低行数");
                            }
                        } else {
                            appendStep5Log(jobId, "info", "自动模式：本体类数 " + classTableMap.size() + " 未超阈值，选择 SDM-RDFizer 引擎");
                            engine = "sdm_rdfizer";
                        }
                    } else if ("sdm_rdfizer".equals(engine) && classTableMap.size() > sdmRdfizerMaxClasses) {
                        // 显式强制 SDM-RDFizer 但类数超阈值：尊重用户选择，仅提示风险
                        appendStep5Log(jobId, "warn", "已强制指定 SDM-RDFizer，但本体类数 " + classTableMap.size()
                                + " 超过安全阈值 " + sdmRdfizerMaxClasses + "，其 RML 解析可能指数爆炸卡死，请确认");
                    }
                    Map<String, String> classToBaseIriShort = RmlRuleGenerator.computeSharedPkBaseIriMap(
                            ttlContent, classTableMap, tablePkMap, labelToIriShort, sampleRows, tableRowCounts,
                            (lvl, msg) -> appendStep5Log(jobId, lvl, msg));
                    appendStep5Log(jobId, "info", "正在生成RML映射规则...");
                    // 裸表名 → 表信息（datasource_id/table_name/schema）反查：table 可能是 LLM 裸表名（非全局 tableKey），
                    // 先按 tableKey 直查，未命中再按 table_name 反查。供 N:N 唯一性校验与值域精确复核共用。
                    java.util.function.Function<String, Map<String, Object>> resolveTableInfo = table -> {
                        if (table == null || table.isEmpty()) return null;
                        Map<String, Object> tinfo = tableKeyMap.get(table);
                        if (tinfo == null) {
                            for (Map.Entry<String, Map<String, Object>> e : tableKeyMap.entrySet()) {
                                if (table.equalsIgnoreCase(str(e.getValue().get("table_name")))) {
                                    tinfo = e.getValue();
                                    break;
                                }
                            }
                        }
                        return tinfo;
                    };
                    // N:N 兜底精确唯一性解析器：主键列在 RML 生成侧短路，非主键列走 DB 端 COUNT(DISTINCT)=COUNT(*)
                    // 精确校验，替代原先 100 行抽样（抽样会把 fact 表间 meter_id 这类多行重复列误判为唯一，漏掉笛卡尔积）。
                    Map<String, Boolean> exactUniqueCache = new java.util.HashMap<>();
                    java.util.function.BiFunction<String, String, Boolean> columnUniqueResolver = (table, col) -> {
                        if (table == null || col == null || col.isEmpty()) return null;
                        String cacheKey = table + "\u0000" + col;
                        if (exactUniqueCache.containsKey(cacheKey)) return exactUniqueCache.get(cacheKey);
                        Boolean result = null;
                        Map<String, Object> tinfo = resolveTableInfo.apply(table);
                        if (tinfo != null) {
                            String dsId = str(tinfo.get("datasource_id"));
                            if (dsId.isEmpty() && !datasourceIds.isEmpty()) dsId = datasourceIds.get(0);
                            if (!dsId.isEmpty()) {
                                String realName = str(tinfo.get("table_name"));
                                if (realName.isEmpty()) realName = table;
                                String schema = (String) tinfo.get("schema");
                                try {
                                    result = dataSourceService.isColumnUnique(dsId, schema, realName, col);
                                } catch (Exception e) {
                                    result = null; // 查询失败 → 回退抽样
                                }
                            }
                        }
                        exactUniqueCache.put(cacheKey, result);
                        return result;
                    };
                    // 值域匹配精确复核解析器：计算「源列 DISTINCT 采样值在目标列全表的真实命中覆盖率」（外键→主键稳健定义）。
                    // 消除「顺序前100行」采样在大表外键→主键下的假阴性（源列外键值恰好没落进目标维度表前100行 → 交集≈0）。
                    RmlRuleGenerator.ValueDomainResolver valueDomainResolver = (srcTable, srcCol, tgtTable, tgtCol) -> {
                        if (srcTable == null || srcTable.isEmpty() || srcCol == null || srcCol.isEmpty()
                                || tgtTable == null || tgtTable.isEmpty() || tgtCol == null || tgtCol.isEmpty()) {
                            return null;
                        }
                        Map<String, Object> srcInfo = resolveTableInfo.apply(srcTable);
                        Map<String, Object> tgtInfo = resolveTableInfo.apply(tgtTable);
                        if (srcInfo == null || tgtInfo == null) return null;
                        String srcDsId = str(srcInfo.get("datasource_id"));
                        String tgtDsId = str(tgtInfo.get("datasource_id"));
                        if (srcDsId.isEmpty() && !datasourceIds.isEmpty()) srcDsId = datasourceIds.get(0);
                        if (tgtDsId.isEmpty() && !datasourceIds.isEmpty()) tgtDsId = datasourceIds.get(0);
                        if (srcDsId.isEmpty() || tgtDsId.isEmpty()) return null;
                        String srcReal = str(srcInfo.get("table_name"));
                        String tgtReal = str(tgtInfo.get("table_name"));
                        if (srcReal.isEmpty()) srcReal = srcTable;
                        if (tgtReal.isEmpty()) tgtReal = tgtTable;
                        String srcSchema = (String) srcInfo.get("schema");
                        String tgtSchema = (String) tgtInfo.get("schema");
                        try {
                            // 源列随机采样（dbType 感知随机序，比顺序前100行更有代表性），目标列精确全表 IN 命中
                            List<String> srcVals = dataSourceService.sampleColumnValuesRandom(srcDsId, srcSchema, srcReal, srcCol, 100);
                            if (srcVals == null || srcVals.isEmpty()) return null;
                            int matched = dataSourceService.countMatchingValues(tgtDsId, tgtSchema, tgtReal, tgtCol, srcVals);
                            return (double) matched / srcVals.size();
                        } catch (Exception e) {
                            log.warn("[Step3 值域精确复核] {}.{} -> {}.{} 失败: {}", srcReal, srcCol, tgtReal, tgtCol, e.getMessage());
                            return null;
                        }
                    };
                    // 自增/代理键精确识别解析器：读 JDBC IS_AUTOINCREMENT 元数据（getTableSchema 列信息），
                    // 供值域检测识别「自增序列天然重合」的假阳性（两个自增键值域重合无法证明同域）。
                    // 返回 null（未知/查询失败/驱动不支持）时 RmlRuleGenerator 回退列名白名单。
                    Map<String, Boolean> surrogateKeyCache = new java.util.HashMap<>();
                    java.util.function.BiFunction<String, String, Boolean> isSurrogateKeyResolver = (table, col) -> {
                        if (table == null || col == null || col.isEmpty()) return null;
                        String cacheKey = table + "\u0000" + col;
                        if (surrogateKeyCache.containsKey(cacheKey)) return surrogateKeyCache.get(cacheKey);
                        Boolean result = null;
                        Map<String, Object> tinfo = resolveTableInfo.apply(table);
                        if (tinfo != null) {
                            String dsId = str(tinfo.get("datasource_id"));
                            if (dsId.isEmpty() && !datasourceIds.isEmpty()) dsId = datasourceIds.get(0);
                            if (!dsId.isEmpty()) {
                                String realName = str(tinfo.get("table_name"));
                                if (realName.isEmpty()) realName = table;
                                String schema = (String) tinfo.get("schema");
                                try {
                                    TableSchema ts = dataSourceService.getTableSchema(dsId, schema, realName);
                                    if (ts != null && ts.getColumns() != null) {
                                        for (TableSchema.ColumnSchema c : ts.getColumns()) {
                                            if (col.equalsIgnoreCase(c.getName())) {
                                                result = c.getAutoIncrement(); // true/false/null（null=未知，回退白名单）
                                                break;
                                            }
                                        }
                                    }
                                } catch (Exception e) {
                                    result = null; // 查询失败 → 回退列名白名单
                                }
                            }
                        }
                        surrogateKeyCache.put(cacheKey, result);
                        return result;
                    };
                    Path rulesPath = outputDir.resolve("mapping_rules.ttl");
                    Path instancesPath = outputDir.resolve("instances.ttl");

                    // 7. 分批：两引擎都支持。SDM-RDFizer 用 sdmRdfizerMaxClasses 作批上限（类多会 rdflib evalLeftJoin 爆炸），
                    //    RMLMapper 用 rmlMapperBatchMaxClasses 作批上限（类多会单次内存峰值/join 复杂度升高）。
                    int batchMaxClasses = directLoad ? Integer.MAX_VALUE
                            : ("sdm_rdfizer".equals(engine) ? sdmRdfizerMaxClasses : rmlMapperBatchMaxClasses);
                    List<Set<String>> batches = partitionClassesByObjectProps(classTableMap, opMappings, batchMaxClasses);
                    boolean directDone = false;
                    if (batches.size() <= 1) {
                        // —— 单批：原有单次生成 + 运行逻辑 ——
                        Map<String, Object> rmlReport = new LinkedHashMap<>();
                        String rmlContent = RmlRuleGenerator.generateRmlRules(dpMappings, opMappings, classTableMap, baseUri, tablePkMap, labelToIriShort, sampleRows, tableRowCounts,
                                (lvl, msg) -> appendStep5Log(jobId, lvl, msg), engine, classToBaseIriShort, columnUniqueResolver, valueDomainResolver, isSurrogateKeyResolver, tableJoinKeys, rmlReport);
                        if (directLoad) {
                            // 直接执行器不跑 RML 引擎，报告引擎字段标记为 direct，前端渲染成「直接执行器」
                            rmlReport.put("engine", "direct");
                        }
                        Files.writeString(rulesPath, rmlContent, StandardCharsets.UTF_8);
                        appendStep5Log(jobId, "success", "RML映射规则已生成 (" + rmlContent.length() + " 字符)");
                        step5JobStatus.get(jobId).put("rmlReport", rmlReport);
                        step5JobStatus.get(jobId).put("rmlContent", rmlContent);
                        step5JobStatus.get(jobId).put("rmlMarkdown", RmlRuleGenerator.renderReportMarkdown(rmlReport));
                        persistRmlReport(taskId, rmlReport, rmlContent, (String) step5JobStatus.get(jobId).get("rmlMarkdown"));
                        step5JobStatus.get(jobId).put("progress", 65);
                        checkCancelled(jobId);

                        // 档3 直接执行器：DB 行 → 三元组直接入 TDB2，跳过 RML 引擎/instances.ttl/merged.ttl
                        if (directLoad) {
                            appendStep5Log(jobId, "info", "直接执行器：DB 行 → 三元组直接加载 TDB2（跳过 RML 引擎）");
                            step5JobStatus.get(jobId).put("progress", 70);
                            boolean directIsDbOnly = "db_only".equals(mode);
                            String directOnto = (ttlContent != null) ? ttlContent.strip() : "";
                            if (directIsDbOnly && !directOnto.isEmpty()) {
                                directOnto = TtlPostProcessor.stripNamedIndividuals(directOnto);
                            }
                            directOnto = TtlPostProcessor.deduplicateSwrlVariableDeclarations(
                                    TtlSyntaxFixer.fixAll(TtlPostProcessor.addInverseOfDeclarations(directOnto)));
                            outputTtl = directOnto;
                            // 增量抽取时强制追加，避免覆盖已有实例（对齐调度器逻辑）
                            boolean directOverwrite = overwrite && !incrementalMode;
                            try {
                                DirectTripleLoader.DirectPlan plan = DirectTripleLoader.parse(rmlContent);
                                if (verify) {
                                    verifyDirectEquivalence(plan, tableKeyMap, datasourceIds, tablePkMap, tablePkColsMap,
                                            neededColsByTable, timeFilterConfig, lastRunAt, classTableMap, dpMappings,
                                            labelToIriShort, classToBaseIriShort, baseUri, rdfListRows,
                                            rulesPath, instancesPath, jobId);
                                } else {
                                boolean directIsTtlOnly = task.getDatasourceId() == null || task.getDatasourceId().isBlank();
                                boolean directBulk = reasoningService.isBulkLoadEnabled();
                                if (directBulk) {
                                    appendStep5Log(jobId, "info", "直接执行器：使用 tdb2.tdbloader 离线批量装载");
                                }
                                // 释放 pipeline 并发槽：tdbloader 是磁盘后备的离线装载（单线程、可耗时数小时），
                                // 不占「整表读取 + CSV + RML 子进程」的内存峰，继续占着会阻塞其它任务排队数小时
                                if (acquired) {
                                    releasePipelineSlot();
                                    acquired = false;
                                }
                                DirectLoadResult directResult = directLoadToTdb2(task, jobId, directOverwrite, directIsTtlOnly, directBulk,
                                        plan, directOnto, tableKeyMap, datasourceIds, tablePkMap, tablePkColsMap, neededColsByTable,
                                        timeFilterConfig, lastRunAt, classTableMap, dpMappings, labelToIriShort, classToBaseIriShort, baseUri, rdfListRows);
                                ReasoningService.TtlLoadStats stats = directResult.stats;
                                step5JobStatus.get(jobId).put("triplesCount", stats.getTriples());
                                step5JobStatus.get(jobId).put("instanceCount", stats.getInstances());
                                step5JobStatus.get(jobId).put("classCount", stats.getClasses());
                                step5JobStatus.get(jobId).put("progress", 90);
                                appendStep5Log(jobId, "success", "直接执行器加载完成: " + stats.getTriples() + " 条三元组");

                                // 命名图 / 实例 / 租户全部取装载器与任务列的回传值，不再二次解析 result_info：
                                // 回读曾经在绑定丢失时把 'default' 写回，制造出「看似绑默认实例」的假象。
                                final String dInstanceId = directResult.instanceId;
                                final String dTenantId = task.getTenantId() != null ? task.getTenantId() : "default";
                                final String dGraphUri = directResult.graphUri;
                                final String dTenant = dTenantId;
                                appendStep5Log(jobId, "info", "目标本体实例: " + dInstanceId + "，命名图: " + dGraphUri);

                                // 记录最后执行时间（对齐 loadToJena）：一键执行（directLoad）不经过 loadToJena，
                                // 若不在此回写，列表「最后执行时间」会停在旧值，增量抽取的 since 水位也不会前进。
                                // 独立于 resultInfo 保存：统计/序列化异常不应连带丢失时间回写。
                                InstantiationTask freshLoaded = taskRepository.findById(taskId).orElse(null);
                                if (freshLoaded != null) {
                                    freshLoaded.setLastScheduledRunAt(LocalDateTime.now());
                                    freshLoaded.setJenaModelName(dGraphUri);
                                    taskRepository.save(freshLoaded);
                                }
                                try {
                                    Map<String, Object> ri = task.getResultInfo() != null
                                            ? objectMapper.readValue(task.getResultInfo(), Map.class) : new LinkedHashMap<>();
                                    ri.put("triplesCount", stats.getTriples());
                                    ri.put("instanceCount", stats.getInstances());
                                    ri.put("classCount", stats.getClasses());
                                    ri.put("classStats", buildClassStats(stats.getClassInstanceCounts(), dTenant, dGraphUri));
                                    ri.put("propertyStats", buildPropertyStats(stats.getPropertyFrequency(), dTenant, dGraphUri));
                                    ri.put("tdbPath", reasoningService.getTdb2StoragePath());
                                    ri.put("graphUri", dGraphUri);
                                    ri.put("tenantId", dTenant);
                                    ri.put("instanceId", dInstanceId);
                                    ri.put("status", "loaded");
                                    ri.remove(OverviewStatsService.KEY_STALE_AT);
                                    InstantiationTask freshDirect = taskRepository.findById(taskId).orElse(null);
                                    if (freshDirect != null) {
                                        freshDirect.setResultInfo(objectMapper.writeValueAsString(ri));
                                        taskRepository.save(freshDirect);
                                    }
                                } catch (Exception re) {
                                    appendStep5Log(jobId, "warn", "保存直接加载结果失败: " + re.getMessage());
                                }
                                // SHACL 实例级校验（与 loadToJena Step2.5 口径一致：关闭/异步/同步，失败不阻断加载）
                                if (!shaclEnabled) {
                                    appendStep5Log(jobId, "info", "SHACL 校验已关闭（一步到位开关）");
                                } else if ("async".equalsIgnoreCase(shaclMode)) {
                                    ASYNC_EXECUTOR.submit(() -> {
                                        try {
                                            ShaclValidationResultDto shacl = shaclValidationService.validateInstances(dGraphUri, task.getOntologyId());
                                            int se = shacl.getErrorCount();
                                            int sw = shacl.getWarningCount();
                                            if (se + sw > 0) {
                                                appendStep5Log(jobId, "warn", String.format("SHACL 校验: %d 错误 / %d 警告（不阻断加载）", se, sw));
                                            } else {
                                                appendStep5Log(jobId, "info", "SHACL 校验通过");
                                            }
                                        } catch (Exception e) {
                                            appendStep5Log(jobId, "warn", "SHACL 校验失败: " + e.getMessage());
                                        }
                                    });
                                } else {
                                    try {
                                        ShaclValidationResultDto shacl = shaclValidationService.validateInstances(dGraphUri, task.getOntologyId());
                                        int se = shacl.getErrorCount();
                                        int sw = shacl.getWarningCount();
                                        if (se + sw > 0) {
                                            appendStep5Log(jobId, "warn", String.format("SHACL 校验: %d 错误 / %d 警告（不阻断加载）", se, sw));
                                            step5JobStatus.get(jobId).put("shaclViolations", se);
                                            step5JobStatus.get(jobId).put("shaclWarnings", sw);
                                        } else {
                                            appendStep5Log(jobId, "info", "SHACL 校验通过");
                                        }
                                    } catch (Exception e) {
                                        appendStep5Log(jobId, "warn", "SHACL 校验跳过: " + e.getMessage());
                                    }
                                }
                                step5JobStatus.get(jobId).put("reasoningDone", false);
                                ASYNC_EXECUTOR.submit(() -> {
                                    try {
                                        // 查询可能已触发后台物化：此时不要 clearAndRematerialize（清溯源 + 抢锁会与在途推理互相打断）
                                        if (reasoningService.isReasoningMaterializing(dTenant, dGraphUri)) {
                                            awaitBackgroundReasoning(jobId, dTenant, dGraphUri);
                                            InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                            if (t != null) {
                                                t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                                t.setCompletedAt(LocalDateTime.now());
                                                taskRepository.save(t);
                                            }
                                            return;
                                        }
                                        try {
                                            boolean mat = reasoningService.clearAndRematerialize(dTenant, dGraphUri,
                                                    (lvl, msg) -> appendStep5Log(jobId, lvl, msg));
                                            if (mat) appendStep5Log(jobId, "success", "Pellet+SWRL推理物化完成");
                                            InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                            if (t != null) {
                                                t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                                t.setCompletedAt(LocalDateTime.now());
                                                taskRepository.save(t);
                                            }
                                        } catch (Exception e) {
                                            String em = String.valueOf(e.getMessage());
                                            InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                            if (em.contains("推理正在进行中")) {
                                                // 在途推理不会被我们打断：按“已在进行中”处理，不记错误
                                                log.info("[直接执行器-{}] 推理已在进行中，跳过重复触发: {}", jobId, em);
                                                appendStep5Log(jobId, "info", em);
                                            } else {
                                                log.warn("[直接执行器-{}] 推理物化失败: {}", jobId, em);
                                                appendStep5Log(jobId, "warn", "推理物化失败 (数据已加载): " + em);
                                                if (t != null) {
                                                    t.setErrorLog("推理物化失败: " + em);
                                                }
                                            }
                                            if (t != null) {
                                                t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                                t.setCompletedAt(LocalDateTime.now());
                                                taskRepository.save(t);
                                            }
                                        }
                                    } finally {
                                        step5JobStatus.get(jobId).put("reasoningDone", true);
                                        // 兜底：Error/收尾落库异常时也要把任务从 REASONING 落到终态，避免前端永久转圈。
                                        try {
                                            InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                            // 此处数据已加载成功：即便用户取消了「日志等待/推理」，任务也应落到 COMPLETED，
                                            // 不能因为取消留在 REASONING（撤回 REASONING 状态由取消接口/重跑入口负责）。
                                            if (t != null && t.getStatus() == InstantiationTask.TaskStatus.REASONING) {
                                                t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                                t.setCompletedAt(LocalDateTime.now());
                                                taskRepository.save(t);
                                            }
                                        } catch (Exception e) {
                                            log.warn("[直接执行器-{}] 推理收尾落库失败（数据已加载，不影响实例可用性）: {}",
                                                    jobId, e.getMessage());
                                        }
                                    }
                                });
                                }
                            } catch (Exception e) {
                                if (isCancelled(jobId) || e instanceof JobCancelledException) {
                                    throw new JobCancelledException("任务已取消");
                                }
                                log.error("直接执行器加载失败: {}", e.getMessage(), e);
                                appendStep5Log(jobId, "error", "直接执行器加载失败: " + e.getMessage());
                                throw new RuntimeException("直接执行器加载失败: " + e.getMessage(), e);
                            }
                            directDone = true;
                        }
                        if (!directDone) {

                        // SDM-RDFizer 大表分块：仅取行数最多的一张表，超过 chunk.rows 阈值则切成多份 CSV，
                        // 逐片跑 SDM-RDFizer 再合并 N-Triples，避免单次物化数千万三元组触发 OOM（exit 137）。
                        // 只允许单表分块：多表分块会让 rr:parentTriplesMap 的跨表 join 丢链接，故只挑最大表。
                        chunkCsvs = new ArrayList<>();
                        String chunkedTable = null;
                        if ("sdm_rdfizer".equals(engine) && sdmChunkRows > 0) {
                            String largest = null;
                            long largestRows = 0;
                            for (Map.Entry<String, Long> e : tableRowCounts.entrySet()) {
                                if (e.getValue() != null && e.getValue() > largestRows) {
                                    largestRows = e.getValue();
                                    largest = e.getKey();
                                }
                            }
                            if (largest != null && largestRows > sdmChunkRows) {
                                String csvPath = csvPaths.get(largest);
                                if (csvPath != null && Files.exists(Paths.get(csvPath))) {
                                    chunkCsvs = RmlRuleGenerator.splitCsvIntoChunks(Paths.get(csvPath), (int) sdmChunkRows);
                                    if (!chunkCsvs.isEmpty()) {
                                        chunkedTable = largest;
                                        appendStep5Log(jobId, "info", "表 " + largest + " 共 " + largestRows + " 行，超过分块阈值 " + sdmChunkRows + "，已切分为 " + chunkCsvs.size() + " 个 CSV 分片，逐个运行 SDM-RDFizer 后合并");
                                    }
                                }
                            }
                        }
                        if ("sdm_rdfizer".equals(engine)) {
                            appendStep5Log(jobId, "info", "正在运行SDM-RDFizer生成RDF文件...");
                            runSdmRdfizerChunked(rulesPath, instancesPath, jobId, rmlContent, chunkedTable, chunkCsvs);
                            appendStep5Log(jobId, "success", "SDM-RDFizer执行成功");
                        } else {
                            appendStep5Log(jobId, "info", "正在运行RMLMapper生成RDF文件...");
                            runRmlMapper(rulesPath, instancesPath, jobId);
                            appendStep5Log(jobId, "success", "RMLMapper执行成功");
                        }
                        }
                    } else {
                        // —— 多批：逐批生成 RML + 跑引擎 → .nt，合并转 Turtle（两引擎通用）——
                        appendStep5Log(jobId, "info", "本体类数 " + classTableMap.size() + " 超过分批阈值 " + batchMaxClasses
                                + "，按对象属性连通分量拆为 " + batches.size() + " 批串行生成");
                        step5JobStatus.get(jobId).put("progress", 65);
                        List<Path> batchNtPaths = new ArrayList<>();
                        Map<String, Object> combinedReport = new LinkedHashMap<>();
                        combinedReport.put("engine", engine);
                        combinedReport.put("baseUri", baseUri);
                        combinedReport.put("classCount", classTableMap.size());
                        combinedReport.put("dataPropertyCount", dpMappings.size());
                        combinedReport.put("objectPropertyCount", opMappings.size());
                        List<Map<String, Object>> combinedClasses = new ArrayList<>();
                        List<Map<String, Object>> combinedOps = new ArrayList<>();
                        int combinedSkipCount = 0;
                        StringBuilder combinedRml = new StringBuilder();
                        for (int i = 0; i < batches.size(); i++) {
                            checkCancelled(jobId);
                            Set<String> batchClasses = batches.get(i);
                            Map<String, String> batchClassTableMap = new LinkedHashMap<>();
                            for (String cls : batchClasses) {
                                String tbl = classTableMap.get(cls);
                                if (tbl != null) batchClassTableMap.put(cls, tbl);
                            }
                            List<Map<String, Object>> batchDp = dpMappings.stream()
                                    .filter(dp -> batchClasses.contains(str(dp.get("className")).isEmpty() ? str(dp.get("classLabel")) : str(dp.get("className"))))
                                    .collect(java.util.stream.Collectors.toList());
                            List<Map<String, Object>> batchOp = opMappings.stream()
                                    .filter(op -> batchClasses.contains(str(op.get("className")).isEmpty() ? str(op.get("classLabel")) : str(op.get("className"))))
                                    .collect(java.util.stream.Collectors.toList());
                            Map<String, Object> batchReport = new LinkedHashMap<>();
                            String batchRml = RmlRuleGenerator.generateRmlRules(batchDp, batchOp, batchClassTableMap, baseUri, tablePkMap, labelToIriShort, sampleRows, tableRowCounts,
                                    (lvl, msg) -> appendStep5Log(jobId, lvl, msg), engine, classToBaseIriShort, columnUniqueResolver, valueDomainResolver, isSurrogateKeyResolver, tableJoinKeys, batchReport);
                            if (batchReport.get("classes") instanceof List) combinedClasses.addAll((List) batchReport.get("classes"));
                            if (batchReport.get("objectProperties") instanceof List) combinedOps.addAll((List) batchReport.get("objectProperties"));
                            combinedSkipCount += (int) batchReport.getOrDefault("skippedCount", 0);
                            combinedRml.append(batchRml);
                            Path batchRules = outputDir.resolve("mapping_rules_batch_" + i + ".ttl");
                            Files.writeString(batchRules, batchRml, StandardCharsets.UTF_8);
                            appendStep5Log(jobId, "info", "批次 " + (i + 1) + "/" + batches.size() + "（" + batchClasses.size() + " 类）生成 RDF...");
                            Path producedNt = outputDir.resolve("instances_batch_" + i + ".nt");
                            if ("sdm_rdfizer".equals(engine)) {
                                runSdmRdfizerBatchToNt(batchRules, jobId, batchRml,
                                        new LinkedHashSet<>(batchClassTableMap.values()), tableRowCounts, csvPaths, producedNt);
                            } else {
                                runRmlMapper(batchRules, producedNt, jobId, "ntriples");
                            }
                            batchNtPaths.add(producedNt);
                            // 分批循环补齐 65→75 的细分进度
                            step5JobStatus.get(jobId).put("progress", 66 + (int) Math.round(8.0 * (i + 1) / batches.size()));
                            try { Files.deleteIfExists(batchRules); } catch (IOException ignored) {}
                        }
                        combinedReport.put("classes", combinedClasses);
                        combinedReport.put("objectProperties", combinedOps);
                        combinedReport.put("skippedCount", combinedSkipCount);
                        step5JobStatus.get(jobId).put("rmlReport", combinedReport);
                        step5JobStatus.get(jobId).put("rmlContent", combinedRml.toString());
                        step5JobStatus.get(jobId).put("rmlMarkdown", RmlRuleGenerator.renderReportMarkdown(combinedReport));
                        persistRmlReport(taskId, combinedReport, combinedRml.toString(), (String) step5JobStatus.get(jobId).get("rmlMarkdown"));
                        Path combinedNt = outputDir.resolve("instances_combined.nt");
                        try (java.io.OutputStream out = Files.newOutputStream(combinedNt)) {
                            for (Path p : batchNtPaths) Files.copy(p, out);
                        }
                        convertNtToTurtle(combinedNt, instancesPath);
                        appendStep5Log(jobId, "success", "分批执行完成（" + batches.size() + " 批），已合并生成实例文件");
                        for (Path p : batchNtPaths) { try { Files.deleteIfExists(p); } catch (IOException ignored) {} }
                        try { Files.deleteIfExists(combinedNt); } catch (IOException ignored) {}
                    }
                    step5JobStatus.get(jobId).put("progress", 75);

                    // v3.0: rdf:List（直接执行器已在 emitDirectTriples 内生成 rdf:List，直接模式下跳过，避免产出仅 rdf:List 的垃圾 instances.ttl 影响后续 reload）
                    if (!directDone) {
                        long rdfListCount = dpMappings.stream()
                                .filter(dp -> "rdf_list".equals(str(dp.get("collectionType"))) && parseBool(dp.get("isMultiValued"), false))
                                .count();
                        if (rdfListCount > 0) {
                            String rdfListTtl = RmlRuleGenerator.generateRdfListTriples(dpMappings, classTableMap, baseUri, rdfListRows, labelToIriShort, tablePkMap, classToBaseIriShort);
                            if (!rdfListTtl.isEmpty()) {
                                // 追加而非 readString+writeString：避免超大实例文件整串驻留内存 OOM
                                Files.writeString(instancesPath, "\n" + rdfListTtl + "\n", StandardCharsets.UTF_8,
                                        java.nio.file.StandardOpenOption.APPEND, java.nio.file.StandardOpenOption.CREATE);
                            }
                        }
                    }

                    long tp = 0;
                    for (long c : tableRowCounts.values()) tp += c;
                    totalProcessed = (int) tp;
                    step5JobStatus.get(jobId).put("progress", 85);

                    // 8-9. 合并本体 + 实例 TTL：本体走小字符串处理（inverseOf/语法修复/剥离示例个体），
                    // 实例走流式落盘（超大实例不再 Files.readString 整串驻留内存，避免 OOM / PG TEXT 溢出）。
                    appendStep5Log(jobId, "info", "正在合并本体TTL与实例TTL...");
                    boolean isDbOnly = "db_only".equals(mode);
                    String onto = (ttlContent != null) ? ttlContent.strip() : "";
                    if (isDbOnly && !onto.isEmpty()) {
                        String stripped = TtlPostProcessor.stripNamedIndividuals(onto);
                        appendStep5Log(jobId, "info", "已剥离本体中的示例个体 (减少 " + (onto.length() - stripped.length()) + " 字符)");
                        onto = stripped;
                    }
                    String ontoInverse = TtlPostProcessor.addInverseOfDeclarations(onto);
                    if (!ontoInverse.equals(onto)) {
                        onto = TtlSyntaxFixer.fixAll(ontoInverse);
                        appendStep5Log(jobId, "info", "已自动补充 owl:inverseOf 互逆属性声明");
                    } else {
                        onto = TtlSyntaxFixer.fixAll(onto);
                    }
                    onto = TtlPostProcessor.deduplicateSwrlVariableDeclarations(onto);

                    // 实例体：流式写入 merged.ttl（本体 header + 过滤 @prefix/@base/schema 重复后的实例语句）。
                    // 一步到位（skipMerge）跳过此落盘：加载时直接流式解析 instances.ttl，省一次全量写+重读。
                    // 先写同目录临时文件，写完再原子 rename 覆盖 merged.ttl：Step3 生成中途失败时，
                    // 旧 merged.ttl（可能来自上次成功加载、供 Step5「重新加载」复用）保持完好，不被就地截断。
                    if (!skipMerge) {
                        Path mergedPath = mergedInstanceFile(taskId);
                        Files.createDirectories(mergedPath.getParent());
                        Path mergedTmpPath = mergedPath.resolveSibling("merged.ttl.tmp");
                        try {
                            try (java.io.BufferedWriter writer = Files.newBufferedWriter(mergedTmpPath, StandardCharsets.UTF_8)) {
                                writer.write(onto);
                                writer.write("\n\n");
                                long removed = 0;
                                if (Files.exists(instancesPath)) {
                                    removed = TtlPostProcessor.streamFilterSchemaDuplicates(instancesPath, writer);
                                }
                                if (removed > 0) {
                                    appendStep5Log(jobId, "info", "已流式过滤实例文件中 " + removed + " 条 @prefix/@base/schema 声明");
                                }
                            }
                            // 写完才替换；同目录 rename 通常原子，不支持 ATOMIC_MOVE 的文件系统回退普通 REPLACE
                            try {
                                Files.move(mergedTmpPath, mergedPath,
                                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            } catch (java.nio.file.AtomicMoveNotSupportedException amnse) {
                                Files.move(mergedTmpPath, mergedPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            }
                        } catch (Exception e) {
                            // 生成失败：删除临时文件，保留旧 merged.ttl；异常上抛交给外层 catch(Throwable) 标记任务失败
                            try { Files.deleteIfExists(mergedTmpPath); } catch (IOException ignored) {}
                            throw e;
                        }
                        long mergedBytes = Files.size(mergedPath);
                        appendStep5Log(jobId, "success", "实例文件已落盘: " + mergedPath + " (" + (mergedBytes / 1024 / 1024) + " MB)");
                        try {
                            instanceLineCountCache.put(taskId, countLines(mergedPath));
                        } catch (Exception e) {
                            log.warn("实例文件行数统计失败: {}", e.getMessage());
                        }
                    } else {
                        appendStep5Log(jobId, "info", "一步到位：跳过 merged.ttl 落盘，加载时直接流式解析 instances.ttl");
                        // 删除可能存在的旧 merged.ttl：一步到位后 merged.ttl 不再维护，避免后续加载/预览读到陈旧内容
                        try {
                            Files.deleteIfExists(mergedInstanceFile(taskId));
                            instanceLineCountCache.remove(taskId);
                        } catch (IOException ignored) {}
                    }

                    step5JobStatus.get(jobId).put("progress", 95);
                    if (incrementalMode) {
                        step5JobStatus.get(jobId).put("incremental", true);
                        appendStep5Log(jobId, "info", "[增量模式] 加载时将使用追加模式，不会覆盖已有实例");
                    }
                    // outputTtl 仅回存本体 header（小）；实例体在磁盘文件，由 Step5 流式加载
                    outputTtl = onto;

                    // 恢复对象属性映射到 previewInfo
                    if (!opMappings.isEmpty()) {
                        task.setPreviewInfo(objectMapper.writeValueAsString(opMappings));
                    }

                    // 清理临时 CSV / rules
                    try {
                        for (String csvPath : csvPaths.values()) Files.deleteIfExists(Paths.get(csvPath));
                        for (Path chunkCsv : chunkCsvs) Files.deleteIfExists(chunkCsv);
                        Files.deleteIfExists(rulesPath);
                    } catch (Exception ignored) {}
                } else {
                    appendStep5Log(jobId, "warn", "未能读取到DB数据，合并TTL中将仅包含本体定义");
                }
            } else {
                appendStep5Log(jobId, "info", "无数据源或无映射，合并TTL中仅包含本体定义");
            }

            // 6. 无 DB 数据但有本体 → 复制本体（db_only 剥离示例个体 + inverseOf + 修复）
            // 对齐 Python：仅当 merged（ttlBackup）尚无有效内容时才复制本体，
            // 避免覆盖 ttl_only 模式 Step1 已 merge 的用户实例 TTL
            boolean existingMergedUsable = task.getTtlBackup() != null && !task.getTtlBackup().isBlank()
                    && !(task.getTtlBackup().contains("TTL 文件预览") && task.getTtlBackup().contains("实例生成完成后将在此显示完整内容"));
            if (!hasDbData && !ttlContent.isEmpty() && !existingMergedUsable) {
                String content = ttlContent;
                if ("db_only".equals(mode)) {
                    String stripped = TtlPostProcessor.stripNamedIndividuals(content);
                    appendStep5Log(jobId, "info", "已剥离本体中的示例个体 (减少 " + (content.length() - stripped.length()) + " 字符)");
                    content = stripped;
                }
                content = TtlPostProcessor.addInverseOfDeclarations(content);
                content = TtlSyntaxFixer.fixAll(content);
                content = TtlPostProcessor.deduplicateSwrlVariableDeclarations(content);
                outputTtl = content;
                appendStep5Log(jobId, "success", "合并TTL已写入 (" + content.length() + " 字符)");
            } else if (!hasDbData && existingMergedUsable) {
                outputTtl = task.getTtlBackup();
                appendStep5Log(jobId, "info", "已存在合并TTL（Step1 已 merge），保留实例内容不覆盖");
            }

            // 7. 兜底：未生成任何内容
            if (outputTtl == null || outputTtl.isBlank()) {
                appendStep5Log(jobId, "warn", "未生成TTL文件，写入空本体");
                outputTtl = "@prefix : <" + baseUri + "> .\n@prefix owl: <http://www.w3.org/2002/07/owl#> .\n\n# 实例生成未产生数据，请检查映射配置和数据源\n";
            }

            // 收尾前最后检查：期间用户可能已点「停止」，此时不再覆盖为 success
            checkCancelled(jobId);
            // instances.ttl 可能是子进程直写产物：只有走到这里（成功收尾）才认为完整
            if (Files.exists(instanceOutputDir(taskId).resolve("instances.ttl"))) {
                markInstancesComplete(taskId, jobId);
            }
            // 先释放生成占用再置 success：调度器/前端一看到 success 就可能立刻调 loadToJena，
            // 若此时 map 还没移除会被误判 TTL_BUSY。finally 里的 remove 是兜底（幂等）。
            activeGenerateJobs.remove(taskId, jobId);
            step5JobStatus.get(jobId).put("progress", 100);
            step5JobStatus.get(jobId).put("status", "success");
            step5JobStatus.get(jobId).put("processed_rows", totalProcessed);
            appendStep5Log(jobId, "success", "====== 实例生成完成，共处理 " + totalProcessed + " 行 ======");

            // 回存平台（ttlBackup / previewInfo）
            try {
                // task 是 triggerPipelineGenerate 入口的旧快照；生成若超过调度器等待超时，
                // 直接 save 会把旧的 nextScheduledRunAt 覆盖回过去时刻，重读最新实体只改目标字段。
                InstantiationTask freshForTtl = taskRepository.findById(taskId).orElse(null);
                if (freshForTtl != null) {
                    freshForTtl.setTtlBackup(outputTtl);
                    // 重新生成会整体替换 TTL 工件，上一次人工编辑时间不再适用
                    freshForTtl.setTtlEditedAt(null);
                    taskRepository.save(freshForTtl);
                }
                appendStep5Log(jobId, "info", "已将TTL内容同步到平台数据库");
            } catch (Exception e) {
                appendStep5Log(jobId, "warn", "同步TTL到平台数据库失败: " + e.getMessage());
            }

            // 一键执行（directLoad）没有调度器收尾，在此追加执行记录；等价验证模式未真正装载，不记录
            if (directLoad && !verify) {
                Object tc = step5JobStatus.get(jobId).get("triplesCount");
                long loggedTriples = tc instanceof Number ? ((Number) tc).longValue() : 0L;
                appendRunExecutionLog(taskId, runStartedAt, "SUCCESS", jobId, loggedTriples, null);
            }
        } catch (Throwable e) {
            // 捕获 Throwable 而非仅 Exception：OutOfMemoryError / GC overhead limit exceeded 等 Error 若不捕获，
            // 会令本 worker 线程静默死亡，作业永久卡在 processing/LOADING、日志停在最后一行，极难排查。
            if (isCancelled(jobId) || e instanceof JobCancelledException) {
                markCancelled(jobId, "任务已取消");
                appendStep5Log(jobId, "warn", "实例生成任务已被用户取消");
                // 回到「映射已确认」：旧工件若存在会被判定 stale，避免把上次结果当成最新
                if (!verify) updateTaskStatusQuietly(taskId, InstantiationTask.TaskStatus.PREVIEWING);
            } else {
                String err = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
                log.error("实例生成失败: {}", err, e);
                step5JobStatus.get(jobId).put("status", "failed");
                step5JobStatus.get(jobId).put("error", err);
                appendStep5Log(jobId, "error", "实例生成失败: " + err);
                if (!verify) updateTaskStatusQuietly(taskId, InstantiationTask.TaskStatus.FAILED);
                if (directLoad) {
                    appendRunExecutionLog(taskId, runStartedAt, "FAILED", jobId, 0L, err);
                }
            }
            // 失败/取消都可能留下半成品 instances.ttl；merged.ttl 是原子替换的旧成功产物，保留可复用，
            // 但半成品实例文件与成功标记必须删除，否则会被就绪解析器当成可预览/可加载工件。
            clearInstancesComplete(taskId);
            try {
                Files.deleteIfExists(instanceOutputDir(task.getId()).resolve("instances.ttl"));
            } catch (Exception ignored) {
                // 清理失败不影响失败状态
            }
        } finally {
            if (acquired) {
                releasePipelineSlot();
            }
        }
    }

    @Override
    public Map<String, Object> triggerPipelineGenerate(Map<String, Object> request) {
        String taskId = (String) request.get("taskId");
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        // Step3 实例生成引擎：auto / rmlmapper / sdm_rdfizer（默认 auto，见 resolveEngine）
        String engine = resolveEngine(request.get("engine"));

        // 档2 一步到位：跳过 merged.ttl 二次落盘，加载时直接流式解析 instances.ttl
        boolean skipMerge = Boolean.TRUE.equals(request.get("skipMerge"));
        // 档3 直接执行器：DB 行 → 三元组直接入 TDB2（不经 RML 引擎/TTL 序列化）
        boolean directLoad = Boolean.TRUE.equals(request.get("directLoad"));
        boolean overwrite = Boolean.TRUE.equals(request.get("overwrite"));
        // 等价验证模式：只收集直接三元组 + RML 引擎产出做对比，不写 TDB2
        boolean verify = Boolean.TRUE.equals(request.get("verify"));
        // SHACL 实例级校验（一步到位模式）：默认关闭，sync 同步 / async 后台，与 Step5 口径一致
        boolean shaclEnabled = Boolean.TRUE.equals(request.get("shaclEnabled"));
        String shaclMode = (String) request.getOrDefault("shaclMode", "sync");

        String jobId = UUID.randomUUID().toString();
        // 同一任务只允许一个生成作业：两个 worker 共用 instanceOutputDir 会互相覆盖
        // mapping_rules/instances/merged（RML 子进程写 instances.ttl 非原子）。
        String running = activeGenerateJobs.putIfAbsent(taskId, jobId);
        if (running != null) {
            throw new BusinessException(409, "TTL_BUSY: 该任务的实例生成正在进行中，请等待完成后再试");
        }
        Map<String, Object> initStatus = new LinkedHashMap<>();
        initStatus.put("status", "pending");
        initStatus.put("progress", 0);
        initStatus.put("processed_rows", 0);
        initStatus.put("total_rows", 0);
        initStatus.put("task_id", taskId);
        initStatus.put("engine", engine);
        step5JobStatus.put(jobId, initStatus);
        step5JobLogs.put(jobId, java.util.Collections.synchronizedList(new ArrayList<>()));

        // 更新任务状态，使流水线列表能正确显示进度；同时记录本次执行的开始时间
        // （定时调度 / 手动 Step3 / 一键执行都从这里触发，Step5 单独加载在 loadToJena 内记录）
        task.setStatus(InstantiationTask.TaskStatus.LOADING);
        task.setStartedAt(LocalDateTime.now());
        try {
            taskRepository.save(task);
        } catch (RuntimeException e) {
            activeGenerateJobs.remove(taskId, jobId);
            throw e;
        }

        // 登记到 DB：放在任务保存成功之后、提交执行之前——保存失败不会留下 running 孤儿记录；
        // 提交失败在 catch 里立即落终态。服务重启后据此把非终态作业标记失败。
        registerAsyncJob(jobId, "generate", taskId);
        log.info("触发 Step3 实例生成: taskId={}, jobId={}, engine={}", taskId, jobId, engine);
        try {
            ASYNC_EXECUTOR.submit(() -> {
                try {
                    runPipelineGenerate(task, jobId, engine, skipMerge, directLoad, overwrite, verify, shaclEnabled, shaclMode);
                } finally {
                    // 终态落库：成功/失败/取消都要写，重启后查询接口才不会永远 processing
                    persistJobTerminal(jobId);
                    activeGenerateJobs.remove(taskId, jobId);
                }
            });
        } catch (RuntimeException e) {
            // 线程池已关闭等提交失败：作业不会执行，立即落 failed，避免 DB 里永远 running
            persistJobTerminal(jobId);
            activeGenerateJobs.remove(taskId, jobId);
            throw e;
        }

        Map<String, Object> jobResponse = new LinkedHashMap<>();
        jobResponse.put("jobId", jobId);
        jobResponse.put("status", "pending");
        return jobResponse;
    }

    @Override
    public Map<String, Object> getPipelineGenerateStatus(String jobId) {
        java.util.Map<String, Object> status = step5JobStatus.get(jobId);
        if (status != null) {
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>(status);
            java.util.List<java.util.Map<String, Object>> logs = step5JobLogs.get(jobId);
            result.put("logCount", logs != null ? logs.size() : 0);
            return result;
        }
        // 内存态没有该作业：服务重启后内存丢失（或非法 jobId）。从 DB 兜底返回终态，
        // 没有记录/仍 running 则按 failed 返回——不能让调度器/前端永远轮询 processing。
        return lostJobStatus(jobId);
    }

    @Override
    public SseEmitter streamPipelineGenerate(String jobId) {
        SseEmitter emitter = new SseEmitter(21_600_000L);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> log.warn("Step3 SSE连接异常: {}", e.getMessage()));

        ASYNC_EXECUTOR.submit(() -> {
            try {
                java.util.List<java.util.Map<String, Object>> logs = step5JobLogs.get(jobId);
                int tailIndex = 0;

                // 有界回放尾部日志：刚点开日志页时能看到"检测到实例文件/开始加载"等关键提示，
                // 又避免回放全量历史（海量日志会导致浏览器卡顿）。
                if (logs != null) {
                    synchronized (logs) {
                        tailIndex = Math.max(0, logs.size() - 50);
                    }
                }

                // 轮询新日志；"skipped" 是增量模式下"无数据变更跳过"的终态，"cancelled" 是用户停止的终态，需一并视为结束
                while (true) {
                    java.util.Map<String, Object> status = step5JobStatus.get(jobId);
                    if (status == null) {
                        // 服务重启后内存态丢失：立即推 done(failed) 收尾，避免 SSE 永久挂起
                        finishLostJobStream(jobId, emitter);
                        return;
                    }
                    boolean finished = ("success".equals(status.get("status"))
                            || "failed".equals(status.get("status"))
                            || "skipped".equals(status.get("status"))
                            || "cancelled".equals(status.get("status")))
                            && !Boolean.FALSE.equals(status.get("reasoningDone"));

                    if (logs != null) {
                        synchronized (logs) {
                            while (tailIndex < logs.size()) {
                                try {
                                    emitter.send(SseEmitter.event().name("log")
                                            .data(objectMapper.writeValueAsString(logs.get(tailIndex))));
                                } catch (Exception ignored) {}
                                tailIndex++;
                            }
                        }
                    }

                    if (finished) {
                        java.util.Map<String, Object> donePayload = new java.util.LinkedHashMap<>();
                        donePayload.put("status", status.get("status"));
                        donePayload.put("progress", status.getOrDefault("progress", 100));
                        donePayload.put("error", status.get("error"));
                        donePayload.put("skipped", status.getOrDefault("skipped", false));
                        emitter.send(SseEmitter.event().name("done")
                                .data(objectMapper.writeValueAsString(donePayload)));
                        emitter.complete();
                        return;
                    }

                    try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                }
            } catch (Exception e) {
                log.warn("Step3 SSE流失败: {}", e.getMessage());
                try {
                    emitter.send(SseEmitter.event().name("error").data("{\"message\":\"" + e.getMessage().replace("\"", "'") + "\"}"));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(e);
                }
            }
        });

        return emitter;
    }

    @Override
    public SseEmitter streamPipelineLoad(String jobId) {
        SseEmitter emitter = new SseEmitter(21_600_000L);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> log.warn("Step5 SSE连接异常: {}", e.getMessage()));

        ASYNC_EXECUTOR.submit(() -> {
            try {
                java.util.List<java.util.Map<String, Object>> logs = step5JobLogs.get(jobId);
                int tailIndex = 0;

                // 有界回放尾部日志：刚点开日志页时能看到"检测到实例文件/开始加载"等关键提示，
                // 又避免回放全量历史（海量日志会导致浏览器卡顿）。
                if (logs != null) {
                    synchronized (logs) {
                        tailIndex = Math.max(0, logs.size() - 50);
                    }
                }

                // 轮询新日志
                while (true) {
                    java.util.Map<String, Object> status = step5JobStatus.get(jobId);
                    if (status == null) {
                        // 服务重启后内存态丢失：立即推 done(failed) 收尾，避免 SSE 永久挂起
                        finishLostJobStream(jobId, emitter);
                        return;
                    }
                    boolean finished = ("success".equals(status.get("status"))
                            || "failed".equals(status.get("status"))
                            || "cancelled".equals(status.get("status")))
                            && !Boolean.FALSE.equals(status.get("reasoningDone"));

                    if (logs != null) {
                        synchronized (logs) {
                            while (tailIndex < logs.size()) {
                                try {
                                    emitter.send(SseEmitter.event().name("log")
                                            .data(objectMapper.writeValueAsString(logs.get(tailIndex))));
                                } catch (Exception ignored) {}
                                tailIndex++;
                            }
                        }
                    }

                    if (finished) {
                        java.util.Map<String, Object> donePayload = new java.util.LinkedHashMap<>();
                        donePayload.put("status", status.get("status"));
                        donePayload.put("progress", status.getOrDefault("progress", 100));
                        donePayload.put("error", status.get("error"));
                        emitter.send(SseEmitter.event().name("done")
                                .data(objectMapper.writeValueAsString(donePayload)));
                        emitter.complete();
                        return;
                    }

                    try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                }
            } catch (Exception e) {
                log.warn("Step5 SSE流失败: {}", e.getMessage());
                try {
                    emitter.send(SseEmitter.event().name("error").data("{\"message\":\"" + e.getMessage().replace("\"", "'") + "\"}"));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(e);
                }
            }
        });

        return emitter;
    }

    /** TTL 工件来源（预览/下载/编辑/加载的唯一事实源）。 */
    private enum TtlSource { DISK_MERGED, DISK_INSTANCES, DB, NONE }

    /** TTL 工件解析结果。 */
    private static final class TtlArtifact {
        final TtlSource source;
        final Path file;
        final String dbContent;
        final long totalBytes;
        final String version;
        final boolean ready;
        final String reason;

        private TtlArtifact(TtlSource source, Path file, String dbContent, long totalBytes,
                            String version, boolean ready, String reason) {
            this.source = source;
            this.file = file;
            this.dbContent = dbContent;
            this.totalBytes = totalBytes;
            this.version = version;
            this.ready = ready;
            this.reason = reason;
        }

        static TtlArtifact disk(TtlSource source, Path file, long totalBytes, String version) {
            return new TtlArtifact(source, file, null, totalBytes, version, true, "");
        }

        static TtlArtifact db(String content) {
            // 不调用 getBytes：超大 ttl_only TTL 会额外分配一份等长 byte[]；这里只扫描计数
            return new TtlArtifact(TtlSource.DB, null, content,
                    utf8Length(content), ttlDbVersion(content), true, "");
        }

        /** 计算 UTF-8 字节数但不分配 byte[]（避免 DB TTL 全文再复制一份）。 */
        private static long utf8Length(String s) {
            long n = 0;
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                n += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
                i += Character.charCount(cp);
            }
            return n;
        }

        static TtlArtifact none(String reason) {
            return new TtlArtifact(TtlSource.NONE, null, null, 0, "", false, reason);
        }
    }

    /** 是否是「仅 TTL」模式（无数据源）。与 loadToJena 的判定口径一致。 */
    private boolean isTtlOnlyTask(InstantiationTask task) {
        return task != null && (task.getDatasourceId() == null || task.getDatasourceId().isBlank());
    }

    /** 可用的 TTL 文本：排除空串与 Step4 占位示例内容。 */
    private String usableTtl(String content) {
        if (content == null || content.isBlank()) return null;
        if (content.contains("TTL 文件预览") && content.contains("实例生成完成后将在此显示完整内容")) return null;
        return content;
    }

    /** 比较 TTL 内容时的归一化：统一换行并去首尾空白。 */
    private static String normalizeTtlForCompare(String content) {
        return content == null ? "" : content.replace("\r\n", "\n").strip();
    }

    /** rdf:type 谓词与 owl:NamedIndividual 的固定 IRI。 */
    private static final String RDF_TYPE_IRI = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
    private static final String OWL_NAMED_INDIVIDUAL_IRI = "http://www.w3.org/2002/07/owl#NamedIndividual";

    /**
     * 判断 dbTtl 是否只是本体 schema（没有实例数据），两种情况：
     * 1) 与本体 TTL 完全一致（忽略换行/首尾空白）；
     * 2) 合并过一次的模型副本（长度略大、文本不再逐字相等，但主体 IRI 全部来自本体）。
     * 两种情况都要求没有 rdf:type 业务实例；实例可以没有显式 rdf:type，
     * 因此第二种再用「是否引入新的主语 IRI」兜底。
     * 先按长度快速判定，避免对 GB 级 ttlBackup 做 replace/strip 复制整串造成 OOM。
     * 与本体 TTL 完全一致也不等于「没有实例」：教育等本体 TTL 会内嵌示例个体，
     * 必须再流式解析确认没有实例三元组才能判为 schema-only。
     */
    private boolean isSchemaOnlyTtl(String dbTtl, String ontologyContent) {
        String ontology = usableTtl(ontologyContent);
        if (ontology == null) return false;
        // 与本体模型完全一致（忽略换行/首尾空白）且没有实例三元组
        if (dbTtl.length() <= (long) ontology.length() + 64
                && normalizeTtlForCompare(dbTtl).equals(normalizeTtlForCompare(ontology))
                && !containsInstanceTriples(dbTtl)) {
            return true;
        }
        // 合并过一次的模型副本长度会略大于本体、文本也不再逐字相等（合并会追加空白/去重），
        // 但主体 IRI 仍全部来自本体 → 依然只是 schema，不能当实例加载。
        // 大本体上做主体集合比对成本高，沿用上面的「长度接近」口径即可。
        if (ontology.length() > 4 * 1024 * 1024) return false;
        // 长度上限避免对 GB 级实例 TTL 做全量解析；没有实例类型 + 主体全部来自本体才判定。
        if (dbTtl.length() > (long) ontology.length() * 2 + 8192) return false;
        return !containsInstanceTriples(dbTtl) && hasOnlyOntologySubjects(dbTtl, ontology);
    }

    /**
     * 内容中所有主语 IRI 是否都来自本体模型（描述 schema 的语句主语是类/属性 IRI）。
     * 实例 TTL 即使不给实例写 rdf:type，也会引入新的实例主语，从而在此判定为「非 schema」。
     * 空白节点主语不参与判定：模型自身的 OWL 限制/SWRL 规则也常以空白节点作主语，
     * 合并后的模型副本同样带这些空白节点；真正的实例若有 rdf:type 已由 containsInstanceTriples 判为实例。
     */
    private static boolean hasOnlyOntologySubjects(String content, String ontology) {
        java.util.Set<String> ontologySubjects = new java.util.HashSet<>();
        try {
            org.apache.jena.riot.RDFParser.create()
                    .fromString(ontology)
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .parse(new org.apache.jena.riot.system.StreamRDFBase() {
                        @Override
                        public void triple(org.apache.jena.graph.Triple triple) {
                            org.apache.jena.graph.Node subject = triple.getSubject();
                            if (subject.isURI()) ontologySubjects.add(subject.getURI());
                        }
                    });
        } catch (Exception e) {
            return false;
        }
        if (ontologySubjects.isEmpty()) return false;
        boolean[] onlyOntologySubjects = {true};
        try {
            org.apache.jena.riot.RDFParser.create()
                    .fromString(content)
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .parse(new org.apache.jena.riot.system.StreamRDFBase() {
                        @Override
                        public void triple(org.apache.jena.graph.Triple triple) {
                            if (!onlyOntologySubjects[0]) return;
                            org.apache.jena.graph.Node subject = triple.getSubject();
                            // 空白节点不是实例证据（见方法注释）
                            if (subject.isURI() && !ontologySubjects.contains(subject.getURI())) {
                                onlyOntologySubjects[0] = false;
                            }
                        }
                    });
        } catch (Exception e) {
            return false;
        }
        return onlyOntologySubjects[0];
    }

    /** 本体内嵌的个体通常形如 `:Alice a :Student`；rdf:type 指向本体词汇的声明不算实例。 */
    private static boolean containsInstanceTriples(String content) {
        boolean[] found = {false};
        org.apache.jena.riot.system.StreamRDF sink = new org.apache.jena.riot.system.StreamRDFBase() {
            @Override
            public void triple(org.apache.jena.graph.Triple triple) {
                if (found[0]) return;
                org.apache.jena.graph.Node predicate = triple.getPredicate();
                if (!predicate.isURI() || !RDF_TYPE_IRI.equals(predicate.getURI())) return;
                org.apache.jena.graph.Node object = triple.getObject();
                if (!object.isURI()) return;
                String uri = object.getURI();
                if (OWL_NAMED_INDIVIDUAL_IRI.equals(uri) || !isSchemaVocabType(uri)) found[0] = true;
            }
        };
        try {
            org.apache.jena.riot.RDFParser.create()
                    .fromString(content)
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .parse(sink);
        } catch (Exception e) {
            // 解析失败不在此处判死：保守按含实例处理，合法性留给加载/保存环节校验
            return true;
        }
        return found[0];
    }

    /** 是否为 RDF/OWL/SWRL 等本体词汇中的「声明类型」（不是业务实例类型）。 */
    private static boolean isSchemaVocabType(String uri) {
        return uri.startsWith("http://www.w3.org/1999/02/22-rdf-syntax-ns#")
                || uri.startsWith("http://www.w3.org/2000/01/rdf-schema#")
                || uri.startsWith("http://www.w3.org/2002/07/owl#")
                || uri.startsWith("http://www.w3.org/2003/11/swrl")
                || uri.startsWith("http://www.w3.org/2001/XMLSchema#")
                || uri.startsWith("http://www.w3.org/ns/shacl#")
                || uri.startsWith("http://www.w3.org/ns/prov#");
    }

    /**
     * Step1 的输入来源与就绪状态。仅 TTL 模式的数据源就是作业关联的本体模型 TTL
     * （上传的 TTL 是可选的补充/覆盖），所以只要关联了本体模型就允许进入下一步；
     * 是否含实例个体只用于提示（不含个体时加载后实例数为 0），不再拦截。
     */
    private Map<String, Object> evaluateTtlInput(InstantiationTask task) {
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        boolean ttlOnly = isTtlOnlyTask(task);
        String originalTtl = task == null ? null : task.getOriginalTtl();
        String ontology = usableTtl(originalTtl);
        String uploaded = task == null ? null : usableTtl(task.getUploadedTtl());
        boolean ontologySelected = task != null && task.getOntologyId() != null
                && !task.getOntologyId().isBlank();
        boolean hasSaved = ttlOnly && hasSavedTtl(task, originalTtl);

        String source;
        boolean hasInstanceData;
        boolean editedArtifact = hasSaved && task != null && task.getTtlEditedAt() != null;
        if (editedArtifact) {
            // Step4 手工修改优先：实际加载读的是磁盘 merged.ttl / ttlBackup，而不是残留的 uploaded_ttl
            source = "saved";
            hasInstanceData = savedHasInstanceData(task, originalTtl);
        } else if (uploaded != null) {
            source = "uploaded";
            hasInstanceData = !isSchemaOnlyTtl(uploaded, originalTtl);
        } else if (hasSaved) {
            source = "saved";
            hasInstanceData = savedHasInstanceData(task, originalTtl);
        } else if (ontology != null || ontologySelected) {
            source = "ontology";
            hasInstanceData = ontology != null && !isSchemaOnlyTtl(ontology, ontology);
        } else {
            source = "none";
            hasInstanceData = false;
        }

        String reason = "";
        if (ttlOnly) {
            if ("ontology".equals(source) && ontology == null) {
                reason = "点击\"下一步\"将获取并直接加载关联的本体模型 TTL";
            } else if ("ontology".equals(source) && !hasInstanceData) {
                reason = "将直接使用关联的本体模型 TTL：它只包含类/属性，不含实例个体，加载后实例数为 0；"
                        + "如需业务数据，请上传含实例的 TTL 或改用数据库模式";
            } else if ("uploaded".equals(source) && !hasInstanceData) {
                reason = "上传的 TTL 只有类/属性，不含实例个体，加载后实例数为 0";
            } else if ("none".equals(source)) {
                reason = "任务尚未关联 TTL，请重新选择本体模型或上传 TTL";
            }
        }
        input.put("mode", ttlOnly ? "ttl_only" : "database");
        input.put("source", source);
        input.put("hasOntologyModel", ontology != null);
        input.put("ontologySelected", ontologySelected);
        input.put("hasUploadedInstanceTtl", uploaded != null);
        input.put("uploadedIsModelOnly", "uploaded".equals(source) && !hasInstanceData);
        input.put("hasSavedTtl", hasSaved);
        input.put("ttlEdited", task != null && task.getTtlEditedAt() != null);
        input.put("hasInstanceData", hasInstanceData);
        input.put("ready", !ttlOnly || !"none".equals(source));
        input.put("reason", reason);
        return input;
    }

    /**
     * 任务里是否已有可复用的 TTL 产物（Step1 重新合并时不要用关联模型覆盖它）：
     * 1) Step4 人工修改过（ttlEditedAt 非空）——用户的修改优先，哪怕内容只剩 schema；
     * 2) 磁盘 merged.ttl 非空（Step4 编辑/替换或历史合并产物）；
     * 3) DB ttlBackup 不只是本体 schema（含实例数据）。
     */
    private boolean hasSavedTtl(InstantiationTask task, String ontologyContent) {
        if (task == null) return false;
        Path merged = mergedInstanceFile(task.getId());
        boolean hasDiskTtl = false;
        try {
            hasDiskTtl = Files.exists(merged) && Files.size(merged) > 0;
        } catch (IOException ignored) {
            // 读不到磁盘文件就继续看 DB
        }
        String dbTtl = usableTtl(task.getTtlBackup());
        // Step4 人工修改过且产物仍在：用户的修改优先，哪怕内容只剩 schema
        if (task.getTtlEditedAt() != null && (hasDiskTtl || dbTtl != null)) return true;
        if (hasDiskTtl) return true;
        return dbTtl != null && !isSchemaOnlyTtl(dbTtl, ontologyContent);
    }

    /** 已保存产物是否含实例个体（仅用于「加载后实例数为 0」提示，不参与拦截）。 */
    private boolean savedHasInstanceData(InstantiationTask task, String ontologyContent) {
        if (task == null) return false;
        Path merged = mergedInstanceFile(task.getId());
        try {
            if (Files.exists(merged) && Files.size(merged) > 0) return true;
        } catch (IOException ignored) {
            // 读不到磁盘文件就继续看 DB
        }
        String dbTtl = usableTtl(task.getTtlBackup());
        return dbTtl != null && !isSchemaOnlyTtl(dbTtl, ontologyContent);
    }

    /** 已保存实例 TTL 的字节/字符规模，供 merge 响应展示（磁盘优先）。 */
    private long existingInstanceTtlSize(InstantiationTask task) {
        if (task == null) return 0;
        Path merged = mergedInstanceFile(task.getId());
        try {
            if (Files.exists(merged)) return Files.size(merged);
        } catch (IOException ignored) {
            // 忽略，回退 DB
        }
        String dbTtl = usableTtl(task.getTtlBackup());
        return dbTtl == null ? 0 : dbTtl.length();
    }

    private static String ttlDbVersion(String content) {
        return content.length() + "-" + Integer.toHexString(content.hashCode());
    }

    private static String ttlFileVersion(Path file, long size) {
        try {
            return size + "-" + Files.getLastModifiedTime(file).toMillis();
        } catch (Exception e) {
            return String.valueOf(size);
        }
    }

    /**
     * 解析任务当前的 TTL 工件：磁盘 merged.ttl > 磁盘 instances.ttl + DB header > DB（仅 TTL 模式）。
     * db 模式在未生成实例时返回 NONE，绝不回退原始本体 TTL（避免把类/属性当实例数据加载）。
     */
    private TtlArtifact resolveTtlArtifact(InstantiationTask task) {
        if (task == null) return TtlArtifact.none("流水线任务不存在");
        Path merged = mergedInstanceFile(task.getId());
        if (Files.exists(merged)) {
            try {
                long size = Files.size(merged);
                if (size > 0) return TtlArtifact.disk(TtlSource.DISK_MERGED, merged, size, ttlFileVersion(merged, size));
            } catch (IOException e) {
                log.warn("读取 merged.ttl 失败: taskId={} error={}", task.getId(), e.getMessage());
            }
        }
        if (!isTtlOnlyTask(task)) {
            String header = usableTtl(task.getTtlBackup());
            Path instances = instanceOutputDir(task.getId()).resolve("instances.ttl");
            if (header != null && Files.exists(instances) && instancesComplete(task)) {
                try {
                    long size = Files.size(instances);
                    if (size > 0) {
                        // 预览/编辑实际会物化成 merged.ttl（header + instances），
                        // 这里把 header 字节数一并计入，避免 editMode 阈值判断偏小。
                        long totalBytes = size + TtlArtifact.utf8Length(header);
                        return TtlArtifact.disk(TtlSource.DISK_INSTANCES, instances, totalBytes,
                                ttlFileVersion(instances, size));
                    }
                } catch (IOException e) {
                    log.warn("读取 instances.ttl 失败: taskId={} error={}", task.getId(), e.getMessage());
                }
            }
            boolean alreadyLoaded = task.getStatus() == InstantiationTask.TaskStatus.COMPLETED
                    || task.getStatus() == InstantiationTask.TaskStatus.REASONING;
            return TtlArtifact.none(alreadyLoaded
                    ? "实例文件已清理，可从 TDB2 反导后重新加载，或在 Step3 重新生成实例"
                    : "尚未生成实例 TTL，请先完成 Step3 实例生成");
        }
        // 仅 TTL 模式：加载源优先历史合并产物（ttlBackup），其次是用户上传后尚未合并的 TTL，
        // 最后直接使用作业关联的本体模型 TTL（这就是「仅 TTL」的数据源，可能不含实例个体，
        // 加载后实例数为 0，由界面提示，不再拦截）。
        String dbTtl = usableTtl(task.getTtlBackup());
        if (dbTtl != null) return TtlArtifact.db(dbTtl);
        String uploadedTtl = usableTtl(task.getUploadedTtl());
        if (uploadedTtl != null) {
            return TtlArtifact.none("TTL 已上传但尚未合并，请在 Step1 点击\"下一步\"完成合并");
        }
        String originalTtl = usableTtl(task.getOriginalTtl());
        if (originalTtl != null) return TtlArtifact.db(originalTtl);
        return TtlArtifact.none("任务未关联 TTL，请在 Step1 选择本体模型或上传 TTL");
    }

    /** 生成中的 instances.ttl 由子进程直写、非原子；用成功标记或已加载状态判定其完整性。 */
    private boolean instancesComplete(InstantiationTask task) {
        if (task == null) return false;
        if (Files.exists(instanceOutputDir(task.getId()).resolve("instances.ok"))) return true;
        // 兼容本次升级前已成功加载/生成、但没有标记文件的存量任务
        return task.getStatus() == InstantiationTask.TaskStatus.COMPLETED
                || task.getStatus() == InstantiationTask.TaskStatus.REASONING;
    }

    /**
     * 没有磁盘工件但 TDB2 命名图里已有数据（历史 loadToJena 成功后删过 merged.ttl，
     * 或一键执行直接入 TDB2）：允许 Step5 走「反导合成 TTL」兜底加载。
     */
    private boolean canLoadFromExistingGraph(InstantiationTask task) {
        if (task == null || isTtlOnlyTask(task)) return false;
        // FAILED：上次重新生成失败，但更早一次成功加载的数据可能仍在 TDB2 里，允许反导兜底
        return task.getStatus() == InstantiationTask.TaskStatus.COMPLETED
                || task.getStatus() == InstantiationTask.TaskStatus.REASONING
                || task.getStatus() == InstantiationTask.TaskStatus.FAILED;
    }

    /**
     * 按 strict-ready 开关选择解析口径：开启时严格只认生成工件；
     * 关闭（回滚开关）时保持旧行为，db 模式也允许回退 ttlBackup/originalTtl。
     * 前端 getTtlInfo/getTtlFullContent/save 必须与预览用同一口径，否则开关打开后页面会自相矛盾。
     */
    private TtlArtifact currentTtlArtifact(InstantiationTask task) {
        return ttlStrictReady ? resolveTtlArtifact(task) : resolveTtlArtifactLegacy(task);
    }

    /** 旧版宽松解析：merged 磁盘 > DB ttlBackup > originalTtl（不区分模式）。 */
    private TtlArtifact resolveTtlArtifactLegacy(InstantiationTask task) {
        if (task == null) return TtlArtifact.none("流水线任务不存在");
        Path merged = mergedInstanceFile(task.getId());
        if (Files.exists(merged)) {
            try {
                long size = Files.size(merged);
                if (size > 0) return TtlArtifact.disk(TtlSource.DISK_MERGED, merged, size, ttlFileVersion(merged, size));
            } catch (IOException ignored) {}
        }
        String dbTtl = usableTtl(task.getTtlBackup());
        if (dbTtl == null) dbTtl = usableTtl(task.getOriginalTtl());
        if (dbTtl != null) return TtlArtifact.db(dbTtl);
        return TtlArtifact.none("尚未生成实例 TTL");
    }

    /** 编辑模式：full=在线全文编辑；replace=下载后上传替换；none=仅预览/下载。 */
    private String ttlEditMode(TtlArtifact art) {
        if (!art.ready) return "none";
        if (art.totalBytes <= ttlInlineEditMaxBytes) return "full";
        if (art.totalBytes <= ttlReplaceUploadMaxBytes) return "replace";
        return "none";
    }

    /**
     * 磁盘工件与当前任务状态不一致时标记 stale：映射已变更（MAPPING/PREVIEWING），
     * 或最近一次重新生成失败（FAILED，此时磁盘仍是上一次成功产物）。
     */
    private boolean isTtlStale(InstantiationTask task) {
        if (task == null || task.getStatus() == null) return false;
        // 仅 TTL 模式没有生成工件，DB/磁盘 TTL 本身就是源，不存在「上次生成结果」概念
        if (isTtlOnlyTask(task)) return false;
        return task.getStatus() == InstantiationTask.TaskStatus.MAPPING
                || task.getStatus() == InstantiationTask.TaskStatus.PREVIEWING
                || task.getStatus() == InstantiationTask.TaskStatus.FAILED;
    }

    /** 把就绪状态/编辑能力写进预览/信息响应，前端据此渲染编辑入口与步骤闸门。 */
    private void putTtlMeta(Map<String, Object> result, InstantiationTask task, TtlArtifact art) {
        String editMode = ttlEditMode(art);
        result.put("ready", art.ready);
        result.put("source", art.source.name().toLowerCase(Locale.ROOT));
        result.put("totalBytes", art.totalBytes);
        result.put("version", art.version);
        result.put("editMode", editMode);
        result.put("editable", !"none".equals(editMode));
        result.put("stale", isTtlStale(task));
        result.put("busy", task != null && activeGenerateJobs.containsKey(task.getId()));
        // loadable=true 但 ready=false：没有可预览工件，但可从 TDB2 反导后加载
        result.put("loadable", art.ready || canLoadFromExistingGraph(task));
        result.put("readyReason", art.reason == null ? "" : art.reason);
        result.put("inlineEditMaxBytes", ttlInlineEditMaxBytes);
        result.put("replaceUploadMaxBytes", ttlReplaceUploadMaxBytes);
        if (task != null && task.getTtlEditedAt() != null) {
            result.put("editedAt", task.getTtlEditedAt().toString());
        }
    }

    /** 流式读取磁盘 TTL 的指定行区间，避免超大文件整串驻留内存。 */
    private String readTtlPage(Path file, int offset, int limit) {
        StringBuilder sb = new StringBuilder();
        try (java.io.BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int idx = 0;
            int read = 0;
            while ((line = reader.readLine()) != null) {
                if (idx < offset) { idx++; continue; }
                if (read >= limit) break;
                if (read > 0) sb.append('\n');
                sb.append(line);
                read++;
                idx++;
            }
        } catch (IOException e) {
            log.warn("实例文件预览读取失败: {}", e.getMessage());
        }
        return sb.toString();
    }

    /**
     * 从字符串 TTL 取指定行区间，并统计总行数。单次扫描、不做 split，
     * 避免大 DB TTL 预览时额外分配整份行数组（内存翻倍）。
     */
    private String readTtlTextPage(String content, int offset, int limit, long[] totalOut) {
        StringBuilder sb = new StringBuilder();
        int lineNo = 0;
        int start = 0;
        int n = content.length();
        while (start <= n) {
            int end = content.indexOf('\n', start);
            boolean last = end < 0;
            if (last) end = n;
            // limit=0 表示只统计行数（不拼接内容）；limit<0 表示不限
            if (limit != 0 && lineNo >= offset && (limit < 0 || lineNo - offset < limit)) {
                if (sb.length() > 0 || lineNo > offset) sb.append('\n');
                sb.append(content, start, end);
            }
            lineNo++;
            if (last) break;
            start = end + 1;
        }
        if (totalOut != null && totalOut.length > 0) totalOut[0] = lineNo;
        return sb.toString();
    }

    /** 把 instances.ttl + DB header 按需物化为 merged.ttl（仅用户打开 Step4 时触发，纯磁盘流式拼接）。 */
    private boolean ensureMergedFromInstances(InstantiationTask task) {
        if (task == null) return false;
        String taskId = task.getId();
        Path merged = mergedInstanceFile(taskId);
        if (Files.exists(merged)) return true;
        String header = usableTtl(task.getTtlBackup());
        if (header == null) return false;
        Path instances = instanceOutputDir(taskId).resolve("instances.ttl");
        if (!Files.exists(instances)) return false;

        Object lock = ttlMaterializeLocks.computeIfAbsent(taskId, k -> new Object());
        Path tmp = merged.resolveSibling("merged.materialize." + java.util.UUID.randomUUID() + ".tmp");
        try {
            synchronized (lock) {
                if (Files.exists(merged)) return true;
                Files.createDirectories(merged.getParent());
                try (java.io.BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                    writer.write(header);
                    writer.write("\n\n");
                    TtlPostProcessor.streamFilterSchemaDuplicates(instances, writer);
                }
                moveAtomic(tmp, merged);
                instanceLineCountCache.put(taskId, countLines(merged));
                log.info("已按需物化 merged.ttl: taskId={} bytes={}", taskId, Files.size(merged));
                return true;
            }
        } catch (Exception e) {
            log.warn("按需物化 merged.ttl 失败: taskId={} error={}", taskId, e.getMessage());
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            return false;
        }
        // 注意：锁对象不从 map 移除。若在等待者仍持有旧锁时移除，下个请求会创建新锁，
        // 导致两个线程同时写 merged.ttl；每任务一个空 Object 的常驻开销可忽略。
    }

    private void moveAtomic(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 原子写入 TTL 文件（同目录临时文件 + rename），避免中途失败截断旧文件。 */
    private void writeTtlAtomically(Path target, String content) {
        Path tmp = target.resolveSibling(target.getFileName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            backupBeforeReplace(target);
            moveAtomic(tmp, target);
        } catch (IOException e) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            throw new BusinessException("保存 TTL 失败: " + e.getMessage());
        }
    }

    /**
     * 覆盖前给旧 TTL 留一份 .bak：用硬链接而不是复制，几乎零额外 IO/空间；
     * 文件系统不支持硬链接时跳过备份，不阻断保存。
     */
    private void backupBeforeReplace(Path target) {
        try {
            if (!Files.exists(target)) return;
            Path bak = target.resolveSibling(target.getFileName() + ".bak");
            Files.deleteIfExists(bak);
            Files.createLink(bak, target);
        } catch (Exception e) {
            log.warn("TTL 覆盖前备份失败（不影响保存）: target={} error={}", target, e.getMessage());
        }
    }

    @Override
    public Map<String, Object> getTtlPreview(String fileId, int offset, int limit) {
        if (!ttlStrictReady) return getTtlPreviewLegacy(fileId, offset, limit);
        InstantiationTask task = taskRepository.findById(fileId).orElse(null);
        TtlArtifact art = resolveTtlArtifact(task);
        if (art.source == TtlSource.DISK_INSTANCES) {
            if (task != null && activeGenerateJobs.containsKey(task.getId())) {
                throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，暂不能准备预览文件");
            }
            if (ensureMergedFromInstances(task)) {
                art = resolveTtlArtifact(task);
            } else {
                throw new BusinessException("TTL_PREVIEW_FAILED: 无法从 instances.ttl 生成可预览文件，请重新生成实例");
            }
        }
        if (!art.ready) throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("fileId", fileId);
        long totalLines;
        if (art.source == TtlSource.DISK_MERGED) {
            final Path f = art.file;
            totalLines = instanceLineCountCache.computeIfAbsent(fileId, k -> {
                try { return countLines(f); } catch (IOException e) { return -1L; }
            });
            result.put("content", readTtlPage(art.file, offset, limit));
        } else {
            long[] total = {0};
            result.put("content", readTtlTextPage(art.dbContent, Math.max(0, offset), limit, total));
            totalLines = total[0];
        }
        result.put("totalLines", totalLines >= 0 ? totalLines : 0);
        putTtlMeta(result, task, art);
        return result;
    }

    /** 旧版宽松预览：strict-ready 关闭时保持历史行为（允许回退 originalTtl/示例内容）。 */
    private Map<String, Object> getTtlPreviewLegacy(String fileId, int offset, int limit) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        // fileId这里就是taskId，用于查找对应的TTL内容
        InstantiationTask task = taskRepository.findById(fileId).orElse(null);

        // 超大实例：优先从磁盘 merged.ttl 流式分页读取，避免整串驻留内存（7GB+ 会 OOM）
        Path instanceFile = mergedInstanceFile(fileId);
        if (Files.exists(instanceFile)) {
            long total = instanceLineCountCache.computeIfAbsent(fileId, k -> {
                try { return countLines(instanceFile); } catch (IOException e) { return -1L; }
            });
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader reader = Files.newBufferedReader(instanceFile, StandardCharsets.UTF_8)) {
                String line;
                int idx = 0;
                int read = 0;
                while ((line = reader.readLine()) != null) {
                    if (idx < offset) { idx++; continue; }
                    if (read >= limit) break;
                    if (read > 0) sb.append('\n');
                    sb.append(line);
                    read++;
                    idx++;
                }
            } catch (IOException e) {
                log.warn("实例文件预览读取失败: {}", e.getMessage());
            }
            result.put("content", sb.toString());
            result.put("totalLines", total >= 0 ? total : 0);
            result.put("fileId", fileId);
            return result;
        }

        // 优先 merged（ttlBackup），其次 original（originalTtl），对应 _find_ttl_file 的 merged > original
        String dbTtl = (task != null) ? task.getTtlBackup() : null;
        if (dbTtl == null || dbTtl.isEmpty()
                || (dbTtl.contains("TTL 文件预览") && dbTtl.contains("实例生成完成后将在此显示完整内容"))) {
            dbTtl = (task != null) ? task.getOriginalTtl() : null;
        }
        if (dbTtl != null && !dbTtl.isEmpty()
                && !(dbTtl.contains("TTL 文件预览") && dbTtl.contains("实例生成完成后将在此显示完整内容"))) {
            String[] lines = dbTtl.split("\n", -1);
            int total = lines.length;
            int end = Math.min(offset + limit, total);
            StringBuilder sb = new StringBuilder();
            for (int i = offset; i < end; i++) {
                sb.append(lines[i]);
                if (i < end - 1) sb.append("\n");
            }
            result.put("content", sb.toString());
            result.put("totalLines", total);
            result.put("fileId", fileId);
            return result;
        }

        // 返回示例内容
        result.put("fileId", fileId);
        result.put("content", "@prefix : <http://ontomind.org/ontology/> .\n@prefix xsd: <http://www.w3.org/2001/XMLSchema#> .\n\n# TTL文件预览\n# 实例生成后将在此显示完整内容\n");
        result.put("totalLines", 50);
        return result;
    }

    @Override
    public Map<String, Object> getTtlInfo(String taskId) {
        InstantiationTask task = taskRepository.findById(taskId).orElse(null);
        TtlArtifact art = currentTtlArtifact(task);
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("taskId", taskId);
        putTtlMeta(result, task, art);
        // Step1 输入来源明细（与 mergePipelineTtl 同一判定），前端据此提前解释缺失内容
        result.put("ttlInput", evaluateTtlInput(task));
        return result;
    }

    @Override
    public Map<String, Object> getTtlFullContent(String fileId) {
        InstantiationTask task = taskRepository.findById(fileId).orElse(null);
        TtlArtifact art = currentTtlArtifact(task);
        if (art.source == TtlSource.DISK_INSTANCES) {
            if (task != null && activeGenerateJobs.containsKey(task.getId())) {
                throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，暂不能准备编辑文件");
            }
            if (ensureMergedFromInstances(task)) {
                art = resolveTtlArtifact(task);
            } else {
                throw new BusinessException("TTL_PREVIEW_FAILED: 无法从 instances.ttl 生成可编辑文件，请重新生成实例");
            }
        }
        if (!art.ready) throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);
        if (art.totalBytes > ttlInlineEditMaxBytes) {
            throw new BusinessException(413, "TTL_TOO_LARGE: TTL 文件 " + (art.totalBytes / 1024 / 1024)
                    + "MB 超过在线编辑上限 " + (ttlInlineEditMaxBytes / 1024 / 1024)
                    + "MB，请使用「下载→编辑→上传替换」");
        }
        String content;
        if (art.source == TtlSource.DISK_MERGED) {
            try {
                content = Files.readString(art.file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new BusinessException("读取 TTL 全文失败: " + e.getMessage());
            }
        } else {
            content = art.dbContent;
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("fileId", fileId);
        long[] total = {0};
        readTtlTextPage(content, 0, 0, total);
        result.put("content", content);
        result.put("totalLines", total[0]);
        putTtlMeta(result, task, art);
        return result;
    }

    @Override
    public Map<String, Object> saveTtlPreview(String fileId, String content, String expectedVersion) {
        // 版本校验与落盘放在同一把 per-task 写锁内，避免两个标签页同时通过校验后互相覆盖
        Object writeLock = ttlWriteLocks.computeIfAbsent(fileId, k -> new Object());
        synchronized (writeLock) {
            InstantiationTask task = taskRepository.findById(fileId)
                    .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + fileId));
            if (activeGenerateJobs.containsKey(fileId)) {
                throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，暂不能编辑 TTL");
            }
            TtlArtifact art = currentTtlArtifact(task);
            if (!art.ready) throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);
            String versionBeforeMaterialize = art.version;
            if (art.source == TtlSource.DISK_INSTANCES) {
                // 一步到位任务没有 merged.ttl：先物化，再写回磁盘合并文件
                if (!ensureMergedFromInstances(task)) {
                    throw new BusinessException(409, "TTL_NOT_READY: 无法从 instances.ttl 生成可编辑文件，请重新生成实例");
                }
                art = currentTtlArtifact(task);
            }
            if (content == null) throw new BusinessException(400, "TTL 内容不能为空");
            long bytes = TtlArtifact.utf8Length(content);
            if (bytes > ttlInlineEditMaxBytes) {
                throw new BusinessException(413, "TTL_TOO_LARGE: 内容超过在线编辑上限 " + (ttlInlineEditMaxBytes / 1024 / 1024)
                        + "MB，请使用「下载→编辑→上传替换」");
            }
            boolean versionMatches = expectedVersion == null || expectedVersion.isBlank()
                    || expectedVersion.equals(art.version)
                    // DISK_INSTANCES 首次物化后 version 从 instances 变为 merged，别让第一次编辑必然冲突
                    || expectedVersion.equals(versionBeforeMaterialize);
            if (!versionMatches) {
                throw new BusinessException(409, "TTL_VERSION_CONFLICT: TTL 已被其他操作更新，请刷新后重试");
            }
            if (ttlValidateOnSave) validateTurtleContent(content);

            LocalDateTime now = LocalDateTime.now();
            if (art.source == TtlSource.DISK_MERGED) {
                // 预览/下载/加载实际读取的就是这份磁盘文件，必须写回同一处
                writeTtlAtomically(art.file, content);
                instanceLineCountCache.remove(fileId);
                if (isTtlOnlyTask(task) && bytes <= ttlReplaceDbSyncMaxBytes) {
                    // 仅 TTL 模式没有其它生成源：小文件同时回写 DB。否则实例目录被清理后
                    // 磁盘 merged.ttl 丢失，编辑内容会回退到旧的 ttlBackup（与上传替换口径一致）
                    taskRepository.updateTtlBackupAndEditedAt(fileId, content, now);
                } else {
                    taskRepository.updateTtlEditedAt(fileId, now);
                }
            } else {
                // 仅 TTL 模式：没有实例文件，DB ttlBackup 就是加载源
                taskRepository.updateTtlBackupAndEditedAt(fileId, content, now);
            }

            InstantiationTask fresh = taskRepository.findById(fileId).orElse(task);
            TtlArtifact freshArt = currentTtlArtifact(fresh);
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("saved", true);
            result.put("editedAt", now.toString());
            putTtlMeta(result, fresh, freshArt);
            return result;
        }
    }

    @Override
    public Map<String, Object> replaceTtlFile(String taskId, MultipartFile file, String expectedVersion) {
        Object writeLock = ttlWriteLocks.computeIfAbsent(taskId, k -> new Object());
        synchronized (writeLock) {
            InstantiationTask task = taskRepository.findById(taskId)
                    .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));
            if (activeGenerateJobs.containsKey(taskId)) {
                throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，暂不能替换 TTL");
            }
            TtlArtifact art = currentTtlArtifact(task);
            if (!art.ready) throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);
            if (file == null || file.isEmpty()) throw new BusinessException(400, "请选择要上传的 TTL 文件");
            if (file.getSize() > ttlReplaceUploadMaxBytes) {
                throw new BusinessException(413, "TTL_TOO_LARGE: 上传文件超过上限 " + (ttlReplaceUploadMaxBytes / 1024 / 1024)
                        + "MB，请调参后重新生成或线下导入");
            }
            if (expectedVersion != null && !expectedVersion.isBlank() && !expectedVersion.equals(art.version)) {
                throw new BusinessException(409, "TTL_VERSION_CONFLICT: TTL 已被其他操作更新，请刷新后重试");
            }

            // 无论原来源是磁盘还是 DB，替换后统一落到 merged.ttl：预览/下载/加载都优先读它
            Path target = mergedInstanceFile(taskId);
            Path tmp = target.resolveSibling("merged.replace." + java.util.UUID.randomUUID() + ".tmp");
            try {
                Files.createDirectories(target.getParent());
                try (java.io.InputStream in = file.getInputStream()) {
                    Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                if (ttlReplaceValidate) validateTurtleFile(tmp);
                backupBeforeReplace(target);
                moveAtomic(tmp, target);
            } catch (BusinessException e) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                throw e;
            } catch (Exception e) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
                throw new BusinessException("替换 TTL 失败: " + e.getMessage());
            }
            instanceLineCountCache.remove(taskId);
            LocalDateTime now = LocalDateTime.now();
            boolean dbSynced = false;
            if (isTtlOnlyTask(task) && file.getSize() <= ttlReplaceDbSyncMaxBytes) {
                // 仅 TTL 模式没有其它生成源：小文件同步回 DB，回滚/清理实例目录后仍能恢复
                try {
                    taskRepository.updateTtlBackupAndEditedAt(taskId, Files.readString(target, StandardCharsets.UTF_8), now);
                    dbSynced = true;
                } catch (Exception e) {
                    log.warn("替换 TTL 后回写 DB 失败，仅保留磁盘工件: taskId={} error={}", taskId, e.getMessage());
                }
            }
            if (!dbSynced) {
                taskRepository.updateTtlEditedAt(taskId, now);
            }

            InstantiationTask fresh = taskRepository.findById(taskId).orElse(task);
            TtlArtifact freshArt = currentTtlArtifact(fresh);
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            result.put("saved", true);
            result.put("editedAt", now.toString());
            result.put("dbSynced", dbSynced);
            putTtlMeta(result, fresh, freshArt);
            return result;
        }
    }

    /**
     * 在线编辑内容保存前的 Turtle 校验（≤ 在线编辑上限，直接解析字符串）。
     * 先走 RIOT 流式解析；失败再用 Model.read 容错回退（与 loadToJena 的双解析口径一致，
     * 避免本体/规则里个别 SWRL 写法被 RIOT 拒绝、导致「原样保存也报错」）。
     */
    private void validateTurtleContent(String content) {
        try {
            long triples = countTriplesStreaming(content);
            if (triples <= 0) {
                throw new BusinessException(400, "TTL_INVALID: 内容未解析出任何三元组，请确认是有效的 Turtle 文件");
            }
            return;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception riotError) {
            try {
                Model m = ModelFactory.createDefaultModel();
                m.read(new java.io.StringReader(content), null, "TURTLE");
                if (m.isEmpty()) {
                    throw new BusinessException(400, "TTL_INVALID: 内容未解析出任何三元组，请确认是有效的 Turtle 文件");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception modelError) {
                throw new BusinessException(400, "TTL_INVALID: " + riotError.getMessage());
            }
        }
    }

    private long countTriplesStreaming(String content) {
        long[] count = {0L};
        org.apache.jena.riot.system.StreamRDF sink = new org.apache.jena.riot.system.StreamRDFBase() {
            @Override
            public void triple(org.apache.jena.graph.Triple triple) { count[0]++; }

            @Override
            public void quad(org.apache.jena.sparql.core.Quad quad) { count[0]++; }
        };
        org.apache.jena.riot.RDFParser.create()
                .fromString(content)
                .lang(org.apache.jena.riot.Lang.TURTLE)
                .parse(sink);
        return count[0];
    }

    /**
     * 流式解析校验 Turtle（不物化整模型），失败抛 TTL_INVALID 并带解析器错误信息。
     * 小文件（≤ DB 同步上限）RIOT 失败时再尝试 Model.read 容错解析，避免系统自身 SWRL 写法被误杀。
     */
    private void validateTurtleFile(Path file) {
        try (java.io.InputStream in = Files.newInputStream(file)) {
            long[] count = {0L};
            org.apache.jena.riot.system.StreamRDF sink = new org.apache.jena.riot.system.StreamRDFBase() {
                @Override
                public void triple(org.apache.jena.graph.Triple triple) { count[0]++; }

                @Override
                public void quad(org.apache.jena.sparql.core.Quad quad) { count[0]++; }
            };
            org.apache.jena.riot.RDFParser.create()
                    .source(in)
                    .lang(org.apache.jena.riot.Lang.TURTLE)
                    .parse(sink);
            if (count[0] <= 0) {
                throw new BusinessException(400, "TTL_INVALID: 上传内容未解析出任何三元组，请确认是有效的 Turtle 文件");
            }
            return;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception riotError) {
            try {
                if (Files.size(file) > ttlReplaceDbSyncMaxBytes) {
                    throw new BusinessException(400, "TTL_INVALID: " + riotError.getMessage());
                }
                Model m = ModelFactory.createDefaultModel();
                try (java.io.InputStream in = Files.newInputStream(file)) {
                    m.read(in, null, "TURTLE");
                }
                if (m.isEmpty()) {
                    throw new BusinessException(400, "TTL_INVALID: 上传内容未解析出任何三元组，请确认是有效的 Turtle 文件");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception modelError) {
                throw new BusinessException(400, "TTL_INVALID: " + riotError.getMessage());
            }
        }
    }

    @Override
    public Map<String, Object> getRmlReport(String taskId) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Path f = rmlReportFile(taskId);
            if (Files.exists(f)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = objectMapper.readValue(Files.readString(f, StandardCharsets.UTF_8), Map.class);
                result.put("rmlReport", payload.get("rmlReport"));
                result.put("rmlContent", payload.getOrDefault("rmlContent", ""));
                result.put("rmlMarkdown", payload.getOrDefault("rmlMarkdown", ""));
                result.put("hasReport", true);
                return result;
            }
        } catch (Exception e) {
            log.warn("读取 RML 映射报告失败: {}", e.getMessage());
        }
        result.put("hasReport", false);
        return result;
    }

    @Override
    public void downloadRmlReport(String taskId, String type, jakarta.servlet.http.HttpServletResponse response) throws IOException {
        InstantiationTask task = taskRepository.findById(taskId).orElse(null);
        String taskName = (task != null && task.getName() != null && !task.getName().isEmpty()) ? task.getName() : taskId;

        boolean wantJson = "json".equalsIgnoreCase(type);
        boolean wantMd = "md".equalsIgnoreCase(type) || "markdown".equalsIgnoreCase(type);
        // 其余（含 null/空/ttl）默认下载原始 RML TTL

        if (wantMd) {
            String md = readRmlMarkdown(taskId);
            if (md.isEmpty()) {
                writeRmlReportNotFound(response);
                return;
            }
            String encoded = URLEncoder.encode(taskName + "_rml_report.md", StandardCharsets.UTF_8).replace("+", "%20");
            response.setContentType("text/markdown;charset=UTF-8");
            response.setHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename*=UTF-8''" + encoded);
            byte[] bytes = md.getBytes(StandardCharsets.UTF_8);
            response.setContentLength(bytes.length);
            response.getOutputStream().write(bytes);
            response.getOutputStream().flush();
            return;
        }

        Path file = wantJson
                ? rmlReportFile(taskId)
                : instanceOutputDir(taskId).resolve("mapping_rules.ttl");
        if (!Files.exists(file)) {
            writeRmlReportNotFound(response);
            return;
        }
        String fileName = wantJson ? taskName + "_rml_report.json" : taskName + "_rml_mapping.ttl";
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType(wantJson ? "application/json;charset=UTF-8" : "text/turtle");
        response.setHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename*=UTF-8''" + encoded);
        response.setContentLengthLong(Files.size(file));
        try (java.io.InputStream in = Files.newInputStream(file);
             java.io.OutputStream out = response.getOutputStream()) {
            in.transferTo(out);
            out.flush();
        }
    }

    /** 读取持久化的 RML 报告的 Markdown 渲染（不存在返回空串）。 */
    private String readRmlMarkdown(String taskId) {
        try {
            Path f = rmlReportFile(taskId);
            if (Files.exists(f)) {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = objectMapper.readValue(Files.readString(f, StandardCharsets.UTF_8), Map.class);
                return payload.get("rmlMarkdown") == null ? "" : String.valueOf(payload.get("rmlMarkdown"));
            }
        } catch (Exception e) {
            log.warn("读取 RML Markdown 报告失败: {}", e.getMessage());
        }
        return "";
    }

    private void writeRmlReportNotFound(jakarta.servlet.http.HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":404,\"message\":\"RML 映射报告尚未生成\"}");
    }

    @Override
    public void downloadPipelineTtl(String fileId, jakarta.servlet.http.HttpServletResponse response) throws IOException {
        // 先查询任务名称（无论走哪个路径，都使用真实名称）
        String taskName = fileId;
        InstantiationTask task = taskRepository.findById(fileId).orElse(null);
        if (task != null && task.getName() != null) {
            taskName = task.getName();
        }
        // 与预览/编辑同一就绪口径：db 模式未生成实例时禁止下载原始本体 TTL
        if (ttlStrictReady) {
            TtlArtifact art = resolveTtlArtifact(task);
            if (art.source == TtlSource.DISK_INSTANCES) {
                if (task != null && activeGenerateJobs.containsKey(task.getId())) {
                    throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，暂不能准备下载文件");
                }
                if (!ensureMergedFromInstances(task)) {
                    throw new BusinessException("TTL_PREVIEW_FAILED: 无法从 instances.ttl 生成可下载文件，请重新生成实例");
                }
                art = resolveTtlArtifact(task);
            }
            if (!art.ready) throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);
        }

        String encodedName = URLEncoder.encode(taskName + ".ttl", StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType("text/turtle");
        response.setHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename*=UTF-8''" + encodedName);

        // 超大实例：优先流式下载磁盘 merged.ttl（避免 getBytes 对 7GB+ 整串 OOM）
        Path instanceFile = mergedInstanceFile(fileId);
        if (Files.exists(instanceFile)) {
            response.setContentLengthLong(Files.size(instanceFile));
            try (java.io.InputStream in = Files.newInputStream(instanceFile);
                 java.io.OutputStream out = response.getOutputStream()) {
                in.transferTo(out);
                out.flush();
            }
            return;
        }

        // DB 回退：平台数据库 ttlBackup = merged，其次 original（originalTtl）
        String ttlContent = null;
        if (task != null && task.getTtlBackup() != null && !task.getTtlBackup().isEmpty()
                && !(task.getTtlBackup().contains("TTL 文件预览") && task.getTtlBackup().contains("实例生成完成后将在此显示完整内容"))) {
            ttlContent = task.getTtlBackup();
        } else if (task != null && task.getOriginalTtl() != null && !task.getOriginalTtl().isEmpty()) {
            ttlContent = task.getOriginalTtl();
        }

        if (ttlContent == null || ttlContent.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":404,\"message\":\"TTL 内容尚未生成\"}");
            return;
        }

        byte[] bytes = ttlContent.getBytes(StandardCharsets.UTF_8);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }

    @Override
    public Map<String, Object> loadToJena(Map<String, Object> request) {
        String taskId = (String) request.get("taskId");
        boolean overwrite = Boolean.TRUE.equals(request.get("overwrite"));
        String fusekiBaseUrl = (String) request.getOrDefault("fusekiBaseUrl", this.fusekiBaseUrl);
        // SHACL 实例级校验：默认关闭（仅显式传 true 才开启）；模式默认 sync，async 时校验跑后台不阻塞加载完成
        boolean shaclEnabled = Boolean.TRUE.equals(request.get("shaclEnabled"));
        String shaclMode = (String) request.getOrDefault("shaclMode", "sync");
        // 手动 Step5 加载由前端显式置 true 才落执行日志：调度器（定时/立即执行）已统一记录，避免重复
        boolean recordExecutionLog = Boolean.TRUE.equals(request.get("recordExecutionLog"));
        final LocalDateTime loadRequestedAt = LocalDateTime.now();

        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        // 就绪闸门：没有生成工件时拒绝加载（否则会只加载本体 header，甚至把原始本体当实例数据）。
        // 例外：TDB2 命名图里已有数据的历史/一键执行任务允许走「反导合成 TTL」兜底重新加载。
        if (ttlStrictReady) {
            TtlArtifact art = resolveTtlArtifact(task);
            if (!art.ready && !canLoadFromExistingGraph(task)) {
                throw new BusinessException(409, "TTL_NOT_READY: " + art.reason);
            }
            if (activeGenerateJobs.containsKey(taskId)) {
                throw new BusinessException(409, "TTL_BUSY: 实例生成进行中，请等待完成后再加载");
            }
        }

        // 从任务中解析本体实例ID，再查本体实例URI。租户只认任务列（result_info.tenantId 可能是旧值）。
        String instanceId = null;
        String tenantId = task.getTenantId() != null ? task.getTenantId() : "default";
        if (task.getResultInfo() != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                Object v = ri.get("instanceId");
                instanceId = v == null ? null : String.valueOf(v);
            } catch (Exception ignored) {}
        }
        final String resolvedInstanceId = instanceId;
        final String resolvedTenantId = tenantId;
        // 仅TTL模式（无数据源）：用户上传 TTL 可能给同一实例声明多个业务 rdf:type，
        // 概览「实例总数」须按去重实例计数；数据库模式（RML 生成）每实例恰好一个业务类型，按三元组计数即可。
        final boolean isTtlOnly = task.getDatasourceId() == null || task.getDatasourceId().isBlank();
        // 反查本体实例名称与关联本体名称，日志里不再只打印 UUID，便于人工对应到具体实例。
        // 实例不存在直接失败：否则装载会写进无人引用的图，加载成功后概览/推理仍是空的。
        OntologyInstance targetInstance = requireTargetInstance(task);
        String graphUri = (targetInstance.getGraphUri() != null)
                ? targetInstance.getGraphUri()
                : "http://ontomind.com/instance/" + resolvedInstanceId;
        String instanceName = (targetInstance.getName() != null && !targetInstance.getName().isBlank())
                ? targetInstance.getName() : resolvedInstanceId;
        String ontologyName = null;
        String ontologyId = targetInstance.getOntologyId();
        if (ontologyId != null && !ontologyId.isBlank()) {
            try {
                Ontology onto = ontologyService.findById(ontologyId);
                if (onto != null && onto.getName() != null && !onto.getName().isBlank()) {
                    ontologyName = onto.getName();
                }
            } catch (Exception ignored) {
                // 本体已删除等场景下仅回退为不打印本体名称，不影响加载
            }
        }

        // 生成异步任务ID，立即返回给前端
        String jobId = java.util.UUID.randomUUID().toString();
        java.util.Map<String, Object> initStatus = new java.util.LinkedHashMap<>();
        initStatus.put("status", "processing");
        initStatus.put("progress", 0);
        initStatus.put("message", "正在准备...");
        initStatus.put("task_id", taskId);
        step5JobStatus.put(jobId, initStatus);
        step5JobLogs.put(jobId, java.util.Collections.synchronizedList(new java.util.ArrayList<>()));

        if (recordExecutionLog) {
            // 手动 Step5 加载：本次执行从点击加载开始计时；定时调度路径已在生成触发时记录，不覆盖
            task.setStartedAt(loadRequestedAt);
            taskRepository.save(task);
        }

        appendStep5Log(jobId, "info", "====== Step5 加载任务开始 ======");
        appendStep5Log(jobId, "info", "任务: " + task.getName() + " (" + taskId + ")");
        appendStep5Log(jobId, "info", "目标本体实例: " + instanceName + " (" + resolvedInstanceId + ")");
        if (ontologyName != null && !ontologyName.isBlank()) {
            appendStep5Log(jobId, "info", "关联本体: " + ontologyName + " (" + ontologyId + ")");
        }
        appendStep5Log(jobId, "info", "命名图URI: " + graphUri);
        appendStep5Log(jobId, "info", "写入模式: " + (overwrite ? "覆盖" : "增量"));

        // 覆盖模式「换图不删图」：装进带时间戳后缀的新图，旧图装载后切指针 + 后台删；增量装回原图
        final String graphForAsync = resolveLoadGraphUri(graphUri, overwrite);
        if (overwrite && !graphForAsync.equals(graphUri)) {
            appendStep5Log(jobId, "info", "覆盖模式（换图不删图）：装载到新图 " + graphForAsync + "，旧图 " + graphUri + " 将在装载后后台删除");
            // 旧图即将被替换：打断旧图在途推理，避免它继续占用 OxiRS/推理锁与新图推理竞争
            reasoningService.cancelInFlightReasoning(graphUri);
        }
        final String fusekiBaseUrlFinal = fusekiBaseUrl;
        final String finalJobId = jobId;

        // 日志回调：将推理服务的详细日志转发到 SSE 流
        java.util.function.BiConsumer<String, String> logSink = (level, msg) -> appendStep5Log(finalJobId, level, msg);

        // 登记到 DB：前面所有准备均已完成，提交执行前登记。服务重启后据此把非终态作业标记失败。
        registerAsyncJob(jobId, "load", taskId);
        ASYNC_EXECUTOR.submit(() -> {
            try {
                // 排队期间用户可能已点「停止」：入口即检查，避免取消后仍执行加载
                checkCancelled(jobId);
                // Step 1: 从Agent获取完整TTL内容
                step5JobStatus.get(jobId).put("progress", 5);
                step5JobStatus.get(jobId).put("message", "正在从知识服务获取TTL内容...");
                appendStep5Log(jobId, "info", "正在从知识服务获取TTL内容...");
                long ttlFetchStart = System.currentTimeMillis();

                String ttlContent = (task.getTtlBackup() != null) ? task.getTtlBackup().trim() : "";

                // DB 优先：平台数据库 ttlBackup 已保存本体 header；超大实例体在磁盘 merged.ttl 文件，流式加载
                boolean dbUsable = !ttlContent.isEmpty()
                        && !(ttlContent.contains("TTL 文件预览") && ttlContent.contains("实例生成完成后将在此显示完整内容"));
                Path instanceFile = mergedInstanceFile(taskId);
                boolean hasInstanceFile = Files.exists(instanceFile) && Files.size(instanceFile) > 0;
                // 档2：merged.ttl 缺失（一步到位 skipMerge 或旧版删除）时，回退到 instances.ttl（RML 原始输出）+ header 合成流直接解析，
                // 跳过 merged.ttl 二次落盘+重读。merged.ttl 存在时优先用它（分步模式/Step4 编辑后）。
                Path instancesFile = instanceOutputDir(taskId).resolve("instances.ttl");
                boolean hasInstancesFile = !hasInstanceFile && dbUsable
                        && Files.exists(instancesFile) && Files.size(instancesFile) > 0;
                if (hasInstancesFile) {
                    appendStep5Log(jobId, "info", "检测到实例文件 instances.ttl (" + (Files.size(instancesFile) / 1024 / 1024) + " MB)，将流式加载（一步到位，跳过 merged.ttl）");
                } else if (hasInstanceFile) {
                    appendStep5Log(jobId, "info", "检测到实例文件: " + instanceFile + " (" + (Files.size(instanceFile) / 1024 / 1024) + " MB)，将流式加载");
                } else if (dbUsable) {
                    appendStep5Log(jobId, "info", "已从平台数据库读取 TTL (" + ttlContent.length() + " 字符)");
                    // 向后兼容：早期（重建前）生成的 ttlBackup 可能残留重复 swrl:Variable 声明，
                    // 加载前兜底去重一次（幂等，已去重内容原样返回），避免仅靠重新生成才能收敛
                    String deduped = TtlPostProcessor.deduplicateSwrlVariableDeclarations(ttlContent);
                    if (!deduped.equals(ttlContent)) {
                        ttlContent = deduped;
                        appendStep5Log(jobId, "info", "已兜底去除 ttlBackup 中重复的 swrl:Variable 声明");
                    }
                } else {
                    ttlContent = "";
                }

                // 回填：旧版本加载成功后即删除 merged.ttl，但数据仍在 TDB2 命名图内；从 TDB2 反导回合成 TTL，
                // 使存量已加载作业的「重新加载」也能复用完整 TTL（而非只剩 header 的 ttlBackup）。ttl_only 无数据源、不适用。
                if (!hasInstanceFile && !hasInstancesFile && !isTtlOnly) {
                    try {
                        long dumped = reasoningService.dumpNamedGraphToTurtleFile(resolvedTenantId, graphForAsync, instanceFile, 600);
                        if (dumped > 0 && Files.exists(instanceFile) && Files.size(instanceFile) > 0) {
                            hasInstanceFile = true;
                            appendStep5Log(jobId, "info", "已从 TDB2 反导合成 TTL 到 " + instanceFile + " (" + dumped + " 三元组)，后续「重新加载」可直接复用");
                        }
                    } catch (Exception e) {
                        appendStep5Log(jobId, "warn", "从 TDB2 反导合成 TTL 失败，回退 ttlBackup: " + e.getMessage());
                    }
                }

                // db 模式没有实例文件时，绝不能退化成只加载 ttlBackup 里的本体 header（会往实例图写 schema）。
                // 反导也失败就明确报错，让用户回 Step3 重新生成。
                if (!isTtlOnly && !hasInstanceFile && !hasInstancesFile) {
                    String msg = "未找到实例 TTL 工件，且无法从 TDB2 反导合成 TTL，请回 Step3 重新生成实例";
                    appendStep5Log(jobId, "error", msg);
                    step5JobStatus.get(jobId).put("status", "failed");
                    step5JobStatus.get(jobId).put("error", msg);
                    if (recordExecutionLog) {
                        appendRunExecutionLog(taskId, loadRequestedAt, "FAILED", jobId, 0L, msg);
                    }
                    return;
                }
                if (!hasInstanceFile && !hasInstancesFile && (ttlContent == null || ttlContent.isBlank())) {
                    appendStep5Log(jobId, "error", "TTL内容为空，请确认已完成实例生成（Step3）");
                    step5JobStatus.get(jobId).put("status", "failed");
                    step5JobStatus.get(jobId).put("error", "TTL内容为空，请确认已完成实例生成（Step3）");
                    if (recordExecutionLog) {
                        appendRunExecutionLog(taskId, loadRequestedAt, "FAILED", jobId, 0L,
                                "TTL内容为空，请确认已完成实例生成（Step3）");
                    }
                    return;
                }

                long ttlFetchElapsed = System.currentTimeMillis() - ttlFetchStart;
                appendStep5Log(jobId, "success", "TTL内容获取成功" + ((hasInstanceFile || hasInstancesFile) ? "（实例文件流式加载）" : "，长度: " + ttlContent.length() + " 字符") + "，耗时: " + ttlFetchElapsed + "ms");
                step5JobStatus.get(jobId).put("progress", 20);
                step5JobStatus.get(jobId).put("message", "正在加载TTL到TDB2...");
                checkCancelled(jobId);

                // Step 2: 加载 TTL 到 TDB2（跳过同步推理，推理交由异步任务执行）
                appendStep5Log(jobId, "info", "开始加载TTL到TDB2存储引擎...");
                long triplesCount;
                long instanceCount = 0;
                int classCount = 0;
                java.util.Map<String, Long> classInstanceCounts = java.util.Collections.emptyMap();
                java.util.Map<String, Long> propertyFrequency = java.util.Collections.emptyMap();
                try {
                    if (hasInstancesFile) {
                        // 档2：本体 header（ttlBackup）+ 过滤后的 instances.ttl 合成一个流直接解析，跳过 merged.ttl 二次落盘+重读
                        try (java.io.InputStream hdr = new java.io.ByteArrayInputStream(
                                ttlContent.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                             java.io.InputStream inst = TtlPostProcessor.schemaDuplicatesFilterStream(instancesFile);
                             java.io.InputStream combined = new java.io.SequenceInputStream(hdr, inst)) {
                            ReasoningService.TtlLoadStats s = reasoningService.loadTtlStreamIntoTdb2WithStats(
                                    resolvedTenantId, combined, graphForAsync, false, logSink, isTtlOnly,
                                    () -> isCancelled(jobId));
                            triplesCount = s.getTriples();
                            instanceCount = s.getInstances();
                            classCount = s.getClasses();
                            classInstanceCounts = s.getClassInstanceCounts();
                            propertyFrequency = s.getPropertyFrequency();
                        }
                    } else if (hasInstanceFile) {
                        ReasoningService.TtlLoadStats s = reasoningService.loadTtlFileIntoTdb2WithStats(
                                resolvedTenantId, instanceFile, graphForAsync, false, logSink, isTtlOnly,
                                () -> isCancelled(jobId));
                        triplesCount = s.getTriples();
                        instanceCount = s.getInstances();
                        classCount = s.getClasses();
                        classInstanceCounts = s.getClassInstanceCounts();
                        propertyFrequency = s.getPropertyFrequency();
                    } else {
                        ReasoningService.TtlLoadStats s = reasoningService.loadTtlIntoTdb2WithStats(
                                resolvedTenantId, ttlContent, graphForAsync, false, logSink, isTtlOnly,
                                () -> isCancelled(jobId));
                        triplesCount = s.getTriples();
                        instanceCount = s.getInstances();
                        classCount = s.getClasses();
                        classInstanceCounts = s.getClassInstanceCounts();
                        propertyFrequency = s.getPropertyFrequency();
                    }
                    // 覆盖：装载成功后切元数据指针（实例 graphUri）+ 后台删旧图（换图不删图）
                    finalizeOverwriteSwap(resolvedTenantId, resolvedInstanceId, graphUri, graphForAsync, logSink);
                    appendStep5Log(jobId, "success", "TTL加载到TDB2成功: " + triplesCount + " 条三元组");
                    step5JobStatus.get(jobId).put("progress", 50);
                    step5JobStatus.get(jobId).put("message", "TDB2加载完成，共 " + triplesCount + " 条三元组");
                    checkCancelled(jobId);

                    // 记录最后执行时间（手动/定时执行均记录），并持久化 jenaModelName。
                    // task 是 loadToJena 入口加载的旧快照，直接 save 会把旧的 nextScheduledRunAt
                    // 覆盖回「过去时刻」，导致定时调度反复触发；重读最新实体只改目标字段。
                    InstantiationTask freshForSave = taskRepository.findById(taskId).orElse(null);
                    if (freshForSave != null) {
                        freshForSave.setLastScheduledRunAt(LocalDateTime.now());
                        freshForSave.setJenaModelName(graphForAsync);
                        taskRepository.save(freshForSave);
                    }

                    // Step 2.5: SHACL 实例级校验（B2，零额外堆内存，标记不阻断，失败不影响加载）
                    // 开关/模式由 Step5 页面传入：关闭则跳过；异步则提交后台线程，不阻塞加载完成
                    if (!shaclEnabled) {
                        appendStep5Log(jobId, "info", "SHACL 校验已关闭（Step5 开关）");
                    } else if ("async".equalsIgnoreCase(shaclMode)) {
                        appendStep5Log(jobId, "info", "SHACL 校验（异步模式）已提交后台执行");
                        ASYNC_EXECUTOR.submit(() -> {
                            try {
                                ShaclValidationResultDto shacl =
                                        shaclValidationService.validateInstances(graphForAsync, task.getOntologyId());
                                int shaclErr = shacl.getErrorCount();
                                int shaclWarn = shacl.getWarningCount();
                                if (shaclErr + shaclWarn > 0) {
                                    appendStep5Log(jobId, "warn", String.format(
                                            "SHACL 校验: %d 错误 / %d 警告（不阻断加载）", shaclErr, shaclWarn));
                                } else {
                                    appendStep5Log(jobId, "info", "SHACL 校验通过");
                                }
                            } catch (Exception e) {
                                appendStep5Log(jobId, "warn", "SHACL 校验失败: " + e.getMessage());
                            }
                        });
                    } else {
                        try {
                            ShaclValidationResultDto shacl =
                                    shaclValidationService.validateInstances(graphForAsync, task.getOntologyId());
                            int shaclErr = shacl.getErrorCount();
                            int shaclWarn = shacl.getWarningCount();
                            if (shaclErr + shaclWarn > 0) {
                                appendStep5Log(jobId, "warn", String.format(
                                        "SHACL 校验: %d 错误 / %d 警告（不阻断加载）", shaclErr, shaclWarn));
                                step5JobStatus.get(jobId).put("shaclViolations", shaclErr);
                                step5JobStatus.get(jobId).put("shaclWarnings", shaclWarn);
                            } else {
                                appendStep5Log(jobId, "info", "SHACL 校验通过");
                            }
                        } catch (Exception e) {
                            appendStep5Log(jobId, "warn", "SHACL 校验跳过: " + e.getMessage());
                        }
                    }

                    // 增量模式下若本次加载无净增三元组（反复执行同一作业、TTL 内容未变），
                    // 数据未变 → Pellet+SWRL 推断结果不变，跳过全量推理物化。sum/aggregate 等
                    // 非单调规则也因无新输入而无需重算；覆盖模式或真正新增实例时仍走全量推理。
                    if (!overwrite && triplesCount == 0) {
                        appendStep5Log(jobId, "info", "增量加载无净增三元组（数据未变化），跳过 Pellet+SWRL 推理物化");
                        step5JobStatus.get(jobId).put("progress", 90);
                        step5JobStatus.get(jobId).put("message", "数据未变化，跳过推理物化");
                        // 直接标记任务完成（与推理成功路径一致），后续 Step4 会再保存 resultInfo。
                        // 重读最新实体，避免旧快照把 nextScheduledRunAt 覆盖回过去时刻。
                        InstantiationTask freshForCompleted = taskRepository.findById(taskId).orElse(null);
                        if (freshForCompleted != null) {
                            freshForCompleted.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                            freshForCompleted.setCompletedAt(LocalDateTime.now());
                            taskRepository.save(freshForCompleted);
                        }
                    } else {
                        // 异步执行 Pellet + SWRL 推理（提交后台线程，不阻塞加载完成与实例可见性）
                        step5JobStatus.get(jobId).put("progress", 60);
                        step5JobStatus.get(jobId).put("message", "正在启动推理引擎...");
                        appendStep5Log(jobId, "info", "开始异步Pellet+SWRL推理物化...");

                        // 重读最新实体，避免旧快照把 nextScheduledRunAt 覆盖回过去时刻。
                        InstantiationTask freshForReasoning = taskRepository.findById(taskId).orElse(null);
                        if (freshForReasoning != null) {
                            freshForReasoning.setStatus(InstantiationTask.TaskStatus.REASONING);
                            taskRepository.save(freshForReasoning);
                        }

                        step5JobStatus.get(jobId).put("reasoningDone", false);
                        ASYNC_EXECUTOR.submit(() -> {
                            try {
                                // 查询可能已触发后台物化：此时不要 clearAndRematerialize（清溯源 + 抢锁会与在途推理互相打断）
                                if (reasoningService.isReasoningMaterializing(resolvedTenantId, graphForAsync)) {
                                    awaitBackgroundReasoning(jobId, resolvedTenantId, graphForAsync);
                                    InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                    if (t != null) {
                                        t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                        t.setCompletedAt(LocalDateTime.now());
                                        taskRepository.save(t);
                                    }
                                    step5JobStatus.get(jobId).put("reasoningDone", true);
                                    return;
                                }
                                boolean materialized =
                                        reasoningService.clearAndRematerialize(resolvedTenantId, graphForAsync, logSink);
                                if (materialized) {
                                    appendStep5Log(jobId, "success", "Pellet+SWRL推理物化完成");
                                } else {
                                    // 设计内跳过（如模型过大超过推理上限）：数据已加载，只是未做推理
                                    appendStep5Log(jobId, "warn",
                                            "推理物化已跳过（如模型过大），实例数据可正常浏览与 SPARQL 查询");
                                    step5JobStatus.get(jobId).put("warning",
                                            "推理物化已跳过（模型过大），SWRL推断未生成");
                                }
                                InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                if (t != null) {
                                    t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                    t.setCompletedAt(LocalDateTime.now());
                                    taskRepository.save(t);
                                }
                                step5JobStatus.get(jobId).put("reasoningDone", true);
                            } catch (Throwable e) {
                                String em = String.valueOf(e.getMessage());
                                InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                if (em.contains("推理正在进行中")) {
                                    // 在途推理不会被我们打断：按“已在进行中”处理，不记错误
                                    log.info("[Step5-{}] 推理已在进行中，跳过重复触发: {}", jobId, em);
                                    appendStep5Log(jobId, "info", em);
                                } else {
                                    log.warn("[Step5-{}] 推理物化失败 (数据已加载，但SWRL规则推断未生成): {}",
                                            jobId, em);
                                    appendStep5Log(jobId, "warn",
                                            "推理物化失败 (数据加载成功，但SWRL推断未生成): " + em);
                                    if (t != null) {
                                        t.setErrorLog("推理物化失败: " + em);
                                    }
                                    step5JobStatus.get(jobId).put("warning", "推理物化失败，SWRL规则推断未生成");
                                }
                                // 数据加载成功，任务标记为完成
                                if (t != null) {
                                    t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                    t.setCompletedAt(LocalDateTime.now());
                                    taskRepository.save(t);
                                }
                                step5JobStatus.get(jobId).put("reasoningDone", true);
                            } finally {
                                // 兜底：无论是 Exception 还是 Error（乃至 catch 块内的落库异常），都必须让任务落到终态。
                                // 否则任务会永久停在 REASONING，前端一直转圈，调度侧也可能把它当成在途任务重复处理。
                                step5JobStatus.get(jobId).put("reasoningDone", true);
                                try {
                                    InstantiationTask t = taskRepository.findById(taskId).orElse(null);
                                    // 此处数据已加载成功：即便用户取消了「日志等待/推理」，任务也应落到 COMPLETED，
                                    // 不能因为取消留在 REASONING（同 catch 分支的收尾口径）。
                                    if (t != null && t.getStatus() == InstantiationTask.TaskStatus.REASONING) {
                                        t.setStatus(InstantiationTask.TaskStatus.COMPLETED);
                                        t.setCompletedAt(LocalDateTime.now());
                                        taskRepository.save(t);
                                    }
                                } catch (Exception e) {
                                    log.warn("[Step5-{}] 推理收尾落库失败（数据已加载，不影响实例可用性）: {}",
                                            jobId, e.getMessage());
                                }
                            }
                        });

                        step5JobStatus.get(jobId).put("progress", 90);
                        step5JobStatus.get(jobId).put("message", "推理任务已提交，后台执行中...");
                    }
                } catch (Exception e) {
                    // 用户取消：不当作加载失败，也不清理工作目录（merged.ttl 仍可复用），交给外层 catch 标记 cancelled。
                    // 取消可能以 CancellationException（流式 sink 抛出）或经 submitWrite 包装的形式到达，统一以 isCancelled 兜底。
                    if (isCancelled(jobId) || e instanceof JobCancelledException || e instanceof java.util.concurrent.CancellationException) {
                        throw new JobCancelledException("任务已取消");
                    }
                    log.error("TTL加载到TDB2失败: {}", e.getMessage());
                    appendStep5Log(jobId, "error", "TTL加载到TDB2失败: " + e.getMessage());
                    step5JobStatus.get(jobId).put("status", "failed");
                    step5JobStatus.get(jobId).put("error", "TTL加载到TDB2失败: " + e.getMessage());
                    if (recordExecutionLog) {
                        appendRunExecutionLog(taskId, loadRequestedAt, "FAILED", jobId, 0L,
                                "TTL加载到TDB2失败: " + e.getMessage());
                    }
                    // 仅加载失败才清理实例工作目录：失败任务的 merged.ttl（可能数 GB）不可复用，
                    // 若不删会随失败任务积压打满磁盘（历史事故根因）。
                    if (hasInstanceFile) {
                        try {
                            deleteInstanceOutputDir(taskId);
                            appendStep5Log(jobId, "info", "加载失败，实例工作目录已清理，磁盘空间已释放");
                        } catch (Exception ex) {
                            appendStep5Log(jobId, "warn", "实例工作目录清理失败: " + ex.getMessage());
                        }
                    }
                    return;
                }
                // 加载成功：保留 merged.ttl（本体 header + 完整实例体），供 Step5「重新加载」复用合成后的完整 TTL，
                // 无需回 Step3 重新生成。磁盘在任务删除/回滚时由 deleteInstanceOutputDir 释放。

                // Step 3: 构造SPARQL端点地址
                String sparqlEndpoint = fusekiBaseUrlFinal.replaceAll("/+$", "") + "/ontomind/sparql";
                appendStep5Log(jobId, "info", "SPARQL端点: " + sparqlEndpoint);

                // Step 4: 保存加载结果
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> ri = task.getResultInfo() != null
                            ? objectMapper.readValue(task.getResultInfo(), Map.class)
                            : new java.util.LinkedHashMap<>();
                    ri.put("fusekiEndpoint", sparqlEndpoint);
                    ri.put("triplesCount", triplesCount);
                    ri.put("instanceCount", instanceCount);
                    ri.put("classCount", classCount);
                    // 按类实例统计：流式加载时已顺手按类计数（零额外扫描），按实例数降序持久化，
                    // 避免超大实例库进概览时在线 GROUP BY/COUNT 超时。原设计移除 classStats 靠后台回填，
                    // 数千万级三元组下回填的 SELECT DISTINCT 也会超时，导致「实例数据浏览」侧栏永久为空。
                    ri.put("classStats", buildClassStats(classInstanceCounts, resolvedTenantId, graphForAsync));
                    // 业务谓词频次：流式加载时已顺手按谓词计数（零额外扫描），按频次降序持久化，
                    // 供 chat 侧拦截「GROUP BY ?p ORDER BY DESC(?cnt)」类聚合查询（避免大库在线 GROUP BY 超时）。
                    ri.put("propertyStats", buildPropertyStats(propertyFrequency, resolvedTenantId, graphForAsync));
                    ri.put("tdbPath", reasoningService.getTdb2StoragePath());
                    ri.put("graphUri", graphForAsync);
                    ri.put("tenantId", resolvedTenantId);
                    ri.put("instanceId", resolvedInstanceId);
                    ri.put("status", "loaded");
                    // 本次加载已重新精确统计，务必清掉直写（knowledge_update/SPARQL Update）遗留的陈旧标记，
                    // 否则 /overview-stats 会继续隐藏按类统计并触发无谓重算
                    ri.remove(OverviewStatsService.KEY_STALE_AT);
                    // 重读最新实体保存 resultInfo，避免旧快照把 nextScheduledRunAt 覆盖回过去时刻。
                    InstantiationTask freshForSave = taskRepository.findById(taskId).orElse(null);
                    if (freshForSave != null) {
                        freshForSave.setResultInfo(objectMapper.writeValueAsString(ri));
                        taskRepository.save(freshForSave);
                    }
                    appendStep5Log(jobId, "info", "加载结果已保存到任务");
                } catch (Exception e) {
                    appendStep5Log(jobId, "warn", "保存结果到任务失败: " + e.getMessage());
                }

                // 完成（收尾前最后检查：期间用户可能已点「停止」）
                checkCancelled(jobId);
                step5JobStatus.get(jobId).put("status", "success");
                step5JobStatus.get(jobId).put("progress", 100);
                step5JobStatus.get(jobId).put("message", "加载完成");
                step5JobStatus.get(jobId).put("triplesCount", triplesCount);
                step5JobStatus.get(jobId).put("fusekiEndpoint", sparqlEndpoint);
                step5JobStatus.get(jobId).put("tdbPath", reasoningService.getTdb2StoragePath());
                step5JobStatus.get(jobId).put("graphUri", graphForAsync);
                appendStep5Log(jobId, "success", "====== Step5 加载任务完成，共 " + triplesCount + " 条三元组 ======");
                if (recordExecutionLog) {
                    appendRunExecutionLog(taskId, loadRequestedAt, "SUCCESS", jobId, triplesCount, null);
                }

            } catch (Throwable e) {
                if (isCancelled(jobId) || e instanceof JobCancelledException) {
                    markCancelled(jobId, "任务已取消");
                    appendStep5Log(jobId, "warn", "Step5 加载任务已被用户取消");
                } else {
                    String err = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
                    log.error("Step5异步加载异常: {}", err, e);
                    appendStep5Log(jobId, "error", "加载过程异常: " + err);
                    step5JobStatus.get(jobId).put("status", "failed");
                    step5JobStatus.get(jobId).put("error", err);
                    if (recordExecutionLog) {
                        appendRunExecutionLog(taskId, loadRequestedAt, "FAILED", jobId, 0L, err);
                    }
                }
            } finally {
                // 终态落库：成功/失败/取消都要写，重启后查询接口才不会永远 processing
                persistJobTerminal(jobId);
            }
        });

        // 立即返回jobId，前端通过SSE和轮询获取进度
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("jobId", jobId);
        result.put("status", "processing");
        return result;
    }

    /**
     * 把流式加载时数出的按类实例计数构建为概览 classStats 列表（{type, label, count}，按实例数降序）。
     * 中文标签用单条 VALUES + rdfs:label 查询补取（无聚合、短超时、失败仅留空标签不阻断落库），
     * 不在加载路径上对大库跑 COUNT/DISTINCT/GROUP BY。
     */
    private java.util.List<Map<String, Object>> buildClassStats(
            java.util.Map<String, Long> classInstanceCounts, String tenantId, String graphUri) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (classInstanceCounts == null || classInstanceCounts.isEmpty()) {
            return out;
        }
        for (java.util.Map.Entry<String, Long> e : classInstanceCounts.entrySet()) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("type", e.getKey());
            row.put("count", e.getValue());
            row.put("label", "");
            out.add(row);
        }
        // 按实例数降序，与前端在线 SPARQL_TEMPLATES[2] 的 ORDER BY DESC(?count) 口径一致
        out.sort((a, b) -> Long.compare(
                ((Number) b.get("count")).longValue(),
                ((Number) a.get("count")).longValue()));

        // 中文标签补取：单条 VALUES 查询（无聚合），失败/超时仅留空标签，不阻断加载结果落库
        try {
            StringBuilder values = new StringBuilder();
            for (Map<String, Object> row : out) {
                values.append('<').append(row.get("type")).append("> ");
            }
            String labelQuery = "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n\n"
                    + "SELECT ?type ?label WHERE {\n  VALUES ?type { " + values + " }\n"
                    + "  ?type rdfs:label ?label .\n"
                    + "  FILTER(LANG(?label) = \"\" || LANGMATCHES(LANG(?label), \"zh\"))\n}";
            ReasoningService.SparqlQueryResult lr =
                    reasoningService.executeSparqlQuery(tenantId, graphUri, labelQuery, 30_000L);
            if (lr != null && lr.isSuccess() && lr.getResults() != null) {
                java.util.Map<String, String> labelMap = new java.util.HashMap<>();
                for (Map<String, String> r : lr.getResults()) {
                    if (r.get("type") != null && r.get("label") != null) {
                        labelMap.put(r.get("type"), r.get("label"));
                    }
                }
                for (Map<String, Object> row : out) {
                    String lb = labelMap.get(row.get("type"));
                    if (lb != null) row.put("label", lb);
                }
            }
        } catch (Exception e) {
            log.warn("按类统计中文标签补取失败: graphUri={}, error={}", graphUri, e.getMessage());
        }
        return out;
    }

    /**
     * 把流式加载时数出的业务谓词频次构建为 chat 侧 propertyStats 列表（{property, label, count}，按频次降序）。
     * 中文标签用单条 VALUES + rdfs:label 查询补取（无聚合、短超时、失败仅留空标签不阻断落库），
     * 不在加载路径上对大库跑 GROUP BY/COUNT。
     */
    private java.util.List<Map<String, Object>> buildPropertyStats(
            java.util.Map<String, Long> propertyFrequency, String tenantId, String graphUri) {
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (propertyFrequency == null || propertyFrequency.isEmpty()) {
            return out;
        }
        for (java.util.Map.Entry<String, Long> e : propertyFrequency.entrySet()) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("property", e.getKey());
            row.put("count", e.getValue());
            row.put("label", "");
            out.add(row);
        }
        out.sort((a, b) -> Long.compare(
                ((Number) b.get("count")).longValue(),
                ((Number) a.get("count")).longValue()));

        // 中文标签补取：单条 VALUES 查询（无聚合），失败/超时仅留空标签，不阻断加载结果落库
        try {
            StringBuilder values = new StringBuilder();
            for (Map<String, Object> row : out) {
                values.append('<').append(row.get("property")).append("> ");
            }
            String labelQuery = "PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n\n"
                    + "SELECT ?property ?label WHERE {\n  VALUES ?property { " + values + " }\n"
                    + "  ?property rdfs:label ?label .\n"
                    + "  FILTER(LANG(?label) = \"\" || LANGMATCHES(LANG(?label), \"zh\"))\n}";
            ReasoningService.SparqlQueryResult lr =
                    reasoningService.executeSparqlQuery(tenantId, graphUri, labelQuery, 30_000L);
            if (lr != null && lr.isSuccess() && lr.getResults() != null) {
                java.util.Map<String, String> labelMap = new java.util.HashMap<>();
                for (Map<String, String> r : lr.getResults()) {
                    if (r.get("property") != null && r.get("label") != null) {
                        labelMap.put(r.get("property"), r.get("label"));
                    }
                }
                for (Map<String, Object> row : out) {
                    String lb = labelMap.get(row.get("property"));
                    if (lb != null) row.put("label", lb);
                }
            }
        } catch (Exception e) {
            log.warn("业务谓词频次中文标签补取失败: graphUri={}, error={}", graphUri, e.getMessage());
        }
        return out;
    }

    @Override
    public Map<String, Object> getPipelineLoadStatus(String jobId) {
        java.util.Map<String, Object> status = step5JobStatus.get(jobId);
        if (status != null) {
            java.util.Map<String, Object> result = new java.util.LinkedHashMap<>(status);
            java.util.List<java.util.Map<String, Object>> logs = step5JobLogs.get(jobId);
            result.put("logCount", logs != null ? logs.size() : 0);
            return result;
        }
        // 内存态没有该作业：服务重启后内存丢失（或非法 jobId）。从 DB 兜底返回终态，
        // 没有记录/仍 running 则按 failed 返回——不能让前端永远转圈。
        return lostJobStatus(jobId);
    }

    @Override
    public Map<String, Object> cancelPipelineJob(String jobId) {
        // 标记取消请求，worker 线程在检查点感知后终止；已在跑的子进程（RMLMapper/SDM-RDFizer）强制销毁兜底。
        cancelRequests.put(jobId, true);
        Process p = runningSubprocesses.get(jobId);
        if (p != null) {
            try { p.destroyForcibly(); } catch (Exception ignored) { /* 进程已退出 */ }
        }
        java.util.Map<String, Object> status = step5JobStatus.get(jobId);
        boolean cancelled = false;
        if (status != null && !isTerminalJobStatus(status.get("status"))) {
            markCancelled(jobId, "任务已取消");
            appendStep5Log(jobId, "warn", "用户请求停止，任务已取消");
            cancelled = true;
        }
        // 兜底：任务尚未登记（status 为空），也保留取消标记，worker 启动后首次检查点即退出
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("cancelled", cancelled || status == null);
        resp.put("status", status != null ? status.get("status") : "unknown");
        return resp;
    }

    @Override
    public Map<String, Object> executePipelineSparql(String taskId, String query) {
        // 从任务解析本体实例ID，再查命名图URI
        String graphUri = null;
        String tenantId = "default";
        try {
            InstantiationTask task = taskRepository.findById(taskId).orElse(null);
            if (task != null) {
                tenantId = task.getTenantId() != null ? task.getTenantId() : "default";
            }
            if (task != null && task.getResultInfo() != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> ri = objectMapper.readValue(task.getResultInfo(), Map.class);
                // 不再兜底 'default'：绑定丢失时宁可按默认模型查询，也不要悄悄切到默认实例的图。
                Object v = ri.get("instanceId");
                String instanceId = v == null ? null : String.valueOf(v);
                if (instanceId != null && !instanceId.isBlank()) {
                    graphUri = instanceRepository.findById(instanceId)
                            .map(OntologyInstance::getGraphUri)
                            .orElse(null);
                }
            }
        } catch (Exception e) {
            log.debug("获取本体实例图URI失败: {}", e.getMessage());
        }

        // 优先使用 ReasoningService 直接查询 TDB2（共享 Dataset，无需网络调用）
        try {
            org.apache.jena.query.Dataset dataset = reasoningService.getDataset(tenantId);
            if (dataset != null) {
                dataset.begin(org.apache.jena.query.ReadWrite.READ);
                try {
                    org.apache.jena.rdf.model.Model model;
                    boolean isNamedModel = false;
                    if (graphUri != null && dataset.containsNamedModel(graphUri)) {
                        model = dataset.getNamedModel(graphUri);
                        isNamedModel = true;
                    } else {
                        model = dataset.getDefaultModel();
                    }
                    if (model != null && !model.isEmpty()) {
                        org.apache.jena.query.Query jenaQuery =
                                org.apache.jena.query.QueryFactory.create(query);
                        // 仅当查询的是 default model（union graph）时，才注入 FROM 限定命名图
                        // named model 已限定范围，注入 FROM 会导致 Jena 在隐式 Dataset 中找不到命名图
                        if (!isNamedModel && graphUri != null && !query.toUpperCase().contains("FROM ")) {
                            String upperQuery = query.toUpperCase();
                            int whereIdx = upperQuery.indexOf("WHERE");
                            if (whereIdx > 0) {
                                query = query.substring(0, whereIdx) +
                                        "FROM <" + graphUri + ">\n" +
                                        query.substring(whereIdx);
                            }
                        }
                        org.apache.jena.query.Query finalQuery =
                                org.apache.jena.query.QueryFactory.create(query);
                        try (org.apache.jena.query.QueryExecution qexec =
                                     org.apache.jena.query.QueryExecutionFactory.create(finalQuery, model)) {
                            org.apache.jena.query.ResultSet rs = qexec.execSelect();
                            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                            org.apache.jena.query.ResultSetFormatter.outputAsJSON(bos, rs);
                            @SuppressWarnings("unchecked")
                            Map<String, Object> parsed = objectMapper.readValue(bos.toString(), Map.class);
                            return parsed;
                        }
                    }
                } finally {
                    dataset.end();
                }
            }
        } catch (Exception e) {
            log.warn("直接查询TDB2失败: {}", e.getMessage());
        }

        return Map.of("results", List.of(), "error", "SPARQL查询服务不可用（TDB2 不可用）");
    }

    // ==================== 定时调度 ====================

    @Override
    @Transactional
    public Map<String, Object> updatePipelineSchedule(String taskId, Map<String, Object> body) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        boolean enabled = Boolean.TRUE.equals(body.get("scheduleEnabled"));
        String cron = (String) body.get("scheduleCron");

        if (enabled && (cron == null || cron.isBlank())) {
            throw new BusinessException("启用调度时必须提供cron表达式");
        }

        if (enabled) {
            try {
                CronExpression parsed = CronExpression.parse(cron);
                task.setNextScheduledRunAt(parsed.next(LocalDateTime.now()));
            } catch (IllegalArgumentException e) {
                throw new BusinessException("无效的cron表达式: " + cron + " — " + e.getMessage());
            }
        } else {
            task.setNextScheduledRunAt(null);
        }

        task.setScheduleEnabled(enabled);
        task.setScheduleCron(enabled ? cron : null);

        // 保存时间过滤配置（如果提供）
        if (body.containsKey("timeFilterConfig")) {
            Object tfc = body.get("timeFilterConfig");
            if (tfc instanceof Map) {
                try {
                    task.setTimeFilterConfig(objectMapper.writeValueAsString(tfc));
                } catch (JsonProcessingException e) {
                    throw new BusinessException("序列化 timeFilterConfig 失败: " + e.getMessage());
                }
            } else if (tfc instanceof String) {
                task.setTimeFilterConfig((String) tfc);
            }
        }

        taskRepository.save(task);

        log.info("流水线调度已更新: taskId={}, enabled={}, cron={}", taskId, enabled, cron);
        return convertPipelineTaskToMap(task);
    }

    @Override
    public Map<String, Object> getPipelineSchedule(String taskId) {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("scheduleEnabled", task.getScheduleEnabled() != null && task.getScheduleEnabled());
        result.put("scheduleCron", task.getScheduleCron());
        result.put("lastScheduledRunAt", task.getLastScheduledRunAt() != null ? task.getLastScheduledRunAt().toString() : null);
        // 展示用「上次执行」：lastScheduledRunAt 失败时不推进，故取 completedAt / 最新执行日志的更大值
        LocalDateTime lastExecutedAt = resolveLastExecutedAt(task);
        result.put("lastExecutedAt", lastExecutedAt != null ? lastExecutedAt.toString() : null);
        result.put("nextScheduledRunAt", task.getNextScheduledRunAt() != null ? task.getNextScheduledRunAt().toString() : null);
        result.put("timeFilterConfig", task.getTimeFilterConfig());
        return result;
    }

    /**
     * 最近一次执行结束时间（展示用）：取 lastScheduledRunAt、completedAt、执行日志 finishedAt 的最大值。
     * lastScheduledRunAt 是增量水位，失败时不推进；只看它会让「上次执行」在失败后停留在更早时间。
     */
    private LocalDateTime resolveLastExecutedAt(InstantiationTask task) {
        LocalDateTime latest = task.getLastScheduledRunAt();
        if (task.getCompletedAt() != null && (latest == null || task.getCompletedAt().isAfter(latest))) {
            latest = task.getCompletedAt();
        }
        if (task.getExecutionLogs() != null) {
            try {
                List<Map<String, Object>> logs = objectMapper.readValue(
                        task.getExecutionLogs(), new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> entry : logs) {
                    Object finishedAt = entry.get("finishedAt");
                    if (finishedAt == null) continue;
                    try {
                        LocalDateTime t = LocalDateTime.parse(String.valueOf(finishedAt));
                        if (latest == null || t.isAfter(latest)) {
                            latest = t;
                        }
                    } catch (Exception ignored) {
                        // 单条时间格式异常跳过，不影响其它来源
                    }
                }
            } catch (Exception ignored) {
                // execution_logs 解析失败时退回时间字段
            }
        }
        return latest;
    }

    /**
     * 完整视图转换：供详情/单条查询/update/调度等非列表场景使用，包含全部 TEXT 字段。
     */
    private Map<String, Object> convertPipelineTaskToMap(InstantiationTask task) {
        Map<String, Object> map = toPipelineTaskSummaryMap(task);
        // 补充列表不需要但详情/编辑需要的大型 TEXT 字段
        map.put("tableClassMapping", task.getTableClassMapping());
        map.put("dataPropMapping", task.getTableClassMapping()); // 历史兼容：前端某些场景直接读 dataPropMapping
        map.put("objPropMapping", task.getPreviewInfo());
        map.put("tableJoinKeys", task.getTableJoinKeys());
        map.put("ttlBackup", task.getTtlBackup());
        map.put("resultInfo", task.getResultInfo());
        return map;
    }

    /**
     * 列表视图轻量转换：仅包含列表展示需要的字段，排除 ttlBackup、映射 JSON 等大 TEXT 字段。
     * 与 convertPipelineTaskToMap 相比，不返回 tableClassMapping / dataPropMapping / objPropMapping
     * / ttlBackup / resultInfo 等大型 TEXT 字段，降低 90%+ 的传输量。
     */
    private Map<String, Object> toPipelineTaskSummaryMap(InstantiationTask task) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("id", task.getId());
        map.put("tenantId", task.getTenantId());
        map.put("name", task.getName());
        map.put("version", task.getVersion());
        map.put("ontologyId", task.getOntologyId());
        map.put("datasourceId", task.getDatasourceId());
        map.put("datasourceIds", resolveDatasourceIds(task));
        map.put("status", mapPipelineStatus(task.getStatus()));
        map.put("mode", ""); // 下面从resultInfo提取真实mode后再覆盖
        map.put("description", task.getDescription());
        // 列表不返回完整的映射JSON，仅从fieldPropertyMapping中解析selectedTables
        map.put("createdAt", task.getCreatedAt() != null ? task.getCreatedAt().toString() : null);
        map.put("updatedAt", task.getUpdatedAt() != null ? task.getUpdatedAt().toString() : null);

        // 解析selectedTables
        if (task.getFieldPropertyMapping() != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> fieldMap = objectMapper.readValue(task.getFieldPropertyMapping(), Map.class);
                if (fieldMap.containsKey("selectedTables")) {
                    map.put("selectedTables", fieldMap.get("selectedTables"));
                }
            } catch (Exception ignored) {}
        }

        // 解析租户名称
        if (task.getTenantId() != null) {
            try {
                tenantRepository.findById(task.getTenantId()).ifPresent(tenant -> {
                    map.put("tenantName", tenant.getName());
                });
            } catch (Exception ignored) {}
        }

        // Fuseki相关信息 + 本体实例ID + pipelineMode（从resultInfo解析）
        if (task.getResultInfo() != null) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> resultInfo = objectMapper.readValue(task.getResultInfo(), Map.class);
                if (resultInfo.containsKey("fusekiEndpoint")) {
                    map.put("fusekiEndpoint", resultInfo.get("fusekiEndpoint"));
                }
                if (resultInfo.containsKey("fusekiDatasetName")) {
                    map.put("fusekiDatasetName", resultInfo.get("fusekiDatasetName"));
                }
                if (resultInfo.containsKey("pipelineMode")) {
                    map.put("mode", resultInfo.get("pipelineMode"));
                }
                // 从resultInfo中修复可能滞后的JPA状态
                String riStatus = (String) resultInfo.get("status");
                String riLoadStatus = (String) resultInfo.get("loadStatus");
                boolean riIndicatesLoaded = "loaded".equals(riStatus) || "loaded".equals(riLoadStatus);
                if (riIndicatesLoaded) {
                    String currentMappedStatus = (String) map.get("status");
                    if ("init".equals(currentMappedStatus)
                            || "mapping_generated".equals(currentMappedStatus)
                            || "mapping_confirmed".equals(currentMappedStatus)
                            || "ttl_generated".equals(currentMappedStatus)
                            || "reasoning".equals(currentMappedStatus)) {
                        map.put("status", "loaded");
                    }
                }
                if (resultInfo.containsKey("instanceId")) {
                    String instId = (String) resultInfo.get("instanceId");
                    Optional<OntologyInstance> instOpt = instId == null || instId.isBlank()
                            ? Optional.empty()
                            : instanceRepository.findById(instId);
                    if (instOpt.isPresent()) {
                        OntologyInstance inst = instOpt.get();
                        map.put("instanceId", instId);
                        // 解析本体实例名称和图URI
                        map.put("instanceName", inst.getName());
                        map.put("instanceGraphUri", inst.getGraphUri());
                        // 附加推理进度
                        ReasoningService.ReasoningProgress progress =
                                reasoningService.getReasoningProgress(inst.getTenantId(), inst.getGraphUri());
                        if (progress != null) {
                            Map<String, Object> rpMap = new java.util.LinkedHashMap<>();
                            rpMap.put("percentage", progress.getPercentage());
                            rpMap.put("phase", progress.getPhase());
                            map.put("reasoningProgress", rpMap);
                        } else {
                            // 推理「设计内跳过」（如模型过大）时进度记录被清除，此处回传跳过标记，
                            // 避免前端把已终止的推理误显示为「等待中」。
                            String skipReason = reasoningService.getPelletMaterializeSkipReason(inst.getTenantId(), inst.getGraphUri());
                            if (skipReason != null) {
                                map.put("reasoningSkipped", true);
                                map.put("reasoningSkipReason", skipReason);
                            }
                        }
                    } else {
                        // 关联实例已被删除：任务沦为孤儿，降级为 rolled_back 并隐藏 instanceId，
                        // 避免聊天/数据浏览下拉出现「未命名实例」。
                        map.put("status", "rolled_back");
                    }
                }
            } catch (Exception ignored) {}
        }

        // 如果未从resultInfo中获取到pipelineMode，回退到根据datasourceId推断
        if (map.get("mode") == null || "".equals(map.get("mode"))) {
            map.put("mode", task.getDatasourceId() != null && !task.getDatasourceId().isBlank() ? "db" : "ttl_only");
        }

        // 最近一次作业开始执行时间（生成触发 / 手动 Step5 加载），供列表「开始执行时间」展示
        map.put("startedAt", task.getStartedAt() != null ? task.getStartedAt().toString() : null);
        // 最近一次作业完成时间（含后台推理物化；失败不推进），供列表「最后执行时间」展示
        map.put("completedAt", task.getCompletedAt() != null ? task.getCompletedAt().toString() : null);

        // 调度相关字段
        map.put("scheduleEnabled", task.getScheduleEnabled() != null && task.getScheduleEnabled());
        map.put("scheduleCron", task.getScheduleCron());
        map.put("lastScheduledRunAt", task.getLastScheduledRunAt() != null ? task.getLastScheduledRunAt().toString() : null);
        map.put("nextScheduledRunAt", task.getNextScheduledRunAt() != null ? task.getNextScheduledRunAt().toString() : null);

        // 时间过滤配置
        if (task.getTimeFilterConfig() != null && !task.getTimeFilterConfig().isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> tfc = objectMapper.readValue(task.getTimeFilterConfig(), Map.class);
                map.put("timeFilterConfig", tfc);
            } catch (Exception ignored) {
                map.put("timeFilterConfig", null);
            }
        } else {
            map.put("timeFilterConfig", null);
        }

        // 执行日志（JSON数组，前端解析为列表）
        if (task.getExecutionLogs() != null) {
            try {
                map.put("executionLogs", objectMapper.readValue(task.getExecutionLogs(), List.class));
            } catch (Exception ignored) {
                map.put("executionLogs", List.of());
            }
        } else {
            map.put("executionLogs", List.of());
        }

        return map;
    }

    /**
     * 为每条数据属性映射添加 tableName 字段（从数据源 schema 反查列所属的表）。
     * 在保存映射时调用，避免读取时重复查询数据源导致性能问题。
     */
    private String enrichDataPropMappingWithTableName(String mappingsJson, List<String> datasourceIds) {
        return enrichDataPropMappingWithTableName(mappingsJson, datasourceIds, Set.of());
    }

    private String enrichDataPropMappingWithTableName(String mappingsJson, List<String> datasourceIds, Set<String> selectedTables) {
        if (datasourceIds == null || datasourceIds.isEmpty()) {
            return mappingsJson;
        }
        return enrichDataPropMappingWithTableName(mappingsJson, getDataSourceInfoMultipleFiltered(datasourceIds, selectedTables), selectedTables);
    }

    /**
     * 基于已聚合好的 dsInfo（含 tables/datasourceId）丰富数据属性映射，避免调用方重复拉取数据源信息。
     */
    private String enrichDataPropMappingWithTableName(String mappingsJson, Map<String, Object> dsInfo, Set<String> selectedTables) {
        if (mappingsJson == null || mappingsJson.isBlank()) {
            return mappingsJson;
        }
        if (dsInfo == null) {
            return mappingsJson;
        }
        try {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> mappings = objectMapper.readValue(mappingsJson, List.class);
            if (mappings == null || mappings.isEmpty()) {
                return mappingsJson;
            }

            boolean hasSelection = selectedTables != null && !selectedTables.isEmpty();

            // 构建每个表的完整列信息：tableKey → [{name, type, comment, ...}]
            Map<String, List<Map<String, Object>>> tableColumns = new java.util.LinkedHashMap<>();
            // 所有选中表的全部列（用于跨表搜索）
            List<Map<String, Object>> allColumns = new java.util.ArrayList<>();
            // 表键→数据源ID（用于给每条映射补 datasourceId）
            Map<String, String> tableToDs = new java.util.LinkedHashMap<>();
            // 列名→出现次数（跨数据源/跨表统计，用于判断列名是否全局唯一）
            Map<String, Integer> colNameCount = new java.util.HashMap<>();
            try {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> tables = (List<Map<String, Object>>) dsInfo.getOrDefault("tables", List.of());
                for (Map<String, Object> table : tables) {
                    String tn = tableKey(table);
                    if (tn == null || tn.isEmpty()) continue;
                    if (hasSelection && !selectedTables.contains(tn)) {
                        continue;
                    }
                    tableToDs.put(tn, (String) table.getOrDefault("datasourceId", ""));
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> columns = (List<Map<String, Object>>) table.getOrDefault("columns", List.of());
                    List<Map<String, Object>> colList = new java.util.ArrayList<>();
                    if (columns != null) {
                        for (Map<String, Object> col : columns) {
                            String cn = (String) col.get("name");
                            if (cn == null || cn.isEmpty()) continue;
                            Map<String, Object> c = new java.util.LinkedHashMap<>();
                            c.put("name", cn);
                            c.put("type", col.getOrDefault("type", ""));
                            c.put("comment", col.getOrDefault("comment", ""));
                            c.put("table", tn);
                            colList.add(c);
                            // 系统字段保留在表列列表（供列存在性/匹配判断），但不进全局唯一列索引（避免 id/时间戳 污染反查）
                            if (!isSystemColumn(cn)) {
                                allColumns.add(c);
                                colNameCount.merge(cn, 1, Integer::sum);
                            }
                        }
                    }
                    tableColumns.put(tn, colList);
                }
            } catch (Exception e) {
                log.warn("获取数据源 schema 用于丰富映射失败: {}", e.getMessage());
                return mappingsJson;
            }

            // 列名→表键 反向索引：仅对全局唯一的列名建立，避免跨数据源/跨表同名列（如 id、name）误归因到错误表
            Map<String, String> colToTable = new java.util.LinkedHashMap<>();
            for (Map<String, Object> c : allColumns) {
                String cn = (String) c.get("name");
                if (cn != null && !cn.isEmpty() && colNameCount.getOrDefault(cn, 0) == 1) {
                    colToTable.putIfAbsent(cn, (String) c.get("table"));
                }
            }

            // 按 className 分组（className 缺失时回退 classLabel，避免误归入 _unclassified_）
            Map<String, List<Map<String, Object>>> classGroups = new java.util.LinkedHashMap<>();
            for (Map<String, Object> m : mappings) {
                String cn = (String) m.getOrDefault("className", "");
                if (cn.isEmpty()) cn = (String) m.getOrDefault("classLabel", "");
                if (cn.isEmpty()) cn = "_unclassified_";
                classGroups.computeIfAbsent(cn, k -> new java.util.ArrayList<>()).add(m);
            }

            // 逐类处理
            for (Map.Entry<String, List<Map<String, Object>>> entry : classGroups.entrySet()) {
                String className = entry.getKey();
                List<Map<String, Object>> classMappings = entry.getValue();

                // 1) 确定该类的"匹配表"：已有 tableName 中出现最多的表
                String matchingTable = determineMatchingTable(classMappings, className, tableColumns);

                // 2) 逐条补全
                for (Map<String, Object> m : classMappings) {
                    String tableName = (String) m.getOrDefault("tableName", "");
                    String column = (String) m.getOrDefault("column", "");
                    String propLabel = (String) m.getOrDefault("propertyLabel", "");
                    String propIri = (String) m.getOrDefault("propertyIri", "");
                    int confidence = parseConf(m, 0);

                    // 2a) 补 tableName：优先该类匹配表 → 列名反查
                    if ((tableName == null || tableName.isEmpty()) && column != null && !column.isEmpty()) {
                        // 已有 column，按"匹配表优先"回填 tableName
                        if (matchingTable != null && tableHasColumn(tableColumns, matchingTable, column)) {
                            tableName = matchingTable;
                        } else {
                            tableName = colToTable.getOrDefault(column, "");
                        }
                        m.put("tableName", tableName);
                    } else if ((tableName == null || tableName.isEmpty()) && matchingTable != null) {
                        // 没有 column 也没有 tableName，先设匹配表
                        tableName = matchingTable;
                        m.put("tableName", matchingTable);
                    }

                    // 2b) 补 column：匹配表优先 → 其他表 fallback
                    if (column == null || column.isEmpty()) {
                        String bestCol = null;
                        String bestTable = null;
                        int bestScore = 0;

                        // 先在匹配表中找
                        if (tableName != null && !tableName.isEmpty() && tableColumns.containsKey(tableName)) {
                            var result = findBestColumnMatch(propLabel, propIri, tableColumns.get(tableName));
                            if (result != null) {
                                bestCol = result.getKey();
                                bestScore = result.getValue();
                                bestTable = tableName;
                            }
                        }

                        // 匹配表未找到（或分数太低），且该属性尚未归属任何表时，才跨表搜索。
                        // 一旦 tableName 已定（该类匹配表已知），跨表强取列会产生「表A + 列B」的自相矛盾映射，
                        // 触发 SDM-RDFizer "attribute missing" 刷屏并静默丢三元组；此时应留空由下游校验兜底。
                        if ((bestCol == null || bestScore < 4) && (tableName == null || tableName.isEmpty())) {
                            for (Map.Entry<String, List<Map<String, Object>>> tc : tableColumns.entrySet()) {
                                if (tc.getKey().equals(tableName)) continue; // 已搜过
                                var result = findBestColumnMatch(propLabel, propIri, tc.getValue());
                                if (result != null && result.getValue() > bestScore) {
                                    bestCol = result.getKey();
                                    bestScore = result.getValue();
                                    bestTable = tc.getKey();
                                }
                            }
                        }

                        if (bestCol != null && bestScore >= 4) {
                            m.put("column", bestCol);
                            // 更新 columnType / columnComment
                            for (Map<String, Object> colInfo : allColumns) {
                                if (bestCol.equals(colInfo.get("name")) && bestTable.equals(colInfo.get("table"))) {
                                    m.putIfAbsent("columnType", colInfo.getOrDefault("type", ""));
                                    m.putIfAbsent("columnComment", colInfo.getOrDefault("comment", ""));
                                    break;
                                }
                            }
                            if ((tableName == null || tableName.isEmpty()) && bestTable != null) {
                                m.put("tableName", bestTable);
                            }
                            // 自动补全标记：降低置信度
                            int origConf = parseConf(m, 0);
                            if (origConf <= 0) {
                                m.put("confidence", 3);
                                m.put("reason", "自动从数据库列推断（匹配表优先）");
                            }
                        }
                    }

                    // 2c) 补 datasourceId：根据最终确定的 tableName（tableKey）回填所属数据源
                    String resolvedTable = (String) m.getOrDefault("tableName", "");
                    if (resolvedTable != null && !resolvedTable.isEmpty()) {
                        m.put("datasourceId", tableToDs.getOrDefault(resolvedTable, ""));
                    }
                }
            }

            return objectMapper.writeValueAsString(mappings);
        } catch (Exception e) {
            log.warn("丰富 dataPropMapping 失败: {}", e.getMessage());
            return mappingsJson;
        }
    }

    /** 确定某个类的"匹配表"：已填 tableName 的映射中出现次数最多的表 */
    private String determineMatchingTable(List<Map<String, Object>> classMappings, String className,
                                          Map<String, List<Map<String, Object>>> tableColumns) {
        Map<String, Integer> tableCounts = new java.util.LinkedHashMap<>();
        String firstClassIri = null;
        for (Map<String, Object> m : classMappings) {
            String tn = (String) m.getOrDefault("tableName", "");
            String col = (String) m.getOrDefault("column", "");
            if (firstClassIri == null || firstClassIri.isEmpty()) {
                String iri = (String) m.getOrDefault("classIri", "");
                if (iri != null && !iri.isEmpty()) {
                    firstClassIri = iri;
                }
            }
            if (tn != null && !tn.isEmpty() && col != null && !col.isEmpty()) {
                tableCounts.merge(tn, 1, Integer::sum);
            }
        }
        if (!tableCounts.isEmpty()) {
            return tableCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .orElse(null);
        }
        // 无已有映射时，按类名+classIri匹配表名
        return matchClassNameToTable(className, tableColumns.keySet(), firstClassIri);
    }

    /** 类名 → 表名 模糊匹配 */
    private String matchClassNameToTable(String className, Set<String> tableNames) {
        return matchClassNameToTable(className, tableNames, null);
    }

    /** 类名 → 表名 模糊匹配（支持从 classIri 提取英文名辅助匹配） */
    private String matchClassNameToTable(String className, Set<String> tableNames, String classIri) {
        if (tableNames.isEmpty()) return null;

        // 1) classIri 短名与表名的原始精确匹配（最权威信号，先于任何归一化/模糊匹配，
        //    避免 t_psr_ds_transformer 被宽松的 "transformer" 单词匹配抢先命中 t_ast_ds_transformer）
        if (classIri != null && !classIri.isEmpty()) {
            String shortName = classIri.contains("#") ? classIri.substring(classIri.lastIndexOf('#') + 1)
                    : classIri.substring(classIri.lastIndexOf('/') + 1);
            if (!shortName.isEmpty()) {
                for (String tn : tableNames) {
                    if (tn.equalsIgnoreCase(shortName)) return tn;
                }
            }
        }

        // 2) 归一化（去下划线/连字符/空格）后的候选词匹配
        List<String> candidates = new ArrayList<>();
        if (className != null && !className.isEmpty()) {
            candidates.add(className.toLowerCase().replace(" ", "").replace("-", "").replace("_", ""));
        }
        // 从 classIri 提取英文短名（同样去下划线/连字符，保证与表名归一化后可比）
        if (classIri != null && !classIri.isEmpty()) {
            String shortName = classIri.contains("#") ? classIri.substring(classIri.lastIndexOf('#') + 1)
                    : classIri.substring(classIri.lastIndexOf('/') + 1);
            if (!shortName.isEmpty()) {
                candidates.add(shortName.toLowerCase().replace(" ", "").replace("-", "").replace("_", ""));
            }
        }
        if (candidates.isEmpty()) return null;

        for (String cand : candidates) {
            // 精确匹配（忽略大小写和下划线）
            for (String tn : tableNames) {
                String t = tn.toLowerCase().replace("_", "").replace("-", "");
                if (t.equals(cand)) return tn;
            }
            // 包含匹配
            for (String tn : tableNames) {
                String t = tn.toLowerCase().replace("_", "").replace("-", "");
                if (t.contains(cand) || cand.contains(t)) return tn;
            }
            // 单词级匹配：table name中的单词包含候选词
            for (String tn : tableNames) {
                String t = tn.toLowerCase().replace("_", " ").replace("-", " ");
                for (String word : t.split("\\s+")) {
                    if (word.equals(cand) || (word.length() >= 3 && cand.length() >= 3
                            && (word.contains(cand) || cand.contains(word)))) {
                        return tn;
                    }
                }
            }
        }
        return null;
    }

    /** 检查某表是否包含指定列名 */
    private boolean tableHasColumn(Map<String, List<Map<String, Object>>> tableColumns, String tableName, String columnName) {
        List<Map<String, Object>> cols = tableColumns.get(tableName);
        if (cols == null || columnName == null) return false;
        return cols.stream().anyMatch(c -> columnName.equalsIgnoreCase(str(c.get("name"))));
    }

    /**
     * 在给定列列表中查找与属性语义最匹配的列。
     * 返回 Map.Entry<列名, 匹配分数>，未找到返回 null。
     * 匹配策略：属性标签/IRI 短名 与 列名/列注释 的单词重叠 + 同义词语义扩展
     */
    private Map.Entry<String, Integer> findBestColumnMatch(String propLabel, String propIri,
                                                            List<Map<String, Object>> columns) {
        if (columns == null || columns.isEmpty()) return null;
        Set<String> propWords = extractPropWords(propLabel, propIri);
        if (propWords.isEmpty()) return null;

        String bestCol = null;
        int bestScore = 0;
        for (Map<String, Object> col : columns) {
            String colName = (String) col.getOrDefault("name", "");
            String colComment = (String) col.getOrDefault("comment", "");
            if (colName.isEmpty() || isSystemColumn(colName)) continue;

            Set<String> colWords = extractColumnWords(colName, colComment);
            int score = 0;
            // 属性词与列名/注释词直接重叠
            for (String pw : propWords) {
                for (String cw : colWords) {
                    if (pw.equals(cw)) {
                        score += 3;
                    } else if (cw.contains(pw) || pw.contains(cw)) {
                        score += 1;
                    }
                }
            }
            // 常见同义词加分
            score += synonymBonus(propWords, colWords);

            if (score > bestScore) {
                bestScore = score;
                bestCol = colName;
            }
        }
        return bestCol != null ? new java.util.AbstractMap.SimpleEntry<>(bestCol, bestScore) : null;
    }

    /** 从属性标签和IRI中提取语义关键词 */
    private Set<String> extractPropWords(String propLabel, String propIri) {
        Set<String> words = new java.util.LinkedHashSet<>();
        // 从 propertyLabel 中提取中文词（去掉括号内容）
        if (propLabel != null && !propLabel.isEmpty()) {
            String cleaned = propLabel.replaceAll("[（(][^)）]*[)）]", "").trim();
            if (!cleaned.isEmpty()) {
                words.add(cleaned.toLowerCase());
            }
        }
        // 从 propertyIri 中提取英文短名并拆分单词
        if (propIri != null && !propIri.isEmpty()) {
            String shortName = propIri.contains("#") ? propIri.substring(propIri.lastIndexOf('#') + 1)
                    : propIri.substring(propIri.lastIndexOf('/') + 1);
            // 驼峰/下划线拆分
            for (String part : shortName.split("[_-]")) {
                if (!part.isEmpty()) words.add(part.toLowerCase());
            }
            // 驼峰拆分: marketValue → [market, value]
            String[] camelParts = shortName.split("(?=[A-Z])");
            for (String cp : camelParts) {
                if (!cp.isEmpty()) words.add(cp.toLowerCase());
            }
            // 整体也加入
            words.add(shortName.toLowerCase());
        }
        return words;
    }

    /** 从列名和列注释中提取关键词 */
    private Set<String> extractColumnWords(String colName, String colComment) {
        Set<String> words = new java.util.LinkedHashSet<>();
        // 列名拆分
        for (String part : colName.split("[_-]")) {
            if (!part.isEmpty()) words.add(part.toLowerCase());
        }
        String[] camelParts = colName.split("(?=[A-Z])");
        for (String cp : camelParts) {
            if (!cp.isEmpty()) words.add(cp.toLowerCase());
        }
        words.add(colName.toLowerCase());
        // 列注释中的中文词
        if (colComment != null && !colComment.isEmpty()) {
            for (String w : colComment.split("[，,、\\s]+")) {
                String cw = w.replaceAll("[（(][^)）]*[)）]", "").trim();
                if (!cw.isEmpty() && cw.length() >= 2) {
                    words.add(cw.toLowerCase());
                }
            }
        }
        return words;
    }

    /** 系统字段（id/时间戳等），不应参与语义匹配 */
    private static final Set<String> SYSTEM_COLUMNS = Set.of(
            "id", "created_at", "updated_at", "deleted_at", "is_deleted",
            "create_time", "update_time", "modify_time", "created_time", "modified_at"
    );

    private boolean isSystemColumn(String colName) {
        if (colName == null) return false;
        String c = colName.toLowerCase();
        if (SYSTEM_COLUMNS.contains(c)) return true;
        // 常见审计/ETL/租户隔离字段（与 LLM「排除系统字段」规则一致）。
        // 这些列若不在本体 :表名__列名 里，落到未命中集合会触发 LLM 回退并再次超限，必须跳过。
        return c.startsWith("etl_")                       // etl_time / etl_insert_time / etl_update_time / etl_load_time / etl_date / etl_flag ...
                || c.equals("version") || c.equals("data_version") || c.equals("tenant_id")
                || c.equals("created_by") || c.equals("updated_by") || c.equals("modified_by")
                || c.equals("create_user") || c.equals("update_user") || c.equals("modify_user")
                || c.equals("deleted");
    }

    /** 常见中英文同义词加分 */
    private int synonymBonus(Set<String> propWords, Set<String> colWords) {
        // 中→英同义词映射
        Map<String, List<String>> synonymMap = new java.util.LinkedHashMap<>();
        synonymMap.put("身价", List.of("market_value", "value", "price", "worth"));
        synonymMap.put("价值", List.of("market_value", "value", "price"));
        synonymMap.put("名称", List.of("name", "team"));
        synonymMap.put("年龄", List.of("age"));
        synonymMap.put("进球", List.of("goals", "goal"));
        synonymMap.put("出场", List.of("appearances", "caps", "national_caps"));
        synonymMap.put("组别", List.of("group", "group_name"));
        synonymMap.put("日期", List.of("date", "match_date"));
        synonymMap.put("轮次", List.of("round"));
        synonymMap.put("比分", List.of("score"));
        synonymMap.put("身价实力得分", List.of("market_value_score"));
        synonymMap.put("经验值得分", List.of("experience_score"));
        synonymMap.put("综合得分", List.of("total_score"));
        synonymMap.put("预测", List.of("predicted", "prediction", "bvp", "mc", "xgb", "rf", "ensemble"));
        synonymMap.put("权重", List.of("weights", "factor"));
        synonymMap.put("规则", List.of("rules", "decision", "scoring"));
        synonymMap.put("主场", List.of("home", "advantage"));
        synonymMap.put("大洲", List.of("continent", "region"));
        synonymMap.put("晋级", List.of("qualification", "qualified"));
        synonymMap.put("海外", List.of("overseas", "abroad", "foreign"));
        synonymMap.put("比率", List.of("ratio", "rate", "pct"));
        synonymMap.put("身高", List.of("height"));
        synonymMap.put("场均", List.of("per_game", "avg", "average"));
        synonymMap.put("球队", List.of("team"));
        synonymMap.put("球员", List.of("player"));
        synonymMap.put("比赛", List.of("match"));
        synonymMap.put("参赛方", List.of("team_a", "team_b"));
        synonymMap.put("世界杯", List.of("world_cup"));
        int bonus = 0;
        for (String pw : propWords) {
            List<String> synonyms = synonymMap.get(pw);
            if (synonyms != null) {
                for (String syn : synonyms) {
                    if (colWords.contains(syn)) {
                        bonus += 2;
                    }
                }
            }
        }
        return bonus;
    }

    // ==================== 映射导入/导出 ====================

    @Override
    public void exportMapping(String taskId, HttpServletResponse response) throws IOException {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        Workbook workbook = new XSSFWorkbook();

        // 创建样式：表头加粗 + 背景色
        CellStyle headerStyle = workbook.createCellStyle();
        Font headerFont = workbook.createFont();
        headerFont.setBold(true);
        headerStyle.setFont(headerFont);
        headerStyle.setFillForegroundColor(IndexedColors.GREY_25_PERCENT.getIndex());
        headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        headerStyle.setBorderBottom(BorderStyle.THIN);
        headerStyle.setBorderTop(BorderStyle.THIN);
        headerStyle.setBorderLeft(BorderStyle.THIN);
        headerStyle.setBorderRight(BorderStyle.THIN);

        // ===== Sheet1: 数据属性 =====
        Sheet dataSheet = workbook.createSheet("数据属性");
        String[] dataHeaders = {"类名", "类IRI", "属性IRI", "属性标签", "匹配表",
                "匹配列", "列类型", "列注释", "数据类型", "转换规则", "置信度", "理由",
                "多值属性", "分隔方式", "自定义分隔符", "有序列表"};
        Row dataHeaderRow = dataSheet.createRow(0);
        for (int i = 0; i < dataHeaders.length; i++) {
            Cell cell = dataHeaderRow.createCell(i);
            cell.setCellValue(dataHeaders[i]);
            cell.setCellStyle(headerStyle);
        }

        // 读取数据属性映射 JSON；导出前补齐 SWRL 规则 body 依赖的缺失行
        // （占位行带「SWRL规则依赖补齐」理由，列名/类型沿用同名属性已有映射，避免导出→外部编辑→导入链路再次丢属性）
        String dataPropJson = task.getTableClassMapping();
        List<Map<String, Object>> dataMappings = new java.util.ArrayList<>();
        if (dataPropJson != null && !dataPropJson.isEmpty()) {
            try {
                List<Map<String, Object>> parsed = objectMapper.readValue(
                        dataPropJson, new TypeReference<List<Map<String, Object>>>() {});
                if (parsed != null) dataMappings = parsed;
            } catch (Exception e) {
                log.warn("解析数据属性映射JSON失败: {}", e.getMessage());
            }
        }
        appendMissingRuleBodyRows(dataMappings, task);
        int dataRowIdx = 1;
        for (Map<String, Object> m : dataMappings) {
            Row row = dataSheet.createRow(dataRowIdx++);
            row.createCell(0).setCellValue(str(m.get("className")));
            row.createCell(1).setCellValue(str(m.get("classIri")));
            row.createCell(2).setCellValue(str(m.get("propertyIri")));
            row.createCell(3).setCellValue(str(m.get("propertyLabel")));
            row.createCell(4).setCellValue(str(m.get("tableName")));
            row.createCell(5).setCellValue(str(m.get("column")));
            row.createCell(6).setCellValue(str(m.get("columnType")));
            row.createCell(7).setCellValue(str(m.get("columnComment")));
            row.createCell(8).setCellValue(str(m.get("dataType")));
            row.createCell(9).setCellValue(str(m.get("transformRule")));
            row.createCell(10).setCellValue(toDouble(m.get("confidence")));
            row.createCell(11).setCellValue(str(m.get("reason")));
            row.createCell(12).setCellValue(str(m.get("isMultiValued")));
            row.createCell(13).setCellValue(str(m.get("valueSeparator")));
            row.createCell(14).setCellValue(str(m.get("customSeparator")));
            row.createCell(15).setCellValue(str(m.get("collectionType")));
        }

        // 自动调整列宽（无字体环境会抛异常，仅列宽美观，降级跳过不阻断导出）
        autoSizeColumns(dataSheet, dataHeaders.length);

        // ===== Sheet2: 对象属性 =====
        Sheet objSheet = workbook.createSheet("对象属性");
        String[] objHeaders = {"源类", "源类IRI", "源匹配表", "源表关联列", "属性IRI",
                "属性标签", "目标类IRI", "目标类标签", "目标匹配表", "目标表关联列", "匹配列", "置信度", "理由",
                "源表关联列(复合)", "目标表关联列(复合)"};
        Row objHeaderRow = objSheet.createRow(0);
        for (int i = 0; i < objHeaders.length; i++) {
            Cell cell = objHeaderRow.createCell(i);
            cell.setCellValue(objHeaders[i]);
            cell.setCellStyle(headerStyle);
        }

        // 读取对象属性映射 JSON（存储在 previewInfo 中）
        String objPropJson = task.getPreviewInfo();
        if (objPropJson != null && !objPropJson.isEmpty()) {
            try {
                List<Map<String, Object>> objMappings = objectMapper.readValue(
                        objPropJson, new TypeReference<List<Map<String, Object>>>() {});
                int rowIdx = 1;
                for (Map<String, Object> m : objMappings) {
                    Row row = objSheet.createRow(rowIdx++);
                    // 复合关联列：多列用逗号拼接导出；单列字段统一从复合首列回填，保证导出 Excel 自洽
                    // （单列为空但复合有值时，填首列，避免导出表里单列为空误导用户）
                    List<String> srcComps = strList(m.get("sourceMatchedColumns"));
                    List<String> tgtComps = strList(m.get("targetMatchedColumns"));
                    String srcSingle = str(m.get("sourceMatchedColumn"));
                    if (srcSingle.isEmpty() && !srcComps.isEmpty()) srcSingle = srcComps.get(0);
                    String tgtSingle = str(m.get("targetMatchedColumn"));
                    if (tgtSingle.isEmpty() && !tgtComps.isEmpty()) tgtSingle = tgtComps.get(0);
                    row.createCell(0).setCellValue(str(m.get("className")));
                    row.createCell(1).setCellValue(str(m.get("classIri")));
                    row.createCell(2).setCellValue(str(m.get("sourceTableName")));
                    row.createCell(3).setCellValue(srcSingle);
                    row.createCell(4).setCellValue(str(m.get("objectPropertyIri")));
                    row.createCell(5).setCellValue(str(m.get("objectPropertyLabel")));
                    row.createCell(6).setCellValue(str(m.get("targetClassIri")));
                    row.createCell(7).setCellValue(str(m.get("targetClassLabel")));
                    row.createCell(8).setCellValue(str(m.get("targetTableName")));
                    row.createCell(9).setCellValue(tgtSingle);
                    row.createCell(10).setCellValue(srcSingle);
                    row.createCell(11).setCellValue(toDouble(m.get("confidence")));
                    row.createCell(12).setCellValue(str(m.get("reason")));
                    row.createCell(13).setCellValue(String.join(",", srcComps));
                    row.createCell(14).setCellValue(String.join(",", tgtComps));
                }
            } catch (Exception e) {
                log.warn("解析对象属性映射JSON失败: {}", e.getMessage());
            }
        }

        // 自动调整列宽（无字体环境会抛异常，仅列宽美观，降级跳过不阻断导出）
        autoSizeColumns(objSheet, objHeaders.length);

        // ===== Sheet3: 跨表关联键 =====
        Sheet joinSheet = workbook.createSheet("跨表关联键");
        String[] joinHeaders = {"类名", "主表", "扩展表", "扩展表键列", "主表键列"};
        Row joinHeaderRow = joinSheet.createRow(0);
        for (int i = 0; i < joinHeaders.length; i++) {
            Cell cell = joinHeaderRow.createCell(i);
            cell.setCellValue(joinHeaders[i]);
            cell.setCellStyle(headerStyle);
        }

        // 派生 className → 主表名（该类数据属性里出现的第一张表）/ 该类涉及的全部表，供「主表」列与缺失行补齐。
        // tableJoinKeys 本身不存主表名，主表由数据属性映射反查。
        Map<String, String> classMainTable = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> classTables = new LinkedHashMap<>();
        {
            String dpJson = task.getTableClassMapping();
            if (dpJson != null && !dpJson.isEmpty()) {
                try {
                    List<Map<String, Object>> dpList = objectMapper.readValue(
                            dpJson, new TypeReference<List<Map<String, Object>>>() {});
                    for (Map<String, Object> m : dpList) {
                        String cls = str(m.get("className"));
                        String tbl = str(m.get("tableName"));
                        if (cls.isEmpty() || tbl.isEmpty()) continue;
                        classMainTable.putIfAbsent(cls, tbl);
                        classTables.computeIfAbsent(cls, k -> new LinkedHashSet<>()).add(tbl);
                    }
                } catch (Exception e) {
                    log.warn("派生跨表关联键主表失败: {}", e.getMessage());
                }
            }
        }

        int joinRowIdx = 1;
        // 已写出的 (类, 扩展表)、各类显式主表与主表键列，供补齐空行时去重/沿用
        Set<String> writtenJoinPairs = new HashSet<>();
        Map<String, String> classExplicitMain = new LinkedHashMap<>();
        Map<String, String> classMainKeyColumn = new LinkedHashMap<>();
        String joinKeyJson = task.getTableJoinKeys();
        if (joinKeyJson != null && !joinKeyJson.isEmpty()) {
            try {
                List<Map<String, Object>> joinKeys = objectMapper.readValue(
                        joinKeyJson, new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> m : joinKeys) {
                    String cls = str(m.get("className"));
                    String extTbl = str(m.get("tableName"));
                    String mainKeyCol = str(m.get("mainKeyColumn"));
                    String storedMain = str(m.get("mainTable"));
                    Row row = joinSheet.createRow(joinRowIdx++);
                    row.createCell(0).setCellValue(cls);
                    // 主表列优先取用户显式指定值，未指定时回退到「数据属性里第一张表」的派生值
                    String mainTbl = storedMain.isEmpty() ? classMainTable.getOrDefault(cls, "") : storedMain;
                    row.createCell(1).setCellValue(mainTbl);
                    row.createCell(2).setCellValue(extTbl);
                    row.createCell(3).setCellValue(str(m.get("joinKeyColumn")));
                    row.createCell(4).setCellValue(mainKeyCol);
                    if (!cls.isEmpty() && !extTbl.isEmpty()) writtenJoinPairs.add(cls + "\u0000" + extTbl);
                    if (!cls.isEmpty() && !storedMain.isEmpty()) classExplicitMain.putIfAbsent(cls, storedMain);
                    if (!cls.isEmpty() && !mainKeyCol.isEmpty()) classMainKeyColumn.putIfAbsent(cls, mainKeyCol);
                }
            } catch (Exception e) {
                log.warn("解析跨表关联键JSON失败: {}", e.getMessage());
            }
        }
        // 跨多张表但任务里还没有关联键条目的扩展表，补一行空键列，保证导出的 Excel 可以填写并原样导入
        for (Map.Entry<String, LinkedHashSet<String>> e : classTables.entrySet()) {
            String cls = e.getKey();
            LinkedHashSet<String> tables = e.getValue();
            if (tables.size() < 2) continue;
            String explicitMain = classExplicitMain.get(cls);
            String mainTbl = (explicitMain != null && tables.contains(explicitMain))
                    ? explicitMain
                    : classMainTable.getOrDefault(cls, tables.iterator().next());
            for (String extTbl : tables) {
                if (extTbl.equals(mainTbl)) continue;
                if (writtenJoinPairs.contains(cls + "\u0000" + extTbl)) continue;
                Row row = joinSheet.createRow(joinRowIdx++);
                row.createCell(0).setCellValue(cls);
                row.createCell(1).setCellValue(mainTbl);
                row.createCell(2).setCellValue(extTbl);
                row.createCell(3).setCellValue("");
                row.createCell(4).setCellValue(classMainKeyColumn.getOrDefault(cls, ""));
            }
        }
        autoSizeColumns(joinSheet, joinHeaders.length);

        // 设置响应头并输出（先写入内存缓冲区获取 Content-Length，避免浏览器安全扫描超时）
        String filename = "mapping_" + task.getName() + "_" + System.currentTimeMillis() + ".xlsx";
        String encodedFilename = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        // 只用 RFC 5987 扩展参数（filename*=UTF-8''…），避免中文名在普通 filename="…" 里被
        // 误写成百分号编码后浏览器按字面量解析，导致文件名乱码或下载异常。
        response.setHeader("Content-Disposition",
                "attachment; filename*=UTF-8''" + encodedFilename);
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        workbook.write(baos);
        workbook.close();
        byte[] bytes = baos.toByteArray();
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
        response.getOutputStream().flush();
    }

    @Override
    @Transactional
    public Map<String, Object> importMapping(String taskId, MultipartFile file,
                                             boolean strictRuleBodyCheck) throws IOException {
        InstantiationTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new NotFoundException("流水线任务不存在: " + taskId));

        Workbook workbook = new XSSFWorkbook(com.ontomind.common.util.DocxSafeOpener.safeInputStream(file.getInputStream()));

        List<Map<String, Object>> dataMappings = new ArrayList<>();
        List<Map<String, Object>> objMappings = new ArrayList<>();

        // 读取"数据属性" Sheet
        Sheet dataSheet = workbook.getSheet("数据属性");
        if (dataSheet != null) {
            Row headerRow = dataSheet.getRow(0);
            int headerCount = headerRow != null ? headerRow.getLastCellNum() : 0;
            for (int i = 1; i <= dataSheet.getLastRowNum(); i++) {
                Row row = dataSheet.getRow(i);
                if (row == null) continue;
                // 检查是否为空行（第一个单元格为空则认为整行为空）
                Cell firstCell = row.getCell(0);
                if (firstCell == null || getCellString(firstCell).isEmpty()) continue;

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("className", getCellString(row.getCell(0)));
                m.put("classIri", getCellString(row.getCell(1)));
                m.put("propertyIri", getCellString(row.getCell(2)));
                m.put("propertyLabel", getCellString(row.getCell(3)));
                m.put("tableName", getCellString(row.getCell(4)));
                m.put("column", getCellString(row.getCell(5)));
                m.put("columnType", getCellString(row.getCell(6)));
                m.put("columnComment", getCellString(row.getCell(7)));
                m.put("dataType", getCellString(row.getCell(8)));
                m.put("transformRule", getCellString(row.getCell(9)));
                m.put("confidence", getCellNumeric(row.getCell(10)));
                m.put("reason", getCellString(row.getCell(11)));
                // 多值属性字段（v3.0 新增，向后兼容旧版 Excel）
                // 导出写入的是 "true"/"false" 文本，必须解析成布尔值。
                // 原样存字符串时，前端把非空的 "false" 当成真，单值属性会全部显示成多值。
                if (headerCount > 12) m.put("isMultiValued", parseBool(getCellString(row.getCell(12)), false));
                if (headerCount > 13) m.put("valueSeparator", getCellString(row.getCell(13)));
                if (headerCount > 14) m.put("customSeparator", getCellString(row.getCell(14)));
                if (headerCount > 15) m.put("collectionType", getCellString(row.getCell(15)));
                dataMappings.add(m);
            }
        }

        // 读取"对象属性" Sheet
        Sheet objSheet = workbook.getSheet("对象属性");
        if (objSheet != null) {
            Row objHeaderRow = objSheet.getRow(0);
            int objHeaderCount = objHeaderRow != null ? objHeaderRow.getLastCellNum() : 0;
            for (int i = 1; i <= objSheet.getLastRowNum(); i++) {
                Row row = objSheet.getRow(i);
                if (row == null) continue;
                Cell firstCell = row.getCell(0);
                if (firstCell == null || getCellString(firstCell).isEmpty()) continue;

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("className", getCellString(row.getCell(0)));
                m.put("classIri", getCellString(row.getCell(1)));
                m.put("sourceTableName", getCellString(row.getCell(2)));
                m.put("sourceMatchedColumn", getCellString(row.getCell(3)));
                m.put("objectPropertyIri", getCellString(row.getCell(4)));
                m.put("objectPropertyLabel", getCellString(row.getCell(5)));
                m.put("targetClassIri", getCellString(row.getCell(6)));
                m.put("targetClassLabel", getCellString(row.getCell(7)));
                m.put("targetTableName", getCellString(row.getCell(8)));
                m.put("targetMatchedColumn", getCellString(row.getCell(9)));
                m.put("matchedColumn", getCellString(row.getCell(10)));
                m.put("confidence", getCellNumeric(row.getCell(11)));
                m.put("reason", getCellString(row.getCell(12)));
                // 复合主键/外键多列（向后兼容旧版 Excel：无这两列时按单列处理）。
                // 复合键填了但单列未填时，用复合键首列回填单列（与前端「关联列」编辑口径一致），
                // 避免 RML 生成因 sourceMatchedColumn 为空而把整条对象属性跳过。
                List<String> srcComps = objHeaderCount > 13 ? splitColumns(getCellString(row.getCell(13))) : List.of();
                List<String> tgtComps = objHeaderCount > 14 ? splitColumns(getCellString(row.getCell(14))) : List.of();
                if (!srcComps.isEmpty()) {
                    m.put("sourceMatchedColumns", srcComps);
                    m.put("sourceMatchedColumn", srcComps.get(0));
                    m.put("matchedColumn", srcComps.get(0));
                } else {
                    m.put("sourceMatchedColumns", List.of());
                }
                if (!tgtComps.isEmpty()) {
                    m.put("targetMatchedColumns", tgtComps);
                    m.put("targetMatchedColumn", tgtComps.get(0));
                } else {
                    m.put("targetMatchedColumns", List.of());
                }
                objMappings.add(m);
            }
        }

        // 读取"跨表关联键" Sheet（兼容旧版 4 列与新版 5 列含「主表」）
        List<Map<String, Object>> joinKeys = new ArrayList<>();
        Sheet joinSheet = workbook.getSheet("跨表关联键");
        if (joinSheet != null) {
            // 新版表头：类名(0) 主表(1) 扩展表(2) 扩展表键列(3) 主表键列(4)
            // 旧版表头：类名(0) 扩展表(1) 扩展表键列(2) 主表键列(3)
            // 主表列新版可回读（用户改主表后导出→导入还原），用第 2 列表头是否含「主表」判断列偏移。
            boolean hasMainTableCol = false;
            Row hdr = joinSheet.getRow(0);
            if (hdr != null) {
                Cell h1 = hdr.getCell(1);
                hasMainTableCol = h1 != null && getCellString(h1).contains("主表");
            }
            int off = hasMainTableCol ? 1 : 0;
            for (int i = 1; i <= joinSheet.getLastRowNum(); i++) {
                Row row = joinSheet.getRow(i);
                if (row == null) continue;
                Cell firstCell = row.getCell(0);
                if (firstCell == null || getCellString(firstCell).isEmpty()) continue;

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("className", getCellString(row.getCell(0)));
                if (hasMainTableCol) {
                    // 新版 Excel 的「主表」列（第 2 列）回读，供用户改主表后导入还原
                    m.put("mainTable", getCellString(row.getCell(1)));
                }
                m.put("tableName", getCellString(row.getCell(1 + off)));
                m.put("joinKeyColumn", getCellString(row.getCell(2 + off)));
                m.put("mainKeyColumn", getCellString(row.getCell(3 + off)));
                joinKeys.add(m);
            }
        }

        workbook.close();

        // 保存到任务
        Map<String, Object> ruleBodyCoverage = null;
        int autoFilledCount = 0;
        int joinKeyAutoFilled = 0;
        try {
            // 本体属性知识（TTL 读一次，供数据/对象属性两个 filter 复用）
            OntologyProps props = loadOntologyProps(task.getOntologyId());
            // 数据源结构只拉一次：既用于补全 tableName/column，也用于类归属校验与规则覆盖校验
            Map<String, Object> dsInfo = null;
            if (!dataMappings.isEmpty()) {
                Set<String> selectedTables = getSelectedTables(task);
                String dpJson = objectMapper.writeValueAsString(dataMappings);
                try {
                    List<String> dsIds = resolveDatasourceIds(task);
                    if (!dsIds.isEmpty()) dsInfo = getDataSourceInfoMultipleFiltered(dsIds, selectedTables);
                } catch (Exception e) {
                    log.warn("[Step2] 读取数据源信息失败，类归属校验跳过列存在性检查: {}", e.getMessage());
                }
                String enriched = enrichDataPropMappingWithTableName(dpJson, dsInfo, selectedTables);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> enrichedList = objectMapper.readValue(enriched, List.class);
                boolean dpChanged = resolveMappingPropertyIris(enrichedList, task.getOntologyId()) > 0;
                MappingFilterReport filterReport = new MappingFilterReport();
                // 剔除本体 TTL 未声明的数据属性，与生成路径口径一致
                if (filterInventedDataProperties(enrichedList, props, filterReport) > 0) dpChanged = true;
                // 仅按 rdfs:domain 修正属性误挂到其它类（不再依据 SWRL 规则 head 剔除真实源列）
                if (alignDataPropertyClassOwnership(enrichedList, props, buildColumnsByTable(dsInfo), filterReport) > 0) dpChanged = true;
                // 剔除找不到目标表/列的映射，避免展示无法实例化的空类/坏映射
                if (dropMappingsWithoutTableOrColumn(enrichedList, dsInfo, filterReport) > 0) dpChanged = true;
                // 日期时间类属性以本体 rdfs:range 为准
                if (applyTemporalOntologyDataTypes(enrichedList, props.dataTypes) > 0) dpChanged = true;
                // 规则 body 依赖属性缺失/空列时自动补齐（按类主表解析真实列，补不出的仍由覆盖校验点名）
                autoFilledCount = autoFillMissingRuleBodyMappings(
                        getTtlContentWithFallback(task.getOntologyId()), enrichedList, dsInfo);
                if (autoFilledCount > 0) dpChanged = true;
                if (dpChanged) {
                    enriched = objectMapper.writeValueAsString(enrichedList);
                }
                task.setTableClassMapping(enriched);
                // 与已有汇总合并：保存/导入通常收到的是已过滤列表，保留生成阶段的清理记录
                task.setMappingFilterReport(mergeFilterReport(task.getMappingFilterReport(), filterReport));
                dataMappings = enrichedList; // 回写过滤后的列表，使返回的 dataPropertyCount 与落库一致
            }

            // 导入即校验：规则 body 依赖的 (类, 数据属性) 是否被本次导入覆盖。
            // 缺失的规则在实例图上必然 0 命中，不必等到 Step3 才暴露；严格模式下直接拒绝导入（事务回滚）。
            try {
                String ttl = getTtlContentWithFallback(task.getOntologyId());
                if (ttl != null && !ttl.isBlank()) {
                    ruleBodyCoverage = checkRuleBodyMappingCoverage(
                            ttl, dataMappings, buildColumnsByTable(dsInfo));
                    int missing = ((Number) ruleBodyCoverage.getOrDefault("missingCount", 0)).intValue();
                    if (missing > 0) {
                        String msg = "导入映射缺少 " + missing + " 个 SWRL 规则 body 依赖的 (类, 数据属性)，相关规则将 0 命中";
                        log.warn("[Step2 导入校验] {}", msg);
                        if (strictRuleBodyCheck) {
                            throw new BusinessException(msg + "；已按严格模式拒绝导入，请补齐映射后重试");
                        }
                    }
                }
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                log.warn("[Step2 导入校验] 规则 body 覆盖校验失败，跳过: {}", e.getMessage());
            }

            if (!objMappings.isEmpty()) {
                resolveObjectPropertyIris(objMappings, task.getOntologyId());
                // 剔除本体 TTL 未声明的对象属性，与生成路径口径一致
                filterInventedObjectProperties(objMappings, props);
                task.setPreviewInfo(objectMapper.writeValueAsString(objMappings));
            }

            // 导入的跨表关联键同样自动补齐：Excel 里键列为空、或旧文件没有关联键 Sheet 时，
            // 用对象属性关联列/主表主键/外键元数据推断，口径与 AI 生成路径一致。
            if (dsInfo != null && !dataMappings.isEmpty()) {
                try {
                    Map<String, Object> jkNormalized = new LinkedHashMap<>();
                    jkNormalized.put("dataPropertyMappings", dataMappings);
                    jkNormalized.put("objectPropertyMappings", objMappings);
                    // 导入文件里有条目则以它为基线；没有则沿用任务已保存的关联键
                    if (!joinKeys.isEmpty()) jkNormalized.put("tableJoinKeys", joinKeys);
                    joinKeyAutoFilled = autoFillMissingTableJoinKeys(jkNormalized, dsInfo, task.getTableJoinKeys());
                    Object mergedJoinKeys = jkNormalized.get("tableJoinKeys");
                    if (mergedJoinKeys instanceof List) {
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> mergedList = (List<Map<String, Object>>) mergedJoinKeys;
                        if (!mergedList.isEmpty()) joinKeys = mergedList;
                    }
                } catch (Exception e) {
                    log.warn("导入时自动补齐跨表关联键失败: {}", e.getMessage());
                }
            }

            if (!joinKeys.isEmpty()) {
                task.setTableJoinKeys(objectMapper.writeValueAsString(joinKeys));
            }

            boolean isBeforePreviewing = task.getStatus() == InstantiationTask.TaskStatus.DRAFT
                    || task.getStatus() == InstantiationTask.TaskStatus.MAPPING
                    || task.getStatus() == null;
            if (isBeforePreviewing) {
                task.setStatus(InstantiationTask.TaskStatus.PREVIEWING);
            }
            taskRepository.save(task);
        } catch (JsonProcessingException e) {
            throw new BusinessException("导入映射失败: " + e.getMessage());
        }

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("saved", true);
        result.put("dataPropertyCount", dataMappings.size());
        result.put("objectPropertyCount", objMappings.size());
        result.put("joinKeyCount", joinKeys.size());
        result.put("joinKeyAutoFilledCount", joinKeyAutoFilled);
        result.put("autoFilledCount", autoFilledCount);
        if (ruleBodyCoverage != null) result.put("ruleBodyCoverage", ruleBodyCoverage);
        return result;
    }

    /** 安全地将 Object 转为 String（null → ""） */
    private String str(Object val) {
        return val == null ? "" : val.toString();
    }

    /**
     * 自动调整列宽（仅影响美观）。
     * POI 的 {@link Sheet#autoSizeColumn(int)} 依赖 java.awt.font.TextLayout 做字体度量，
     * 在无字体环境（如 eclipse-temurin:21-jre-alpine 未装 fontconfig/ttf-dejavu）会抛
     * NPE 或 "No fonts found" 错误，导致整个导出 500。此处 catch Throwable 降级为不调整列宽。
     */
    private void autoSizeColumns(org.apache.poi.ss.usermodel.Sheet sheet, int columnCount) {
        for (int i = 0; i < columnCount; i++) {
            try {
                sheet.autoSizeColumn(i);
            } catch (Throwable t) {
                // 首个列失败即表明字体不可用，后续列必然同样失败，直接跳出避免反复抛异常。
                log.warn("自动调整 Excel 列宽失败（无字体环境，跳过）: {}", t.getClass().getSimpleName());
                break;
            }
        }
    }

    /**
     * 将映射值转成非空字符串列表。兼容单字符串（拆成单元素）与字符串列表。
     * 供复合 join 的多列匹配列（sourceMatchedColumns / targetMatchedColumns）解析使用。
     */
    private List<String> strList(Object val) {
        if (val == null) return List.of();
        if (val instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o).trim());
            }
            return out;
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? List.of() : List.of(s);
    }

    /** 把 Excel 单元格里逗号（含中英文逗号/分号/顿号）拼接的多列名拆成非空列表（供复合主键/外键/跨表关联键导入）。空/空白返回空列表。 */
    private List<String> splitColumns(String s) {
        if (s == null || s.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : s.split("[,，;；、]+")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** 把用户键入的列名列表按大小写不敏感匹配到表的真实列名；全部命中才返回解析结果，否则返回空列表。 */
    private List<String> resolveExactColumns(List<String> cols, List<String> tableCols) {
        if (cols == null || cols.isEmpty() || tableCols == null || tableCols.isEmpty()) return List.of();
        Map<String, String> lower = new LinkedHashMap<>();
        for (String c : tableCols) lower.putIfAbsent(c.toLowerCase(), c);
        List<String> out = new ArrayList<>();
        for (String c : cols) {
            if (c == null || c.isEmpty()) return List.of();
            String r = lower.get(c.toLowerCase());
            if (r == null) return List.of(); // 任一列不存在即整体放弃，避免部分列空值误编出错误代理键
            out.add(r);
        }
        return out;
    }

    /** 安全地将 Object 转为 double */
    private double toDouble(Object val) {
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s); } catch (NumberFormatException e) { return 0; }
        }
        return 0;
    }

    /** 读取单元格字符串值 */
    private String getCellString(Cell cell) {
        if (cell == null) return "";
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue().trim();
            case NUMERIC -> {
                double v = cell.getNumericCellValue();
                // 检查是否为整数
                if (v == Math.floor(v) && !Double.isInfinite(v)) {
                    yield String.valueOf((long) v);
                }
                yield String.valueOf(v);
            }
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            case FORMULA -> {
                try { yield cell.getStringCellValue().trim(); }
                catch (Exception e) { yield String.valueOf(cell.getNumericCellValue()); }
            }
            default -> "";
        };
    }

    /** 读取单元格数值 */
    private double getCellNumeric(Cell cell) {
        if (cell == null) return 0;
        return switch (cell.getCellType()) {
            case NUMERIC -> cell.getNumericCellValue();
            case STRING -> {
                try { yield Double.parseDouble(cell.getStringCellValue().trim()); }
                catch (NumberFormatException e) { yield 0; }
            }
            case FORMULA -> {
                try { yield cell.getNumericCellValue(); }
                catch (Exception e) { yield 0; }
            }
            default -> 0;
        };
    }

    /** 将JPA TaskStatus映射为流水线前端状态字符串 */
    private String mapPipelineStatus(InstantiationTask.TaskStatus status) {
        if (status == null) return "init";
        return switch (status) {
            case DRAFT -> "init";
            case MAPPING -> "mapping_generated";
            case PREVIEWING -> "mapping_confirmed";
            case LOADING -> "ttl_generated";
            case REASONING -> "reasoning";
            case COMPLETED -> "loaded";
            case FAILED -> "failed";
            case ROLLED_BACK -> "rolled_back";
            default -> status.name().toLowerCase();
        };
    }
}
