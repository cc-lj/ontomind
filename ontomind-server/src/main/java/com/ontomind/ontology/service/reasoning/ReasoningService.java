package com.ontomind.ontology.service.reasoning;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.util.TtlSyntaxFixer;
import com.ontomind.common.util.OntologyNamespaces;
import com.ontomind.common.util.ContainerMemory;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.model.ObjectType;
import com.ontomind.ontology.model.LinkType;
import com.ontomind.oxirs.BcQueryExecutor;
import com.ontomind.oxirs.IncrementalUpdateService;
import com.ontomind.oxirs.OxiRSClient;
import com.ontomind.oxirs.RuleProfile;
import com.ontomind.oxirs.SparqlQueryInterceptor;
import com.ontomind.oxirs.SwrlRuleClassifier;
import com.ontomind.systemconfig.service.SystemConfigService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Builder;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.reasoner.Reasoner;
import org.apache.jena.reasoner.ReasonerRegistry;
import org.apache.jena.reasoner.rulesys.BuiltinRegistry;
import org.apache.jena.reasoner.rulesys.GenericRuleReasoner;
import org.apache.jena.reasoner.rulesys.Rule;
import org.apache.jena.reasoner.rulesys.RuleContext;
import org.apache.jena.reasoner.rulesys.builtins.BaseBuiltin;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.tdb2.TDB2;
import org.apache.jena.tdb2.TDB2Factory;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.system.StreamRDFBase;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.core.DatasetGraphFactory;
import org.apache.jena.update.UpdateAction;
import org.apache.jena.update.UpdateFactory;
import org.apache.jena.update.UpdateRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.model.*;
import org.semanticweb.owlapi.reasoner.*;
import org.semanticweb.owlapi.util.ShortFormProvider;
import org.semanticweb.owlapi.util.SimpleShortFormProvider;

import openllet.core.exceptions.InconsistentOntologyException;
import openllet.owlapi.PelletReasonerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 混合推理服务
 * - Pellet (Openllet): OWL 2 DL 完整一致性检查 + 推理物化 + 数据类型诊断
 * - Jena TDB2: TTL 持久化存储 + SPARQL 查询
 */
@Slf4j
@Service
public class ReasoningService {

    /** Jena GenericRuleReasoner 前向推理超时（秒），防止 OxiRS 不可用时兜底路径永久卡死 */
    @Value("${oxirs.fc.jena-timeout-seconds:300}")
    private long jenaFcTimeoutSec;

    /**
     * Jena 兜底前向链的块大小上限（三元组数）。Jena 朴素 FC 在十万级就需要数分钟
     * （实测 140K 三元组 >300s），百万级必然超时；超限时直接跳过并给出明确告警，
     * 不再白等 {@link #jenaFcTimeoutSec} 后仍得 0 条推断。0 = 不限制。
     */
    @Value("${oxirs.fc.jena-fallback-max-triples:500000}")
    private long jenaFallbackMaxTriples;

    /**
     * OxiRS 前向链单次 gRPC 请求超时（秒）。大数据块（数百万三元组）可能 >10 分钟才返回；
     * 与推理锁等待超时对齐：锁等待至少 = 本值 + 120s 裕量，避免锁超时先于 gRPC deadline 打断在途推理。
     * 可运行时通过系统配置 {@code oxirs.fc.forward-chain-deadline-seconds} 调整。
     */
    @Value("${oxirs.fc.forward-chain-deadline-seconds:900}")
    private long fcForwardChainDeadlineSec;

    /**
     * OxiRS 前向链 deadline 超时后的「按 subject 拆半重试」深度。
     * 只拆一次（2 个子块）：每次重试最坏再等一个 deadline，深度过大只会把单块耗时放大数倍；
     * 拆半后仍超时通常说明 OxiRS 端本身异常，交由 Jena 兜底更可控。
     */
    private static final int MAX_FC_SPLIT_RETRY_DEPTH = 1;
    private final ThreadLocal<Integer> fcSplitRetryDepth = ThreadLocal.withInitial(() -> 0);

    /**
     * Pellet 推理物化锁获取超时（秒）。
     * 防止上一次被浏览器中断（ClientAbortException）的推理线程永久占用锁，
     * 导致后续同一本体的推理请求在 lock.lock() 上无声卡死。
     * 超时后抛异常并给出明确提示，前端不再干等。
     */
    @Value("${oxirs.pellet.lock-timeout-seconds:300}")
    private long pelletLockTimeoutSec;

    /**
     * Pellet 读取 TDB2 模型（begin(READ)）超时（秒）。
     * TDB2 是 MRSW 单写者模型：有其他线程持有写事务时，begin(READ) 会无限阻塞（无超时），
     * 表现为推理进度永久卡在 5%「读取TDB2模型」。独立线程读取 + Future.get(timeout)，
     * 超时即抛异常让任务失败，而不是永久挂起。
     */
    @Value("${oxirs.pellet.tdb2-read-timeout-seconds:120}")
    private long tdb2ReadTimeoutSec;

    /** 统计命名图三元组数的 READ 事务超时（秒）。列表展示属旁路查询，用短超时快速失败、不拖慢租户/实例列表加载。 */
    private static final long GRAPH_COUNT_TIMEOUT_SECONDS = 10L;

    /**
     * Pellet OWL-DL 推理（precomputeInferences + isConsistent）超时（秒）。
     * Openllet/Pellet 的 tableau 分类对复杂 TBox（大量 cardinality/propertyChain/disjoint 公理）会指数爆炸
     * 且不响应 interrupt()；无超时会让物化永久卡死。超时后跳过 OWL-DL、仅执行 SWRL（不丢 SWRL 规则推理）。
     */
    @Value("${oxirs.pellet.reason-timeout-seconds:120}")
    private long pelletReasonTimeoutSec;

    /**
     * OWL-DL 推理引擎选择：{@code jena}（默认，Jena 规则式 OWL-Micro，覆盖 RDFS + transitive/inverse/functional 等，
     * polynomial 不卡死，非完整 DL）| {@code pellet}（完整 OWL 2 DL，tableau，复杂 TBox 可能卡死，仅作回退）。
     * 数据本体 + SWRL 场景用不到完整 DL，默认走 Jena 规则式避免 tableau 卡死。
     */
    @Value("${oxirs.pellet.owl-dl-engine:jena}")
    private String owlDlEngine;

    /**
     * Pellet/SWRL 推理物化的模型规模上限（三元组数），系统配置 {@code reasoning.max-materialize-triples} 可后台调整。
     * 内存估算：Jena 内存 Model 单份约 0.5~1KB/三元组，流水线另有快照 + gRPC 转换等 2~4 份副本，
     * 即全量进内存 300 万三元组峰值约 4.5~15GB 堆；增量投影路径（下游 40 万/批推理）内存显著更低。
     * 调大须保证 JVM 堆足够，否则物化 OOM。
     * 超过此阈值时：有 TBox 则跳过 OWL-DL、只做 SWRL 增量投影；SWRL 自身也据此阈值分叉全量/增量。
     * 参见 {@link #resolveMaxMatTriples()}。
     */

    /**
     * Jena 兜底推理专用 ExecutorService。
     * <p>用缓存池而非单线程池：Jena 的 {@code GenericRuleReasoner.prepare()} 前向链不响应
     * {@code interrupt()}，一旦某条自引用/自连接规则组合爆炸超时，该工作线程会变成「孤儿」
     * 继续烧 CPU 且无法回收。单线程池下这条孤儿线程会永久堵死后续所有 FC 任务
     * （Phase 1/2/BC 兜底全部排队超时）。缓存池 + daemon 让孤儿线程自愈：
     * 后续任务另起新线程正常执行，不拖垮整体物化。</p>
     */
    private final ExecutorService jenaFcExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "jena-fc-fallback");
        t.setDaemon(true);
        return t;
    });

    /**
     * 启动时后台推理 ExecutorService，单线程串行处理各本体的物化任务。
     * 使用无界队列 + CallerRunsPolicy 拒绝策略，确保任务不丢失且不会因背压阻塞启动。
     * 推理失败/超时不会影响服务可用性 — 服务先起来，推理在后台慢慢完成。
     */
    private final ExecutorService startupReasoningExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "startup-reasoning");
        t.setDaemon(true);
        return t;
    });

    /**
     * TDB2 模型读取专用线程池（readBaseModelTurtleWithTimeout 用）。
     * TDB2 事务是线程绑定的，读取放在独立线程里执行，主线程用 Future.get(timeout) 等待。
     * 用缓存池而非固定池：超时后该工作线程会变成「孤儿」（仍阻塞在 begin(READ) 上），
     * 固定池可能被孤儿线程占满导致后续读取排队超时；缓存池 + daemon 让孤儿线程自愈，不拖垮正常读取。
     */
    private final ExecutorService tdb2ReadExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tdb2-read");
        t.setDaemon(true);
        return t;
    });

    /**
     * Pellet OWL-DL 推理超时专用线程池（precomputeWithTimeout 用）。
     * Openllet/Pellet 的 tableau 分类不响应 interrupt()，超时后工作线程变「孤儿」继续烧 CPU。
     * 缓存池 + daemon 让孤儿线程自愈：后续本体推理另起新线程，不拖垮整体物化。
     */
    private final ExecutorService pelletReasonExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pellet-reason");
        t.setDaemon(true);
        return t;
    });

    /**
     * SPARQL 硬超时看门狗线程池。
     * Jena 的 .timeout() 只设置 cancelSignal（仅顶层每次产出 Binding 时才检查一次），
     * 对 GROUP BY / DISTINCT / UNION / 属性路径等「单次 moveToNextBinding 内整段急算」的
     * 算子无效——它们在算完前根本不检查 cancelSignal，慢查询会无限期占用 READ 事务，
     * 让同租户的写/删除在 MRSW 写锁上永远等不到锁。
     * 看门狗到点直接 qexec.abort()：内部 queryIterator.cancel() 把共享 requestingCancel
     * 标志沿迭代器链传播，急算循环里的 input.hasNext() 随即抛 QueryCancelledException，
     * 从根上保证 READ 事务在硬期限内结束、释放读锁。任务体极轻（只是设标志），小池足够。
     */
    private final ScheduledExecutorService sparqlWatchdog = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "sparql-watchdog");
        t.setDaemon(true);
        return t;
    });

    /**
     * Pellet 推理物化后台执行器（materializePelletInferencesAsync / clearAndRematerializeAsync 用）。
     * 首次查询 / 落库不再在请求线程同步跑 Pellet（几十秒~上百秒），而是 fire-and-forget 到该池后台物化，
     * 查询立即返回无推理结果，物化完成后自动补全。缓存池 + daemon：物化耗时不确定、孤儿线程自愈；
     * 不借 startupReasoningExecutor 的单线程，避免与启动恢复串行排队互相阻塞。
     */
    private final ExecutorService pelletMaterializeExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "pellet-materialize");
        t.setDaemon(true);
        return t;
    });

    /**
     * 命名图后台删除执行器（「换图不删图」的慢删除侧，{@link #deleteAllGraphsByUriPrefixAsync} 用）。
     * 大图逐条分批删除可能耗时十几分钟，放后台线程慢慢删，前端「清空/删除」立即返回。
     * 缓存池 + daemon：删旧图耗时不确定，超时/中断产生的孤儿线程自愈，不拖垮后续删除。
     */
    private final ExecutorService graphDeleteExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "graph-delete");
        t.setDaemon(true);
        return t;
    });

    /**
     * SWRL 增量撤回/重推的防抖调度器（knowledge_update 等写路径删除三元组后触发）。
     * 删除事实会让依赖它的旧 SWRL 推断失效，但精确撤回只能靠 per-rule 溯源回放 + 重推；
     * 高频连删时用 debounce 合并成一次 materializeSwrlOnly，避免每次编辑都同步全量重推。
     * 单线程 + daemon：重推是重活，串行执行防并发物化同一图。
     */
    private final ScheduledExecutorService swrlRederiveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "swrl-rederive");
        t.setDaemon(true);
        return t;
    });

    /** 待重推 SWRL 的图（租户|graphUri → 已调度的 Future），防抖合并，进程内有效（单节点部署）。 */
    private final Map<String, ScheduledFuture<?>> swrlRederivePending = new ConcurrentHashMap<>();

    /**
     * 正在后台删除的命名图 URI 集合。删除/清空把旧图挪到后台异步删后，标记其 URI 为「清理中」，
     * 供实例创建/编辑时拦截同名 URI 立即复用——否则旧图物理删除未完成前重建同名实例，
     * 新实例写入的三元组会被仍在跑的后台删除擦掉。进程内有效（单节点部署，重启即失忆，
     * 重启同时也会中断在跑的后台删除线程，孤儿图留给 compact 回收，不造成脏数据）。
     */
    private final Set<String> pendingGraphDeletions = ConcurrentHashMap.newKeySet();

    /** 该租户当前执行中的批量/流式装载数（覆盖预处理、tdbloader、收尾统计全流程）。
     *  供孤儿图清理避开「正在装载、尚未切指针」的目标图，避免把新数据误当孤儿删掉。 */
    private final ConcurrentHashMap<String, Integer> bulkLoadActiveTenants = new ConcurrentHashMap<>();

    /**
     * 后台删旧图是否在批量/流式装载期间暂停（系统配置 {@code tdb2.delete.pause-during-load}，默认 false）。
     * <p>false：利用「NT 生成」这段本进程不碰 TDB2 写的窗口并行删除——会抢一点磁盘 IOPS、让本次装载略慢，
     * 但能减少下一轮 tdbloader 的整库索引量（旧图未删会被再次索引），对反复覆盖测试的整体吞吐更有利。</p>
     * <p>true：装载期间（含 NT 生成与 tdbloader）完全不删，删图只在装载结束后的窗口与每日孤儿清理里推进；
     * 单次装载的 IO 干扰最小，但积压清理更慢，下一轮索引量可能更大。</p>
     */
    private boolean pauseDeleteDuringLoad() {
        return systemConfigService != null && systemConfigService.getBoolean(
                SystemConfigService.KEY_TDB2_DELETE_PAUSE_DURING_LOAD,
                SystemConfigService.DEFAULT_TDB2_DELETE_PAUSE_DURING_LOAD);
    }

    @Value("${jena.tdb2.storage-path:./storage/tdb2}")
    private String tdb2StoragePath;

    /** tdb2.tdbloader 子进程用的 java 可执行文件（空 = 用当前 JVM 的 java.home） */
    @Value("${jena.tdb2.bullload.java-home:}")
    private String bulkLoadJavaHome;

    /** tdb2.tdbloader 子进程 classpath（Docker 下指向解包后的 BOOT-INF/lib 与 classes，与 tdbcompact 一致） */
    @Value("${jena.tdb2.bullload.classpath:/app/exploded/BOOT-INF/lib/*:/app/exploded/BOOT-INF/classes}")
    private String bulkLoadClasspath;

    /** tdb2.tdbloader 子进程额外 JVM 参数（ParallelGC 吞吐优先；堆大小由 heap-gb 决定，见 bulkLoadHeapGb()，此处不再写死 -Xmx） */
    @Value("${jena.tdb2.bullload.jvm-args:-Xms512m -XX:+UseParallelGC}")
    private String bulkLoadJvmArgs;

    /** tdb2.tdbloader 子进程 TDB2 块读缓存大小（块数，8KB/块）。Jena 默认 5000 块≈40MB，大库建散列索引（GPOS/GOSP）
     *  时随机落盘、吞吐从 300K/s 崩到 ~10K/s；调到 ~15 万块(≈1.2GB)可显著缓解。0 = 用 Jena 默认。经 tdb2:settings 文件下发。 */
    @Value("${jena.tdb2.bullload.block-read-cache-size:150000}")
    private int bulkLoadBlockReadCacheSize;

    /** tdb2.tdbloader 子进程 TDB2 块写缓存大小（块数，8KB/块）。Jena 默认 1000 块≈8MB，同上调大缓解建索引退化。0 = 用 Jena 默认。 */
    @Value("${jena.tdb2.bullload.block-write-cache-size:75000}")
    private int bulkLoadBlockWriteCacheSize;

    @Autowired(required = false)
    private OxiRSClient oxirsClient;

    private final SwrlRuleClassifier swrlClassifier = new SwrlRuleClassifier();

    /** BC 规则谓词索引: ontologyId → (predicate URI → BC rule profiles) */
    private final Map<String, Map<String, List<RuleProfile>>> bcPredicateIndex = new ConcurrentHashMap<>();

    /** SPARQL 拦截器缓存: ontologyId → interceptor */
    private final Map<String, SparqlQueryInterceptor> interceptorCache = new ConcurrentHashMap<>();

    /** OxiRS 已注册规则 ID 缓存: ontologyId → rule IDs（用于 removeRules 清理旧规则） */
    private final Map<String, java.util.List<String>> registeredRuleIds = new ConcurrentHashMap<>();

    @Value("${oxirs.bc.enabled:false}")
    private boolean bcEnabled;

    @Value("${oxirs.bc.timeout-ms:500}")
    private int bcTimeoutMs;

    @Value("${oxirs.bc.max-depth:10}")
    private int bcMaxDepth;

    @Value("${oxirs.batch.max-triples-per-batch:3000000}")
    private int maxTriplesPerBatch;

    /**
     * OxiRS gRPC 单请求字节预算，默认 1GB（与服务端 frame 对齐）。
     * 单图串行推理时 231 万条可在 deadline 内完成；历史超时主因是并发推理抢锁/提前打断，
     * 不是批次过大。运行时仍可用系统配置调小（oxirs.batch.*）作为兜底；
     * 真超时时也会自动按 subject 拆半重试一次（MAX_FC_SPLIT_RETRY_DEPTH）。
     */
    @Value("${oxirs.batch.max-block-bytes:1073741824}")
    private long maxBlockBytes;

    /**
     * 数据 join 键（如 areaCode/meterAssetNo）分组的 (谓词,字面量值) → 首个主体 map 硬上限。
     * 低基数键（台区码/表计号）远小于此值；逐笔时间戳等高基数键即使全部合并也几乎不产生跨主体合并，
     * 达到上限后停止继续合并并告警，避免把堆撑爆。停止后仅退化为原对象属性分块，不影响正确性下限。
     */
    private static final int MAX_JOIN_VALUE_KEYS = 1_000_000;

    /**
     * 全局引用上下文（孤立主体，会被复制进每个块）的字节阈值：超过则不再逐块复制，
     * 改为独立分组/按预算切分。缺省 8MB；全量/流式路径都会用 min(本值, 单块预算) 兜底。
     * <p>背景：类约束 join 之后，未参与任何 join 的主体可能变多；若仍逐块复制，会放大每个请求、
     * 触发更频繁的切块。这里用阈值控制复制成本，必要时可通过 env REASONING_SWRL_GLOBAL_CONTEXT_MAX_BYTES 调大。</p>
     */
    @Value("${reasoning.swrl.global-context-max-bytes:8388608}")
    private long globalContextMaxBytes;

    /**
     * 维表上下文类判定阈值：规则 body 引用、且非 head 目标类、实例数不超过此值的类，
     * 其无日期实例始终随每个日块复制（台区/分支/用户这类小维表），避免日期分区把
     * class atom 所需的维表甩进独立分组，导致生成/关联规则在日块里 0 bindings。
     * 0 = 关闭该优化（全部按原 no-date 阈值处理）。
     */
    @Value("${reasoning.swrl.dimension-class-max-instances:2000}")
    private int dimensionClassMaxInstances;

    /** 维表上下文复制预算（字节，默认 32MB）；超过则退化为独立分组并告警。 */
    @Value("${reasoning.swrl.dimension-context-max-bytes:33554432}")
    private long dimensionContextMaxBytes;

    /** 主体是否属于任一给定类（带缓存）；用于识别「聚合规则目标类」主体，避免跨天/逐块复制。 */
    private boolean isAggregateSubject(java.util.Map<String, Boolean> cache, String subject,
                                       java.util.Set<String> aggregateClasses, Model model) {
        if (aggregateClasses == null || aggregateClasses.isEmpty() || model == null) return false;
        return cache.computeIfAbsent(subject, k -> {
            Resource r = ResourceFactory.createResource(k);
            for (String c : aggregateClasses) {
                if (model.contains(r, RDF.type, ResourceFactory.createResource(c))) return true;
            }
            return false;
        });
    }

    private long globalContextCap(long blockByteBudget) {
        long configured = resolveGlobalContextMaxBytes();
        return Math.min(configured, blockByteBudget);
    }

    /**
     * 日期键谓词匹配（本地名包含任一 pattern，大小写不敏感）。用于超预算分量按日期分区：
     * 同一分量的主体按天排序，块只在日期边界 flush，并把前一天数据重叠进下一块，
     * 保证「日期 + dateAdd(...,1,"days")」这类跨天规则仍能看到 D 与 D+1。
     * <p>默认 date,time；可通过 env REASONING_SWRL_DATE_KEY_PATTERNS 覆盖（逗号分隔）。</p>
     */
    @Value("${reasoning.swrl.date-key-patterns:date,time}")
    private String dateKeyPatternsRaw;

    /** 日期分区时，块边界重叠保留的天数（支持 D 与 D+N 的规则）；默认 1。 */
    @Value("${reasoning.swrl.date-block-overlap-days:1}")
    private int dateBlockOverlapDays;

    /**
     * 同一主体带多个日期时，最多复制进多少个日期分组；超过则只保留最早一天并告警，
     * 防止跨年维表被复制成海量块。默认 31。
     */
    @Value("${reasoning.swrl.max-days-per-subject:31}")
    private int maxDaysPerSubject;

    /**
     * 日期分区时，无日期主体（参考实体）作为「本地上下文」复制进每个日块的字节上限；
     * 默认 4MB，且不超过单块预算的 1/4。超限则作为独立分组单独推理并告警。
     */
    @Value("${reasoning.swrl.no-date-context-max-bytes:4194304}")
    private long noDateContextMaxBytes;

    /**
     * 额外显式指定的日期键属性（逗号分隔；可写完整 URI 或本地名），用于补充命名启发式。
     * 例如某些列叫 {@code statDay} / {@code rq}，本地名不含 date/time 时从这里补齐。
     */
    @Value("${reasoning.swrl.date-key-properties:}")
    private String dateKeyPropertiesRaw;

    private java.util.Set<String> explicitDateProps() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        String raw = resolveDateKeyPropertiesRaw();
        if (raw != null) {
            for (String p : raw.split(",")) {
                String t = p.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    private static boolean matchesExplicitDateProp(String uri, java.util.Set<String> explicit) {
        if (uri == null || explicit == null || explicit.isEmpty()) return false;
        if (explicit.contains(uri)) return true;
        String local = localNameOf(uri);
        if (local == null) return false;
        for (String v : explicit) {
            if (v.equalsIgnoreCase(local)) return true;
        }
        return false;
    }

    private int dateBlockOverlapDaysOrDefault() {
        return resolveDateBlockOverlapDays();
    }

    /** 自动探测窗口的上限，防止 dateAdd(?,365,"days") 之类把重叠撑爆；默认 31 天。 */
    @Value("${reasoning.swrl.max-overlap-days:31}")
    private int maxOverlapDays;

    private int maxOverlapDaysOrDefault() {
        return resolveMaxOverlapDays();
    }

    /**
     * 日期分区时，聚合规则目标类主体默认不参与跨天/逐块复制（避免聚合重复）。
     * 若业务确认这些主体不产生聚合副作用，可设为 false 让它们照常复制（并在跨块时按部分聚合求和）。
     */
    @Value("${reasoning.swrl.exclude-aggregate-subjects-from-date-replication:true}")
    private boolean excludeAggregateSubjectsFromReplication;

    // ---- 运行时可配置参数读取：优先 tm_system_config，缺失/非法回退 @Value 字段 ----
    private int resolveMaxTriplesPerBatch() {
        int fallback = maxTriplesPerBatch > 0 ? maxTriplesPerBatch : 3_000_000;
        return systemConfigService != null
                ? systemConfigService.getInt(SystemConfigService.KEY_OXIRS_BATCH_MAX_TRIPLES, fallback)
                : fallback;
    }

    private long resolveMaxBlockBytes() {
        long fallback = maxBlockBytes > 0 ? maxBlockBytes : 1_073_741_824L;
        if (systemConfigService == null) return fallback;
        return systemConfigService.getInt(SystemConfigService.KEY_OXIRS_BATCH_MAX_BLOCK_BYTES,
                (int) Math.min(Integer.MAX_VALUE, fallback));
    }

    /** OxiRS 前向链单次 gRPC 请求超时（秒）：系统配置优先，缺省用 yml/env。 */
    private long resolveFcForwardChainDeadlineSec() {
        long fallback = fcForwardChainDeadlineSec > 0 ? fcForwardChainDeadlineSec : 900;
        if (systemConfigService == null) return fallback;
        return systemConfigService.getInt(SystemConfigService.KEY_OXIRS_FC_DEADLINE, (int) fallback);
    }

    /**
     * 推理锁等待超时：必须 ≥ 前向链 gRPC deadline + 120s 裕量。
     * 否则锁等待先超时 → interrupt 持锁线程 → 正在跑的 OxiRS 请求被 CANCELLED，本轮推断丢失。
     */
    private long effectivePelletLockTimeoutSec() {
        return Math.max(pelletLockTimeoutSec, resolveFcForwardChainDeadlineSec() + 120);
    }

    /**
     * OxiRS 错误是否属于「拆小块后可重试」：deadline 超时 / 请求过大。
     * 被 interrupt 取消（CANCELLED: Thread interrupted）不重试，避免把锁竞争误当成数据量问题。
     */
    private static boolean isOxiRsRetryableError(String err) {
        if (err == null || err.isEmpty()) {
            return false;
        }
        String e = err.toLowerCase();
        return e.contains("deadline_exceeded") || e.contains("deadline exceeded")
                || e.contains("request too large") || e.contains("out_of_range");
    }

    private String resolveDateKeyPatternsRaw() {
        return systemConfigService != null
                ? systemConfigService.getString(SystemConfigService.KEY_REASONING_SWRL_DATE_KEY_PATTERNS,
                        dateKeyPatternsRaw == null ? "date,time" : dateKeyPatternsRaw)
                : dateKeyPatternsRaw;
    }

    private String resolveDateKeyPropertiesRaw() {
        return systemConfigService != null
                ? systemConfigService.getString(SystemConfigService.KEY_REASONING_SWRL_DATE_KEY_PROPERTIES,
                        dateKeyPropertiesRaw)
                : dateKeyPropertiesRaw;
    }

    private int resolveDateBlockOverlapDays() {
        int fallback = Math.max(0, dateBlockOverlapDays);
        return systemConfigService != null
                ? systemConfigService.getInt(SystemConfigService.KEY_REASONING_SWRL_DATE_BLOCK_OVERLAP_DAYS, fallback)
                : fallback;
    }

    private int resolveMaxOverlapDays() {
        int fallback = maxOverlapDays > 0 ? maxOverlapDays : 31;
        return systemConfigService != null
                ? systemConfigService.getInt(SystemConfigService.KEY_REASONING_SWRL_MAX_OVERLAP_DAYS, fallback)
                : fallback;
    }

    private int resolveMaxDaysPerSubject() {
        int fallback = maxDaysPerSubject > 0 ? maxDaysPerSubject : 31;
        return systemConfigService != null
                ? systemConfigService.getInt(SystemConfigService.KEY_REASONING_SWRL_MAX_DAYS_PER_SUBJECT, fallback)
                : fallback;
    }

    private long resolveNoDateContextMaxBytes() {
        long fallback = noDateContextMaxBytes > 0 ? noDateContextMaxBytes : 4L * 1024 * 1024;
        if (systemConfigService == null) return fallback;
        return systemConfigService.getInt(SystemConfigService.KEY_REASONING_SWRL_NO_DATE_CONTEXT_MAX_BYTES,
                (int) Math.min(Integer.MAX_VALUE, fallback));
    }

    private long resolveGlobalContextMaxBytes() {
        long fallback = globalContextMaxBytes > 0 ? globalContextMaxBytes : 8L * 1024 * 1024;
        if (systemConfigService == null) return fallback;
        return systemConfigService.getInt(SystemConfigService.KEY_REASONING_SWRL_GLOBAL_CONTEXT_MAX_BYTES,
                (int) Math.min(Integer.MAX_VALUE, fallback));
    }

    private int resolveDimensionClassMaxInstances() {
        int fallback = dimensionClassMaxInstances > 0
                ? dimensionClassMaxInstances
                : SystemConfigService.DEFAULT_REASONING_SWRL_DIMENSION_CLASS_MAX_INSTANCES;
        if (systemConfigService == null) return fallback;
        int v = systemConfigService.getInt(
                SystemConfigService.KEY_REASONING_SWRL_DIMENSION_CLASS_MAX_INSTANCES, fallback);
        return Math.max(0, Math.min(100_000, v));
    }

    private long resolveDimensionContextMaxBytes() {
        long fallback = dimensionContextMaxBytes > 0
                ? dimensionContextMaxBytes
                : SystemConfigService.DEFAULT_REASONING_SWRL_DIMENSION_CONTEXT_MAX_BYTES;
        if (systemConfigService == null) return fallback;
        long v = systemConfigService.getInt(
                SystemConfigService.KEY_REASONING_SWRL_DIMENSION_CONTEXT_MAX_BYTES,
                (int) Math.min(Integer.MAX_VALUE, fallback));
        return Math.max(0L, Math.min(1_073_741_824L, v));
    }

    private boolean resolveExcludeAggregateSubjects() {
        return systemConfigService != null
                ? systemConfigService.getBoolean(
                        SystemConfigService.KEY_REASONING_SWRL_EXCLUDE_AGGREGATE_SUBJECTS,
                        excludeAggregateSubjectsFromReplication)
                : excludeAggregateSubjectsFromReplication;
    }


    /** 日期分区策略：重叠天数（含规则自动探测） + 聚合规则目标类（这些类的主体不做跨天/逐块复制）。 */
    private static final class DatePartitionPolicy {
        int overlapDays = 1;
        java.util.Set<String> aggregateTargetClasses = java.util.Collections.emptySet();
    }

    /**
     * 从规则体里的 {@code dateAdd(?d, n, "unit", ?next)} 常量偏移探测跨天窗口（天），
     * 与配置的重叠天数取较大者（上限 {@code max-overlap-days}）。这样 D/D+7 之类规则不用手工调参。
     */
    private int detectDateWindowDays(String ruleText) {
        if (ruleText == null || ruleText.isBlank()) return 0;
        double maxDays = 0;
        // ① dateAdd(?d, 常量, "unit", ?r)：兼容 1 / "1" / "1"^^xsd:long。
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "dateAdd\\s*\\(\\s*[^,]+,\\s*[\"']?(-?\\d+)[\"']?(?:\\^\\^[^,\\s]+)?\\s*,\\s*[\"']([^\"']+)[\"']")
                .matcher(ruleText);
        while (m.find()) {
            long n;
            try {
                n = Math.abs(Long.parseLong(m.group(1)));
            } catch (NumberFormatException e) {
                continue;
            }
            double days = unitToDays(m.group(2), n);
            if (days > 0) maxDays = Math.max(maxDays, days);
        }
        // ② dateAdd(?d, ?n, "unit", ?r) + lessThan(?n, 7) 之类的变量偏移边界。
        java.util.regex.Matcher varAdd = java.util.regex.Pattern.compile(
                "dateAdd\\s*\\(\\s*[^,]+,\\s*\\?(\\w+)\\s*,\\s*[\"']([^\"']+)[\"']")
                .matcher(ruleText);
        while (varAdd.find()) {
            double bound = maxConstantBound(ruleText, varAdd.group(1));
            double unitDays = unitToDays(varAdd.group(2), 1);
            if (bound > 0 && unitDays > 0) maxDays = Math.max(maxDays, bound * unitDays);
        }
        // ③ dateDiff(?a, ?b, ?sec) + greaterThan(?sec, 604800)：比较常量是秒。
        java.util.regex.Matcher diff = java.util.regex.Pattern.compile(
                "dateDiff\\s*\\(\\s*[^,]+,\\s*[^,]+,\\s*\\?(\\w+)\\s*\\)")
                .matcher(ruleText);
        while (diff.find()) {
            double boundSec = maxConstantBound(ruleText, diff.group(1));
            if (boundSec > 0) maxDays = Math.max(maxDays, boundSec / 86400.0);
        }
        return (int) Math.ceil(maxDays);
    }

    private static double unitToDays(String unit, long n) {
        if (unit == null) return 0;
        switch (unit.toLowerCase()) {
            case "second": case "seconds": return n / 86400.0;
            case "minute": case "minutes": return n / 1440.0;
            case "hour": case "hours": return n / 24.0;
            case "day": case "days": return n;
            case "week": case "weeks": return n * 7.0;
            case "month": case "months": return n * 30.0;
            case "year": case "years": return n * 365.0;
            default: return 0;
        }
    }

    /** 变量在比较 builtin 中出现的最大常量（支持 var,const 与 const,var 两种顺序）。 */
    private static double maxConstantBound(String ruleText, String var) {
        String v = java.util.regex.Pattern.quote(var);
        String cmp = "(?:greaterThan|ge|greaterThanOrEqual|lessThan|le|lessThanOrEqual|equal|ontomindEqual)";
        double max = 0;
        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile(
                cmp + "\\s*\\(\\s*\\?" + v + "\\s*,\\s*[\"']?(-?\\d+(?:\\.\\d+)?)[\"']?")
                .matcher(ruleText);
        while (m1.find()) max = Math.max(max, Math.abs(Double.parseDouble(m1.group(1))));
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile(
                cmp + "\\s*\\(\\s*[\"']?(-?\\d+(?:\\.\\d+)?)[\"']?\\s*,\\s*\\?" + v + "\\s*\\)")
                .matcher(ruleText);
        while (m2.find()) max = Math.max(max, Math.abs(Double.parseDouble(m2.group(1))));
        return max;
    }

    /**
     * 构建日期分区策略：重叠天数自动探测 + 聚合规则目标类集合。
     * 聚合规则的目标类主体若被跨天/逐块复制，跨块聚合求和会重复，因此这些主体只保留主日期/不进本地上下文。
     */
    private DatePartitionPolicy buildDatePartitionPolicy(java.util.List<RuleProfile> fcProfiles,
                                                         java.util.Map<String, Rule> ruleByUri,
                                                         Model model) {
        DatePartitionPolicy policy = new DatePartitionPolicy();
        int configured = dateBlockOverlapDaysOrDefault();
        int cap = maxOverlapDaysOrDefault();
        int detected = 0;
        java.util.Set<String> aggClasses = new java.util.LinkedHashSet<>();
        for (RuleProfile prof : fcProfiles) {
            try {
                String ruleText = buildJenaRuleFromProfile(prof, model);
                detected = Math.max(detected, detectDateWindowDays(ruleText));
                Rule jr = ruleByUri == null ? null : ruleByUri.get(prof.getRuleId());
                // 聚合判定优先用 SWRL builtin（URI 级，覆盖多参/非常规写法）；Jena 文本检测作兜底。
                boolean isAgg = jr != null && isAggregateSwrlRule(model, jr);
                if (!isAgg) isAgg = detectAggregate(ruleText) != null;
                if (isAgg && jr != null) {
                    aggClasses.addAll(extractAllTargetClassesFromRule(jr, model));
                }
            } catch (Exception e) {
                log.debug("[Jena-SWRL] 日期分区策略分析失败: rule={}, err={}", prof.getRuleId(), e.getMessage());
            }
        }
        if (detected > cap) {
            log.warn("[Jena-SWRL] 规则日期窗口 {} 天超过上限 {}，重叠按上限处理（跨窗口规则仍可能被拆断）",
                    detected, cap);
        }
        policy.overlapDays = Math.max(configured, Math.min(cap, detected));
        policy.aggregateTargetClasses = aggClasses;
        return policy;
    }


    private long noDateContextCap(long blockByteBudget) {
        long configured = resolveNoDateContextMaxBytes();
        return Math.min(configured, Math.max(1L, blockByteBudget / 4));
    }

    private java.util.List<String> dateKeyPatterns() {
        java.util.List<String> out = new java.util.ArrayList<>();
        String raw = resolveDateKeyPatternsRaw();
        if (raw != null) {
            for (String p : raw.split(",")) {
                String t = p.trim().toLowerCase();
                if (!t.isEmpty()) out.add(t);
            }
        }
        if (out.isEmpty()) {
            out.add("date");
            out.add("time");
        }
        return out;
    }

    private static String localNameOf(String uri) {
        if (uri == null) return null;
        int hash = uri.lastIndexOf('#');
        int slash = uri.lastIndexOf('/');
        int sep = Math.max(hash, slash);
        return sep >= 0 && sep < uri.length() - 1 ? uri.substring(sep + 1) : uri;
    }

    /** 从 xsd:date / xsd:dateTime 词法形式取 YYYY-MM-DD；非日期返回 null。 */
    private static String dayKeyOf(String lexical) {
        if (lexical == null || lexical.length() < 10) return null;
        if (lexical.charAt(4) != '-' || lexical.charAt(7) != '-') return null;
        for (int i : new int[]{0, 1, 2, 3, 5, 6, 8, 9}) {
            if (!Character.isDigit(lexical.charAt(i))) return null;
        }
        return lexical.substring(0, 10);
    }

    private static boolean isDateLikePredicate(String uri, java.util.List<String> patterns) {
        String local = localNameOf(uri);
        if (local == null || patterns == null || patterns.isEmpty()) return false;
        String lower = local.toLowerCase();
        for (String p : patterns) {
            if (lower.contains(p)) return true;
        }
        return false;
    }

    /**
     * SPARQL 查询结果上限（服务端注入 LIMIT，仅对 SELECT / CONSTRUCT 生效）。
     * REST 查询入口（QueryController / OntologyController 等）直接透传用户查询，
     * 无 LIMIT 的宽查询（如 SELECT * WHERE {?s ?p ?o}）在几十万三元组规模下会把
     * 全部结果物化为 List<Map> 并整包 JSON 序列化，导致响应极慢、内存打满。
     * 服务端兜底注入 LIMIT，避免全量物化。
     */
    @Value("${sparql.query.max-results:100000}")
    private long sparqlMaxResults;

    /** SPARQL 查询执行超时（毫秒，本地 TDB2 软超时），防止病态查询无限期占用 READ 事务 */
    @Value("${sparql.query.timeout-ms:30000}")
    private long sparqlTimeoutMs;

    /**
     * SPARQL 查询读事务（begin(READ)）超时（秒），chat 侧用。
     * TDB2 是 MRSW 单写者模型：有并发写事务持锁时 begin(READ) 会无限阻塞。
     * 独立线程读取 + Future.get(timeout)，超时快速失败返回「本体正忙/读超时」，而非无限挂起。
     */
    @Value("${sparql.query.read-timeout-seconds:15}")
    private long sparqlReadTimeoutSec;

    /** 读事务超时相对查询自身超时的缓冲（秒）：确保查询自己的看门狗先触发，读超时只作兜底 */
    private static final long READ_TIMEOUT_GRACE_SECONDS = 5;

    /**
     * 实例删除/清空前的空图只读检查（begin(READ)）超时（秒）。
     * TDB2 是 MRSW 单写者模型：有其他线程持有写事务时 begin(READ) 会无限阻塞，导致删除/清空请求永久转圈。
     * 走 {@link #readWithTimeout} 独立线程 + 超时，超时即抛明确错误让用户稍后重试。
     */
    @Value("${jena.tdb2.delete-read-timeout-seconds:15}")
    private long deleteReadTimeoutSec;

    /**
     * 实例删除/清空的 TDB2 写操作（分批删命名图）超时（秒）。
     * 写锁被长读事务占用、或单写队列被长时间写任务（大 TTL 加载/物化）占用时，submitWrite 会一直排队阻塞；
     * 设超时让其快速失败并提示，而非让前端无限转圈。超时后写任务仍在后台继续，重试可命中空图跳过。
     */
    @Value("${jena.tdb2.delete-write-timeout-seconds:120}")
    private long deleteWriteTimeoutSec;

    /**
     * ARQ 排序/分组/去重的落盘阈值（binding 条数）。
     * Jena 的 ORDER BY 是「先把 WHERE 全部结果物化进内存 DataBag，再排序、再截断」——LIMIT 在排序之后才生效，
     * 所以对超大类的宽查询（如 DataBrowser 加载某类全部实例并 ORDER BY ?instance ?property）
     * 会把几十万~几百万行 binding 全堆进堆里直接 OOM。硬超时看门狗只能打断 hasNext 链，
     * 拦不住 {@code DataBag.addAll} 的紧循环（本次 123 环境事故正是这样 OOM 的）。
     * 设置该阈值后，超过阈值的 DataBag 自动 spill 到磁盘（java.io.tmpdir），OOM 退化为「慢但能完成」。
     * <=0 视为不设阈值（沿用 Jena 默认全内存，行为不变）。
     */
    @Value("${sparql.query.spill-threshold:1000000}")
    private long sparqlSpillThreshold;

    /** 删除三元组后 SWRL 撤回重推的防抖窗口（秒）。knowledge_update 删除/覆盖事实后，
     *  依赖旧事实的推断会在该窗口后统一重推撤回；高频连删合并为一次，降低全量重推频率。 */
    @Value("${ontology.instance-update.debounce-seconds:3}")
    private long instanceUpdateDebounceSeconds;

    /** 多租户 TDB2 数据集管理器（每租户独立 Dataset + 单写队列），取代原单例 tdb2Dataset */
    @Autowired
    private Tdb2TenantManager tenantManager;

    @Autowired
    private com.ontomind.iam.SparqlGuard sparqlGuard;

    /** 旧单库 → 多租户 一次性拆分迁移（幂等，仅首次启动时执行） */
    @Autowired
    private Tdb2TenantMigration tdb2TenantMigration;

    /** 系统配置参数（tdb2.write.batch-size 等后台可调参数；测试里手建实例时为 null，需判空） */
    @Autowired
    private SystemConfigService systemConfigService;

    /** SWRL rule provenance tracking (independent service, failures never affect main flow) */
    private com.ontomind.oxirs.ProvenanceService provenanceService;

    /** TDB2 元数据命名图 URI，用于持久化 Pellet 物化状态 */
    private static final String PELLET_META_GRAPH = "urn:ontomind:pellet-materialized";

    /** 空白节点 skolem 化 IRI 前缀（unionOf/restriction 等匿名类表达式导入时被映射为该前缀的 IRI） */
    private static final String SKOLEM_BNID_PREFIX = "urn:ontomind:bnid:";

    /** TDB2 批量装载磁盘预检固定余量（512 MiB，文件系统元数据等）：所需空间由「输入 × 5（文件路径预估）/ NT × 2（写后精确）」主乘数决定，
     *  固定余量只兜底元数据，不再用 5GiB 大固定值——那会让小文件也被误拦「磁盘不足」。 */
    private static final long BULK_LOAD_DISK_MARGIN_BYTES = 512L * 1024L * 1024L;

    /** TDB2 数据块大小（字节）。块缓存按「块数」配置，用来估算缓存占用的堆内存。 */
    private static final long TDB2_BLOCK_BYTES = 8192L;

    /** 批量装载块缓存最多占子进程堆的比例：缓存对象驻留堆内，小堆时必须让位给装载器工作内存，否则 GC 抖动。 */
    private static final double BULK_LOAD_CACHE_HEAP_RATIO = 0.30;

    /** auto 选 basic 的经验堆系数默认值说明：Jena 官方经验约 146 B/三元组（235M≈32G）；
     *  实际系数走系统配置 tdb2.bulk-load.basic-bytes-per-triple（默认 128，调低更积极选 basic）。 */

    /** 批量装载最小可用堆（GB）：低于它不启动 tdbloader（等内存释放），避免 1~2G 硬跑必然 GC 抖动/OOM。 */
    private static final int BULK_LOAD_MIN_HEAP_GB = 2;

    /**
     * 批量装载节点级并发门：大任务车道 1 个 + 小任务车道 (max-concurrent−1) 个。
     * 不同租户可并行；同租户由 {@link #tenantBulkLoadLocks} 串行（TDB2 单写者 + tdb.lock）。
     */
    private final Object bulkLoadGateLock = new Object();
    private int bulkLoadBigActive = 0;
    private int bulkLoadSmallActive = 0;
    /** 已预留的子进程堆合计（GB）：并发装载共享节点内存预算，避免各自按 MemAvailable 抢导致超卖。 */
    private long bulkLoadReservedGb = 0;
    /** 节点可分配堆预算快照（GB，-1=未采样）：首批装载开始时采样，全部结束后重置，避免子进程实际分配后被重复扣减。 */
    private long bulkLoadBudgetSnapshotGb = -1;
    /** 同租户装载互斥：同一 TDB2 目录只能有一个 tdbloader（文件锁 + suspend/resume 交叉会重开 Dataset）。 */
    private final ConcurrentHashMap<String, ReentrantLock> tenantBulkLoadLocks = new ConcurrentHashMap<>();

    /**
     * Pellet 推理物化缓存: 键为「租户 + 本体名」（见 {@link #materializeCacheKey}）→ 已物化
     * 记录哪些本体已经完成过 Pellet 推理物化，避免重复推理。
     */
    private final ConcurrentHashMap<String, Boolean> pelletMaterialized = new ConcurrentHashMap<>();

    /**
     * Pellet 物化 in-flight 标记: 键为「租户 + 本体名」→ true。
     * 与 pelletMaterialized（终态：已物化）区分：记录「已提交后台但尚未完成」的物化，
     * 供查询路径识别推理进行中、避免重复触发。
     */
    private final ConcurrentHashMap<String, Boolean> pelletMaterializing = new ConcurrentHashMap<>();

    /**
     * 正在显式重物化的本体（clearAndRematerialize 在途）: 键为「租户 + 本体名」。
     * 防止 restorePelletMaterializedFromTdb2（把 TDB2 元数据里的物化标记恢复到内存缓存）在重物化窗口内
     * 读到删除写事务尚未提交的旧标记并读回内存，导致 materializePelletInferences 的 3591 双重检查
     * 误判「已物化」直接 return，重物化被跳过（0 推断）。
     */
    private final java.util.Set<String> rematerializingInFlight = ConcurrentHashMap.newKeySet();

    /**
     * 每个 ontologyId 对应一把锁，防止并发 Pellet 推理物化导致数据不一致。
     * 仍按 ontologyId 索引（跨租户同名图共享锁只是过度串行，无正确性问题）。
     */
    private final ConcurrentHashMap<String, ReentrantLock> pelletLocks = new ConcurrentHashMap<>();

    /** 各 ontologyId 推理锁当前持有线程（锁超时时用于诊断是谁占着锁没释放）。 */
    private final ConcurrentHashMap<String, Thread> pelletLockOwners = new ConcurrentHashMap<>();

    /**
     * 各租户当前「持有推理锁的图」数量。用于按租户判断推理是否在途：
     * {@link #pelletMaterializing}/{@link #rematerializingInFlight} 只覆盖异步触发路径的排队+执行窗口，
     * 同步/启动推理（直接调用 {@link #materializePelletInferences}）不写这两个标记，只有持锁事实。
     */
    private final ConcurrentHashMap<String, Integer> activeReasoningByTenant = new ConcurrentHashMap<>();

    /**
     * 推理物化失败追踪: 键为「租户 + 本体名」→ 失败异常消息
     * 避免每次查询都重试已知会失败的物化（如数据问题导致的 LiteralRequiredException）
     * 仅在 clearAndRematerialize / 重新加载 TTL 时清除
     */
    private final ConcurrentHashMap<String, String> pelletMaterializeFailed = new ConcurrentHashMap<>();

    /**
     * 推理物化「设计内跳过」追踪: 键为「租户 + 本体名」→ 跳过原因（如模型过大超过规模上限）。
     * 与 pelletMaterializeFailed 区分：这是预期内的跳过，不是错误——实例数据照常可浏览/查询，
     * 只是不做 Pellet 推理。后续查询静默跳过（不反复告警），仅在 clearAndRematerialize / 重新加载时清除。
     */
    private final ConcurrentHashMap<String, String> pelletMaterializeSkipped = new ConcurrentHashMap<>();

    /**
     * SWRL 多值属性清单缓存（{@code reasoning.swrl-multi-valued-properties} 解析结果）。
     * 配置极少变化、热循环（去重/写回逐三元组）内不能每次 DB 读，故缓存 60s 惰性刷新。
     */
    private volatile java.util.Set<String> multiValuedPropsCache = null;
    private volatile long multiValuedPropsCacheAt = 0L;

    /**
     * 组合「租户 + 本体名」作为物化状态缓存的键。
     * TDB2 按租户隔离，同名命名图在不同租户下是独立实体；缓存若只按 ontologyId（图名）索引，
     * 会把 default 租户的历史标记误当成其它租户同名图的物化状态，导致正确租户的图被永久跳过。
     */
    private static String materializeCacheKey(String tenantId, String ontologyId) {
        return canonicalTenantId(tenantId) + "\n" + ontologyId;
    }

    /** 租户 ID 归一化：空值归 default，与 TDB2 租户目录/物化缓存键口径一致。 */
    private static String canonicalTenantId(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? Tdb2TenantManager.DEFAULT_TENANT : tenantId;
    }

    /** 推理进度追踪: ontologyId → ReasoningProgress */
    private final ConcurrentHashMap<String, ReasoningProgress> reasoningProgressMap = new ConcurrentHashMap<>();

    /** 推理进度信息 */
    public static class ReasoningProgress {
        private int percentage;
        private String phase;

        public ReasoningProgress() {}

        public ReasoningProgress(int percentage, String phase) {
            this.percentage = percentage;
            this.phase = phase;
        }

        public int getPercentage() { return percentage; }
        public void setPercentage(int percentage) { this.percentage = percentage; }
        public String getPhase() { return phase; }
        public void setPhase(String phase) { this.phase = phase; }
    }

    /**
     * TTL 流式加载统计结果：三元组数 + 业务实例数 + 业务类数。
     * 供加载时直接落库（resultInfo），避免概览对大库在线 COUNT 超时。
     */
    public static class TtlLoadStats {
        private final long triples;
        private final long instances;
        private final int classes;
        /** 按业务类（rdf:type 的 object IRI）实例计数，流式写入时顺手数出，供概览按类统计直接落库（避免大库在线 GROUP BY/COUNT 超时）。 */
        private final Map<String, Long> classInstanceCounts;
        /** 按业务谓词（非 W3C、非 urn:ontomind 的 predicate IRI）出现次数统计，流式写入时顺手数出，
         *  供 chat 侧拦截/回答「GROUP BY ?p ORDER BY DESC(?cnt)」类聚合查询（避免大库在线 GROUP BY 超时）。 */
        private final Map<String, Long> propertyFrequency;

        public TtlLoadStats(long triples, long instances, int classes) {
            this(triples, instances, classes, java.util.Collections.emptyMap(), java.util.Collections.emptyMap());
        }

        public TtlLoadStats(long triples, long instances, int classes, Map<String, Long> classInstanceCounts) {
            this(triples, instances, classes, classInstanceCounts, java.util.Collections.emptyMap());
        }

        public TtlLoadStats(long triples, long instances, int classes, Map<String, Long> classInstanceCounts,
                            Map<String, Long> propertyFrequency) {
            this.triples = triples;
            this.instances = instances;
            this.classes = classes;
            this.classInstanceCounts = classInstanceCounts == null ? java.util.Collections.emptyMap() : classInstanceCounts;
            this.propertyFrequency = propertyFrequency == null ? java.util.Collections.emptyMap() : propertyFrequency;
        }

        public long getTriples() { return triples; }
        public long getInstances() { return instances; }
        public int getClasses() { return classes; }
        public Map<String, Long> getClassInstanceCounts() { return classInstanceCounts; }
        public Map<String, Long> getPropertyFrequency() { return propertyFrequency; }
    }

    /** 获取指定本体的推理进度（供流水线列表查询） */
    public ReasoningProgress getReasoningProgress(String tenantId, String ontologyId) {
        if (ontologyId == null) return null;
        // 已完成物化但进度记录已清除 → 返回100%
        if (pelletMaterialized.containsKey(materializeCacheKey(tenantId, ontologyId)) && !reasoningProgressMap.containsKey(ontologyId)) {
            return new ReasoningProgress(100, "已完成");
        }
        return reasoningProgressMap.get(ontologyId);
    }

    /**
     * 获取指定本体的「设计内跳过」原因（如模型过大超过规模上限）。
     * 返回 null 表示未跳过。供流水线列表区分「已跳过」与「等待中」。
     * 注意：跳过标记为进程内状态，重启后丢失；持久化区分由任务终态（loaded）兜底。
     */
    public String getPelletMaterializeSkipReason(String tenantId, String ontologyId) {
        if (ontologyId == null) return null;
        return pelletMaterializeSkipped.get(materializeCacheKey(tenantId, ontologyId));
    }

    private void updateReasoningProgress(String ontologyId, int percentage, String phase) {
        ReasoningProgress p = reasoningProgressMap.computeIfAbsent(ontologyId, k -> new ReasoningProgress());
        p.setPercentage(percentage);
        p.setPhase(phase);
    }

    /**
     * SWRL 物化子阶段进度更新：仅在「全量推理物化」已建立进度追踪条目时生效，且只增不减。
     *
     * <p>「测试规则/勾选规则执行」等非全量物化路径不会先建立进度条目（它们不调用
     * {@link #updateReasoningProgress}），调用本方法为 no-op，避免残留一条永不收敛的进度记录。
     * Pellet 超时 / Jena OWL / 全量路径在进入 SWRL 前已推进到 90%，本方法的 60~90 档里程碑
     * 对它们是 no-op（只增不减），不会把进度往回拉。</p>
     *
     * <p>该方法是解决「推理进度卡在 60% 不动、最后直接跳到 100%」的关键：无 TBox / 模型过大的
     * 推理路径在 SWRL 前只推进到 60%，SWRL 前向链 + 写回是整段最耗时部分，却没有任何中间进度，
     * 前端 30s 轮询始终读到 60%。</p>
     */
    private void updateSwrlSubProgress(String ontologyId, int percentage, String phase) {
        ReasoningProgress p = reasoningProgressMap.get(ontologyId);
        if (p == null) return;
        if (percentage <= p.getPercentage()) return;
        p.setPercentage(percentage);
        p.setPhase(phase);
    }

    private void clearReasoningProgress(String ontologyId) {
        reasoningProgressMap.remove(ontologyId);
    }

    /**
     * 有界统计命名图三元组数（用于 Pellet 物化规模守卫）。
     * 超过 {@code cap} 立即返回 cap+1，避免对超大实例库做全量计数（本身也昂贵）。
     */
    private long countNamedModelTriples(String tenantId, String ontologyId, long cap) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            if (model == null || model.isEmpty()) {
                return 0;
            }
            StmtIterator it = model.listStatements();
            try {
                long n = 0;
                while (it.hasNext()) {
                    it.next();
                    if (++n > cap) {
                        break;
                    }
                }
                return n;
            } finally {
                it.close();
            }
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 检查 TDB2 元数据图中是否记录了该本体的 Pellet 物化完成标记
     */
    private boolean isPelletMaterializedInTdb2(String tenantId, String ontologyId) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model metaModel = tdb2Dataset.getNamedModel(PELLET_META_GRAPH);
            Resource marker = ResourceFactory.createResource("urn:ontomind:ontology:" + ontologyId);
            return metaModel.contains(marker, RDF.type, ResourceFactory.createResource("urn:ontomind:PelletMaterialized"));
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 在 TDB2 元数据图中写入该本体的 Pellet 物化完成标记
     */
    private void markPelletMaterializedInTdb2(String tenantId, String ontologyId) {
        tenantManager.inWrite(tenantId, ds -> {
            Model metaModel = ds.getNamedModel(PELLET_META_GRAPH);
            Resource marker = ResourceFactory.createResource("urn:ontomind:ontology:" + ontologyId);
            metaModel.add(marker, RDF.type, ResourceFactory.createResource("urn:ontomind:PelletMaterialized"));
            return null;
        }, deleteWriteTimeout());
    }

    /** 从 TDB2 元数据图中删除物化标记（供 clearAndRematerialize 调用） */
    private void removePelletMaterializedFromTdb2(String tenantId, String ontologyId) {
        try {
            tenantManager.inWrite(tenantId, ds -> {
                Model metaModel = ds.getNamedModel(PELLET_META_GRAPH);
                Resource marker = ResourceFactory.createResource("urn:ontomind:ontology:" + ontologyId);
                metaModel.removeAll(marker, null, null);
                metaModel.removeAll(null, null, marker);
                log.info("[Pellet] 已从 TDB2 元数据删除物化标记: {}", ontologyId);
                return null;
            }, deleteWriteTimeout());
        } catch (Exception e) {
            log.warn("[Pellet] 删除 TDB2 元数据标记失败: {}", e.getMessage());
        }
    }

    /**
     * 从 TDB2 元数据恢复 Pellet 物化状态到内存缓存
     */
    private void restorePelletMaterializedFromTdb2(String tenantId) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            if (!tdb2Dataset.containsNamedModel(PELLET_META_GRAPH)) {
                return;
            }
            Model metaModel = tdb2Dataset.getNamedModel(PELLET_META_GRAPH);
            ResIterator subjects = metaModel.listSubjectsWithProperty(
                RDF.type,
                ResourceFactory.createResource("urn:ontomind:PelletMaterialized")
            );
            int restored = 0;
            while (subjects.hasNext()) {
                String uri = subjects.next().getURI();
                if (uri.startsWith("urn:ontomind:ontology:")) {
                    String ontologyId = uri.substring("urn:ontomind:ontology:".length());
                    String cacheKey = materializeCacheKey(tenantId, ontologyId);
                    // 该本体正在显式重物化（clearAndRematerialize 在途）：跳过恢复旧标记，
                    // 否则旧标记会盖过「已删除」状态，使 3591 双重检查误判已物化、重物化被跳过。
                    if (rematerializingInFlight.contains(cacheKey)) {
                        continue;
                    }
                    pelletMaterialized.put(cacheKey, true);
                    restored++;
                    log.debug("[Pellet] 从 TDB2 元数据恢复物化状态: {}", ontologyId);
                }
            }
            if (restored > 0) {
                log.info("[Pellet] 从 TDB2 元数据恢复 {} 个物化状态标记", restored);
            }
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 清理失效的 Pellet 物化标记：标记主题 {@code urn:ontomind:ontology:{uri}} 指向的命名图已不存在
     * （实例重命名/删除后残留，或历史版本重命名时未同步迁移标记）。在恢复物化状态前调用，
     * 避免旧标记把已重命名的新图误判为「未物化」而重复推理，或残留成死重量。
     */
    private void cleanStalePelletMarkers(String tenantId, List<String> existingModels) {
        Set<String> existing = new HashSet<>(existingModels);
        try {
            tenantManager.inWrite(tenantId, ds -> {
                if (!ds.containsNamedModel(PELLET_META_GRAPH)) {
                    return null;
                }
                Model metaModel = ds.getNamedModel(PELLET_META_GRAPH);
                List<Resource> stale = new ArrayList<>();
                ResIterator subjects = metaModel.listSubjectsWithProperty(
                        RDF.type, ResourceFactory.createResource("urn:ontomind:PelletMaterialized"));
                try {
                    while (subjects.hasNext()) {
                        String uri = subjects.next().getURI();
                        if (uri != null && uri.startsWith("urn:ontomind:ontology:")) {
                            String ontologyId = uri.substring("urn:ontomind:ontology:".length());
                            if (!existing.contains(ontologyId)) {
                                stale.add(ResourceFactory.createResource(uri));
                            }
                        }
                    }
                } finally {
                    subjects.close();
                }
                for (Resource marker : stale) {
                    metaModel.removeAll(marker, null, null);
                    metaModel.removeAll(null, null, marker);
                    log.info("[Pellet] 清理失效物化标记（命名图已不存在）: {}", marker.getURI());
                }
                return null;
            });
        } catch (Exception e) {
            // 清理失败不阻断启动：失效标记只是死重量，最坏多一次重复推理，下次启动重试
            log.warn("[Pellet] 清理失效物化标记失败（忽略，不影响启动）: {}", e.getMessage());
        }
    }

    /**
     * 获取指定租户的 TDB2 Dataset 实例（供其他 Service 使用）。
     * 返回的 Dataset 仅供 READ，写操作请走 {@link Tdb2TenantManager#inWrite}/{@link Tdb2TenantManager#submitWrite}。
     */
    public Dataset getDataset(String tenantId) {
        return tenantManager.getDataset(tenantId);
    }

    /** 新建租户数据集（对应「新建租户 = 建 dataset」）。幂等。 */
    public void createTenant(String tenantId) {
        tenantManager.createTenant(tenantId);
    }

    /** 删除租户数据集（关闭并删除磁盘目录）。调用前应确保已清理图数据。 */
    public void dropTenant(String tenantId) {
        tenantManager.dropTenant(tenantId);
    }

    /**
     * 在指定租户 Dataset 的单个写事务中执行 body（租户单写线程串行，自动 begin/commit/abort/end）。
     * 供其它 Service 安全写入 TDB2，避免跨线程直接 begin/end 造成事务错乱。
     */
    public <T> T inWrite(String tenantId, Function<Dataset, T> body) {
        return tenantManager.inWrite(tenantId, body);
    }

    /**
     * 将写任务提交到租户单写线程串行执行（task 内自行管理多个事务，用于需分批提交的批量写）。
     */
    public <T> T submitWrite(String tenantId, java.util.concurrent.Callable<T> task) {
        return tenantManager.submitWrite(tenantId, task);
    }

    /** @return the provenance service, or null if TDB2 not yet initialized */
    public com.ontomind.oxirs.ProvenanceService getProvenanceService() {
        return provenanceService;
    }

    /**
     * 恢复前暂停 TDB2：置恢复标志阻塞新访问，给在途事务 2s 裕量自然结束，再关闭 Dataset 释放文件锁。
     * 调用后所有 getDataset() 会阻塞，直到 {@link #resumeTdb2AfterRestore()} 完成。
     */
    public void suspendTdb2ForRestore() {
        tenantManager.suspendAll();
    }

    /**
     * 恢复完成后放行访问（各租户 Dataset 按需懒加载重开），并恢复物化状态 + 补跑后台推理。
     */
    public void resumeTdb2AfterRestore() {
        tenantManager.resumeAll();
        rescanAndMaterializeModels();
    }

    /**
     * 从 TDB2 恢复 Pellet 物化状态并对尚未物化的本体补跑后台推理。
     * 与 init() 共用同一逻辑，保证恢复后与冷启动后的 TDB2 运行时状态一致。
     */
    private void rescanAndMaterializeModels() {
        pelletMaterialized.clear();
        pelletMaterializeFailed.clear();
        pelletMaterializeSkipped.clear();

        for (String tenantId : tenantManager.listTenantsOnDisk()) {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            List<String> existingModels = new ArrayList<>();
            tdb2Dataset.begin(ReadWrite.READ);
            try {
                Iterator<String> names = tdb2Dataset.listNames();
                while (names.hasNext()) {
                    existingModels.add(names.next());
                }
            } finally {
                tdb2Dataset.end();
            }
            if (!existingModels.isEmpty()) {
                log.info("TDB2 租户 {} 已有 {} 个持久化本体", tenantId, existingModels.size());
            }

            // 先清理「指向已不存在命名图」的失效物化标记（实例重命名/删除后残留），
            // 再恢复物化状态到内存——避免旧标记把已重命名的新图误判为「未物化」而重复推理，
            // 或把已删除实例的标记残留成死重量。
            cleanStalePelletMarkers(tenantId, existingModels);
            restorePelletMaterializedFromTdb2(tenantId);

            List<String> toMaterialize = new ArrayList<>();
            int skippedProvenanceFragments = 0;
            for (String modelId : existingModels) {
                if (pelletMaterialized.containsKey(materializeCacheKey(tenantId, modelId))) {
                    continue;
                }
                // 保守跳过 provenance 数据碎片图（:prov:rule:/:prov:decision:/:prov:pellet，纯推断数据、无推理公理），
                // 避免启动时提交一批必然 0 推断的空推理任务。
                if (isProvenanceDataFragment(tenantId, modelId)) {
                    skippedProvenanceFragments++;
                    continue;
                }
                toMaterialize.add(modelId);
            }
            for (String modelId : toMaterialize) {
                final String tid = tenantId;
                final String mid = modelId;
                startupReasoningExecutor.submit(() -> {
                    try {
                        log.info("[Pellet] 后台开始推理物化: {}", mid);
                        boolean materialized = materializePelletInferences(tid, mid, null);
                        log.info("[Pellet] 后台推理物化{}: {}",
                                materialized ? "完成" : "已跳过（如模型过大）", mid);
                    } catch (Exception e) {
                        log.warn("[Pellet] 后台推理物化失败 ({}): {}", mid, e.getMessage());
                    }
                });
            }
            if (!toMaterialize.isEmpty()) {
                log.info("[Pellet] 租户 {} 已提交 {} 个本体的后台推理任务", tenantId, toMaterialize.size());
            }
            if (skippedProvenanceFragments > 0) {
                log.info("[Pellet] 租户 {} 跳过 {} 个 provenance 数据碎片图（纯数据、无推理公理）", tenantId, skippedProvenanceFragments);
            }
        }
    }

    /**
     * 判断命名图是否为 provenance 数据碎片：名字命中 :prov:rule: / :prov:decision: / :prov:pellet 约定，
     * 且图内无任何 SWRL 规则 / OWL / RDFS 结构公理（纯推断数据）。保守判据：
     * 名字命中但内容含公理则返回 false，回退走正常物化，避免误跳过。
     */
    private boolean isProvenanceDataFragment(String tenantId, String modelId) {
        if (modelId == null
                || (!modelId.contains(":prov:rule:") && !modelId.contains(":prov:decision:")
                    && !modelId.contains(":prov:pellet"))) {
            return false;
        }
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(modelId);
            if (model == null || model.isEmpty()) {
                return true; // 空图物化无意义，跳过
            }
            return !containsReasoningAxioms(model);
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 图内是否存在会触发 Pellet 推理的公理（SWRL 规则 / OWL 类属性声明 / RDFS-OWL 结构公理）。
     * provenance 碎片图只含推断出的数据三元组；命中任一公理即非纯数据，需正常物化。
     */
    private boolean containsReasoningAxioms(Model model) {
        StmtIterator it = model.listStatements();
        try {
            while (it.hasNext()) {
                Statement st = it.next();
                String predUri = st.getPredicate().getURI();
                if (predUri == null) {
                    continue;
                }
                // OWL / SWRL 命名空间的谓词都是公理（等价/不相交/逆/限制/swrl:body 等）
                if (predUri.startsWith(OWL_NS) || predUri.startsWith(SWRL_NS)) {
                    return true;
                }
                // RDFS 层次与定义公理
                if (predUri.equals(RDFS_NS + "subClassOf")
                        || predUri.equals(RDFS_NS + "subPropertyOf")
                        || predUri.equals(RDFS_NS + "domain")
                        || predUri.equals(RDFS_NS + "range")) {
                    return true;
                }
                // rdf:type 的对象是 OWL/SWRL 元类（owl:Class、owl:ObjectProperty、swrl:Imp 等）
                if (st.getPredicate().equals(RDF.type)) {
                    RDFNode obj = st.getObject();
                    if (obj.isResource()) {
                        String objUri = obj.asResource().getURI();
                        if (objUri != null && (objUri.startsWith(OWL_NS) || objUri.startsWith(SWRL_NS))) {
                            return true;
                        }
                    }
                }
            }
        } finally {
            it.close();
        }
        return false;
    }

    public String getTdb2StoragePath() {
        return tdb2StoragePath;
    }

    /**
     * 统计指定租户 TDB2 数据集目录占用的磁盘空间（字节）。
     * <p>纯文件系统操作（遍历目录文件 stat 求和），不触碰 TDB2 锁、不打开 Dataset，
     * 因此不会与在途写/读事务竞争。目录不存在或统计失败返回 0（前端展示为「-」）。</p>
     */
    public long getTenantStorageSizeBytes(String tenantId) {
        java.nio.file.Path dir = tenantManager.getTenantPath(tenantId);
        if (dir == null || !Files.isDirectory(dir)) {
            return 0L;
        }
        try (var stream = Files.walk(dir)) {
            return stream
                    .filter(p -> !Files.isDirectory(p))
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (java.io.IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
        } catch (java.io.IOException e) {
            log.warn("统计租户 {} 存储空间失败: {}", tenantId, e.getMessage());
            return 0L;
        }
    }

    /**
     * 统计指定命名图的三元组数（READ 事务 + 短超时），供「本体实例管理」列表展示占用空间估算。
     * <p>命名图不存在返回 0；计数超时 / 失败返回 {@code null}（前端展示为「-」，避免把大图超时误报成 0），
     * 不阻断列表加载。</p>
     */
    public Long countNamedGraphTriples(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return null;
        }
        try {
            return readWithTimeout(tenantId, graphUri, ds -> {
                Model m = ds.getNamedModel(graphUri);
                return (m == null || m.isEmpty()) ? 0L : m.size();
            }, GRAPH_COUNT_TIMEOUT_SECONDS);
        } catch (Exception e) {
            log.warn("统计命名图 {} 三元组失败（展示为 -）: {}", graphUri, e.getMessage());
            return null;
        }
    }

    /**
     * 将 TTL 内容直接加载到 TDB2 的指定命名图中
     * 先解析 TTL 到内存模型，再在事务中写入 TDB2，避免 getNamedModel 的事务问题
     */
    public long loadTtlIntoTdb2(String tenantId, String ttlContent, String graphUri, boolean overwrite) {
        return loadTtlIntoTdb2(tenantId, ttlContent, graphUri, overwrite, false);
    }

    /**
     * 将 TTL 内容加载到 TDB2，可选是否跳过推理物化。
     * skipReasoning=true 时仅写入三元组，不触发推理，由调用方异步执行。
     */
    public long loadTtlIntoTdb2(String tenantId, String ttlContent, String graphUri, boolean overwrite, boolean skipReasoning) {
        return loadTtlIntoTdb2(tenantId, ttlContent, graphUri, overwrite, skipReasoning, null);
    }

    /**
     * 将 TTL 内容流式加载到 TDB2（等价 skipReasoning=true 分支，不触发推理），
     * 返回三元组数 + 业务实例数/类数。推理由调用方异步执行；供 Step5 加载后把概览统计一并落库。
     */
    public TtlLoadStats loadTtlIntoTdb2WithStats(String tenantId, String ttlContent, String graphUri,
                                                 boolean overwrite, BiConsumer<String, String> logSink) {
        return loadTtlIntoTdb2WithStats(tenantId, ttlContent, graphUri, overwrite, logSink, false);
    }

    /** 同 {@link #loadTtlIntoTdb2WithStats}，额外指定实例计数口径：countDistinctInstances=true 时按去重实例计数。 */
    public TtlLoadStats loadTtlIntoTdb2WithStats(String tenantId, String ttlContent, String graphUri,
                                                 boolean overwrite, BiConsumer<String, String> logSink,
                                                 boolean countDistinctInstances) {
        return loadTtlIntoTdb2WithStats(tenantId, ttlContent, graphUri, overwrite, logSink, countDistinctInstances, () -> false);
    }

    /** 同 {@link #loadTtlIntoTdb2WithStats(String, String, String, boolean, BiConsumer, boolean)}，额外支持取消谓词（用户点停止时中断流式解析）。 */
    public TtlLoadStats loadTtlIntoTdb2WithStats(String tenantId, String ttlContent, String graphUri,
                                                 boolean overwrite, BiConsumer<String, String> logSink,
                                                 boolean countDistinctInstances, BooleanSupplier cancelled) {
        // Step 0: 预处理TTL内容，修复LLM生成的常见语法问题
        try {
            ttlContent = com.ontomind.common.util.TtlSyntaxFixer.fixAll(ttlContent);
        } catch (Exception e) {
            log.warn("Step 0 跳过: TTL语法修复异常 (type={}): {}，继续使用原始TTL加载",
                    e.getClass().getSimpleName(), e.getMessage());
            if (logSink != null) logSink.accept("warn",
                    "TTL语法修复跳过: " + e.getMessage() + "，使用原始内容继续");
        }
        TtlLoadStats stats = streamTtlIntoDataset(
                new java.io.ByteArrayInputStream(ttlContent.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled);
        if (stats.getTriples() == 0) {
            log.warn("TTL无新增三元组（内容为空或与已有数据重复），跳过加载到TDB2");
            if (logSink != null) logSink.accept("warn", "TTL无新增三元组（内容为空或与已有数据重复），跳过加载到TDB2");
        }
        return stats;
    }

    /**
     * 将 TTL 内容加载到 TDB2，可选是否跳过推理物化，支持进度回调。
     * logSink 非 null 时，关键步骤将回传 (level, message) 日志。
     */
    public long loadTtlIntoTdb2(String tenantId, String ttlContent, String graphUri, boolean overwrite, boolean skipReasoning,
                                BiConsumer<String, String> logSink) {
        TtlLoadStats stats = loadTtlIntoTdb2WithStats(tenantId, ttlContent, graphUri, overwrite, logSink);
        long triples = stats.getTriples();
        if (triples == 0) {
            return 0;
        }

        if (skipReasoning) {
            log.info("跳过同步推理物化，交由调用方异步执行: graphUri={}", graphUri);
            return triples;
        }

        // 加载完成后触发推理物化
        String modelId = (graphUri != null && !graphUri.isBlank()) ? graphUri : "default";
        if (logSink != null) logSink.accept("info", "开始推理物化: " + modelId);
        if (overwrite) {
            // 全量覆盖：必须重新执行完整推理
            clearAndRematerialize(tenantId, modelId, logSink);
        } else if (oxirsClient != null && oxirsClient.isEnabled()) {
            // 增量追加：使用 OxiRS 增量更新，避免全量 rematerialize
            log.info("[Incremental] 使用 OxiRS 增量更新模式，跳过全量 rematerialize: {}", modelId);
            if (logSink != null) logSink.accept("info", "使用 OxiRS 增量推理: " + modelId);
            java.util.List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = getFcGrpcRules(tenantId, modelId);
            IncrementalUpdateService incrementalService = new IncrementalUpdateService(oxirsClient, fcGrpcRules, resolveAppendBeijingOffset());
            // 流式加载已直接写入 TDB2，为增量推理重建本次新增的 delta Model（仅增量路径，全量/跳过路径不驻留内存）
            Model deltaModel = ModelFactory.createDefaultModel();
            deltaModel.read(new java.io.ByteArrayInputStream(
                    ttlContent.getBytes(java.nio.charset.StandardCharsets.UTF_8)), null, "TURTLE");
            // 与 streamTtlIntoDataset 的 sink 小数兜底保持一致，避免 delta 模型与 TDB2 数据在字面量类型上漂移
            fixDecimalLiteralsInModel(deltaModel);
            // 同口径的字面量校验/规范化（整数/temporal/其它 XSD 词法），避免非法字面量进入增量推理并刷 Datatype format exception
            sanitizeLiteralsForLoad(deltaModel);
            IncrementalUpdateService.IncrementalResult incResult = incrementalService.onTriplesAddedWithProv(deltaModel, modelId);
            Model inferred = incResult.inferred();
            if (!inferred.isEmpty()) {
                log.info("[Incremental] OxiRS 推断 {} 条新三元组，写回 TDB2", inferred.size());
                if (logSink != null) logSink.accept("info", "OxiRS 增量推理产出: " + inferred.size() + " 条");
                // 推理产物同样走装载口径校验（dateAdd/now 等内置函数可能产出边界词法），避免非法类型字面量落库
                sanitizeLiteralsForLoad(inferred);
                tenantManager.inWrite(tenantId, ds -> {
                    ds.addNamedModel(modelId, inferred);
                    return null;
                });
            }
            // Provenance hook ⑥: incremental load (replace=false, append)
            if (!incResult.perRuleInferred().isEmpty() && provenanceService != null) {
                try { provenanceService.captureIncremental(tenantId, modelId, incResult.perRuleInferred(), false); } catch (Exception ignored) {}
            }
            // 全量 SWRL 物化前，先清除上一轮 SWRL 推断（per-rule 溯源回放删除），
            // 否则 materializeSwrlRules 的 step 0 会读到旧推断值，少推甚至写错 head 属性。
            // 只清 SWRL、保留 Pellet 推断：本分支只重跑 SWRL（materializeSwrlRules）、不重跑 Pellet。
            if (provenanceService != null) {
                try { provenanceService.clearSwrlProvenance(tenantId, modelId); } catch (Exception ignored) {}
            }
            // Still register BC rules with OxiRS (full SWRL remat)
            materializeSwrlRules(tenantId, modelId);
        } else {
            clearAndRematerialize(tenantId, modelId, logSink);
        }
        return triples;
    }

    /**
     * 从实例文件流式加载到 TDB2（不做 in-memory fixAll / delta Model），供超大实例文件（数 GB）使用。
     * 等价于 {@link #loadTtlIntoTdb2(String, String, boolean, boolean, BiConsumer)} 的 skipReasoning=true 分支；
     * 推理由调用方异步执行。加载完成后由调用方负责删除文件释放磁盘。
     */
    public long loadTtlFileIntoTdb2(String tenantId, java.nio.file.Path ttlFile, String graphUri, boolean overwrite,
                                    BiConsumer<String, String> logSink) {
        return loadTtlFileIntoTdb2WithStats(tenantId, ttlFile, graphUri, overwrite, logSink).getTriples();
    }

    /**
     * 同 {@link #loadTtlFileIntoTdb2}，但额外返回业务实例数/业务类数，供概览落库。
     */
    public TtlLoadStats loadTtlFileIntoTdb2WithStats(String tenantId, java.nio.file.Path ttlFile, String graphUri,
                                                     boolean overwrite, BiConsumer<String, String> logSink) {
        return loadTtlFileIntoTdb2WithStats(tenantId, ttlFile, graphUri, overwrite, logSink, false);
    }

    /** 同 {@link #loadTtlFileIntoTdb2WithStats}，额外指定实例计数口径：countDistinctInstances=true 时按去重实例计数。 */
    public TtlLoadStats loadTtlFileIntoTdb2WithStats(String tenantId, java.nio.file.Path ttlFile, String graphUri,
                                                     boolean overwrite, BiConsumer<String, String> logSink,
                                                     boolean countDistinctInstances) {
        return loadTtlFileIntoTdb2WithStats(tenantId, ttlFile, graphUri, overwrite, logSink, countDistinctInstances, () -> false);
    }

    /** 同 {@link #loadTtlFileIntoTdb2WithStats(String, Path, String, boolean, BiConsumer, boolean)}，额外支持取消谓词。 */
    public TtlLoadStats loadTtlFileIntoTdb2WithStats(String tenantId, java.nio.file.Path ttlFile, String graphUri,
                                                     boolean overwrite, BiConsumer<String, String> logSink,
                                                     boolean countDistinctInstances, BooleanSupplier cancelled) {
        // 超大实例文件走 tdb2.tdbloader 离线批量装载：排序 + 自底向上建索引，比逐条 Graph.add + 每批 commit
        // 的流式路径快一个数量级（数千万~上亿三元组从十几小时压到分钟级）。阈值与开关均可后台调整。
        long fileBytes;
        try {
            fileBytes = java.nio.file.Files.size(ttlFile);
        } catch (java.io.IOException e) {
            throw new BusinessException("TTL文件加载到TDB2失败: " + e.getMessage());
        }
        if (resolveBulkLoadEnabled()) {
            if (logSink != null) {
                logSink.accept("info", "实例文件 " + (fileBytes / 1024 / 1024) + " MB，使用 tdb2.tdbloader 离线批量装载");
            }
            return loadTtlFileIntoTdb2Bulk(tenantId, ttlFile, graphUri, overwrite, logSink, countDistinctInstances, cancelled);
        }

        TtlLoadStats stats;
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(ttlFile)) {
            stats = streamTtlIntoDataset(in, tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled);
        } catch (java.io.IOException e) {
            throw new BusinessException("TTL文件加载到TDB2失败: " + e.getMessage());
        }
        if (stats.getTriples() == 0) {
            log.warn("TTL文件无新增三元组（为空或与已有数据重复）: {}", ttlFile);
            if (logSink != null) logSink.accept("warn", "TTL文件无新增三元组（为空或与已有数据重复）");
        }
        return stats;
    }

    /** 读取 TDB2 批量装载开关（系统配置 {@code tdb2.bulk-load.enabled}，缺省开）。 */
    private boolean resolveBulkLoadEnabled() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_BULK_LOAD_ENABLED;
        }
        return systemConfigService.getBoolean(SystemConfigService.KEY_TDB2_BULK_LOAD_ENABLED,
                SystemConfigService.DEFAULT_TDB2_BULK_LOAD_ENABLED);
    }

    /** TDB2 批量装载是否开启（公开，供调用方如直接执行器决定走批量装载还是流式写入）。 */
    public boolean isBulkLoadEnabled() {
        return resolveBulkLoadEnabled();
    }

    /** 读取 tdb2.tdbloader 单次总超时（分钟，系统配置 tdb2.bulk-load.timeout-minutes，缺省 720 = 12 小时）。 */
    private long bulkLoadTimeoutMinutes() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_BULK_LOAD_TIMEOUT_MINUTES;
        }
        return systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_TIMEOUT_MINUTES,
                SystemConfigService.DEFAULT_TDB2_BULK_LOAD_TIMEOUT_MINUTES);
    }

    /** 读取 tdb2.tdbloader 输出停滞阈值（分钟，系统配置 tdb2.bulk-load.stall-timeout-minutes，缺省 60）。 */
    private long bulkLoadStallTimeoutMinutes() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_BULK_LOAD_STALL_TIMEOUT_MINUTES;
        }
        return systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_STALL_TIMEOUT_MINUTES,
                SystemConfigService.DEFAULT_TDB2_BULK_LOAD_STALL_TIMEOUT_MINUTES);
    }

    /** 读取 tdb2.tdbloader 装载器类型（系统配置 tdb2.bulk-load.loader，缺省 auto）。
     *  auto：启动前探测磁盘随机写能力自动选 phased/parallel；phased：回放一次一棵树、独占缓存与 IOPS，慢盘稳；
     *  parallel：无回放但三棵树抢 IOPS，慢盘散列索引退化更狠。非法值兜底回 auto。 */
    private String bulkLoadLoader() {
        String loader = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_LOADER
                : systemConfigService.getString(SystemConfigService.KEY_TDB2_BULK_LOAD_LOADER,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_LOADER);
        if (loader == null || loader.isBlank()) {
            loader = SystemConfigService.DEFAULT_TDB2_BULK_LOAD_LOADER;
        }
        String v = loader.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (v) {
            case "auto", "basic", "phased", "sequential", "parallel", "light" -> v;
            default -> SystemConfigService.DEFAULT_TDB2_BULK_LOAD_LOADER;
        };
    }

    /** 读取磁盘快慢盘探测阈值（等效 IOPS，系统配置 tdb2.bulk-load.iops-threshold，缺省 15000）。
     *  本探测带 fsync（非 fio 的 O_DIRECT 口径），数值偏小；低于阈值判慢盘选 phased、高于判快盘选 parallel。 */
    private long bulkLoadIopsThreshold() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_BULK_LOAD_IOPS_THRESHOLD;
        }
        return systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_IOPS_THRESHOLD,
                SystemConfigService.DEFAULT_TDB2_BULK_LOAD_IOPS_THRESHOLD);
    }

    /** 探测 TDB2 数据目录所在盘的随机写能力：随机写 512 个 8KB 块 + 每 32 块 fsync，算等效 IOPS。
     *  返回 true=快盘（可用 parallel），false=慢盘（用 phased）。探测失败一律回 phased（安全侧）。 */
    private boolean isFastDisk(java.nio.file.Path dir) {
        java.nio.file.Path probe = null;
        try {
            probe = java.nio.file.Files.createTempFile(dir, ".tdbloader-io-probe-", ".tmp");
            final int BLOCK = 8192;
            final int WRITES = 512;
            final int FSYNC_EVERY = 32;
            final long FILE_SIZE = 64L * 1024 * 1024;
            byte[] buf = new byte[BLOCK];
            java.util.Random rnd = new java.util.Random(20261129L);
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                    probe, java.nio.file.StandardOpenOption.WRITE)) {
                ch.truncate(FILE_SIZE);
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf);
                long start = System.nanoTime();
                for (int i = 0; i < WRITES; i++) {
                    long off = ((rnd.nextLong() & Long.MAX_VALUE) % (FILE_SIZE / BLOCK)) * BLOCK;
                    ch.position(off);
                    bb.clear();
                    ch.write(bb);
                    if ((i + 1) % FSYNC_EVERY == 0) {
                        ch.force(false);
                    }
                }
                long ms = Math.max(1, (System.nanoTime() - start) / 1_000_000);
                long iops = WRITES * 1000L / ms;
                long threshold = bulkLoadIopsThreshold();
                boolean fast = iops >= threshold;
                log.info("[TDB2批量装载] 磁盘随机写探测: {} 写 / {}ms ≈ {} IOPS（阈值 {}）→ {}",
                        WRITES, ms, iops, threshold, fast ? "快盘" : "慢盘");
                return fast;
            }
        } catch (Exception e) {
            log.warn("[TDB2批量装载] 磁盘探测失败，auto 回退 phased: {}", e.getMessage());
            return false;
        } finally {
            if (probe != null) {
                try { java.nio.file.Files.deleteIfExists(probe); } catch (Exception ignored) {}
            }
        }
    }

    /** 读取节点级批量装载并发上限（系统配置 tdb2.bulk-load.max-concurrent，默认 2，clamp [1,8]）。 */
    private int bulkLoadMaxConcurrent() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_MAX_CONCURRENT
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_MAX_CONCURRENT,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_MAX_CONCURRENT);
        return Math.max(1, Math.min(8, v));
    }

    /** 读取小任务车道堆上限（GB，系统配置 tdb2.bulk-load.small-job-heap-gb，默认 4，clamp [2,64]）。 */
    private int bulkLoadSmallJobHeapGb() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_SMALL_JOB_HEAP_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_SMALL_JOB_HEAP_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_SMALL_JOB_HEAP_GB);
        return Math.max(BULK_LOAD_MIN_HEAP_GB, Math.min(64, v));
    }

    /** 读取节点级装载堆预算（GB，系统配置 tdb2.bulk-load.node-budget-gb，默认 0=自动，clamp [0,256]）。 */
    private int bulkLoadNodeBudgetGb() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_NODE_BUDGET_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_NODE_BUDGET_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_NODE_BUDGET_GB);
        return Math.max(0, Math.min(256, v));
    }

    /** 读取自动预算时预留给主进程+OS 的内存（GB，默认 0=自动：主进程最大堆 + max(3G, 容器上限×12.5%)，clamp [0,128]）。 */
    private int bulkLoadMemoryReserveGb() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_MEMORY_RESERVE_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_MEMORY_RESERVE_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_MEMORY_RESERVE_GB);
        return Math.max(0, Math.min(128, v));
    }

    /** 读取显式节点预算下「并发生成/compact 预留」（GB，默认 0=自动=max(3G, 容器上限×12.5%)，clamp [0,128]）。
     *  仅作用于 node-budget-gb：自动预算路径已内置同一口径的预留，不重复扣减。
     *  0=自动不可关闭；要尽量少留可设 1。 */
    private int bulkLoadGenReserveGb() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_GEN_RESERVE_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_GEN_RESERVE_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_GEN_RESERVE_GB);
        v = Math.max(0, Math.min(128, v));
        if (v > 0) {
            return v;
        }
        long bytes = ContainerMemory.childReserveBytes();
        return (int) Math.max(1L, (bytes + (1L << 30) - 1) / (1L << 30));
    }

    /**
     * 单次装载期望堆（GB）：
     * <ol>
     *   <li>{@code heap-gb>0}：显式固定（并发时仍受节点预算上限约束）；</li>
     *   <li>{@code node-budget-gb>0}：min(cgroup 上限, 节点预算 − 并发生成/compact 预留 gen-reserve-gb)——
     *       大内存机器可把内存尽量分给装载，同时给并发生成留出内存；</li>
     *   <li>{@code memory-reserve-gb>0}：min(cgroup 上限, (MemAvailable − 预留)/G)；</li>
     *   <li>否则沿用原自动推导（cgroup 上限与 MemAvailable−主进程最大堆−max(3G,容器上限×12.5%) 取小）。</li>
     * </ol>
     */
    private int bulkLoadWantedHeapGb() {
        int configured = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_HEAP_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_HEAP_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_HEAP_GB);
        if (configured > 0) {
            // 显式上限也不能超过容器单进程安全堆（cap×3/4−2）：容器 memory limit 小于宿主机时，
            // MemAvailable 口径可能给出更大的值，-Xmx 一旦超过 cgroup 上限会被内核直接 OOM 杀掉。
            // 容器未设置 memory limit（memory.max=max）时不额外限制，交由节点预算/MemAvailable 兜底。
            if (ContainerMemory.limitBytes() > 0) {
                return Math.min(configured, ContainerMemory.cgroupDerivedHeapGb());
            }
            return configured;
        }
        int cgroupMax = ContainerMemory.cgroupDerivedHeapGb();
        int nodeBudget = bulkLoadNodeBudgetGb();
        if (nodeBudget > 0) {
            // 从节点预算里扣掉并发生成/compact 预留，避免装载器把内存吃光、生成任务 OOM
            long effective = Math.max(BULK_LOAD_MIN_HEAP_GB, nodeBudget - bulkLoadGenReserveGb());
            return (int) Math.max(BULK_LOAD_MIN_HEAP_GB, Math.min(cgroupMax, effective));
        }
        int reserveGb = bulkLoadMemoryReserveGb();
        if (reserveGb > 0) {
            long avail = ContainerMemory.availableBytes();
            if (avail > 0) {
                long gb = (avail - reserveGb * (1L << 30)) / (1L << 30);
                return (int) Math.max(BULK_LOAD_MIN_HEAP_GB, Math.min(cgroupMax, gb));
            }
        }
        return bulkLoadHeapGb();
    }

    /** 采样节点可分配给装载子进程的堆预算（GB）：
     *  node-budget-gb&gt;0 时直接使用；否则 MemAvailable − 预留（memory-reserve-gb，0=主进程最大堆+max(3G,容器上限×12.5%)）。
     *  返回原始值（可能 ≤0，由准入逻辑决定排队还是按下限启动）；读不到 MemAvailable 时回退单次期望堆。 */
    private long sampleNodeHeapBudgetGb() {
        return nodeHeapBudgetGb(true);
    }

    /** 节点可分配装载堆预算；verbose=false 供配置页只读估算，不打装载日志。 */
    private long nodeHeapBudgetGb(boolean verbose) {
        int nodeBudget = bulkLoadNodeBudgetGb();
        if (nodeBudget > 0) {
            int genReserve = bulkLoadGenReserveGb();
            long effective = Math.max(0, nodeBudget - genReserve);
            if (verbose) {
                log.info("[TDB2批量装载] 节点堆预算：node-budget={}G − 并发生成预留 {}G = {}G（cgroup 上限 {}G）",
                        nodeBudget, genReserve, effective, ContainerMemory.cgroupDerivedHeapGb());
            }
            return effective;
        }
        long avail = ContainerMemory.availableBytes();
        if (avail <= 0) {
            return Math.max(BULK_LOAD_MIN_HEAP_GB, bulkLoadWantedHeapGb());
        }
        int reserveGb = bulkLoadMemoryReserveGb();
        long reserveBytes = reserveGb > 0
                ? reserveGb * (1L << 30)
                : Runtime.getRuntime().maxMemory() + ContainerMemory.childReserveBytes();
        long budget = avail - reserveBytes;
        if (verbose) {
            log.info("[TDB2批量装载] 节点堆预算：MemAvailable {}G − 预留 {}G = {}G（reserve-gb={}）",
                    avail / (1L << 30), reserveBytes / (1L << 30), budget / (1L << 30),
                    reserveGb > 0 ? reserveGb + "G" : "auto(主进程最大堆+max(3G,容器上限×12.5%))");
        }
        return budget / (1L << 30);
    }

    /** 一次批量装载占用的槽位与堆预留，close 时释放。 */
    private final class BulkLoadLease implements AutoCloseable {
        private final int heapGb;
        private final boolean smallLane;

        private BulkLoadLease(int heapGb, boolean smallLane) {
            this.heapGb = heapGb;
            this.smallLane = smallLane;
        }

        private int heapGb() {
            return heapGb;
        }

        @Override
        public void close() {
            releaseBulkLoadLease(this);
        }
    }

    /**
     * 获取一次批量装载的槽位与堆预留（阻塞，可取消）。
     *
     * <p>节点级调度：大任务车道 1 个；小任务车道 {@code max-concurrent−1} 个。
     * 堆从节点预算中预留——大任务可拿剩余预算，小任务另受 {@code small-job-heap-gb} 上限约束；
     * 预算/槽位不足时排队等待（可被用户取消），不会各自按 MemAvailable 抢导致超卖。</p>
     */
    private BulkLoadLease acquireBulkLoadLease(long triples, BooleanSupplier cancelled,
                                               BiConsumer<String, String> logSink) {
        final int maxConc = bulkLoadMaxConcurrent();
        final int smallCap = bulkLoadSmallJobHeapGb();
        final int want = bulkLoadWantedHeapGb();
        long estBasic = estimateBasicLoaderHeapGb(triples);
        boolean small = estBasic > 0 && estBasic <= smallCap;
        String jobDesc = "三元组 " + (triples > 0 ? String.format("%,d", triples) : "未知")
                + (estBasic > 0 ? "，basic 估算 ~" + estBasic + "G" : "");
        boolean logged = false;
        synchronized (bulkLoadGateLock) {
            while (true) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    throw new CancellationException("任务已取消");
                }
                int active = bulkLoadBigActive + bulkLoadSmallActive;
                if (active == 0 || bulkLoadBudgetSnapshotGb < 0) {
                    // 空闲时重新采样：上一批结束/内存释放后应重新看 MemAvailable
                    bulkLoadBudgetSnapshotGb = sampleNodeHeapBudgetGb();
                }
                int smallSlots = Math.max(0, maxConc - 1);
                boolean bigFree = bulkLoadBigActive == 0;
                boolean smallFree = bulkLoadSmallActive < smallSlots;
                boolean laneSmall;
                boolean laneFree;
                if (small && smallFree) {
                    laneSmall = true;
                    laneFree = true;
                } else if (bigFree) {
                    // 小任务在大车道空时也可借道；max-concurrent=1 时这是唯一通道
                    laneSmall = false;
                    laneFree = true;
                } else {
                    laneSmall = false;
                    laneFree = false;
                }
                if (laneFree) {
                    long remaining = Math.max(0, bulkLoadBudgetSnapshotGb - bulkLoadReservedGb);
                    // 大任务给「小任务车道」预留 smallSlots × smallCap，避免大任务把预算吃光、
                    // 小任务永远得不到并行机会（两条车道的核心语义）
                    long reserveForSmall = small ? 0L : (long) smallSlots * smallCap;
                    long usable = Math.max(0, remaining - reserveForSmall);
                    int cap = small ? Math.min(want, smallCap) : want;
                    int grant = (int) Math.max(0, Math.min(cap, usable));
                    if (grant < BULK_LOAD_MIN_HEAP_GB && active == 0) {
                        // 空闲且预算仍不足：按下限启动（否则永远等不到），并告警
                        grant = BULK_LOAD_MIN_HEAP_GB;
                        String warn = "节点内存预算不足（预算 " + bulkLoadBudgetSnapshotGb + "G），按下限 " + grant
                                + "G 启动，装载可能变慢；建议释放/扩容内存或减小单次数据量";
                        log.warn("[TDB2批量装载] {}", warn);
                        if (logSink != null) {
                            logSink.accept("warn", warn);
                        }
                    }
                    if (grant >= BULK_LOAD_MIN_HEAP_GB) {
                        if (laneSmall) {
                            bulkLoadSmallActive++;
                        } else {
                            bulkLoadBigActive++;
                        }
                        bulkLoadReservedGb += grant;
                        String msg = "装载槽位：-Xmx" + grant + "g（" + (laneSmall ? "小任务车道" : "大任务车道")
                                + "），并发 " + (bulkLoadBigActive + bulkLoadSmallActive) + "/" + maxConc
                                + "，节点预算 " + bulkLoadBudgetSnapshotGb + "G，已预留 " + bulkLoadReservedGb + "G；" + jobDesc;
                        log.info("[TDB2批量装载] {}", msg);
                        if (logSink != null) {
                            // "processing" 是约定：让上游把作业状态从 queued 恢复为处理中
                            logSink.accept("processing", msg);
                        }
                        return new BulkLoadLease(grant, laneSmall);
                    }
                }
                if (!logged) {
                    String why = !laneFree
                            ? ("并发已满（大车道 1、小车道 " + smallSlots + "）")
                            : ("内存预算不足（剩余 " + Math.max(0, bulkLoadBudgetSnapshotGb - bulkLoadReservedGb)
                                    + "G < " + BULK_LOAD_MIN_HEAP_GB + "G）");
                    String msg = "排队等待装载槽位：" + why + "；" + jobDesc;
                    log.info("[TDB2批量装载] {}", msg);
                    if (logSink != null) {
                        // "queued" 是约定：上游把作业状态置为 queued，前端展示排队原因
                        logSink.accept("queued", msg);
                    }
                    logged = true;
                }
                try {
                    bulkLoadGateLock.wait(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new BusinessException("等待装载槽位被中断");
                }
            }
        }
    }

    /** 释放装载槽位与堆预留；全部装载结束后重置预算快照，下次按最新 MemAvailable 重新采样。 */
    private void releaseBulkLoadLease(BulkLoadLease lease) {
        if (lease == null) {
            return;
        }
        synchronized (bulkLoadGateLock) {
            if (lease.smallLane) {
                bulkLoadSmallActive = Math.max(0, bulkLoadSmallActive - 1);
            } else {
                bulkLoadBigActive = Math.max(0, bulkLoadBigActive - 1);
            }
            bulkLoadReservedGb = Math.max(0, bulkLoadReservedGb - lease.heapGb);
            if (bulkLoadBigActive + bulkLoadSmallActive == 0) {
                bulkLoadReservedGb = 0;
                bulkLoadBudgetSnapshotGb = -1;
            }
            bulkLoadGateLock.notifyAll();
        }
    }

    /** 同租户装载锁：同一 TDB2 目录同时只能有一个 tdbloader。 */
    private ReentrantLock tenantBulkLoadLock(String tenantId) {
        return tenantBulkLoadLocks.computeIfAbsent(tenantId, k -> new ReentrantLock(true));
    }

    /** 获取同租户装载锁；等待期间检测取消，避免用户点停止后线程仍被同租户装载占用数小时。 */
    private void awaitTenantBulkLoadLock(ReentrantLock lock, String tenantId, BooleanSupplier cancelled,
                                         BiConsumer<String, String> logSink) {
        boolean logged = false;
        while (true) {
            try {
                if (lock.tryLock(1, TimeUnit.SECONDS)) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BusinessException("等待同租户装载锁被中断");
            }
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new CancellationException("任务已取消");
            }
            if (!logged) {
                String msg = "同租户已有装载在执行，排队等待该租户的装载锁（TDB2 单写者）";
                log.info("[TDB2批量装载] 租户 {} {}", tenantId, msg);
                if (logSink != null) {
                    logSink.accept("queued", msg);
                }
                logged = true;
            }
        }
    }

    /** 读取 auto 选 basic 的经验堆系数（字节/三元组，系统配置 tdb2.bulk-load.basic-bytes-per-triple，默认 128，clamp [64,256]）。 */
    private int bulkLoadBasicBytesPerTriple() {
        int v = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_BASIC_BYTES_PER_TRIPLE
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_BASIC_BYTES_PER_TRIPLE,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_BASIC_BYTES_PER_TRIPLE);
        return Math.max(64, Math.min(256, v));
    }

    /**
     * 系统配置页展示用：批量装载各「0=自动」参数在当前宿主机/容器下的估算值。
     *
     * <p>只做只读估算（页面加载时快照），真正装载时仍会重新按当时的内存与配置计算；
     * 目的是让运维看到 0 背后大概是多少，而不是一个黑盒。</p>
     */
    public java.util.Map<String, Object> getBulkLoadAutoHints() {
        long gib = 1L << 30;
        long limit = ContainerMemory.limitBytes();
        long avail = ContainerMemory.availableBytes();
        long mainMax = Runtime.getRuntime().maxMemory();
        long childReserve = ContainerMemory.childReserveBytes();
        long autoReserve = mainMax + childReserve;
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        if (limit > 0) {
            m.put("containerLimitGb", limit / gib);
        }
        m.put("cgroupMaxHeapGb", ContainerMemory.cgroupDerivedHeapGb());
        if (avail > 0) {
            m.put("memAvailableGb", avail / gib);
        }
        m.put("mainHeapMaxGb", mainMax / gib);
        m.put("autoSingleLoadHeapGb", ContainerMemory.deriveChildHeapGb());
        // 当前配置下真正会下发的单次堆上限（heap-gb 显式但受容器上限封顶 / node-budget 扣预留 / 自动），供页面显示“生效上限”
        m.put("effectiveSingleLoadHeapGb", bulkLoadWantedHeapGb());
        // 空闲时「大任务车道」实际可授予的堆：还要再扣掉给小任务车道预留的 smallSlots × small-job-heap-gb。
        // 装载日志里的 -Xmx 取的是本值，页面只显示 effectiveSingleLoadHeapGb 会让人误以为配置 40G 就能用 40G。
        int smallSlots = Math.max(0, bulkLoadMaxConcurrent() - 1);
        long usableForGrant = Math.max(0L, nodeHeapBudgetGb(false)
                - (long) smallSlots * bulkLoadSmallJobHeapGb());
        m.put("estimatedGrantGb", Math.max(0L, Math.min(bulkLoadWantedHeapGb(), usableForGrant)));
        m.put("autoGenReserveGb", (childReserve + gib - 1) / gib);
        m.put("autoMemoryReserveGb", (autoReserve + gib - 1) / gib);
        long autoNodeBudget = avail > 0
                ? Math.max(0L, (avail - autoReserve) / gib)
                : ContainerMemory.deriveChildHeapGb();
        m.put("autoNodeBudgetGb", autoNodeBudget);
        m.put("basicBytesPerTriple", bulkLoadBasicBytesPerTriple());
        return m;
    }

    /**
     * 估算 basic 装载器所需堆（GB）：按三元组数 × 配置的经验系数（默认 128 B）向上取整。
     * 三元组数未知（≤0）时返回 -1，表示不做 basic 判断。
     * 系数调低会更积极选 basic；堆不足时由 basic OOM 自动回退 phased 兜底。
     */
    private long estimateBasicLoaderHeapGb(long triples) {
        if (triples <= 0) {
            return -1L;
        }
        long bytes = triples * bulkLoadBasicBytesPerTriple();
        return (bytes + (1L << 30) - 1) / (1L << 30);
    }

    /**
     * 解析最终 loader：
     * <ol>
     *   <li>非 auto 直接返回（显式配置优先；显式 basic 但堆不足时仅告警，不擅自改配置）；</li>
     *   <li>auto：内存足够装下 basic 的内存排序时优先 basic——内存排序 + 顺序建索引，
     *       不受慢盘随机写 IOPS 折磨，是最快的装载器；</li>
     *   <li>否则退回按磁盘探测：快盘 parallel、慢盘 phased。</li>
     * </ol>
     */
    private String resolveLoader(java.nio.file.Path tenantDir, long triples, int heapGb,
                                 BiConsumer<String, String> logSink) {
        String loader = bulkLoadLoader();
        long basicNeedGb = estimateBasicLoaderHeapGb(triples);
        boolean basicFeasible = basicNeedGb > 0 && heapGb >= basicNeedGb;
        String heapDesc = "-Xmx" + heapGb + "g";
        String needDesc = basicNeedGb > 0 ? ("basic 估算需堆 ~" + basicNeedGb + "G") : "三元组数未知，不做 basic 判断";

        if (!"auto".equals(loader)) {
            if ("basic".equals(loader) && basicNeedGb > 0 && heapGb < basicNeedGb) {
                String warn = "显式选择 basic，但本次堆 " + heapDesc + " < " + needDesc + "，内存排序可能 OOM；"
                        + "建议调大 tdb2.bulk-load.heap-gb 或改回 auto";
                log.warn("[TDB2批量装载] {}", warn);
                if (logSink != null) {
                    logSink.accept("warn", warn);
                }
            }
            return loader;
        }

        if (basicFeasible) {
            String msg = "auto 装载器判断：三元组 " + String.format("%,d", triples) + "，" + needDesc
                    + "，本次 " + heapDesc + " → 选择 basic（内存排序 + 顺序建索引，不受随机写 IOPS 拖累，最快）";
            log.info("[TDB2批量装载] {}", msg);
            if (logSink != null) {
                logSink.accept("info", msg);
            }
            return "basic";
        }

        loader = isFastDisk(tenantDir) ? "parallel" : "phased";
        String msg = "auto 装载器判断：三元组 " + String.format("%,d", triples) + "，" + needDesc
                + "，本次 " + heapDesc + "（不足）→ 按磁盘探测选择 " + loader;
        log.info("[TDB2批量装载] {}", msg);
        if (logSink != null) {
            logSink.accept("info", msg);
        }
        return loader;
    }

    /** 读取 tdb2.tdbloader 子进程最大堆（GB，系统配置 tdb2.bulk-load.heap-gb）。
     *  0/缺省 = 按「容器 cgroup 上限」与「当前 MemAvailable」双重约束自动推导（见 {@link ContainerMemory#deriveChildHeapGb()}）；
     *  &gt;0 = 显式固定。最终以 -Xmx 追加在 jvm-args 之后（JVM 以最后一个 -Xmx 为准）。 */
    private int bulkLoadHeapGb() {
        int configured = systemConfigService == null
                ? SystemConfigService.DEFAULT_TDB2_BULK_LOAD_HEAP_GB
                : systemConfigService.getInt(SystemConfigService.KEY_TDB2_BULK_LOAD_HEAP_GB,
                        SystemConfigService.DEFAULT_TDB2_BULK_LOAD_HEAP_GB);
        if (configured > 0) {
            log.info("[TDB2批量装载] heap-gb 显式配置 → -Xmx{}g", configured);
            return configured;
        }
        // 自动推导同时受 cgroup 上限与当前 MemAvailable 约束：容器上限可能大于宿主机物理内存
        // （同机还有 Doris/GitLab/K8s 等），只看上限会把 20G+ 堆压到宿主机上，导致全局内存回收、页面转圈。
        int autoGb = ContainerMemory.deriveChildHeapGb();
        log.info("[TDB2批量装载] heap-gb=0 自动推导 → -Xmx{}g（容器上限 {}，当前 MemAvailable {}，主进程 Xmx {}，预留 {}）",
                autoGb,
                formatSize(ContainerMemory.limitBytes()),
                formatSize(ContainerMemory.availableBytes()),
                formatSize(Runtime.getRuntime().maxMemory()),
                formatSize(ContainerMemory.childReserveBytes()));
        if (autoGb <= 2) {
            log.warn("[TDB2批量装载] 宿主机可用内存紧张，子进程堆已压到下限 -Xmx{}g：装载会更多走磁盘排序（明显变慢）。"
                    + "如条件允许，请先释放内存或扩容；确需固定大堆可显式配置 tdb2.bulk-load.heap-gb", autoGb);
        }
        return autoGb;
    }

    /** 按本次子进程堆大小收缩 TDB2 块缓存，返回 {读缓存块数, 写缓存块数}。
     *  块缓存对象驻留 Java 堆内（每块 8KB），配置的 15 万+7.5 万块≈1.8G；堆只有 2~4G 时若全量下发，
     *  缓存会把装载器工作内存挤光。缓存预算上限取堆的 30%，超出部分等比收缩。 */
    private int[] effectiveBlockCacheSizes(int heapGb) {
        int read = Math.max(0, bulkLoadBlockReadCacheSize);
        int write = Math.max(0, bulkLoadBlockWriteCacheSize);
        long configuredBlocks = (long) read + write;
        if (configuredBlocks <= 0 || heapGb <= 0) {
            return new int[]{read, write};
        }
        long budgetBytes = (long) (heapGb * (double) (1024L * 1024L * 1024L) * BULK_LOAD_CACHE_HEAP_RATIO);
        long configuredBytes = configuredBlocks * TDB2_BLOCK_BYTES;
        if (configuredBytes <= budgetBytes) {
            return new int[]{read, write};
        }
        double ratio = (double) budgetBytes / configuredBytes;
        int scaledRead = (int) Math.round(read * ratio);
        int scaledWrite = (int) Math.round(write * ratio);
        log.info("[TDB2批量装载] 堆 -Xmx{}g 较小，块缓存按 {}% 收缩：读 {}→{} 块，写 {}→{} 块（≈{}）",
                heapGb, Math.round(ratio * 100), read, scaledRead, write, scaledWrite,
                formatSize((scaledRead + scaledWrite) * TDB2_BLOCK_BYTES));
        return new int[]{scaledRead, scaledWrite};
    }

    /**
     * 用 tdb2.tdbloader 子进程把超大 TTL 文件批量装载进 TDB2 命名图（追加进已存在的库、保留其它命名图；装载器类型由 tdb2.bulk-load.loader 决定，默认 auto）。
     * 流程：覆盖模式先在线清空旧图 → skolem 化 + 字面量规范化 + 计数（写 NT 临时文件）→ 暂停仅目标租户 → 子进程装载 → 放行该租户。
     * 与流式路径相比，去掉了逐条 Graph.add + 每批 commit 的增量索引合并（TDB2 增量写越写越慢的根因），
     * 改为排序 + 自底向上建索引，一次性构建。
     *
     * <p>隔离：tdbloader 是离线独占工具，装载期间经 {@link Tdb2TenantManager#trySuspendTenant(String)} 仅暂停<b>目标租户</b>
     * （关闭该租户 Dataset + 定向 expel 连接释放文件锁），其它租户不受影响、继续正常读写；装载结束后该租户懒加载重开。</p>
     */
    private TtlLoadStats loadTtlFileIntoTdb2Bulk(String tenantId, java.nio.file.Path ttlFile, String graphUri,
                                                 boolean overwrite, BiConsumer<String, String> logSink,
                                                 boolean countDistinctInstances, BooleanSupplier cancelled) {
        // 磁盘预检（有输入文件，可提前估算）：tdbloader 需在装载窗口内同时存在「skolem 化 NT 临时文件（≈ 2× 输入）+ 新 Data-NNNN 索引段（≈ 3× 输入）」，
        // 故按 输入 × 5 + 固定余量 估算所需空间；可用空间不足则提前终止，避免跑到一半写满盘拖垮 Postgres 等其它服务。
        long inputBytes;
        try {
            inputBytes = java.nio.file.Files.size(ttlFile);
        } catch (java.io.IOException e) {
            throw new BusinessException("TTL文件加载到TDB2失败: " + e.getMessage());
        }
        long requiredBytes = inputBytes * 5 + BULK_LOAD_DISK_MARGIN_BYTES;
        long usable = usableSpaceOf(ttlFile);
        if (usable > 0 && usable < requiredBytes) {
            String msg = "磁盘空间不足，已终止加载：预计需要额外空间约 " + formatSize(requiredBytes)
                    + "（临时 NT 文件约 " + formatSize(inputBytes * 2) + " + 新索引段约 " + formatSize(inputBytes * 3) + "），"
                    + "当前剩余 " + formatSize(usable) + "，请清理磁盘后重试";
            log.error("[TDB2批量装载] {}", msg);
            if (logSink != null) {
                logSink.accept("error", msg);
            }
            throw new BusinessException(msg);
        }
        markBulkLoadActive(tenantId);
        try {
            return loadTriplesIntoTdb2BulkCore(tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled, false,
                sink -> {
                    try (java.io.InputStream in = java.nio.file.Files.newInputStream(ttlFile)) {
                        RDFParser.create().source(in).lang(Lang.TURTLE).checking(false).parse(sink);
                    } catch (java.io.IOException e) {
                        throw new BusinessException("TTL文件加载到TDB2失败: " + e.getMessage());
                    }
                });
        } finally {
            markBulkLoadInactive(tenantId);
        }
    }

    /**
     * 直接执行器批量装载入口：source 逐条产出三元组喂入 sink（同 {@link #loadTriplesIntoTdb2WithStats}），
     * 但先落一份 skolem 化 NT 临时文件、再走 tdbloader 批量装载（替代流式逐条写）。供档3（一步到位/直接执行器）大库加载复用。
     */
    public TtlLoadStats loadTriplesIntoTdb2BulkWithStats(String tenantId, String graphUri, boolean overwrite,
                                                         BiConsumer<String, String> logSink, boolean countDistinctInstances,
                                                         BooleanSupplier cancelled,
                                                         java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source) {
        markBulkLoadActive(tenantId);
        try {
            return loadTriplesIntoTdb2BulkCore(tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled, true, source);
        } finally {
            markBulkLoadInactive(tenantId);
        }
    }

    /**
     * 批量装载核心：装载前取消检查 → 覆盖清旧图 → 落 skolem 化 NT 临时文件（含计数）→ 磁盘后检（据实际 NT 大小）→ 再次取消检查 →
     * 暂停仅目标租户 → tdbloader → 放行。source 负责把三元组喂进 sink（文件解析 或 直接执行器 emit）。
     */
    private TtlLoadStats loadTriplesIntoTdb2BulkCore(String tenantId, String graphUri, boolean overwrite,
                                                     BiConsumer<String, String> logSink, boolean countDistinctInstances,
                                                     BooleanSupplier cancelled, boolean clearSchemaOnAppend,
                                                     java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source) {
        // 装载前取消检查：入口即检查，避免排队/预处理期间用户已点「停止」仍继续执行
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new CancellationException("任务已取消");
        }

        // 索引兼容性前置校验：非 6 索引库的 tdbloader 会在装载完数据后才报 No such index；
        // 必须在「覆盖清旧图 / 生成 NT 临时文件」之前拦截，避免白清数据、白跑预处理。
        tenantManager.assertBulkLoadCompatible(tenantId);

        // 0. 覆盖模式：先清空旧图。tdbloader 是追加语义，不清会把新旧数据叠加。
        //    后台删旧图已改为「分批让出写线程 + 装载期间暂停」，不再需要装载入口取消它。
        if (overwrite) {
            tenantManager.submitWrite(tenantId, () -> {
                Dataset ds = tenantManager.getDataset(tenantId);
                DatasetGraph dsg = ds.asDatasetGraph();
                Node graphNode = (graphUri != null && !graphUri.isBlank()) ? NodeFactory.createURI(graphUri) : null;
                long cleared = clearGraphBatched(ds, dsg, graphNode, resolveWriteBatchSize(), logSink, null);
                if (logSink != null) logSink.accept("info", "覆盖模式：已分批清空旧图 " + cleared + " 条");
                return null;
            }, deleteWriteTimeout());
        }

        // 0.1 append + 直接执行器：清旧 schema/规则。直接执行器 header 的 SWRL rdf:List 空白节点每次 ID 非确定、
        //     不能像文件路径那样靠 skolem 化去重（顺序非确定 → skolem IRI 不稳定），与流式直接执行器的
        //     clearSchemaOnAppend 同语义，保证 schema 幂等覆盖、实例增量追加。
        if (!overwrite && clearSchemaOnAppend) {
            if (logSink != null) {
                logSink.accept("info", "开始清理旧 schema/规则（幂等覆盖）...");
            }
            clearSchemaBatched(tenantId, graphUri, logSink);
        }

        // 1. 落 skolem 化 + 字面量规范化 + 计数的临时文件（带目标图名时写 N-Quads，图名随第四项携带；无图名时才写 N-Triples），
        //    blank node 稳定化使 append 重复装载可被 TDB2 集合去重，
        //    避免本体 header 的 SWRL rdf:List 每次装载分配新 ID 导致规则重复/错乱——历史 append 碰撞根因）。
        java.nio.file.Path tempDir = tenantManager.getBasePath();
        try {
            java.nio.file.Files.createDirectories(tempDir);
        } catch (java.io.IOException e) {
            throw new BusinessException("创建批量装载临时目录失败: " + e.getMessage());
        }
        // 临时文件带图名时写 N-Quads（.nq），tdbloader 直接按第四项落图；无图名时才用 N-Triples（.nt）
        java.nio.file.Path skolemFile;
        try {
            String suffix = (graphUri != null && !graphUri.isBlank()) ? ".nq" : ".nt";
            skolemFile = java.nio.file.Files.createTempFile(tempDir, "skolem-", suffix);
        } catch (java.io.IOException e) {
            throw new BusinessException("创建批量装载临时文件失败: " + e.getMessage());
        }
        TtlLoadStats stats;
        try {
            stats = skolemizeAndCount(skolemFile, graphUri, countDistinctInstances, cancelled, logSink, source);
        } catch (RuntimeException e) {
            deleteQuietly(skolemFile);
            throw e;
        }

        // 2. 磁盘后检：NT 临时文件已落盘，据其实际大小估算新索引段（≈ 2× NT）+ 余量，不足则提前终止（不进入昂贵的建索引）。
        long ntBytes;
        try {
            ntBytes = java.nio.file.Files.size(skolemFile);
        } catch (java.io.IOException e) {
            deleteQuietly(skolemFile);
            throw new BusinessException("读取批量装载临时文件大小失败: " + e.getMessage());
        }
        long requiredBytes = ntBytes * 2 + BULK_LOAD_DISK_MARGIN_BYTES;
        long usable = usableSpaceOf(skolemFile);
        if (usable > 0 && usable < requiredBytes) {
            String msg = "磁盘空间不足，已终止加载：预计需要额外空间约 " + formatSize(requiredBytes)
                    + "（临时 NT 文件已占 " + formatSize(ntBytes) + " + 新索引段约 " + formatSize(ntBytes * 2) + "），"
                    + "当前剩余 " + formatSize(usable) + "，请清理磁盘后重试";
            deleteQuietly(skolemFile);
            log.error("[TDB2批量装载] {}", msg);
            if (logSink != null) {
                logSink.accept("error", msg);
            }
            throw new BusinessException(msg);
        }

        // 3. 装载前再次取消检查：预处理（写临时文件）期间用户可能已点「停止」，此时终止不进入静默/子进程
        if (cancelled != null && cancelled.getAsBoolean()) {
            deleteQuietly(skolemFile);
            throw new CancellationException("任务已取消");
        }

        // 4. 装载前记录图大小（净增口径）：覆盖模式已清空旧图 ≈ 0；增量模式为现有图三元组数。
        //    tdbloader 追加进库后集合去重，净增 = 装载后大小 - 装载前大小，供「增量无净增→跳过推理」复用。
        //    注意：Graph.size() 是全量遍历，超大图（235M 级）必须用装载口径的长超时；统计失败也只降级不失败任务。
        final long countTimeoutSeconds = bulkLoadCountTimeoutSeconds();
        long beforeSize = -1L;
        try {
            beforeSize = countGraphTriples(tenantId, graphUri, countTimeoutSeconds);
        } catch (RuntimeException e) {
            // 计数只是「净增/跳过推理」的辅助信息，不能阻断已经就绪的装载；按未知处理，装载后保守按装载条数估算净增
            String warn = "装载前图大小统计失败（" + e.getMessage() + "），净增将按装载条数估算";
            log.warn("[TDB2批量装载] {}", warn);
            if (logSink != null) logSink.accept("warn", warn);
        }

        // 5. 暂停「仅目标租户」→ 子进程 tdbloader（读清洗后的 NT）→ 放行该租户。
        //    只关目标租户自己的 Dataset + 定向 expel 连接释放文件锁，其它租户不受影响、继续正常读写。
        java.nio.file.Path tenantDir = tenantManager.getTenantPath(tenantId);
        log.info("[TDB2批量装载] 开始: loc={}, graph={}, file={} (预估 {} 条)", tenantDir, graphUri, skolemFile, stats.getTriples());
        if (logSink != null) {
            logSink.accept("info", "TDB2 批量装载开始（tdb2.tdbloader，预估 " + stats.getTriples() + " 条）...");
        }
        long start = System.currentTimeMillis();
        ReentrantLock tenantLock = tenantBulkLoadLock(tenantId);
        boolean tenantLocked = false;
        BulkLoadLease lease = null;
        try {
            // 同租户装载互斥：同一 TDB2 目录同时只能有一个 tdbloader（文件锁 + suspend/resume 交叉会重开 Dataset）
            awaitTenantBulkLoadLock(tenantLock, tenantId, cancelled, logSink);
            tenantLocked = true;
            // 节点级并发/内存准入：大任务车道 1 个 + 小任务车道 N−1 个；跨租户并行，预算不足排队（可取消）
            lease = acquireBulkLoadLease(stats.getTriples(), cancelled, logSink);
            start = System.currentTimeMillis(); // 「耗时」只统计实际装载（不含排队）
            // 新租户首次装载前写入 tdb.cfg（quad 索引集合）；已有库保持原配置
            tenantManager.ensureStoreParams(tenantId);
            // 与 compact/备份等其它离线任务互斥：对方正在独占该租户时等待其释放（可取消），绝不与其并发
            suspendTenantForBulkLoad(tenantId, cancelled, logSink);
            try {
                runTdbloader(tenantDir, skolemFile, stats.getTriples(), lease.heapGb(), cancelled, logSink);
            } finally {
                tenantManager.resumeTenant(tenantId);
            }
        } finally {
            deleteQuietly(skolemFile);
            if (lease != null) {
                releaseBulkLoadLease(lease);
            }
            if (tenantLocked) {
                // 不删锁表项：租户数有界，删除与 computeIfAbsent 并发会制造两把锁 → 同租户双装载
                tenantLock.unlock();
            }
        }
        // 5.1 装载后按原图名回读（只查图是否存在，不扫描）：图名若在 native 编码边界被改写
        //     （容器无 UTF-8 locale 时中文→?），数据会落到另一个图，必须显式报错，不能等用户查询时静默 0 命中。
        if (graphUri != null && !graphUri.isBlank() && stats.getTriples() > 0) {
            boolean present = true;
            try {
                present = tenantManager.submitWrite(tenantId, () -> {
                    Dataset ds = tenantManager.getDataset(tenantId);
                    ds.begin(ReadWrite.READ);
                    try {
                        return ds.containsNamedModel(graphUri);
                    } finally {
                        ds.end();
                    }
                }, deleteWriteTimeout());
            } catch (RuntimeException e) {
                // 校验本身失败（读超时/租户重开失败）只告警，不误判装载失败
                log.warn("[TDB2批量装载] 装载后命名图校验失败（忽略）: {}", e.getMessage());
            }
            if (!present) {
                String msg = "装载完成后未找到命名图 " + graphUri
                        + "（数据可能写入了被编码改写的图名，请检查容器 locale / UTF-8 支持）";
                log.error("[TDB2批量装载] {}", msg);
                if (logSink != null) logSink.accept("error", msg);
                // 不能按成功收尾：否则元数据切到新图、前端却查不到数据，把「写错图」伪装成 COMPLETED。
                throw new BusinessException(msg);
            }
        }
        long cost = System.currentTimeMillis() - start;
        long netAdd;
        boolean estimated = false;
        if (beforeSize <= 0L) {
            // 装载前目标图为空（覆盖换图的新图 / 首次装载）或大小未知：净增即装载条数。
            // 不再对新图做一次 O(n) 全量计数——235M 级扫描动辄数分钟，曾因 120s 超时把「装载已成功」误判为失败。
            // TDB2 集合去重只会让真实净增更小；本值唯一用途是「无净增→跳过推理」，高估只会多跑一次推理，不会漏推。
            netAdd = stats.getTriples();
            estimated = true;
        } else {
            try {
                long afterSize = countGraphTriples(tenantId, graphUri, countTimeoutSeconds);
                netAdd = Math.max(0L, afterSize - beforeSize);
            } catch (RuntimeException e) {
                // 同上：装载已完成，统计失败不得把任务判失败；按装载条数保守估算（>0 会触发推理，不会漏推）
                String warn = "装载后图大小统计失败（" + e.getMessage() + "），净增按装载条数估算";
                log.warn("[TDB2批量装载] {}", warn);
                if (logSink != null) logSink.accept("warn", warn);
                netAdd = stats.getTriples();
                estimated = true;
            }
        }
        log.info("[TDB2批量装载] 完成: 解析 {} 条, 净增 {}{} 条（装载前图大小 {}）, 耗时 {}ms",
                stats.getTriples(), estimated ? "≈" : "", netAdd,
                beforeSize < 0 ? "未知" : String.valueOf(beforeSize), cost);
        if (logSink != null) {
            logSink.accept("success", "TDB2 批量装载完成: 净增 " + (estimated ? "≈" : "") + netAdd
                    + " 条（解析 " + stats.getTriples() + " 条），耗时 " + (cost / 1000) + "s");
        }
        return new TtlLoadStats(netAdd, stats.getInstances(), stats.getClasses(),
                stats.getClassInstanceCounts(), stats.getPropertyFrequency());
    }

    /** 静默删除临时文件（失败仅记日志，不影响装载结果）。 */
    private void deleteQuietly(java.nio.file.Path p) {
        if (p == null) {
            return;
        }
        try {
            java.nio.file.Files.deleteIfExists(p);
        } catch (java.io.IOException e) {
            log.warn("[TDB2批量装载] 清理临时文件失败（忽略）: {} — {}", p, e.getMessage());
        }
    }

    /** 返回目录所在文件系统的可用空间（字节）；取不到时返回 -1（调用方据此跳过磁盘预检、放行）。 */
    private long usableSpaceOf(java.nio.file.Path p) {
        try {
            return java.nio.file.Files.getFileStore(p).getUsableSpace();
        } catch (java.io.IOException e) {
            return -1L;
        }
    }

    /** 字节数 → 人类可读（B/KB/MB/GB），供磁盘预检提示。 */
    private String formatSize(long bytes) {
        if (bytes < 0) {
            return "N/A";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format("%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format("%.1f MB", mb);
        }
        return String.format("%.2f GB", mb / 1024.0);
    }

    /**
     * 统计指定命名图的三元组数（O(n)），供批量装载前后算净增。走租户写线程上的 READ 事务，避免与装载写事务交叉。
     * 必须显式传超时：TDB2 的 {@code Graph.size()} 是全量 B+Tree 遍历，235M 三元组一次计数可达数分钟，
     * 绝不能套用删除口径的 120s——批量装载前后统计用装载总超时（见 {@link #bulkLoadCountTimeoutSeconds()}）。
     */
    private long countGraphTriples(String tenantId, String graphUri, long timeoutSeconds) {
        return tenantManager.submitWrite(tenantId, () -> {
            Dataset ds = tenantManager.getDataset(tenantId);
            ds.begin(ReadWrite.READ);
            try {
                DatasetGraph dsg = ds.asDatasetGraph();
                Node graphNode = (graphUri != null && !graphUri.isBlank()) ? NodeFactory.createURI(graphUri) : null;
                Graph g = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
                return (long) g.size();
            } finally {
                ds.end();
            }
        }, timeoutSeconds);
    }

    /**
     * 装载前后图大小统计的超时（秒）：复用 {@code tdb2.bulk-load.timeout-minutes}（装载总超时口径）。
     * 一次 O(n) 全图计数在 235M 级可达数分钟，删除口径的 120s 会误杀已成功的装载。
     */
    private long bulkLoadCountTimeoutSeconds() {
        return TimeUnit.MINUTES.toSeconds(Math.max(10, bulkLoadTimeoutMinutes()));
    }

    /**
     * 抢占租户的离线独占权（tdbloader 与 tdb2.tdbcompact/备份互斥）。
     *
     * <p>compact 正在压缩该租户、或备份处于全量静默期时，每 1s 重试、每 30s 打点，用户取消即退出。
     * 旧实现直接 {@code suspendTenant}：与 compact 并发时双方都能「暂停成功」，先结束的一方
     * {@code resumeTenant} 会提前清掉另一方的独占标记，装载/压缩在对方窗口内重开 Dataset 抢 tdb.lock，
     * 表现为写操作等锁超时或 tdbcompact 报 held by process。</p>
     *
     * <p>成功返回时租户 Dataset 已关闭，调用方负责 {@code resumeTenant} 放行。</p>
     */
    private void suspendTenantForBulkLoad(String tenantId, BooleanSupplier cancelled,
                                          BiConsumer<String, String> logSink) {
        long startAt = System.currentTimeMillis();
        long nextLogAt = startAt + 30_000L;
        while (tenantManager.isRestoring() || !tenantManager.trySuspendTenant(tenantId)) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new CancellationException("任务已取消");
            }
            long now = System.currentTimeMillis();
            if (now >= nextLogAt) {
                String msg = "等待其它离线任务（TDB2 compact/备份）释放租户，已等待 "
                        + ((now - startAt) / 1000) + "s ...";
                log.info("[TDB2批量装载] {}", msg);
                if (logSink != null) logSink.accept("info", msg);
                nextLogAt = now + 30_000L;
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("批量装载等待租户独占被中断");
            }
        }
    }

    /**
     * append 模式下清除旧 schema/规则三元组（SWRL 规则的 rdf:List 等），供直接执行器批量装载幂等覆盖使用。
     * 与 {@link #streamTriplesIntoDataset} 的 clearSchemaOnAppend 逻辑一致：按 schema 谓词走索引 + rdf:type 的 schema 类型声明。
     */
    private long clearSchemaBatched(String tenantId, String graphUri, BiConsumer<String, String> logSink) {
        // 带超时：单写线程可能被上一个未完成的写任务（如后台删旧图的 clearGraphBatched）长期霸占，
        // 无限等会让实例化永久卡在「清理旧 schema」阶段（进度 70% 不动）。超时快速失败，把根因暴露给用户。
        return tenantManager.submitWrite(tenantId, () -> {
            Dataset ds = tenantManager.getDataset(tenantId);
            DatasetGraph dsg = ds.asDatasetGraph();
            Node graphNode = (graphUri != null && !graphUri.isBlank()) ? NodeFactory.createURI(graphUri) : null;
            ds.begin(ReadWrite.WRITE);
            try {
                Graph g = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
                if (logSink != null) {
                    logSink.accept("info", "已获取写锁，扫描旧 schema/规则中...");
                }
                java.util.List<Triple> toRemove = new java.util.ArrayList<>();
                for (String predUri : SCHEMA_RULE_PREDICATES) {
                    Node pred = NodeFactory.createURI(predUri);
                    java.util.Iterator<Triple> it = g.find(Node.ANY, pred, Node.ANY);
                    while (it.hasNext()) toRemove.add(it.next());
                }
                java.util.Iterator<Triple> it = g.find(Node.ANY, RDF.type.asNode(), Node.ANY);
                while (it.hasNext()) {
                    Triple t = it.next();
                    Node obj = t.getObject();
                    if (obj.isURI() && SCHEMA_TYPE_OBJECTS.contains(obj.getURI())) toRemove.add(t);
                }
                for (Triple t : toRemove) g.delete(t);
                ds.commit();
                if (logSink != null) {
                    logSink.accept("info", "已清除旧 schema/规则 " + toRemove.size() + " 条（幂等覆盖）");
                }
                return (long) toRemove.size();
            } finally {
                quietAbortAndEnd(ds, "清旧schema");
            }
        }, deleteWriteTimeout());
    }

    /**
     * 把 source 产出的三元组做与流式 sink 完全一致的 skolem 化 + 小数/temporal 字面量规范化，并：
     * <ul>
     *   <li>把规范化后的三元组写成 N-Quads 临时文件（带 graphUri 时，图名放第四项，UTF-8 内容不依赖 locale）或 N-Triples（无图名时），供 tdbloader 读取；</li>
     *   <li>顺手统计总三元组数 + 业务实例数/类数/按类实例数 + 业务谓词频次（口径与 {@link #streamTriplesIntoDataset} 的 sink 一致）。</li>
     * </ul>
     * source 负责把三元组喂进 sink：文件路径用 RDFParser 解析文件，直接执行器用 emitDirectTriples 直接产出。
     * skolem 化让 blank node 映射为稳定 IRI（{@code SKOLEM_BNID_PREFIX + 首次出现序号}），与流式 sink 同映射，
     * 故 append 重复装载同一份数据时能被 TDB2 集合去重，本体 header 的 SWRL rdf:List 不会每次生成新 ID 导致规则重复/错乱。
     */
    private TtlLoadStats skolemizeAndCount(java.nio.file.Path skolemFile, String graphUri, boolean countDistinctInstances,
                                           BooleanSupplier cancelled, BiConsumer<String, String> logSink,
                                           java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source) {
        final java.util.concurrent.atomic.AtomicLong total = new java.util.concurrent.atomic.AtomicLong(0);
        final java.util.concurrent.atomic.AtomicLong instanceCount = new java.util.concurrent.atomic.AtomicLong(0);
        final java.util.Set<String> businessClasses = new java.util.HashSet<>();
        final java.util.Set<String> instanceSubjects = countDistinctInstances ? new java.util.HashSet<>() : null;
        final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> classCounts = new java.util.HashMap<>();
        final java.util.Map<String, java.util.Set<String>> classSubjects = countDistinctInstances ? new java.util.HashMap<>() : null;
        final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> propertyFreq = new java.util.HashMap<>();
        final Node rdfTypeNode = RDF.type.asNode();
        final java.util.Map<Node, Node> blankSkolem = new java.util.HashMap<>();
        final java.util.concurrent.atomic.AtomicLong blankCounter = new java.util.concurrent.atomic.AtomicLong(0);
        final java.util.function.Function<Node, Node> skolem = b ->
                blankSkolem.computeIfAbsent(b,
                        bb -> NodeFactory.createURI(SKOLEM_BNID_PREFIX + blankCounter.getAndIncrement()));
        final boolean appendBeijingOffset = resolveAppendBeijingOffset();
        // 字面量统一规范化（整数/时间/其它 XSD 词法），经局部 lambda 捕获避免匿名内部类调用外层 private 方法的 JDT 解析问题
        final java.util.function.Function<Node, Node> normalizeLiteral =
                lit -> normalizeLiteralNode(lit, appendBeijingOffset);

        // ★ 图名走 N-Quads 的第四项（文件按 UTF-8 写），不再作为 tdbloader 的 --graph 命令行参数：
        //   容器无 UTF-8 locale 时 JVM 用 sun.jnu.encoding(ASCII) 编码子进程参数，中文图名会被逐字替换成 '?'，
        //   数据写进 ?????? 图、按原 URI 查询永远为空（英文图名不受影响）。文件内容不受 native 编码影响。
        final Node graphNode = (graphUri != null && !graphUri.isBlank())
                ? NodeFactory.createURI(graphUri) : null;
        final Lang outLang = graphNode != null ? Lang.NQUADS : Lang.NTRIPLES;
        try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(skolemFile)) {
            org.apache.jena.riot.system.StreamRDF writer =
                    org.apache.jena.riot.system.StreamRDFWriter.getWriterStream(out, outLang);
            writer.start();
            StreamRDFBase counter = new StreamRDFBase() {
                @Override
                public void triple(Triple t) {
                    if ((total.get() & 16383) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                        throw new CancellationException("任务已取消");
                    }
                    // skolem 化 + 字面量规范化（与流式 sink 完全一致）
                    Node s = t.getSubject();
                    Node o = t.getObject();
                    boolean changed = false;
                    if (s.isBlank()) {
                        s = skolem.apply(s);
                        changed = true;
                    }
                    if (o.isBlank()) {
                        o = skolem.apply(o);
                        changed = true;
                    }
                    if (o.isLiteral()) {
                        Node normalized = normalizeLiteral.apply(o);
                        if (normalized != null && !normalized.equals(o)) {
                            o = normalized;
                            changed = true;
                        }
                    }
                    Triple tt = changed ? Triple.create(s, t.getPredicate(), o) : t;
                    if (graphNode != null) {
                        writer.quad(org.apache.jena.sparql.core.Quad.create(graphNode, tt));
                    } else {
                        writer.triple(tt);
                    }

                    // 计数（与流式 sink 同口径）
                    long n = total.incrementAndGet();
                    // 心跳：每 100 万条打一次进度，避免超大库写临时三元组文件阶段长时间静默（观感上像卡死在 70%）
                    if ((n & 0xFFFFF) == 0 && logSink != null) {
                        logSink.accept("info", "已写出 " + n + " 条三元组（临时三元组文件）...");
                    }
                    Node p = tt.getPredicate();
                    Node obj = tt.getObject();
                    if (p.equals(rdfTypeNode) && obj.isURI()) {
                        String typeUri = obj.getURI();
                        if (!typeUri.startsWith("http://www.w3.org/") && !typeUri.startsWith("urn:ontomind:")) {
                            Node subj = tt.getSubject();
                            if (subj.isURI()) {
                                String subjUri = subj.getURI();
                                if (instanceSubjects != null) {
                                    instanceSubjects.add(subjUri);
                                    classSubjects.computeIfAbsent(typeUri, k -> new java.util.HashSet<>()).add(subjUri);
                                } else {
                                    instanceCount.incrementAndGet();
                                    classCounts.computeIfAbsent(typeUri,
                                            k -> new java.util.concurrent.atomic.AtomicLong(0)).incrementAndGet();
                                }
                                businessClasses.add(typeUri);
                            }
                        }
                    } else if (p.isURI()) {
                        String predUri = p.getURI();
                        if (!predUri.startsWith("http://www.w3.org/") && !predUri.startsWith("urn:ontomind:")) {
                            propertyFreq.computeIfAbsent(predUri,
                                    k -> new java.util.concurrent.atomic.AtomicLong(0)).incrementAndGet();
                        }
                    }
                }
            };
            source.accept(counter);
            writer.finish();
        } catch (java.io.IOException e) {
            throw new BusinessException("TTL文件清洗/统计解析失败: " + e.getMessage());
        }

        long instances = instanceSubjects != null ? instanceSubjects.size() : instanceCount.get();
        java.util.Map<String, Long> classInstanceCounts = new java.util.LinkedHashMap<>();
        if (classSubjects != null) {
            for (java.util.Map.Entry<String, java.util.Set<String>> e : classSubjects.entrySet()) {
                classInstanceCounts.put(e.getKey(), (long) e.getValue().size());
            }
        } else {
            for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : classCounts.entrySet()) {
                classInstanceCounts.put(e.getKey(), e.getValue().get());
            }
        }
        java.util.Map<String, Long> propertyFrequency = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : propertyFreq.entrySet()) {
            propertyFrequency.put(e.getKey(), e.getValue().get());
        }
        return new TtlLoadStats(total.get(), instances, businessClasses.size(), classInstanceCounts, propertyFrequency);
    }

    /**
     * 派生 java 子进程跑 {@code tdb2.tdbloader --loader=<loader> --loc <dir> <file>}（loader 由 tdb2.bulk-load.loader 决定，默认 auto），
     * 捕获输出、心跳日志、真超时强杀、非 0 退出抛异常（附输出）。tdbloader 本身近乎静默（成功只打印汇总），故加心跳防误判卡死。
     * 轮询中检测 {@code cancelled}（用户点停止）即强杀子进程——tdbloader 是「先建新 Data-NNNN 再原子切换」，杀在切换前旧数据不损。
     * <p>目标图名不再作为 {@code --graph} 参数传递（容器 ASCII locale 下中文会被编码成 ?），
     * 而是随输入文件以 N-Quads 第四项携带，见 {@link #skolemizeAndCount}。</p>
     * <p>basic loader 因 Java 堆不足（OutOfMemoryError 等）退出时，自动用同一堆改 phased 重试一次；
     * phased 逐块回放、内存占用更低，basic 估算偏小或数据超预期时可自愈（退出码 137 不重试）。</p>
     * <p>basic 模式会把 {@code -Xms} 预置到与 {@code -Xmx} 相同，避免排序阶段堆从 512M 逐步扩张到几十 G
     * 过程中的反复堆扩张/Full GC；phased 工作集更小，仍使用 jvm-args 里的 {@code -Xms}。</p>
     */
    private void runTdbloader(java.nio.file.Path tenantDir, java.nio.file.Path ttlFile,
                              long triples, int heapGb, BooleanSupplier cancelled, BiConsumer<String, String> logSink) {
        // 先解析 loader：basic 需要把 -Xms 预置到与 -Xmx 相同——否则堆从 512M 逐步扩到 ~28G，
        // 排序阶段会反复触发整堆扩张/Full GC；phased 工作集更小，保持 jvm-args 里的 -Xms。
        String loader = resolveLoader(tenantDir, triples, heapGb, logSink);
        java.util.List<String> baseCmd = new java.util.ArrayList<>();
        baseCmd.add(resolveBulkLoadJavaBin());
        if (bulkLoadJvmArgs != null && !bulkLoadJvmArgs.isBlank()) {
            for (String s : bulkLoadJvmArgs.trim().split("\\s+")) {
                if (!s.isEmpty()) baseCmd.add(s);
            }
        }
        // 堆大小由节点级准入统一分配（bulkLoadWantedHeapGb 为单次期望上限，并发时按预算/车道预留后传入），
        // 以 -Xms/-Xmx 追加在 jvm-args 之后（jvm-args 里的 -Xms512m 会被后面这条覆盖）
        if (heapGb > 0) {
            if ("basic".equals(loader)) {
                baseCmd.add("-Xms" + heapGb + "g");
            }
            baseCmd.add("-Xmx" + heapGb + "g");
        }
        // 大库建散列索引（GPOS/GOSP）会随机落盘：Jena 默认块缓存(读 5000 块≈40MB / 写 1000 块≈8MB)太小，
        // 树超缓存后吞吐从 300K/s 崩到 ~10K/s。写一份 tdb2 settings 文件调大块缓存，经 -Dtdb2:settings 传给子进程。
        // 但块缓存对象就在 Java 堆内：配置的 15 万+7.5 万块≈1.8G，小堆（自动推导到 2~4G 时）会被缓存挤满，
        // 因此按本次堆大小收缩缓存预算，避免「为了提吞吐反而触发频繁 GC」。
        int[] cacheSizes = effectiveBlockCacheSizes(heapGb);
        int effectiveReadCache = cacheSizes[0];
        int effectiveWriteCache = cacheSizes[1];
        java.nio.file.Path settingsFile = null;
        if (effectiveReadCache > 0 || effectiveWriteCache > 0) {
            try {
                settingsFile = java.nio.file.Files.createTempFile("tdb2-bulkload-settings-", ".properties");
                StringBuilder sb = new StringBuilder(96);
                if (effectiveReadCache > 0) sb.append("BlockReadCacheSize=").append(effectiveReadCache).append('\n');
                if (effectiveWriteCache > 0) sb.append("BlockWriteCacheSize=").append(effectiveWriteCache).append('\n');
                java.nio.file.Files.writeString(settingsFile, sb.toString(), StandardCharsets.UTF_8);
                baseCmd.add("-Dtdb2:settings=" + settingsFile);
            } catch (java.io.IOException e) {
                log.warn("[TDB2批量装载] 写块缓存 settings 文件失败，回退 Jena 默认: {}", e.getMessage());
            }
        }
        baseCmd.add("-cp");
        baseCmd.add(bulkLoadClasspath);
        baseCmd.add("tdb2.tdbloader");

        try {
            TdbloaderRun run = executeTdbloader(
                    buildTdbloaderCommand(baseCmd, tenantDir, ttlFile, loader), tenantDir, cancelled, logSink);

            // basic 因 Java 堆不足失败：同一堆改用 phased 重试一次。
            // phased 是逐块回放、内存占用低于 basic 的全量内存排序；basic 估算偏小/数据超预期时可自愈。
            // 仅匹配 Java OOM 特征，退出码 137（外部 SIGKILL）不重试，避免整机内存不足时反复撞死。
            if (run.exitCode != 0 && "basic".equals(loader) && looksLikeJavaOom(run.output)) {
                // 回退前确认磁盘还剩一次装载的空间：失败的 basic 可能已留下部分 Data-NNNN 段，
                // 直接重跑可能把盘写满（拖垮 Postgres 等）；空间不足时明确失败，不再重试。
                long ntBytes = -1;
                try {
                    ntBytes = java.nio.file.Files.size(ttlFile);
                } catch (java.io.IOException ignored) {
                    // 取不到大小则跳过本次磁盘检查（放行重试）
                }
                long usable = usableSpaceOf(ttlFile);
                long required = ntBytes > 0 ? ntBytes * 2 + BULK_LOAD_DISK_MARGIN_BYTES : -1;
                if (required > 0 && usable > 0 && usable < required) {
                    String msg = "basic OOM 后无法回退 phased：磁盘空间不足（预计需要额外 " + formatSize(required)
                            + "，当前剩余 " + formatSize(usable)
                            + "）。请清理磁盘或执行 tdb2 compact 回收失败装载留下的临时段后重试";
                    log.error("[TDB2批量装载] {}", msg);
                    if (logSink != null) {
                        logSink.accept("error", msg);
                    }
                    throw new BusinessException(msg);
                }
                String warn = "basic loader 因 Java 堆不足失败（-Xmx" + heapGb + "g），自动回退 phased 重试一次（同一堆）";
                log.warn("[TDB2批量装载] {}", warn);
                if (logSink != null) {
                    logSink.accept("warn", warn);
                }
                run = executeTdbloader(
                        buildTdbloaderCommand(baseCmd, tenantDir, ttlFile, "phased"),
                        tenantDir, cancelled, logSink);
                if (run.exitCode == 0) {
                    String ok = "basic OOM 后 phased 重试成功";
                    log.info("[TDB2批量装载] {}", ok);
                    if (logSink != null) {
                        logSink.accept("info", ok);
                    }
                }
            }

            if (run.exitCode != 0) {
                String out = run.output.isEmpty() ? "(无输出)" : run.output;
                throw new BusinessException("tdb2.tdbloader 退出码 " + run.exitCode + ": " + tenantDir + "，输出: " + out);
            }
            if (!run.output.isEmpty()) {
                log.info("[TDB2批量装载] {} 输出: {}", tenantDir, run.output);
            }
        } finally {
            if (settingsFile != null) {
                try { java.nio.file.Files.deleteIfExists(settingsFile); } catch (java.io.IOException ignored) {}
            }
        }
    }

    /** tdbloader 一次执行的结果：非 0 退出不抛异常，由调用方决定是否回退重试。 */
    private static final class TdbloaderRun {
        private final int exitCode;
        private final String output;

        private TdbloaderRun(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    /** 复制基础命令并追加 --loader/--loc/输入文件。目标图名已随 N-Quads 文件携带，不再传 --graph。 */
    private java.util.List<String> buildTdbloaderCommand(java.util.List<String> baseCmd,
                                                         java.nio.file.Path tenantDir,
                                                         java.nio.file.Path ttlFile, String loader) {
        java.util.List<String> cmd = new java.util.ArrayList<>(baseCmd);
        cmd.add("--loader=" + loader);
        cmd.add("--loc");
        cmd.add(tenantDir.toString());
        cmd.add(ttlFile.toString());
        return cmd;
    }

    /** Java 堆不足类失败特征（basic 可回退 phased）。退出码 137 属外部 SIGKILL，不在此列。 */
    private static boolean looksLikeJavaOom(String output) {
        if (output == null || output.isEmpty()) {
            return false;
        }
        String s = output.toLowerCase(java.util.Locale.ROOT);
        return s.contains("outofmemoryerror")
                || s.contains("java heap space")
                || s.contains("gc overhead limit exceeded")
                || s.contains("unable to create native thread")
                || s.contains("insufficient memory");
    }

    /** 执行一次 tdbloader：心跳、总超时/停滞超时、取消强杀；返回退出码与输出（非 0 不抛，交给调用方判断）。 */
    private TdbloaderRun executeTdbloader(java.util.List<String> cmd, java.nio.file.Path tenantDir,
                                          BooleanSupplier cancelled, BiConsumer<String, String> logSink) {
        log.info("[TDB2批量装载] 执行: {}", String.join(" ", cmd));
        Process process;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            process = pb.start();
        } catch (java.io.IOException e) {
            throw new BusinessException("tdb2.tdbloader 启动失败: " + e.getMessage());
        }

        long timeoutMinutes = bulkLoadTimeoutMinutes();
        long stallMinutes = bulkLoadStallTimeoutMinutes();
        long timeoutMillis = TimeUnit.MINUTES.toMillis(timeoutMinutes);
        long stallMillis = TimeUnit.MINUTES.toMillis(stallMinutes);
        long start = System.currentTimeMillis();
        final java.util.concurrent.atomic.AtomicLong lastOutputAt = new java.util.concurrent.atomic.AtomicLong(start);
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    lastOutputAt.set(System.currentTimeMillis());
                    output.append(line).append('\n');
                    if (!line.isBlank() && logSink != null) {
                        logSink.accept("info", "    " + line);
                    }
                }
            } catch (java.io.IOException e) {
                // 进程被杀或流关闭时忽略，退出码在主线程统一判定
            }
        }, "tdbloader-stdout-" + tenantDir.getFileName());
        reader.setDaemon(true);
        reader.start();

        long nextHeartbeat = start + 30_000L;
        while (process.isAlive()) {
            long now = System.currentTimeMillis();
            if (now - start > timeoutMillis) {
                process.destroyForcibly();
                throw new BusinessException("tdb2.tdbloader 超时（>" + timeoutMinutes + " 分钟）: " + tenantDir);
            }
            if (now - lastOutputAt.get() > stallMillis) {
                process.destroyForcibly();
                throw new BusinessException("tdb2.tdbloader 输出停滞超时（>" + stallMinutes + " 分钟无输出，疑似卡死）: " + tenantDir);
            }
            if (cancelled != null && cancelled.getAsBoolean()) {
                process.destroyForcibly();
                throw new CancellationException("任务已取消");
            }
            if (now >= nextHeartbeat) {
                log.info("[TDB2批量装载] 运行中，已耗时 {}s，最近输出 {}s 前", (now - start) / 1000, (now - lastOutputAt.get()) / 1000);
                if (logSink != null) {
                    logSink.accept("info", "tdb2.tdbloader 运行中，已耗时 " + ((now - start) / 1000) + "s ...");
                }
                nextHeartbeat = now + 30_000L;
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        try {
            process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException("tdb2.tdbloader 等待退出被中断: " + tenantDir);
        }
        try {
            reader.join(10_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new TdbloaderRun(process.exitValue(),
                output.length() > 0 ? output.toString().strip() : "");
    }

    /** tdb2.tdbloader 用的 java 可执行文件（优先配置的 java-home，其次当前 JVM 的 java.home，兜底 PATH 里的 java）。 */
    private String resolveBulkLoadJavaBin() {
        if (bulkLoadJavaHome != null && !bulkLoadJavaHome.isBlank()) {
            return Paths.get(bulkLoadJavaHome, "bin", "java").toString();
        }
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            java.nio.file.Path p = Paths.get(javaHome, "bin", "java");
            if (Files.exists(p)) {
                return p.toString();
            }
        }
        return "java";
    }

    /**
     * 将已组合好的 TTL 输入流（如「本体 header + 过滤后的实例文件」）流式加载到 TDB2。
     * 供一步到位加载复用：由调用方负责拼接/过滤流，本方法只做流式解析入库与统计，推理由调用方异步执行。
     */
    public TtlLoadStats loadTtlStreamIntoTdb2WithStats(String tenantId, java.io.InputStream ttlStream, String graphUri,
                                                       boolean overwrite, BiConsumer<String, String> logSink,
                                                       boolean countDistinctInstances) {
        return loadTtlStreamIntoTdb2WithStats(tenantId, ttlStream, graphUri, overwrite, logSink, countDistinctInstances, () -> false);
    }

    /** 同 {@link #loadTtlStreamIntoTdb2WithStats(String, InputStream, String, boolean, BiConsumer, boolean)}，额外支持取消谓词。 */
    public TtlLoadStats loadTtlStreamIntoTdb2WithStats(String tenantId, java.io.InputStream ttlStream, String graphUri,
                                                       boolean overwrite, BiConsumer<String, String> logSink,
                                                       boolean countDistinctInstances, BooleanSupplier cancelled) {
        TtlLoadStats stats = streamTtlIntoDataset(ttlStream, tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled);
        if (stats.getTriples() == 0) {
            log.warn("TTL流无新增三元组（为空或与已有数据重复）: graphUri={}", graphUri);
            if (logSink != null) logSink.accept("warn", "TTL流无新增三元组（为空或与已有数据重复）");
        }
        return stats;
    }

    /** 直接执行器入口：source 逐条产出三元组喂入 sink，绕过 TTL 序列化+解析，流式批量写入 TDB2 并返回统计。 */
    public TtlLoadStats loadTriplesIntoTdb2WithStats(String tenantId, String graphUri, boolean overwrite,
                                                     BiConsumer<String, String> logSink, boolean countDistinctInstances,
                                                     java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source) {
        // 直接执行器的取消由 source（emitDirectTriples 逐行）自己感知并抛异常，此处传 ()->false 不重复检查
        TtlLoadStats stats = streamTriplesIntoDataset(source, tenantId, graphUri, overwrite, logSink, countDistinctInstances, () -> false, true);
        if (stats.getTriples() == 0) {
            log.warn("三元组流无新增三元组（为空或与已有数据重复）: graphUri={}", graphUri);
            if (logSink != null) logSink.accept("warn", "三元组流无新增三元组（为空或与已有数据重复）");
        }
        return stats;
    }

    /**
     * 每批提交的三元组数：系统配置 {@code tdb2.write.batch-size} 可后台覆盖，缺省 1000000。
     * 覆盖写旧图的分批删除与流式加载的分批提交共用该批大小。
     */
    private int resolveWriteBatchSize() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_WRITE_BATCH_SIZE;
        }
        return systemConfigService.getInt(SystemConfigService.KEY_TDB2_WRITE_BATCH_SIZE,
                SystemConfigService.DEFAULT_TDB2_WRITE_BATCH_SIZE);
    }

    /** 覆盖加载时是否打印 TTL 内部重复三元组样例（默认关，排查重复来源时打开） */
    private boolean resolveLogDuplicates() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_LOG_DUPLICATES;
        }
        return systemConfigService.getBoolean(SystemConfigService.KEY_TDB2_LOG_DUPLICATES,
                SystemConfigService.DEFAULT_TDB2_LOG_DUPLICATES);
    }

    /** 无时区 xsd:dateTime/dateTimeStamp 是否补 +08:00（北京时间），统一由 tdb2.datetime.append-beijing-offset 控制。 */
    private boolean resolveAppendBeijingOffset() {
        if (systemConfigService == null) {
            return SystemConfigService.DEFAULT_TDB2_DATETIME_APPEND_BEIJING_OFFSET;
        }
        return systemConfigService.getBoolean(SystemConfigService.KEY_TDB2_DATETIME_APPEND_BEIJING_OFFSET,
                SystemConfigService.DEFAULT_TDB2_DATETIME_APPEND_BEIJING_OFFSET);
    }

    /**
     * Pellet/SWRL 推理物化的模型规模上限（三元组数），系统配置 {@code reasoning.max-materialize-triples} 可后台调整，缺省 3000000。
     * 仅作「全量进内存 vs 增量投影」的分叉阈值，不是存储上限：实例数据无论是否物化都照常可浏览/查询。
     */
    private long resolveMaxMatTriples() {
        long v = (systemConfigService == null)
                ? SystemConfigService.DEFAULT_REASONING_MAX_MATERIALIZE_TRIPLES
                : systemConfigService.getInt(SystemConfigService.KEY_REASONING_MAX_MATERIALIZE_TRIPLES,
                        SystemConfigService.DEFAULT_REASONING_MAX_MATERIALIZE_TRIPLES);
        // 防御性 clamp（getInt 只在保存时校验范围、读取不 clamp；DB 若被手改成非法值，避免负值导致永久跳过 / 超大值导致整库进内存 OOM）
        return Math.max(100_000L, Math.min(50_000_000L, v));
    }

    /** 增量投影中跨主语对象属性链的最大扩展跳数，系统配置 {@code reasoning.max-projection-hops} 可后台调整，缺省 1。 */
    private int resolveMaxProjectionHops() {
        int v = (systemConfigService == null)
                ? SystemConfigService.DEFAULT_REASONING_MAX_PROJECTION_HOPS
                : systemConfigService.getInt(SystemConfigService.KEY_REASONING_MAX_PROJECTION_HOPS,
                        SystemConfigService.DEFAULT_REASONING_MAX_PROJECTION_HOPS);
        // 防御性 clamp：负数会让投影循环一次都不执行（静默 0 推断），超大会导致多次全库扫描
        return Math.max(0, Math.min(5, v));
    }

    /**
     * OxiRS 前向链单条规则中间绑定数上限，系统配置 {@code reasoning.oxirs-max-bindings-per-rule} 可后台调整，缺省 10000000。
     * 超过即跳过该规则防 OOM；正常大聚合规则被误跳过时后台调大。
     */
    private int resolveOxirsMaxBindingsPerRule() {
        int v = (systemConfigService == null)
                ? SystemConfigService.DEFAULT_OXIRS_MAX_BINDINGS_PER_RULE
                : systemConfigService.getInt(SystemConfigService.KEY_OXIRS_MAX_BINDINGS_PER_RULE,
                        SystemConfigService.DEFAULT_OXIRS_MAX_BINDINGS_PER_RULE);
        // 防御性 clamp：避免 DB 被手改成非法值（≤0 或超巨型）导致规则全跳或整机 OOM
        return Math.max(100_000, Math.min(200_000_000, v));
    }

    /**
     * OxiRS 前向链 max_iter：取系统配置 {@code reasoning.swrl-max-iterations}（缺省 3）与 FC 规则依赖 DAG
     * 最长链深度（consumer 前件命中 producer 后件记为一条依赖边）的较大者。链式依赖深度超过配置时自动抬升，
     * 避免欠推导；OxiRS 到 fixpoint 自动提前收敛，多余迭代只多一轮空转，成本可忽略。
     */
    private int resolveSwrlMaxIterations(java.util.List<RuleProfile> fcProfiles) {
        int configured = (systemConfigService == null)
                ? SystemConfigService.DEFAULT_SWRL_MAX_ITERATIONS
                : systemConfigService.getInt(SystemConfigService.KEY_SWRL_MAX_ITERATIONS,
                        SystemConfigService.DEFAULT_SWRL_MAX_ITERATIONS);
        int depth = computeFcDependencyDepth(fcProfiles);
        return Math.max(2, Math.min(100, Math.max(configured, depth)));
    }

    /**
     * 读取并解析 SWRL 多值属性清单（{@code reasoning.swrl-multi-valued-properties}，逗号分隔 IRI/短名）。
     * 缓存 60s 惰性刷新：该清单在去重/写回热循环里逐三元组命中，不能每次都走 DB。
     */
    private java.util.Set<String> multiValuedProperties() {
        long now = System.currentTimeMillis();
        if (multiValuedPropsCache != null && now - multiValuedPropsCacheAt < 60_000L) {
            return multiValuedPropsCache;
        }
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        try {
            if (systemConfigService != null) {
                String raw = systemConfigService.getString(SystemConfigService.KEY_SWRL_MULTI_VALUED_PROPERTIES,
                        SystemConfigService.DEFAULT_SWRL_MULTI_VALUED_PROPERTIES);
                if (raw != null) {
                    for (String t : raw.split("[,，;；\\s]+")) {
                        if (t != null && !t.isBlank()) set.add(t.trim());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Jena-SWRL] 读取多值属性清单失败: {}", e.getMessage());
        }
        multiValuedPropsCache = set;
        multiValuedPropsCacheAt = now;
        return set;
    }

    /**
     * 判断给定属性 IRI 是否为多值属性：命中即跳过去重坍缩与默认 0 注入，保留 SWRL 推导出的全部值。
     * 双来源：① 全局配置清单 {@code reasoning.swrl-multi-valued-properties}（手动覆盖/兜底）；
     *         ② 本体 schema 注解 {@code <http://ontomind.com/vocab#isMultiValued> true}（本体模型 isMultiValued，唯一来源）。
     */
    private boolean isMultiValuedProperty(String propUri, Model model) {
        if (propUri == null) return false;
        // ① 全局配置清单：完整 IRI 精确匹配，或短名（# 或 / 之后的部分）匹配
        java.util.Set<String> set = multiValuedProperties();
        if (!set.isEmpty()) {
            if (set.contains(propUri)) return true;
            int hash = propUri.lastIndexOf('#');
            int slash = propUri.lastIndexOf('/');
            if (set.contains(propUri.substring(Math.max(hash, slash) + 1))) return true;
        }
        // ② 本体 schema 注解（schemaModel 已并入 baseModel）
        if (model != null) {
            try {
                if (model.contains(ResourceFactory.createResource(propUri),
                        ResourceFactory.createProperty(OntologyNamespaces.MULTI_VALUED_PROP), (RDFNode) null)) {
                    return true;
                }
            } catch (Exception ignored) { }
        }
        return false;
    }

    /** 计算 FC 规则依赖 DAG 的最长链深度（无依赖的规则深度=1；r 依赖 p 则 r 深度 = p 深度 + 1）。 */
    private int computeFcDependencyDepth(java.util.List<RuleProfile> fcProfiles) {
        if (fcProfiles == null || fcProfiles.size() <= 1) return 1;
        java.util.Map<String, java.util.Set<String>> dependsOn = new java.util.HashMap<>();
        for (RuleProfile c : fcProfiles) dependsOn.put(c.getRuleId(), new java.util.HashSet<>());
        for (RuleProfile c : fcProfiles) {
            for (RuleProfile p : fcProfiles) {
                if (c == p) continue;
                for (String bp : c.getBodyPredicates()) {
                    if (p.getHeadPredicates().contains(bp)) {
                        dependsOn.get(c.getRuleId()).add(p.getRuleId());
                        break;
                    }
                }
            }
        }
        java.util.Map<String, Integer> memo = new java.util.HashMap<>();
        java.util.Set<String> visiting = new java.util.HashSet<>();
        int maxDepth = 1;
        for (RuleProfile r : fcProfiles) {
            maxDepth = Math.max(maxDepth, fcDepth(r.getRuleId(), dependsOn, memo, visiting));
        }
        return maxDepth;
    }

    /** DFS 求依赖链深度；遇到环（visiting 中）按 1 处理，避免规则互相依赖导致无限递归。 */
    private int fcDepth(String ruleId, java.util.Map<String, java.util.Set<String>> dependsOn,
                        java.util.Map<String, Integer> memo, java.util.Set<String> visiting) {
        if (memo.containsKey(ruleId)) return memo.get(ruleId);
        if (visiting.contains(ruleId)) return 1;
        visiting.add(ruleId);
        int d = 1;
        for (String prod : dependsOn.getOrDefault(ruleId, java.util.Collections.emptySet())) {
            d = Math.max(d, 1 + fcDepth(prod, dependsOn, memo, visiting));
        }
        visiting.remove(ruleId);
        memo.put(ruleId, d);
        return d;
    }

    /**
     * 实例删除/清空前的空图只读检查超时（秒）。默认来自 {@code jena.tdb2.delete-read-timeout-seconds}。
     * ≤0 视为误配，回退默认：readWithTimeout 会把 0 当成立即超时，负值则抛非法参数。
     */
    private long deleteReadTimeout() {
        return deleteReadTimeoutSec > 0 ? deleteReadTimeoutSec : 15;
    }

    /**
     * 实例删除/清空的 TDB2 写操作超时（秒）。默认来自 {@code jena.tdb2.delete-write-timeout-seconds}。
     * ≤0 视为误配，回退默认：submitWrite 把 0 当成「无超时」，会退回原来的无限阻塞。
     */
    private long deleteWriteTimeout() {
        return deleteWriteTimeoutSec > 0 ? deleteWriteTimeoutSec : 120;
    }

    /**
     * 安全收尾一个可能处于未提交/未回滚状态的写事务，用于 catch/finally。
     * <p>
     * abort()/end() 本身也可能抛异常（典型如磁盘满导致写 abort 记录失败），若放任其抛出，
     * 会把真正的根因（如 {@code No space left on device}）替换成
     * {@code Write transaction with no commit() or abort() before end() - forced abort}
     * 的误导信息——这正是实例化 Step5 磁盘满时后端只报「forced abort」却看不到真实原因的缘故。
     * 故这里只记日志，绝不回吞原始异常。
     */
    private void quietAbortAndEnd(Dataset ds, String ctx) {
        try {
            if (ds.isInTransaction()) {
                ds.abort();
            }
        } catch (RuntimeException abortEx) {
            log.warn("[{}] TDB2事务abort失败(忽略): {}", ctx, abortEx.getMessage());
        }
        try {
            ds.end();
        } catch (RuntimeException endEx) {
            log.warn("[{}] TDB2事务end失败(忽略): {}", ctx, endEx.getMessage());
        }
    }

    /**
     * 分批清空指定命名图：每 batchSize 条 commit 一次。
     * TDB2 把单事务内所有删除缓冲进内存 journal，大图（数千万三元组）若一次性 clear()
     * 或 removeNamedModel()，删除记录会堆到首次 commit 前不释放，journal B+树膨胀到数 GB，
     * 触发 GC 空转（CPU 100%、长时间无日志、挂 1 小时+无进展）。分批删让 journal 恒定有界、内存可控。
     *
     * <p>必须在租户写线程上调用（由 {@link Tdb2TenantManager#submitWrite} 保证）；
     * 本方法自行管理 begin/commit/abort/end 的完整事务生命周期。</p>
     *
     * @return 清除的三元组数
     */
    private long clearGraphBatched(Dataset ds, DatasetGraph dsg, Node graphNode, int batchSize,
                                   BiConsumer<String, String> logSink, BooleanSupplier cancelled) {
        long cleared = 0;
        ds.begin(ReadWrite.WRITE);
        try {
            Graph g = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
            while (true) {
                java.util.List<Triple> batch = new java.util.ArrayList<>(batchSize);
                org.apache.jena.util.iterator.ExtendedIterator<Triple> it = g.find();
                try {
                    while (it.hasNext() && batch.size() < batchSize) {
                        batch.add(it.next());
                    }
                } finally {
                    it.close();
                }
                if (batch.isEmpty()) break;
                for (Triple t : batch) {
                    g.delete(t);
                    cleared++;
                    // 可取消检查点：每条都查一次取消信号（一次并发哈希 contains 的开销相对单条 BPlusTree delete 可忽略），
                    // 让后台删旧图最快在「当前这条 delete 结束」即被新实例化叫停，而不是把单写线程占死数小时。
                    // 取消时提交已删部分，剩余孤儿图留给 compact 回收。
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        ds.commit();
                        if (logSink != null) logSink.accept("info", "后台删旧图已取消（已删 " + cleared + " 条，剩余留给 compact）");
                        return cleared;
                    }
                }
                ds.commit();
                if (logSink != null) logSink.accept("info", "已清除旧图 " + cleared + " 条...");
                if (cancelled != null && cancelled.getAsBoolean()) {
                    return cleared;
                }
                ds.begin(ReadWrite.WRITE);
                g = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
            }
            ds.commit();
        } finally {
            quietAbortAndEnd(ds, "清空旧图");
        }
        return cleared;
    }

    /**
     * 流式解析 TTL 并直接写入 TDB2 命名图，不构造内存 Model。
     * 用于大 TTL（数万~数百万行）的加载，避免 ModelFactory.createDefaultModel() 把全部三元组驻留内存。
     * 小数类型兜底修复（integer→decimal）下沉到 StreamRDF sink 中逐条处理，等价于 {@link #fixDecimalLiteralsInModel}。
     *
     * @return 净增三元组数（去重后）：覆盖模式 = 解析数；增量模式 = 本次真正新写入的条数，
     *         重复加载同一份数据时为 0（调用方可据此跳过全量推理物化）。
     */
    private TtlLoadStats streamTtlIntoDataset(java.io.InputStream in, String tenantId, String graphUri, boolean overwrite,
                                              BiConsumer<String, String> logSink, boolean countDistinctInstances,
                                              BooleanSupplier cancelled) {
        return streamTriplesIntoDataset(sink -> {
            org.apache.jena.riot.RDFParser.create().source(in).lang(org.apache.jena.riot.Lang.TURTLE).checking(false).parse(sink);
        }, tenantId, graphUri, overwrite, logSink, countDistinctInstances, cancelled, false);
    }

    /** 将三元组流（source 逐条调用 sink.triple() 喂入）批量写入 TDB2，复用与 TTL 流式加载完全一致的
     *  skolem 化 / temporal 规范化 / 去重 / 按类实例统计 / 分批提交逻辑。
     *  供直接执行器（DB 行 → 三元组）绕过 TTL 序列化+解析直接入库。 */
    private TtlLoadStats streamTriplesIntoDataset(java.util.function.Consumer<org.apache.jena.riot.system.StreamRDF> source,
                                                  String tenantId, String graphUri, boolean overwrite,
                                                  BiConsumer<String, String> logSink, boolean countDistinctInstances,
                                                  BooleanSupplier cancelled, boolean clearSchemaOnAppend) {
        final int batchSize = resolveWriteBatchSize();
        markBulkLoadActive(tenantId);
        try {
            return tenantManager.submitWrite(tenantId, () -> {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            DatasetGraph dsg = tdb2Dataset.asDatasetGraph();
        final Node graphNode = (graphUri != null && !graphUri.isBlank()) ? NodeFactory.createURI(graphUri) : null;

        // 覆盖模式：先单独开一个写事务把旧图清空并立即提交，再进入下面的分批 add。
        // 不能把 clear() 和 add 放进同一个事务：TDB2 把事务内所有写操作缓冲在内存 journal，
        // 旧图若有数千万三元组，clear() 的删除记录会堆到首次 commit 前不释放，把堆打满触发
        // GC 空转（表现为 CPU 100%、长时间无任何日志、看不到「已分批写入」）。
        if (overwrite) {
            long clearStart = System.currentTimeMillis();
            if (logSink != null) logSink.accept("info", "覆盖模式：正在分批清空旧命名图...");
            long cleared = clearGraphBatched(tdb2Dataset, dsg, graphNode, batchSize, logSink, null);
            if (logSink != null) logSink.accept("info", "旧命名图已清空 " + cleared + " 条，耗时 " + (System.currentTimeMillis() - clearStart) + "ms");
        }

        // append 模式下，直接执行器每次都全量重载 header（schema + SWRL 规则）。
        // 若不清旧 schema，新旧 run 的 skolem IRI 会碰撞（bnid:N 每次从 0 开始 + 空白节点 statement 遍历顺序非确定，
        // 同一 bnid 可能对应不同 run 的不同 list 节点），导致同一 bnid 混入两套 rdf:first/rdf:rest，
        // convertSwrlToJenaRules 的 getProperty 非确定取其一 → 规则 body/head 错乱且每次不同。
        // 故 append 时先清除旧 schema/规则三元组，保证 schema 幂等覆盖、实例增量追加。
        // 注：rdf:first/rest 是 schema 与「实例多值属性 rdf:List」共用的谓词，此处会连同实例多值属性 list 一起清；
        //     但直接执行器每次都全量重写实例（含 rdf:List），清除后随即重写，最终一致，不丢数据。
        if (!overwrite && clearSchemaOnAppend) {
            tdb2Dataset.begin(ReadWrite.WRITE);
            try {
                org.apache.jena.graph.Graph g = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
                java.util.List<org.apache.jena.graph.Triple> toRemove = new java.util.ArrayList<>();
                // 按 schema 谓词逐个走索引（避免 24.65M 全图扫描），再补 rdf:type 且 object 为 schema 类型的声明
                for (String predUri : SCHEMA_RULE_PREDICATES) {
                    org.apache.jena.graph.Node pred = org.apache.jena.graph.NodeFactory.createURI(predUri);
                    java.util.Iterator<org.apache.jena.graph.Triple> it = g.find(org.apache.jena.graph.Node.ANY, pred, org.apache.jena.graph.Node.ANY);
                    while (it.hasNext()) toRemove.add(it.next());
                }
                java.util.Iterator<org.apache.jena.graph.Triple> it = g.find(org.apache.jena.graph.Node.ANY,
                        RDF.type.asNode(), org.apache.jena.graph.Node.ANY);
                while (it.hasNext()) {
                    org.apache.jena.graph.Triple t = it.next();
                    org.apache.jena.graph.Node obj = t.getObject();
                    if (obj.isURI() && SCHEMA_TYPE_OBJECTS.contains(obj.getURI())) toRemove.add(t);
                }
                for (org.apache.jena.graph.Triple t : toRemove) g.delete(t);
                tdb2Dataset.commit();
                if (logSink != null) logSink.accept("info", "append 模式：已清除旧 schema/规则 " + toRemove.size() + " 条（幂等覆盖）");
            } finally {
                if (tdb2Dataset.isInTransaction()) tdb2Dataset.abort();
                tdb2Dataset.end();
            }
        }

        tdb2Dataset.begin(ReadWrite.WRITE);
        try {
            // 分批提交：超大实例文件（数 GB / 数千万三元组）若在单个写事务内全量缓冲，
            // 事务日志会膨胀到数个 GB 并导致提交极慢甚至 OOM。每满 COMMIT_EVERY 条提交一次，
            // 事务缓冲保持在有限大小，提交后重新绑定 Graph 视图。
            final java.util.concurrent.atomic.AtomicLong count = new java.util.concurrent.atomic.AtomicLong(0);
            final Graph[] targetRef = { (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph() };
            // 增量模式下先记录加载前图大小，用于计算本次"净增"三元组数（去重后）。
            // 反复执行同一作业（TTL 内容不变）时净增为 0，调用方可据此跳过全量推理物化。
            // 覆盖模式已清空旧图，净增 = 解析数，无需读 size()。
            final long beforeSize = overwrite ? 0L : (long) targetRef[0].size();
            // 空白节点 skolem 化：RDF 空白节点标签是文档作用域，每次重新解析都会分配全新的内部 ID，
            // 导致增量(APPEND)重灌同一份 TTL 时三元组无法去重、每次膨胀一批（典型如 SWRL 规则的
            // rdf:List 链表、rdf_list 多值属性）。按首次出现顺序把空白节点映射为稳定 IRI，
            // 相同文档两次解析产出相同 IRI → TDB2 集合去重才生效。
            final java.util.Map<Node, Node> blankSkolem = new java.util.HashMap<>();
            final java.util.concurrent.atomic.AtomicLong blankCounter = new java.util.concurrent.atomic.AtomicLong(0);
            // 局部函数式引用：匿名内部类内直接调用外层 private 方法在部分 JDT 版本下无法解析，
            // 改用局部 lambda 变量；blankSkolem/blankCounter 均 effectively final，可安全捕获。
            final java.util.function.Function<Node, Node> skolem = b ->
                    blankSkolem.computeIfAbsent(b,
                            bb -> NodeFactory.createURI(SKOLEM_BNID_PREFIX + blankCounter.getAndIncrement()));
            // 字面量统一规范化（整数/时间/其它 XSD 词法），经局部 lambda 捕获避免匿名内部类调用外层 private 方法的 JDT 解析问题
            final boolean appendBeijingOffset = resolveAppendBeijingOffset();
            final java.util.function.Function<Node, Node> normalizeLiteral =
                    lit -> normalizeLiteralNode(lit, appendBeijingOffset);
            // 覆盖模式下可开启「TTL 内部重复三元组」样例采集（tdb2.load.log-duplicates，默认关）。
            // 旧图已清空 → add 前 contains 命中即说明该三元组在本批次内已出现过；走 TDB2 索引、
            // 不额外占内存，只保留少量样例用于定位重复来源（RML 映射冗余 vs 源数据重复）。
            final boolean detectDup = overwrite && resolveLogDuplicates();
            final java.util.List<String> dupSamples = new java.util.ArrayList<>();
            // 业务实例/类统计（供概览持久化）：在流式写入的既有遍历里顺手数出，零额外扫描。
            // 口径与前端「实例总数/有实例的类」SPARQL 一致——业务类型 rdf:type（非 W3C、非 urn:ontomind）。
            // 实例总数两种口径：
            //  - 数据库模式（RML 生成，每实例恰一个业务 rdf:type）：按三元组计数 == 去重实例数，AtomicLong 零额外内存；
            //  - 仅TTL模式（用户上传 TTL，同一实例可能声明多个业务 rdf:type）：须按 subject 去重，否则重复计数。
            //    仅TTL 数据量小，instanceSubjects HashSet 内存可忽略。
            final java.util.concurrent.atomic.AtomicLong instanceCount = new java.util.concurrent.atomic.AtomicLong(0);
            final java.util.Set<String> businessClasses = new java.util.HashSet<>();
            final java.util.Set<String> instanceSubjects = countDistinctInstances ? new java.util.HashSet<>() : null;
            // 按业务类实例计数（供概览按类统计直接落库，避免超大实例库在线 GROUP BY/COUNT 超时）。
            //  - 数据库模式（每实例恰一个业务 rdf:type）：按三元组直接累加，AtomicLong 零额外内存；
            //  - 仅TTL模式（同一实例可能声明多个业务 rdf:type）：按 subject 去重，数据量小内存可忽略。
            final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> classCounts = new java.util.HashMap<>();
            final java.util.Map<String, java.util.Set<String>> classSubjects = countDistinctInstances ? new java.util.HashMap<>() : null;
            // 业务谓词频次（供 chat 拦截「GROUP BY ?p」聚合）：谓词数量有限，Map+AtomicLong 零额外内存。
            // 口径与业务类一致：过滤 W3C 元数据谓词（rdf:type/rdfs:label/owl:* 等）与内部 urn:ontomind: 谓词。
            final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> propertyFreq = new java.util.HashMap<>();
            final Node rdfTypeNode = RDF.type.asNode();

            StreamRDFBase sink = new StreamRDFBase() {
                @Override
                public void triple(Triple t) {
                    // 取消：每 16384 条查一次，及时中断超大 TTL 的流式解析（已提交批次保留、未提交批次回滚）
                    if ((count.get() & 16383) == 0 && cancelled != null && cancelled.getAsBoolean()) {
                        throw new CancellationException("任务已取消");
                    }
                    Node s = t.getSubject();
                    Node o = t.getObject();
                    boolean changed = false;
                    if (s.isBlank()) {
                        s = skolem.apply(s);
                        changed = true;
                    }
                    if (o.isBlank()) {
                        o = skolem.apply(o);
                        changed = true;
                    }
                    if (o.isLiteral()) {
                        // 整数/时间/其它 XSD 词法统一规范化；非法值降级字符串，避免查询期反复报 Datatype format exception
                        Node normalized = normalizeLiteral.apply(o);
                        if (normalized != null && !normalized.equals(o)) {
                            o = normalized;
                            changed = true;
                        }
                    }
                    Triple tt = changed ? Triple.create(s, t.getPredicate(), o) : t;
                    if (detectDup && targetRef[0].contains(tt)) {
                        if (dupSamples.size() < 20) dupSamples.add(tt.toString());
                    }
                    targetRef[0].add(tt);
                    if (tt.getPredicate().equals(rdfTypeNode) && tt.getObject().isURI()) {
                        String typeUri = tt.getObject().getURI();
                        if (!typeUri.startsWith("http://www.w3.org/")
                                && !typeUri.startsWith("urn:ontomind:")) {
                            if (instanceSubjects != null) {
                                // subject 已在写入前 skolem 化，必为 URI；按 URI 去重实例
                                String subjUri = tt.getSubject().getURI();
                                instanceSubjects.add(subjUri);
                                classSubjects.computeIfAbsent(typeUri, k -> new java.util.HashSet<>()).add(subjUri);
                            } else {
                                instanceCount.incrementAndGet();
                                classCounts.computeIfAbsent(typeUri, k -> new java.util.concurrent.atomic.AtomicLong(0)).incrementAndGet();
                            }
                            businessClasses.add(typeUri);
                        }
                    }
                    // 业务谓词频次统计（供 chat 拦截「GROUP BY ?p」聚合，零额外内存）
                    if (tt.getPredicate().isURI()) {
                        String predUri = tt.getPredicate().getURI();
                        if (!predUri.startsWith("http://www.w3.org/")
                                && !predUri.startsWith("urn:ontomind:")) {
                            propertyFreq.computeIfAbsent(predUri,
                                    k -> new java.util.concurrent.atomic.AtomicLong(0)).incrementAndGet();
                        }
                    }
                    long n = count.incrementAndGet();
                    if (n % batchSize == 0) {
                        tdb2Dataset.commit();
                        tdb2Dataset.begin(ReadWrite.WRITE);
                        targetRef[0] = (graphNode != null) ? dsg.getGraph(graphNode) : dsg.getDefaultGraph();
                        if (logSink != null) {
                            logSink.accept("info", "已分批写入并提交 " + n + " 条三元组...");
                        }
                    }
                }
                // quad(): 实例 TTL 无 GRAPH 块，保留 StreamRDFBase 的空实现即可
            };

            source.accept(sink);

            long parsed = count.get();
            // 覆盖模式已清空旧图，净增 = 加载后图的真实大小（TDB2 集合语义去重后）；
            // 增量模式 = 加载后图大小 - 加载前图大小。不能用 parsed 当净增：
            // Graph.add 幂等，TTL 里的重复三元组会被 TDB2 去重，parsed 会高估实际落库条数。
            long added = overwrite ? (long) targetRef[0].size() : Math.max(0L, (long) targetRef[0].size() - beforeSize);
            long duplicates = overwrite ? (parsed - added) : 0L;
            tdb2Dataset.commit();
            log.info("TTL已流式加载到TDB2命名图 {}: 解析 {} 条, 净增 {} 条三元组 (overwrite={})", graphUri, parsed, added, overwrite);
            if (duplicates > 0) {
                log.info("TTL含 {} 条重复三元组，TDB2 已按集合语义去重（解析 {} → 唯一 {}）", duplicates, parsed, added);
                if (!dupSamples.isEmpty()) {
                    log.info("重复三元组样例（前 {} 条 / 共 {} 条）: {}", dupSamples.size(), duplicates, dupSamples);
                }
            }
            if (logSink != null) {
                String msg = "TTL已写入TDB2: 解析 " + parsed + " 条, 净增 " + added + " 条三元组";
                if (duplicates > 0) msg += "（去重 " + duplicates + " 条重复）";
                logSink.accept("success", msg);
            }
            long instances = instanceSubjects != null ? instanceSubjects.size() : instanceCount.get();
            // 汇总按类实例计数：数据库模式直接读累加器；仅TTL模式把每类去重 subject 集合折算成数量。
            java.util.Map<String, Long> classInstanceCounts = new java.util.LinkedHashMap<>();
            if (classSubjects != null) {
                for (java.util.Map.Entry<String, java.util.Set<String>> e : classSubjects.entrySet()) {
                    classInstanceCounts.put(e.getKey(), (long) e.getValue().size());
                }
            } else {
                for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : classCounts.entrySet()) {
                    classInstanceCounts.put(e.getKey(), e.getValue().get());
                }
            }
            // 汇总业务谓词频次（Map 规模有限，直接折算）
            java.util.Map<String, Long> propertyFrequency = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong> e : propertyFreq.entrySet()) {
                propertyFrequency.put(e.getKey(), e.getValue().get());
            }
            return new TtlLoadStats(added, instances, businessClasses.size(), classInstanceCounts, propertyFrequency);
        } catch (CancellationException ce) {
            // 用户取消：不当作加载失败，原样上抛让上层按取消处理（finally 回滚未提交批次）
            throw ce;
        } catch (Exception e) {
            log.error("TTL流式加载到TDB2失败: {}", e.getMessage(), e);
            throw new BusinessException("TTL加载到TDB2失败: " + e.getMessage(), e);
        } finally {
            quietAbortAndEnd(tdb2Dataset, "流式加载");
        }
        }, deleteWriteTimeout());
        } finally {
            markBulkLoadInactive(tenantId);
        }
    }

    /**
     * 将少量 TTL 片段增量追加到 TDB2 指定命名图中。
     * 用于知识问答中的知识更新场景（如用户纠错/补充事实），
     * 写入后触发增量推理（OxiRS）或记录待全量推理。
     *
     * @param ttlSnippet 少量 TTL 三元组（如 "prefix: ... <s> <p> <o> ."）
     * @param graphUri   TDB2 命名图 URI（即 ontologyId）
     * @return 新增的三元组数量
     */
    public int loadTtlSnippet(String tenantId, String ttlSnippet, String graphUri) {
        if (ttlSnippet == null || ttlSnippet.isBlank()) {
            return 0;
        }
        // 预处理 TTL 语法
        ttlSnippet = com.ontomind.common.util.TtlSyntaxFixer.fixAll(ttlSnippet);

        // 在事务外解析 TTL 到内存模型
        Model deltaModel = ModelFactory.createDefaultModel();
        try {
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(
                    ttlSnippet.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            deltaModel.read(bis, null, "TURTLE");
        } catch (Exception e) {
            log.error("解析 TTL 片段失败: {}", e.getMessage());
            throw new BusinessException("TTL 片段解析失败: " + e.getMessage());
        }
        // 与流式加载 sink 一致：非法字面量降级/规范化，避免写入 TDB2 后查询期刷 Datatype format exception
        sanitizeLiteralsForLoad(deltaModel);

        int triples = (int) deltaModel.size();
        if (triples == 0) {
            log.warn("TTL 片段为空，跳过写入 TDB2");
            return 0;
        }

        // 在写事务中追加到 TDB2（走租户单写队列）
        try {
            tenantManager.inWrite(tenantId, ds -> {
                if (graphUri != null && !graphUri.isBlank()) {
                    ds.addNamedModel(graphUri, deltaModel);
                } else {
                    ds.getDefaultModel().add(deltaModel);
                }
                log.info("TTL 片段已追加到 TDB2 命名图 {}: {} 条三元组", graphUri, triples);
                return null;
            });
        } catch (Exception e) {
            log.error("TTL 片段写入 TDB2 失败: {}", e.getMessage());
            throw new BusinessException("TTL 片段写入 TDB2 失败: " + e.getMessage());
        }

        // 增量推理：优先使用 OxiRS incremental add，降级为跳过（下次查询前触发全量推理）
        String modelId = (graphUri != null && !graphUri.isBlank()) ? graphUri : "default";
        incrementalAddReason(tenantId, modelId, deltaModel);

        return triples;
    }

    /**
     * 从 TDB2 命名图中删除指定的三元组片段（用于知识更新的旧值覆盖）。
     * 与 loadTtlSnippet 对称：解析 TTL → 在写事务中从命名图中移除。
     *
     * @return 成功删除的三元组数量
     */
    public int deleteTtlSnippet(String tenantId, String ttlSnippet, String graphUri) {
        if (ttlSnippet == null || ttlSnippet.isBlank()) {
            return 0;
        }
        ttlSnippet = com.ontomind.common.util.TtlSyntaxFixer.fixAll(ttlSnippet);

        Model deltaModel = ModelFactory.createDefaultModel();
        try {
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(
                    ttlSnippet.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            deltaModel.read(bis, null, "TURTLE");
        } catch (Exception e) {
            log.error("解析删除 TTL 片段失败: {}", e.getMessage());
            throw new BusinessException("删除 TTL 片段解析失败: " + e.getMessage());
        }

        int triples = (int) deltaModel.size();
        if (triples == 0) {
            log.warn("删除 TTL 片段为空，跳过");
            return 0;
        }

        // 实际被删的三元组（delta ∩ 图），用于增量撤回通知 OxiRS 与触发 SWRL 重推
        final Model[] removed = new Model[1];
        try {
            tenantManager.inWrite(tenantId, ds -> {
                Model target = (graphUri != null && !graphUri.isBlank())
                        ? ds.getNamedModel(graphUri) : ds.getDefaultModel();
                removed[0] = removeTriplesMatchingLexical(target, deltaModel);
                log.info("从 TDB2 命名图 {} 删除 {} 条三元组", graphUri, removed[0].size());
                return null;
            });
        } catch (Exception e) {
            log.error("从 TDB2 删除三元组失败: {}", e.getMessage());
            throw new BusinessException("TDB2 删除三元组失败: " + e.getMessage());
        }

        if (removed[0] != null && !removed[0].isEmpty()) {
            retractIncremental(tenantId, graphUri, removed[0]);
        }
        return removed[0] != null ? (int) removed[0].size() : 0;
    }

    /**
     * 按 (s, p, o) 模式从 TDB2 命名图中删除三元组，支持通配（null = 任意）：
     * <ul>
     *   <li>s/p/o 全给 → 删除精确三元组；</li>
     *   <li>o 为空 → 删除该主体该属性的全部值；</li>
     *   <li>p 也为空 → 删除该主体的全部三元组（含 rdf:type，即删除整个实例）。</li>
     * </ul>
     * 字面量对象按词法形式匹配（忽略 datatype/语言标签），避免 "25" 匹配不到 "25"^^xsd:integer。
     *
     * @return 实际删除的三元组数量
     */
    public int deleteTriplesByPattern(String tenantId, String graphUri, String subjectIri,
                                      String predicateIri, String objectValue, boolean objectIsIri) {
        if (subjectIri == null || subjectIri.isBlank()) {
            return 0; // 删除必须指定主体
        }
        Resource s = ResourceFactory.createResource(subjectIri);
        Property p = (predicateIri != null && !predicateIri.isBlank())
                ? ResourceFactory.createProperty(predicateIri) : null;
        boolean hasObject = objectValue != null && !objectValue.isBlank();
        final RDFNode oNode = hasObject
                ? (objectIsIri
                        ? ResourceFactory.createResource(objectValue)
                        : ResourceFactory.createStringLiteral(objectValue))
                : null;

        final Model[] removedModel = new Model[1];
        try {
            int count = tenantManager.inWrite(tenantId, ds -> {
                Model model = (graphUri != null && !graphUri.isBlank())
                        ? ds.getNamedModel(graphUri) : ds.getDefaultModel();
                List<Statement> toRemove;
                if (hasObject && !objectIsIri) {
                    // 字面量：按词法形式匹配（忽略 datatype/lang），再整体移除，避免迭代中修改模型
                    toRemove = new ArrayList<>();
                    StmtIterator it = model.listStatements(s, p, (RDFNode) null);
                    try {
                        while (it.hasNext()) {
                            Statement st = it.next();
                            RDFNode obj = st.getObject();
                            if (obj.isLiteral() && objectValue.equals(obj.asLiteral().getLexicalForm())) {
                                toRemove.add(st);
                            }
                        }
                    } finally {
                        it.close();
                    }
                } else {
                    // IRI 精确删除，或 p/o 为空时的通配删除（Jena remove 的 null 即通配）
                    toRemove = model.listStatements(s, p, oNode).toList();
                }
                Model removed = ModelFactory.createDefaultModel();
                for (Statement st : toRemove) {
                    removed.add(st);
                }
                removedModel[0] = removed;
                if (!toRemove.isEmpty()) {
                    model.remove(toRemove.toArray(new Statement[0]));
                }
                return toRemove.size();
            });
            if (removedModel[0] != null && !removedModel[0].isEmpty()) {
                retractIncremental(tenantId, graphUri, removedModel[0]);
            }
            return count;
        } catch (Exception e) {
            log.error("按模式删除三元组失败: subject={}, predicate={}, object={}: {}",
                    subjectIri, predicateIri, objectValue, e.getMessage());
            throw new BusinessException("TDB2 按模式删除三元组失败: " + e.getMessage());
        }
    }

    /**
     * 单事务应用知识更新增量（removals + additions），并做增量推理。
     * <p>
     * 与「先删后加」的多次独立写事务相比，本方法保证原子性：要么整体生效、要么整体失败，
     * 不会留下「删了旧值但没写进新值」的中间态；推理也只跑一轮（新增走增量 FC、删除走撤回重推）。
     * additions/removals 是内存 Jena Model，调用方负责把 facts 转好（含 rdf:type 声明、IRI/字面量区分）。
     */
    public DeltaApplyResult applyDelta(String tenantId, String graphUri, Model additions, Model removals) {
        String modelId = (graphUri != null && !graphUri.isBlank()) ? graphUri : "default";
        boolean hasAdd = additions != null && !additions.isEmpty();
        boolean hasRemove = removals != null && !removals.isEmpty();
        if (!hasAdd && !hasRemove) {
            return new DeltaApplyResult(0, 0);
        }
        // 知识更新新增的字面量同样按装载口径校验/规范化（LLM/用户输入的 datatype 可能不合法）
        if (hasAdd) {
            sanitizeLiteralsForLoad(additions);
        }

        final Model[] actuallyRemoved = new Model[1];
        tenantManager.inWrite(tenantId, ds -> {
            Model target = (graphUri != null && !graphUri.isBlank())
                    ? ds.getNamedModel(graphUri) : ds.getDefaultModel();
            if (hasRemove) {
                actuallyRemoved[0] = removeTriplesMatchingLexical(target, removals);
            }
            if (hasAdd) {
                target.add(additions);
            }
            return null;
        });

        int removedCount = actuallyRemoved[0] != null ? (int) actuallyRemoved[0].size() : 0;
        int addedCount = hasAdd ? (int) additions.size() : 0;

        if (hasAdd) {
            incrementalAddReason(tenantId, modelId, additions);
        }
        if (hasRemove) {
            retractIncremental(tenantId, modelId, actuallyRemoved[0]);
        }
        return new DeltaApplyResult(addedCount, removedCount);
    }

    /**
     * 增量 add 推理：OxiRS forwardChain(incremental=true) 只对 delta 前向链，写回推断并落 per-rule 溯源。
     * OxiRS 未启用或失败时跳过（降级为下次全量推理），绝不阻断写主链路。
     */
    private void incrementalAddReason(String tenantId, String modelId, Model deltaModel) {
        boolean reasoned = false;
        if (oxirsClient != null && oxirsClient.isEnabled()) {
            try {
                java.util.List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = getFcGrpcRules(tenantId, modelId);
                IncrementalUpdateService incrementalService = new IncrementalUpdateService(oxirsClient, fcGrpcRules, resolveAppendBeijingOffset());
                IncrementalUpdateService.IncrementalResult incResult = incrementalService.onTriplesAddedWithProv(deltaModel, modelId);
                Model inferred = incResult.inferred();
                if (!inferred.isEmpty()) {
                    log.info("[Incremental] OxiRS 增量推理产出 {} 条新三元组，写回 TDB2", inferred.size());
                    sanitizeLiteralsForLoad(inferred);
                    tenantManager.inWrite(tenantId, ds -> {
                        ds.addNamedModel(modelId, inferred);
                        return null;
                    });
                }
                if (!incResult.perRuleInferred().isEmpty() && provenanceService != null) {
                    try { provenanceService.captureIncremental(tenantId, modelId, incResult.perRuleInferred(), false); } catch (Exception ignored) {}
                }
                reasoned = true;
            } catch (Exception e) {
                log.warn("[Incremental] 增量推理失败，触发 SWRL 重推兜底: {}", e.getMessage());
            }
        } else {
            log.info("OxiRS 未启用，跳过增量推理。新增三元组将触发 SWRL 重推兜底。");
        }
        // 增量 add 未生效（OxiRS 关闭或分类/推理异常）时，防抖重推兜底，兑现「下次查询前全量推理」的承诺
        if (!reasoned && hasSwrlRules(tenantId, modelId)) {
            scheduleSwrlRederive(tenantId, modelId);
        }
    }

    /**
     * 撤回：删除事实后通知 OxiRS 失效其增量 FC 状态，并防抖触发 SWRL 重推撤回旧推断。
     * <p>
     * 删除侧无法像新增那样用增量 FC 直接算出「哪些旧推断失效」（per-rule 溯源只记录「产出了什么」，
     * 不记录「依赖哪些前提」），故采用「通知 OxiRS incrementalRemove + 防抖重跑 materializeSwrlOnly」：
     * materializeSwrlOnly 会先按 per-rule 溯源回放删除上一轮 SWRL 推断，再重推，等价于正确撤回。
     * best-effort：OxiRS 未启用或重推失败只告警，不影响删除主链路。
     */
    private void retractIncremental(String tenantId, String graphUri, Model removedTriples) {
        if (removedTriples == null || removedTriples.isEmpty()) return;
        String modelId = (graphUri != null && !graphUri.isBlank()) ? graphUri : "default";
        // 通知 OxiRS 失效其增量 FC 状态：onTriplesRemoved 只用 oxirsClient 做 incrementalRemove，
        // 不消费 fcRules，故不调 getFcGrpcRules（那会把整图读进内存 + 分类，删除路径不该为此付全量代价）。
        if (oxirsClient != null && oxirsClient.isEnabled()) {
            try {
                IncrementalUpdateService incrementalService =
                        new IncrementalUpdateService(oxirsClient, java.util.Collections.emptyList());
                incrementalService.onTriplesRemoved(removedTriples, modelId);
            } catch (Exception e) {
                log.warn("[Incremental] 撤回通知 OxiRS 失败（忽略，交由 SWRL 重推兜底）: {}", e.getMessage());
            }
        }
        // 图内有 SWRL 规则才需要撤回重推；纯数据图无规则，跳过重推省去全量物化开销
        if (hasSwrlRules(tenantId, modelId)) {
            scheduleSwrlRederive(tenantId, modelId);
        }
    }

    /**
     * 防抖调度 SWRL 重推（清上一轮推断 + 重推）。同一图在窗口内的多次删除合并为一次。
     * materializeSwrlOnly 内部自带「小图全量 / 大图投影流式分块」规模自适应，且不重跑 Pellet。
     */
    private void scheduleSwrlRederive(String tenantId, String graphUri) {
        String key = (tenantId == null || tenantId.isBlank() ? "default" : tenantId) + "|" + graphUri;
        ScheduledFuture<?> existing = swrlRederivePending.get(key);
        if (existing != null) {
            existing.cancel(false);
        }
        long delaySec = Math.max(0L, instanceUpdateDebounceSeconds);
        final ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
        ScheduledFuture<?> future = swrlRederiveExecutor.schedule(() -> {
            // 用 remove(key, value) 而非 remove(key)：若本任务在取消前已开跑、期间又调度了新的 future，
            // 不会误删新 future 的追踪条目，保证后续再次删除仍能正确 cancel 到最新调度。
            swrlRederivePending.remove(key, holder[0]);
            try {
                materializeSwrlOnly(tenantId, graphUri);
            } catch (Exception e) {
                log.warn("[Incremental] SWRL 撤回重推失败: graph={}, error={}", graphUri, e.getMessage());
            }
        }, delaySec, TimeUnit.SECONDS);
        holder[0] = future;
        swrlRederivePending.put(key, future);
    }

    /**
     * 图内是否声明了 SWRL 规则（swrl:Imp）。用 rdf:type 索引做定点探测，大图也便宜，
     * 避免对纯数据图（无规则）在删除后触发无意义的全量 SWRL 物化。
     */
    private boolean hasSwrlRules(String tenantId, String graphUri) {
        try {
            Dataset ds = tenantManager.getDataset(tenantId);
            ds.begin(ReadWrite.READ);
            try {
                Model m = ds.getNamedModel(graphUri);
                if (m == null || m.isEmpty()) {
                    return false;
                }
                ResIterator it = m.listSubjectsWithProperty(RDF.type, m.getResource(SWRL_NS + "Imp"));
                try {
                    return it.hasNext();
                } finally {
                    it.close();
                }
            } finally {
                ds.end();
            }
        } catch (Exception e) {
            log.warn("[Incremental] 检查 SWRL 规则失败（保守按有规则处理）: {}", e.getMessage());
            return true;
        }
    }

    /**
     * 从 target 删除 removals 声明的三元组，字面量按词法形式匹配（忽略 datatype/语言标签），
     * 返回实际被删的三元组（供增量撤回）。IRI 精确匹配；blank node 对象按精确匹配（knowledge_update 不产生，基本不命中）。
     * <p>
     * 覆盖删除的旧值来自 SPARQL 探针的词法形式（plain string），若直接按 Statement 相等匹配，
     * 会漏删实例化/SWRL 写进去的 typed literal（"20" plain ≠ "20"^^xsd:integer），覆盖退化成追加。
     */
    private Model removeTriplesMatchingLexical(Model target, Model removals) {
        Model removed = ModelFactory.createDefaultModel();
        if (removals == null || removals.isEmpty()) {
            return removed;
        }
        List<Statement> toRemove = new ArrayList<>();
        StmtIterator it = removals.listStatements();
        try {
            while (it.hasNext()) {
                Statement r = it.next();
                Resource s = r.getSubject();
                Property p = r.getPredicate();
                RDFNode o = r.getObject();
                if (o.isLiteral()) {
                    String lex = o.asLiteral().getLexicalForm();
                    StmtIterator targetIt = target.listStatements(s, p, (RDFNode) null);
                    try {
                        while (targetIt.hasNext()) {
                            Statement st = targetIt.next();
                            if (st.getObject().isLiteral()
                                    && lex.equals(st.getObject().asLiteral().getLexicalForm())) {
                                toRemove.add(st);
                                removed.add(st);
                            }
                        }
                    } finally {
                        targetIt.close();
                    }
                } else {
                    StmtIterator targetIt = target.listStatements(s, p, o);
                    try {
                        while (targetIt.hasNext()) {
                            Statement st = targetIt.next();
                            toRemove.add(st);
                            removed.add(st);
                        }
                    } finally {
                        targetIt.close();
                    }
                }
            }
        } finally {
            it.close();
        }
        if (!toRemove.isEmpty()) {
            target.remove(toRemove.toArray(new Statement[0]));
        }
        return removed;
    }

    /**
     * {@link #applyDelta} 的返回统计。
     */
    public static class DeltaApplyResult {
        private final int addedCount;
        private final int removedCount;

        public DeltaApplyResult(int addedCount, int removedCount) {
            this.addedCount = addedCount;
            this.removedCount = removedCount;
        }

        public int getAddedCount() { return addedCount; }
        public int getRemovedCount() { return removedCount; }
    }

    /**
     * 初始化 TDB2 Dataset
     */
    @PostConstruct
    public void init() {
        try {
            // 注册自定义 SWRL builtin（一次性全局注册）
            BuiltinRegistry.theRegistry.register(new SwrlBound());
            BuiltinRegistry.theRegistry.register(new StringEqualIgnoreCase());
            BuiltinRegistry.theRegistry.register(new SwrlAbs());
            BuiltinRegistry.theRegistry.register(new SwrlNot());
            BuiltinRegistry.theRegistry.register(new SwrlStrContains());
            BuiltinRegistry.theRegistry.register(new OntomindEqual());
            BuiltinRegistry.theRegistry.register(new SafeQuotient());

            Files.createDirectories(Paths.get(tdb2StoragePath));
            // 旧单库 → 多租户 一次性拆分迁移（幂等，仅首次检测到旧数据时执行）
            tdb2TenantMigration.migrateIfNeeded();
            provenanceService = new com.ontomind.oxirs.ProvenanceService(tenantManager);
            log.info("Jena TDB2 多租户管理器初始化成功, 存储路径: {}", tdb2StoragePath);
            // 大结果集 ORDER BY / GROUP BY / DISTINCT 的 DataBag 落盘阈值，防止全量物化进堆 OOM
            if (sparqlSpillThreshold > 0) {
                ARQ.getContext().set(ARQ.spillToDiskThreshold, sparqlSpillThreshold);
                log.info("ARQ spillToDiskThreshold 已设置 = {} 条（超过则排序/分组落盘，防 OOM）", sparqlSpillThreshold);
            }
            // 物化状态恢复 + 未物化本体的后台推理已挪到 onApplicationReady()，
            // 避免 CPU 密集的 Pellet 推理与 Spring 剩余 Bean / Tomcat 初始化抢 CPU。
        } catch (Exception e) {
            // 本体实例库（TDB2）初始化失败不阻断服务启动：推理相关能力降级，
            // 服务主体（REST API / CRUD / 知识管理）照常可用，运行时访问推理会按需报错。
            log.error("Jena TDB2 初始化失败（服务继续启动，本体实例库/推理能力降级）", e);
        }
    }

    /**
     * 应用就绪后再恢复物化状态 + 补跑未物化本体的后台推理。
     * 放在 {@link ApplicationReadyEvent} 而非 @PostConstruct：Pellet 推理是 CPU 密集的，
     * 若在 Bean 初始化阶段启动会与 Tomcat / 剩余 Bean 初始化抢 CPU，拖慢就绪时间。
     * 该逻辑幂等且非关键路径——查询路径遇到未物化本体会按需触发，此处失败不影响服务可用性。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        try {
            rescanAndMaterializeModels();
        } catch (Exception e) {
            log.error("[Pellet] 启动后恢复物化状态失败（不影响服务可用性，查询路径会按需触发）", e);
        }
    }

    /**
     * 关闭 TDB2 Dataset 和后台线程池
     */
    @PreDestroy
    public void destroy() {
        tenantManager.closeAll();
        if (jenaFcExecutor != null) {
            jenaFcExecutor.shutdownNow();
        }
        if (startupReasoningExecutor != null) {
            startupReasoningExecutor.shutdownNow();
        }
        if (tdb2ReadExecutor != null) {
            tdb2ReadExecutor.shutdownNow();
        }
        if (sparqlWatchdog != null) {
            sparqlWatchdog.shutdownNow();
        }
        if (pelletMaterializeExecutor != null) {
            pelletMaterializeExecutor.shutdownNow();
        }
        if (swrlRederiveExecutor != null) {
            swrlRederiveExecutor.shutdownNow();
        }
    }

    // ==================== Pellet: OWL 2 DL 推理 ====================

    /**
     * 使用 Pellet 对 TTL 文件执行 OWL 2 DL 一致性检查
     */
    public HermiTCheckResult checkConsistencyWithPellet(String ttlPath) {
        try {
            log.info("使用 Pellet 执行 OWL 2 DL 一致性检查: {}", ttlPath);

            OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
            OWLOntology ontology;

            if (ttlPath != null && Files.exists(Paths.get(ttlPath))) {
                ontology = manager.loadOntologyFromOntologyDocument(
                        IRI.create(Paths.get(ttlPath).toUri()));
            } else {
                throw new BusinessException("TTL 文件不存在: " + ttlPath);
            }

            normalizeDatatypes(ontology);

            return doPelletCheck(ontology);

        } catch (BusinessException e) {
            throw e;
        } catch (OWLOntologyCreationException e) {
            log.error("Pellet 推理失败: 无法加载本体", e);
            throw new BusinessException("Pellet 推理失败: 无法加载本体 - " + e.getMessage());
        } catch (Exception e) {
            log.error("Pellet 推理失败", e);
            throw new BusinessException("Pellet 推理失败: " + e.getMessage());
        }
    }

    /**
     * 使用 Pellet 对数据库中的本体数据执行 OWL 2 DL 一致性检查
     */
    public HermiTCheckResult checkConsistencyWithPellet(Ontology ontology, List<ObjectType> objectTypes, List<LinkType> linkTypes) {
        try {
            log.info("使用 Pellet 检查本体一致性: {} ({})", ontology.getName(), ontology.getId());

            OWLOntologyManager manager = OWLManager.createOWLOntologyManager();
            OWLDataFactory df = manager.getOWLDataFactory();

            String baseUri = "http://ontomind.com/ontology/" + ontology.getId() + "#";
            IRI ontologyIri = IRI.create(baseUri.substring(0, baseUri.length() - 1));

            OWLOntology owlOntology = manager.createOntology(ontologyIri);

            // 添加本体注解
            if (ontology.getName() != null) {
                OWLAnnotation labelAnnotation = df.getOWLAnnotation(df.getRDFSLabel(),
                        df.getOWLLiteral(ontology.getName(), "zh"));
                manager.applyChange(new AddOntologyAnnotation(owlOntology, labelAnnotation));
            }
            if (ontology.getDescription() != null) {
                OWLAnnotation commentAnnotation = df.getOWLAnnotation(df.getRDFSComment(),
                        df.getOWLLiteral(ontology.getDescription(), "zh"));
                manager.applyChange(new AddOntologyAnnotation(owlOntology, commentAnnotation));
            }

            // 构建 IRI -> OWLClass 映射
            Map<String, OWLClass> classMap = new HashMap<>();
            for (ObjectType ot : objectTypes) {
                String iriStr = (ot.getIri() != null && !ot.getIri().isEmpty())
                        ? ot.getIri() : baseUri + "Class_" + ot.getId();
                OWLClass cls = df.getOWLClass(IRI.create(iriStr));
                classMap.put(iriStr, cls);
                classMap.put(ot.getId(), cls);

                manager.addAxiom(owlOntology, df.getOWLDeclarationAxiom(cls));
                if (ot.getLabel() != null) {
                    OWLAnnotationAssertionAxiom labelAxiom = df.getOWLAnnotationAssertionAxiom(
                            cls.getIRI(), df.getOWLAnnotation(df.getRDFSLabel(),
                                    df.getOWLLiteral(ot.getLabel(), "zh")));
                    manager.addAxiom(owlOntology, labelAxiom);
                }
            }

            // 添加子类关系
            for (ObjectType ot : objectTypes) {
                if (ot.getParentIri() != null && !ot.getParentIri().isEmpty()) {
                    OWLClass child = classMap.get(ot.getId());
                    OWLClass parent = classMap.get(ot.getParentIri());
                    if (child != null && parent != null) {
                        manager.addAxiom(owlOntology, df.getOWLSubClassOfAxiom(child, parent));
                    }
                }
            }

            // 添加对象属性（注意：importTtl 中 DatatypeProperty 也被存入 LinkType，
            // 需要过滤掉 range 为 XSD 数据类型的属性，避免同一个 IRI 被同时声明为
            // OWLObjectProperty 和 OWLDataProperty 导致 Pellet 推理不一致）
            Set<String> xsdDataPropIris = new HashSet<>();
            for (LinkType lt : linkTypes) {
                String rangeType = lt.getTargetType();
                // 如果 range 是 XSD 数据类型（如 xsd:string），则该属性实际上是数据属性
                if (rangeType != null && (rangeType.startsWith("http://www.w3.org/2001/XMLSchema#")
                        || rangeType.startsWith("http://www.w3.org/2000/10/XMLSchema#")
                        || rangeType.startsWith("http://www.w3.org/2001/XMLSchema#"))) {
                    xsdDataPropIris.add(lt.getIri());
                }
            }

            for (LinkType lt : linkTypes) {
                String propIriStr = (lt.getIri() != null && !lt.getIri().isEmpty())
                        ? lt.getIri() : baseUri + "Property_" + lt.getId();

                // 跳过数据属性（range 为 XSD 类型的属性由 propertiesJson 或 TTL 负责声明）
                if (xsdDataPropIris.contains(lt.getIri())) {
                    log.debug("跳过数据属性（range为XSD类型）: {} -> {}", propIriStr, lt.getTargetType());
                    continue;
                }

                OWLObjectProperty prop = df.getOWLObjectProperty(IRI.create(propIriStr));

                manager.addAxiom(owlOntology, df.getOWLDeclarationAxiom(prop));
                if (lt.getLabel() != null) {
                    OWLAnnotationAssertionAxiom labelAxiom = df.getOWLAnnotationAssertionAxiom(
                            prop.getIRI(), df.getOWLAnnotation(df.getRDFSLabel(),
                                    df.getOWLLiteral(lt.getLabel(), "zh")));
                    manager.addAxiom(owlOntology, labelAxiom);
                }

                if (lt.getSourceType() != null && !lt.getSourceType().isEmpty()) {
                    OWLClass domain = classMap.get(lt.getSourceType());
                    if (domain != null) {
                        manager.addAxiom(owlOntology, df.getOWLObjectPropertyDomainAxiom(prop, domain));
                    }
                }
                if (lt.getTargetType() != null && !lt.getTargetType().isEmpty()) {
                    OWLClass range = classMap.get(lt.getTargetType());
                    if (range != null) {
                        manager.addAxiom(owlOntology, df.getOWLObjectPropertyRangeAxiom(prop, range));
                    }
                }
            }

            // 添加数据属性（DatatypeProperty）从 ObjectType 的 propertiesJson 中提取
            com.fasterxml.jackson.databind.ObjectMapper jsonMapper = new com.fasterxml.jackson.databind.ObjectMapper();
            Set<String> dbDataPropIriSet = new HashSet<>();  // 记录从 DB 构建的数据属性 IRI，避免与 TTL 加载重复
            for (ObjectType ot : objectTypes) {
                if (ot.getPropertiesJson() != null && !ot.getPropertiesJson().isBlank()) {
                    try {
                        java.util.List<java.util.Map<String, String>> dataProps = jsonMapper.readValue(
                                ot.getPropertiesJson(), java.util.List.class);
                        OWLClass domainCls = classMap.get(ot.getIri() != null ? ot.getIri() : ot.getId());
                        for (java.util.Map<String, String> dp : dataProps) {
                            String dpIri = dp.getOrDefault("iri", baseUri + "dp_" + java.util.UUID.randomUUID().toString().substring(0, 8));
                            OWLDataProperty dataProp = df.getOWLDataProperty(IRI.create(dpIri));
                            manager.addAxiom(owlOntology, df.getOWLDeclarationAxiom(dataProp));
                            dbDataPropIriSet.add(dpIri);
                            String dpLabel = dp.get("label");
                            if (dpLabel != null && !dpLabel.isBlank()) {
                                OWLAnnotationAssertionAxiom labelAxiom = df.getOWLAnnotationAssertionAxiom(
                                        dataProp.getIRI(), df.getOWLAnnotation(df.getRDFSLabel(),
                                                df.getOWLLiteral(dpLabel, "zh")));
                                manager.addAxiom(owlOntology, labelAxiom);
                            }
                            if (domainCls != null) {
                                manager.addAxiom(owlOntology, df.getOWLDataPropertyDomainAxiom(dataProp, domainCls));
                            }
                            String dpRange = dp.get("range");
                            if (dpRange == null || dpRange.isBlank()) dpRange = dp.get("dataType");
                            dpRange = expandXsdTypeUri(dpRange);
                            if (dpRange != null && !dpRange.isBlank()) {
                                OWLDatatype datatype = df.getOWLDatatype(IRI.create(dpRange));
                                manager.addAxiom(owlOntology, df.getOWLDataPropertyRangeAxiom(dataProp, datatype));
                            } else {
                                manager.addAxiom(owlOntology, df.getOWLDataPropertyRangeAxiom(dataProp, df.getStringOWLDatatype()));
                            }
                        }
                    } catch (Exception e) {
                        log.warn("解析 ObjectType {} 的 propertiesJson 失败: {}", ot.getId(), e.getMessage());
                    }
                }
            }

            // 尝试从 TTL 文件中加载个体（Named Individuals）和数据属性声明以支持实例推理
            if (ontology.getTtlPath() != null && Files.exists(Paths.get(ontology.getTtlPath()))) {
                try {
                    OWLOntologyManager ttlManager = OWLManager.createOWLOntologyManager();
                    OWLOntology ttlOntology = ttlManager.loadOntologyFromOntologyDocument(
                            IRI.create(Paths.get(ontology.getTtlPath()).toUri()));
                    int individualCount = 0;
                    int dpCount = 0;
                    for (OWLAxiom axiom : ttlOntology.getAxioms()) {
                        if (axiom instanceof OWLDeclarationAxiom) {
                            OWLDeclarationAxiom decl = (OWLDeclarationAxiom) axiom;
                            if (decl.getEntity() instanceof OWLNamedIndividual) {
                                manager.addAxiom(owlOntology, decl);
                                individualCount++;
                            } else if (decl.getEntity() instanceof OWLDataProperty) {
                                // 跳过已从 propertiesJson 构建的数据属性声明，避免重复
                                String propIri = decl.getEntity().getIRI().toString();
                                if (!dbDataPropIriSet.contains(propIri)) {
                                    manager.addAxiom(owlOntology, decl);
                                    dpCount++;
                                }
                            }
                        } else if (axiom instanceof OWLClassAssertionAxiom
                                || axiom instanceof OWLObjectPropertyAssertionAxiom
                                || axiom instanceof OWLDataPropertyAssertionAxiom
                                || axiom instanceof OWLDataPropertyDomainAxiom) {
                            manager.addAxiom(owlOntology, axiom);
                        } else if (axiom instanceof OWLDataPropertyRangeAxiom) {
                            // 跳过已从 propertiesJson 构建的 range 声明，避免重复或冲突
                            OWLDataPropertyRangeAxiom rangeAxiom = (OWLDataPropertyRangeAxiom) axiom;
                            String propIri = rangeAxiom.getProperty().asOWLDataProperty().getIRI().toString();
                            if (!dbDataPropIriSet.contains(propIri)) {
                                manager.addAxiom(owlOntology, axiom);
                            }
                        } else if (axiom instanceof OWLSubDataPropertyOfAxiom) {
                            manager.addAxiom(owlOntology, axiom);
                        } else if (axiom instanceof org.semanticweb.owlapi.model.SWRLRule) {
                            // SWRL 规则公理：一并导入。否则 doPelletCheck 里 getAxioms(SWRL_RULE) 恒为空，
                            // 有 SWRL 规则的本体也会被误报「当前本体未定义 SWRL 规则（swrl:Imp）」。
                            manager.addAxiom(owlOntology, axiom);
                        }
                    }
                    if (individualCount > 0 || dpCount > 0) {
                        log.info("从 TTL 文件加载了 {} 个个体和 {} 个数据属性声明到本体中，用于 Pellet 推理", individualCount, dpCount);
                    }
                } catch (Exception e) {
                    log.warn("加载 TTL 文件中的个体和数据属性失败，继续使用 DB 数据进行推理: {}", e.getMessage());
                }
            }

            normalizeDatatypes(owlOntology);

            return doPelletCheck(owlOntology);

        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("Pellet 推理失败", e);
            throw new BusinessException("Pellet 推理失败: " + e.getMessage());
        }
    }

    /**
     * 核心推理逻辑：使用 Pellet 对 OWL API 本体执行一致性检查
     */
    private HermiTCheckResult doPelletCheck(OWLOntology owlOntology) {
        try {
            OWLReasonerFactory pelletFactory = new PelletReasonerFactory();
            OWLReasoner reasoner = pelletFactory.createReasoner(owlOntology);
            OWLDataFactory df = owlOntology.getOWLOntologyManager().getOWLDataFactory();

            long startPrep = System.currentTimeMillis();
            boolean timedOut = precomputeWithTimeout(reasoner, pelletReasonTimeoutSec);
            if (timedOut) {
                long prepTime = System.currentTimeMillis() - startPrep;
                log.warn("Pellet 一致性检查推理超时（{}s），跳过详细推断（本体可能过于复杂）", pelletReasonTimeoutSec);
                return HermiTCheckResult.builder()
                        .timedOut(true)
                        .consistent(false)
                        .inconsistencies(new ArrayList<>(java.util.List.of(
                                "Pellet 推理超时（" + pelletReasonTimeoutSec + "s），本体可能过于复杂，已跳过详细推断")))
                        .reasonerName("Pellet")
                        .reasonerVersion("2.6.5")
                        .preparationTimeMs(prepTime)
                        .build();
            }
            long prepTime = System.currentTimeMillis() - startPrep;
            log.info("Pellet 预计算完成, 耗时: {}ms", prepTime);

            boolean consistent = reasoner.isConsistent();
            log.info("Pellet 一致性检查结果: {}", consistent);

            List<String> inconsistencies = new ArrayList<>();
            List<String> unsatisfiableClasses = new ArrayList<>();
            Map<String, List<String>> inferredHierarchy = new LinkedHashMap<>();
            Map<String, List<String>> inferredPropertyHierarchy = new LinkedHashMap<>();

            if (!consistent) {
                inconsistencies.add("本体不一致: 存在逻辑矛盾，请检查类定义、属性约束或个体声明");

                try {
                    for (OWLClass cls : owlOntology.getClassesInSignature()) {
                        if (!reasoner.isSatisfiable(cls)) {
                            String name = new SimpleShortFormProvider().getShortForm(cls);
                            unsatisfiableClasses.add(name + " (" + cls.getIRI() + ")");
                        }
                    }
                } catch (Exception ignored) {}
                logDatatypeMismatchDiagnostics(owlOntology);
            }

            // 检查不可满足类
            if (consistent) {
                ShortFormProvider sfp = new SimpleShortFormProvider();
                for (OWLClass cls : owlOntology.getClassesInSignature()) {
                    if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                    if (!reasoner.isSatisfiable(cls)) {
                        String name = sfp.getShortForm(cls);
                        unsatisfiableClasses.add(name + " (" + cls.getIRI() + ")");
                        inconsistencies.add("不可满足类: " + name + " 被推断为等同于 owl:Nothing");
                    }
                }
            }

            // 推断类层次结构
            ShortFormProvider sfp = new SimpleShortFormProvider();
            for (OWLClass cls : owlOntology.getClassesInSignature()) {
                if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                NodeSet<OWLClass> subClasses = reasoner.getSubClasses(cls, false);
                List<String> subClassNames = subClasses.entities()
                        .filter(c -> !c.isOWLNothing())
                        .map(c -> sfp.getShortForm(c))
                        .sorted()
                        .collect(Collectors.toList());
                if (!subClassNames.isEmpty()) {
                    inferredHierarchy.put(sfp.getShortForm(cls), subClassNames);
                }
            }

            // 推断对象属性层次
            for (OWLObjectProperty prop : owlOntology.getObjectPropertiesInSignature()) {
                if (prop.isOWLTopObjectProperty() || prop.isOWLBottomObjectProperty()) continue;
                NodeSet<OWLObjectPropertyExpression> subProps = reasoner.getSubObjectProperties(prop, false);
                List<String> subPropNames = subProps.entities()
                        .filter(p -> !p.isOWLBottomObjectProperty())
                        .map(p -> p instanceof OWLObjectProperty ? sfp.getShortForm((OWLObjectProperty) p) : p.toString())
                        .sorted()
                        .collect(Collectors.toList());
                if (!subPropNames.isEmpty()) {
                    inferredPropertyHierarchy.put(sfp.getShortForm(prop), subPropNames);
                }
            }

            // 等价类检测
            Map<String, List<String>> equivalentClasses = new LinkedHashMap<>();
            for (OWLClass cls : owlOntology.getClassesInSignature()) {
                if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                try {
                    org.semanticweb.owlapi.reasoner.Node<OWLClass> equiv = reasoner.getEquivalentClasses(cls);
                    List<String> equivNames = equiv.entities()
                            .filter(c -> !c.equals(cls) && !c.isOWLThing() && !c.isOWLNothing())
                            .map(c -> sfp.getShortForm(c))
                            .sorted()
                            .collect(Collectors.toList());
                    if (!equivNames.isEmpty()) {
                        equivalentClasses.put(sfp.getShortForm(cls), equivNames);
                    }
                } catch (Exception ignored) {}
            }

            // 互斥类检测
            Map<String, List<String>> disjointClasses = new LinkedHashMap<>();
            for (OWLClass cls : owlOntology.getClassesInSignature()) {
                if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                try {
                    NodeSet<OWLClass> disjoint = reasoner.getDisjointClasses(cls);
                    List<String> disjointNames = disjoint.entities()
                            .filter(c -> !c.isOWLNothing())
                            .map(c -> sfp.getShortForm(c))
                            .sorted()
                            .collect(Collectors.toList());
                    if (!disjointNames.isEmpty()) {
                        disjointClasses.put(sfp.getShortForm(cls), disjointNames);
                    }
                } catch (Exception ignored) {}
            }

            // 互斥冲突检测
            if (!consistent && !unsatisfiableClasses.isEmpty()) {
                for (OWLClass cls : owlOntology.getClassesInSignature()) {
                    if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                    if (!reasoner.isSatisfiable(cls)) {
                        try {
                            NodeSet<OWLClass> disjoint = reasoner.getDisjointClasses(cls);
                            for (OWLClass dc : disjoint.entities().collect(Collectors.toList())) {
                                if (!dc.isOWLNothing()) {
                                    inconsistencies.add("互斥冲突: " + sfp.getShortForm(cls)
                                            + " 与 " + sfp.getShortForm(dc) + " 声明互斥，但存在个体同时属于两者");
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }

            // 推断超类
            Map<String, List<String>> inferredSuperClasses = new LinkedHashMap<>();
            for (OWLClass cls : owlOntology.getClassesInSignature()) {
                if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                try {
                    NodeSet<OWLClass> superClasses = reasoner.getSuperClasses(cls, false);
                    List<String> superClassNames = superClasses.entities()
                            .filter(c -> !c.isOWLThing())
                            .map(c -> sfp.getShortForm(c))
                            .sorted()
                            .collect(Collectors.toList());
                    if (!superClassNames.isEmpty()) {
                        inferredSuperClasses.put(sfp.getShortForm(cls), superClassNames);
                    }
                } catch (Exception ignored) {}
            }

            // 实例归属判断
            Map<String, List<String>> inferredIndividualTypes = new LinkedHashMap<>();
            Map<String, List<String>> classInstances = new LinkedHashMap<>();
            int totalIndividuals = 0;

            try {
                for (OWLNamedIndividual individual : owlOntology.getIndividualsInSignature()) {
                    totalIndividuals++;
                    try {
                        NodeSet<OWLClass> types = reasoner.getTypes(individual, false);
                        List<String> typeNames = types.entities()
                                .filter(c -> !c.isOWLThing())
                                .map(c -> sfp.getShortForm(c))
                                .sorted()
                                .collect(Collectors.toList());
                        if (!typeNames.isEmpty()) {
                            inferredIndividualTypes.put(sfp.getShortForm(individual), typeNames);
                        }
                    } catch (Exception ignored) {}
                }

                for (OWLClass cls : owlOntology.getClassesInSignature()) {
                    if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                    try {
                        NodeSet<OWLNamedIndividual> instances = reasoner.getInstances(cls, false);
                        List<String> instanceNames = instances.entities()
                                .map(i -> sfp.getShortForm(i))
                                .sorted()
                                .collect(Collectors.toList());
                        if (!instanceNames.isEmpty()) {
                            classInstances.put(sfp.getShortForm(cls), instanceNames);
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception e) {
                log.warn("Pellet 实例推理部分失败: {}", e.getMessage());
            }

            // 属性与关系推导
            Map<String, List<String>> propertyCharacteristics = new LinkedHashMap<>();
            Map<String, String> inverseProperties = new LinkedHashMap<>();
            Map<String, List<String>> equivalentProperties = new LinkedHashMap<>();

            for (OWLObjectProperty prop : owlOntology.getObjectPropertiesInSignature()) {
                if (prop.isOWLTopObjectProperty() || prop.isOWLBottomObjectProperty()) continue;
                String propName = sfp.getShortForm(prop);
                List<String> characteristics = new ArrayList<>();

                try {
                    if (reasoner.isEntailed(df.getOWLFunctionalObjectPropertyAxiom(prop))) {
                        characteristics.add("函数性(Functional)");
                    }
                    if (reasoner.isEntailed(df.getOWLInverseFunctionalObjectPropertyAxiom(prop))) {
                        characteristics.add("反函数性(InverseFunctional)");
                    }
                    if (reasoner.isEntailed(df.getOWLTransitiveObjectPropertyAxiom(prop))) {
                        characteristics.add("传递性(Transitive)");
                    }
                    if (reasoner.isEntailed(df.getOWLSymmetricObjectPropertyAxiom(prop))) {
                        characteristics.add("对称性(Symmetric)");
                    }
                    if (reasoner.isEntailed(df.getOWLAsymmetricObjectPropertyAxiom(prop))) {
                        characteristics.add("非对称性(Asymmetric)");
                    }
                    if (reasoner.isEntailed(df.getOWLIrreflexiveObjectPropertyAxiom(prop))) {
                        characteristics.add("非自反性(Irreflexive)");
                    }
                    if (reasoner.isEntailed(df.getOWLReflexiveObjectPropertyAxiom(prop))) {
                        characteristics.add("自反性(Reflexive)");
                    }
                } catch (Exception e) {
                    log.debug("Pellet 属性特征检测失败 ({}): {}", propName, e.getMessage());
                }

                if (!characteristics.isEmpty()) {
                    propertyCharacteristics.put(propName, characteristics);
                }

                // 逆属性
                try {
                    org.semanticweb.owlapi.reasoner.Node<OWLObjectPropertyExpression> inverseProps = reasoner.getInverseObjectProperties(prop);
                    List<String> inverseNames = inverseProps.entities()
                            .filter(p -> !p.isOWLBottomObjectProperty())
                            .map(p -> p instanceof OWLObjectProperty ? sfp.getShortForm((OWLObjectProperty) p) : p.toString())
                            .sorted()
                            .collect(Collectors.toList());
                    if (!inverseNames.isEmpty()) {
                        inverseProperties.put(propName, String.join(", ", inverseNames));
                    }
                } catch (Exception ignored) {}

                // 等价属性
                try {
                    org.semanticweb.owlapi.reasoner.Node<OWLObjectPropertyExpression> equivProps = reasoner.getEquivalentObjectProperties(prop);
                    List<String> equivNames = equivProps.entities()
                            .filter(p -> !p.equals(prop) && !p.isOWLTopObjectProperty() && !p.isOWLBottomObjectProperty())
                            .map(p -> p instanceof OWLObjectProperty ? sfp.getShortForm((OWLObjectProperty) p) : p.toString())
                            .sorted()
                            .collect(Collectors.toList());
                    if (!equivNames.isEmpty()) {
                        equivalentProperties.put(propName, equivNames);
                    }
                } catch (Exception ignored) {}
            }

            int totalClasses = (int) owlOntology.classesInSignature().count();
            int totalObjProps = (int) owlOntology.objectPropertiesInSignature().count();
            int totalDataProps = (int) owlOntology.dataPropertiesInSignature().count();
            int totalAxioms = owlOntology.getAxiomCount();

            // ==================== 能力5: 数据属性推导 ====================
            Map<String, List<String>> inferredDataPropertyHierarchy = new LinkedHashMap<>();
            Map<String, List<String>> dataPropertyDomains = new LinkedHashMap<>();
            for (OWLDataProperty dp : owlOntology.getDataPropertiesInSignature()) {
                if (dp.isOWLTopDataProperty() || dp.isOWLBottomDataProperty()) continue;
                String dpName = sfp.getShortForm(dp);
                // 推断子数据属性
                try {
                    NodeSet<OWLDataProperty> subProps = reasoner.getSubDataProperties(dp, false);
                    List<String> subNames = subProps.entities()
                            .filter(p -> !p.isOWLBottomDataProperty() && !p.equals(dp))
                            .map(p -> sfp.getShortForm(p))
                            .sorted()
                            .collect(Collectors.toList());
                    if (!subNames.isEmpty()) {
                        inferredDataPropertyHierarchy.put(dpName, subNames);
                    }
                } catch (Exception ignored) {}
                // 数据属性的定义域
                try {
                    NodeSet<OWLClass> domainNodes = reasoner.getDataPropertyDomains(dp, false);
                    List<String> domainNames = domainNodes.entities()
                            .filter(c -> !c.isOWLThing() && !c.isOWLNothing())
                            .map(c -> sfp.getShortForm(c))
                            .sorted()
                            .collect(Collectors.toList());
                    if (!domainNames.isEmpty()) {
                        dataPropertyDomains.put(dpName, domainNames);
                    }
                } catch (Exception ignored) {}
            }

            // ==================== 能力6: SWRL 规则推导 ====================
            List<String> swrlRuleResults = new ArrayList<>();
            try {
                // 检查本体中是否包含 SWRL 规则（swrl:Imp 公理）
                var swrlAxioms = owlOntology.getAxioms(org.semanticweb.owlapi.model.AxiomType.SWRL_RULE);
                if (!swrlAxioms.isEmpty()) {
                    for (var rule : swrlAxioms) {
                        String ruleStr = rule.toString();
                        swrlRuleResults.add("SWRL 规则: " + (ruleStr.length() > 200 ? ruleStr.substring(0, 200) + "..." : ruleStr));
                    }
                    log.info("Pellet 检测到 {} 条 SWRL 规则", swrlAxioms.size());
                } else {
                    swrlRuleResults.add("当前本体未定义 SWRL 规则（swrl:Imp），如需规则推理请在 TTL 中声明 SWRL 规则");
                }
            } catch (Exception e) {
                log.debug("SWRL 规则检测失败: {}", e.getMessage());
                swrlRuleResults.add("SWRL 规则检测不支持或失败: " + e.getMessage());
            }

            return HermiTCheckResult.builder()
                    .consistent(consistent)
                    .unsatisfiableClasses(unsatisfiableClasses)
                    .inconsistencies(inconsistencies)
                    .inferredHierarchy(inferredHierarchy)
                    .inferredPropertyHierarchy(inferredPropertyHierarchy)
                    .equivalentClasses(equivalentClasses)
                    .disjointClasses(disjointClasses)
                    .inferredSuperClasses(inferredSuperClasses)
                    .totalIndividuals(totalIndividuals)
                    .inferredIndividualTypes(inferredIndividualTypes)
                    .classInstances(classInstances)
                    .propertyCharacteristics(propertyCharacteristics)
                    .inverseProperties(inverseProperties)
                    .equivalentProperties(equivalentProperties)
                    .inferredDataPropertyHierarchy(inferredDataPropertyHierarchy)
                    .dataPropertyDomains(dataPropertyDomains)
                    .swrlRuleResults(swrlRuleResults)
                    .totalClasses(totalClasses)
                    .totalObjectProperties(totalObjProps)
                    .totalDatatypeProperties(totalDataProps)
                    .totalAxioms(totalAxioms)
                    .reasonerName("Pellet")
                    .reasonerVersion("2.6.5")
                    .preparationTimeMs(prepTime)
                    .build();

        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("Pellet 推理执行异常", e);
            throw new BusinessException("Pellet 推理失败: " + e.getMessage());
        }
    }

    /**
     * 对 OWLOntology 中的数据属性断言进行标准化，解决数值类型不匹配问题。
     * Turtle 语法中 0.4883 解析为 xsd:decimal、5 解析为 xsd:integer，
     * 但本体中属性 range 可能定义为 xsd:double/xsd:float 等其他数值类型。
     * 覆盖 integer/decimal/double/float 及所有整数子类型的交叉转换。
     * Pellet 会严格校验数据类型并拒绝推理不一致本体，因此需要在推理前归一化。
     */
    private void normalizeDatatypes(OWLOntology ontology) {
        normalizeDatatypes(ontology, null);
    }

    /**
     * 标准化数据类型，支持 logSink 回调输出到 UI。
     * <p>
     * 处理以下情况以避免 Pellet 因数据类型不匹配/值格式违规而判定本体不一致：
     * <ol>
     *   <li>实例值是字符串但属性声明为数值类型 → 尝试转数值，失败则移除断言</li>
     *   <li>实例值有具体类型但属性声明为 string → 转字符串</li>
     *   <li>数值类型间不匹配 → 交叉转换</li>
     *   <li>类型匹配但字面值违反数据类型词法约束 → 移除断言（Pellet 严格校验）</li>
     * </ol>
     */
    private void normalizeDatatypes(OWLOntology ontology, BiConsumer<String, String> logSink) {
        OWLOntologyManager manager = ontology.getOWLOntologyManager();
        OWLDataFactory df = manager.getOWLDataFactory();
        String xsdNs = "http://www.w3.org/2001/XMLSchema#";
        // 与实例化加载/推理写回同口径：无时区 datetime 是否补 +08:00（北京时间）
        final String tzSuffix = resolveAppendBeijingOffset() ? "+08:00" : "";

        Map<OWLDataProperty, OWLDatatype> propertyRanges = new HashMap<>();
        for (OWLDataPropertyRangeAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_RANGE)) {
            if (axiom.getRange() instanceof OWLDatatype) {
                propertyRanges.put(axiom.getProperty().asOWLDataProperty(), (OWLDatatype) axiom.getRange());
            }
        }

        if (propertyRanges.isEmpty()) return;

        int stringToNumeric = 0;
        int typedToString = 0;
        int numericMismatch = 0;
        int invalidRemoved = 0;
        int valueViolationRemoved = 0;
        int dateTimeFixed = 0;
        int dateFixed = 0;
        int dateTimeToDate = 0;
        int dateToDateTime = 0;
        int integerToDurationRemoved = 0;
        int stringToDateTime = 0;
        int stringToBoolean = 0;
        int skippedNoRange = 0;
        int skippedNoLiteralType = 0;
        int fallthroughCount = 0;
        List<String> fallthroughSamples = new ArrayList<>();
        List<OWLOntologyChange> changes = new ArrayList<>();
        OWLDatatype xsdStringType = df.getOWLDatatype(xsdNs + "string");
        OWLDatatype xsdDateTimeType = df.getOWLDatatype(xsdNs + "dateTime");
        OWLDatatype xsdDateType = df.getOWLDatatype(xsdNs + "date");

        for (OWLDataPropertyAssertionAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION)) {
            OWLLiteral literal = axiom.getObject();
            OWLDatatype literalType = literal.getDatatype();
            OWLDatatype expectedType = propertyRanges.get(axiom.getProperty().asOWLDataProperty());

            if (expectedType == null) { skippedNoRange++; continue; }
            if (literalType == null) { skippedNoLiteralType++; continue; }

            // 情况0：类型匹配但字面值违反数据类型词法约束 → 尝试自动修复或移除断言
            // Pellet 会严格校验值内容，即使类型名匹配也会因值无效而判定不一致
            // 注意：必须用 IRI 比较而非 OWLDatatype.equals()，因为 OWLAPI 中
            // Turtle 解析出的字面量类型与 Range 公理声明的类型可能是不同的 Java 对象
            // （如 OWL2Datatype 枚举 vs OWLDatatypeImpl），equals() 会返回 false
            if (literalType.getIRI().equals(expectedType.getIRI())) {
                String violation = checkLiteralValueValid(literal.getLiteral(), expectedType);
                if (violation != null) {
                    // 尝试自动修复常见格式问题
                    OWLLiteral corrected = tryAutoCorrectLiteral(df, literal, literalType,
                            xsdDateTimeType, xsdDateType);
                    if (corrected != null) {
                        OWLDataPropertyAssertionAxiom newAxiom = df.getOWLDataPropertyAssertionAxiom(
                                axiom.getProperty(), axiom.getSubject(), corrected);
                        changes.add(new RemoveAxiom(ontology, axiom));
                        changes.add(new AddAxiom(ontology, newAxiom));
                        if (literalType.equals(xsdDateTimeType)) dateTimeFixed++;
                        else if (literalType.equals(xsdDateType)) dateFixed++;
                    } else {
                        changes.add(new RemoveAxiom(ontology, axiom));
                        valueViolationRemoved++;
                    }
                }
                continue;
            }

            String litUri = literalType.getIRI().toString();
            String expUri = expectedType.getIRI().toString();
            boolean litIsString = litUri.equals(xsdNs + "string");
            boolean expIsString = expUri.equals(xsdNs + "string");

            OWLLiteral newLiteral = null;
            boolean removeAxiom = false;

            // 情况1：实例值是纯字符串，但属性声明为数值类型 → 尝试转数值
            if (litIsString && !expIsString && isXsdNumericType(expUri)) {
                String rawValue = literal.getLiteral();
                // 提前校验：OWLAPI 的 getOWLLiteral 不校验词法，若值本身不合法，
                // 创建出的字面量会直接导致 Pellet 报不一致。先拦截明显非数值内容。
                String preCheck = detectNonNumericContent(rawValue);
                if (preCheck != null) {
                    removeAxiom = true;
                    invalidRemoved++;
                } else {
                    // 防御：字面值含小数点但目标是整数类型 → 四舍五入取整
                    // 否则 df.getOWLLiteral 会生成 "15000000.0"^^xsd:integer 这类词法违规字面量，
                    // 直接导致 Pellet 报本体不一致（与情况3 的兜底逻辑保持一致）
                    if (rawValue.contains(".") && isXsdIntegerType(expUri)) {
                        try {
                            double d = Double.parseDouble(rawValue);
                            rawValue = String.valueOf(Math.round(d));
                        } catch (NumberFormatException nfe) {
                            removeAxiom = true;
                            invalidRemoved++;
                        }
                    }
                    if (!removeAxiom) {
                        try {
                            newLiteral = df.getOWLLiteral(rawValue, expectedType);
                            stringToNumeric++;
                        } catch (Exception ignored) {
                            // 无法转换（如"南非"→xsd:decimal）→ 移除该断言，避免Pellet报本体不一致
                            removeAxiom = true;
                            invalidRemoved++;
                        }
                    }
                }
            }
            // 情况1b：实例值是纯字符串但属性声明为 boolean → 转布尔值
            // RML/LLM 常把布尔属性输出为 "true"/"false"^^string，直接流入 Pellet 会报
            // "The literal value does not satisfy the datatype restriction" 导致本体不一致
            else if (litIsString && expUri.equals(xsdNs + "boolean")) {
                Boolean boolVal = parseBooleanLiteral(literal.getLiteral());
                if (boolVal != null) {
                    try {
                        newLiteral = df.getOWLLiteral(boolVal ? "true" : "false", expectedType);
                        stringToBoolean++;
                    } catch (Exception ignored) {
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                } else {
                    // 无法识别为布尔值（如 "是"/"否" 之外的任意文本）→ 移除断言
                    removeAxiom = true;
                    invalidRemoved++;
                }
            }
            // 情况2：实例值有具体类型（如 date、integer），但属性声明为 string → 转字符串
            else if (expIsString && !litIsString) {
                try {
                    newLiteral = df.getOWLLiteral(literal.getLiteral(), xsdStringType);
                    typedToString++;
                } catch (Exception ignored) {}
            }
            // 情况3：数值类型间不匹配（integer↔decimal↔double↔float）
            else if (isXsdNumericMismatch(literalType, expectedType)) {
                OWLDatatype targetType = expectedType;
                String lexicalValue = literal.getLiteral();
                // 防御：如果字面值包含小数点但目标是整数类型，四舍五入取整
                // OWLAPI 允许创建 "110.5"^^xsd:integer（不校验词法），
                // 但 Pellet 推理时会因词法无效而报本体不一致
                if (lexicalValue.contains(".") && isXsdIntegerType(expUri)) {
                    try {
                        double d = Double.parseDouble(lexicalValue);
                        lexicalValue = String.valueOf(Math.round(d));
                        targetType = df.getOWLDatatype(xsdNs + "integer");
                    } catch (NumberFormatException nfe) {
                        // 无法解析为数字，跳过转换直接移除
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                }
                if (!removeAxiom) {
                    try {
                        newLiteral = df.getOWLLiteral(lexicalValue, targetType);
                        numericMismatch++;
                    } catch (Exception ignored) {
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                }
            }
            // 情况4：实例值类型为 dateTime 但属性声明为 date → 截取日期部分
            // LLM 常对 xsd:date 属性输出 "YYYY-MM-DD HH:MM:SS"^^xsd:dateTime 格式
            else if (litUri.equals(xsdNs + "dateTime") && expUri.equals(xsdNs + "date")) {
                String datePart = literal.getLiteral();
                // 从 dateTime 格式中提取日期部分（前10个字符 YYYY-MM-DD）
                if (datePart.length() >= 10) {
                    String extractedDate = datePart.substring(0, 10);
                    try {
                        java.time.LocalDate.parse(extractedDate);
                        newLiteral = df.getOWLLiteral(extractedDate, expectedType);
                        dateTimeToDate++;
                    } catch (Exception ignored) {
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                } else {
                    removeAxiom = true;
                    invalidRemoved++;
                }
            }
            // 情况5：实例值类型为整数但属性声明为 duration → 语义不兼容，移除断言
            // duration 要求 ISO 8601 格式（PT1H30M），无法从毫秒数值自动转换
            else if (isXsdIntegerType(litUri) && expUri.equals(xsdNs + "duration")) {
                removeAxiom = true;
                integerToDurationRemoved++;
            }
            // 情况6：实例值是纯字符串但属性声明为 dateTime 或 date → 尝试解析转换
            // LLM 常输出中文日期格式 "2023年01月17日" 作为 dateTime/date 属性值
            else if (litIsString && (expUri.equals(xsdNs + "dateTime") || expUri.equals(xsdNs + "date"))) {
                String rawValue = literal.getLiteral();
                String isoValue = tryParseChineseDate(rawValue);
                if (isoValue != null) {
                    try {
                        if (expUri.equals(xsdNs + "dateTime")) {
                            java.time.LocalDate.parse(isoValue);
                            newLiteral = df.getOWLLiteral(isoValue + "T00:00:00" + tzSuffix, expectedType);
                        } else {
                            java.time.LocalDate.parse(isoValue);
                            newLiteral = df.getOWLLiteral(isoValue, expectedType);
                        }
                        stringToDateTime++;
                    } catch (Exception ignored) {
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                } else {
                    // 非中文日期格式的普通字符串 → 尝试直接解析为标准 ISO 格式
                    try {
                        if (expUri.equals(xsdNs + "dateTime")) {
                            java.time.OffsetDateTime.parse(rawValue);
                        } else {
                            java.time.LocalDate.parse(rawValue);
                        }
                        newLiteral = df.getOWLLiteral(rawValue, expectedType);
                        stringToDateTime++;
                    } catch (Exception ignored) {
                        removeAxiom = true;
                        invalidRemoved++;
                    }
                }
            }
            // 情况7：实例值是 date/dateTime 但属性声明为数值类型 → 语义不兼容，移除断言
            // RML 映射可能把日期列映射成 date/dateTime 字面量，但属性 range 声明为 integer 等，
            // 无通用转换规则，直接移除避免流入 Pellet 报本体不一致（与情况5 integer→duration 同理）。
            else if ((litUri.equals(xsdNs + "date") || litUri.equals(xsdNs + "dateTime"))
                    && isXsdNumericType(expUri)) {
                removeAxiom = true;
                invalidRemoved++;
            }
            // 情况8：实例值是 date 但属性声明为 dateTime → 补 00:00:00（按开关补 +08:00）
            // 常见于 "YYYY-MM-DD"^^date 映射到 range=dateTime 的属性；值本身非法（如紧凑 20260804）则移除。
            else if (litUri.equals(xsdNs + "date") && expUri.equals(xsdNs + "dateTime")) {
                String dateVal = literal.getLiteral();
                try {
                    java.time.LocalDate.parse(dateVal);
                    newLiteral = df.getOWLLiteral(dateVal + "T00:00:00" + tzSuffix, expectedType);
                    dateToDateTime++;
                } catch (Exception ignored) {
                    removeAxiom = true;
                    invalidRemoved++;
                }
            }

            if (removeAxiom) {
                changes.add(new RemoveAxiom(ontology, axiom));
            } else if (newLiteral != null) {
                OWLDataPropertyAssertionAxiom newAxiom = df.getOWLDataPropertyAssertionAxiom(
                        axiom.getProperty(), axiom.getSubject(), newLiteral);
                changes.add(new RemoveAxiom(ontology, axiom));
                changes.add(new AddAxiom(ontology, newAxiom));
            } else {
                // 所有 case 均未命中：断言未被处理，将直接流入 Pellet
                fallthroughCount++;
                if (fallthroughSamples.size() < 20) {
                    String propName = axiom.getProperty().asOWLDataProperty().getIRI().getShortForm();
                    String litType = literalType.getIRI().getShortForm();
                    String expType = expectedType.getIRI().getShortForm();
                    String val = literal.getLiteral();
                    if (val.length() > 50) val = val.substring(0, 50) + "...";
                    fallthroughSamples.add(String.format("%s=\"%s\"^^%s rang=%s",
                            propName, val, litType, expType));
                }
            }
        }

        if (!changes.isEmpty()) {
            manager.applyChanges(changes);
            String summary = String.format(
                    "数据类型标准化: string→数值=%d, 有类型→string=%d, 数值交叉转换=%d, 无效断言移除=%d, "
                            + "值违规移除=%d, dateTime修正=%d, date修正=%d, "
                            + "dateTime→date=%d, date→dateTime=%d, integer→duration移除=%d, string→dateTime=%d, string→boolean=%d, "
                            + "无range跳过=%d, 无literalType跳过=%d, 漏穿未处理=%d",
                    stringToNumeric, typedToString, numericMismatch, invalidRemoved,
                    valueViolationRemoved, dateTimeFixed, dateFixed,
                    dateTimeToDate, dateToDateTime, integerToDurationRemoved, stringToDateTime, stringToBoolean,
                    skippedNoRange, skippedNoLiteralType, fallthroughCount);
            log.info(summary);
            if (fallthroughCount > 0) {
                log.warn("[Pellet] 发现 {} 条断言未被 normalizeDatatypes 任何 case 处理（将直接流入Pellet），"
                        + "前{}条: {}", fallthroughCount,
                        Math.min(fallthroughSamples.size(), fallthroughCount),
                        String.join("; ", fallthroughSamples.subList(0,
                                Math.min(fallthroughSamples.size(), fallthroughCount))));
            }
            int total = stringToNumeric + typedToString + numericMismatch + invalidRemoved
                    + valueViolationRemoved + dateTimeFixed + dateFixed
                    + dateTimeToDate + dateToDateTime + integerToDurationRemoved + stringToDateTime
                    + stringToBoolean;
            if (logSink != null && total > 0) {
                logSink.accept("info", summary);
            }
        }
    }

    /**
     * 修复小数被错误标记为整数类型（xsd:integer/int/long等）的字面量，
     * 将其 datatype 转为 xsd:decimal。
     *
     * 在 TTL 加载到 TDB2 之前调用，确保 Pellet 推理时不会因数据类型不匹配报不一致。
     *
     * @return 修复的字面量数量
     */
    private int fixDecimalLiteralsInModel(Model model) {
        if (model == null || model.isEmpty()) return 0;

        List<Statement> toReplace = new java.util.ArrayList<>();
        for (StmtIterator it = model.listStatements(); it.hasNext(); ) {
            Statement stmt = it.next();
            if (!stmt.getObject().isLiteral()) continue;
            Literal lit = stmt.getLiteral();
            String dtUri = lit.getDatatypeURI();
            if (dtUri == null || !XSD_INTEGER_TYPES.contains(dtUri)) continue;

            String lex = lit.getLexicalForm();
            if (!lex.contains(".")) continue;

            toReplace.add(stmt);
        }

        for (Statement stmt : toReplace) {
            // 先保存值，再删除原语句，避免在已删除的 statement 上读取
            String lex = stmt.getLiteral().getLexicalForm();
            org.apache.jena.rdf.model.Resource subj = stmt.getSubject();
            org.apache.jena.rdf.model.Property pred = stmt.getPredicate();
            model.remove(stmt);
            Literal decimalLit = model.createTypedLiteral(lex,
                    org.apache.jena.datatypes.xsd.XSDDatatype.XSDdecimal);
            model.add(subj, pred, decimalLit);
        }

        if (!toReplace.isEmpty()) {
            log.info("[fixDecimalLiteralsInModel] 修复 {} 条 integer→decimal (含小数: {})",
                    toReplace.size(),
                    toReplace.stream().limit(5)
                            .map(s -> s.getLiteral().getLexicalForm())
                            .collect(java.util.stream.Collectors.joining(", ")));
        }
        return toReplace.size();
    }

    /**
     * 对内存 Model 中的字面量做与流式加载 sink 一致的校验/规范化（见 {@link #normalizeLiteralNode}）：
     * 整数带小数/指数转 decimal、temporal 补秒/补时区、其它 XSD 类型词法非法降级为字符串。
     * 在 deltaModel 被追加进 TDB2 / 送入增量推理前调用，避免其字面量与 TDB2 已落库数据漂移。
     *
     * @return 改写（降级或规范化）的字面量数量
     */
    private int sanitizeLiteralsForLoad(Model model) {
        if (model == null || model.isEmpty()) return 0;

        final boolean appendBeijingOffset = resolveAppendBeijingOffset();
        List<Statement> toReplace = new java.util.ArrayList<>();
        for (StmtIterator it = model.listStatements(); it.hasNext(); ) {
            Statement stmt = it.next();
            if (!stmt.getObject().isLiteral()) continue;
            Node lit = stmt.getObject().asNode();
            Node normalized = normalizeLiteralNode(lit, appendBeijingOffset);
            if (normalized != null && !normalized.equals(lit)) {
                toReplace.add(stmt);
            }
        }

        for (Statement stmt : toReplace) {
            Node normalized = normalizeLiteralNode(stmt.getObject().asNode(), appendBeijingOffset);
            if (normalized == null) continue;
            org.apache.jena.rdf.model.Resource subj = stmt.getSubject();
            org.apache.jena.rdf.model.Property pred = stmt.getPredicate();
            model.remove(stmt);
            model.add(subj, pred, model.asRDFNode(normalized));
        }

        if (!toReplace.isEmpty()) {
            log.info("[sanitizeLiteralsForLoad] 改写 {} 条字面量（类型词法规范化/非法降级）", toReplace.size());
        }
        return toReplace.size();
    }

    /**
     * 对模型中的数值字面量做精度规范化：
     * 1. 消除 product()/sum() 等 Jena builtin 产生的浮点误差
     *    - 近整数值如 55.00000000000001 → 55 (xsd:integer)
     *    - 非整数噪声如 35.300000000000004 → 35.3 (xsd:double)
     * 2. 统一类型：整数等价数值统一转为 xsd:integer，消除同属性类型混用
     * <p>
     * 判断标准：分析词法形式的十进制位数是否远超该值所需的最小精度。
     * 仅靠 double 数值比较无法区分"干净 35.3"和"噪声 35.300000000000004"
     * （两者在 IEEE 754 中可能是同一 double），必须结合词法形式。
     */
    private void normalizeNumericPrecision(Model model) {
        final double EPSILON = 1e-9;
        final int MAX_DECIMALS = 10;
        List<Statement> oldStmts = new ArrayList<>();
        List<Statement> newStmts = new ArrayList<>();

        StmtIterator sit = model.listStatements();
        while (sit.hasNext()) {
            Statement stmt = sit.nextStatement();
            RDFNode obj = stmt.getObject();
            if (!obj.isLiteral()) continue;
            Literal lit = obj.asLiteral();

            // 防御：SWRL 推理产物可能产生词法违规的字面量（如 "30000000.0"^^xsd:integer），
            // lit.getValue() 会触发 Jena 严格校验并抛 DatatypeFormatException。
            // 先通过 getLexicalForm + getDatatypeURI 安全获取值，再尝试解析。
            String lex = lit.getLexicalForm();
            String dtUri = lit.getDatatypeURI();
            double d;
            try {
                Object val = lit.getValue();
                if (val instanceof Number) {
                    d = ((Number) val).doubleValue();
                } else {
                    continue;
                }
            } catch (org.apache.jena.datatypes.DatatypeFormatException e) {
                // 词法违规但可修复：尝试将词法形式解析为 double，后续修正类型
                try {
                    d = Double.parseDouble(lex);
                } catch (NumberFormatException nfe) {
                    // 无法解析，移除该语句
                    oldStmts.add(stmt);
                    newStmts.add(null); // 标记为移除
                    continue;
                }
            }

            // 找到能无损表示此值的最小十进制位数 N（0=整数, 1..MAX=小数）
            int bestN = -1;
            for (int n = 0; n <= MAX_DECIMALS; n++) {
                double factor = Math.pow(10, n);
                double candidate = Math.round(d * factor) / factor;
                if (Math.abs(d - candidate) <= EPSILON) {
                    bestN = n;
                    break;
                }
            }
            if (bestN < 0) continue; // 无法清理（极少见）

            // 通过词法形式判断是否需要修正（避免被 IEEE 754 表示误差干扰）
            lex = lit.getLexicalForm();
            int dotIdx = lex.indexOf('.');
            int lexDecimals = dotIdx >= 0 ? lex.length() - dotIdx - 1 : 0;
            boolean isInteger = (bestN == 0);

            boolean needsCorrection;
            if (isInteger) {
                // 整数：词法有小数点 或 类型非 xsd:integer → 需要修正
                needsCorrection = lexDecimals > 0
                        || !"http://www.w3.org/2001/XMLSchema#integer".equals(lit.getDatatypeURI());
            } else {
                // 非整数：词法小数位远超最佳精度（允许 +2 容差）→ 需要修正
                needsCorrection = lexDecimals > bestN + 2;
            }

            if (!needsCorrection) continue;

            double cleaned = Math.round(d * Math.pow(10, bestN)) / Math.pow(10, bestN);

            Literal corrected;
            if (isInteger) {
                corrected = ResourceFactory.createTypedLiteral(
                        String.valueOf((long) cleaned),
                        org.apache.jena.datatypes.xsd.XSDDatatype.XSDinteger);
            } else {
                corrected = ResourceFactory.createTypedLiteral(
                        String.valueOf(cleaned),
                        org.apache.jena.datatypes.xsd.XSDDatatype.XSDdouble);
            }
            oldStmts.add(stmt);
            newStmts.add(ResourceFactory.createStatement(
                    stmt.getSubject(), stmt.getPredicate(), corrected));
        }
        sit.close();

        for (int i = 0; i < oldStmts.size(); i++) {
            Statement old = oldStmts.get(i);
            model.remove(old.getSubject(), old.getPredicate(), old.getObject());
            Statement replacement = newStmts.get(i);
            if (replacement != null) {
                model.add(replacement);
            }
        }
        if (!oldStmts.isEmpty()) {
            log.info("[Jena-SWRL] 数值精度规范化: {} 条修正（消除浮点误差+统一integer类型）", oldStmts.size());
        }
    }

    /** 判断是否为 XSD 数值类型（包括整数子类型） */
    private boolean isXsdNumericType(String typeUri) {
        String xsdNs = "http://www.w3.org/2001/XMLSchema#";
        return typeUri.equals(xsdNs + "decimal")
                || typeUri.equals(xsdNs + "double") || typeUri.equals(xsdNs + "float")
                || typeUri.equals(xsdNs + "integer") || typeUri.equals(xsdNs + "int")
                || typeUri.equals(xsdNs + "long") || typeUri.equals(xsdNs + "short")
                || typeUri.equals(xsdNs + "byte") || typeUri.equals(xsdNs + "unsignedByte")
                || typeUri.equals(xsdNs + "nonNegativeInteger") || typeUri.equals(xsdNs + "nonPositiveInteger")
                || typeUri.equals(xsdNs + "positiveInteger") || typeUri.equals(xsdNs + "negativeInteger")
                || typeUri.equals(xsdNs + "unsignedInt") || typeUri.equals(xsdNs + "unsignedLong")
                || typeUri.equals(xsdNs + "unsignedShort");
    }

    /**
     * 判断两个字面量数据类型是否属于可互换的 XSD 数值类型。
     * XSD 数值类型层级：
     *   decimal → integer → int/long/short/byte/nonNegativeInteger/positiveInteger/...
     *   double, float（独立于 decimal 分支）
     * 当实例字面量的类型与属性声明的 range 类型不同但属于同一数值体系时，
     * 可以进行无损或近似无损转换，避免 Pellet 因类型不匹配而判定本体不一致。
     */
    private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";

    /** 检查 XSD 类型 URI 是否为整数类型（含所有子类型） */
    private static final Set<String> XSD_INTEGER_TYPES = Set.of(
            "http://www.w3.org/2001/XMLSchema#integer",
            "http://www.w3.org/2001/XMLSchema#int",
            "http://www.w3.org/2001/XMLSchema#long",
            "http://www.w3.org/2001/XMLSchema#short",
            "http://www.w3.org/2001/XMLSchema#byte",
            "http://www.w3.org/2001/XMLSchema#unsignedByte",
            "http://www.w3.org/2001/XMLSchema#nonNegativeInteger",
            "http://www.w3.org/2001/XMLSchema#nonPositiveInteger",
            "http://www.w3.org/2001/XMLSchema#positiveInteger",
            "http://www.w3.org/2001/XMLSchema#negativeInteger",
            "http://www.w3.org/2001/XMLSchema#unsignedInt",
            "http://www.w3.org/2001/XMLSchema#unsignedLong",
            "http://www.w3.org/2001/XMLSchema#unsignedShort");

    private boolean isXsdIntegerType(String typeUri) {
        return XSD_INTEGER_TYPES.contains(typeUri);
    }

    /** temporal 字面量类型：值无法解析为对应类型时会被降级为纯字符串（见 {@link #normalizeTemporalLiteral}）。 */
    private static final Set<String> XSD_TEMPORAL_TYPES = Set.of(
            "http://www.w3.org/2001/XMLSchema#dateTime",
            "http://www.w3.org/2001/XMLSchema#dateTimeStamp",
            "http://www.w3.org/2001/XMLSchema#date",
            "http://www.w3.org/2001/XMLSchema#time",
            "http://www.w3.org/2001/XMLSchema#gYear",
            "http://www.w3.org/2001/XMLSchema#gYearMonth",
            "http://www.w3.org/2001/XMLSchema#gMonth",
            "http://www.w3.org/2001/XMLSchema#gMonthDay",
            "http://www.w3.org/2001/XMLSchema#gDay",
            "http://www.w3.org/2001/XMLSchema#duration",
            "http://www.w3.org/2001/XMLSchema#yearMonthDuration",
            "http://www.w3.org/2001/XMLSchema#dayTimeDuration");

    /**
     * 规范化 temporal 字面量（xsd:dateTime / dateTimeStamp / date / time / gYear 系列 / duration 系列）。
     *
     * <p>源数据常出现「设备名/变压器名等非时间串被误标成 xsd:dateTime」的映射错误，
     * 这类非法字面量在 Jena 查询期每次物化都报 {@code Datatype format exception}，
     * 既刷屏又让时间过滤/排序失效。这里做两件事：</p>
     * <ul>
     *   <li>合法但格式不规范（空格分隔、分钟精度缺秒、无时区）→ 规范化为合法 xsd 字面量；</li>
     *   <li>无法解析为对应 temporal 类型 → 返回 {@code null}，调用方降级为纯字符串。</li>
     * </ul>
     *
     * @return 规范化后的字面量；无法解析时返回 {@code null}
     */
    private static Node normalizeTemporalLiteral(String lex, String dtUri, boolean appendBeijingOffset) {
        String xsd = "http://www.w3.org/2001/XMLSchema#";
        String v = lex == null ? "" : lex.trim();
        if (v.isEmpty()) {
            return null;
        }
        try {
            if ((xsd + "dateTime").equals(dtUri) || (xsd + "dateTimeStamp").equals(dtUri)) {
                String iso = v.indexOf(' ') >= 0 ? v.replace(' ', 'T') : v;
                if (iso.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) {
                    iso += ":00"; // 分钟精度补秒
                }
                // 短时区 +08 / -05 补齐成 XSD/ISO 要求的 +08:00（Java OffsetDateTime 只认带分钟的写法）
                iso = iso.replaceFirst("([+-]\\d{2})$", "$1:00");
                boolean hasOffset = iso.matches(".*T\\d{2}:\\d{2}.*(?:Z|[+-]\\d{2}(?::?\\d{2})?)$");
                if (appendBeijingOffset && !hasOffset
                        && iso.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?")) {
                    iso += "+08:00"; // 无时区补北京时间（全平台统一北京时间，由 tdb2.datetime.append-beijing-offset 控制）
                    hasOffset = true;
                }
                // 无时区的 xsd:dateTime 是合法词法（本地时间）。旧实现无条件用 OffsetDateTime.parse，
                // tdb2.datetime.append-beijing-offset 关闭（默认值）时必然抛异常 → 被降级成 xsd:string，
                // 这就是「本体声明 xsd:dateTime、映射也是 xsd:dateTime，落库却变 string」的根因。
                if (hasOffset) {
                    java.time.OffsetDateTime.parse(iso);
                } else {
                    java.time.LocalDateTime.parse(iso);
                }
                // 保留声明类型本身（dateTimeStamp 不能被悄悄降成 dateTime）
                org.apache.jena.datatypes.RDFDatatype outDt = NodeFactory.getType(dtUri);
                return NodeFactory.createLiteralDT(iso,
                        outDt != null ? outDt : org.apache.jena.datatypes.xsd.XSDDatatype.XSDdateTime);
            }
            if ((xsd + "date").equals(dtUri)) {
                String d = v;
                int t = d.indexOf('T');
                if (t < 0) {
                    t = d.indexOf(' ');
                }
                if (t > 0) {
                    d = d.substring(0, t);
                }
                // 允许可选时区（2026-11-21Z / 2026-11-21+08:00），校验时去掉、落库保留原词法
                java.time.LocalDate.parse(d.replaceFirst("(?:Z|[+-]\\d{2}:\\d{2})$", ""));
                return NodeFactory.createLiteralDT(d, org.apache.jena.datatypes.xsd.XSDDatatype.XSDdate);
            }
            if ((xsd + "time").equals(dtUri)) {
                String t = v;
                if (t.matches("\\d{1,2}:\\d{2}")) {
                    String[] hm = t.split(":");
                    t = String.format("%02d:%02d:00", Integer.parseInt(hm[0]), Integer.parseInt(hm[1]));
                }
                // LocalTime.parse 不认时区（10:00:00+08:00 是合法 xsd:time），统一用 Jena 校验
                org.apache.jena.datatypes.RDFDatatype tdt =
                        org.apache.jena.datatypes.xsd.XSDDatatype.XSDtime;
                return tdt.isValid(t) ? NodeFactory.createLiteralDT(t, tdt) : null;
            }
            // gYear / gYearMonth / gMonth / gMonthDay / gDay / duration 系列：无常见格式修正需求，
            // 直接按 Jena 全局类型表做 lexical 校验（与查询期 NodeValue 物化同一口径），非法即返回 null 降级。
            org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(dtUri);
            if (rdt != null) {
                return rdt.isValid(v) ? NodeFactory.createLiteralDT(v, rdt) : null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    /**
     * 装载前字面量统一规范化（批量 tdbloader 与流式 sink 共用，避免两处口径漂移）。
     *
     * <ol>
     *   <li>整数类型混入小数点/科学计数法（Turtle 里的 {@code 5.0}、JDBC 读出的 {@code 1E3}）→ 转等值 xsd:decimal；</li>
     *   <li>temporal 类型补秒/补零/补时区，解析不了的降级 xsd:string（见 {@link #normalizeTemporalLiteral}）；</li>
     *   <li>其余 XSD 类型按 Jena 全局类型表校验词法，非法降级 xsd:string。</li>
     * </ol>
     *
     * <p>第 3 条是兜底：{@code "12%"^^xsd:double}、奇数长度 hexBinary、超出范围的 byte 等非法类型字面量
     * 一旦落进 TDB2，查询/推理期每次物化都会抛 {@code Datatype format exception}，必须在装载前降级。</p>
     *
     * @return 改写后的节点；无需改写时返回 {@code null}（调用方据此跳过替换）
     */
    private static Node normalizeLiteralNode(Node o, boolean appendBeijingOffset) {
        if (o == null || !o.isLiteral()) {
            return null;
        }
        String dtUri = o.getLiteralDatatypeURI();
        if (dtUri == null) {
            return null; // 普通字面量 / rdf:langString
        }
        String lex = o.getLiteralLexicalForm();
        // 1. 整数词法不允许小数点/指数；能等值表达的转 decimal，不能的交给第 3 条降级
        if (XSD_INTEGER_TYPES.contains(dtUri) && !lex.matches("[+-]?\\d+") && lex.length() <= 64) {
            try {
                return NodeFactory.createLiteralDT(new java.math.BigDecimal(lex).toPlainString(),
                        org.apache.jena.datatypes.xsd.XSDDatatype.XSDdecimal);
            } catch (NumberFormatException ignored) {
                // 非数值内容（设备名误标成整数等）→ 第 3 条校验后降级字符串
            }
        }
        // 2. temporal：补秒/补零/补时区；非法值降级字符串
        if (XSD_TEMPORAL_TYPES.contains(dtUri)) {
            Node normalized = normalizeTemporalLiteral(lex, dtUri, appendBeijingOffset);
            return normalized != null ? normalized : NodeFactory.createLiteralString(lex);
        }
        // 3. 其它 XSD 类型统一按 Jena 类型表校验（与查询期 NodeValue 物化同一口径）
        if (dtUri.startsWith(XSD_NS) && !(XSD_NS + "string").equals(dtUri)) {
            org.apache.jena.datatypes.RDFDatatype dt = NodeFactory.getType(dtUri);
            if (dt != null && !dt.isValid(lex)) {
                return NodeFactory.createLiteralString(lex);
            }
        }
        return null;
    }

    private boolean isXsdNumericMismatch(OWLDatatype literalType, OWLDatatype expectedType) {
        String litUri = literalType.getIRI().toString();
        String expUri = expectedType.getIRI().toString();
        String xsdNs = "http://www.w3.org/2001/XMLSchema#";

        // 整数及子类型
        Set<String> xsdIntegerFamily = XSD_INTEGER_TYPES;

        Set<String> xsdDecimalFamily = new java.util.HashSet<>(xsdIntegerFamily);
        xsdDecimalFamily.add(xsdNs + "decimal");

        Set<String> xsdFloatDouble = Set.of(xsdNs + "double", xsdNs + "float");

        boolean litIsNumeric = xsdDecimalFamily.contains(litUri) || xsdFloatDouble.contains(litUri);
        boolean expIsNumeric = xsdDecimalFamily.contains(expUri) || xsdFloatDouble.contains(expUri);

        return litIsNumeric && expIsNumeric && !litUri.equals(expUri);
    }

    /** @deprecated 由 {@link #isXsdNumericMismatch} 替代 */
    @Deprecated
    private boolean isXsdDecimalDoubleMismatch(OWLDatatype literalType, OWLDatatype expectedType) {
        return isXsdNumericMismatch(literalType, expectedType);
    }

    /**
     * 收集本体中所有不可满足的类（被 Pellet 推断为 owl:Nothing 子类的类）。
     * 用于诊断本体不一致的原因，帮助用户定位定义了矛盾约束的类。
     */
    private List<String> collectUnsatisfiableClasses(OWLOntology ontology, OWLReasoner reasoner) {
        List<String> unsatisfiable = new java.util.ArrayList<>();
        for (OWLClass cls : ontology.getClassesInSignature()) {
            if (!cls.isOWLThing() && !cls.isOWLNothing() && !reasoner.isSatisfiable(cls)) {
                unsatisfiable.add(cls.getIRI().getShortForm());
            }
        }
        return unsatisfiable;
    }

    /**
     * 收集数据类型不匹配诊断信息，返回诊断字符串列表（供 logSink 输出到 UI）。
     * @see #logDatatypeMismatchDiagnostics(OWLOntology)
     */
    private List<String> collectDatatypeMismatchDiagnostics(OWLOntology ontology) {
        List<String> result = new java.util.ArrayList<>();
        // 收集属性 range 声明
        Map<OWLDataProperty, OWLDatatype> propertyRanges = new HashMap<>();
        for (OWLDataPropertyRangeAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_RANGE)) {
            if (axiom.getRange() instanceof OWLDatatype) {
                propertyRanges.put(axiom.getProperty().asOWLDataProperty(), (OWLDatatype) axiom.getRange());
            }
        }
        if (propertyRanges.isEmpty()) return result;

        SimpleShortFormProvider sfp = new SimpleShortFormProvider();
        List<String> typeMismatches = new java.util.ArrayList<>();
        List<String> valueViolations = new java.util.ArrayList<>();

        for (OWLDataPropertyAssertionAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION)) {
            OWLLiteral literal = axiom.getObject();
            OWLDatatype literalType = literal.getDatatype();
            OWLDatatype expectedType = propertyRanges.get(axiom.getProperty().asOWLDataProperty());

            if (expectedType == null || literalType == null) continue;

            String propName = sfp.getShortForm(axiom.getProperty().asOWLDataProperty());
            String subjectName = sfp.getShortForm(axiom.getSubject().asOWLNamedIndividual());
            String valueStr = literal.getLiteral();
            String truncated = valueStr.length() > 80 ? valueStr.substring(0, 80) + "..." : valueStr;

            if (!literalType.getIRI().equals(expectedType.getIRI()) && !isXsdNumericMismatch(literalType, expectedType)) {
                typeMismatches.add(String.format("数据类型名不匹配: %s = \"%s\"^^%s (属性 %s 声明为 %s)",
                        subjectName, truncated,
                        literalType.getIRI().getShortForm(),
                        propName, expectedType.getIRI().getShortForm()));
                continue;
            }

            String violation = checkLiteralValueValid(valueStr,
                    literalType.getIRI().equals(expectedType.getIRI()) ? literalType : expectedType);
            if (violation != null) {
                valueViolations.add(String.format("字面值格式违规: %s = \"%s\"^^%s (%s)",
                        subjectName, truncated,
                        literalType.getIRI().getShortForm(), violation));
            }
        }

        if (!typeMismatches.isEmpty()) {
            result.add("数据类型名不匹配 (共 " + typeMismatches.size() + " 个，前 "
                    + Math.min(15, typeMismatches.size()) + " 个):");
            result.addAll(typeMismatches.subList(0, Math.min(15, typeMismatches.size())));
        }
        if (!valueViolations.isEmpty()) {
            result.add("字面值格式不满足数据类型约束 (共 " + valueViolations.size() + " 个，前 "
                    + Math.min(15, valueViolations.size()) + " 个)——这正是 Pellet 报不一致的直接原因:");
            result.addAll(valueViolations.subList(0, Math.min(15, valueViolations.size())));
        }
        return result;
    }

    /**
     * 诊断可能导致 Pellet 不一致的数据类型不匹配问题。
     * 找出所有字面值 datatype 与属性声明 range 不一致的数据属性断言，
     * 这些问题通常是 Pellet 判定本体不一致的主要原因。
     */
    private void logDatatypeMismatchDiagnostics(OWLOntology ontology) {
        // 收集属性 range 声明
        Map<OWLDataProperty, OWLDatatype> propertyRanges = new HashMap<>();
        for (OWLDataPropertyRangeAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_RANGE)) {
            if (axiom.getRange() instanceof OWLDatatype) {
                propertyRanges.put(axiom.getProperty().asOWLDataProperty(), (OWLDatatype) axiom.getRange());
            }
        }
        if (propertyRanges.isEmpty()) return;

        SimpleShortFormProvider sfp = new SimpleShortFormProvider();
        List<String> typeMismatches = new java.util.ArrayList<>();
        List<String> valueViolations = new java.util.ArrayList<>();

        for (OWLDataPropertyAssertionAxiom axiom : ontology.getAxioms(AxiomType.DATA_PROPERTY_ASSERTION)) {
            OWLLiteral literal = axiom.getObject();
            OWLDatatype literalType = literal.getDatatype();
            OWLDatatype expectedType = propertyRanges.get(axiom.getProperty().asOWLDataProperty());

            if (expectedType == null || literalType == null) continue;

            String propName = sfp.getShortForm(axiom.getProperty().asOWLDataProperty());
            String subjectName = sfp.getShortForm(axiom.getSubject().asOWLNamedIndividual());
            String valueStr = literal.getLiteral();
            String truncated = valueStr.length() > 80 ? valueStr.substring(0, 80) + "..." : valueStr;

            // 检查1：类型名不匹配（非数值交叉情况）
            if (!literalType.getIRI().equals(expectedType.getIRI()) && !isXsdNumericMismatch(literalType, expectedType)) {
                typeMismatches.add(String.format("  %s = \"%s\"^^%s (属性 %s 声明为 %s)",
                        subjectName, truncated,
                        literalType.getIRI().getShortForm(),
                        propName, expectedType.getIRI().getShortForm()));
                continue;
            }

            // 检查2：类型名匹配但值内容不满足数据类型的词法约束
            // 这是 Pellet "The literal value does not satisfy the datatype restriction" 的主要原因
            String violation = checkLiteralValueValid(valueStr,
                    literalType.getIRI().equals(expectedType.getIRI()) ? literalType : expectedType);
            if (violation != null) {
                valueViolations.add(String.format("  %s = \"%s\"^^%s (%s)",
                        subjectName, truncated,
                        literalType.getIRI().getShortForm(), violation));
            }
        }

        if (!typeMismatches.isEmpty()) {
            int showCount = Math.min(15, typeMismatches.size());
            log.warn("[Pellet] 数据类型名不匹配 (共 {} 个，以下展示前 {} 个):\n{}",
                    typeMismatches.size(), showCount,
                    String.join("\n", typeMismatches.subList(0, showCount)));
        }
        if (!valueViolations.isEmpty()) {
            int showCount = Math.min(15, valueViolations.size());
            log.warn("[Pellet] 字面值格式不满足数据类型约束 (共 {} 个，以下展示前 {} 个)——这正是 Pellet 报不一致的直接原因:\n{}",
                    valueViolations.size(), showCount,
                    String.join("\n", valueViolations.subList(0, showCount)));
        }
    }

    /**
     * 检查字面值字符串是否满足目标 XSD 数据类型的词法约束。
     * @return 违规描述，如果值合法则返回 null
     */
    private String checkLiteralValueValid(String value, OWLDatatype datatype) {
        String iri = datatype.getIRI().toString();
        String xsdNs = "http://www.w3.org/2001/XMLSchema#";
        try {
            if (iri.equals(xsdNs + "decimal") || iri.equals(xsdNs + "double")
                    || iri.equals(xsdNs + "float")) {
                // 提前检测明显的非数值内容，提供更精确的诊断信息
                String nonNumericIssue = detectNonNumericContent(value);
                if (nonNumericIssue != null) return nonNumericIssue;
                // 拒绝含百分号、货币符号、中文、单位的"数字"
                if (value.contains("%") || value.contains("￥") || value.contains("$")
                        || value.contains("元") || value.contains("万") || value.contains("亿")) {
                    return "数值类型不允许包含特殊符号/单位/中文";
                }
                if (iri.equals(xsdNs + "decimal")) {
                    // xsd:decimal 不允许科学计数法（1E3 合法但属于 xsd:double 词法）
                    if (value.indexOf('e') >= 0 || value.indexOf('E') >= 0) {
                        return "xsd:decimal 不允许科学计数法";
                    }
                    new java.math.BigDecimal(value);
                    return null;
                }
                // xsd:double/float 允许 INF/-INF/NaN 与科学计数法；BigDecimal 会把 INF/NaN 误判为违规并删断言
                org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(iri);
                if (rdt != null) {
                    return rdt.isValid(value) ? null : "数值格式错误（xsd:double/float 允许科学计数法、INF/-INF/NaN）";
                }
                Double.parseDouble(value);
                return null;
            }
            if (iri.equals(xsdNs + "integer") || iri.equals(xsdNs + "int")
                    || iri.equals(xsdNs + "long") || iri.equals(xsdNs + "short")
                    || iri.equals(xsdNs + "byte") || iri.equals(xsdNs + "nonNegativeInteger")
                    || iri.equals(xsdNs + "positiveInteger") || iri.equals(xsdNs + "negativeInteger")
                    || iri.equals(xsdNs + "nonPositiveInteger")
                    || iri.equals(xsdNs + "unsignedInt") || iri.equals(xsdNs + "unsignedLong")
                    || iri.equals(xsdNs + "unsignedShort") || iri.equals(xsdNs + "unsignedByte")) {
                String nonNumericIssue = detectNonNumericContent(value);
                if (nonNumericIssue != null) return nonNumericIssue;
                if (value.contains("%") || value.contains("￥") || value.contains("$")
                        || value.contains("元") || value.contains("万") || value.contains("亿")
                        || value.contains(".")) {
                    return "整数类型不允许包含特殊符号/单位/小数";
                }
                new java.math.BigInteger(value);
                return null;
            }
            if (iri.equals(xsdNs + "boolean")) {
                // XSD 词法空间是 true/false/1/0；只认 true/false 会把合法的 "1"^^xsd:boolean 当违规删掉
                if (!value.equals("true") && !value.equals("false")
                        && !value.equals("1") && !value.equals("0")) {
                    return "布尔值只能为 true/false/1/0";
                }
                return null;
            }
            if (iri.equals(xsdNs + "date")) {
                // 允许可选时区（2026-11-21Z / 2026-11-21+08:00）
                java.time.LocalDate.parse(value.replaceFirst("(?:Z|[+-]\\d{2}:\\d{2})$", ""));
                return null;
            }
            if (iri.equals(xsdNs + "dateTime")) {
                // 无时区偏移的本地时间是合法 xsd:dateTime，不能只按 OffsetDateTime 校验
                return isValidDateTimeLiteral(value) ? null : "日期时间格式错误（期望 ISO 8601，可带时区）";
            }
            if (iri.equals(xsdNs + "time")) {
                // 必须是完整 HH:MM:SS[.fff][时区]；java.time 的 LocalTime.parse 会放过 "10:00"，
                // 但那是非法 XSD 词法，查询期照样抛异常
                if (!org.apache.jena.datatypes.xsd.XSDDatatype.XSDtime.isValid(value)) {
                    return "时间格式错误（期望 HH:MM:SS[.fff][时区]）";
                }
                return null;
            }
            if (iri.equals(xsdNs + "dateTimeStamp")) {
                java.time.OffsetDateTime.parse(value); // dateTimeStamp 按规范必须带时区
                return null;
            }
            if (iri.equals(xsdNs + "gYear") || iri.equals(xsdNs + "gYearMonth")
                    || iri.equals(xsdNs + "gMonth") || iri.equals(xsdNs + "gMonthDay")
                    || iri.equals(xsdNs + "gDay")) {
                // gYear 系列词法（含负年份/可选时区）交给 Jena 全局类型表，避免自定义正则与查询期口径漂移
                org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(iri);
                if (rdt == null) return null;
                return rdt.isValid(value) ? null : datatype.getIRI().getShortForm() + " 词法格式错误";
            }
            if (iri.equals(xsdNs + "duration") || iri.equals(xsdNs + "dayTimeDuration")
                    || iri.equals(xsdNs + "yearMonthDuration")) {
                // java.time.Duration 不支持年月（P1Y 会解析失败，但那是合法 xsd:duration）
                org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(iri);
                if (rdt == null) return null;
                return rdt.isValid(value) ? null : "duration 格式错误（期望 ISO 8601 时长，如 P1Y2M3DT4H）";
            }
            if (iri.equals(xsdNs + "anyURI")) {
                // xsd:anyURI 允许非 ASCII（中文路径）和相对引用，java.net.URI 会误判；以 Jena 校验为准
                org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(iri);
                return (rdt == null || rdt.isValid(value)) ? null : "URI 格式无效";
            }
            // 字符串族无需词法校验
            if (iri.equals(xsdNs + "string") || iri.equals(xsdNs + "normalizedString")
                    || iri.equals(xsdNs + "token") || iri.equals(xsdNs + "language")
                    || iri.equals(xsdNs + "Name") || iri.equals(xsdNs + "NCName")
                    || iri.equals(xsdNs + "NMTOKEN") || iri.equals(xsdNs + "NMTOKENS")) {
                return null;
            }
            // 其余 XSD 类型（hexBinary/base64Binary/anyAtomicType 等）统一按 Jena 类型表校验，与查询期物化同口径
            org.apache.jena.datatypes.RDFDatatype rdt = NodeFactory.getType(iri);
            if (rdt != null) {
                return rdt.isValid(value) ? null : datatype.getIRI().getShortForm() + " 词法格式错误";
            }
        } catch (Exception e) {
            return "解析失败: " + e.getMessage();
        }
        return null;
    }

    /**
     * 检测字面值中明显的非数值内容（CJK 字符、嵌入的字母后缀等）。
     * 用于在 BigDecimal/BigInteger 解析之前提前拦截，提供更精确的诊断信息。
     *
     * @return 违规描述，如果未检测到问题则返回 null
     */
    private String detectNonNumericContent(String value) {
        if (value == null || value.isEmpty()) return null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            // 跳过数字、小数点、负号、空白、逗号（千位分隔符）
            if (c >= '0' && c <= '9') continue;
            if (c == '.' || c == '-' || c == '+' || c == ' ' || c == ',') continue;
            // CJK 统一表意文字 (4E00-9FFF) 及扩展区
            if (Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION) {
                return "数值类型不允许包含中文字符";
            }
            // 其他非 ASCII 字母/表意文字（如日文、韩文）
            if (Character.UnicodeBlock.of(c) == Character.UnicodeBlock.HIRAGANA
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.KATAKANA
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.HANGUL_SYLLABLES
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.HANGUL_JAMO
                    || Character.UnicodeBlock.of(c) == Character.UnicodeBlock.HANGUL_COMPATIBILITY_JAMO) {
                return "数值类型不允许包含非ASCII字符";
            }
            // ASCII 字母后缀（如 "402A"、"10kV"）→ 数字后跟单位缩写
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                return "数值类型不允许包含字母/单位后缀";
            }
        }
        return null;
    }

    /**
     * 尝试将中文日期格式 "YYYY年MM月DD日" 解析为 ISO 8601 "YYYY-MM-DD"。
     * 支持全角/半角数字混用。
     *
     * @return ISO 日期字符串 (YYYY-MM-DD)，解析失败返回 null
     */
    private String tryParseChineseDate(String value) {
        if (value == null || value.isEmpty()) return null;
        // 匹配 "YYYY年MM月DD日" 格式，数字可能为全角
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "([\\d０-９]{4})\\s*年\\s*([\\d０-９]{1,2})\\s*月\\s*([\\d０-９]{1,2})\\s*日");
        java.util.regex.Matcher m = p.matcher(value);
        if (!m.matches()) return null;
        try {
            String year = normalizeFullWidthDigits(m.group(1));
            String month = normalizeFullWidthDigits(m.group(2));
            String day = normalizeFullWidthDigits(m.group(3));
            // 补齐月份和日期为两位数
            if (month.length() == 1) month = "0" + month;
            if (day.length() == 1) day = "0" + day;
            String isoDate = year + "-" + month + "-" + day;
            java.time.LocalDate.parse(isoDate); // 校验有效性（如 02-30 会抛异常）
            return isoDate;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 全角数字（０-９）转半角数字（0-9）。
     */
    private String normalizeFullWidthDigits(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '０' && c <= '９') {
                sb.append((char) ('0' + (c - '０')));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 解析常见的布尔字符串表示（"true"/"false"、"1"/"0"、"yes"/"no"、"是"/"否" 等），
     * 用于 string → xsd:boolean 的类型标准化。
     *
     * @return 解析结果，无法识别时返回 null
     */
    private Boolean parseBooleanLiteral(String value) {
        if (value == null) return null;
        switch (value.trim().toLowerCase()) {
            case "true": case "1": case "yes": case "y": case "是": return Boolean.TRUE;
            case "false": case "0": case "no": case "n": case "否": return Boolean.FALSE;
            default: return null;
        }
    }

    /**
     * 尝试自动修正常见字面值格式问题，避免因格式不规范而移除有效数据。
     * 当前支持的修正：
     * <ul>
     *   <li>xsd:dateTime 值用空格代替 T 分隔符（如 "2026-04-15 10:00:00"→"2026-04-15T10:00:00"）</li>
     *   <li>xsd:date 值包含时间部分（如 "2026-04-15T00:00:00"→"2026-04-15"）</li>
     * </ul>
     *
     * @return 修正后的字面值，如果不支持自动修正则返回 null
     */
    private OWLLiteral tryAutoCorrectLiteral(OWLDataFactory df, OWLLiteral original,
                                              OWLDatatype literalType,
                                              OWLDatatype xsdDateTimeType,
                                              OWLDatatype xsdDateType) {
        String value = original.getLiteral();
        String xsdNs = "http://www.w3.org/2001/XMLSchema#";
        final String tzSuffix = resolveAppendBeijingOffset() ? "+08:00" : "";

        // xsd:dateTime：尝试将空格分隔符替换为 ISO 8601 标准的 T 分隔符
        if (literalType.equals(xsdDateTimeType)) {
            // 匹配 "YYYY-MM-DD HH:MM:SS" 格式（常见数据库 datetime 输出）
            if (value.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
                String corrected = value.replace(' ', 'T');
                if (isValidDateTimeLiteral(corrected)) {
                    return df.getOWLLiteral(corrected + tzSuffix, xsdDateTimeType);
                }
            }
            // 无时区偏移的 ISO dateTime 格式（无空格，LocalDateTime 可解析）→ 按开关补 +08:00 时区
            if (value.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")) {
                if (isValidDateTimeLiteral(value)) {
                    return df.getOWLLiteral(value + tzSuffix, xsdDateTimeType);
                }
            }
        }

        // xsd:time：分钟精度 "10:00" 补秒（XSD 要求 HH:MM:SS），否则会被当违规删断言
        if (literalType.getIRI().toString().equals(xsdNs + "time") && value.matches("\\d{1,2}:\\d{2}")) {
            String[] hm = value.split(":");
            String corrected = String.format("%02d:%02d:00%s",
                    Integer.parseInt(hm[0]), Integer.parseInt(hm[1]), tzSuffix);
            if (org.apache.jena.datatypes.xsd.XSDDatatype.XSDtime.isValid(corrected)) {
                return df.getOWLLiteral(corrected, literalType);
            }
        }

        // xsd:integer 族：词法带 ".0"（JDBC 常见 5.0）可无损转整数词法，不转会被当违规删断言
        if (XSD_INTEGER_TYPES.contains(literalType.getIRI().toString())
                && value.matches("[+-]?\\d+\\.0+")) {
            return df.getOWLLiteral(value.substring(0, value.indexOf('.')), literalType);
        }

        // xsd:double/float：Java 的 Infinity 不是合法 XSD 词法，转 INF/-INF（NaN 本身合法）
        String typeIri = literalType.getIRI().toString();
        if (typeIri.equals(xsdNs + "double") || typeIri.equals(xsdNs + "float")) {
            if (value.equals("Infinity") || value.equals("+Infinity")) {
                return df.getOWLLiteral("INF", literalType);
            }
            if (value.equals("-Infinity")) {
                return df.getOWLLiteral("-INF", literalType);
            }
        }

        // xsd:date：尝试从 dateTime 值中截取日期部分
        if (literalType.equals(xsdDateType)) {
            if (value.length() >= 10 && value.charAt(4) == '-' && value.charAt(7) == '-') {
                String datePart = value.substring(0, 10);
                try {
                    java.time.LocalDate.parse(datePart);
                    if (!datePart.equals(value)) {
                        return df.getOWLLiteral(datePart, xsdDateType);
                    }
                } catch (Exception ignored) {}
            }
        }

        return null;
    }

    /**
     * 判断 dateTime 字面量是否合法，兼容有/无时区偏移两种格式。
     */
    private boolean isValidDateTimeLiteral(String text) {
        try {
            java.time.OffsetDateTime.parse(text);
            return true;
        } catch (Exception e1) {
            try {
                java.time.LocalDateTime.parse(text);
                return true;
            } catch (Exception e2) {
                return false;
            }
        }
    }

    // ==================== Jena TDB2: 持久化存储 & SPARQL ====================

    /**
     * 加载 TTL 文件到 TDB2 持久化存储（覆盖已有数据）
     */
    public void loadTtlFile(String tenantId, String ttlPath) {
        try {
            String ontologyId = Paths.get(ttlPath).getFileName().toString().replace(".ttl", "");
            loadTtlFile(tenantId, ttlPath, ontologyId);
        } catch (Exception e) {
            throw new BusinessException("加载 TTL 文件失败: " + e.getMessage());
        }
    }

    /**
     * 加载 TTL 文件到 TDB2，指定 ontologyId
     */
    public void loadTtlFile(String tenantId, String ttlPath, String ontologyId) {
        try {
            // 校验 TTL 文件格式
            String content = Files.readString(Paths.get(ttlPath), StandardCharsets.UTF_8);
            String trimmed = content.trim();
            if (trimmed.isEmpty()) {
                throw new BusinessException("TTL 文件为空");
            }
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                throw new BusinessException("TTL 文件内容为 JSON 格式，非 Turtle 格式。请重新提取本体，确保 ttlContent 字段正确生成");
            }
            if (trimmed.startsWith("```")) {
                throw new BusinessException("TTL 文件包含 Markdown 代码块标记，请修正 TTL 内容");
            }

            // 先修复TTL语法（中文IRI、SWRL语法等），确保OWL API可正确解析
            content = TtlSyntaxFixer.fixAll(content);

            // 先读取 TTL 到临时内存模型
            Model tempModel = ModelFactory.createDefaultModel();
            tempModel.read(new StringReader(content), null, "TURTLE");

            // 写入 TDB2 命名模型（走租户单写队列）；字面量按装载口径校验/规范化
            sanitizeLiteralsForLoad(tempModel);
            tenantManager.inWrite(tenantId, ds -> {
                Model namedModel = ds.getNamedModel(ontologyId);
                namedModel.removeAll();
                namedModel.add(tempModel);
                log.info("TTL 文件已加载到 TDB2: ontologyId={}, 三元组数量: {}", ontologyId, namedModel.size());
                return null;
            });

            // 加载完成后后台触发推理物化（先清除旧标记，确保 Jena SWRL 也重新执行）
            clearAndRematerializeAsync(tenantId, ontologyId);
        } catch (Exception e) {
            throw new BusinessException("加载 TTL 文件到 TDB2 失败: " + e.getMessage());
        }
    }

    /**
     * 从 TTL 内容加载到 TDB2
     */
    public void loadTtlContent(String tenantId, String ttlContent, String ontologyId) {
        try {
            // 先修复TTL语法（中文IRI、SWRL语法等），确保OWL API可正确解析
            String fixedContent = TtlSyntaxFixer.fixAll(ttlContent);

            // 先读取到临时内存模型
            Model tempModel = ModelFactory.createDefaultModel();
            tempModel.read(new StringReader(fixedContent), null, "TURTLE");

            // 诊断：检查SWRL规则结构完整性
            long swrlImpCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2003/11/swrl#Imp")).toList().size();
            long swrlBodyCount = tempModel.listStatements(null, tempModel.createProperty("http://www.w3.org/2003/11/swrl#body"), (RDFNode)null).toList().size();
            long swrlHeadCount = tempModel.listStatements(null, tempModel.createProperty("http://www.w3.org/2003/11/swrl#head"), (RDFNode)null).toList().size();
            long classAtomCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2003/11/swrl#ClassAtom")).toList().size();
            long dataPropAtomCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2003/11/swrl#DatavaluedPropertyAtom")).toList().size();
            long indPropAtomCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2003/11/swrl#IndividualPropertyAtom")).toList().size();
            long builtinAtomCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2003/11/swrl#BuiltinAtom")).toList().size();
            long namedIndCount = tempModel.listStatements(null, RDF.type, tempModel.createResource("http://www.w3.org/2002/07/owl#NamedIndividual")).toList().size();
            // 诊断：验证 RDF List 结构 — 检查 rdf:first/rdf:rest 链是否完整
            long rdfFirstCount = tempModel.listStatements(null, tempModel.createProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#first"), (RDFNode)null).toList().size();
            long rdfRestCount = tempModel.listStatements(null, tempModel.createProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#rest"), (RDFNode)null).toList().size();
            log.info("TTL加载诊断: ontologyId={}, SWRL: Imp={}, body={}, head={}, ClassAtom={}, DataPropAtom={}, IndPropAtom={}, BuiltinAtom={}, NamedInd={}, rdf:first={}, rdf:rest={}, 总三元组={}",
                    ontologyId, swrlImpCount, swrlBodyCount, swrlHeadCount, classAtomCount, dataPropAtomCount, indPropAtomCount, builtinAtomCount, namedIndCount, rdfFirstCount, rdfRestCount, tempModel.size());

            // 写入 TDB2 命名模型（走租户单写队列）；字面量按装载口径校验/规范化
            sanitizeLiteralsForLoad(tempModel);
            tenantManager.inWrite(tenantId, ds -> {
                Model namedModel = ds.getNamedModel(ontologyId);
                namedModel.removeAll();
                namedModel.add(tempModel);
                log.info("TTL 内容已加载到 TDB2: ontologyId={}, 三元组数量: {}", ontologyId, namedModel.size());
                return null;
            });

            // 加载完成后后台触发推理物化（先清除旧标记，确保 Jena SWRL 也重新执行）
            clearAndRematerializeAsync(tenantId, ontologyId);
        } catch (Exception e) {
            throw new BusinessException("加载 TTL 内容到 TDB2 失败: " + e.getMessage());
        }
    }

    /**
     * 获取 TDB2 中的命名模型
     */
    public Model getLoadedModel(String tenantId, String ontologyId) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            // 判断是否为空模型（未加载任何数据）
            if (model.isEmpty()) {
                return null;
            }
            return model;
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 检查指定本体是否已在 TDB2 中加载。
     * <p>begin(READ) 在有活跃写事务时无限阻塞（MRSW 单写者），改走 {@link #readWithTimeout}
     * 独立线程 + 超时，避免 Schema 探测/自动加载等只读判断在有写事务时永久挂起；超时抛明确错误。</p>
     */
    public boolean isModelLoaded(String tenantId, String ontologyId) {
        return readWithTimeout(tenantId, ontologyId, ds -> {
            Model model = ds.getNamedModel(ontologyId);
            return model != null && !model.isEmpty();
        }, sparqlReadTimeoutSec);
    }

    /**
     * 获取 TDB2 中已加载的所有本体 ID 列表（跨全部租户聚合）。
     * 多租户下每个租户一个 Dataset，这里遍历磁盘上已存在的租户目录逐一收集命名图。
     */
    public List<String> listLoadedModels() {
        List<String> models = new ArrayList<>();
        for (String tenantId : tenantManager.listTenantsOnDisk()) {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            tdb2Dataset.begin(ReadWrite.READ);
            try {
                Iterator<String> names = tdb2Dataset.listNames();
                while (names.hasNext()) {
                    models.add(names.next());
                }
            } finally {
                tdb2Dataset.end();
            }
        }
        return models;
    }

    /**
     * 获取指定本体的三元组数量
     */
    public long getTripleCount(String tenantId, String ontologyId) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            return model != null ? model.size() : 0;
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 统计 TDB2 中已实例化的 SWRL 规则总数（跨全部租户聚合）
     * SWRL 规则以 swrl:Imp 类型存储
     */
    public long countSwrlRules() {
        long totalCount = 0;
        for (String tenantId : tenantManager.listTenantsOnDisk()) {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            tdb2Dataset.begin(ReadWrite.READ);
            try {
                Iterator<String> names = tdb2Dataset.listNames();
                while (names.hasNext()) {
                    String modelName = names.next();
                    Model model = tdb2Dataset.getNamedModel(modelName);
                    if (model != null && !model.isEmpty()) {
                        // 统计 swrl:Imp 类型的三元组数量（即 SWRL 规则数）
                        long count = model.listStatements(null, RDF.type,
                                model.createResource("http://www.w3.org/2003/11/swrl#Imp")).toList().size();
                        totalCount += count;
                    }
                }
            } finally {
                tdb2Dataset.end();
            }
        }
        log.debug("统计 TDB2 中已实例化的 SWRL 规则总数: {}", totalCount);
        return totalCount;
    }

    /**
     * 在事务中执行查询操作
     * 解决 TDB2 需要在事务中访问 Model 的问题
     *
     * @param ontologyId 本体 ID
     * @param operation  要执行的操作（接收 Model，返回结果）
     * @param <T>        返回类型
     * @return 操作结果
     */
    public <T> T executeInTransaction(String tenantId, String ontologyId, Function<Model, T> operation) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            if (model == null || model.isEmpty()) {
                return null;
            }
            return operation.apply(model);
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 检查模型是否存在且非空
     */
    public boolean hasModel(String tenantId, String ontologyId) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            return model != null && !model.isEmpty();
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 从 TDB2 中删除指定本体的数据。
     * ontologyId 即命名图 URI，直接委托 {@link #deleteModelByGraphUri} 走分批删，避免大图单事务删除卡死。
     */
    public void deleteModel(String tenantId, String ontologyId) {
        deleteModelByGraphUri(tenantId, ontologyId);
    }

    /**
     * 从 TDB2 中删除指定命名图的数据（用于实例/租户删除时清理）
     */
    public void deleteModelByGraphUri(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return;
        }
        // 先以只读快速判断命名图是否为空：新实例（尚未实例化）的命名图在 TDB2 中根本不存在，
        // 直接跳过单写队列的清除，避免删除被一个长读事务（如超大 GROUP BY / UNION 查询）
        // 长期占用 MRSW 读锁而吊住写锁、无限期阻塞删除请求。
        // 只读检查走 readWithTimeout 独立线程 + 超时：begin(READ) 在有活跃写事务时无限阻塞，
        // 超时即抛明确错误让前端提示「稍后重试」，而非永久转圈。
        boolean loaded;
        try {
            loaded = readWithTimeout(tenantId, graphUri, ds -> {
                Model model = ds.getNamedModel(graphUri);
                return model != null && !model.isEmpty();
            }, deleteReadTimeout());
        } catch (RuntimeException e) {
            log.warn("删除命名图前的空图只读检查失败: graphUri={}, error={}", graphUri, e.getMessage());
            throw new BusinessException("本体实例库正被其他写操作占用（数据加载/推理物化进行中），暂无法删除/清空，请稍后重试");
        }
        if (!loaded) {
            clearPelletCache(tenantId, graphUri);
            log.info("命名图为空，跳过 TDB2 清除: graphUri={}", graphUri);
            return;
        }
        try {
            long cleared = tenantManager.submitWrite(tenantId, () -> {
                Dataset ds = tenantManager.getDataset(tenantId);
                DatasetGraph dsg = ds.asDatasetGraph();
                Node graphNode = NodeFactory.createURI(graphUri);
                return clearGraphBatched(ds, dsg, graphNode, resolveWriteBatchSize(), null, null);
            }, deleteWriteTimeout());
            clearPelletCache(tenantId, graphUri);
            log.info("已从 TDB2 删除命名图: graphUri={}, 旧三元组数: {}", graphUri, cleared);
        } catch (RuntimeException e) {
            log.warn("删除命名图失败: graphUri={}, error={}", graphUri, e.getMessage());
            throw new BusinessException("本体实例数据删除/清空超时：可能数据量过大或正被其他操作占用，请稍后重试");
        }
    }

    /**
     * 从 TDB2 删除指定命名图及其规则/Pellet 溯源衍生图（溯源图 {@code {graphUri}:prov:rule:*}、
     * Pellet 图 {@code {graphUri}:prov:pellet}）。决策审计图 {@code {graphUri}:prov:decision:*}
     * 属于审计历史，清空实例数据时<b>保留</b>（与其 PostgreSQL 决策记录一致，不随实例数据清空）。
     *
     * <p><b>分批让出单写线程</b>：整张图的删除拆成「每批最多 {@link #backgroundDeleteBatchSize()} 条」的独立
     * {@code submitWrite} 任务，批间 sleep 让出写线程。旧实现把整图删除放在一个任务里循环，235M 图逐条删实测可跑
     * 3.6 小时，期间该租户所有写全部排队（实例化卡 70% 的根因）；当时只能靠装载入口置取消标记把删除丢弃，
     * 代价是旧图变成活着的永久孤儿（compact 只回收死三元组，删不掉活图）。</p>
     *
     * <p><b>暂停而不是丢弃</b>：租户被 tdbloader/compact 独占（{@link Tdb2TenantManager#isSuspended(String)}）
     * 或处于恢复/备份静默期时，删除循环暂停并每 5s 重试；空闲后继续，最终一定删完。</p>
     */
    public void deleteAllGraphsByUriPrefix(String tenantId, String graphUri, long readTimeoutSec, long writeTimeoutSec) {
        if (graphUri == null || graphUri.isBlank()) {
            return;
        }
        // 1) 读事务快照收集非空的目标图名（主图 + 规则/Pellet 溯源图），避免写过程中迭代器失效
        List<String> targets;
        try {
            targets = readWithTimeout(tenantId, graphUri, ds -> {
                Set<String> matched = new LinkedHashSet<>();
                ds.listNames().forEachRemaining(n -> {
                    boolean isMain = n.equals(graphUri);
                    boolean isRuleProv = n.startsWith(graphUri + ":prov:rule:");
                    boolean isPelletProv = n.equals(graphUri + ":prov:pellet");
                    // 决策审计图 {graphUri}:prov:decision:* 保留（审计历史，不随实例数据清空）
                    if (isMain || isRuleProv || isPelletProv) {
                        matched.add(n);
                    }
                });
                matched.add(graphUri); // 兜底：主图即便 listNames 未枚举也纳入检查
                List<String> nonEmpty = new ArrayList<>();
                for (String n : matched) {
                    Model m = ds.getNamedModel(n);
                    if (m != null && !m.isEmpty()) {
                        nonEmpty.add(n);
                    }
                }
                return nonEmpty;
            }, readTimeoutSec);
        } catch (RuntimeException e) {
            log.warn("删除命名图及规则/Pellet 溯源图前的图名收集失败: graphUri={}, error={}", graphUri, e.getMessage());
            throw new BusinessException("本体实例库正被其他写操作占用（数据加载/推理物化进行中），暂无法删除/清空，请稍后重试");
        }
        if (targets == null || targets.isEmpty()) {
            clearPelletCache(tenantId, graphUri);
            log.info("命名图及规则/Pellet 溯源图为空，跳过 TDB2 清除: graphUri={}", graphUri);
            return;
        }

        final int batchSize = backgroundDeleteBatchSize();
        long total = 0;
        boolean pausedLogged = false;
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    log.info("[换图不删图] 后台删图线程被中断，已删 {} 条，剩余留给下次清理: graphUri={}", total, graphUri);
                    return;
                }
                if (isBackgroundDeletePaused(tenantId)) {
                    if (!pausedLogged) {
                        log.info("[换图不删图] 后台删图暂停（租户被 tdbloader/compact 独占或恢复中），已删 {} 条，稍后继续: {}",
                                total, graphUri);
                        pausedLogged = true;
                    }
                    sleepQuietly(5_000L);
                    continue;
                }
                pausedLogged = false;
                long deleted;
                try {
                    deleted = tenantManager.submitWrite(tenantId,
                            () -> deleteGraphsBatch(tenantId, targets, batchSize), writeTimeoutSec);
                } catch (RuntimeException e) {
                    // 恰好撞上 tdbloader/compact 的 suspend：submitWrite 会因「租户正在离线批量装载中」失败。
                    // 这是暂停信号而不是失败，不能消耗后台任务的重试次数。
                    if (isBackgroundDeletePaused(tenantId)) {
                        sleepQuietly(5_000L);
                        continue;
                    }
                    throw e;
                }
                if (deleted <= 0) {
                    break;
                }
                total += deleted;
                // 批间让出写线程：装载/推理/其它写最多排一个批次，不用等整张图删完
                sleepQuietly(300L);
            }
        } catch (RuntimeException e) {
            log.warn("删除命名图及规则/Pellet 溯源图失败: graphUri={}, error={}", graphUri, e.getMessage());
            throw new BusinessException("本体实例数据删除/清空超时：可能数据量过大或正被其他操作占用，请稍后重试");
        }

        // 2) 全部清空后摘掉溯源图的命名图名（主图保留空命名图，与 deleteModelByGraphUri 一致），
        //    避免 listNames 长期残留空溯源图干扰后续统计/迁移。同样按暂停语义重试。
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            if (isBackgroundDeletePaused(tenantId)) {
                sleepQuietly(5_000L);
                continue;
            }
            try {
                tenantManager.submitWrite(tenantId, () -> {
                    Dataset ds = tenantManager.getDataset(tenantId);
                    ds.begin(ReadWrite.WRITE);
                    try {
                        for (String name : targets) {
                            if (!name.equals(graphUri)) {
                                ds.removeNamedModel(name);
                            }
                        }
                        ds.commit();
                    } finally {
                        quietAbortAndEnd(ds, "移除规则/Pellet 溯源图命名图");
                    }
                    return null;
                }, writeTimeoutSec);
                break;
            } catch (RuntimeException e) {
                if (isBackgroundDeletePaused(tenantId)) {
                    sleepQuietly(5_000L);
                    continue;
                }
                throw e;
            }
        }
        clearPelletCache(tenantId, graphUri);
        log.info("已从 TDB2 删除命名图及规则/Pellet 溯源图: graphUri={}, 图数量={}, 旧三元组数={}", graphUri, targets.size(), total);
    }

    /** 后台删图单批条数：小批提交、批间让出单写线程；固定上限 20 万，不沿用流式加载的 100 万。 */
    private int backgroundDeleteBatchSize() {
        int configured = resolveWriteBatchSize();
        return Math.max(10_000, Math.min(configured, 200_000));
    }

    /** 后台删图是否暂停：租户被 tdbloader/compact 独占、处于恢复/备份静默期，或显式配置为装载期间不删。 */
    private boolean isBackgroundDeletePaused(String tenantId) {
        return tenantManager.isSuspended(tenantId)
                || tenantManager.isRestoring()
                || (pauseDeleteDuringLoad() && isBulkLoadActive(tenantId));
    }

    /** 静默 sleep，中断时恢复中断标志，由删除循环的 isInterrupted 检查退出。 */
    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 在一次写事务里删除最多 {@code maxTriples} 条（可跨多个目标图），返回删除条数；返回 0 表示目标图均已清空。
     * 调用方必须在写线程上调用（{@link Tdb2TenantManager#submitWrite}）。
     */
    private long deleteGraphsBatch(String tenantId, List<String> targets, int maxTriples) {
        Dataset ds = tenantManager.getDataset(tenantId);
        DatasetGraph dsg = ds.asDatasetGraph();
        long deleted = 0;
        ds.begin(ReadWrite.WRITE);
        try {
            for (String name : targets) {
                if (deleted >= maxTriples) {
                    break;
                }
                Graph g = dsg.getGraph(NodeFactory.createURI(name));
                int limit = (int) Math.min((long) maxTriples - deleted, Integer.MAX_VALUE);
                List<Triple> batch = new ArrayList<>(Math.min(limit, 10_000));
                org.apache.jena.util.iterator.ExtendedIterator<Triple> it = g.find();
                try {
                    while (it.hasNext() && batch.size() < limit) {
                        batch.add(it.next());
                    }
                } finally {
                    it.close();
                }
                for (Triple t : batch) {
                    g.delete(t);
                }
                deleted += batch.size();
            }
            ds.commit();
        } finally {
            quietAbortAndEnd(ds, "后台分批删图");
        }
        return deleted;
    }

    /** 该租户当前是否有批量/流式装载在执行（供孤儿图清理避让在途目标图）。 */
    public boolean isBulkLoadActive(String tenantId) {
        return tenantId != null && bulkLoadActiveTenants.containsKey(tenantId);
    }

    private void markBulkLoadActive(String tenantId) {
        if (tenantId != null && !tenantId.isEmpty()) {
            bulkLoadActiveTenants.merge(tenantId, 1, Integer::sum);
        }
    }

    private void markBulkLoadInactive(String tenantId) {
        if (tenantId != null && !tenantId.isEmpty()) {
            bulkLoadActiveTenants.computeIfPresent(tenantId, (k, v) -> v <= 1 ? null : v - 1);
        }
    }

    /** 只读列出租户下所有命名图名（供孤儿版本图清理）。 */
    public Set<String> listNamedGraphs(String tenantId) {
        return readWithTimeout(tenantId, null, ds -> {
            Set<String> names = new LinkedHashSet<>();
            ds.listNames().forEachRemaining(names::add);
            return names;
        }, 30);
    }

    /**
     * 后台异步删除指定命名图及其规则/Pellet 溯源图（「换图不删图」的慢删除侧）。
     * 调用方已把实例 graph_uri 指针原子切到新图（旧图成孤儿、读者立即看不到），
     * 本方法把分批删旧图挪出请求线程，前端「清空/删除」立即返回；
     * 删除过程中遇到装载/压缩只会暂停，不会丢弃任务。
     * 带重试：推理物化（Pellet/SWRL 写回）会周期性占住租户写锁，删除前的读快照可能被顶掉，
     * 故失败后延迟重试；删除循环本身在装载/压缩期间会暂停而不是丢弃，最终会删完。
     */
    public void deleteAllGraphsByUriPrefixAsync(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return;
        }
        // 标记清理中：在旧图物理删除完成前，拦截同名 URI 被新实例立即复用（否则新数据会被后台删除擦掉）。
        pendingGraphDeletions.add(graphUri);
        graphDeleteExecutor.submit(() -> {
            try {
                // 初始延迟 5 分钟：给「清空/删除后紧接着的实例化」的推理物化留出启动窗口，
                // 避免删旧图一开始就与推理抢 TDB2 单写线程。
                try {
                    Thread.sleep(5 * 60_000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                final int maxAttempts = 10;
                final long delayMs = 60_000L;
                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    try {
                        // 读超时 300s（耐心等推理物化释放读锁），写超时 0 = 无限等待（单批删除本身有界，暂停在循环内处理）
                        deleteAllGraphsByUriPrefix(tenantId, graphUri, 300, 0);
                        if (Thread.currentThread().isInterrupted()) {
                            log.info("[换图不删图] 旧图删除因线程中断暂停（重启后由孤儿图清理兜底）: {}", graphUri);
                            return;
                        }
                        log.info("[换图不删图] 旧图已后台删除: {}", graphUri);
                        return;
                    } catch (Exception e) {
                        if (attempt >= maxAttempts) {
                            log.warn("[换图不删图] 旧图后台删除重试 {} 次仍失败（重启后由孤儿图清理兜底）: {}, {}",
                                    maxAttempts, graphUri, e.getMessage());
                            return;
                        }
                        log.info("[换图不删图] 旧图后台删除第 {}/{} 次失败（可能被推理物化占锁），{}s 后重试: {}",
                                attempt, maxAttempts, delayMs / 1000, e.getMessage());
                        try {
                            Thread.sleep(delayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            } finally {
                pendingGraphDeletions.remove(graphUri);
            }
        });
    }

    /** 该命名图是否正在后台删除中（实例创建/编辑时拦截同名 URI 立即复用）。 */
    public boolean isGraphDeletionPending(String graphUri) {
        return graphUri != null && pendingGraphDeletions.contains(graphUri);
    }

    /**
     * 取消指定命名图在途的推理物化：interrupt 持锁线程，让它尽快释放推理锁。
     * 供「清空/删除实例」在触发后台删旧图前调用——后台删旧图会霸占 TDB2 单写线程，
     * 若在途推理正等单写锁会被卡死并一直攥着推理锁，导致后续推理永久超时。
     * <p>无条件 interrupt：RUNNABLE 时置中断标志、在下一个阻塞点（submitWrite 等单写锁等待）生效；
     * WAITING/TIMED_WAITING 时立即解除阻塞；BLOCKED 时标志在退出 monitor 后生效。
     * 本方法只在「该图即将被删除」时调用，打断该图在途推理是预期行为，不会误伤其它图的推理。</p>
     */
    public void cancelInFlightReasoning(String ontologyId) {
        if (ontologyId == null) return;
        Thread owner = pelletLockOwners.get(ontologyId);
        if (owner != null && owner != Thread.currentThread()) {
            log.warn("[Pellet] 取消在途推理（interrupt 持锁线程 {}，state={}）: ontologyId={}",
                    owner.getName(), owner.getState(), ontologyId);
            owner.interrupt();
        }
    }

    /**
     * 跨租户搬迁命名图：把 fromTenant 数据集里的 graphUri 命名图整体搬到 toTenant 数据集。
     * 两个租户是独立的 TDB2 目录，无法复用同租户的 {@link #renameGraphByUri}/{@link #moveGraph}，
     * 需「读出整图（内存拷贝）→ 写入目标租户 → 删源租户残留」三步。先拷后删，搬移中途失败不丢源数据。
     * 供历史数据归位（如 TBox 从 default 搬回正确租户）使用。
     *
     * @return 搬迁的三元组数（源图为空或图不存在时返回 0）
     */
    public long moveNamedGraphAcrossTenants(String fromTenant, String toTenant, String graphUri) {
        if (graphUri == null || graphUri.isBlank()
                || fromTenant == null || toTenant == null
                || fromTenant.equals(toTenant)) {
            return 0;
        }
        // 1) 从源租户读出整图（拷贝到独立内存模型，事务结束后仍可用）
        Model source = readWithTimeout(fromTenant, graphUri, ds -> {
            Model m = ds.getNamedModel(graphUri);
            if (m == null || m.isEmpty()) {
                return null;
            }
            Model copy = ModelFactory.createDefaultModel();
            copy.add(m);
            return copy;
        }, deleteReadTimeout());
        if (source == null || source.isEmpty()) {
            return 0;
        }
        long moved = source.size();
        // 2) 写入目标租户（先清空同名图再灌入，保证幂等）
        tenantManager.inWrite(toTenant, ds -> {
            Model target = ds.getNamedModel(graphUri);
            target.removeAll();
            target.add(source);
            return null;
        });
        clearPelletCache(toTenant, graphUri);
        // 3) 删除源租户残留图（内含空图检查 + 分批清除 + 缓存清理）
        deleteModelByGraphUri(fromTenant, graphUri);
        return moved;
    }

    /**
     * 重命名命名图：把租户 dataset 内所有以 oldGraphUri 开头的命名图（实例 ABox 图本身 +
     * 溯源图 {old}:prov:rule:*、决策图 {old}:prov:decision:*）批量搬迁到 newGraphUri 前缀。
     * 分批发读+写，避免大图一次性进内存；供实例 graph_uri 迁移使用。
     *
     * @return 搬迁的三元组数
     */
    public long renameGraphByUri(String tenantId, String oldGraphUri, String newGraphUri) {
        if (oldGraphUri == null || oldGraphUri.isBlank()
                || newGraphUri == null || newGraphUri.isBlank()
                || oldGraphUri.equals(newGraphUri)) {
            return 0;
        }
        return tenantManager.submitWrite(tenantId, () -> {
            Dataset ds = tenantManager.getDataset(tenantId);
            DatasetGraph dsg = ds.asDatasetGraph();
            // 1) 收集目标图名（读事务快照，避免写过程中迭代器失效）
            java.util.List<String> targets = new java.util.ArrayList<>();
            ds.begin(ReadWrite.READ);
            try {
                ds.listNames().forEachRemaining(n -> {
                    if (n.equals(oldGraphUri) || n.startsWith(oldGraphUri + ":")) {
                        targets.add(n);
                    }
                });
            } finally {
                ds.end();
            }
            // 2) 逐图搬迁（先拷后删，分批提交）
            long moved = 0;
            int batchSize = resolveWriteBatchSize();
            for (String oldName : targets) {
                String newName = newGraphUri + oldName.substring(oldGraphUri.length());
                moved += moveGraph(ds, dsg, oldName, newName, batchSize);
            }
            // 3) 同步迁移 Pellet 物化标记：标记主题为 urn:ontomind:ontology:{oldGraphUri}，位于元数据图
            //    PELLET_META_GRAPH 内（非以 oldGraphUri 为名的命名图，故上面的前缀搬迁不会覆盖它）。
            //    不迁移会导致重命名后新图每次启动都被 rescanAndMaterializeModels 判定为「未物化」而重复推理。
            migratePelletMaterializedMarker(ds, oldGraphUri, newGraphUri);
            return moved;
        }, deleteWriteTimeout());
    }

    /** 把 Pellet 物化标记从旧命名图 URI 迁移到新命名图 URI（仅当旧标记存在时；幂等）。 */
    private void migratePelletMaterializedMarker(Dataset ds, String oldGraphUri, String newGraphUri) {
        ds.begin(ReadWrite.READ);
        boolean hasOld;
        try {
            hasOld = ds.containsNamedModel(PELLET_META_GRAPH)
                    && ds.getNamedModel(PELLET_META_GRAPH).contains(
                            ResourceFactory.createResource("urn:ontomind:ontology:" + oldGraphUri),
                            RDF.type, ResourceFactory.createResource("urn:ontomind:PelletMaterialized"));
        } finally {
            ds.end();
        }
        if (!hasOld) {
            return;
        }
        ds.begin(ReadWrite.WRITE);
        try {
            Model metaModel = ds.getNamedModel(PELLET_META_GRAPH);
            Resource oldMarker = ResourceFactory.createResource("urn:ontomind:ontology:" + oldGraphUri);
            Resource newMarker = ResourceFactory.createResource("urn:ontomind:ontology:" + newGraphUri);
            Resource matType = ResourceFactory.createResource("urn:ontomind:PelletMaterialized");
            metaModel.removeAll(oldMarker, null, null);
            metaModel.removeAll(null, null, oldMarker);
            metaModel.add(newMarker, RDF.type, matType);
            ds.commit();
            log.info("[实例图URI迁移] 已迁移 Pellet 物化标记: {} → {}", oldGraphUri, newGraphUri);
        } finally {
            quietAbortAndEnd(ds, "迁移 Pellet 物化标记");
        }
    }

    /** 在单个 dataset 内把命名图 oldName 的三元组分批搬进 newName 并清空 oldName。 */
    private long moveGraph(Dataset ds, DatasetGraph dsg, String oldName, String newName, int batchSize) {
        Node oldNode = NodeFactory.createURI(oldName);
        Node newNode = NodeFactory.createURI(newName);
        long moved = 0;
        ds.begin(ReadWrite.WRITE);
        try {
            Graph gOld = dsg.getGraph(oldNode);
            Graph gNew = dsg.getGraph(newNode);
            while (true) {
                java.util.List<Triple> batch = new java.util.ArrayList<>(batchSize);
                org.apache.jena.util.iterator.ExtendedIterator<Triple> it = gOld.find();
                try {
                    while (it.hasNext() && batch.size() < batchSize) {
                        batch.add(it.next());
                    }
                } finally {
                    it.close();
                }
                if (batch.isEmpty()) break;
                for (Triple t : batch) {
                    gNew.add(t);
                    gOld.delete(t);
                }
                moved += batch.size();
                ds.commit();
                ds.begin(ReadWrite.WRITE);
                gOld = dsg.getGraph(oldNode);
                gNew = dsg.getGraph(newNode);
            }
            ds.commit();
        } finally {
            quietAbortAndEnd(ds, "移动命名图");
        }
        return moved;
    }

    /** 清除指定命名图/本体的推理物化缓存标记（纯内存操作，无 TDB2 写；租户删除时清理残留缓存用）。 */
    public void clearPelletCache(String tenantId, String graphUri) {
        if (graphUri == null || graphUri.isBlank()) {
            return;
        }
        pelletMaterialized.remove(materializeCacheKey(tenantId, graphUri));
        pelletMaterializeFailed.remove(materializeCacheKey(tenantId, graphUri));
        pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, graphUri));
    }

    // ==================== Pellet OWL-DL + SWRL 推理物化 ====================

    private static final String PELLET_INFERRED_GRAPH_URI = "http://ontomind.com/inferred";

    /**
     * 使用 Pellet 执行 OWL-DL + SWRL 推理，并将推断三元组物化到 TDB2。
     * 物化的三元组存储在独立命名图（避免与原始数据混淆），
     * SPARQL 查询时自动合并原始图 + 推断图。
     *
     * @param ontologyId 本体 ID
     */
    public void materializePelletInferences(String tenantId, String ontologyId) {
        materializePelletInferences(tenantId, ontologyId, null);
    }

    /**
     * Pellet OWL-DL + SWRL 推理物化（支持 logSink 回调输出进度到 UI）
     */
    public boolean materializePelletInferences(String tenantId, String ontologyId, BiConsumer<String, String> logSinkArg) {
        // 过程日志同时分发给调用方与本图挂接的监听者（实例化 Step3 在后台物化已启动时挂接，
        // 否则它只能看到「跳过重复触发」，SWRL 执行过程在日志窗口里完全缺失）
        final BiConsumer<String, String> logSink = broadcastLogSink(tenantId, ontologyId, logSinkArg);
        // 使用 per-ontologyId 锁防止并发物化导致的数据不一致
        ReentrantLock lock = pelletLocks.computeIfAbsent(ontologyId, k -> new ReentrantLock());
        // 锁等待与 OxiRS 前向链 deadline 对齐（≥ deadline + 120s），避免锁超时先打断在途推理
        long lockWaitSec = effectivePelletLockTimeoutSec();
        boolean acquired;
        try {
            acquired = lock.tryLock(lockWaitSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "[Pellet] 等待推理锁时被中断: ontologyId=" + ontologyId, e);
        }
        if (!acquired) {
            // 常见根因：上一次推理请求被浏览器中断（ClientAbortException），
            // 但 Tomcat 不终止 handler 线程，该线程仍占用锁。
            Thread owner = pelletLockOwners.get(ontologyId);
            String ownerDesc = owner == null ? "未知（未记录持有者）"
                    : owner.getName() + " (id=" + owner.getId() + ", state=" + owner.getState() + ")";
            log.warn("[Pellet] 获取推理锁超时（{}s），持锁线程: {}: ontologyId={}",
                    lockWaitSec, ownerDesc, ontologyId);
            boolean activelyReasoning = false;
            boolean stuckOnStorage = false;
            if (owner != null) {
                StringBuilder sb = new StringBuilder();
                for (StackTraceElement ste : owner.getStackTrace()) {
                    sb.append("\n    at ").append(ste);
                    String cn = ste.getClassName();
                    String mn = ste.getMethodName();
                    // 正在做推理计算（OxiRS gRPC 等待 / Pellet / SWRL 物化）：不能打断，否则会取消在途请求、丢失本轮推断
                    if (cn.contains("OxiRSClient") || cn.startsWith("io.grpc.")
                            || (cn.contains("ReasoningService")
                                && (mn.startsWith("runFcOnBlock") || mn.startsWith("materialize")))
                            || cn.contains("org.apache.jena.reasoner")
                            || cn.contains("Pellet")) {
                        activelyReasoning = true;
                    }
                    // 卡在 TDB2 单写线程/存储锁：后台删图霸占写队列的典型形态，可安全打断恢复
                    if (cn.contains("submitWrite") || cn.contains("BPlusTree") || cn.contains("tdb2")
                            || cn.contains("DatasetGraphTDB") || cn.contains("TransactionCoordinator")) {
                        stuckOnStorage = true;
                    }
                }
                log.warn("[Pellet] 持锁线程栈: {} -> {}", owner.getName(), sb);
            }

            // ★ 卡死恢复：仅在「持锁线程卡在 TDB2 存储写锁」时 interrupt（可安全恢复）；
            //   若线程在推理计算/gRPC 等待中，打断会 CANCELLED 掉在途请求并丢失本轮推断，故只提示跳过。
            if (owner != null && owner != Thread.currentThread()
                    && (owner.getState() == Thread.State.WAITING || owner.getState() == Thread.State.TIMED_WAITING)
                    && stuckOnStorage && !activelyReasoning) {
                log.warn("[Pellet] 持锁线程阻塞在 TDB2 存储写锁（{}），interrupt 并重试拿锁: ontologyId={}", ownerDesc, ontologyId);
                owner.interrupt();
                try {
                    acquired = lock.tryLock(30, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "[Pellet] 等待推理锁时被中断: ontologyId=" + ontologyId, ie);
                }
            } else if (activelyReasoning) {
                log.warn("[Pellet] 持锁线程正在推理计算中，不打断在途推理；本次跳过重复触发: ontologyId={}", ontologyId);
            }

            if (!acquired) {
                String inProgress = activelyReasoning ? "（在途推理计算中，未打断）" : "";
                if (logSink != null) {
                    logSink.accept("info",
                            "[Pellet] 推理正在进行中" + inProgress + "（等待锁超时 "
                                    + lockWaitSec + "s，持锁线程 " + ownerDesc + "），本次跳过；在途任务完成后自动补全");
                }
                throw new IllegalStateException(
                        "[Pellet] 推理正在进行中" + inProgress + "（持锁线程 " + ownerDesc + "）: ontologyId=" + ontologyId);
            }
        }
        final String reasoningTenantKey = canonicalTenantId(tenantId);
        try {
            pelletLockOwners.put(ontologyId, Thread.currentThread());
            // 按租户记录在途推理（持锁即算），供 compact 按租户判断是否需要让路
            activeReasoningByTenant.merge(reasoningTenantKey, 1, Integer::sum);
            // 双重检查：获取锁后再次确认是否已完成物化
            if (pelletMaterialized.containsKey(materializeCacheKey(tenantId, ontologyId))) {
                log.debug("[Pellet] 推理物化已完成（并发等待后检测），跳过: ontologyId={}", ontologyId);
                return true;
            }
            long start = System.currentTimeMillis();
            log.info("[Pellet] 开始推理物化: ontologyId={}", ontologyId);
            if (logSink != null) logSink.accept("info", "[Pellet] 开始推理物化");
            updateReasoningProgress(ontologyId, 0, "开始推理");
            // 防御性检查：调用方必须在事务外调用本方法，否则嵌套 begin/end 会导致死锁
            if (tenantManager.getDataset(tenantId).isInTransaction()) {
                log.error("[Pellet] 检测到调用方在活跃事务内调用 materializePelletInferences，"
                        + "这会导致嵌套事务死锁！调用栈将指示问题调用方。ontologyId={}", ontologyId);
                throw new IllegalStateException(
                        "materializePelletInferences 必须在 TDB2 事务外调用，检测到活跃事务");
            }
            // 无 OWL TBox 公理：Pellet 只会复述显式声明（推断恒为 0），跳过 OWL-DL 推理，
            // 直接执行 SWRL 规则物化。省去整库 Turtle 序列化 + OWL API 转换 + reasoner
            // 的大额内存/耗时开销（这些是超大实例库物化 OOM 的主要来源之一）。
            // 此分支必须先于下方规模守卫：SWRL 物化内部有自己的规模处理（超大实例库走
            // 规则相关投影的增量路径），不受 OWL-DL 全库内存上界约束。
            if (!hasOwlTboxAxioms(tenantId, ontologyId)) {
                log.info("[Pellet] 无 TBox 公理，跳过 OWL-DL 推理，直接执行 SWRL: ontologyId={}", ontologyId);
                if (logSink != null) logSink.accept("info", "[Pellet] 无 TBox 公理，跳过 OWL-DL，直接 SWRL 物化");
                updateReasoningProgress(ontologyId, 60, "跳过OWL-DL，执行SWRL");
                long jenaInferred = materializeSwrlRules(tenantId, ontologyId, logSink);
                pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
                pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId));
                pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
                markPelletMaterializedInTdb2(tenantId, ontologyId);
                long elapsed = System.currentTimeMillis() - start;
                log.info("[Pellet] SWRL物化完成(无TBox): ontologyId={}, SWRL推断={}, 耗时={}ms",
                        ontologyId, jenaInferred, elapsed);
                if (logSink != null) logSink.accept("success",
                        String.format("[Pellet] 推理物化完成: SWRL=%d 条推断（无 TBox，跳过 OWL-DL），耗时 %dms",
                                jenaInferred, elapsed));
                updateReasoningProgress(ontologyId, 100, "已完成");
                return true;
            }

            // 规模守卫：超大实例库（数 GB / 千万级三元组）做完整 OWL-DL 推理不可行——
            // 读全模型序列化 + OWL API 转换 + Pellet 推理会把堆打爆（OOM），且无超时兜底。
            // 超过阈值跳过 OWL-DL，但 SWRL 仍走增量投影继续物化（不丢规则推理）。
            long maxMat = resolveMaxMatTriples();
            long tripleCount = countNamedModelTriples(tenantId, ontologyId, maxMat);
            if (tripleCount > maxMat) {
                // 超大 + 有 TBox：完整 OWL-DL 推理不可行（OOM），但 SWRL 可走规则相关投影的增量路径。
                // 已知局限：依赖 Pellet 类层次/属性闭包推断的 SWRL 规则（body 引用仅推断出的类型）不触发。
                log.warn("[Pellet] 模型过大（三元组数 > {}，有界计数未精确统计），跳过 OWL-DL 推理，仅执行增量 SWRL: ontologyId={}",
                        maxMat, ontologyId);
                if (logSink != null) logSink.accept("warn",
                        "[Pellet] 模型过大，跳过 OWL-DL 推理，仅执行 SWRL（增量投影）");
                updateReasoningProgress(ontologyId, 60, "跳过OWL-DL(过大)，执行SWRL");
                long jenaInferred = materializeSwrlRules(tenantId, ontologyId, logSink);
                pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
                pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId));
                pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
                markPelletMaterializedInTdb2(tenantId, ontologyId);
                long elapsed = System.currentTimeMillis() - start;
                log.info("[Pellet] SWRL物化完成(超大跳过OWL-DL): ontologyId={}, SWRL推断={}, 耗时={}ms",
                        ontologyId, jenaInferred, elapsed);
                if (logSink != null) logSink.accept("success",
                        String.format("[Pellet] 推理物化完成: SWRL=%d 条推断（模型过大跳过 OWL-DL），耗时 %dms",
                                jenaInferred, elapsed));
                updateReasoningProgress(ontologyId, 100, "已完成");
                return true;
            }

            // 引擎选择：reasoning.owl-dl-engine=jena 时用 Jena 规则式 OWL-Micro 推理替代 Pellet（避免 tableau 卡死）。
            if ("jena".equalsIgnoreCase(owlDlEngine)) {
                return materializeWithJenaReasoner(tenantId, ontologyId, logSink);
            }

            // 1. 从 TDB2 读取原始模型（独立线程 + 超时，避免写锁被占用时 begin(READ) 无限阻塞、进度卡在 5%）
            updateReasoningProgress(ontologyId, 5, "读取TDB2模型");
            String turtleString = readBaseModelTurtleWithTimeout(tenantId, ontologyId, tdb2ReadTimeoutSec);
            if (turtleString == null) {
                log.warn("[Pellet] 跳过推理物化（本体为空，图内无三元组）: ontologyId={}", ontologyId);
                if (logSink != null) logSink.accept("warn", "[Pellet] 跳过：本体为空（图内无三元组）");
                clearReasoningProgress(ontologyId);
                pelletMaterializeSkipped.put(materializeCacheKey(tenantId, ontologyId), "本体为空");
                return false;
            }

            // 2. 将 Jena Model 转换为 OWLOntology（通过 RDF/Turtle 字符串中转）
            updateReasoningProgress(ontologyId, 15, "转换OWL API本体");
            OWLOntologyManager owlManager = OWLManager.createOWLOntologyManager();
            OWLOntology owlOntology = owlManager.loadOntologyFromOntologyDocument(
                    new ByteArrayInputStream(turtleString.getBytes("UTF-8")));

            updateReasoningProgress(ontologyId, 20, "标准化数据类型");
            normalizeDatatypes(owlOntology, logSink);

            // 3. 使用 Pellet 执行完整 OWL-DL + SWRL 推理
            updateReasoningProgress(ontologyId, 25, "Pellet推理中");
            OWLReasonerFactory pelletFactory = new PelletReasonerFactory();
            OWLReasoner reasoner = pelletFactory.createReasoner(owlOntology);
            boolean pelletTimedOut;
            try {
                pelletTimedOut = precomputeWithTimeout(reasoner, pelletReasonTimeoutSec);
            } catch (InconsistentOntologyException e) {
                log.warn("[Pellet] 本体不一致，跳过推理物化: {}, reason={}",
                        ontologyId, e.getMessage());
                if (logSink != null) logSink.accept("warn",
                        "[Pellet] 本体不一致: " + e.getMessage());
                // 先输出数据类型不匹配诊断（不依赖 reasoner，安全）
                List<String> datatypeDiags = collectDatatypeMismatchDiagnostics(owlOntology);
                if (!datatypeDiags.isEmpty()) {
                    for (String diag : datatypeDiags) {
                        log.warn("[Pellet] {}", diag);
                        if (logSink != null) logSink.accept("warn", "[Pellet] " + diag);
                    }
                }
                // 尝试收集不可满足类（reasoner 处于不一致状态时可能再次抛异常）
                try {
                    List<String> unsatisfiableClasses = collectUnsatisfiableClasses(owlOntology, reasoner);
                    if (!unsatisfiableClasses.isEmpty()) {
                        String msg = "[Pellet] 不可满足类 (" + unsatisfiableClasses.size() + " 个): "
                                + String.join(", ", unsatisfiableClasses.subList(0,
                                        Math.min(20, unsatisfiableClasses.size())));
                        log.warn("{}", msg);
                        if (logSink != null) logSink.accept("warn", msg);
                    }
                } catch (Exception diagnosticEx) {
                    log.warn("[Pellet] 无法收集不可满足类: {}", diagnosticEx.getMessage());
                    if (logSink != null) logSink.accept("warn",
                            "[Pellet] 无法收集不可满足类: " + diagnosticEx.getMessage());
                }
                // 不设置 pelletMaterialized 标记，不吞异常——调用方需要知道推理未完成
                clearReasoningProgress(ontologyId);
                throw new RuntimeException(
                        "[Pellet] 推理物化失败（本体不一致）: ontologyId=" + ontologyId, e);
            }

            if (pelletTimedOut) {
                // Pellet OWL-DL 推理超时：跳过 OWL-DL 推断提取与写回，仅执行 SWRL（不丢 SWRL 规则推理）。
                updateReasoningProgress(ontologyId, 90, "跳过OWL-DL(超时)，执行SWRL");
                long jenaInferred = materializeSwrlRules(tenantId, ontologyId, logSink);
                pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
                pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId));
                pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
                markPelletMaterializedInTdb2(tenantId, ontologyId);
                long elapsed = System.currentTimeMillis() - start;
                log.info("[Pellet] SWRL物化完成(Pellet超时跳过OWL-DL): ontologyId={}, SWRL推断={}, 耗时={}ms",
                        ontologyId, jenaInferred, elapsed);
                if (logSink != null) logSink.accept("success",
                        String.format("[Pellet] 推理物化完成: SWRL=%d 条推断（Pellet 超时跳过 OWL-DL），耗时 %dms",
                                jenaInferred, elapsed));
                updateReasoningProgress(ontologyId, 100, "已完成");
                return true;
            }

            if (!reasoner.isConsistent()) {
                log.warn("[Pellet] 本体不一致，跳过推理物化: {}", ontologyId);
                if (logSink != null) logSink.accept("warn",
                        "[Pellet] 本体不一致（post-check），跳过推理物化");
                List<String> datatypeDiags = collectDatatypeMismatchDiagnostics(owlOntology);
                if (!datatypeDiags.isEmpty()) {
                    for (String diag : datatypeDiags) {
                        log.warn("[Pellet] {}", diag);
                        if (logSink != null) logSink.accept("warn", "[Pellet] " + diag);
                    }
                }
                try {
                    List<String> unsatisfiableClasses = collectUnsatisfiableClasses(owlOntology, reasoner);
                    if (!unsatisfiableClasses.isEmpty()) {
                        String msg = "[Pellet] 不可满足类 (" + unsatisfiableClasses.size() + " 个): "
                                + String.join(", ", unsatisfiableClasses.subList(0,
                                        Math.min(20, unsatisfiableClasses.size())));
                        log.warn("{}", msg);
                        if (logSink != null) logSink.accept("warn", msg);
                    }
                } catch (Exception diagnosticEx) {
                    log.warn("[Pellet] 无法收集不可满足类: {}", diagnosticEx.getMessage());
                    if (logSink != null) logSink.accept("warn",
                            "[Pellet] 无法收集不可满足类: " + diagnosticEx.getMessage());
                }
                // 不设置 pelletMaterialized 标记，不吞异常——调用方需要知道推理未完成
                clearReasoningProgress(ontologyId);
                throw new RuntimeException(
                        "[Pellet] 推理物化失败（本体不一致）: ontologyId=" + ontologyId);
            }

            // 4. 提取推断三元组到 Jena Model
            updateReasoningProgress(ontologyId, 80, "提取推断三元组");
            Model inferredModel = ModelFactory.createDefaultModel();
            String rdfType = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";
            int inferredCount = 0;

            // 4a. 推断的类型声明（rdf:type）— 包括 SWRL 规则产生的推断
            for (OWLNamedIndividual individual : owlOntology.getIndividualsInSignature()) {
                NodeSet<OWLClass> typeNodes = reasoner.getTypes(individual, false);
                for (OWLClass cls : typeNodes.entities().collect(Collectors.toList())) {
                    // 跳过 owl:Thing 和 owl:Nothing
                    if (cls.isOWLThing() || cls.isOWLNothing()) continue;
                    // 跳过 skolem 化的匿名类表达式（unionOf/restriction 等空白节点导入时被映射为
                    // urn:ontomind:bnid:N 的 IRI）。Pellet 按 domain/range 公理给个体补的这类
                    // rdf:type 断言对用户不可读（成员类会单独断言），写回会以裸数字混进前端类统计。
                    if (cls.getIRI().toString().startsWith(SKOLEM_BNID_PREFIX)) continue;
                    // 检查是否为显式声明（已在原始 TTL 中）
                    boolean isExplicit = owlOntology.getClassAssertionAxioms(individual).stream()
                            .anyMatch(ax -> ax.getClassExpression().isOWLClass()
                                    && ax.getClassExpression().asOWLClass().equals(cls));
                    if (!isExplicit) {
                        Resource s = ResourceFactory.createResource(individual.getIRI().toString());
                        Property p = ResourceFactory.createProperty(rdfType);
                        Resource o = ResourceFactory.createResource(cls.getIRI().toString());
                        inferredModel.add(s, p, o);
                        inferredCount++;
                    }
                }
            }

            // 4b. 推断的对象属性值（SWRL 规则产生的属性断言）
            for (OWLObjectProperty prop : owlOntology.getObjectPropertiesInSignature()) {
                for (OWLNamedIndividual individual : owlOntology.getIndividualsInSignature()) {
                    NodeSet<OWLNamedIndividual> valueNodes = reasoner.getObjectPropertyValues(individual, prop);
                    for (OWLNamedIndividual value : valueNodes.entities().collect(Collectors.toList())) {
                        // 检查是否为显式声明
                        boolean isExplicit = owlOntology.getObjectPropertyAssertionAxioms(individual).stream()
                                .anyMatch(ax -> ax.getProperty().equals(prop) && ax.getObject().equals(value));
                        if (!isExplicit) {
                            Resource s = ResourceFactory.createResource(individual.getIRI().toString());
                            Property p = ResourceFactory.createProperty(prop.getIRI().toString());
                            Resource o = ResourceFactory.createResource(value.getIRI().toString());
                            inferredModel.add(s, p, o);
                            inferredCount++;
                        }
                    }
                }
            }

            // 4c. 推断的数据属性值（SWRL 规则产生的数据属性断言）
            for (OWLDataProperty prop : owlOntology.getDataPropertiesInSignature()) {
                for (OWLNamedIndividual individual : owlOntology.getIndividualsInSignature()) {
                    Set<OWLLiteral> values = reasoner.getDataPropertyValues(individual, prop);
                    for (OWLLiteral value : values) {
                        boolean isExplicit = owlOntology.getDataPropertyAssertionAxioms(individual).stream()
                                .anyMatch(ax -> ax.getProperty().equals(prop) && ax.getObject().equals(value));
                        if (!isExplicit) {
                            Resource s = ResourceFactory.createResource(individual.getIRI().toString());
                            Property p = ResourceFactory.createProperty(prop.getIRI().toString());
                            Literal o = ResourceFactory.createTypedLiteral(value.getLiteral());
                            inferredModel.add(s, p, o);
                            inferredCount++;
                        }
                    }
                }
            }

            // 5. 将推断三元组写入 TDB2
            if (logSink != null) logSink.accept("info", String.format("[Pellet] 写入 TDB2: %d 条推断", inferredCount));
            updateReasoningProgress(ontologyId, 80, "写入TDB2");
            // 推理产物同样按装载口径校验（内置函数可能产出边界词法），且必须在写锁外取配置
            sanitizeLiteralsForLoad(inferredModel);
            tenantManager.inWrite(tenantId, ds -> {
                Model namedModel = ds.getNamedModel(ontologyId);
                purgeJenaInternalTriples(namedModel);
                namedModel.add(inferredModel);
                return null;
            }, deleteWriteTimeout());

            // 5b. Pellet 推断溯源：写入 provenance 图，供重物化前回放删除（保证增量重灌幂等）
            if (provenanceService != null && !inferredModel.isEmpty()) {
                try { provenanceService.recordPelletInferred(tenantId, ontologyId, inferredModel); } catch (Exception ignored) {}
            }

            // 6. 使用 Jena GenericRuleReasoner 执行 SWRL 规则（需要 builtins 支持）
            updateReasoningProgress(ontologyId, 90, "执行Jena SWRL规则");
            if (logSink != null) logSink.accept("info", "[SWRL] 开始 SWRL 规则物化...");
            long jenaInferred = materializeSwrlRules(tenantId, ontologyId, logSink);
            long totalInferred = inferredCount + jenaInferred;

            pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
            pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId)); // 成功后清除失败标记
            pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
            markPelletMaterializedInTdb2(tenantId, ontologyId);
            long elapsed = System.currentTimeMillis() - start;
            log.info("[Pellet] 推理物化完成: ontologyId={}, 推断三元组数={} (Pellet={}, Jena-SWRL={}), 耗时={}ms",
                    ontologyId, totalInferred, inferredCount, jenaInferred, elapsed);
            if (logSink != null) logSink.accept("success",
                    String.format("[Pellet] 推理物化完成: 共 %d 条推断 (Pellet=%d, SWRL=%d), 耗时 %dms",
                            totalInferred, inferredCount, jenaInferred, elapsed));
            updateReasoningProgress(ontologyId, 100, "已完成");
            return true;
        } catch (Throwable e) {
            // 用 Throwable（而非 Exception）兜底：OOM/StackOverflow 等 Error 会被线程池静默吞掉，
            // 若不在此拦截，进度会永远卡在中间值且无任何失败日志。
            log.error("[Pellet] 推理物化失败: ontologyId={}, error={}", ontologyId, e.getMessage(), e);
            if (logSink != null) logSink.accept("error", "[Pellet] 推理物化失败: " + e.getMessage());
            // 推理失败时清除进度，记录失败标记防止死循环重试
            clearReasoningProgress(ontologyId);
            pelletMaterializeFailed.put(materializeCacheKey(tenantId, ontologyId), e.getMessage());
            throw new RuntimeException(
                    "[Pellet] 推理物化失败: ontologyId=" + ontologyId + ", error=" + e.getMessage(), e);
        } finally {
            pelletLockOwners.remove(ontologyId, Thread.currentThread());
            activeReasoningByTenant.computeIfPresent(reasoningTenantKey, (k, v) -> v <= 1 ? null : v - 1);
            lock.unlock();
        }
    }

    /**
     * 清除已物化的推断三元组并重建（TTL 重新加载时调用）
     */
    public void clearAndRematerialize(String tenantId, String ontologyId) {
        clearAndRematerialize(tenantId, ontologyId, null);
    }

    /**
     * 清除已物化的推断三元组并重建，支持进度回调。
     */
    public boolean clearAndRematerialize(String tenantId, String ontologyId, BiConsumer<String, String> logSink) {
        if (logSink != null) logSink.accept("info", "清除旧推理结果...");
        String cacheKey = materializeCacheKey(tenantId, ontologyId);
        // 标记在途重物化：覆盖「删除标记 → materializePelletInferences」整个窗口，阻止并发
        // restorePelletMaterializedFromTdb2 把 TDB2 里的旧标记读回内存缓存，避免 3591 双重检查误跳过。
        rematerializingInFlight.add(cacheKey);
        try {
            pelletMaterialized.remove(cacheKey);
            pelletMaterializeFailed.remove(cacheKey); // 清除失败标记，允许重新尝试
            pelletMaterializeSkipped.remove(cacheKey); // 清除跳过标记，重新评估规模守卫
            removePelletMaterializedFromTdb2(tenantId, ontologyId);
            // Clear old provenance data before re-materialization
            if (provenanceService != null) {
                try { provenanceService.clearAllProvenance(tenantId, ontologyId); } catch (Exception ignored) {}
            }
            if (logSink != null) logSink.accept("info", "开始 Pellet + SWRL 推理物化...");
            // 成功/跳过 的日志已在 materializePelletInferences 内通过 logSink 输出，此处不再重复
            return materializePelletInferences(tenantId, ontologyId, logSink);
        } finally {
            rematerializingInFlight.remove(cacheKey);
        }
    }

    /**
     * 只对指定命名图重跑 SWRL 物化（不重跑 OWL-DL），供「测试规则并结果写入TDB2」后触发。
     *
     * <p>先按 per-rule 溯源清除上一轮 SWRL 推断（否则 step 0 会读到旧推断值，少推或写错 head 属性），
     * 再走 {@link #materializeSwrlRules}：小图全量，超过规模阈值自动切「规则相关投影流式分块」增量路径。</p>
     *
     * @return 本次 SWRL 推断出的三元组数
     */
    public long materializeSwrlOnly(String tenantId, String graphUri) {
        return materializeSwrlOnly(tenantId, graphUri, null);
    }

    /** 同上，附带 logSink 回传推理过程日志（供「测试规则并结果写入TDB2」进度弹窗分段展示）。 */
    public long materializeSwrlOnly(String tenantId, String graphUri, BiConsumer<String, String> logSink) {
        if (provenanceService != null) {
            try { provenanceService.clearSwrlProvenance(tenantId, graphUri); } catch (Exception ignored) {}
        }
        return materializeSwrlRules(tenantId, graphUri, logSink);
    }

    /**
     * 只对指定命名图重跑「选中规则子集」的 SWRL 物化（「勾选规则执行」专用）：
     * <ul>
     *   <li>仅清除这些规则的溯源图并回放删除其旧推断，其它规则的推断原样保留；</li>
     *   <li>前向物化只跑选中的 FC 规则（{@code ruleUris} 过滤），BC 注册仍按全量规则幂等重建（BC 惰性求值，无物化结果可保留）。</li>
     * </ul>
     *
     * @param ruleUris   选中规则的 swrl:Imp 完整 URI 集合（用于 FC 过滤）
     * @param ruleLabels 选中规则的 rdfs:label（规则名，用于溯源图名兜底匹配）
     * @return 本次选中规则推断出的三元组数
     */
    public long materializeSwrlOnly(String tenantId, String graphUri,
                                    java.util.Set<String> ruleUris, java.util.Map<String, String> ruleIdToLabel) {
        return materializeSwrlOnly(tenantId, graphUri, ruleUris, ruleIdToLabel, null);
    }

    /** 同上，附带 logSink 回传推理过程日志。 */
    public long materializeSwrlOnly(String tenantId, String graphUri,
                                    java.util.Set<String> ruleUris, java.util.Map<String, String> ruleIdToLabel,
                                    BiConsumer<String, String> logSink) {
        return materializeSwrlOnly(tenantId, graphUri, ruleUris, ruleIdToLabel, logSink, null);
    }

    /** 同上，附带 ruleHits 回传每条规则的命中数（规则名 → 命中条数），供前端展示规则成功/失败。 */
    public long materializeSwrlOnly(String tenantId, String graphUri,
                                    java.util.Set<String> ruleUris, java.util.Map<String, String> ruleIdToLabel,
                                    BiConsumer<String, String> logSink, java.util.Map<String, Integer> ruleHits) {
        return materializeSwrlOnly(tenantId, graphUri, ruleUris, ruleIdToLabel, logSink, ruleHits, null, null);
    }

    /** 同上，附带 ruleHits + 结构化诊断(diagnostics) + 单步调试(ruleDebug)，供「测试并写入」回传定位信息。 */
    public long materializeSwrlOnly(String tenantId, String graphUri,
                                    java.util.Set<String> ruleUris, java.util.Map<String, String> ruleIdToLabel,
                                    BiConsumer<String, String> logSink, java.util.Map<String, Integer> ruleHits,
                                    java.util.List<Map<String, String>> diagnostics,
                                    java.util.List<Map<String, Object>> ruleDebug) {
        if (provenanceService != null) {
            try {
                java.util.Set<String> fragments = new java.util.LinkedHashSet<>();
                if (ruleUris != null) {
                    for (String u : ruleUris) if (u != null && !u.isBlank()) fragments.add(jenaSafeRuleName(u));
                }
                if (ruleIdToLabel != null) {
                    for (String l : ruleIdToLabel.values()) if (l != null && !l.isBlank()) fragments.add(l);
                }
                provenanceService.clearSwrlProvenanceForRules(tenantId, graphUri, fragments);
            } catch (Exception ignored) {}
        }
        return materializeSwrlRules(tenantId, graphUri, logSink, ruleUris, ruleHits, ruleIdToLabel, diagnostics, ruleDebug);
    }

    /**
     * 只替换命名图中的 SWRL 规则定义（不动实例数据），供「测试规则并结果写入TDB2」使用。
     *
     * <p>实例图是 Step5 用「本体 TTL + 实例数据」合成后单独载入的，规则随图固化；在本体里改规则
     * 不会自动进入已加载的实例图。此方法从最终 TTL 解析出 SWRL 规则三元组，先在原图内删除旧规则
     * （Imp / 原子节点 / 参数列表 / 变量声明），再写入新规则，实例数据保持不变。</p>
     *
     * @param ontologyTtlContent 本体最终 TTL（含最新 SWRL 段）
     * @return 写入后图内规则条数；TTL 里没有规则时返回 0 且不改动图
     */
    public int replaceSwrlRulesInGraph(String tenantId, String graphUri, String ontologyTtlContent) {
        Model ontologyModel = ModelFactory.createDefaultModel();
        ontologyModel.read(new StringReader(TtlSyntaxFixer.fixAll(ontologyTtlContent)), null, "TURTLE");
        // ★ 防御：TTL 里若已存在原子撞车（同一 BuiltinAtom 多份 swrl:builtin），全量重写会原样搬进图，提前 WARN 暴露
        java.util.List<String> ttlCollided = detectBuiltinAtomCollision(ontologyModel);
        if (!ttlCollided.isEmpty()) {
            log.warn("[SWRL合入] TTL 存在 SWRL 原子撞车 {}（同一 BuiltinAtom 多份 swrl:builtin，区间约束可能丢），建议重建 SWRL 段: graph={}",
                    ttlCollided, graphUri);
        }
        Model newRules = extractSwrlRuleTriples(ontologyModel);
        if (newRules.isEmpty()) {
            // 本体侧规则被删光时也要继续：把实例图里的旧规则一并清掉，避免“删了规则还在推”
            log.warn("[SWRL合入] 本体 TTL 中没有 SWRL 规则，将清空命名图旧规则: graph={}", graphUri);
        }
        final int[] ruleCount = {0};
        tenantManager.inWrite(tenantId, ds -> {
            Model graph = ds.getNamedModel(graphUri);
            Model oldRules = extractSwrlRuleTriples(graph);
            if (!oldRules.isEmpty()) {
                graph.remove(oldRules);
            }
            // ★ 空白节点重命名后再写入：规则里的 RDF 列表在解析 TTL 时会拿到 _:b0 / _:b1 这类标签，
            //   与实例图里既有空白节点同标签会被 Jena 当成同一个节点，导致两边的列表互相串链。
            graph.add(copyWithFreshBlankNodes(newRules));
            ruleCount[0] = countSwrlImps(graph);
            return null;
        });
        log.info("[SWRL合入] 命名图规则已替换: graph={}, 旧规则三元组={}, 规则数={}",
                graphUri, newRules.size(), ruleCount[0]);
        return ruleCount[0];
    }

    /**
     * 只替换命名图中的「选中规则子集」的 SWRL 规则定义（不动实例数据，也不动其它规则），供「勾选规则执行」使用。
     * <p>从最终 TTL 中按 {@code ruleId} 注解（{@link #SWRL_RULE_ID_PROP}）精确匹配目标 swrl:Imp，
     * 旧图无注解时回退到 {@code rdfs:label == 规则名} 匹配；替换图内同名旧规则，其它规则保持不动。</p>
     *
     * @param ruleIdToLabel 选中规则 ruleId → 规则名（BusinessRule.name，即 TTL 中 swrl:Imp 的 rdfs:label）
     * @return 替换成功的规则 swrl:Imp 完整 URI 集合（供后续只物化这些规则）
     */
    public java.util.Set<String> replaceSwrlRulesInGraph(String tenantId, String graphUri,
                                                        String ontologyTtlContent, java.util.Map<String, String> ruleIdToLabel) {
        Model ontologyModel = ModelFactory.createDefaultModel();
        ontologyModel.read(new StringReader(TtlSyntaxFixer.fixAll(ontologyTtlContent)), null, "TURTLE");
        // ★ 防御：TTL 里若已存在原子撞车（同一 BuiltinAtom 多份 swrl:builtin），全量重写会原样搬进图，提前 WARN 暴露
        java.util.List<String> ttlCollided = detectBuiltinAtomCollision(ontologyModel);
        if (!ttlCollided.isEmpty()) {
            log.warn("[SWRL合入] TTL 存在 SWRL 原子撞车 {}（同一 BuiltinAtom 多份 swrl:builtin，区间约束可能丢），建议重建 SWRL 段: graph={}",
                    ttlCollided, graphUri);
        }
        // ★ 全量重写（与 3 参版本同口径）：规则/原子 IRI 是位置序号（:SWRLRule_4 / :Atom_4_body2），
        //   规则重排序后，只按选中规则做「同名替换」会撞车——选中规则的新位置可能被另一个未选中规则
        //   的旧位置占用，同名 IRI 被 Jena 合并 → 同一 BuiltinAtom 出现两份 swrl:builtin（区间约束随机丢一个）。
        //   所以这里删掉图内全部旧规则、写入 TTL 全部新规则，保证图内规则恒与 TTL 一致；
        //   「只执行选中规则」的语义仍由 materializeSwrlOnly 的 fcRuleUris 过滤保证。
        Model newRules = extractSwrlRuleTriples(ontologyModel);
        java.util.Set<String> selectedUris = new java.util.LinkedHashSet<>();
        for (java.util.Map.Entry<String, String> e : ruleIdToLabel.entrySet()) {
            String ruleId = e.getKey();
            String label = e.getValue();
            // 优先按 ruleId 注解精确匹配；旧 TTL（无注解）回退到 rdfs:label 名称匹配
            Resource newImp = findSwrlImpByRuleId(ontologyModel, ruleId);
            if (newImp == null) newImp = findSwrlImpByLabel(ontologyModel, label);
            if (newImp == null) {
                log.warn("[SWRL合入] TTL 中未找到目标规则 ruleId={}, label={}, 跳过: graph={}", ruleId, label, graphUri);
                continue;
            }
            // ★ 检测规则名漂移：ruleId 注解命中的规则，其 TTL rdfs:label 应与 BusinessRule.name 一致。
            // 不一致说明保存/TTL 生成阶段规则名被改写（如「台区日输入电量」存成「分支日输入电量」），
            // 推理侧按 ruleId 匹配是对的，但前端看到的是 TTL 里的错名，打 WARN 暴露上游改名逻辑。
            String ttlLabel = swrlImpLabel(ontologyModel, newImp);
            if (ttlLabel != null && !ttlLabel.equals(label)) {
                log.warn("[SWRL合入] 规则名漂移: BusinessRule.name='{}' vs TTL rdfs:label='{}' (ruleId={}, uri={})",
                        label, ttlLabel, ruleId, newImp.getURI());
            }
            // ★ 校验规则引用的类/属性是否在本体 TTL 中声明（属性名漂移会导致规则 0 命中，提前暴露便于定位）
            java.util.List<String> undeclared = checkRuleUndeclaredRefs(ontologyModel, newImp);
            if (!undeclared.isEmpty()) {
                log.warn("[SWRL合入] 规则 '{}' 引用了本体未声明的类/属性 {}，推理可能 0 命中（请核对规则属性名 vs 本体 TTL）",
                        label, undeclared);
            }
            if (newImp.getURI() != null) selectedUris.add(newImp.getURI());
        }
        tenantManager.inWrite(tenantId, ds -> {
            Model graph = ds.getNamedModel(graphUri);
            Model oldRules = extractSwrlRuleTriples(graph);
            if (!oldRules.isEmpty()) {
                graph.remove(oldRules);
            }
            if (!newRules.isEmpty()) {
                graph.add(copyWithFreshBlankNodes(newRules));
            }
            return null;
        });
        log.info("[SWRL合入] 选中规则已全量重写: graph={}, 选中 {} 条, uris={}",
                graphUri, ruleIdToLabel.size(), selectedUris);
        return selectedUris;
    }

    /**
     * 从指定命名图中删除单条 SWRL 规则定义（只删规则本体 swrl:Imp + body/head 原子 + 参数 RDF 列表 +
     * 引用的变量声明），不动实例数据、不动其它规则、<b>不动推断结果</b>。供「规则浏览」页删除 TDB2 中的 SWRL 规则。
     *
     * <p>删除后按剩余规则重建该图的 BC 拦截状态：若删掉的是 BC 规则，残留的拦截谓词索引 / OxiRS 注册
     * 仍会让已删除规则在 SPARQL 查询时继续拦截、产出过期推断，必须重分类重注册。</p>
     *
     * @param ruleIri 目标规则 swrl:Imp 的完整 URI
     * @return 删除的三元组数；未找到该规则时返回 0
     */
    public int deleteSwrlRuleInGraph(String tenantId, String graphUri, String ruleIri) {
        return deleteSwrlRuleInGraph(tenantId, graphUri, ruleIri, false);
    }

    /**
     * 从指定命名图中删除单条 SWRL 规则定义，可选同时清除该规则推导出的推断结果。
     *
     * <p>删除规则定义后按剩余规则重建 BC 拦截状态。当 {@code removeInferred=true} 时，
     * 通过溯源图（{@code {graphUri}:prov:rule:{ruleName}}）回放删除该规则推导的<b>非共享</b>推断三元组
     * （被其它规则也推导出的三元组保留，避免误删其它规则的贡献），并移除该规则的溯源图；
     * 这样「删规则」可同步撤销该规则此前写入的推断结论。</p>
     *
     * @param ruleIri        目标规则 swrl:Imp 的完整 URI
     * @param removeInferred 是否同时删除该规则推导出的推断结果
     * @return 删除的规则定义三元组数；未找到该规则时返回 0
     */
    public int deleteSwrlRuleInGraph(String tenantId, String graphUri, String ruleIri, boolean removeInferred) {
        if (ruleIri == null || ruleIri.isBlank()) return 0;
        final int[] removed = {0};
        final String[] ruleLabel = {null};
        tenantManager.inWrite(tenantId, ds -> {
            Model graph = ds.getNamedModel(graphUri);
            if (graph == null || graph.isEmpty()) return null;
            Resource imp = graph.getResource(ruleIri);
            if (!graph.contains(imp, RDF.type, graph.createResource(SWRL_NS + "Imp"))) {
                return null;
            }
            // 读规则名（rdfs:label）：溯源图按 label 归一化命名，删除推断结果时按名定位
            Statement labelStmt = imp.getProperty(graph.createProperty(RDFS_NS + "label"));
            if (labelStmt != null) ruleLabel[0] = literalString(labelStmt.getObject());
            Model ruleTriples = extractSingleRuleTriples(graph, imp);
            if (!ruleTriples.isEmpty()) {
                graph.remove(ruleTriples);
                removed[0] = (int) ruleTriples.size();
            }
            return null;
        });
        if (removed[0] > 0) {
            if (removeInferred && ruleLabel[0] != null && !ruleLabel[0].isBlank() && provenanceService != null) {
                try {
                    // 回放删除该规则推导的非共享三元组 + 移除其溯源图；无溯源/未命中时为安全空操作。
                    // 溯源图名与物化路径相关：OxiRS 路径按 label 命名、Jena 兜底路径按 jenaSafeRuleName(IRI) 命名，
                    // 故同时传 label 与 IRI 派生名两个候选（与 materializeSwrlOnly 的勾选规则执行口径一致）。
                    java.util.Set<String> fragments = new java.util.LinkedHashSet<>();
                    fragments.add(ruleLabel[0]);
                    fragments.add(jenaSafeRuleName(ruleIri));
                    provenanceService.clearSwrlProvenanceForRules(tenantId, graphUri, fragments);
                    log.info("[SWRL删除] 已删除规则推断结果: graph={}, rule={}", graphUri, ruleLabel[0]);
                } catch (Exception e) {
                    log.warn("[SWRL删除] 删除规则推断结果失败(忽略): graph={}, rule={}, error={}",
                            graphUri, ruleLabel[0], e.getMessage());
                }
            }
            resyncBcStateAfterRuleDelete(tenantId, graphUri);
        }
        log.info("[SWRL删除] 已从命名图删除规则: graph={}, ruleIri={}, 删除三元组={}, removeInferred={}",
                graphUri, ruleIri, removed[0], removeInferred);
        return removed[0];
    }

    /** 删除规则后按图内剩余规则重建 BC 拦截状态；图内已无规则（或重建失败）时清掉旧状态，避免过期推断。 */
    private void resyncBcStateAfterRuleDelete(String tenantId, String graphUri) {
        Model schemaModel;
        try {
            schemaModel = extractSchemaRuleModel(tenantId, graphUri);
        } catch (Exception e) {
            log.warn("[SWRL删除] 读取图失败，清空旧 BC 拦截状态: graph={}, error={}", graphUri, e.getMessage());
            clearBcQueryState(graphUri);
            return;
        }
        try {
            if (schemaModel.isEmpty() || convertSwrlToJenaRules(schemaModel).isEmpty()) {
                clearBcQueryState(graphUri);
                return;
            }
            SwrlRuleClassifier.ClassificationResult classification = swrlClassifier.classify(schemaModel);
            buildBcPredicateIndex(graphUri, classification);
            registerBcRulesToOxirs(tenantId, graphUri, classification, schemaModel);
        } catch (Exception e) {
            log.warn("[SWRL删除] 重建 BC 状态失败，清空旧拦截: graph={}, error={}", graphUri, e.getMessage());
            clearBcQueryState(graphUri);
        }
    }

    /** 抽取命名图中的 TBox 声明 + SWRL 规则结构子图（规模与 ABox 无关，用于规则删除后重建 BC 状态）。 */
    private Model extractSchemaRuleModel(String tenantId, String graphUri) {
        Dataset ds = tenantManager.getDataset(tenantId);
        Model schemaModel = ModelFactory.createDefaultModel();
        ds.begin(ReadWrite.READ);
        try {
            Model graph = ds.getNamedModel(graphUri);
            if (graph == null || graph.isEmpty()) return schemaModel;
            return extractSchemaAndRuleModel(graph);
        } finally {
            ds.end();
        }
    }

    /** 按 ruleId 注解（{@link #SWRL_RULE_ID_PROP}）精确匹配单个 swrl:Imp。 */
    private Resource findSwrlImpByRuleId(Model m, String ruleId) {
        if (m == null || m.isEmpty() || ruleId == null || ruleId.isBlank()) return null;
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Property ruleIdProp = ResourceFactory.createProperty(SWRL_RULE_ID_PROP);
        for (Resource imp : m.listResourcesWithProperty(RDF.type, swrlImpType).toList()) {
            Statement idStmt = imp.getProperty(ruleIdProp);
            if (idStmt != null && ruleId.equals(literalString(idStmt.getObject()))) {
                return imp;
            }
        }
        return null;
    }

    /** 按 rdfs:label 精确匹配单个 swrl:Imp。 */
    private Resource findSwrlImpByLabel(Model m, String label) {
        if (m == null || m.isEmpty() || label == null || label.isBlank()) return null;
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Property rdfsLabel = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#label");
        for (Resource imp : m.listResourcesWithProperty(RDF.type, swrlImpType).toList()) {
            Statement labelStmt = imp.getProperty(rdfsLabel);
            if (labelStmt != null && label.equals(literalString(labelStmt.getObject()))) {
                return imp;
            }
        }
        return null;
    }

    /** RDFNode → 纯字符串（字面量取词法形式，URI 取 URI，去掉 Jena 字面量 toString 的引号包裹）。 */
    private static String literalString(RDFNode n) {
        if (n == null) return "";
        if (n.isLiteral()) return n.asLiteral().getLexicalForm();
        if (n.isURIResource()) return n.asResource().getURI();
        return n.toString();
    }

    /** 读单个 swrl:Imp 的 rdfs:label（可能为 null）。 */
    private static String swrlImpLabel(Model m, Resource imp) {
        if (m == null || imp == null) return null;
        Property rdfsLabel = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#label");
        Statement st = imp.getProperty(rdfsLabel);
        return st != null ? literalString(st.getObject()) : null;
    }

    /**
     * 校验规则引用的类/属性是否在本体 TTL 中声明，返回未声明的 IRI 列表（去重）。
     * 用于「测试规则并结果写入TDB2」前暴露属性名/类名漂移——规则引用了本体不存在的属性时，推理必然 0 命中，提前打 WARN 便于定位。
     */
    private static java.util.List<String> checkRuleUndeclaredRefs(Model ontologyModel, Resource swrlImp) {
        java.util.List<String> undeclared = new java.util.ArrayList<>();
        if (ontologyModel == null || swrlImp == null) return undeclared;
        // 本体声明的类 + 属性（含注解属性，避免把 rdfs:label 之类误报）
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (String type : new String[]{OWL_NS + "Class", OWL_NS + "ObjectProperty", OWL_NS + "DatatypeProperty", OWL_NS + "AnnotationProperty"}) {
            Resource t = ResourceFactory.createResource(type);
            for (Resource r : ontologyModel.listResourcesWithProperty(RDF.type, t).toList()) {
                if (r.isURIResource()) declared.add(r.getURI());
            }
        }
        // 提取规则原子的 classPredicate / propertyPredicate 引用，逐一核对
        Model ruleTriples = extractSingleRuleTriples(ontologyModel, swrlImp);
        for (String predLocal : new String[]{"classPredicate", "propertyPredicate"}) {
            Property pred = ResourceFactory.createProperty(SWRL_NS + predLocal);
            StmtIterator it = ruleTriples.listStatements(null, pred, (RDFNode) null);
            try {
                while (it.hasNext()) {
                    RDFNode o = it.next().getObject();
                    if (o.isURIResource()) {
                        String uri = o.asResource().getURI();
                        if (!declared.contains(uri) && !undeclared.contains(uri)) {
                            undeclared.add(uri);
                        }
                    }
                }
            } finally {
                it.close();
            }
        }
        return undeclared;
    }

    /** 抽取单个 swrl:Imp 的完整规则三元组（Imp 自身语句 + body/head 原子 + 原子自身语句 + arguments 列表链 + 引用的变量声明）。 */
    private static Model extractSingleRuleTriples(Model m, Resource swrlImp) {
        Model out = ModelFactory.createDefaultModel();
        if (m == null || swrlImp == null) return out;
        m.listStatements(swrlImp, null, (RDFNode) null).forEachRemaining(out::add);
        java.util.Set<Resource> atoms = new java.util.LinkedHashSet<>();
        java.util.Set<Resource> argValues = new java.util.LinkedHashSet<>();
        for (String local : new String[]{"body", "head"}) {
            Statement listStmt = swrlImp.getProperty(m.createProperty(SWRL_NS + local));
            if (listStmt != null && listStmt.getObject().isResource()) {
                collectRdfListItems(m, listStmt.getObject().asResource(), atoms, out);
            }
        }
        Resource variableType = ResourceFactory.createResource(SWRL_NS + "Variable");
        for (Resource atom : atoms) {
            m.listStatements(atom, null, (RDFNode) null).forEachRemaining(out::add);
            // argument1/argument2（类原子 / 属性原子的变量槽）
            for (String local : new String[]{"argument1", "argument2"}) {
                Statement argStmt = atom.getProperty(m.createProperty(SWRL_NS + local));
                if (argStmt != null && argStmt.getObject().isResource()) {
                    argValues.add(argStmt.getObject().asResource());
                }
            }
            // swrl:arguments 列表（builtin 原子的变量/常量）
            Statement argsStmt = atom.getProperty(m.createProperty(SWRL_NS + "arguments"));
            if (argsStmt != null && argsStmt.getObject().isResource()) {
                java.util.Set<Resource> args = new java.util.HashSet<>();
                collectRdfListItems(m, argsStmt.getObject().asResource(), args, out);
                argValues.addAll(args);
            }
        }
        // 变量声明 var:x a swrl:Variable 是全局声明、不挂在 Imp 上，但原子 argument 引用它。
        // 缺失会导致 Jena 把变量误判为常量个体（convertSwrlToJenaRules 靠 RDF.type=Variable 识别变量）。
        // 这里把该规则引用的变量声明一并带出，避免「编辑规则引入新变量名」时变量声明丢失。
        for (Resource arg : argValues) {
            if (m.contains(arg, RDF.type, variableType)) {
                out.add(arg, RDF.type, variableType);
            }
        }
        return out;
    }

    /** 遍历 RDF 列表链：把链上列表节点的全部语句写入 out，并把 rdf:first 指向的项收集进 items。 */
    private static void collectRdfListItems(Model m, Resource head, java.util.Set<Resource> items, Model out) {
        Resource cur = head;
        java.util.Set<String> visited = new java.util.HashSet<>();
        while (cur != null && !cur.equals(RDF.nil)) {
            String key = cur.isAnon() ? cur.getId().getLabelString() : cur.getURI();
            if (key == null || !visited.add(key)) break;
            m.listStatements(cur, null, (RDFNode) null).forEachRemaining(out::add);
            Statement first = cur.getProperty(RDF.first);
            if (first != null && first.getObject().isResource()) {
                items.add(first.getObject().asResource());
            }
            Statement rest = cur.getProperty(RDF.rest);
            cur = (rest != null && rest.getObject().isResource()) ? rest.getObject().asResource() : null;
        }
    }

    /**
     * 抽取模型中的 SWRL 规则定义三元组（规则资源 + 原子 + 参数 RDF 列表 + 变量声明），
     * 用于「删旧规则 / 写新规则」。按固定谓词/类型索引查询，避免全图扫描大实例库。
     */
    private Model extractSwrlRuleTriples(Model m) {
        Model out = ModelFactory.createDefaultModel();
        if (m == null || m.isEmpty()) return out;
        // 1) SWRL 谓词语句（body/head/原子谓词/参数）
        for (String local : SWRL_OBJECT_PROPERTIES) {
            m.listStatements(null, m.createProperty(SWRL_NS + local), (RDFNode) null)
                    .forEachRemaining(out::add);
        }
        // 2) SWRL 类型资源（Imp / Variable / 各原子类型）的全部语句（含 rdfs:label/comment、变量声明）
        for (String local : SWRL_CLASSES) {
            List<Resource> typed = m.listResourcesWithProperty(RDF.type, m.createResource(SWRL_NS + local)).toList();
            for (Resource r : typed) {
                out.add(m.listStatements(r, null, (RDFNode) null));
            }
        }
        // 3) body/head/arguments 指向的 RDF 列表链（列表节点通常是空白节点，不会被上面两步覆盖）
        for (String local : new String[]{"body", "head", "arguments"}) {
            List<Statement> listHeads = m.listStatements(null, m.createProperty(SWRL_NS + local), (RDFNode) null)
                    .toList();
            for (Statement st : listHeads) {
                if (st.getObject().isResource()) {
                    collectRdfListChain(m, st.getObject().asResource(), out);
                }
            }
        }
        return out;
    }

    /** 沿 rdf:first/rdf:rest 收集 RDF 列表链的全部三元组（防环）。 */
    private void collectRdfListChain(Model m, Resource head, Model out) {
        Resource cur = head;
        java.util.Set<String> visited = new java.util.HashSet<>();
        while (cur != null && !cur.equals(RDF.nil)) {
            String key = cur.isAnon() ? cur.getId().getLabelString() : cur.getURI();
            if (key == null || !visited.add(key)) break;
            m.listStatements(cur, null, (RDFNode) null).forEachRemaining(out::add);
            Statement rest = cur.getProperty(RDF.rest);
            cur = (rest != null && rest.getObject().isResource()) ? rest.getObject().asResource() : null;
        }
    }

    /**
     * 复制模型并把空白节点换成全新 AnonId（保持同一源空白节点的映射一致），
     * 避免与目标图里已存在的同标签空白节点混淆。
     */
    private Model copyWithFreshBlankNodes(Model src) {
        Model dst = ModelFactory.createDefaultModel();
        java.util.Map<AnonId, AnonId> anonMap = new java.util.HashMap<>();
        StmtIterator it = src.listStatements();
        try {
            while (it.hasNext()) {
                Statement st = it.nextStatement();
                Resource s = st.getSubject().isAnon()
                        ? dst.createResource(anonMap.computeIfAbsent(st.getSubject().getId(), k -> new AnonId()))
                        : dst.createResource(st.getSubject().getURI());
                Property p = dst.createProperty(st.getPredicate().getURI());
                RDFNode obj = st.getObject();
                RDFNode o;
                if (obj.isAnon()) {
                    o = dst.createResource(anonMap.computeIfAbsent(obj.asResource().getId(), k -> new AnonId()));
                } else if (obj.isURIResource()) {
                    o = dst.createResource(obj.asResource().getURI());
                } else {
                    // 字面量（含数据类型/语言标记）交给 Jena 迁移到目标模型
                    o = obj.inModel(dst);
                }
                dst.add(s, p, o);
            }
        } finally {
            it.close();
        }
        return dst;
    }

    private int countSwrlImps(Model m) {
        return m.listResourcesWithProperty(RDF.type, m.createResource(SWRL_NS + "Imp")).toList().size();
    }

    /** 检测模型中的 SWRL 原子撞车：同一 BuiltinAtom 有多份 swrl:builtin（旧 SWRL 段残留 → 同名 IRI 合并）。 */
    private static java.util.List<String> detectBuiltinAtomCollision(Model m) {
        java.util.List<String> collided = new java.util.ArrayList<>();
        if (m == null || m.isEmpty()) return collided;
        Resource builtinAtomType = ResourceFactory.createResource(SWRL_NS + "BuiltinAtom");
        Property builtinProp = ResourceFactory.createProperty(SWRL_NS + "builtin");
        m.listResourcesWithProperty(RDF.type, builtinAtomType).forEachRemaining(atom -> {
            int cnt = 0;
            StmtIterator it = atom.listProperties(builtinProp);
            try {
                while (it.hasNext()) { it.next(); cnt++; }
            } finally {
                it.close();
            }
            if (cnt > 1 && atom.getURI() != null) collided.add(atom.getURI());
        });
        return collided;
    }

    /**
     * 清掉某命名图残留的 BC 查询状态（拦截谓词索引 / 拦截器 / OxiRS 已注册规则）。
     * <p>规则被删除或全部改为 FC 后必须调用，否则 SPARQL 仍按旧 BC 规则拦截并产出过期推断。</p>
     */
    private void clearBcQueryState(String graphUri) {
        if (graphUri == null || graphUri.isBlank()) return;
        bcPredicateIndex.remove(graphUri);
        interceptorCache.remove(graphUri);
        List<String> oldIds = registeredRuleIds.remove(graphUri);
        if (oldIds != null && !oldIds.isEmpty() && oxirsClient != null && oxirsClient.isEnabled()) {
            try {
                oxirsClient.removeRules(oldIds, graphUri);
                log.info("[Jena-SWRL] 规则集已无 BC，已从 OxiRS 移除旧规则 {} 条: {}", oldIds.size(), graphUri);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 移除旧 BC 规则失败（可能 OxiRS 已重启）: {}", e.getMessage());
            }
        }
    }

    private static final String[] SWRL_OBJECT_PROPERTIES = {
            "body", "head", "classPredicate", "propertyPredicate",
            "argument1", "argument2", "builtin", "arguments"
    };

    private static final String[] SWRL_CLASSES = {
            "Imp", "Variable", "ClassAtom", "IndividualPropertyAtom",
            "DatavaluedPropertyAtom", "BuiltinAtom", "SameIndividualAtom", "DifferentIndividualsAtom"
    };

    /**
     * 推理物化日志订阅：key = tenant\n graphUri。
     * <p>同一命名图的物化可能由查询热路径在后台触发；实例化 Step3 此时会跳过重复触发，
     * 挂接本监听后即可把后台物化的 SWRL 进度/规则命中/汇总同步进 Step3 日志窗口。</p>
     */
    private final ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<BiConsumer<String, String>>>
            materializeLogListeners = new ConcurrentHashMap<>();

    /**
     * 挂接当前命名图推理物化的日志（不触发推理，只订阅）。返回的句柄关闭后自动摘除。
     * 供实例化 Step3 在「已有后台物化在跑」时使用，避免日志窗口只剩一行「跳过重复触发」。
     */
    public AutoCloseable attachMaterializeLogListener(String tenantId, String ontologyId, BiConsumer<String, String> sink) {
        if (sink == null || ontologyId == null || ontologyId.isEmpty()) {
            return () -> { };
        }
        String key = materializeCacheKey(tenantId, ontologyId);
        java.util.concurrent.CopyOnWriteArrayList<BiConsumer<String, String>> listeners =
                materializeLogListeners.computeIfAbsent(key, k -> new java.util.concurrent.CopyOnWriteArrayList<>());
        listeners.add(sink);
        return () -> {
            listeners.remove(sink);
            if (listeners.isEmpty()) {
                materializeLogListeners.remove(key, listeners);
            }
        };
    }

    /** 把推理过程日志同时分发给调用方 logSink 与当前命名图挂接的监听者（监听者异常不影响推理）。 */
    private BiConsumer<String, String> broadcastLogSink(String tenantId, String ontologyId, BiConsumer<String, String> logSink) {
        if (ontologyId == null || ontologyId.isEmpty()) {
            return logSink != null ? logSink : (lvl, msg) -> { };
        }
        String key = materializeCacheKey(tenantId, ontologyId);
        return (level, msg) -> {
            if (logSink != null) {
                try {
                    logSink.accept(level, msg);
                } catch (Exception ignored) {
                }
            }
            java.util.List<BiConsumer<String, String>> listeners = materializeLogListeners.get(key);
            if (listeners != null) {
                for (BiConsumer<String, String> listener : listeners) {
                    try {
                        listener.accept(level, msg);
                    } catch (Exception ignored) {
                    }
                }
            }
        };
    }

    /**
     * 指定命名图是否已有推理物化在执行或排队（含查询触发的后台物化、在途重物化）。
     * 供实例化流水线去重：加载完成后若查询已触发后台物化，不再重复 clearAndRematerialize
     * （否则清溯源 + 抢锁会与在途推理互相打断）。
     */
    public boolean isReasoningMaterializing(String tenantId, String ontologyId) {
        if (ontologyId == null || ontologyId.isEmpty()) {
            return false;
        }
        if (pelletLockOwners.containsKey(ontologyId)) {
            return true;
        }
        String key = materializeCacheKey(tenantId, ontologyId);
        return pelletMaterializing.containsKey(key) || rematerializingInFlight.contains(key);
    }

    /**
     * 是否有任何租户/命名图的推理物化在途（含查询触发的后台物化与持锁重物化）。
     *
     * <p>仅用于无法按租户判断的场景（如迁移前遗留的单库布局）；正常多租户 compact 请用
     * {@link #hasInFlightReasoning(String)} 逐个租户判断，避免一个租户推理让整轮压缩让路。</p>
     */
    public boolean hasInFlightReasoning() {
        return !pelletMaterializing.isEmpty() || !rematerializingInFlight.isEmpty()
                || !pelletLockOwners.isEmpty() || !activeReasoningByTenant.isEmpty();
    }

    /**
     * 指定租户是否有任一命名图的推理物化在途。
     *
     * <p>覆盖两类窗口：异步触发路径的「已排队 + 执行中」（{@link #pelletMaterializing} /
     * {@link #rematerializingInFlight}，键为「租户\n图名」），以及同步/启动推理的持锁窗口
     * （{@link #activeReasoningByTenant}，这两个异步标记不会写入）。供离线 compact 按租户粒度让路：
     * 只跳过正在推理的租户，其余租户照常压缩。</p>
     */
    public boolean hasInFlightReasoning(String tenantId) {
        String tid = canonicalTenantId(tenantId);
        if (activeReasoningByTenant.containsKey(tid)) {
            return true;
        }
        String prefix = tid + "\n";
        for (String key : pelletMaterializing.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        for (String key : rematerializingInFlight) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 后台异步触发 Pellet 推理物化（fire-and-forget），供查询热路径使用。
     * <p>已物化（终态）、已失败、已跳过，或已在后台物化中（in-flight）时直接返回，不重复提交。
     * 物化在 {@link #pelletMaterializeExecutor} 独立线程执行，查询线程不再同步跑 Pellet，
     * 本次查询立即以无推理结果返回，物化完成后自动补全。</p>
     */
    private void materializePelletInferencesAsync(String tenantId, String ontologyId, BiConsumer<String, String> logSink) {
        if (pelletMaterialized.containsKey(materializeCacheKey(tenantId, ontologyId))) {
            return;
        }
        // in-flight 去重：已提交后台但未完成的物化不再重复提交
        if (pelletMaterializing.putIfAbsent(materializeCacheKey(tenantId, ontologyId), Boolean.TRUE) != null) {
            return;
        }
        try {
            pelletMaterializeExecutor.submit(() -> {
                try {
                    materializePelletInferences(tenantId, ontologyId, logSink);
                } catch (Exception e) {
                    log.warn("[Pellet] 后台推理物化失败 ({}): {}", ontologyId, e.getMessage());
                } finally {
                    pelletMaterializing.remove(materializeCacheKey(tenantId, ontologyId));
                }
            });
        } catch (Exception e) {
            // 提交被拒（如服务关闭中）：释放 in-flight，避免永久卡住后续物化
            pelletMaterializing.remove(materializeCacheKey(tenantId, ontologyId));
            log.warn("[Pellet] 提交后台物化任务失败 ({}): {}", ontologyId, e.getMessage());
        }
    }

    /**
     * 后台异步清除旧推理结果并重建物化，供 TTL 加载/重载路径使用。
     * <p>先标记 in-flight 再清终态标记（避免清标记与提交之间的窗口被并发查询重复触发物化），
     * 之后提交到 {@link #pelletMaterializeExecutor} 后台执行 {@link #materializePelletInferences}。
     * 清标记/清溯源在调用线程（load 线程，写事务已 end、事务外）同步完成，满足事务外调用约束。</p>
     */
    private void clearAndRematerializeAsync(String tenantId, String ontologyId) {
        String cacheKey = materializeCacheKey(tenantId, ontologyId);
        if (pelletMaterializing.putIfAbsent(cacheKey, Boolean.TRUE) != null) {
            return;
        }
        // 标记在途重物化：覆盖「删除标记 → 后台 materializePelletInferences」整个窗口，阻止并发
        // restorePelletMaterializedFromTdb2 把旧标记读回内存缓存，避免 3591 双重检查误跳过。
        rematerializingInFlight.add(cacheKey);
        try {
            pelletMaterialized.remove(cacheKey);
            pelletMaterializeFailed.remove(cacheKey); // 清除失败标记，允许重新尝试
            pelletMaterializeSkipped.remove(cacheKey); // 清除跳过标记，重新评估规模守卫
            removePelletMaterializedFromTdb2(tenantId, ontologyId);
            if (provenanceService != null) {
                try { provenanceService.clearAllProvenance(tenantId, ontologyId); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            // 清标记失败（如 TDB2 元数据写异常）：释放 in-flight，避免永久卡住后续物化
            pelletMaterializing.remove(cacheKey);
            rematerializingInFlight.remove(cacheKey);
            log.warn("[Pellet] 清除旧推理标记失败，跳过后台物化 ({}): {}", ontologyId, e.getMessage());
            return;
        }
        try {
            pelletMaterializeExecutor.submit(() -> {
                try {
                    materializePelletInferences(tenantId, ontologyId, null);
                } catch (Exception e) {
                    log.warn("[Pellet] 后台重建物化失败 ({}): {}", ontologyId, e.getMessage());
                } finally {
                    pelletMaterializing.remove(cacheKey);
                    rematerializingInFlight.remove(cacheKey);
                }
            });
        } catch (Exception e) {
            pelletMaterializing.remove(cacheKey);
            rematerializingInFlight.remove(cacheKey);
            log.warn("[Pellet] 提交后台重建物化任务失败 ({}): {}", ontologyId, e.getMessage());
        }
    }

    /**
     * 在独立线程中执行 TDB2 READ 事务体，带超时（通用版）。
     * <p>
     * TDB2 事务是线程绑定的，且 begin(READ) 在有活跃写事务时无限阻塞（无超时）。
     * 因此把「begin + body + end」整体放到 tdb2ReadExecutor 的独立线程里执行，
     * 主线程用 Future.get(timeout) 等待；超时即抛异常，避免查询/推理永久卡死。
     * <p>
     * 超时后工作线程可能仍阻塞在 begin(READ) 上，等写锁释放后会在 finally 里 end() 自愈；
     * 它是 daemon 线程，不会阻止 JVM 退出，也不会泄漏事务。
     */
    private <T> T readWithTimeout(String tenantId, String ontologyId, Function<Dataset, T> body, long timeoutSeconds) {
        CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            tdb2Dataset.begin(ReadWrite.READ);
            try {
                return body.apply(tdb2Dataset);
            } finally {
                tdb2Dataset.end();
            }
        }, tdb2ReadExecutor);
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            Integer activeWriters = logActiveTransactionCounts(tenantId, ontologyId);
            // 活跃写者=0 时是查询/读取本身耗时过长，而非写锁竞争——区分开，避免排障被误导到锁上
            String reason = (activeWriters != null && activeWriters > 0)
                    ? "疑似其他写事务占用TDB2锁未释放"
                    : "无活跃写者（查询/读取本身耗时过长）";
            throw new IllegalStateException(
                    "[TDB2] 读事务超时（" + timeoutSeconds + "s），" + reason + "，请稍后重试: tenantId="
                            + tenantId + ", ontologyId=" + ontologyId, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("[TDB2] 读事务被中断: tenantId=" + tenantId + ", ontologyId=" + ontologyId, e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // 底层连接已被关闭（压缩/恢复/删租户的静默窗口强关了 TransactionCoordinator）时，
            // 给用户一个可行动的提示，而非把 Jena 的「TransactionCoordinator has been shutdown」原样抛上去。
            if (isTdb2Shutdown(cause)) {
                throw new IllegalStateException(
                        "[TDB2] 存储连接已关闭（可能正在压缩/恢复/维护中），请稍后重试: tenantId="
                                + tenantId + ", ontologyId=" + ontologyId, cause);
            }
            // 事务体内抛出的 RuntimeException（如 BusinessException）原样上抛，保持业务异常语义；
            // 其余包装为 IllegalStateException，由调用方 catch(Exception) 转成失败结果。
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("[TDB2] 读事务执行失败: "
                    + (cause != null ? cause.getMessage() : e.getMessage()), cause);
        }
    }

    /** 沿异常链探测是否因 TDB2 连接被关闭（TransactionCoordinator shutdown / connection closed）所致。 */
    private static boolean isTdb2Shutdown(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            String msg = c.getMessage();
            if (msg != null && (msg.contains("has been shutdown") || msg.contains("has been closed"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 在独立线程中读取 TDB2 命名图并序列化为 TURTLE，带超时。
     * 委托 {@link #readWithTimeout}，避免推理进度永久卡在 5%「读取TDB2模型」。
     *
     * @return TURTLE 字符串；{@code null} 表示命名图为空（应跳过推理）
     */
    private String readBaseModelTurtleWithTimeout(String tenantId, String ontologyId, long timeoutSeconds) {
        return readWithTimeout(tenantId, ontologyId, ds -> {
            Model baseModel = ds.getNamedModel(ontologyId);
            if (baseModel.isEmpty()) {
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            baseModel.write(baos, "TURTLE");
            return baos.toString(StandardCharsets.UTF_8);
        }, timeoutSeconds);
    }

    /**
     * 把 TDB2 命名图流式反导为 TURTLE 文件（先写临时文件再原子 rename），供 Step5「重新加载」回填：
     * 旧版本加载成功后即删除 merged.ttl，导致存量已加载作业的「重新加载」只剩 header 可读；
     * 数据仍在 TDB2 命名图内，故从 TDB2 反导回合成 TTL 落盘，使存量作业也能复用「重新加载」。
     * <p>注意：命名图中可能混有推理物化三元组（Pellet/SWRL），反导会把它们一并当作基础三元组，
     * 仅作兜底回填、非精确还原原始合成 TTL。</p>
     *
     * @return 反导的三元组数；命名图为空返回 0（不落盘）
     */
    public long dumpNamedGraphToTurtleFile(String tenantId, String graphUri, java.nio.file.Path targetFile, long timeoutSeconds) {
        java.nio.file.Path tmp = targetFile.resolveSibling(targetFile.getFileName() + ".tmp");
        Long n = readWithTimeout(tenantId, graphUri, ds -> {
            Model m = ds.getNamedModel(graphUri);
            if (m == null || m.isEmpty()) {
                return 0L;
            }
            try {
                java.nio.file.Files.createDirectories(targetFile.getParent());
                try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(tmp)) {
                    m.write(out, "TURTLE");
                }
                try {
                    java.nio.file.Files.move(tmp, targetFile,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    java.nio.file.Files.move(tmp, targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (java.io.IOException e) {
                try { java.nio.file.Files.deleteIfExists(tmp); } catch (java.io.IOException ignored) {}
                throw new RuntimeException("导出 TDB2 命名图为 TURTLE 失败: " + e.getMessage(), e);
            }
            return m.size();
        }, timeoutSeconds);
        return n == null ? 0L : n;
    }

    /** 读取 TDB2 命名图为内存 Model（事务内拷贝、独立线程 + 超时），供 Jena 规则式推理使用。 */
    private Model readBaseModelWithTimeout(String tenantId, String ontologyId, long timeoutSeconds) {
        return readWithTimeout(tenantId, ontologyId, ds -> {
            Model m = ds.getNamedModel(ontologyId);
            if (m == null || m.isEmpty()) {
                return null;
            }
            Model copy = ModelFactory.createDefaultModel();
            copy.add(m);
            return copy;
        }, timeoutSeconds);
    }

    /**
     * 判断 RDFS/OWL-Micro 推理产出的三元组是否为「非 ABox 噪音」，使 Jena 物化行为与 Pellet 一致。
     * <p>Pellet 路径只物化 ABox（个体 rdf:type + 对象/数据属性值），不物化 TBox 公理（subClassOf/subPropertyOf/
     * equivalentClass/domain/range 等），也不物化公理化样板（万物皆 rdfs:Resource/owl:Thing、自反 subClassOf）。故过滤：
     * ① RDF/RDFS/OWL 命名空间谓词（除 rdf:type 外，即 TBox 公理）；② subject/object 落在系统命名空间；
     * ③ 自反 subClassOf/subPropertyOf。保留的只有「个体类型断言 + 业务属性值」，与 Pellet 一致。</p>
     */
    private boolean isAxiomaticNoise(Statement stmt) {
        String p = stmt.getPredicate().getURI();
        String sUri = stmt.getSubject().isURIResource() ? stmt.getSubject().getURI() : null;
        String oUri = stmt.getObject().isURIResource() ? stmt.getObject().asResource().getURI() : null;

        // ⓪ Jena 推理器内置元数据（urn:x-hp-jena:rubrik/ 的 XSD datatype 层次）——非本体数据，
        // 写入实例图后会在「个体关系图」里显示成 xsdBase/xsdRange 节点。
        if (p.startsWith(JENA_INTERNAL_NS)) {
            return true;
        }
        // ① TBox 公理：RDF/RDFS/OWL 命名空间的谓词（除 rdf:type 外）——subClassOf/subPropertyOf/domain/range 等
        if (!(RDF_NS + "type").equals(p)
                && (p.startsWith(RDFS_NS) || p.startsWith(OWL_NS) || p.startsWith(RDF_NS))) {
            return true;
        }
        // ③ 自反 subClassOf/subPropertyOf（已被①覆盖，显式防御）
        if (sUri != null && sUri.equals(oUri)
                && ((RDFS_NS + "subClassOf").equals(p) || (RDFS_NS + "subPropertyOf").equals(p))) {
            return true;
        }
        // ② subject/object 落在系统命名空间（公理化样板 / 万物皆 Resource/Thing/Class）
        return isSystemVocabUri(sUri) || isSystemVocabUri(oUri);
    }

    private boolean isSystemVocabUri(String uri) {
        if (uri == null) return false;
        return uri.startsWith(RDF_NS) || uri.startsWith(RDFS_NS) || uri.startsWith(OWL_NS)
                || uri.startsWith(JENA_INTERNAL_NS);
    }

    /**
     * 清除历史版本误写入实例图的 Jena 推理器内部三元组（xsdBase/xsdRange）。
     * 按固定谓词定点删除走索引，不随图规模全扫；与 {@link #isAxiomaticNoise} 的过滤互补：
     * 过滤阻止新数据写入，本方法负责清理存量。
     */
    private void purgeJenaInternalTriples(Model namedModel) {
        for (String p : JENA_INTERNAL_DATA_PREDICATES) {
            try {
                namedModel.removeAll(null, ResourceFactory.createProperty(p), null);
            } catch (Exception e) {
                log.warn("[Jena-OWL] 清理内部三元组失败 {}: {}", p, e.getMessage());
            }
        }
    }

    /**
     * 用 Jena 规则式 OWL-Micro 推理器替代 Pellet 做 OWL-DL 物化（reasoning.owl-dl-engine=jena）。
     * <p>覆盖 RDFS（subClassOf/subPropertyOf/domain/range）+ OWL 属性特征（transitive/symmetric/functional/
     * inverseFunctional/inverseOf），规则式前向闭包、polynomial 无 tableau 卡死。不覆盖完整 DL
     * （cardinality/复杂类表达式可满足性）——数据本体 + SWRL 场景不需要。</p>
     */
    private boolean materializeWithJenaReasoner(String tenantId, String ontologyId, BiConsumer<String, String> logSink) {
        long start = System.currentTimeMillis();
        log.info("[Jena-OWL] 使用 Jena 规则式推理替代 Pellet: ontologyId={}", ontologyId);
        if (logSink != null) logSink.accept("info", "[Pellet] 使用 Jena 规则式 OWL 推理（替代 Pellet OWL-DL）");
        updateReasoningProgress(ontologyId, 25, "Jena OWL 推理中");

        // 1. 读取基模型（独立线程 + 超时）
        Model baseModel = readBaseModelWithTimeout(tenantId, ontologyId, tdb2ReadTimeoutSec);
        if (baseModel == null || baseModel.isEmpty()) {
            log.warn("[Jena-OWL] 跳过推理物化（本体为空）: ontologyId={}", ontologyId);
            if (logSink != null) logSink.accept("warn", "[Pellet] 跳过：本体为空（图内无三元组）");
            clearReasoningProgress(ontologyId);
            pelletMaterializeSkipped.put(materializeCacheKey(tenantId, ontologyId), "本体为空");
            return false;
        }

        Model inferredModel;
        try {
            // 2. Jena 规则式 OWL-Micro 推理（无 tableau，不会指数爆炸）
            Reasoner reasoner = ReasonerRegistry.getOWLMicroReasoner();
            InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
            // 只取推断出的三元组（排除原始显式声明），并过滤平凡/公理化噪音（自反 subClassOf/subPropertyOf、
            // 万物皆 rdfs:Resource/owl:Thing 等），与 Pellet 路径的过滤保持一致，避免污染实例浏览/类统计。
            Model deductions = infModel.getDeductionsModel();
            inferredModel = ModelFactory.createDefaultModel();
            StmtIterator it = deductions.listStatements();
            while (it.hasNext()) {
                Statement stmt = it.nextStatement();
                if (!isAxiomaticNoise(stmt)) {
                    inferredModel.add(stmt);
                }
            }
            it.close();
        } catch (Exception e) {
            log.error("[Jena-OWL] 推理失败: ontologyId={}, error={}", ontologyId, e.getMessage(), e);
            clearReasoningProgress(ontologyId);
            pelletMaterializeFailed.put(materializeCacheKey(tenantId, ontologyId), e.getMessage());
            throw new RuntimeException("[Jena-OWL] 推理失败: ontologyId=" + ontologyId, e);
        }

        int inferredCount = (int) inferredModel.size();

        // 3. 写推断三元组到 TDB2
        if (logSink != null) logSink.accept("info", String.format("[Pellet] 写入 TDB2: %d 条推断", inferredCount));
        updateReasoningProgress(ontologyId, 80, "写入TDB2");
        sanitizeLiteralsForLoad(inferredModel);
        tenantManager.inWrite(tenantId, ds -> {
            Model namedModel = ds.getNamedModel(ontologyId);
            purgeJenaInternalTriples(namedModel);
            namedModel.add(inferredModel);
            return null;
        }, deleteWriteTimeout());

        // 4. 推断溯源
        if (provenanceService != null && !inferredModel.isEmpty()) {
            try { provenanceService.recordPelletInferred(tenantId, ontologyId, inferredModel); } catch (Exception ignored) {}
        }

        // 5. SWRL 规则物化
        updateReasoningProgress(ontologyId, 90, "执行Jena SWRL规则");
        if (logSink != null) logSink.accept("info", "[SWRL] 开始 SWRL 规则物化...");
        long jenaInferred = materializeSwrlRules(tenantId, ontologyId, logSink);
        long totalInferred = inferredCount + jenaInferred;

        pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
        pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId));
        pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
        markPelletMaterializedInTdb2(tenantId, ontologyId);
        long elapsed = System.currentTimeMillis() - start;
        log.info("[Jena-OWL] 推理物化完成: ontologyId={}, 推断三元组数={} (OWL={}, SWRL={}), 耗时={}ms",
                ontologyId, totalInferred, inferredCount, jenaInferred, elapsed);
        if (logSink != null) logSink.accept("success",
                String.format("[Pellet] 推理物化完成: 共 %d 条推断 (OWL=%d, SWRL=%d), 耗时 %dms",
                        totalInferred, inferredCount, jenaInferred, elapsed));
        updateReasoningProgress(ontologyId, 100, "已完成");
        return true;
    }

    /**
     * 在独立 daemon 线程里执行 Pellet 的 precomputeInferences，主线程带超时等待。
     * <p>Openllet/Pellet 的 tableau 分类对复杂 TBox（大量 cardinality/propertyChain/disjoint 公理）
     * 会指数爆炸且不响应 interrupt()；无超时会让物化永久卡死。超时返回 true（调用方跳过 OWL-DL、降级为仅 SWRL），
     * 孤儿工作线程继续烧 CPU，但由缓存池 + daemon 自愈，不拖垮后续本体推理。</p>
     *
     * @return true=超时（应跳过 OWL-DL），false=在期限内完成
     * @throws InconsistentOntologyException 本体不一致（由调用方走原有诊断与失败分支）
     */
    private boolean precomputeWithTimeout(OWLReasoner reasoner, long timeoutSeconds) throws InconsistentOntologyException {
        CompletableFuture<Void> future = CompletableFuture.supplyAsync(() -> {
            try {
                reasoner.precomputeInferences(
                        InferenceType.CLASS_HIERARCHY,
                        InferenceType.OBJECT_PROPERTY_HIERARCHY,
                        InferenceType.DATA_PROPERTY_HIERARCHY);
            } catch (InconsistentOntologyException e) {
                throw new CompletionException(e);
            }
            return null;
        }, pelletReasonExecutor);
        try {
            future.get(timeoutSeconds, TimeUnit.SECONDS);
            return false; // 在期限内完成
        } catch (TimeoutException e) {
            return true; // 超时
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("[Pellet] Pellet 推理被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // CompletableFuture 对 lambda 抛出的 CompletionException 可能已解包也可能未解包，两种都兼容
            if (cause instanceof CompletionException) {
                cause = cause.getCause();
            }
            if (cause instanceof InconsistentOntologyException) {
                throw (InconsistentOntologyException) cause;
            }
            throw new RuntimeException("[Pellet] Pellet 推理失败: " + cause, cause);
        }
    }

    /** 读取超时时采集当前活跃事务数，便于定位是谁占着 TDB2 写锁（只读诊断，安全）。
     *  返回活跃写者数（无法采集时返回 {@code null}），供调用方区分「写锁占用」与「查询本身超时」。 */
    private Integer logActiveTransactionCounts(String tenantId, String ontologyId) {
        try {
            org.apache.jena.dboe.transaction.txn.TransactionCoordinator coord =
                    org.apache.jena.tdb2.sys.TDBInternal.getTransactionCoordinator(tenantManager.getDataset(tenantId).asDatasetGraph());
            if (coord != null) {
                long activeWriters = coord.countActiveWriter();
                long activeReaders = coord.countActiveReaders();
                log.warn("[TDB2] 读事务超时诊断: 活跃写者={}, 活跃读者={}, ontologyId={}",
                        activeWriters, activeReaders, ontologyId);
                return (int) activeWriters;
            }
        } catch (Throwable t) {
            log.warn("[TDB2] 无法采集TDB2事务诊断信息: {}", t.getMessage());
        }
        return null;
    }

    // ==================== Jena GenericRuleReasoner SWRL 规则物化 ====================

    private static final String SWRL_NS = "http://www.w3.org/2003/11/swrl#";
    private static final String SWRLB_NS = "http://www.w3.org/2003/11/swrlb#";
    private static final String OWL_NS = "http://www.w3.org/2002/07/owl#";
    private static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";
    /** swrl:Imp 上的规则 ID 注解谓词（BusinessRule.id），用于「勾选规则执行」时精确匹配，避免同名规则误替换。 */
    public static final String SWRL_RULE_ID_PROP = "http://ontomind.org/ontology#ruleId";

    /** OWL TBox 公理谓词：本体一旦含这些谓词，Pellet 才会产生超出显式声明的推断。
     *  用于判断"无 TBox → 可跳过 OWL-DL 推理、直接做 SWRL"的安全条件。 */
    private static final java.util.List<String> OWL_TBOX_AXIOM_PREDICATES = java.util.List.of(
            RDFS_NS + "subClassOf", RDFS_NS + "subPropertyOf", RDFS_NS + "domain", RDFS_NS + "range",
            OWL_NS + "equivalentClass", OWL_NS + "equivalentProperty", OWL_NS + "disjointWith",
            OWL_NS + "complementOf", OWL_NS + "unionOf", OWL_NS + "intersectionOf", OWL_NS + "oneOf",
            OWL_NS + "inverseOf", OWL_NS + "allValuesFrom", OWL_NS + "someValuesFrom", OWL_NS + "hasValue",
            OWL_NS + "cardinality", OWL_NS + "minCardinality", OWL_NS + "maxCardinality",
            OWL_NS + "qualifiedCardinality", OWL_NS + "minQualifiedCardinality", OWL_NS + "maxQualifiedCardinality",
            OWL_NS + "hasKey", OWL_NS + "sameAs", OWL_NS + "differentFrom", OWL_NS + "propertyChainAxiom",
            OWL_NS + "onProperty", OWL_NS + "onClass", OWL_NS + "onDataRange",
            OWL_NS + "hasSelf", OWL_NS + "disjointUnionOf");
            // 注意：已摘除 owl:imports / owl:members / owl:distinctMembers / owl:sourceIndividual /
            // owl:assertionProperty 这 5 个「保守兜底」谓词——它们不是真正的 DL 公理，却会让大量纯 RDFS 本体
            // 被误判为「有 TBox」而走 Pellet 完整 DL 推理（tableau 可能卡死）。真正的 RDFS/OWL 公理仍在上面列表中。

    /** OWL 属性特征（以 rdf:type 形式声明）：同样会触发 Pellet 的属性闭包推断。 */
    private static final java.util.List<String> OWL_PROPERTY_CHARACTERISTICS = java.util.List.of(
            OWL_NS + "TransitiveProperty", OWL_NS + "SymmetricProperty", OWL_NS + "FunctionalProperty",
            OWL_NS + "InverseFunctionalProperty", OWL_NS + "ReflexiveProperty", OWL_NS + "IrreflexiveProperty",
            OWL_NS + "AsymmetricProperty");

    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

    /**
     * Jena OWL-Micro 推理器内置的 XSD datatype 层次元数据命名空间（{@code urn:x-hp-jena:rubrik/...}）。
     * 这些三元组是 reasoner 的内部产物（xsdBase/xsdRange），不是本体数据：写入实例图后会在
     * 数据浏览「个体关系图」中显示为 xsdBase/xsdRange 边和 decimal/string 等 datatype 节点。
     */
    private static final String JENA_INTERNAL_NS = "urn:x-hp-jena:";
    /** 历史版本曾误写入实例图的内部谓词，物化时按谓词索引定点清除（不扫全图）。 */
    private static final java.util.List<String> JENA_INTERNAL_DATA_PREDICATES = java.util.List.of(
            JENA_INTERNAL_NS + "rubrik/xsdBase", JENA_INTERNAL_NS + "rubrik/xsdRange");

    /**
     * 「TBox 声明 + SWRL 规则结构」谓词集：用于从超大实例库中抽取规则相关子图（增量推理）。
     * 这些谓词只出现在 schema/规则层（类层次、domain/range、属性特征、swrl:Imp 的 body/head 原子、rdf 链表），
     * 规模与 ABox 实例数据无关，可安全整取。ABox 实例数据（目标类实例 + 规则相关属性值）另行按需投影。
     */
    /** 注解类 schema 谓词：label/comment/seeAlso。实例上的 rdfs:label 可能有千万条，
     *  抽取 schema 时只补「schema 主体 + 被 schema 引用的对象」，不把实例 label 全收进来。 */
    private static final java.util.Set<String> LABEL_LIKE_PREDICATES = java.util.Set.of(
            RDFS_NS + "label", RDFS_NS + "comment", RDFS_NS + "seeAlso");

    private static final java.util.Set<String> SCHEMA_RULE_PREDICATES = java.util.Set.of(
            RDFS_NS + "subClassOf", RDFS_NS + "subPropertyOf", RDFS_NS + "domain", RDFS_NS + "range",
            RDFS_NS + "label", RDFS_NS + "comment", RDFS_NS + "seeAlso",
            OWL_NS + "equivalentClass", OWL_NS + "equivalentProperty", OWL_NS + "disjointWith",
            OWL_NS + "complementOf", OWL_NS + "unionOf", OWL_NS + "intersectionOf", OWL_NS + "oneOf",
            OWL_NS + "inverseOf", OWL_NS + "allValuesFrom", OWL_NS + "someValuesFrom", OWL_NS + "hasValue",
            OWL_NS + "cardinality", OWL_NS + "minCardinality", OWL_NS + "maxCardinality",
            OWL_NS + "qualifiedCardinality", OWL_NS + "minQualifiedCardinality", OWL_NS + "maxQualifiedCardinality",
            OWL_NS + "hasKey", OWL_NS + "propertyChainAxiom", OWL_NS + "onProperty", OWL_NS + "onClass",
            OWL_NS + "onDataRange", OWL_NS + "hasSelf", OWL_NS + "disjointUnionOf", OWL_NS + "imports",
            OWL_NS + "sameAs", OWL_NS + "differentFrom",
            SWRL_NS + "body", SWRL_NS + "head", SWRL_NS + "classPredicate", SWRL_NS + "propertyPredicate",
            SWRL_NS + "argument1", SWRL_NS + "argument2", SWRL_NS + "builtin", SWRL_NS + "arguments",
            RDF_NS + "first", RDF_NS + "rest",
            // 多值数据属性标记（本体模型 isMultiValued 落库到 TTL 的注解），推理写回据此保留全部推断值
            OntologyNamespaces.MULTI_VALUED_PROP);

    /**
     * 「schema 类型」宾语集：语句 {@code ?s rdf:type ?o} 且 ?o 属于本集合时判定为 schema 声明
     * （类/属性/本体/限制/属性特征/规则原子/变量），而非 ABox 实例类型断言（?s rdf:type 业务类）。
     */
    private static final java.util.Set<String> SCHEMA_TYPE_OBJECTS = java.util.Set.of(
            OWL_NS + "Class", OWL_NS + "ObjectProperty", OWL_NS + "DatatypeProperty",
            OWL_NS + "AnnotationProperty", OWL_NS + "Ontology", OWL_NS + "Restriction",
            OWL_NS + "FunctionalProperty", OWL_NS + "InverseFunctionalProperty",
            OWL_NS + "TransitiveProperty", OWL_NS + "SymmetricProperty", OWL_NS + "AsymmetricProperty",
            OWL_NS + "ReflexiveProperty", OWL_NS + "IrreflexiveProperty",
            RDFS_NS + "Class", RDFS_NS + "Datatype", RDF_NS + "Property",
            SWRL_NS + "Imp", SWRL_NS + "ClassAtom", SWRL_NS + "DatavaluedPropertyAtom",
            SWRL_NS + "IndividualPropertyAtom", SWRL_NS + "ObjectPropertyAtom",
            SWRL_NS + "BuiltinAtom", SWRL_NS + "Variable");

    /** 兜底路径不物化、但可能造成漏推的 OWL 构造谓词（需否定/计数的布尔类/基数等）。
     *  注意：someValuesFrom/hasValue/intersectionOf/unionOf/allValuesFrom/hasSelf/oneOf 已物化，不在此列；
     *  剩余基数约束（需计数/矛盾）、complementOf（需否定）仍不物化，属完整 DL。 */
    private static final java.util.Set<String> UNMATERIALIZED_INFERENCE_PREDICATES = java.util.Set.of(
            OWL_NS + "cardinality", OWL_NS + "minCardinality", OWL_NS + "maxCardinality",
            OWL_NS + "qualifiedCardinality", OWL_NS + "minQualifiedCardinality", OWL_NS + "maxQualifiedCardinality",
            OWL_NS + "complementOf");

    /** 兜底路径不物化的属性特征类型（当前已全部物化：Symmetric/Transitive/Functional/InverseFunctional/Reflexive），
     *  保留空集合占位，便于后续新增需否定的属性特征时复用告警逻辑。 */
    private static final java.util.Set<String> UNMATERIALIZED_INFERENCE_TYPES = java.util.Set.of();

    /**
     * 判断本体是否含 OWL TBox 公理（类/属性层次、domain/range、限制、属性特征等）。
     * 无 TBox 时 Pellet 不会产生超出显式声明的推断（Pellet 推断恒为 0），
     * 可安全跳过 OWL-DL 推理直接做 SWRL 物化，省去整库 OWL API 转换 + reasoner 的内存/耗时开销。
     */
    private boolean hasOwlTboxAxioms(String tenantId, String ontologyId) {
        Dataset ds = tenantManager.getDataset(tenantId);
        ds.begin(ReadWrite.READ);
        try {
            Model m = ds.getNamedModel(ontologyId);
            if (m == null || m.isEmpty()) return false;
            for (String predUri : OWL_TBOX_AXIOM_PREDICATES) {
                if (m.contains(null, ResourceFactory.createProperty(predUri), (RDFNode) null)) return true;
            }
            for (String charType : OWL_PROPERTY_CHARACTERISTICS) {
                if (m.contains(null, RDF.type, ResourceFactory.createResource(charType))) return true;
            }
            return false;
        } finally {
            ds.end();
        }
    }

    /**
     * 使用 Jena GenericRuleReasoner 执行 SWRL 规则物化。
     * 必须在 Pellet OWL-DL 推理之后调用 —— SWRL 规则可能依赖 Pellet 推断的类层次关系。
     *
     * @param ontologyId 本体 ID
     * @return 推断的新三元组数量
     */
    private long materializeSwrlRules(String tenantId, String ontologyId) {
        return materializeSwrlRules(tenantId, ontologyId, null);
    }

    /**
     * 返回单条三元组序列化为 gRPC {@code Triple} 的精确线上字节数（含 protobuf tag/长度前缀），
     * 直接复用 {@link IncrementalUpdateService#serializedSizeOf}，无估算误差。
     * 用于按字节预算切块，避免长字面量下按三元组数切块仍撞服务端 frame 上限。
     */
    private static long grpcTripleWireBytes(Statement s) {
        return IncrementalUpdateService.serializedSizeOf(s);
    }

    /** 返回 gRPC {@code Triple} 列表的精确序列化字节数（供 full-path 单发/分批判定）。 */
    private static long grpcTriplesWireBytes(java.util.List<com.ontomind.oxirs.grpc.Triple> triples) {
        long bytes = 0;
        for (com.ontomind.oxirs.grpc.Triple t : triples) bytes += t.getSerializedSize();
        return bytes;
    }

    private static long grpcTripleWireBytes(com.ontomind.oxirs.grpc.Triple t) {
        return t.getSerializedSize();
    }

    /** OxiRS 单请求 frame 硬上限（字节）：优先服务端上报，未上报回退 1GB 契约默认。 */
    private long effectiveFrameLimit() {
        long serverLimit = oxirsClient != null ? oxirsClient.serverMaxMessageBytes() : 0;
        return serverLimit > 0 ? serverLimit : 1024L * 1024 * 1024;
    }

    /**
     * 有效块字节预算：frame 上限减去 schema/TBox 推断/默认值注入/请求固定字段的余量（至少 8MB 或 1/8），
     * 再与本地 {@code oxirs.batch.max-block-bytes} 取更小值。始终以服务端 frame（默认 1GB）为硬上限兜底。
     */
    private long effectiveBlockByteBudget() {
        long frameLimit = effectiveFrameLimit();
        long reserved = Math.max(8L * 1024 * 1024, frameLimit / 8);
        return Math.min(resolveMaxBlockBytes(), frameLimit - reserved);
    }

    /** 有效单批三元组上限：min(本地配置, 服务端 max_base_triples)，未上报则回退本地配置。 */
    private int effectiveMaxTriplesPerBatch() {
        long serverLimit = oxirsClient != null ? oxirsClient.serverMaxBaseTriples() : 0;
        int local = resolveMaxTriplesPerBatch();
        if (serverLimit <= 0) return local;
        return (int) Math.min(local, serverLimit);
    }

    /**
     * 把 gRPC {@code Triple} 列表按「连通分量 + 三元组数/字节数双上限」切成批。
     * 连通分量按 body 对象属性把 join 两端 subject 归入同批（避免自连接/跨类 join 被拆散漏推）；
     * 孤立 subject 作为全局上下文并入每批；全局上下文过大时退化为常规分组；胖 subject 中途拆块。
     * 供 {@link #runBatchedOxiRSRound1} 与 dry-run 单遍推理共用，避免两处重复切块逻辑。
     *
     * @param allTriples  待切块的三元组（含 base facts；已按 subject 完整保留其所有三元组）
     * @param bodyObjProps body 对象属性 URI 集合（用于连通分量归并；空/null 则退化为纯 subject 切块）
     * @param logSink      可选日志回传
     * @return 切分后的批次列表（每批三元组数 ≤ 上限、字节数 ≤ 预算）
     */
    private java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> buildSubjectBatches(
            java.util.List<com.ontomind.oxirs.grpc.Triple> allTriples,
            java.util.Set<String> bodyObjProps,
            BiConsumer<String, String> logSink) {
        return buildSubjectBatches(allTriples, bodyObjProps, (DataJoinSpec) null, logSink);
    }

    private java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> buildSubjectBatches(
            java.util.List<com.ontomind.oxirs.grpc.Triple> allTriples,
            java.util.Set<String> bodyObjProps,
            java.util.Set<String> joinDataProps,
            BiConsumer<String, String> logSink) {
        return buildSubjectBatches(allTriples, bodyObjProps, wildcardJoinSpec(joinDataProps), logSink);
    }

    private java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> buildSubjectBatches(
            java.util.List<com.ontomind.oxirs.grpc.Triple> allTriples,
            java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec,
            BiConsumer<String, String> logSink) {
        return buildSubjectBatches(allTriples, bodyObjProps, joinSpec, logSink, null, null);
    }

    private java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> buildSubjectBatches(
            java.util.List<com.ontomind.oxirs.grpc.Triple> allTriples,
            java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec,
            BiConsumer<String, String> logSink,
            java.util.List<java.util.Set<String>> aggregateSkipOut) {
        return buildSubjectBatches(allTriples, bodyObjProps, joinSpec, logSink, null, aggregateSkipOut);
    }

    /**
     * @param aggregateSkipOut 可选：与返回的批次一一对应，每批「因日期重叠而重复携带的主体」集合；
     *                         调用方累加聚合结果时应跳过这些主体的聚合，避免跨批求和重复。
     * @param datePolicy       日期分区策略（重叠天数/聚合目标类）；null 用默认配置。
     */
    private java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> buildSubjectBatches(
            java.util.List<com.ontomind.oxirs.grpc.Triple> allTriples,
            java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec,
            BiConsumer<String, String> logSink,
            DatePartitionPolicy datePolicy,
            java.util.List<java.util.Set<String>> aggregateSkipOut) {
        // Step 1: 连通分量（body 对象属性连接的两端 subject 归同一分量）
        java.util.Map<String, String> ufParent = new java.util.HashMap<>();
        java.util.Map<String, Integer> ufRank = new java.util.HashMap<>();
        for (com.ontomind.oxirs.grpc.Triple t : allTriples) {
            ufParent.putIfAbsent(t.getSubject(), t.getSubject());
        }
        // 主体类型（grpc 三元组里的 rdf:type），用于把数据 join 合并限制在规则声明的类集合内。
        // 无数据 join 规格时跳过建 map。
        boolean objJoin = bodyObjProps != null && !bodyObjProps.isEmpty();
        boolean dataJoin = joinSpec != null && !joinSpec.isEmpty();
        java.util.Map<String, java.util.Set<String>> typeMap = java.util.Collections.emptyMap();
        if (dataJoin) {
            typeMap = new java.util.HashMap<>();
            for (com.ontomind.oxirs.grpc.Triple t : allTriples) {
                if (t.getIsLiteral()) continue;
                if (!RDF.type.getURI().equals(t.getPredicate())) continue;
                typeMap.computeIfAbsent(t.getSubject(), k -> new java.util.HashSet<>()).add(t.getObject());
            }
        }
        // Step 1a 对象属性边 + Step 1b 跨主体数据属性 join 键（如 areaCode(?dl,?area) ∧ areaCode(?snap,?area)）
        // 合并为单遍扫描。纯数据值 join 没有对象属性边，若只按对象属性分块，两端会被拆进不同批，
        // 每批 OxiRS 只看到半条 join → final → 0 bindings（典型：单条规则执行有结果、实例化全量执行 0 命中）。
        if (objJoin || dataJoin) {
            java.util.Map<String, String> firstSubjectByValue = new java.util.HashMap<>();
            boolean joinKeyCapWarned = false;
            for (com.ontomind.oxirs.grpc.Triple t : allTriples) {
                if (t.getIsLiteral()) {
                    if (!dataJoin) continue;
                    java.util.List<java.util.Set<String>> classSets = joinSpec.predClassSets.get(t.getPredicate());
                    if (classSets == null) continue;
                    // 高基数 join 键保护：达到上限后停止继续合并（退化为对象属性/纯 subject 分块），避免堆被撑爆。
                    if (firstSubjectByValue.size() >= MAX_JOIN_VALUE_KEYS) {
                        if (!joinKeyCapWarned) {
                            joinKeyCapWarned = true;
                            log.warn("[Jena-SWRL] 数据 join 键值数达到上限 {}，停止继续按键值合并（高基数键合并收益低）；"
                                    + "如需完整合并请检查规则 join 属性是否选成了逐笔时间戳等高基数字段", MAX_JOIN_VALUE_KEYS);
                        }
                        continue;
                    }
                    java.util.Set<String> types = typeMap.get(t.getSubject());
                    for (int i = 0; i < classSets.size(); i++) {
                        java.util.Set<String> cls = classSets.get(i);
                        // 主体无显式 rdf:type 时按通配处理（可能由 domain/range 推出），
                        // 有类型但与规则类集合不相交才排除，避免漏合并。
                        if (!cls.isEmpty()
                                && types != null && java.util.Collections.disjoint(types, cls)) {
                            continue;
                        }
                        String first = firstSubjectByValue.putIfAbsent(
                                t.getPredicate() + '\u0000' + i + '\u0000' + t.getObject(), t.getSubject());
                        if (first != null && !first.equals(t.getSubject())) {
                            ufUnion(ufParent, ufRank, first, t.getSubject());
                        }
                    }
                } else {
                    if (!objJoin || !bodyObjProps.contains(t.getPredicate())) continue;
                    if (!ufParent.containsKey(t.getObject())) continue;   // object 必须是投影主体
                    ufUnion(ufParent, ufRank, t.getSubject(), t.getObject());
                }
            }
        }

        // Step 2: 分量根 → subject 列表（孤立分量 size==1 作为全局上下文，见 Step 3）
        java.util.Map<String, java.util.List<String>> componentSubjects = new java.util.LinkedHashMap<>();
        for (String subj : ufParent.keySet()) {
            componentSubjects.computeIfAbsent(ufFind(ufParent, subj), k -> new java.util.ArrayList<>()).add(subj);
        }

        // Step 3: 单遍把三元组分到各分量；孤立分量并入 globalTriples
        java.util.Map<String, java.util.List<com.ontomind.oxirs.grpc.Triple>> componentTriples = new java.util.LinkedHashMap<>();
        for (com.ontomind.oxirs.grpc.Triple t : allTriples) {
            String root = ufFind(ufParent, t.getSubject());
            componentTriples.computeIfAbsent(root, k -> new java.util.ArrayList<>()).add(t);
        }
        java.util.List<com.ontomind.oxirs.grpc.Triple> globalTriples = new java.util.ArrayList<>();
        java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> regularTripleGroups = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, java.util.List<String>> e : componentSubjects.entrySet()) {
            java.util.List<com.ontomind.oxirs.grpc.Triple> triples = componentTriples.get(e.getKey());
            if (triples == null) continue;
            if (e.getValue().size() == 1) globalTriples.addAll(triples);
            else regularTripleGroups.add(triples);
        }
        if (regularTripleGroups.isEmpty()) {
            regularTripleGroups.add(new java.util.ArrayList<>(allTriples));
            globalTriples.clear();
        }

        // Step 4: 填充批次（三元组数 + 精确序列化字节数双上限；global 并入每批，胖 subject 中途拆块）
        int maxTriples = effectiveMaxTriplesPerBatch();
        long maxBytes = effectiveBlockByteBudget();
        java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> batches = new java.util.ArrayList<>();
        long globalBytes = 0;
        for (com.ontomind.oxirs.grpc.Triple t : globalTriples) globalBytes += grpcTripleWireBytes(t);
        // 全局上下文过大（超过复制阈值或本身超一批预算）时，不再并入每批共享，改为常规分组按预算切块；
        // 否则每批都带着超大 globalTriples，批预算失效（与流式分块同根因）。
        long globalCap = globalContextCap(maxBytes);
        if (globalBytes > globalCap && !globalTriples.isEmpty()) {
            String globalMsg = String.format("[SWRL] 全局引用上下文 %dMB 超过复制阈值 %dMB，改为独立分组（不再逐块复制）",
                    globalBytes / (1024 * 1024), globalCap / (1024 * 1024));
            log.warn("[Jena-SWRL] 自动分批：{}", globalMsg);
            if (logSink != null) logSink.accept("warn", globalMsg);
            regularTripleGroups.add(new java.util.ArrayList<>(globalTriples));
            globalTriples.clear();
            globalBytes = 0;
        }
        int splitDataJoinGroups = 0;
        long maxSplitGroupTriples = 0;
        long maxSplitGroupBytes = 0;
        java.util.Set<String> aggExcludedSubjectSet = new java.util.HashSet<>();
        java.util.List<String> datePatterns = dateKeyPatterns();
        java.util.Set<String> explicitDateProps = explicitDateProps();
        int overlapN = datePolicy != null ? datePolicy.overlapDays : dateBlockOverlapDaysOrDefault();
        java.util.Set<String> aggTargetClasses = datePolicy != null
                ? datePolicy.aggregateTargetClasses : java.util.Collections.emptySet();
        boolean excludeAgg = resolveExcludeAggregateSubjects();
        int maxDaysPerSubject = resolveMaxDaysPerSubject();
        long noDateCtxCap = noDateContextCap(maxBytes);
        for (java.util.List<com.ontomind.oxirs.grpc.Triple> group : regularTripleGroups) {
            // 聚合规则目标类主体不跨天/逐块复制（避免聚合头在多批各算一次被求和）。
            java.util.Map<String, java.util.Set<String>> groupTypes = new java.util.HashMap<>();
            if (!aggTargetClasses.isEmpty()) {
                for (com.ontomind.oxirs.grpc.Triple t : group) {
                    if (!t.getIsLiteral() && RDF.type.getURI().equals(t.getPredicate())) {
                        groupTypes.computeIfAbsent(t.getSubject(), k -> new java.util.HashSet<>())
                                .add(t.getObject());
                    }
                }
            }
            java.util.function.Predicate<String> isAggSubject = s -> {
                java.util.Set<String> ts = groupTypes.get(s);
                if (ts == null) return false;
                for (String c : ts) if (aggTargetClasses.contains(c)) return true;
                return false;
            };
            // 整个分量（含所有日期）放进单批也不超预算时不做日期分区：
            // 按日期把分量拆批会丢失跨天/跨主体 join 配对（与流式分块同根因）。
            long groupBytes = 0;
            for (com.ontomind.oxirs.grpc.Triple t : group) groupBytes += grpcTripleWireBytes(t);
            boolean wholeGroupFitsSingleBatch = globalTriples.size() + group.size() <= maxTriples
                    && globalBytes + groupBytes <= maxBytes;
            // 日期索引：分量内主体 → 最早日期；记录多日期主体，排序时把其 triples 复制进每个日期组。
            java.util.Map<String, String> dayBySubj = new java.util.HashMap<>();
            java.util.Map<String, java.util.Set<String>> multiDayBySubj = new java.util.HashMap<>();
            boolean hasDay = false;
            if (!wholeGroupFitsSingleBatch) {
                for (com.ontomind.oxirs.grpc.Triple t : group) {
                    if (!t.getIsLiteral()) continue;
                    String pred = t.getPredicate();
                    if (!isDateLikePredicate(pred, datePatterns)
                            && !matchesExplicitDateProp(pred, explicitDateProps)) {
                        continue;
                    }
                    String day = dayKeyOf(t.getObject());
                    if (day == null) continue;
                    String prev = dayBySubj.get(t.getSubject());
                    if (prev == null) {
                        dayBySubj.put(t.getSubject(), day);
                        hasDay = true;
                    } else if (!prev.equals(day)) {
                        multiDayBySubj.computeIfAbsent(t.getSubject(), k -> new java.util.HashSet<>())
                                .add(prev);
                        multiDayBySubj.get(t.getSubject()).add(day);
                        if (day.compareTo(prev) < 0) dayBySubj.put(t.getSubject(), day);
                    }
                }
            }
            if (wholeGroupFitsSingleBatch && group.size() > maxTriples / 2) {
                log.info("[Jena-SWRL] 自动分批：分量 {} 条 / {}MB 未超单批预算（{} 条 / {}MB），跳过日期分区整批推理",
                        group.size(), groupBytes / (1024 * 1024), maxTriples, maxBytes / (1024 * 1024));
            }
            // 无日期主体：体积不大时作为本地上下文并入每个日批（与流式同口径）。
            java.util.List<com.ontomind.oxirs.grpc.Triple> noDayContext = new java.util.ArrayList<>();
            long noDayContextBytes = 0;
            boolean useNoDayContext = false;
            if (hasDay) {
                java.util.List<com.ontomind.oxirs.grpc.Triple> tmp = new java.util.ArrayList<>();
                long bytes = 0;
                for (com.ontomind.oxirs.grpc.Triple t : group) {
                    if (dayBySubj.get(t.getSubject()) != null) continue;
                    if (excludeAgg && isAggSubject.test(t.getSubject())) {
                        aggExcludedSubjectSet.add(t.getSubject());
                        continue;
                    }
                    tmp.add(t);
                    bytes += grpcTripleWireBytes(t);
                }
                if (!tmp.isEmpty() && bytes <= noDateCtxCap) {
                    noDayContext = tmp;
                    noDayContextBytes = bytes;
                    useNoDayContext = true;
                } else if (!tmp.isEmpty()) {
                    String msg = String.format("[SWRL] 自动分批：分量无日期主体过大（%dMB > %dMB），按独立分组处理",
                            bytes / (1024 * 1024), noDateCtxCap / (1024 * 1024));
                    log.warn("[Jena-SWRL] {}", msg);
                    if (logSink != null) logSink.accept("warn", msg);
                }
            }

            java.util.List<com.ontomind.oxirs.grpc.Triple> ordered = group;
            if (hasDay) {
                java.util.Map<String, java.util.List<com.ontomind.oxirs.grpc.Triple>> bySubj =
                        new java.util.LinkedHashMap<>();
                for (com.ontomind.oxirs.grpc.Triple t : group) {
                    bySubj.computeIfAbsent(t.getSubject(), k -> new java.util.ArrayList<>()).add(t);
                }
                int maxDays = maxDaysPerSubject;
                java.util.List<String[]> pairs = new java.util.ArrayList<>();
                for (String subj : bySubj.keySet()) {
                    String p = dayBySubj.get(subj);
                    if (p == null) {
                        // 作为本地上下文并入每个批时不再单独进批；被排除出上下文的聚合目标类主体除外。
                        boolean aggExcluded = excludeAgg && isAggSubject.test(subj);
                        if (!useNoDayContext || aggExcluded) pairs.add(new String[]{null, subj});
                        continue;
                    }
                    pairs.add(new String[]{p, subj});
                    java.util.Set<String> extras = multiDayBySubj.get(subj);
                    boolean extraIsAgg = extras != null && excludeAgg
                            && isAggSubject.test(subj);
                    if (extraIsAgg) aggExcludedSubjectSet.add(subj);
                    if (extras != null && !extraIsAgg) {
                        int extraCount = 0;
                        for (String d : extras) {
                            if (d.equals(p)) continue;
                            if (++extraCount > maxDays) break;
                            pairs.add(new String[]{d, subj});
                        }
                    }
                }
                java.util.LinkedHashMap<String, String[]> uniq = new java.util.LinkedHashMap<>();
                for (String[] pr : pairs) {
                    uniq.putIfAbsent((pr[0] == null ? "" : pr[0]) + '\u0000' + pr[1], pr);
                }
                pairs = new java.util.ArrayList<>(uniq.values());
                pairs.sort((x, y) -> {
                    int c;
                    if (x[0] == null && y[0] == null) c = 0;
                    else if (x[0] == null) c = 1;          // 无日期排最后
                    else if (y[0] == null) c = -1;
                    else c = x[0].compareTo(y[0]);
                    return c != 0 ? c : x[1].compareTo(y[1]);
                });
                ordered = new java.util.ArrayList<>(group.size());
                for (String[] pr : pairs) ordered.addAll(bySubj.get(pr[1]));
            }

            // 日期分区时把批目标压到预算的一半，保证「前一天重叠 + 新一天」仍可落在单批预算内。
            int dayMaxTriples = hasDay ? Math.max(1, maxTriples / 2) : maxTriples;
            long dayMaxBytes = hasDay ? Math.max(1L, maxBytes / 2) : maxBytes;
            java.util.List<com.ontomind.oxirs.grpc.Triple> baseTriplesList = new java.util.ArrayList<>(globalTriples);
            baseTriplesList.addAll(noDayContext);
            int baseSize = baseTriplesList.size();
            long baseByteSum = globalBytes + noDayContextBytes;
            java.util.List<com.ontomind.oxirs.grpc.Triple> current = new java.util.ArrayList<>(baseTriplesList);
            long currentBytes = baseByteSum;
            int groupBatches = 0;
            String lastSubject = null;
            long subjectBytes = 0;
            String currentDay = null;
            boolean skipNextBoundaryFlush = false;
            java.util.List<com.ontomind.oxirs.grpc.Triple> currentSlice = new java.util.ArrayList<>();
            long currentSliceBytes = 0;
            java.util.Set<String> currentSliceSubjects = new java.util.HashSet<>();
            java.util.ArrayDeque<TripleSlice> recentSlices = new java.util.ArrayDeque<>();
            java.util.Set<String> currentSkip = java.util.Collections.emptySet();
            boolean daySplit = false;
            for (com.ontomind.oxirs.grpc.Triple t : ordered) {
                long tb = grpcTripleWireBytes(t);
                boolean firstOfSubject = (lastSubject == null || !lastSubject.equals(t.getSubject()));
                String subjDay = hasDay ? dayBySubj.get(t.getSubject()) : null;
                boolean dayTransition = firstOfSubject && hasDay
                        && (currentDay == null ? subjDay != null : !currentDay.equals(subjDay));
                if (dayTransition) {
                    if (!currentSlice.isEmpty() && overlapN > 0) {
                        recentSlices.addLast(new TripleSlice(currentSlice, currentSliceBytes, currentSliceSubjects));
                        while (recentSlices.size() > overlapN) recentSlices.removeFirst();
                    }
                    if (current.size() > baseSize
                            && (current.size() >= dayMaxTriples || currentBytes >= dayMaxBytes)) {
                        batches.add(current);
                        groupBatches++;
                        if (aggregateSkipOut != null) aggregateSkipOut.add(currentSkip);
                        current = new java.util.ArrayList<>(baseTriplesList);
                        currentBytes = baseByteSum;
                        java.util.Set<String> overlaps = new java.util.HashSet<>();
                        java.util.List<TripleSlice> slices = new java.util.ArrayList<>(recentSlices);
                        // 全有或全无：部分重叠会让聚合 replace 语义无法判断完整性。
                        int totalSlTriples = 0;
                        long totalSlBytes = 0;
                        for (TripleSlice sl : slices) {
                            totalSlTriples += sl.triples.size();
                            totalSlBytes += sl.bytes;
                        }
                        if (!slices.isEmpty()) {
                            if (baseSize + totalSlTriples <= maxTriples
                                    && baseByteSum + totalSlBytes <= maxBytes) {
                                for (TripleSlice sl : slices) {
                                    current.addAll(sl.triples);
                                    currentBytes += sl.bytes;
                                    overlaps.addAll(sl.subjects);
                                }
                            } else {
                                daySplit = true;
                            }
                        }
                        currentSkip = overlaps.isEmpty() ? java.util.Collections.emptySet() : overlaps;
                        skipNextBoundaryFlush = !overlaps.isEmpty();
                    }
                    currentDay = subjDay;
                    currentSlice = new java.util.ArrayList<>();
                    currentSliceBytes = 0;
                    currentSliceSubjects = new java.util.HashSet<>();
                }
                if (firstOfSubject) {
                    lastSubject = t.getSubject();
                    subjectBytes = 0;
                }
                // 与流式分块同策略：非胖 subject 保持原子（subject 边界 flush），胖 subject 中途拆块
                boolean boundaryFlush = firstOfSubject && !skipNextBoundaryFlush
                        && (current.size() >= dayMaxTriples || currentBytes >= dayMaxBytes);
                if (firstOfSubject) skipNextBoundaryFlush = false;
                boolean fatSubjectFlush = !firstOfSubject && subjectBytes >= dayMaxBytes;
                if (current.size() > baseSize && (boundaryFlush || fatSubjectFlush)) {
                    if (subjDay != null) daySplit = true;
                    batches.add(current);
                    groupBatches++;
                    if (aggregateSkipOut != null) aggregateSkipOut.add(currentSkip);
                    current = new java.util.ArrayList<>(baseTriplesList);
                    currentBytes = baseByteSum;
                    currentSkip = java.util.Collections.emptySet();
                    if (fatSubjectFlush) subjectBytes = 0;
                }
                current.add(t);
                currentBytes += tb;
                subjectBytes += tb;
                if (subjDay != null) {
                    currentSlice.add(t);
                    currentSliceBytes += tb;
                    currentSliceSubjects.add(t.getSubject());
                }
            }
            if (current.size() > baseSize) {
                batches.add(current);
                groupBatches++;
                if (aggregateSkipOut != null) aggregateSkipOut.add(currentSkip);
            }
            if (daySplit) {
                String msg = "[SWRL] 自动分批：日期分区后仍有单日数据超过日批预算被拆批，跨批配对可能漏推";
                log.warn("[Jena-SWRL] {}", msg);
                if (logSink != null) logSink.accept("warn", msg);
            }
            if (dataJoin && groupBatches > 1) {
                splitDataJoinGroups++;
                maxSplitGroupTriples = Math.max(maxSplitGroupTriples, group.size());
                maxSplitGroupBytes = Math.max(maxSplitGroupBytes, groupBytes);
            }
        }
        if (!aggExcludedSubjectSet.isEmpty()) {
            String aggMsg = "[SWRL] 日期分区：" + aggExcludedSubjectSet.size()
                    + " 个聚合目标类主体未参与跨天/上下文复制"
                    + "（可设 reasoning.swrl.exclude-aggregate-subjects-from-date-replication=false 关闭）";
            log.info("[Jena-SWRL] 自动分批：{}", aggMsg);
            if (logSink != null) logSink.accept("info", aggMsg);
        }

        log.info("[Jena-SWRL] 自动分批: {} 条三元组 ({} 个 Subject, {} 个分量, 数据join键 {} 个) → {} 批 (每批 ≤ {} 条 / {}MB)",
                allTriples.size(), ufParent.size(), regularTripleGroups.size(),
                joinSpec == null || joinSpec.isEmpty() ? 0 : joinSpec.predicates().size(), batches.size(),
                maxTriples, maxBytes / (1024 * 1024));
        if (splitDataJoinGroups > 0) {
            String warnMsg = String.format("[SWRL] %d 个数据 join 分量超过生效批预算被拆批"
                            + "（最大 %d 条 / %dMB，单批上限 %d 条 / %dMB；带日期的分量批目标为上限的一半），"
                            + "跨批 join 可能漏推；可调大 OXIRS_BATCH_MAX_TRIPLES、OXIRS_MAX_BASE_TRIPLES 与 OxiRS 内存",
                    splitDataJoinGroups, maxSplitGroupTriples, maxSplitGroupBytes / (1024 * 1024),
                    maxTriples, maxBytes / (1024 * 1024));
            log.warn("[Jena-SWRL] {}", warnMsg);
            if (logSink != null) logSink.accept("warn", warnMsg);
        }
        if (logSink != null) logSink.accept("info",
                "[SWRL] 自动分批推理: " + batches.size() + " 批 (共 " + allTriples.size() + " 条)");
        return batches;
    }

    /**
     * 大批量 OxiRS 第一轮推理 — 按 Subject 分组拆批，逐批发给 OxiRS 后合并结果。
     * <p>
     * 策略：将三元组按 Subject URI 分组，同一 Subject 的所有三元组必须在同一批中
     * （保证 SWRL 规则能匹配到完整的个体上下文），然后填满每批直到接近 maxTriplesPerBatch。
     * <p>
     * 注意：分批模式下跨 Subject 的关联规则（极少见）可能丢失部分推断。
     * 跨 Subject 规则通常是 join 型规则，在医疗检验场景中几乎不存在。
     *
     * @return true=分批推理成功（可继续 OxiRS 第二轮），false=应兜底到 Jena FC
     */
    private boolean runBatchedOxiRSRound1(
            List<com.ontomind.oxirs.grpc.Triple> allTriples,
            List<com.ontomind.oxirs.grpc.Rule> fcRules,
            int maxIterations,
            Model baseModel,
            Model inferredModel,
            String ontologyId,
            java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec,
            BiConsumer<String, String> logSink,
            java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggAccum,
            DatePartitionPolicy datePolicy,
            java.util.Map<String, Model> perRuleRaw,
            java.util.Map<String, String> ruleIdToDisplay,
            java.util.List<RuleProfile> fcProfiles) {

        // Step 1-4: 连通分量 + 三元组数/字节数双上限切批（抽取为 buildSubjectBatches，dry-run 单遍推理共用）
        java.util.List<java.util.Set<String>> aggregateSkips = new java.util.ArrayList<>();
        List<List<com.ontomind.oxirs.grpc.Triple>> batches = buildSubjectBatches(
                allTriples, bodyObjProps, joinSpec, logSink, datePolicy, aggregateSkips);

        // Step 5: 逐批推理
        int totalInferred = 0;
        long totalElapsed = 0;
        int successBatches = 0;
        // OxiRS 是否至少有一批成功返回（含 0 推断：真推不出或被 max_bindings 守卫安全跳过）。
        // 用于区分「成功但 0 推断」（接受 0，不回退）与「全部批失败/异常」（才兜底 Jena）。
        boolean anyBatchSuccess = false;
        // 守卫跳过精确回传：逐批汇总被 max_bindings 跳过的规则，避免批模式下「0 推断」又变回二义性表述。
        java.util.Set<String> skippedRuleIds = new java.util.LinkedHashSet<>();
        long effectiveMaxBindings = -1L;
        int batchesWithGuardSkip = 0;

        for (int i = 0; i < batches.size(); i++) {
            try {
                com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                        batches.get(i), fcRules, maxIterations, false, resolveOxirsMaxBindingsPerRule(), resolveFcForwardChainDeadlineSec());
                logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                if (resp.getEffectiveMaxBindingsPerRule() > 0) {
                    effectiveMaxBindings = resp.getEffectiveMaxBindingsPerRule();
                }
                if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
                    skippedRuleIds.addAll(resp.getSkippedMaxBindingsRuleIdsList());
                    batchesWithGuardSkip++;
                }
                addAggregates(resp, aggAccum, i < aggregateSkips.size() ? aggregateSkips.get(i) : null);
                if (resp.getSuccess()) {
                    anyBatchSuccess = true;
                    if (resp.getInferredTriplesCount() > 0) {
                        Model batchModel = IncrementalUpdateService.convertFromGrpcTriples(
                                resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                        filterInvalidInferredTriples(batchModel, baseModel, null, null);
                        baseModel.add(batchModel);
                        inferredModel.add(batchModel);
                        totalInferred += resp.getInferredTriplesCount();
                        totalElapsed += resp.getElapsedMs();
                        successBatches++;
                        log.info("[Jena-SWRL] 批 {}/{} → {} 条推断 ({}ms)",
                                i + 1, batches.size(), resp.getInferredTriplesCount(), resp.getElapsedMs());
                        if (logSink != null && batches.size() <= 10) {
                            logSink.accept("info", "[SWRL] 批" + (i + 1) + "/" + batches.size()
                                    + ": " + resp.getInferredTriplesCount() + " 条 ("
                                    + resp.getElapsedMs() + "ms)");
                        }
                    }
                    accumulatePerRuleInferredNamed(resp, perRuleRaw, ruleIdToDisplay);
                } else {
                    log.warn("[Jena-SWRL] 批 {}/{} 失败: {}", i + 1, batches.size(), resp.getErrorMessage());
                }
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 批 {}/{} 异常: {}", i + 1, batches.size(), e.getMessage());
            }
        }

        log.info("[Jena-SWRL] 分批推理完成: {}/{} 批成功, {} 条推断, {}ms",
                successBatches, batches.size(), totalInferred, totalElapsed);
        if (logSink != null) logSink.accept("success",
                "[SWRL] 分批推理: " + successBatches + "/" + batches.size()
                + " 批, " + totalInferred + " 条推断");
        if (!skippedRuleIds.isEmpty()) {
            long limit = effectiveMaxBindings > 0 ? effectiveMaxBindings : resolveOxirsMaxBindingsPerRule();
            java.util.List<String> skippedNames = new java.util.ArrayList<>();
            for (String ruleId : skippedRuleIds) skippedNames.add(getLocalName(ruleId));
            String msg = "[SWRL] 分批推理: " + skippedNames.size()
                    + " 条规则因单规则中间绑定数超过 max_bindings=" + String.format("%,d", limit)
                    + " 被守卫整条跳过（涉及 " + batchesWithGuardSkip + " 个批）："
                    + String.join("、", skippedNames);
            log.warn("[Jena-SWRL] {}", msg);
            if (logSink != null) logSink.accept("warn", msg);
        }

        if (anyBatchSuccess) {
            // 分批模式不追踪 per-rule provenance（各批规则计数不可合并）。
            // 只要 OxiRS 至少一批成功返回，就接受其结果（含 0 推断：真推不出或被 max_bindings 守卫安全跳过）。
            // 绝不兜底 Jena FC —— 兜底会把「安全跳过」变成「指数爆炸 + 不可中断的 prepare()」（2026-11-13 事故根因）。
            return true;
        } else {
            log.warn("[Jena-SWRL] 分批推理全部批失败/异常，兜底到 Jena GenericRuleReasoner");
            if (logSink != null) logSink.accept("warn", "[SWRL] 分批推理全部失败，兜底到 Jena");
            return false;
        }
    }

    /** 规则相关投影的元数据（不落 ABox 全量内存，供流式分块推理使用）。 */
    private static class RuleRelevantProjection {
        final Model schemaModel;                                  // TBox 声明 + SWRL 规则结构（小）
        final java.util.Set<String> projectedInstanceUris;        // 需投影 ABox 的实例（目标实例 + 逐跳邻居）
        final java.util.Set<Property> relevantProps;              // body/head 属性 + 限制属性
        final java.util.Set<String> bodyObjProps;                 // body 对象属性 URI（用于连通分量分块：把 join 另一端收进同一块）
        final java.util.Set<String> bodyClassUris;                // 规则 body ClassAtom 的类（维表上下文随日块复制）
        final Map<String, Rule> ruleByUri;
        final SwrlRuleClassifier.ClassificationResult classification;

        RuleRelevantProjection(Model schemaModel, java.util.Set<String> projectedInstanceUris,
                               java.util.Set<Property> relevantProps,
                               java.util.Set<String> bodyObjProps,
                               java.util.Set<String> bodyClassUris,
                               Map<String, Rule> ruleByUri, SwrlRuleClassifier.ClassificationResult classification) {
            this.schemaModel = schemaModel;
            this.projectedInstanceUris = projectedInstanceUris;
            this.relevantProps = relevantProps;
            this.bodyObjProps = bodyObjProps;
            this.bodyClassUris = bodyClassUris != null ? bodyClassUris : java.util.Set.of();
            this.ruleByUri = ruleByUri;
            this.classification = classification;
        }
    }

    /**
     * 超大实例库的增量 SWRL 物化：构建「规则相关投影」的元数据，而非把 ABox 全量抽进内存。
     * <p>
     * 全库做 SWRL 前向推理需把整图读进堆内存（千万/亿级三元组会 OOM）。本方法只保留：
     * <ol>
     *   <li>TBox 声明 + SWRL 规则结构（swrl:Imp / 原子 / rdf 链表）——规模小、与 ABox 无关；</li>
     *   <li>目标类实例 + 逐跳邻居的 URI 集合，以及规则 body/head 属性集合——内存仅 O(实例 URI 数)。</li>
     * </ol>
     * 真正的 ABox 抽取交给下游 {@link #materializeSwrlRulesStreaming} 按 subject 分块流式完成，
     * 每块 ≤ maxTriplesPerBatch，内存 O(块大小) 与投影总规模解耦。
     *
     * @param graphUri       命名图 URI（规则为空时用于清理残留 BC 查询状态）
     * @param tdb2Model      命名图（当前 READ 事务内）
     * @param fullTripleCap  全库三元组数上限（全库真实规模 > 此值，仅用于日志，非精确计数）
     * @param logSink        可选日志回传
     * @param fcRuleUris     勾选规则 URI 集合（null=全量 FC；非 null 只投影选中规则的类）
     * @return 投影元数据；无法确定规则/目标类、或无目标实例时返回 null（调用方回退跳过）。
     */
    private RuleRelevantProjection buildRuleRelevantProjection(String graphUri, Model tdb2Model, long fullTripleCap, BiConsumer<String, String> logSink, java.util.Set<String> fcRuleUris) {
        long maxMat = resolveMaxMatTriples();
        int maxHops = resolveMaxProjectionHops();
        // 1. 抽取 TBox + SWRL 规则子图（小）：按 schema 谓词/类型走 TDB2 索引，不再全图扫描
        Model schemaModel = extractSchemaAndRuleModel(tdb2Model);

        // 2. 转换规则 + FC/BC 分类（只依赖 schema + 规则，不需要 ABox）
        Map<String, Rule> ruleByUri = convertSwrlToJenaRules(schemaModel);
        if (ruleByUri.isEmpty()) {
            log.info("[Jena-SWRL] 增量投影：图内无 swrl:Imp 规则，无需物化");
            // 规则被删光：清掉残留 BC 拦截状态，否则查询仍会按旧规则求值
            clearBcQueryState(graphUri);
            return null;
        }
        SwrlRuleClassifier.ClassificationResult classification = swrlClassifier.classify(schemaModel);
        java.util.List<RuleProfile> fcProfiles = classification.getFcRules();
        // ★ 勾选规则执行：只投影选中规则的类，避免把全库所有 FC 规则的实例都投进来，
        //   否则选中规则（如单条自连接+builtin）的自连接锚点被拆到多块、跨块配对漏推 → 单条 0 命中。
        //   过滤后为空说明选中规则是 BC（无 FC 可物化）：保留全量 fcProfiles 走原逻辑，
        //   由 materializeSwrlRulesStreaming 过滤 fcRuleIds 并注册 BC，避免漏掉 BC 注册。
        if (fcRuleUris != null) {
            java.util.List<RuleProfile> selected = fcProfiles.stream()
                    .filter(p -> fcRuleUris.contains(p.getRuleId())).collect(Collectors.toList());
            if (!selected.isEmpty()) {
                fcProfiles = selected;
            }
        }
        if (fcProfiles.isEmpty()) {
            log.info("[Jena-SWRL] 增量投影：规则全部为 BC（查询时求值），无需 FC 物化");
            return null;
        }

        // 3. 从 FC 规则提取目标类 + body/head 属性
        java.util.Set<String> targetClasses = new java.util.LinkedHashSet<>();
        java.util.Set<String> bodyClassUris = new java.util.LinkedHashSet<>();
        java.util.Set<String> bodyPropUris = new java.util.LinkedHashSet<>();
        java.util.Set<String> headPropUris = new java.util.LinkedHashSet<>();
        java.util.Set<String> knownObjProps = getKnownObjectProperties(schemaModel);
        int detectedMaxDepth = 0;
        for (RuleProfile profile : fcProfiles) {
            Rule rule = ruleByUri.get(profile.getRuleId());
            if (rule == null) {
                // 规则转换失败被 ruleByUri 丢弃（如复杂 builtin 的自连接规则），但仍是 FC 规则、仍需参与投影。
                // 否则其 body 类/属性不进投影，自连接 SPARQL 求值因投影漏类而 0 命中（典型：BranchTopologySnapshot）。
                extractBodyAtomsFromSwrl(profile.getRuleId(), schemaModel, targetClasses, bodyPropUris, headPropUris, bodyClassUris);
                continue;
            }
            targetClasses.addAll(extractAllTargetClassesFromRule(rule, schemaModel));
            // body 输入类（如 ?s rdf:type Station）也必须投影：head 主体往往是派生子对象，
            // 仅取 head 主体类型会漏掉 Station/Branch 这类输入类，导致规则体 0 bindings。
            java.util.List<String> bodyClassesOfRule = extractBodyClassUris(rule);
            targetClasses.addAll(bodyClassesOfRule);
            bodyClassUris.addAll(bodyClassesOfRule);
            // body 属性须用 extractPropertyRefs(rule,false) 取全集（含对象属性），
            // 规则求值需要对象属性原子（?x <objProp> ?y）的关联三元组；仅取数据属性会漏投影导致规则不触发。
            bodyPropUris.addAll(extractPropertyRefs(rule, false));
            headPropUris.addAll(extractPropertyRefs(rule, true));
            // 记录各规则对象属性链深度，用于自动抬升投影跳数
            int chainDepth = maxObjectPropChainDepth(rule, knownObjProps);
            if (chainDepth > detectedMaxDepth) detectedMaxDepth = chainDepth;
        }
        // 自动抬升投影跳数：规则实际需要的对象属性链深度超过配置时，自动抬到检测深度（上限 5），避免漏推断
        if (detectedMaxDepth > maxHops) {
            int originalHops = maxHops;
            maxHops = Math.min(5, detectedMaxDepth);
            if (detectedMaxDepth > 5) {
                log.warn("[Jena-SWRL] 增量投影：规则最大对象属性链深度 {} 超过上限 5，投影跳数抬到 5，更深链的数据不在投影内可能漏推断",
                        detectedMaxDepth);
            } else {
                log.info("[Jena-SWRL] 增量投影：规则最大对象属性链深度 {} 超过配置跳数 {}，自动抬升到 {}（上限 5）",
                        detectedMaxDepth, originalHops, maxHops);
            }
        }
        if (targetClasses.isEmpty()) {
            log.warn("[Jena-SWRL] 增量投影：无法从 FC 规则确定目标类（无 ClassAtom 且无 rdfs:domain），回退跳过");
            return null;
        }
        // 诊断：打印目标类全集（含 body 输入类），便于定位「投影漏类 → 规则 0 命中」。
        // 判据：规则 body 引用的类（如 BranchTopologySnapshot / User）必须出现在这里，否则是 extractBodyClassUris 抽取漏了。
        log.info("[Jena-SWRL] 增量投影：目标类 {} 个 = {}，body 属性 {} 个 = {}", targetClasses.size(), targetClasses,
                bodyPropUris.size(), bodyPropUris);

        // 3.5 用 TBox 类层次扩展目标类（补偿增量路径跳过 OWL-DL 后缺失的类层次推断）：
        // 规则体引用类 B 时，实例可能只被显式断言为其子类/等价类 C（?x rdf:type C），
        // 需按 rdfs:subClassOf 向下 + owl:equivalentClass 双向把 C 一并收进来，否则依赖类层次的 SWRL 漏触发。
        java.util.Set<String> expandedTargetClasses = expandTargetClassesWithTbox(targetClasses, schemaModel);

        // 3.6 匿名限制（someValuesFrom/hasValue）驱动的投影扩展：目标类 D 若被 (P some C) 或 (P hasValue v) 定义（R⊑D），
        // 则须把 P 三元组投进投影、把 C 实例纳入收集、把满足限制的 ?x 纳入候选实例，否则「限制推出 D 实例」无法在投影内完成。
        java.util.List<RestrictionRule> restrictionRules = parseRestrictionRules(schemaModel);
        java.util.Set<String> restrictionProps = new java.util.LinkedHashSet<>();
        java.util.Set<String> restrictionClasses = new java.util.LinkedHashSet<>();
        java.util.List<RestrictionRule> activeRestrictionRules = new java.util.ArrayList<>();
        for (RestrictionRule rr : restrictionRules) {
            if (!expandedTargetClasses.contains(rr.targetClass)) continue;
            activeRestrictionRules.add(rr);
            restrictionProps.add(rr.onProperty);
            if (rr.someValuesFromClass != null) restrictionClasses.add(rr.someValuesFromClass);
        }
        java.util.Set<String> expandedRestrictionClasses = new java.util.LinkedHashSet<>();
        if (!restrictionClasses.isEmpty()) {
            expandedRestrictionClasses = expandTargetClassesWithTbox(restrictionClasses, schemaModel);
            expandedTargetClasses.addAll(expandedRestrictionClasses);
        }

        // 3.7 交集类 (A1∩A2∩…)⊑D 驱动的投影扩展：D 的实例由「同时属于各成员类」的个体推出，
        // 故把成员类纳入 expandedTargetClasses 投影其实例，供 applyIntersectionOf 求交。
        IntersectionAxioms intersectionAxioms = parseIntersectionAxioms(schemaModel);
        java.util.Set<String> intersectionClasses = new java.util.LinkedHashSet<>();
        for (String[] rule : intersectionAxioms.superRules) {
            if (!expandedTargetClasses.contains(rule[0])) continue;
            for (int i = 1; i < rule.length; i++) intersectionClasses.add(rule[i]);
        }
        if (!intersectionClasses.isEmpty()) {
            expandedTargetClasses.addAll(expandTargetClassesWithTbox(intersectionClasses, schemaModel));
        }

        // 4. 收集目标类实例（含子类/等价类展开后的类；按 URI 去重，设上限防止目标类本身超大）
        java.util.Set<String> targetInstanceUris = new java.util.HashSet<>();
        for (String clsUri : expandedTargetClasses) {
            Resource cls = ResourceFactory.createResource(clsUri);
            org.apache.jena.rdf.model.ResIterator ri = tdb2Model.listResourcesWithProperty(RDF.type, cls);
            try {
                while (ri.hasNext()) {
                    targetInstanceUris.add(ri.nextResource().getURI());
                    if (targetInstanceUris.size() > maxMat) {
                        log.warn("[Jena-SWRL] 增量投影：目标类实例数超过 {}，仍超内存上限，回退跳过", maxMat);
                        return null;
                    }
                }
            } finally {
                ri.close();
            }
        }
        // 4.5 匿名限制候选实例收集：someValuesFrom → ?x P ?y(∈C) 的 ?x；hasValue → ?x P v 的 ?x。
        // 这些 ?x 尚非任何目标类实例，但满足限制、会被推出 D 类型，故须纳入投影候选（否则漏推）。
        if (!activeRestrictionRules.isEmpty()) {
            java.util.Set<String> cInstanceUris = new java.util.HashSet<>();
            for (String cUri : expandedRestrictionClasses) {
                Resource c = ResourceFactory.createResource(cUri);
                org.apache.jena.rdf.model.ResIterator cri = tdb2Model.listResourcesWithProperty(RDF.type, c);
                try {
                    while (cri.hasNext()) {
                        cInstanceUris.add(cri.nextResource().getURI());
                        // 匿名限制的目标类也可能超大：与目标类枚举同口径设上限，避免无界内存
                        if (cInstanceUris.size() > maxMat) {
                            log.warn("[Jena-SWRL] 增量投影：匿名限制类实例数超过 {}，回退跳过", maxMat);
                            return null;
                        }
                    }
                } finally {
                    cri.close();
                }
            }
            for (RestrictionRule rr : activeRestrictionRules) {
                Property p = ResourceFactory.createProperty(rr.onProperty);
                if (rr.hasValue != null) {
                    StmtIterator vit = tdb2Model.listStatements(null, p, rr.hasValue);
                    try {
                        while (vit.hasNext()) {
                            String subj = vit.next().getSubject().getURI();
                            if (subj != null) {
                                targetInstanceUris.add(subj);
                                if (targetInstanceUris.size() > maxMat) {
                                    log.warn("[Jena-SWRL] 增量投影：匿名限制(hasValue)候选实例超过 {}，回退跳过", maxMat);
                                    return null;
                                }
                            }
                        }
                    } finally {
                        vit.close();
                    }
                } else if (rr.someValuesFromClass != null) {
                    StmtIterator sit = tdb2Model.listStatements(null, p, (RDFNode) null);
                    try {
                        while (sit.hasNext()) {
                            Statement s = sit.next();
                            if (s.getObject().isResource() && cInstanceUris.contains(s.getObject().asResource().getURI())) {
                                String subj = s.getSubject().getURI();
                                if (subj != null) {
                                    targetInstanceUris.add(subj);
                                    if (targetInstanceUris.size() > maxMat) {
                                        log.warn("[Jena-SWRL] 增量投影：匿名限制(someValuesFrom)候选实例超过 {}，回退跳过", maxMat);
                                        return null;
                                    }
                                }
                            }
                        }
                    } finally {
                        sit.close();
                    }
                }
            }
        }

        if (targetInstanceUris.isEmpty()) {
            log.info("[Jena-SWRL] 增量投影：目标类无实例，无需物化");
            return null;
        }

        // 5. 计算投影所需属性（body/head 属性 + 限制属性），不做 ABox 全量抽取。
        // 属性按 TBox 属性层次向下展开（subPropertyOf/equivalentProperty）：规则用父属性 P、数据可能只在子属性 Q 上断言。
        java.util.Set<String> expandedBodyPropUris = expandRulePropsWithTbox(bodyPropUris, schemaModel);
        java.util.Set<String> expandedHeadPropUris = expandRulePropsWithTbox(headPropUris, schemaModel);
        java.util.Set<Property> relevantProps = new java.util.HashSet<>();
        for (String p : expandedBodyPropUris) relevantProps.add(ResourceFactory.createProperty(p));
        for (String p : expandedHeadPropUris) relevantProps.add(ResourceFactory.createProperty(p));
        // 匿名限制的 onProperty 也须进投影，供 someValuesFrom/hasValue 的 join 使用
        for (String rp : restrictionProps) relevantProps.add(ResourceFactory.createProperty(rp));

        // body 中的对象属性：用于逐跳邻居扩展（把跨主语 join 另一端 ?y 的数据也投影进来）。
        // 先按对象属性过滤再向下展开，子属性 Q 即便未显式声明 owl:ObjectProperty 也随父属性 P 一并纳入。
        java.util.Set<String> bodyObjProps = new java.util.LinkedHashSet<>();
        for (String p : bodyPropUris) {
            if (isObjectProperty(p, schemaModel, knownObjProps)) bodyObjProps.add(p);
        }
        bodyObjProps = expandRulePropsWithTbox(bodyObjProps, schemaModel);
        // 兜底放宽：BFS 收邻居也沿「任意对象属性 + 子属性展开」全集（不只是 bodyObjProps），
        // 避免某条 body 对象属性漏进 bodyObjProps 时，其邻居没进投影 → union-find 也救不回。
        java.util.Set<String> allObjPropsForBfs = expandRulePropsWithTbox(new java.util.HashSet<>(knownObjProps), schemaModel);

        // 6. 逐层收集邻居 URI（目标实例 + 经 body 对象属性可达的邻居），不抽取 ABox 三元组。
        // 内存仅 O(实例 URI 数)，与投影三元组规模解耦；真正的 ABox 抽取由下游流式分块完成。
        // ★ 类型约束：沿 body 对象属性只收「规则 body 声明了类的那一侧」的实例（如 topologyRelatesToUser 只收 User，
        //   不收数据里实际指向的 15 分钟大类），否则把 13.9 万无关实例收进投影 → 自连接被拆散 0 命中。
        java.util.Map<String, java.util.Set<String>> bodyObjPropTargetClasses = new java.util.LinkedHashMap<>();
        for (RuleProfile profile : fcProfiles) {
            Rule r = ruleByUri.get(profile.getRuleId());
            if (r == null) continue;
            for (java.util.Map.Entry<String, java.util.Set<String>> e : extractBodyObjectPropTargetClasses(r).entrySet()) {
                bodyObjPropTargetClasses.computeIfAbsent(e.getKey(), k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
            }
        }
        java.util.Set<String> projectedInstanceUris = new java.util.LinkedHashSet<>(targetInstanceUris);
        java.util.Set<String> frontier = new java.util.LinkedHashSet<>(targetInstanceUris);
        int totalNeighborNodes = 0;
        for (int level = 0; level <= maxHops; level++) {
            java.util.Set<String> nextFrontier = new java.util.LinkedHashSet<>();
            if (level < maxHops) {
                // 按 frontier 主体逐个走 SPO 索引取“出边”，不再每跳全图 listStatements：
                // 235M 的库上原实现每跳要扫全图（maxHops+1 遍），是规则场景的主要预耗时。
                for (String subjectUri : frontier) {
                    Resource subjRes = ResourceFactory.createResource(subjectUri);
                    StmtIterator projIt = tdb2Model.listStatements(subjRes, null, (RDFNode) null);
                    try {
                        while (projIt.hasNext()) {
                            Statement s = projIt.next();
                            String predUri = s.getPredicate().getURI();
                            if (predUri == null || !allObjPropsForBfs.contains(predUri)) continue;
                            if (!s.getObject().isResource()) continue;
                            // 宾语类型约束：只收规则 body 声明的类实例（中间类未声明类则全收）
                            java.util.Set<String> targetCls = bodyObjPropTargetClasses.get(predUri);
                            if (targetCls != null && !targetCls.isEmpty()) {
                                boolean typeOk = false;
                                Resource objRes = s.getObject().asResource();
                                for (String tc : targetCls) {
                                    if (tdb2Model.contains(objRes, RDF.type, ResourceFactory.createResource(tc))) { typeOk = true; break; }
                                }
                                if (!typeOk) continue;
                            }
                            String nb = s.getObject().asResource().getURI();
                            if (nb != null && projectedInstanceUris.add(nb)) {
                                nextFrontier.add(nb);
                                // 防 hub 节点扇出把 URI 集合撑爆（仅 URI 集合，200 万 URI ≈ 200MB，阈值放宽到 4×maxMat）
                                if (projectedInstanceUris.size() > maxMat * 4L) {
                                    log.warn("[Jena-SWRL] 增量投影：投影实例数超过 {}，投影规模失控，回退跳过", maxMat * 4L);
                                    return null;
                                }
                            }
                        }
                    } finally {
                        projIt.close();
                    }
                }
            }
            totalNeighborNodes += nextFrontier.size();
            frontier = nextFrontier;
            if (frontier.isEmpty()) break;
        }

        // 日志：本体若含兜底路径未物化的 OWL 构造（allValuesFrom/基数约束/hasSelf/unionOf/complementOf/oneOf
        // /Functional/InverseFunctional/Reflexive 等），依赖它们的规则可能漏推，打 warn 便于后续定位。
        logUnmaterializedTboxConstructs(schemaModel, logSink);

        // 大投影预警：规则 body 覆盖的实例越多，后续分块推理/OxiRS 求值越久——这是真实推理量，
        // 不是扫描问题。提前点名，便于收窄规则作用域/按时间分区，避免误以为又卡住。
        long projectedCount = projectedInstanceUris.size();
        long warnAt = Math.min(1_000_000L, Math.max(100_000L, maxMat / 4));
        if (projectedCount >= warnAt) {
            log.warn("[Jena-SWRL] 规则相关投影实例数 {} 较大（阈值 {}），后续分块推理可能耗时较长；建议收窄规则 body 的类/时间范围",
                    projectedCount, warnAt);
            if (logSink != null) {
                logSink.accept("warn", "[SWRL] 投影实例数 " + projectedCount
                        + " 较大，推理可能耗时较长；建议收窄规则作用域/按时间分区");
            }
        }

        log.info("[Jena-SWRL] 增量投影（流式）：全库 > {} 条 → 规则相关实例 {} 个（目标类 {} 个 → 子类/等价展开 {} 个、目标实例 {} 个、相关属性 {} 个、扩展邻居 {} 个、跳数 {}）",
                fullTripleCap, projectedInstanceUris.size(), targetClasses.size(), expandedTargetClasses.size(),
                targetInstanceUris.size(), relevantProps.size(), totalNeighborNodes, maxHops);
        return new RuleRelevantProjection(schemaModel, projectedInstanceUris, relevantProps, bodyObjProps, bodyClassUris, ruleByUri, classification);
    }

    /** 按「schema/规则谓词 + schema 类型宾语」抽取 TBox/规则子图：
     *  逐谓词/逐类型走 TDB2 索引，避免大图全量 listStatements；判定集合与原先的全图过滤一致
     *  （label/comment/seeAlso 例外：只补 schema 主体与被 schema 引用的对象，跳过千万级实例 label）。
     *  大库（如 235M）上这是 SWRL 预处理的主要成本，索引定向后只读取 schema/规则相关语句。 */
    private static Model extractSchemaAndRuleModel(Model model) {
        Model schemaModel = ModelFactory.createDefaultModel();
        if (model == null) {
            return schemaModel;
        }
        for (String predUri : SCHEMA_RULE_PREDICATES) {
            if (LABEL_LIKE_PREDICATES.contains(predUri)) {
                continue; // label/comment/seeAlso 单独按 schema 主体补齐，避免把实例 label 全量收进 schema
            }
            StmtIterator it = model.listStatements(null, ResourceFactory.createProperty(predUri), (RDFNode) null);
            try {
                while (it.hasNext()) {
                    schemaModel.add(it.next());
                }
            } finally {
                it.close();
            }
        }
        for (String typeUri : SCHEMA_TYPE_OBJECTS) {
            StmtIterator it = model.listStatements(null, RDF.type, ResourceFactory.createResource(typeUri));
            try {
                while (it.hasNext()) {
                    schemaModel.add(it.next());
                }
            } finally {
                it.close();
            }
        }
        // label/comment/seeAlso 只补 schema 主体（类/属性/规则/原子）与被 schema 引用的对象（限制、变量、oneOf 个体等）。
        // 千万级实例的 rdfs:label 不参与规则转换/分类，跳过可显著降低大库预处理成本。
        java.util.Set<Resource> candidates = new java.util.LinkedHashSet<>();
        ResIterator subjects = schemaModel.listSubjects();
        try {
            while (subjects.hasNext()) {
                candidates.add(subjects.nextResource());
            }
        } finally {
            subjects.close();
        }
        StmtIterator all = schemaModel.listStatements();
        try {
            while (all.hasNext()) {
                RDFNode obj = all.next().getObject();
                if (obj.isResource()) {
                    candidates.add(obj.asResource());
                }
            }
        } finally {
            all.close();
        }
        for (Resource r : candidates) {
            for (String predUri : LABEL_LIKE_PREDICATES) {
                StmtIterator it = model.listStatements(r, ResourceFactory.createProperty(predUri), (RDFNode) null);
                try {
                    while (it.hasNext()) {
                        schemaModel.add(it.next());
                    }
                } finally {
                    it.close();
                }
            }
        }
        return schemaModel;
    }

    /** 全局 head 属性默认值预扫描：统计各 head 数据属性在目标类实例上的取值频率，取最高频值为默认值（无则 0）。 */
    private java.util.Map<String, Literal> computeHeadDefaults(
            Model namedModel, Model schemaModel, java.util.Set<String> allCompHeadProps,
            java.util.Set<String> fcRuleIds, Map<String, Rule> ruleByUri,
            java.util.Set<String> knownObjProps) {
        java.util.Map<String, Literal> defaults = new java.util.HashMap<>();
        for (String headPropUri : allCompHeadProps) {
            if (isObjectProperty(headPropUri, schemaModel, knownObjProps)) continue;
            Property headProp = ResourceFactory.createProperty(headPropUri);
            java.util.Map<String, Integer> valueFrequency = new java.util.LinkedHashMap<>();
            // 方案B：目标类里存在「无值」实例（规则覆盖区间外）时，该属性"无值"是合法状态，
            // 不生成默认值，避免把"最常见值"塞进未命中任何规则的实例（与全量路径 step 0 口径一致）。
            boolean hasUncovered = false;
            for (String ruleId : fcRuleIds) {
                Rule rule = ruleByUri.get(ruleId);
                if (rule == null || !extractPropertyRefs(rule, true).contains(headPropUri)) continue;
                for (String targetClassUri : extractAllTargetClassesFromRule(rule, schemaModel)) {
                    Resource targetType = ResourceFactory.createResource(targetClassUri);
                    ResIterator instIt = namedModel.listResourcesWithProperty(RDF.type, targetType);
                    while (instIt.hasNext()) {
                        Resource inst = instIt.nextResource();
                        StmtIterator it = namedModel.listStatements(inst, headProp, (RDFNode) null);
                        boolean hasValue = false;
                        while (it.hasNext()) {
                            String val = it.next().getObject().toString();
                            valueFrequency.merge(val, 1, Integer::sum);
                            hasValue = true;
                        }
                        it.close();
                        if (!hasValue) hasUncovered = true;
                    }
                    instIt.close();
                }
            }
            if (hasUncovered) {
                continue;
            }
            String mostFrequent = valueFrequency.entrySet().stream()
                    .max(java.util.Map.Entry.comparingByValue())
                    .map(java.util.Map.Entry::getKey).orElse(null);
            Literal defaultValue;
            if (mostFrequent != null) {
                defaultValue = ResourceFactory.createPlainLiteral(
                        mostFrequent.replaceAll("^\"|\"\\^\\^.*$|\"$", "").replaceAll("^'|'$", ""));
                try {
                    double d = Double.parseDouble(defaultValue.getLexicalForm());
                    defaultValue = ResourceFactory.createTypedLiteral(d);
                } catch (NumberFormatException ignored) { }
            } else {
                defaultValue = ResourceFactory.createTypedLiteral(0);
            }
            defaults.put(headPropUri, defaultValue);
        }
        return defaults;
    }

    /**
     * 规则派生信息缓存（只依赖规则文本 + schema，不依赖块数据）。
     * <p>流式分块每个块都会为每条规则反复做正则解析与 {@code isAggregateSwrlRule} 的全 Imp 扫描；
     * 缓存后同一物化任务内只算一次。Rule 用 IdentityHashMap 作 key（fcJenaRules 跨块复用同一对象）。</p>
     */
    private static final class RuleDerivedCache {
        final Model schemaModel;
        final java.util.Map<Rule, java.util.Set<String>> headProps = new java.util.IdentityHashMap<>();
        final java.util.Map<Rule, java.util.Set<String>> bodyProps = new java.util.IdentityHashMap<>();
        final java.util.Map<Rule, java.util.List<String>> targetClasses = new java.util.IdentityHashMap<>();
        final java.util.Map<Rule, java.util.List<String>> aggregateBodyProps = new java.util.IdentityHashMap<>();

        RuleDerivedCache(Model schemaModel) {
            this.schemaModel = schemaModel;
        }
    }

    /** 日期分区的一个「天」切片：该天主体的投影三元组，供块边界重叠带回下一块。 */
    private static final class DaySlice {
        final String day;
        final Model model = ModelFactory.createDefaultModel();
        long bytes = 0;
        final java.util.Set<String> subjects = new java.util.HashSet<>();

        DaySlice(String day) {
            this.day = day;
        }

        boolean isEmpty() {
            return model.isEmpty();
        }
    }

    /** 全量分批路径的「一天」切片（gRPC 三元组列表），供块边界重叠带回下一批。 */
    private static final class TripleSlice {
        final java.util.List<com.ontomind.oxirs.grpc.Triple> triples;
        final long bytes;
        final java.util.Set<String> subjects;

        TripleSlice(java.util.List<com.ontomind.oxirs.grpc.Triple> triples, long bytes,
                    java.util.Set<String> subjects) {
            this.triples = triples;
            this.bytes = bytes;
            this.subjects = subjects;
        }
    }

    private java.util.Set<String> cachedPropertyRefs(Rule rule, boolean isHead, RuleDerivedCache cache) {
        java.util.Map<Rule, java.util.Set<String>> m = isHead ? cache.headProps : cache.bodyProps;
        return m.computeIfAbsent(rule, k -> extractPropertyRefs(k, isHead));
    }

    private java.util.List<String> cachedTargetClasses(Rule rule, RuleDerivedCache cache) {
        return cache.targetClasses.computeIfAbsent(rule,
                k -> extractAllTargetClassesFromRule(k, cache.schemaModel));
    }

    private java.util.List<String> cachedAggregateBodyProps(Rule rule, RuleDerivedCache cache,
                                                            java.util.Set<String> knownObjProps) {
        return cache.aggregateBodyProps.computeIfAbsent(rule,
                k -> extractBodyPropsFromSumRule(k, cache.schemaModel, knownObjProps));
    }

    /** 枚举块内涉及某 head 属性的规则目标类实例（块作用域，供 head 重置与最终值提取）。 */
    private java.util.List<Resource> blockTargetInstances(Model baseModel, java.util.List<Rule> fcJenaRules,
                                                          String headPropUri, RuleDerivedCache cache) {
        java.util.Set<Resource> insts = new java.util.LinkedHashSet<>();
        for (Rule rule : fcJenaRules) {
            if (!cachedPropertyRefs(rule, true, cache).contains(headPropUri)) continue;
            for (String targetClassUri : cachedTargetClasses(rule, cache)) {
                Resource targetType = ResourceFactory.createResource(targetClassUri);
                ResIterator it = baseModel.listResourcesWithProperty(RDF.type, targetType);
                while (it.hasNext()) insts.add(it.nextResource());
                it.close();
            }
        }
        return new java.util.ArrayList<>(insts);
    }

    /** 前置默认值注入：非中间 raw 数据属性缺失时补 0。 */
    private int injectPreDefaults(Model baseModel, java.util.List<Rule> fcJenaRules,
                                  java.util.Set<String> allCompHeadProps, java.util.Set<String> knownObjProps,
                                  RuleDerivedCache cache) {
        int preDefaults = 0;
        for (Rule rule : fcJenaRules) {
            java.util.List<String> bodyPropUris = cachedAggregateBodyProps(rule, cache, knownObjProps);
            java.util.List<String> targetClassUris = cachedTargetClasses(rule, cache);
            if (bodyPropUris.isEmpty() || targetClassUris.isEmpty()) continue;
            for (String targetClassUri : targetClassUris) {
                Resource targetType = ResourceFactory.createResource(targetClassUri);
                java.util.List<Resource> targetInsts = new java.util.ArrayList<>();
                ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                while (instIt.hasNext()) targetInsts.add(instIt.nextResource());
                instIt.close();
                for (Resource inst : targetInsts) {
                    for (String propUri : bodyPropUris) {
                        if (allCompHeadProps.contains(propUri)) continue;
                        if (isObjectProperty(propUri, baseModel, knownObjProps)) continue;
                        Property prop = ResourceFactory.createProperty(propUri);
                        if (!inst.hasProperty(prop)) {
                            baseModel.add(inst, prop, ResourceFactory.createTypedLiteral(0));
                            preDefaults++;
                        }
                    }
                }
            }
        }
        return preDefaults;
    }

    /** 中间属性默认值注入：body 中属 head 属性的分量缺失时补 0（供第二轮 Aggregate 规则消费）。 */
    private int injectMidDefaults(Model baseModel, java.util.List<Rule> fcJenaRules,
                                  java.util.Set<String> allCompHeadProps, java.util.Set<String> knownObjProps,
                                  RuleDerivedCache cache) {
        int midDefaults = 0;
        for (Rule rule : fcJenaRules) {
            java.util.List<String> bodyPropUris = cachedAggregateBodyProps(rule, cache, knownObjProps);
            java.util.List<String> targetClassUris = cachedTargetClasses(rule, cache);
            if (bodyPropUris.isEmpty() || targetClassUris.isEmpty()) continue;
            for (String targetClassUri : targetClassUris) {
                Resource targetType = ResourceFactory.createResource(targetClassUri);
                java.util.List<Resource> targetInsts = new java.util.ArrayList<>();
                ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                while (instIt.hasNext()) targetInsts.add(instIt.nextResource());
                instIt.close();
                for (Resource inst : targetInsts) {
                    for (String propUri : bodyPropUris) {
                        if (!allCompHeadProps.contains(propUri)) continue;
                        if (isObjectProperty(propUri, baseModel, knownObjProps)) continue;
                        Property prop = ResourceFactory.createProperty(propUri);
                        if (!inst.hasProperty(prop)) {
                            baseModel.add(inst, prop, ResourceFactory.createTypedLiteral(0));
                            midDefaults++;
                        }
                    }
                }
            }
        }
        return midDefaults;
    }

    /**
     * 大块谓词普查：统计规则 body 引用谓词在本块（含 schema/TBox/默认值注入）里的三元组数。
     * <p>用于区分 OxiRS「0 bindings」的两类根因：块里根本没投影到该谓词（切块/投影漏），
     * 还是块里有但引擎 join 出错。只在 ≥100 万条的大块打一次，避免分块日志刷屏。</p>
     */
    private void logBlockPredicateCensus(Model baseModel, java.util.List<Rule> fcJenaRules,
                                         java.util.Set<String> allCompHeadProps) {
        java.util.Set<String> bodyPreds = new java.util.LinkedHashSet<>();
        for (Rule r : fcJenaRules) bodyPreds.addAll(extractPropertyRefs(r, false));
        // head 属性清单：判断某个 body 谓词为 0 是否因为「该谓词同时是 head，被 step0 重置清空」。
        StringBuilder headSb = new StringBuilder();
        for (String hp : allCompHeadProps) {
            if (headSb.length() > 0) headSb.append(", ");
            headSb.append(getLocalName(hp));
        }
        log.info("[Jena-SWRL] 块 head 属性 {} 个 = {}", allCompHeadProps.size(), headSb);
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        StmtIterator it = baseModel.listStatements();
        try {
            while (it.hasNext()) {
                String p = it.nextStatement().getPredicate().getURI();
                if (p != null) counts.merge(p, 1, Integer::sum);
            }
        } finally {
            it.close();
        }
        StringBuilder sb = new StringBuilder();
        for (String p : bodyPreds) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(getLocalName(p)).append('=').append(counts.getOrDefault(p, 0));
        }
        log.info("[Jena-SWRL] 块谓词普查: 块 {} 条, body 谓词命中数 = {}", baseModel.size(), sb);
    }

    /**
     * 单块推理诊断结果。除了真实推断数，还记录 OxiRS 响应里可解释「为什么 0 推断」的事实：
     * 送推理的规模、迭代轮数、alreadyKnown、被 max_bindings 守卫跳过的规则、引擎实际生效上限。
     * 拆半重试的两半各自返回后合并，调用方拿到的是一整块的汇总（不会把「二选一」丢回给日志读者）。
     */
    private static final class FcBlockOutcome {
        long inferred;
        long sentTriples;
        int ruleCount;
        int iterations = -1;
        long oxirsInferred;
        long alreadyKnown;
        int aggregateGroups;
        boolean oxirsAttempted;
        boolean oxirsSuccess = true;
        String oxirsError;
        /** 本块推理抛异常被隔离跳过（不中断整个物化）。 */
        boolean blockFailed;
        /** OxiRS 因内部时间预算返回部分结果（已完成规则结果已返回，部分规则未完成）。 */
        boolean oxirsPartial;
        /** 本块请求时下发的 max_bindings（配置值，clamp 后），用于旧版引擎不回传实际上限时仍能打印准确数值。 */
        long requestedMaxBindings;
        long effectiveMaxBindings;
        final java.util.Set<String> skippedRuleNames = new java.util.LinkedHashSet<>();
        final java.util.Set<String> timedOutRuleNames = new java.util.LinkedHashSet<>();

        FcBlockOutcome merge(FcBlockOutcome other) {
            if (other == null) return this;
            this.inferred += other.inferred;
            this.sentTriples += other.sentTriples;
            this.ruleCount = Math.max(this.ruleCount, other.ruleCount);
            this.iterations = Math.max(this.iterations, other.iterations);
            this.oxirsInferred += other.oxirsInferred;
            this.alreadyKnown += other.alreadyKnown;
            this.aggregateGroups += other.aggregateGroups;
            this.oxirsAttempted |= other.oxirsAttempted;
            this.oxirsSuccess &= other.oxirsSuccess;
            this.blockFailed |= other.blockFailed;
            this.oxirsPartial |= other.oxirsPartial;
            if (other.oxirsError != null) this.oxirsError = other.oxirsError;
            if (other.requestedMaxBindings > 0) this.requestedMaxBindings = other.requestedMaxBindings;
            if (other.effectiveMaxBindings > 0) this.effectiveMaxBindings = other.effectiveMaxBindings;
            this.skippedRuleNames.addAll(other.skippedRuleNames);
            this.timedOutRuleNames.addAll(other.timedOutRuleNames);
            return this;
        }
    }

    /** 记录一次 OxiRS 响应的事实到诊断对象（每块只以 round1 为主，round2 仅补充失败信息时覆盖）。 */
    private void captureOxiRsStats(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                                   int sentTriples, int ruleCount, FcBlockOutcome out,
                                   java.util.List<RuleProfile> fcProfiles) {
        if (resp == null || out == null) return;
        out.oxirsAttempted = true;
        out.oxirsSuccess = resp.getSuccess();
        out.sentTriples = sentTriples;
        out.ruleCount = ruleCount;
        out.iterations = resp.getIterations();
        out.oxirsInferred = resp.getInferredTriplesCount();
        out.aggregateGroups = resp.getAggregatesCount();
        if (resp.getPartial()) {
            out.oxirsPartial = true;
            java.util.Map<String, String> idToName = new java.util.HashMap<>();
            if (fcProfiles != null) {
                for (RuleProfile p : fcProfiles) {
                    idToName.put(p.getRuleId(), ruleDisplayName(p));
                }
            }
            for (String rid : resp.getTimedOutRuleIdsList()) {
                String n = idToName.get(rid);
                out.timedOutRuleNames.add((n != null && !n.isBlank()) ? n : getLocalName(rid));
            }
        }
        long alreadyKnown = 0;
        for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
            alreadyKnown += rit.getAlreadyKnownCount();
        }
        out.alreadyKnown = alreadyKnown;
        if (!resp.getSuccess()) out.oxirsError = resp.getErrorMessage();
        if (resp.getEffectiveMaxBindingsPerRule() > 0) {
            out.effectiveMaxBindings = resp.getEffectiveMaxBindingsPerRule();
        }
        if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
            java.util.Map<String, String> idToName = new java.util.HashMap<>();
            if (fcProfiles != null) {
                for (RuleProfile p : fcProfiles) idToName.put(p.getRuleId(), ruleDisplayName(p));
            }
            for (String ruleId : resp.getSkippedMaxBindingsRuleIdsList()) {
                String name = idToName.get(ruleId);
                out.skippedRuleNames.add(name != null && !name.isBlank() ? name : getLocalName(ruleId));
            }
        }
    }

    /**
     * 把「本块 0 推断」解释成明确原因，不再用「规则未命中或 max_bindings 守卫跳过」的二义性表述。
     * 判据优先级：守卫跳过（引擎回传规则 id）＞ 引擎未参与/失败 ＞ 命中但结论已存在 ＞
     * 引擎确认未触发守卫（新版本才回传上限）＞ 旧版引擎无法确认（如实说明）。
     */
    private String explainZeroBlock(FcBlockOutcome o, int configuredMaxBindings) {
        long limit = o.effectiveMaxBindings > 0 ? o.effectiveMaxBindings
                : (o.requestedMaxBindings > 0 ? o.requestedMaxBindings : configuredMaxBindings);
        StringBuilder sb = new StringBuilder();
        sb.append("本块送推理 ").append(o.sentTriples).append(" 条三元组 / ")
          .append(o.ruleCount).append(" 条 FC 规则");
        if (o.iterations >= 0) sb.append("，迭代 ").append(o.iterations).append(" 轮");
        sb.append("；max_bindings 上限 ").append(String.format("%,d", limit));
        int skipped = o.skippedRuleNames.size();
        if (skipped > 0) {
            sb.append("；其中 ").append(skipped).append(" 条规则因中间绑定数超限被守卫整条跳过：")
              .append(String.join("、", o.skippedRuleNames));
            int rest = o.ruleCount - skipped;
            if (rest > 0) sb.append("；其余 ").append(rest).append(" 条规则未命中");
        } else if (!o.oxirsAttempted) {
            sb.append("；本块未走 OxiRS（Jena 兜底，selfRef/不支持 builtin 的规则会被跳过），0 推断不代表规则未命中");
        } else if (!o.oxirsSuccess) {
            sb.append("；OxiRS 调用失败（").append(o.oxirsError).append("），无法判定规则命中情况");
        } else if (o.alreadyKnown > 0) {
            sb.append("；规则命中但结论均已存在（alreadyKnown=").append(o.alreadyKnown)
              .append("），无新推断");
        } else if (o.effectiveMaxBindings > 0) {
            sb.append(o.aggregateGroups > 0
                    ? "；引擎回传：无规则被守卫跳过；聚合规则已产出 " + o.aggregateGroups
                      + " 组部分聚合（按设计不产三元组），非聚合规则未命中"
                    : "；引擎回传：无规则被守卫跳过 → 本块规则未命中");
        } else {
            sb.append("；引擎未回传守卫标记（OxiRS 旧版），无法确认是否被守卫跳过"
                    + "（可在 OxiRS 容器日志检索 \"exceeded max intermediate bindings\" 确认）");
        }
        if (o.aggregateGroups > 0 && (o.alreadyKnown > 0 || skipped > 0)) {
            sb.append("；另有聚合规则产出 ").append(o.aggregateGroups).append(" 组部分聚合（不产三元组）");
        }
        return sb.toString();
    }

    /**
     * 单块 FC 推理：对 blockModel（仅含本块 ABox）补 schema 后，执行 head 重置/默认注入 + 两轮 OxiRS，
     * 去重规范化后把最终 head 值与推断非 head 三元组并入 resultModel。返回本块诊断结果（含真实推断条数）。
     */
    private FcBlockOutcome runFcOnBlock(Model blockModel, Model schemaModel, TboxSchema tboxSchema,
                              RuleDerivedCache ruleDerivedCache,
                              java.util.List<RuleProfile> fcProfiles,
                              java.util.List<Rule> fcJenaRules,
                              java.util.List<com.ontomind.oxirs.grpc.Rule> precomputedGrpcRules,
                              java.util.Set<String> allCompHeadProps,
                              java.util.Map<String, Integer> ruleOrder, java.util.Map<String, Literal> headDefaults,
                              java.util.Set<String> knownObjProps, java.util.Set<String> knownDataProps,
                              Model resultModel, BiConsumer<String, String> logSink,
                              java.util.Map<String, Model> perRuleAccum, boolean singleRule,
                              java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggregateAccum,
                              java.util.Set<String> aggregateSkipSubjects) {
        Model baseModel = ModelFactory.createDefaultModel();
        baseModel.add(schemaModel);
        baseModel.add(blockModel);
        // TBox 解析结果由流式入口预计算（只依赖 schema），每块直接复用；null 时兜底现解析。
        materializeTboxInferences(baseModel, tboxSchema != null ? tboxSchema : parseTboxSchema(schemaModel));
        RuleDerivedCache cache = ruleDerivedCache != null ? ruleDerivedCache : new RuleDerivedCache(schemaModel);
        // 本块 OxiRS 已命中的规则（新推断或 already-known）：这些规则无需再做 SPARQL 自连接兜底。
        java.util.Set<String> oxirsHitRuleNames = new java.util.HashSet<>();
        log.info("[Jena-SWRL] 流式分块：块={} 条, schema={} 条, +TBox后={} 条",
                blockModel.size(), schemaModel.size(), baseModel.size());

        // step 0: head 重置（仅目标类实例）。
        // 全量：清空后注入全局默认值，保证物化后该属性在每个实例都有值。
        // 单条规则：不重置 head——让 OxiRS 在原有 head 值上直接推新值（值不同则推新、相同则 alreadyKnown 保留原值），
        //   最终写回由 writeStreamingResults 定向到「实际推断实例」。省掉逐块 Jena probe 的开销与自连接/builtin 挂死风险；
        //   唯一代价是「已正确命中实例」不会刷新 provenance（通常全量物化时已正确，小众边界）。
        // 日期键属性（dataTime/date/archiveDate…）是实例化写入的时间列。若它同时被某条规则的 head 引用，
        // step0 的 removeAll 会把块内所有目标实例的时间值清掉，而时间值恰恰是其它规则做同刻 join 的唯一依据
        // → 这些规则在本轮必然 0 命中（单条规则执行跳过 head 重置，所以「单条有结果、全量没有」）。
        // 日期键一律不重置：保留原值，规则若推导出同刻值由集合语义去重。
        java.util.List<String> resetDatePatterns = dateKeyPatterns();
        java.util.Set<String> resetExplicitDates = explicitDateProps();
        for (String headPropUri : allCompHeadProps) {
            if (isObjectProperty(headPropUri, baseModel, knownObjProps)) continue;
            if (singleRule) continue;
            if (isDateLikePredicate(headPropUri, resetDatePatterns)
                    || matchesExplicitDateProp(headPropUri, resetExplicitDates)) {
                log.debug("[Jena-SWRL] head 重置跳过日期键属性（保留时间 join 依据）: {}", headPropUri);
                continue;
            }
            Property headProp = ResourceFactory.createProperty(headPropUri);
            // 方案B：computeHeadDefaults 对「存在覆盖区间外实例」的属性不生成默认值（map 无此键），
            // 这里只清旧值、不注入默认值，避免把"最常见值"塞进未命中任何规则的实例。
            // 多值属性同理：清旧值但不注入默认 0，保留 SWRL 规则推导出的全部值。
            Literal def = isMultiValuedProperty(headPropUri, baseModel) ? null : headDefaults.get(headPropUri);
            for (Resource inst : blockTargetInstances(baseModel, fcJenaRules, headPropUri, cache)) {
                baseModel.removeAll(inst, headProp, null);
                if (def != null) {
                    baseModel.add(inst, headProp, def);
                }
            }
        }

        // step 1: 前置默认值注入（raw 数据属性）
        int preDefaults = injectPreDefaults(baseModel, fcJenaRules, allCompHeadProps, knownObjProps, cache);
        if (preDefaults > 0) log.info("[Jena-SWRL] 流式分块：前置注入 {} 条默认值(raw props)", preDefaults);

        Model inferredModel = ModelFactory.createDefaultModel();
        // 本块逐规则候选推断：先暂存，待 filter/去重/规范化定稿后与 inferredModel 求交，
        // 再并入外层 perRuleAccum（保证逐规则命中/溯源 ⊆ 实际写出推断，不含被去重/过滤掉的幽灵三元组）。
        java.util.Map<String, Model> blockPerRule = new java.util.LinkedHashMap<>();
        boolean useOxiRS = oxirsClient != null && oxirsClient.isEnabled();
        int swrlMaxIter = resolveSwrlMaxIterations(fcProfiles);
        // 本块诊断：默认按 Jena 兜底口径记录规模，走 OxiRS 时由 captureOxiRsStats 覆盖为真实请求规模。
        FcBlockOutcome outcome = new FcBlockOutcome();
        outcome.sentTriples = blockModel.size();
        outcome.ruleCount = fcJenaRules.size();
        outcome.oxirsAttempted = false;

        // 大块谓词普查：OxiRS 报某条 body 三元组 0 bindings 时，必须先区分「块里根本没有该谓词」
        // 和「块里有、引擎 join 出错」。只对大块打一次，避免分块刷屏。
        if (baseModel.size() >= 1_000_000) {
            logBlockPredicateCensus(baseModel, fcJenaRules, allCompHeadProps);
            // 在「实际发送的块」上做类粒度属性预检。与全库预检对比即可区分：
            //   全库也缺 = Step2 映射问题；全库有、块里缺 = 块构造/head 重置问题。
            try {
                detectZeroTriplePropsPerClass(baseModel, fcJenaRules, null);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 块内属性预检失败（忽略）: {}", e.getMessage());
            }
        }

        // round 1: OxiRS（单块 ≤ maxTriplesPerBatch，单发即可）
        if (useOxiRS) {
            try {
                // 规则来自 schema（不随块变化），流式物化入口已预计算一次；null 时兜底现算（非流式调用）。
                java.util.List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = precomputedGrpcRules != null
                        ? precomputedGrpcRules : grpcRulesForOxiRS(fcProfiles, baseModel);
                java.util.List<com.ontomind.oxirs.grpc.Triple> baseGrpcTriples =
                        IncrementalUpdateService.convertToGrpcTriples(baseModel);
                // 规模守卫：schema + 块 + TBox 闭包（domain/range/inverseOf 会放大 ~3×）+ 默认值注入后，
                // 仍可能超 frame。此时按 subject（胖 subject 按三元组）拆半递归，直到每半 ≤ frame。
                // 留 2MB 余量给 fcRules + protobuf 字段 tag/长度前缀，避免「拆块判断 63.9MB 不拆、客户端 64.1MB 拒发」的边界。
                if (grpcTriplesWireBytes(baseGrpcTriples) + 2L * 1024 * 1024 > effectiveFrameLimit()
                        && blockModel.size() > 1) {
                    Model[] halves = splitModelBySubjects(blockModel);
                    FcBlockOutcome left = runFcOnBlock(halves[0], schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules, allCompHeadProps,
                            ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, singleRule, aggregateAccum, aggregateSkipSubjects);
                    FcBlockOutcome right = runFcOnBlock(halves[1], schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules, allCompHeadProps,
                            ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, singleRule, aggregateAccum, aggregateSkipSubjects);
                    return left.merge(right);
                }
                // 逐块细节只进 server 日志（739 块刷屏 UI 无意义），UI 侧由外层进度/汇总行呈现。
                log.info("[Jena-SWRL] 块推理: {} 条三元组, 迭代上限 {} 轮", baseGrpcTriples.size(), swrlMaxIter);
                long requestedMaxBindings = resolveOxirsMaxBindingsPerRule();
                com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                        baseGrpcTriples, fcGrpcRules, swrlMaxIter, false, requestedMaxBindings, resolveFcForwardChainDeadlineSec());
                captureOxiRsStats(resp, baseGrpcTriples.size(), fcGrpcRules.size(), outcome, fcProfiles);
                logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                outcome.requestedMaxBindings = requestedMaxBindings;
                accumulatePerRuleInferred(resp, blockPerRule);
                collectOxiRsHitRuleNames(resp, oxirsHitRuleNames);
                addAggregates(resp, aggregateAccum, aggregateSkipSubjects);
                if (resp.getSuccess() && resp.getInferredTriplesCount() > 0) {
                    Model round1 = IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                    filterInvalidInferredTriples(round1, baseModel, knownObjProps, knownDataProps);
                    baseModel.add(round1);
                    inferredModel.add(round1);
                    log.info("[Jena-SWRL] 流式分块：第1轮 OxiRS {} 条推断 ({}ms)", round1.size(), resp.getElapsedMs());
                } else if (!resp.getSuccess()) {
                    String err = resp.getErrorMessage();
                    int depth = fcSplitRetryDepth.get();
                    // deadline/请求过大：与其整块兜底 Jena（极慢且可能推不出），不如按 subject 拆半重试
                    if (isOxiRsRetryableError(err) && depth < MAX_FC_SPLIT_RETRY_DEPTH && blockModel.size() > 1) {
                        String msg = "[Jena-SWRL] 第1轮 OxiRS 超时/超限（depth=" + depth + "，块 " + blockModel.size()
                                + " 条），拆半重试: " + err;
                        log.warn(msg);
                        if (logSink != null) logSink.accept("warn", msg);
                        Model[] halves = splitModelBySubjects(blockModel);
                        fcSplitRetryDepth.set(depth + 1);
                        try {
                            FcBlockOutcome left = runFcOnBlock(halves[0], schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules, allCompHeadProps,
                                    ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, singleRule, aggregateAccum, aggregateSkipSubjects);
                            FcBlockOutcome right = runFcOnBlock(halves[1], schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules, allCompHeadProps,
                                    ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, singleRule, aggregateAccum, aggregateSkipSubjects);
                            return left.merge(right);
                        } finally {
                            fcSplitRetryDepth.set(depth);
                        }
                    }
                    log.warn("[Jena-SWRL] 流式分块：第一轮 OxiRS 失败: {}", err);
                    if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS 第1轮失败: " + err);
                    useOxiRS = false;
                } else {
                    // 成功但 0 推断：接受 0（推不出或被守卫安全跳过），不兜底 Jena。
                    // 只进 server 日志，避免 739 块重复「0 条推断」刷屏 UI；整体命中由外层汇总呈现。
                    log.info("[Jena-SWRL] 流式分块：第1轮 OxiRS 0 条推断（{}）",
                            explainZeroBlock(outcome, resolveOxirsMaxBindingsPerRule()));
                }
            } catch (Exception e) {
                // 异常也属于「OxiRS 参与但失败」，否则诊断会误报成「未走 OxiRS，规则未命中」。
                outcome.oxirsAttempted = true;
                outcome.oxirsSuccess = false;
                outcome.oxirsError = e.getClass().getSimpleName() + ": " + e.getMessage();
                log.warn("[Jena-SWRL] 流式分块：第一轮 OxiRS 异常: {}", e.getMessage());
                useOxiRS = false;
            }
        }

        // round 2: 中间属性补默认值 → Aggregate 规则
        if (useOxiRS) {
            int midDefaults = injectMidDefaults(baseModel, fcJenaRules, allCompHeadProps, knownObjProps, cache);
            if (midDefaults > 0) {
                try {
                    java.util.List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = precomputedGrpcRules != null
                            ? precomputedGrpcRules : grpcRulesForOxiRS(fcProfiles, baseModel);
                    java.util.List<com.ontomind.oxirs.grpc.Triple> baseGrpcTriples =
                            IncrementalUpdateService.convertToGrpcTriples(baseModel);
                    com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                            baseGrpcTriples, fcGrpcRules, swrlMaxIter, false, resolveOxirsMaxBindingsPerRule(), resolveFcForwardChainDeadlineSec());
                    // round2 只补充「命中但已存在 / 守卫跳过 / 失败」事实；规模与推断数仍以 round1 为主，避免重复计数。
                    FcBlockOutcome round2Outcome = new FcBlockOutcome();
                    captureOxiRsStats(resp, baseGrpcTriples.size(), fcGrpcRules.size(), round2Outcome, fcProfiles);
                    logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                    // round2 会对同一批规则重算，alreadyKnown 取 max 而不是相加，避免同一命中被计两次。
                    outcome.alreadyKnown = Math.max(outcome.alreadyKnown, round2Outcome.alreadyKnown);
                    outcome.aggregateGroups = Math.max(outcome.aggregateGroups, round2Outcome.aggregateGroups);
                    outcome.skippedRuleNames.addAll(round2Outcome.skippedRuleNames);
                    outcome.timedOutRuleNames.addAll(round2Outcome.timedOutRuleNames);
                    outcome.oxirsPartial |= round2Outcome.oxirsPartial;
                    if (round2Outcome.effectiveMaxBindings > 0) {
                        outcome.effectiveMaxBindings = round2Outcome.effectiveMaxBindings;
                    }
                    if (!round2Outcome.oxirsSuccess) {
                        outcome.oxirsSuccess = false;
                        outcome.oxirsError = round2Outcome.oxirsError;
                    }
                    accumulatePerRuleInferred(resp, blockPerRule);
                    collectOxiRsHitRuleNames(resp, oxirsHitRuleNames);
                    addAggregates(resp, aggregateAccum, aggregateSkipSubjects);
                    if (resp.getSuccess() && resp.getInferredTriplesCount() > 0) {
                        Model round2 = IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                        filterInvalidInferredTriples(round2, baseModel, knownObjProps, knownDataProps);
                        baseModel.add(round2);
                        inferredModel.add(round2);
                        log.info("[Jena-SWRL] 流式分块：第2轮 OxiRS {} 条推断 ({}ms)", round2.size(), resp.getElapsedMs());
                    } else if (!resp.getSuccess()) {
                        // round2 失败不覆盖 round1 的规模/命中事实，只标记失败原因，避免 0 推断诊断失真。
                        outcome.oxirsSuccess = false;
                        outcome.oxirsError = resp.getErrorMessage();
                        log.warn("[Jena-SWRL] 流式分块：第二轮 OxiRS 失败: {}", resp.getErrorMessage());
                        if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS 第2轮失败: " + resp.getErrorMessage());
                    }
                } catch (Exception e) {
                    outcome.oxirsSuccess = false;
                    outcome.oxirsError = e.getClass().getSimpleName() + ": " + e.getMessage();
                    log.warn("[Jena-SWRL] 流式分块：第二轮 OxiRS 异常: {}", e.getMessage());
                }
            }
        }

        // Jena 兜底：OxiRS 不可用时，normal 规则走 Jena FC（硬超时），selfRef 规则跳过（指数爆炸）
        if (!useOxiRS) {
            java.util.List<Rule> normalRules = new java.util.ArrayList<>();
            java.util.List<Rule> selfRefRules = new java.util.ArrayList<>();
            java.util.List<Rule> unsafeBuiltinRules = new java.util.ArrayList<>();
            java.util.Map<String, RuleProfile> profileByJenaName = new java.util.HashMap<>();
            for (RuleProfile p : fcProfiles) {
                profileByJenaName.put(jenaSafeRuleName(p.getRuleId()), p);
            }
            for (Rule r : fcJenaRules) {
                // Jena 规则转换会静默丢弃 swrlx 日期函数/聚合等不支持的 builtin；残缺规则执行会
                // 丢约束（日期过滤消失→结果过宽）或聚合变量未绑定→恒空，故 Jena 兜底直接跳过。
                RuleProfile p = profileByJenaName.get(r.getName());
                if (p != null && hasSparqlUnsafeBuiltin(baseModel, p)) {
                    unsafeBuiltinRules.add(r);
                    continue;
                }
                // 自引用（head 属性在 body）与自连接+builtin 都会让 Jena 朴素前向链组合爆炸
                // （FRuleEngine.matchClauseList 无限递归烧 CPU）；后者交由下方 SPARQL 求值。
                if (isSelfReferencingRule(r) || (isSelfJoinRule(r) && ruleHasBuiltin(r))) {
                    selfRefRules.add(r);
                } else {
                    normalRules.add(r);
                }
            }
            if (!unsafeBuiltinRules.isEmpty()) {
                log.warn("[Jena-SWRL] Jena 兜底跳过 {} 条含不支持 builtin 的规则（swrlx 日期/聚合等），避免残缺规则产生错误推断",
                        unsafeBuiltinRules.size());
            }
            // 规模守卫：块超过阈值时 Jena 朴素 FC 必然跑不完（百万级），白等超时后仍 0 推断。
            // 直接跳过并明确提示，把时间留给修复 OxiRS / 调小分块，而不是每块烧 300s。
            if (!normalRules.isEmpty() && jenaFallbackMaxTriples > 0
                    && baseModel.size() > jenaFallbackMaxTriples) {
                String msg = String.format(
                        "[SWRL] 本块 %d 条三元组超过 Jena 兜底上限 %d 条，跳过 Jena 前向链（朴素 FC 在百万级必然超时）；"
                                + "请恢复 OxiRS 可用性或调小分块/调大 oxirs.fc.jena-fallback-max-triples",
                        baseModel.size(), jenaFallbackMaxTriples);
                log.error("[Jena-SWRL] 流式分块：{}", msg);
                if (logSink != null) logSink.accept("warn", msg);
                normalRules.clear();
            }
            if (!normalRules.isEmpty()) {
                GenericRuleReasoner reasoner = new GenericRuleReasoner(normalRules);
                reasoner.setMode(GenericRuleReasoner.FORWARD);
                InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
                Future<Void> fcFuture = jenaFcExecutor.submit(() -> {
                    infModel.prepare();
                    return null;
                });
                try {
                    fcFuture.get(jenaFcTimeoutSec, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    log.error("[Jena-SWRL] 流式分块 normal rules FC 超时（{}s），终止本块 Jena 兜底", jenaFcTimeoutSec);
                    fcFuture.cancel(true);
                } catch (Exception e) {
                    fcFuture.cancel(true);
                }
                if (!fcFuture.isCancelled()) {
                    Model jenaNew1 = infModel.difference(baseModel);
                    if (jenaNew1.size() > 0) {
                        filterInvalidInferredTriples(jenaNew1, baseModel, knownObjProps, knownDataProps);
                        // ★ Jena 兜底（OxiRS 不可用）逐规则命中归属：在 baseModel 被 jenaNew1 污染前，
                        //   对每条 normal 规则短超时单独重跑，把新推断并入 perRuleAccum（去重）。
                        attributeJenaFallbackHits(normalRules, fcProfiles, baseModel, knownObjProps, knownDataProps, blockPerRule);
                        baseModel.add(jenaNew1);
                        inferredModel.add(jenaNew1);
                    }
                }
            }
            if (!selfRefRules.isEmpty()) {
                log.info("[Jena-SWRL] 流式分块：跳过 {} selfRef 规则（Jena FC 指数爆炸，交由 OxiRS 守卫）",
                        selfRefRules.size());
            }
            injectMidDefaults(baseModel, fcJenaRules, allCompHeadProps, knownObjProps, cache);
        }

        // 自连接 + builtin 规则：OxiRS 前向链对自连接笛卡尔积触发 max_bindings 守卫跳过（0 推断）。
        // 这类规则（如「电量下降」?r/?rPrev 同为 User15MinReading）用 SPARQL 在 Java 侧求值，
        // ARQ 自带索引/hash join 优化，规避前向链的 O(N²) 组合爆炸，避免漏推。
        long sjStart = System.currentTimeMillis();
        Model sjModel = evaluateSelfJoinRules(fcJenaRules, fcProfiles, baseModel, knownObjProps, knownDataProps,
                blockPerRule, oxirsHitRuleNames);
        long sjCost = System.currentTimeMillis() - sjStart;
        if (sjCost >= 5000) {
            // 自连接+builtin 规则走 Java 侧 SPARQL hash join，大块上可能吃掉分钟级耗时。
            log.warn("[Jena-SWRL] 自连接 SPARQL 求值耗时 {}ms（块 {} 条，推断 {} 条）",
                    sjCost, baseModel.size(), sjModel.size());
        }
        if (!sjModel.isEmpty()) {
            baseModel.add(sjModel);
            inferredModel.add(sjModel);
        }

        // 通用去重：同 S+P 保留最大值（先统计分组，再数值去重 + 字符串 head 按规则优先级去重）
        dedupInferredStatements(inferredModel, baseModel, allCompHeadProps, ruleOrder, knownObjProps);

        normalizeNumericPrecision(baseModel);
        normalizeNumericPrecision(inferredModel);
        mergePerRuleAfterNormalization(blockPerRule, inferredModel, perRuleAccum);

        // 结果提取：只并入真实推断。inferredModel 经上方去重/规范化后，只含 round1/round2/Jena 的真实推断，
        // 不含 step0 注入的默认值。旧实现从 baseModel 读 head 值，会把 step0 注入的默认值当作「推断」计数并
        // 写回 resultModel，导致规则未命中（或被 max_bindings 守卫跳过）时仍产出虚假推断、并覆盖 TDB2 旧值。
        long inferred = inferredModel.size();
        resultModel.add(inferredModel);
        outcome.inferred = inferred;
        return outcome;
    }

    /**
     * {@link #runFcOnBlock} 的异常隔离壳（流式分块专用）。
     * <p>超大库一次物化会切出几十上百块，任何一块因数据/引擎异常抛 RuntimeException 都会让整次
     * 物化中止、全部推断丢失。这里把单块失败降级为「跳过该块 + 告警」，其余块的结果照常写回，
     * 保证实例化作业不会因为一块坏数据而整体失败。
     * <p>只捕获 {@link Exception}：OOM/StackOverflow 等 {@link Error} 不在此吞掉，避免在不可信状态下继续写库。
     */
    private FcBlockOutcome runFcOnBlockSafely(int blockIndex, Model blockModel, Model schemaModel,
                                              TboxSchema tboxSchema, RuleDerivedCache ruleDerivedCache,
                                              java.util.List<RuleProfile> fcProfiles, java.util.List<Rule> fcJenaRules,
                                              java.util.List<com.ontomind.oxirs.grpc.Rule> precomputedGrpcRules,
                                              java.util.Set<String> allCompHeadProps,
                                              java.util.Map<String, Integer> ruleOrder,
                                              java.util.Map<String, Literal> headDefaults,
                                              java.util.Set<String> knownObjProps, java.util.Set<String> knownDataProps,
                                              Model resultModel, BiConsumer<String, String> logSink,
                                              java.util.Map<String, Model> perRuleAccum, boolean singleRule,
                                              java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggregateAccum,
                                              java.util.Set<String> aggregateSkipSubjects) {
        try {
            return runFcOnBlock(blockModel, schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules,
                    precomputedGrpcRules, allCompHeadProps, ruleOrder, headDefaults, knownObjProps, knownDataProps,
                    resultModel, logSink, perRuleAccum, singleRule, aggregateAccum, aggregateSkipSubjects);
        } catch (Exception e) {
            String msg = "[SWRL] 分块推理失败（第 " + blockIndex + " 块，" + blockModel.size()
                    + " 条），已跳过该块继续执行: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            log.error("[Jena-SWRL] {}", msg, e);
            if (logSink != null) {
                try {
                    logSink.accept("warn", msg);
                } catch (Exception ignored) {
                    // 日志监听方自身异常不能掩盖原始推理异常
                }
            }
            FcBlockOutcome failed = new FcBlockOutcome();
            failed.blockFailed = true;
            failed.oxirsAttempted = true;
            failed.oxirsSuccess = false;
            failed.oxirsError = e.getClass().getSimpleName() + ": " + e.getMessage();
            return failed;
        }
    }

    /** 累积 OxiRS 返回的 per-rule 推断到按规则名分组的 map（Jena Model 天然去重），供流式路径一次性写溯源图。
     *  <p>只记「新推断」：already-known（命中但结论已存在）不计入，使规则浏览「FC 命中」与测试规则弹窗
     *  的逐规则命中数口径一致（都只计新推断，且 Jena Model 天然去重消除跨块重复）。
     *  <p>流式块内传入的是本块临时 map（blockPerRule），最终会经 {@link #mergePerRuleAfterNormalization}
     *  与 filter/去重/规范化后的 inferredModel 求交后才并入外层 perRuleAccum。</p> */
    private void accumulatePerRuleInferred(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                                           java.util.Map<String, Model> perRuleAccum) {
        if (resp == null || perRuleAccum == null || resp.getPerRuleInferredCount() == 0) return;
        for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
            if (rit.getInferredTriplesCount() == 0) continue;
            String name = (rit.getRuleName() != null && !rit.getRuleName().isBlank())
                    ? rit.getRuleName() : rit.getRuleId();
            Model m = IncrementalUpdateService.convertFromGrpcTriples(rit.getInferredTriplesList(), resolveAppendBeijingOffset());
            if (m.isEmpty()) continue;
            perRuleAccum.computeIfAbsent(name, k -> ModelFactory.createDefaultModel()).add(m);
        }
    }

    /**
     * 块内逐规则候选推断定稿：与最终（filter/去重/规范化后的）inferredModel 求交后并入外层 perRuleAccum。
     * <p>原先按原始 per-rule 列表直接累计，会把块内被「同 S+P 保留最大值」去重掉、被 filterInvalidInferredTriples
     * 拦截或规范化删除的三元组也算进逐规则命中与溯源图，导致逐规则命中数远大于实际写回总量。</p>
     */
    /**
     * 全量路径逐规则原始推断累积：按规则名（uriToName/rule_name/本地名）收集为 Jena Model，
     * 供最终与去重/规范化后的 inferredModel 求交后再统计命中与写溯源。
     */
    private void accumulatePerRuleInferredNamed(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                                                java.util.Map<String, Model> perRuleRaw,
                                                java.util.Map<String, String> ruleIdToDisplay) {
        if (resp == null || perRuleRaw == null || resp.getPerRuleInferredCount() == 0) return;
        for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
            if (rit.getInferredTriplesCount() == 0) continue;
            String name = (ruleIdToDisplay != null && rit.getRuleId() != null)
                    ? ruleIdToDisplay.get(rit.getRuleId()) : null;
            if (name == null || name.isBlank()) {
                name = (rit.getRuleName() != null && !rit.getRuleName().isBlank())
                        ? rit.getRuleName() : getLocalName(rit.getRuleId());
            }
            if (name == null || name.isBlank()) name = rit.getRuleId();
            if (name == null || name.isBlank()) continue;
            Model m = IncrementalUpdateService.convertFromGrpcTriples(
                    rit.getInferredTriplesList(), resolveAppendBeijingOffset());
            if (m.isEmpty()) continue;
            perRuleRaw.computeIfAbsent(name, k -> ModelFactory.createDefaultModel()).add(m);
        }
    }

    /** 按 head 谓词把聚合结果归属到规则（display name），并入全量路径 perRuleRaw 统一做后处理对齐。 */
    private void attributeAggregateTriplesToRaw(Model aggModel, java.util.List<RuleProfile> fcProfiles,
                                                java.util.Map<String, Model> perRuleRaw) {
        if (aggModel == null || aggModel.isEmpty() || fcProfiles == null || perRuleRaw == null) return;
        java.util.Map<String, String> headToRule = new java.util.LinkedHashMap<>();
        for (RuleProfile p : fcProfiles) {
            String name = ruleDisplayName(p);
            for (String headPred : p.getHeadPredicates()) {
                if (headPred != null && !headPred.isBlank()) headToRule.putIfAbsent(headPred, name);
            }
        }
        StmtIterator it = aggModel.listStatements();
        try {
            while (it.hasNext()) {
                Statement st = it.nextStatement();
                String ruleName = headToRule.get(st.getPredicate().getURI());
                if (ruleName == null) continue;
                perRuleRaw.computeIfAbsent(ruleName, k -> ModelFactory.createDefaultModel())
                        .add(st);
            }
        } finally {
            it.close();
        }
    }

    private void mergePerRuleAfterNormalization(java.util.Map<String, Model> blockPerRule,
                                                Model finalInferred,
                                                java.util.Map<String, Model> perRuleAccum) {
        if (blockPerRule == null || blockPerRule.isEmpty() || finalInferred == null) return;
        for (java.util.Map.Entry<String, Model> e : blockPerRule.entrySet()) {
            Model ruleModel = e.getValue();
            if (ruleModel == null || ruleModel.isEmpty()) continue;
            normalizeNumericPrecision(ruleModel);
            java.util.List<Statement> dropped = new java.util.ArrayList<>();
            StmtIterator it = ruleModel.listStatements();
            try {
                while (it.hasNext()) {
                    Statement st = it.nextStatement();
                    if (!finalInferred.contains(st)) dropped.add(st);
                }
            } finally {
                it.close();
            }
            if (!dropped.isEmpty()) ruleModel.remove(dropped);
            if (ruleModel.isEmpty()) continue;
            perRuleAccum.computeIfAbsent(e.getKey(), k -> ModelFactory.createDefaultModel()).add(ruleModel);
        }
    }

    /**
     * 通用推断去重：同 S+P 保留最大值（数值型），字符串 head 按规则优先级保留。
     * 流式分块与 dry-run 共用，保证「规则测试试算」与正式物化得到一致的最终推断值。
     */
    private void dedupInferredStatements(Model inferredModel, Model metaModel,
                                         java.util.Set<String> headProps,
                                         java.util.Map<String, Integer> ruleOrder,
                                         java.util.Set<String> knownObjProps) {
        java.util.Map<String, java.util.List<Statement>> spGroups = new java.util.LinkedHashMap<>();
        StmtIterator spIt = inferredModel.listStatements();
        while (spIt.hasNext()) {
            Statement stmt = spIt.nextStatement();
            spGroups.computeIfAbsent(stmt.getSubject().getURI() + "|" + stmt.getPredicate().getURI(),
                    k -> new java.util.ArrayList<>()).add(stmt);
        }
        spIt.close();
        for (java.util.Map.Entry<String, java.util.List<Statement>> e : spGroups.entrySet()) {
            if (e.getValue().size() <= 1) continue;
            String predUri = e.getValue().get(0).getPredicate().getURI();
            if (isObjectProperty(predUri, metaModel, knownObjProps)) continue;
            if (isMultiValuedProperty(predUri, metaModel)) continue;
            boolean hasNonLiteral = e.getValue().stream().anyMatch(s -> !s.getObject().isLiteral());
            if (hasNonLiteral) continue;
            Statement best = e.getValue().get(0);
            double bestVal = Double.NEGATIVE_INFINITY;
            for (Statement s : e.getValue()) {
                if (!s.getObject().isLiteral()) continue;
                try {
                    double v = Double.parseDouble(s.getObject().asLiteral().getLexicalForm());
                    if (v > bestVal) { bestVal = v; best = s; }
                } catch (NumberFormatException ex) { best = s; }
            }
            inferredModel.removeAll(best.getSubject(), best.getPredicate(), null);
            inferredModel.add(best);
        }
        for (java.util.Map.Entry<String, java.util.List<Statement>> e : spGroups.entrySet()) {
            if (e.getValue().size() <= 1) continue;
            Statement first = e.getValue().get(0);
            if (!first.getObject().isLiteral()) continue;
            try { Double.parseDouble(first.getObject().asLiteral().getLexicalForm()); continue; } catch (NumberFormatException ignored) { }
            if (!headProps.contains(first.getPredicate().getURI())) continue;
            if (isMultiValuedProperty(first.getPredicate().getURI(), metaModel)) continue;
            Statement best = null;
            int bestOrder = Integer.MAX_VALUE;
            for (Statement s : e.getValue()) {
                if (!s.getObject().isLiteral()) continue;
                String lexical = s.getObject().asLiteral().getLexicalForm();
                int order = ruleOrder.getOrDefault(s.getPredicate().getURI() + "|" + lexical, Integer.MAX_VALUE);
                if (order <= bestOrder) { bestOrder = order; best = s; }
            }
            if (best != null) {
                inferredModel.removeAll(best.getSubject(), best.getPredicate(), null);
                inferredModel.add(best);
            }
        }
    }

    /** 从规则 head 文本构建「headProp|字面量 → 规则优先级（下标）」映射（字符串 head 值去重用）。 */
    private java.util.Map<String, Integer> buildRuleOrderMap(java.util.List<Rule> rules) {
        java.util.Map<String, Integer> ruleOrder = new java.util.LinkedHashMap<>();
        if (rules == null) return ruleOrder;
        java.util.Set<String> headProps = new java.util.LinkedHashSet<>();
        for (Rule r : rules) headProps.addAll(extractPropertyRefs(r, true));
        for (int i = 0; i < rules.size(); i++) {
            String ruleStr = rules.get(i).toString();
            int rArrow = ruleStr.indexOf(" -> ");
            String headText = rArrow > 0 ? ruleStr.substring(rArrow + 4) : ruleStr;
            for (String headPropUri : headProps) {
                java.util.regex.Matcher hm = java.util.regex.Pattern.compile(
                        "<" + java.util.regex.Pattern.quote(headPropUri) + ">\\s+([^)]+)\\)").matcher(headText);
                if (hm.find()) {
                    String rawVal = hm.group(1).trim();
                    String lexical = rawVal.replaceAll("^['\"]|['\"]$", "");
                    ruleOrder.putIfAbsent(headPropUri + "|" + lexical, i);
                }
            }
        }
        return ruleOrder;
    }

    /**
     * 累积聚合部分结果。日期分区时，块内会带上最近 N 天作为重叠数据，以保证 D/D+N 规则；
     * 这些重叠主体在本块会重新计算聚合（可能才包含 D+1 等后半段数据），因此用「替换」而不是
     * 跳过或相加：既避免同一天重复求和，又不会丢掉跨天窗口后算全的结果。
     */
    private void addAggregates(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                               java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> acc,
                               java.util.Set<String> replaceSubjects) {
        if (resp == null || acc == null) return;
        if (replaceSubjects == null || replaceSubjects.isEmpty()) {
            acc.addAll(resp.getAggregatesList());
            return;
        }
        // 重叠块会重新计算重叠主体的聚合（可能包含 D+1… 的跨天窗口）。对「本响应中再次出现」的重叠主体，
        // 用新结果替换之前各块的累计：跳过会丢掉跨天窗口的后半段，直接相加又会把同一天算两次。
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (com.ontomind.oxirs.grpc.RuleAggregate a : resp.getAggregatesList()) {
            if (replaceSubjects.contains(a.getGroupSubject())) seen.add(a.getGroupSubject());
        }
        if (!seen.isEmpty()) {
            acc.removeIf(a -> seen.contains(a.getGroupSubject()));
        }
        acc.addAll(resp.getAggregatesList());
    }

    /** 对 fcJenaRules 中的自连接+builtin 规则用 SPARQL hash join 求值，返回过滤后的推断结果；
     *  并把 per-rule 结果按展示名累积到 perRuleAccum（供溯源写回）。流式/全量路径共用，避免两处重复。
     *
     * @param oxirsHitRuleNames 本次 OxiRS 已产出（新推断或 already-known）的规则 Jena 安全名集合；
     *                          命中的规则说明 OxiRS 已完整求值过，无需再做 SPARQL 兜底（按块调用时避免重复计算）。
     */
    private Model evaluateSelfJoinRules(java.util.List<Rule> fcJenaRules, java.util.List<RuleProfile> fcProfiles,
                                        Model baseModel, java.util.Set<String> knownObjProps,
                                        java.util.Set<String> knownDataProps, java.util.Map<String, Model> perRuleAccum,
                                        java.util.Set<String> oxirsHitRuleNames) {
        return evaluateSelfJoinRules(fcJenaRules, fcProfiles, baseModel, knownObjProps, knownDataProps,
                perRuleAccum, oxirsHitRuleNames, null);
    }

    /** 同上；ruleIdToDisplayName 可覆盖 per-rule 结果的规则键（供 dry-run 统一成 DB 规则名）。 */
    private Model evaluateSelfJoinRules(java.util.List<Rule> fcJenaRules, java.util.List<RuleProfile> fcProfiles,
                                        Model baseModel, java.util.Set<String> knownObjProps,
                                        java.util.Set<String> knownDataProps, java.util.Map<String, Model> perRuleAccum,
                                        java.util.Set<String> oxirsHitRuleNames,
                                        java.util.Map<String, String> ruleIdToDisplayName) {
        java.util.Map<String, String> jenaNameToDisplay = new java.util.HashMap<>();
        java.util.Map<String, RuleProfile> jenaNameToProfile = new java.util.HashMap<>();
        for (RuleProfile p : fcProfiles) {
            String jenaName = jenaSafeRuleName(p.getRuleId());
            jenaNameToDisplay.put(jenaName, ruleDisplayName(p));
            jenaNameToProfile.put(jenaName, p);
        }
        Model out = ModelFactory.createDefaultModel();
        for (Rule r : fcJenaRules) {
            if (!isSelfJoinRule(r) || !ruleHasBuiltin(r)) continue;
            // OxiRS 本块已命中（新推断或 already-known）：该规则已完整求值，SPARQL 再跑只会重复。
            if (oxirsHitRuleNames != null
                    && (oxirsHitRuleNames.contains(r.getName())
                        || oxirsHitRuleNames.contains(jenaNameToDisplay.get(r.getName())))) {
                continue;
            }
            // Jena 规则转换会丢弃它不支持的 builtin（swrlx 日期时间、聚合 sum/count、部分字符串等）。
            // 用这种残缺规则做 SPARQL 求值会丢约束/丢结果变量（日期约束消失 → 结果过宽；聚合结果变量
            // 未绑定 → 恒空），必须跳过，交由 OxiRS 原生求值。
            if (hasSparqlUnsafeBuiltin(baseModel, jenaNameToProfile.get(r.getName()))) {
                log.debug("[Jena-SWRL] 跳过自连接规则「{}」的 SPARQL 兜底（含 Jena 不支持的 builtin，交 OxiRS）",
                        jenaNameToDisplay.getOrDefault(r.getName(), r.getName()));
                continue;
            }
            Model sj = evaluateSelfJoinRuleViaSparql(r, baseModel);
            if (sj == null || sj.isEmpty()) continue;
            filterInvalidInferredTriples(sj, baseModel, knownObjProps, knownDataProps);
            out.add(sj);
            String disp = jenaNameToDisplay.getOrDefault(r.getName(), r.getName());
            if (ruleIdToDisplayName != null) {
                RuleProfile prof = jenaNameToProfile.get(r.getName());
                if (prof != null) {
                    String mapped = ruleIdToDisplayName.get(prof.getRuleId());
                    if (mapped != null && !mapped.isBlank()) disp = mapped;
                }
            }
            if (perRuleAccum != null) {
                perRuleAccum.computeIfAbsent(disp, k -> ModelFactory.createDefaultModel()).add(sj);
            }
            log.info("[Jena-SWRL] 自连接+builtin 规则 SPARQL 求值「{}」: {} 条推断", disp, sj.size());
        }
        return out;
    }

    /**
     * 收集 OxiRS 本次响应中「已命中」的规则名（有新增推断或 already-known）。
     * <p>同时写入 Jena 安全名（由 ruleId 派生）与 OxiRS 返回的 ruleName，兼容服务端是否回填 ruleId。</p>
     */
    private void collectOxiRsHitRuleNames(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                                          java.util.Set<String> out) {
        if (resp == null || out == null || resp.getPerRuleInferredCount() == 0) return;
        for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
            if (rit.getInferredTriplesCount() <= 0 && rit.getAlreadyKnownCount() <= 0) continue;
            String id = rit.getRuleId();
            if (id != null && !id.isBlank()) out.add(jenaSafeRuleName(id));
            String name = rit.getRuleName();
            if (name != null && !name.isBlank()) out.add(name);
        }
    }

    /** Jena 兜底（OxiRS 不可用）下，对 normal 规则逐条短超时重跑，把每条的新推断并入 perRuleAccum。
     *  <p>Jena FC 不返回 per-rule 结果，只能逐条重跑归属；复用 jenaFcExecutor + jenaFcTimeoutSec 硬超时，
     *  与 ProvenanceService 归因口径一致。上游已排除自引用/自连接+builtin 规则，这里不会触发组合爆炸。
     *  baseModel 此时尚未被 jenaNew1 污染（Jena FC 只读不写回），故无需额外快照。</p> */
    private void attributeJenaFallbackHits(java.util.List<Rule> normalRules,
                                           java.util.List<RuleProfile> fcProfiles,
                                           Model baseModel,
                                           java.util.Set<String> knownObjProps, java.util.Set<String> knownDataProps,
                                           java.util.Map<String, Model> perRuleAccum) {
        if (normalRules == null || normalRules.isEmpty() || perRuleAccum == null) return;
        java.util.Map<String, String> jenaNameToDisplay = new java.util.HashMap<>();
        for (RuleProfile p : fcProfiles) {
            jenaNameToDisplay.put(jenaSafeRuleName(p.getRuleId()), ruleDisplayName(p));
        }
        for (Rule r : normalRules) {
            try {
                GenericRuleReasoner reasoner = new GenericRuleReasoner(java.util.Collections.singletonList(r));
                reasoner.setMode(GenericRuleReasoner.FORWARD);
                InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
                Future<Void> f = jenaFcExecutor.submit(() -> {
                    infModel.prepare();
                    return null;
                });
                try {
                    f.get(jenaFcTimeoutSec, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    log.warn("[Jena-SWRL] Jena 兜底逐规则归属超时（{}s）: {}", jenaFcTimeoutSec, r.getName());
                    f.cancel(true);
                    continue;
                } catch (ExecutionException e) {
                    f.cancel(true);
                    continue;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    f.cancel(true);
                    continue;
                }
                if (f.isCancelled()) continue;
                Model delta = infModel.difference(baseModel);
                if (delta.isEmpty()) continue;
                filterInvalidInferredTriples(delta, baseModel, knownObjProps, knownDataProps);
                String disp = jenaNameToDisplay.getOrDefault(r.getName(), r.getName());
                perRuleAccum.computeIfAbsent(disp, k -> ModelFactory.createDefaultModel()).add(delta);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] Jena 兜底逐规则归属失败: {} - {}", r.getName(), e.getMessage());
            }
        }
    }

    /** 流式结果一次性写回：清除所有 head 旧值（含杂散实例），写入结果集的最终 head 值与非 head 推断。 */
    private int writeStreamingResults(String tenantId, String ontologyId, Model schemaModel,
                                      java.util.List<Rule> fcJenaRules, java.util.Set<String> allCompHeadProps,
                                      java.util.Set<String> knownObjProps, java.util.Set<String> knownDataProps,
                                      Model resultModel, boolean singleRule) {
        // 规则 builtin（dateAdd/now 等）可能产出非法词法 → 写回前按装载口径规范化（写锁外完成，避免持锁读配置）
        sanitizeLiteralsForLoad(resultModel);
        return tenantManager.inWrite(tenantId, ds -> {
            Model namedModel = ds.getNamedModel(ontologyId);
            int written = 0;
            for (String headPropUri : allCompHeadProps) {
                Property headProp = ResourceFactory.createProperty(headPropUri);
                // 守卫：该 head 属性在 resultModel 中无任何真实推断（规则未命中或被 max_bindings 守卫跳过）时，
                // 跳过「清除旧值 + 写回」，避免用默认值覆盖/抹掉 TDB2 已有数据。
                if (!resultModel.contains(null, headProp, (RDFNode) null)) {
                    continue;
                }
                boolean isHeadObjProp = isObjectProperty(headPropUri, schemaModel, knownObjProps);
                java.util.Set<Resource> targetInstances = new java.util.LinkedHashSet<>();
                for (Rule rule : fcJenaRules) {
                    if (!extractPropertyRefs(rule, true).contains(headPropUri)) continue;
                    for (String targetClassUri : extractAllTargetClassesFromRule(rule, schemaModel)) {
                        Resource targetType = ResourceFactory.createResource(targetClassUri);
                        ResIterator tgtIt = namedModel.listResourcesWithProperty(RDF.type, targetType);
                        while (tgtIt.hasNext()) targetInstances.add(tgtIt.nextResource());
                        tgtIt.close();
                    }
                }
                if (targetInstances.isEmpty()) {
                    log.warn("[Jena-SWRL] 流式写回：属性 {} 目标类集合为空，跳过 stray 抹除与写入", headPropUri);
                    continue;
                }
                // 单条规则执行：只动「本规则实际推断出的实例」，保留其它规则在相同 head 属性上的既有结果，
                // 否则整表清空会把其它规则/断言（如 A/B/C/D/E 共用 hasGrade）的数据覆盖丢失。
                java.util.Set<Resource> allInstances;
                if (singleRule) {
                    allInstances = new java.util.LinkedHashSet<>();
                    StmtIterator infIt = resultModel.listStatements(null, headProp, (RDFNode) null);
                    while (infIt.hasNext()) allInstances.add(infIt.nextStatement().getSubject());
                    infIt.close();
                } else {
                    // 清除所有旧值（目标 + 杂散）
                    allInstances = new java.util.LinkedHashSet<>(targetInstances);
                    StmtIterator strayIt = namedModel.listStatements(null, headProp, (RDFNode) null);
                    while (strayIt.hasNext()) allInstances.add(strayIt.nextStatement().getSubject());
                    strayIt.close();
                }
                for (Resource inst : allInstances) {
                    namedModel.removeAll(inst, headProp, null);
                }
                // 写入结果集的最终值：单条规则写命中实例（=allInstances），全量写目标类实例（stray 只删不写）；
                // 对象属性只写 URI、数据属性只写字面量。
                // ★ 兜底：全量模式下额外并入 resultModel 里真实推断出的主语。目标类推断失败
                //   （head 主语无 ClassAtom + domain 为 union/缺失）时，旧逻辑只遍历 targetInstances，
                //   会把已经推出的三元组静默丢弃（台区日线损 inputPower 即此问题）。
                java.util.Set<Resource> writeInstances = new java.util.LinkedHashSet<>();
                if (singleRule) {
                    writeInstances.addAll(allInstances);
                } else {
                    writeInstances.addAll(targetInstances);
                    StmtIterator infSubjIt = resultModel.listStatements(null, headProp, (RDFNode) null);
                    try {
                        while (infSubjIt.hasNext()) {
                            writeInstances.add(infSubjIt.nextStatement().getSubject());
                        }
                    } finally {
                        infSubjIt.close();
                    }
                }
                for (Resource inst : writeInstances) {
                    StmtIterator rit = resultModel.listStatements(inst, headProp, (RDFNode) null);
                    while (rit.hasNext()) {
                        Statement s = rit.nextStatement();
                        boolean isLiteral = s.getObject().isLiteral();
                        if (isHeadObjProp && isLiteral) continue;
                        if (!isHeadObjProp && !isLiteral) continue;
                        namedModel.add(s);
                        written++;
                    }
                    rit.close();
                }
            }
            // 非 head 推断
            Model inferredNonHead = ModelFactory.createDefaultModel();
            StmtIterator infIt = resultModel.listStatements();
            while (infIt.hasNext()) {
                Statement stmt = infIt.nextStatement();
                if (!allCompHeadProps.contains(stmt.getPredicate().getURI())) inferredNonHead.add(stmt);
            }
            infIt.close();
            filterInvalidInferredTriples(inferredNonHead, schemaModel, knownObjProps, knownDataProps);
            namedModel.add(inferredNonHead);
            written += (int) inferredNonHead.size();
            return written;
        }, deleteWriteTimeout());
    }

    /** union-find：迭代式路径压缩查找分量根（避免深链递归爆栈）。 */
    private static String ufFind(java.util.Map<String, String> parent, String x) {
        String root = x;
        while (true) {
            String p = parent.get(root);
            if (p == null || p.equals(root)) break;
            root = p;
        }
        // 二次遍历做路径压缩，摊平链
        String cur = x;
        while (true) {
            String p = parent.get(cur);
            if (p == null || p.equals(cur)) break;
            parent.put(cur, root);
            cur = p;
        }
        return root;
    }

    /** union-find：按 rank 合并，保证树深 O(log n)。 */
    private static void ufUnion(java.util.Map<String, String> parent, java.util.Map<String, Integer> rank,
                                String a, String b) {
        String ra = ufFind(parent, a);
        String rb = ufFind(parent, b);
        if (ra.equals(rb)) return;
        int raRank = rank.getOrDefault(ra, 0);
        int rbRank = rank.getOrDefault(rb, 0);
        if (raRank < rbRank) {
            parent.put(ra, rb);
        } else if (raRank > rbRank) {
            parent.put(rb, ra);
        } else {
            parent.put(rb, ra);
            rank.put(ra, raRank + 1);
        }
    }

    /** Jena 规则 parser 生成的变量 Node.getName() 可能带前导 '?'（如 "?x"），SPARQL 变量名须去掉，
     *  否则 "?" + name 会拼成 "??x" 导致 QueryFactory 解析失败。 */
    private static String ruleVarName(Node n) {
        String name = n.getName();
        if (name != null && (name.startsWith("?") || name.startsWith("$"))) {
            return name.substring(1);
        }
        return name;
    }

    /** 从 Jena 规则原子取 s/p/o。Rulesys 解析出的 body/head 原子是 {@link org.apache.jena.reasoner.TriplePattern}
     *  （实现 ClauseEntry），并非 {@link Triple}；不要只用 {@code instanceof Triple} 判断，
     *  否则规则体被整体当成空（历史自连接检测即因此恒 false）。 */
    private static Node[] ruleAtomNodes(Object clause) {
        if (clause instanceof Triple) {
            Triple t = (Triple) clause;
            return new Node[]{t.getSubject(), t.getPredicate(), t.getObject()};
        }
        if (clause instanceof org.apache.jena.reasoner.TriplePattern) {
            org.apache.jena.reasoner.TriplePattern t = (org.apache.jena.reasoner.TriplePattern) clause;
            return new Node[]{t.getSubject(), t.getPredicate(), t.getObject()};
        }
        return null;
    }

    /**
     * 数据属性 join 规格：谓词 → 「参与该 join 的主体类集合」列表（每条规则一组；空集表示该规则未声明类，通配）。
     * <p>仅按谓词+值做全局 union 会把所有带有相同 areaCode/dataTime 的主体（跨类、跨规则）并成一个巨大分量
     * （实测 168k 主体 / 2.37M 三元组），进而被单块预算硬切、跨块 join 再次断裂。带上类约束后，
     * 只有同一规则里真正参与 join 的类实例才会被合并，分量回到规则粒度。</p>
     */
    static final class DataJoinSpec {
        final java.util.Map<String, java.util.List<java.util.Set<String>>> predClassSets =
                new java.util.LinkedHashMap<>();

        java.util.Set<String> predicates() {
            return predClassSets.keySet();
        }

        boolean isEmpty() {
            return predClassSets.isEmpty();
        }
    }

    /**
     * 提取数据属性 join 规格。跨主体 join 指：同一数据属性谓词、同一对象变量被两个及以上不同主体变量共享，
     * 同时记录这些主体变量在规则 body 中的 ClassAtom 类（用于把合并限制在同类/同规则范围内）。
     */
    static DataJoinSpec extractDataJoinSpec(java.util.Collection<Rule> rules, Model schemaModel,
                                            java.util.Set<String> knownObjProps) {
        DataJoinSpec spec = new DataJoinSpec();
        if (rules == null) return spec;
        for (Rule rule : rules) {
            if (rule == null) continue;
            // 变量 → 类（规则 body 的 ClassAtom）
            java.util.Map<String, String> varClass = new java.util.LinkedHashMap<>();
            for (Object clause : rule.getBody()) {
                Node[] spo = ruleAtomNodes(clause);
                if (spo == null) continue;
                if (!spo[1].isURI() || !RDF.type.getURI().equals(spo[1].getURI())) continue;
                if (!spo[0].isVariable() || !spo[2].isURI()) continue;
                varClass.put(ruleVarName(spo[0]), spo[2].getURI());
            }
            // 对象变量 → (数据属性谓词 → 使用该谓词的主体变量集合)
            java.util.Map<String, java.util.Map<String, java.util.Set<String>>> objVarPreds =
                    new java.util.LinkedHashMap<>();
            for (Object clause : rule.getBody()) {
                Node[] spo = ruleAtomNodes(clause);
                if (spo == null) continue;
                Node s = spo[0], p = spo[1], o = spo[2];
                if (!s.isVariable() || !o.isVariable()) continue;
                if (!p.isURI()) continue;
                String pred = p.getURI();
                if (RDF.type.getURI().equals(pred)) continue;
                if (isObjectProperty(pred, schemaModel, knownObjProps)) continue;
                objVarPreds.computeIfAbsent(ruleVarName(o), k -> new java.util.LinkedHashMap<>())
                        .computeIfAbsent(pred, k -> new java.util.LinkedHashSet<>())
                        .add(ruleVarName(s));
            }
            for (java.util.Map<String, java.util.Set<String>> byPred : objVarPreds.values()) {
                for (java.util.Map.Entry<String, java.util.Set<String>> e : byPred.entrySet()) {
                    if (e.getValue().size() < 2) continue;
                    java.util.Set<String> classes = new java.util.LinkedHashSet<>();
                    for (String v : e.getValue()) {
                        String c = varClass.get(v);
                        if (c != null) classes.add(c);
                    }
                    java.util.List<java.util.Set<String>> list = spec.predClassSets
                            .computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>());
                    if (!list.contains(classes)) list.add(classes);
                }
            }
        }
        return spec;
    }

    /** 兼容入口：只要 join 谓词集合（日志/单测用）。 */
    static java.util.Set<String> extractDataJoinProps(java.util.Collection<Rule> rules, Model schemaModel,
                                                      java.util.Set<String> knownObjProps) {
        return extractDataJoinSpec(rules, schemaModel, knownObjProps).predicates();
    }

    /** 把 join 规格按 TBox 展开：谓词加子属性/等价属性，类集合加子类/等价类。 */
    private DataJoinSpec expandDataJoinSpec(DataJoinSpec spec, Model schemaModel) {
        if (spec == null || schemaModel == null || spec.isEmpty()) return spec;
        DataJoinSpec expanded = new DataJoinSpec();
        for (java.util.Map.Entry<String, java.util.List<java.util.Set<String>>> e : spec.predClassSets.entrySet()) {
            java.util.Set<String> preds = expandRulePropsWithTbox(java.util.Set.of(e.getKey()), schemaModel);
            for (String p : preds) {
                java.util.List<java.util.Set<String>> list = expanded.predClassSets
                        .computeIfAbsent(p, k -> new java.util.ArrayList<>());
                for (java.util.Set<String> cls : e.getValue()) {
                    java.util.Set<String> ex = cls.isEmpty()
                            ? cls : expandTargetClassesWithTbox(cls, schemaModel);
                    if (!list.contains(ex)) list.add(ex);
                }
            }
        }
        return expanded;
    }

    /** 旧 Set 入口 → 无类约束的通配规格（保持原有行为）。 */
    private static DataJoinSpec wildcardJoinSpec(java.util.Set<String> joinProps) {
        DataJoinSpec spec = new DataJoinSpec();
        if (joinProps != null) {
            for (String p : joinProps) {
                spec.predClassSets.computeIfAbsent(p, k -> new java.util.ArrayList<>())
                        .add(java.util.Collections.emptySet());
            }
        }
        return spec;
    }

    /** 把投影实例按 body 对象属性做 union-find 连通分量分组（供流式分块复用，也供单测直接验证分块正确性）。
     *  返回 root -> 实例列表 的映射；孤立实例（size==1）由调用方自行归入 globalContext。 */
    static java.util.Map<String, java.util.List<String>> buildProjectionComponents(
            Model tdb2Model, java.util.Set<String> projectedInstanceUris, java.util.Set<String> bodyObjProps) {
        return buildProjectionComponents(tdb2Model, projectedInstanceUris, bodyObjProps, (DataJoinSpec) null);
    }

    static java.util.Map<String, java.util.List<String>> buildProjectionComponents(
            Model tdb2Model, java.util.Set<String> projectedInstanceUris, java.util.Set<String> bodyObjProps,
            java.util.Set<String> joinDataProps) {
        return buildProjectionComponents(tdb2Model, projectedInstanceUris, bodyObjProps,
                wildcardJoinSpec(joinDataProps));
    }

    static java.util.Map<String, java.util.List<String>> buildProjectionComponents(
            Model tdb2Model, java.util.Set<String> projectedInstanceUris, java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec) {
        return buildProjectionComponents(tdb2Model, projectedInstanceUris, bodyObjProps, joinSpec,
                null, null, null);
    }

    /**
     * 同上，顺带收集投影主体的「日期键」（同一 (谓词,值) 扫描里完成，不额外全图扫描），
     * 供流式分块在分量超预算时按日期排序/分区。
     *
     * @param dayBySubjectOut 输出：主体 → YYYY-MM-DD（同主体多日期取最早）；null 不收集
     * @param dateKeyProps    日期键谓词 URI 集合（调用方按 relevantProps ∪ 本地名匹配预计算）；null 不收集
     * @param multiDayOut     输出：主体 → 其全部日期集合（仅多日期主体写入）；null 不收集
     */
    static java.util.Map<String, java.util.List<String>> buildProjectionComponents(
            Model tdb2Model, java.util.Set<String> projectedInstanceUris, java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec, java.util.Map<String, String> dayBySubjectOut,
            java.util.Set<String> dateKeyProps, java.util.Map<String, java.util.Set<String>> multiDayOut) {
        return buildProjectionComponents(tdb2Model, projectedInstanceUris, bodyObjProps, joinSpec,
                dayBySubjectOut, dateKeyProps, multiDayOut, null, null);
    }

    /**
     * 同上，顺带统计每个投影主体的投影三元组数/精确线上字节数（同一遍扫描完成）。
     * <p>供流式分块判断「整个分量放进单块也不超预算」时跳过日期分区，避免按天硬拆导致
     * 跨块数据 join / 自连接配对丢失。</p>
     *
     * @param projectedPropUrisOut    参与投影的谓词 URI 集合（含 rdf:type）；为 null 不统计
     * @param subjectProjectedSizeOut 输出：主体 → [三元组数, 线上字节数]；为 null 不统计
     */
    static java.util.Map<String, java.util.List<String>> buildProjectionComponents(
            Model tdb2Model, java.util.Set<String> projectedInstanceUris, java.util.Set<String> bodyObjProps,
            DataJoinSpec joinSpec, java.util.Map<String, String> dayBySubjectOut,
            java.util.Set<String> dateKeyProps, java.util.Map<String, java.util.Set<String>> multiDayOut,
            java.util.Set<String> projectedPropUrisOut,
            java.util.Map<String, long[]> subjectProjectedSizeOut) {
        java.util.Map<String, String> ufParent = new java.util.HashMap<>();
        java.util.Map<String, Integer> ufRank = new java.util.HashMap<>();
        for (String u : projectedInstanceUris) if (u != null) ufParent.put(u, u);
        // 投影主体的 rdf:type（用于把数据 join 合并限制在规则声明的类集合内，避免跨类过度合并）。
        // 无数据 join 规格时不需要 typeMap。按投影主体逐个走 SPO 索引取 rdf:type，不再全图扫描。
        java.util.Map<String, java.util.Set<String>> typeMap = java.util.Collections.emptyMap();
        if (joinSpec != null && !joinSpec.isEmpty()) {
            typeMap = new java.util.HashMap<>();
            for (String subj : ufParent.keySet()) {
                StmtIterator typeIt = tdb2Model.listStatements(
                        ResourceFactory.createResource(subj), RDF.type, (RDFNode) null);
                try {
                    while (typeIt.hasNext()) {
                        Statement st = typeIt.next();
                        if (!st.getObject().isURIResource()) continue;
                        typeMap.computeIfAbsent(subj, k -> new java.util.HashSet<>())
                                .add(st.getObject().asResource().getURI());
                    }
                } finally {
                    typeIt.close();
                }
            }
        }
        // 数据 join 值 → 首个主体。key 含规则组下标，避免不同规则/不同类集合之间交叉合并。
        java.util.Map<String, String> firstSubjectByValue = new java.util.HashMap<>();
        // 只读投影主体（ufParent 的 key）的出边，不再全图 listStatements：
        // 235M 库上这一遍全扫是流式物化的主要预耗时，而投影主体数有上限（≤4×maxMat）。
        for (String subj : ufParent.keySet()) {
            StmtIterator edgeIt = tdb2Model.listStatements(ResourceFactory.createResource(subj), null, (RDFNode) null);
            try {
                while (edgeIt.hasNext()) {
                    Statement s = edgeIt.next();
                    String predUri = s.getPredicate().getURI();
                // 顺带统计投影体积（同一扫描完成），供判断「整分量是否可单块推理」。
                if (subjectProjectedSizeOut != null && predUri != null
                        && (RDF.type.getURI().equals(predUri)
                            || (projectedPropUrisOut != null && projectedPropUrisOut.contains(predUri)))) {
                    long[] sz = subjectProjectedSizeOut.computeIfAbsent(subj, k -> new long[2]);
                    sz[0]++;
                    sz[1] += grpcTripleWireBytes(s);
                }
                // 顺带收集日期键（同一扫描完成，不额外扫全图；dateKeyProps 已预过滤，逐条只做集合判断）。
                if (dayBySubjectOut != null && predUri != null && s.getObject().isLiteral()
                        && dateKeyProps != null && dateKeyProps.contains(predUri)) {
                    String day = dayKeyOf(s.getObject().asLiteral().getLexicalForm());
                    if (day != null) {
                        String prev = dayBySubjectOut.get(subj);
                        if (prev == null) {
                            dayBySubjectOut.put(subj, day);
                        } else if (!prev.equals(day)) {
                            if (multiDayOut != null) {
                                java.util.Set<String> days = multiDayOut
                                        .computeIfAbsent(subj, k -> new java.util.HashSet<>());
                                days.add(prev);
                                days.add(day);
                            }
                            if (day.compareTo(prev) < 0) {
                                dayBySubjectOut.put(subj, day);   // 主日期取最早
                            }
                        }
                    }
                }
                if (joinSpec != null && predUri != null && s.getObject().isLiteral()) {
                    java.util.List<java.util.Set<String>> classSets = joinSpec.predClassSets.get(predUri);
                    if (classSets != null) {
                        String value = s.getObject().asLiteral().getLexicalForm();
                        java.util.Set<String> types = typeMap.get(subj);
                        for (int i = 0; i < classSets.size(); i++) {
                            java.util.Set<String> cls = classSets.get(i);
                            // 无显式 rdf:type 的主体按通配处理；有类型但与规则类集合不相交才排除。
                            if (!cls.isEmpty()
                                    && types != null && java.util.Collections.disjoint(types, cls)) {
                                continue;
                            }
                            String first = firstSubjectByValue.putIfAbsent(
                                    predUri + '\u0000' + i + '\u0000' + value, subj);
                            if (first != null && !first.equals(subj)) {
                                ufUnion(ufParent, ufRank, first, subj);
                            }
                        }
                        continue;
                    }
                }
                if (bodyObjProps == null || !bodyObjProps.contains(predUri)) continue;
                if (!s.getObject().isURIResource()) continue;
                String obj = s.getObject().asResource().getURI();
                if (!ufParent.containsKey(obj)) continue;              // 非投影主体
                ufUnion(ufParent, ufRank, subj, obj);
                }
            } finally {
                edgeIt.close();
            }
        }
        java.util.Map<String, java.util.List<String>> components = new java.util.LinkedHashMap<>();
        for (String u : projectedInstanceUris) {
            if (u == null) continue;
            components.computeIfAbsent(ufFind(ufParent, u), k -> new java.util.ArrayList<>()).add(u);
        }
        return components;
    }

    /** 读取给定主体的投影三元组（rdf:type + relevantProps），返回新 Model（用于连通分量分块的全局上下文/分量）。 */
    private Model readProjectedTriples(Model tdb2Model, RuleRelevantProjection proj, java.util.Collection<String> subjects) {
        Model out = ModelFactory.createDefaultModel();
        if (subjects == null || subjects.isEmpty()) return out;
        for (String subj : subjects) {
            if (subj == null) continue;
            StmtIterator sit = tdb2Model.listStatements(ResourceFactory.createResource(subj), null, (RDFNode) null);
            try {
                while (sit.hasNext()) {
                    Statement s = sit.next();
                    String pred = s.getPredicate().getURI();
                    if (RDF.type.getURI().equals(pred) || proj.relevantProps.contains(s.getPredicate())) {
                        out.add(s);
                    }
                }
            } finally {
                sit.close();
            }
        }
        return out;
    }

    /** 把一个 Model 拆成两半：优先按 subject 拆（保持 subject 原子）；单 subject（胖 subject）时按三元组拆。 */
    private Model[] splitModelBySubjects(Model m) {
        java.util.Set<Resource> subjects = new java.util.LinkedHashSet<>();
        ResIterator it = m.listSubjects();
        try {
            while (it.hasNext()) subjects.add(it.nextResource());
        } finally {
            it.close();
        }
        if (subjects.size() <= 1) {
            return splitModelByTriples(m);
        }
        Model half1 = ModelFactory.createDefaultModel();
        Model half2 = ModelFactory.createDefaultModel();
        int i = 0;
        for (Resource s : subjects) {
            StmtIterator sit = m.listStatements(s, null, (RDFNode) null);
            Model target = (i++ % 2 == 0) ? half1 : half2;
            try {
                while (sit.hasNext()) target.add(sit.next());
            } finally {
                sit.close();
            }
        }
        return new Model[]{half1, half2};
    }

    /** 把一个 Model 按三元组交替拆成两半（胖 subject 无处可拆时兜底）。 */
    private Model[] splitModelByTriples(Model m) {
        Model half1 = ModelFactory.createDefaultModel();
        Model half2 = ModelFactory.createDefaultModel();
        int i = 0;
        StmtIterator it = m.listStatements();
        try {
            while (it.hasNext()) {
                (i++ % 2 == 0 ? half1 : half2).add(it.next());
            }
        } finally {
            it.close();
        }
        return new Model[]{half1, half2};
    }

    /**
     * 流式分块 SWRL 物化（超大实例库路径）：不把规则相关 ABox 全量抽进内存，而是单遍流式扫描全库、
     * 按 subject 归组分块（每块 ≤ maxTriplesPerBatch），逐块 FC 推理，结果累积到小结果集后一次性写回。
     * 内存 O(块大小 + 结果集)，与规则相关投影总规模解耦，避免「调上限追数据」。
     */
    private long materializeSwrlRulesStreaming(String tenantId, String ontologyId,
                                               RuleRelevantProjection proj, BiConsumer<String, String> logSink,
                                               java.util.Set<String> fcRuleUris, java.util.Map<String, Integer> ruleHits,
                                               java.util.Map<String, String> ruleIdToLabel) {
        long start = System.currentTimeMillis();
        // 流式块上限取 effectiveMaxTriplesPerBatch（而非 maxMat）：OxiRS 单次 gRPC 请求受服务端
        // max_base_triples 与 1GB frame 双重限制。此外长字面量下按条数切块仍可能超 1GB，
        // 故块上限受「三元组数 + 精确序列化字节数（effectiveBlockByteBudget）」双约束，保证每块单发不超限。
        long blockLimit = effectiveMaxTriplesPerBatch();
        long blockByteBudget = effectiveBlockByteBudget();
        log.info("[Jena-SWRL] 流式分块 SWRL 物化开始: ontologyId={}, 块上限={} 条 / {}MB (serverMaxMsgBytes={}, maxBlockBytes={}, serverMaxTriples={})",
                ontologyId, blockLimit, blockByteBudget / (1024 * 1024),
                oxirsClient != null ? oxirsClient.serverMaxMessageBytes() : 0,
                maxBlockBytes,
                oxirsClient != null ? oxirsClient.serverMaxBaseTriples() : 0);
        if (logSink != null) logSink.accept("info", "[SWRL] 流式物化开始（超大库分块）: 块上限 "
                + blockLimit + " 条 / " + (blockByteBudget / (1024 * 1024)) + "MB");
        updateSwrlSubProgress(ontologyId, 62, "流式分块物化");
        Model schemaModel = proj.schemaModel;
        Map<String, Rule> ruleByUri = proj.ruleByUri;
        SwrlRuleClassifier.ClassificationResult classification = proj.classification;

        java.util.Set<String> fcRuleIds = classification.getFcRules().stream()
                .map(RuleProfile::getRuleId).collect(Collectors.toSet());
        // null = 全量；非 null（含空集）= 只物化该子集（空集即不物化任何 FC）
        if (fcRuleUris != null) {
            fcRuleIds = fcRuleIds.stream().filter(fcRuleUris::contains).collect(Collectors.toSet());
        }
        java.util.List<Rule> fcJenaRules = new java.util.ArrayList<>();
        for (Map.Entry<String, Rule> e : ruleByUri.entrySet()) {
            if (fcRuleIds.contains(e.getKey())) fcJenaRules.add(e.getValue());
        }
        // ★ 勾选规则执行：OxiRS 前向链只喂选中的 FC 规则（与 fcJenaRules 同口径），
        //   否则 convertProfilesToGrpcRules(proj.classification.getFcRules()) 会把全量 FC 规则发给 OxiRS。
        final java.util.Set<String> selectedFcRuleIds = fcRuleIds;
        java.util.List<RuleProfile> fcProfiles = classification.getFcRules().stream()
                .filter(p -> selectedFcRuleIds.contains(p.getRuleId()))
                .collect(Collectors.toList());
        // ★ 与全量路径一致：打印规则分类 + 本次执行的 FC 规则名称，便于定位
        if (logSink != null) {
            logSink.accept("info", "[SWRL] 规则分类: " + classification.getFcRules().size() + " FC + "
                    + classification.getBcRules().size() + " BC");
            logSink.accept("info", "[SWRL] FC 规则: " + fcJenaRules.size() + " / " + ruleByUri.size() + " 条");
            for (RuleProfile p : fcProfiles) {
                // 标注规则类型，便于一眼判断「这条规则为什么 0 命中」：自连接+builtin 走 SPARQL hash join，非 OxiRS 前向链。
                String annot = (p.isSelfJoin() && p.hasBuiltin())
                        ? "（自连接+builtin → SPARQL hash join 求值）"
                        : (p.isSelfJoin() ? "（自连接）" : "");
                logSink.accept("info", "[SWRL] 执行规则「" + ruleDisplayName(p) + "」" + annot);
            }
        }
        // ★ 先重建 BC 索引（与有无 FC 规则无关）；无 FC 规则（全 BC / 空子集）时也要注册 BC，
        //   不能像以前那样提前 return 0 导致超大库全 BC 时 BC 规则不注册、查询拦截失效。
        buildBcPredicateIndex(ontologyId, classification);
        if (fcJenaRules.isEmpty()) {
            registerBcRulesToOxirs(tenantId, ontologyId, classification, schemaModel);
            return 0;
        }

        java.util.Set<String> knownObjProps = getKnownObjectProperties(schemaModel);
        java.util.Set<String> knownDataProps = getKnownDatatypeProperties(schemaModel);
        // 规则文本/聚合标记只依赖 schema（不随块变化），入口预计算一次，避免每个块重复
        // buildJenaRuleFromProfile + detectAggregate（超大库数百块时收益线性）。
        java.util.List<com.ontomind.oxirs.grpc.Rule> precomputedGrpcRules =
                (oxirsClient != null && oxirsClient.isEnabled())
                        ? grpcRulesForOxiRS(fcProfiles, schemaModel)
                        : java.util.Collections.emptyList();
        // TBox 公理解析同样只依赖 schema（交集/限制/属性链/domain/range/sameAs…），
        // 入口解析一次，每个块只做闭包应用；闭包缓存也随解析结果跨块复用。
        TboxSchema tboxSchema = parseTboxSchema(schemaModel);
        // 规则派生信息（head/body 属性、目标类、聚合 body 属性）同样只依赖规则文本+schema，跨块复用。
        RuleDerivedCache ruleDerivedCache = new RuleDerivedCache(schemaModel);

        java.util.Set<String> allCompHeadProps = new java.util.LinkedHashSet<>();
        for (Rule r : fcJenaRules) allCompHeadProps.addAll(extractPropertyRefs(r, true));
        // 自连接+builtin 规则中，含聚合/日期等 SPARQL 兜底无法表达 builtin 的会跳过 Java 侧求值，
        // 只能由 OxiRS 求值 → 0 命中时提示要区分这两种根因，避免误报「SPARQL 求值无匹配」。
        java.util.Set<String> selfJoinSparqlSkipped = new java.util.HashSet<>();
        for (RuleProfile p : fcProfiles) {
            if (p.isSelfJoin() && p.hasBuiltin() && hasSparqlUnsafeBuiltin(schemaModel, p)) {
                selfJoinSparqlSkipped.add(ruleDisplayName(p));
            }
        }

        // 规则优先级（字符串 head 去重用）
        java.util.Map<String, Integer> ruleOrder = new java.util.LinkedHashMap<>();
        for (int i = 0; i < fcJenaRules.size(); i++) {
            String ruleStr = fcJenaRules.get(i).toString();
            int rArrow = ruleStr.indexOf(" -> ");
            String headText = rArrow > 0 ? ruleStr.substring(rArrow + 4) : ruleStr;
            for (String headPropUri : allCompHeadProps) {
                java.util.regex.Matcher hm = java.util.regex.Pattern.compile(
                        "<" + java.util.regex.Pattern.quote(headPropUri) + ">\\s+([^)]+)\\)").matcher(headText);
                if (hm.find()) {
                    String rawVal = hm.group(1).trim();
                    String lexical = rawVal.replaceAll("^['\"]|['\"]$", "");
                    ruleOrder.putIfAbsent(headPropUri + "|" + lexical, i);
                }
            }
        }

        // 全局 head 默认值预扫描（所有块共享，避免分块后各自推导不一致）。
        // 单条规则执行不注入默认值（见 runFcOnBlock step 0），跳过全库预扫描避免大库无谓开销。
        java.util.Map<String, Literal> headDefaults = Collections.emptyMap();
        if (fcRuleUris == null && !allCompHeadProps.isEmpty()) {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            tdb2Dataset.begin(ReadWrite.READ);
            try {
                headDefaults = computeHeadDefaults(tdb2Dataset.getNamedModel(ontologyId), schemaModel,
                        allCompHeadProps, fcRuleIds, ruleByUri, knownObjProps);
            } finally {
                tdb2Dataset.end();
            }
        }

        // 连通分量分块：跨 subject 的 join 规则（如 失流: User ∧ Reading ∧ Area ∧ Topology）要求相关主体同块；
        // 按 SPO 序切块会把不同类前缀（User_/Reading_/TransformerArea_）的主体拆到不同块导致漏推。
        // 这里按 body 对象属性把主体连成连通分量，同分量同块；孤立主体（如 AbnormalDefinition 全局引用）并入每块共享上下文。
        Model resultModel = ModelFactory.createDefaultModel();
        // 按规则名累积 per-rule 推断（跨块 Jena Model 去重），流式路径在此一次性写溯源图，
        // 使规则浏览「前向推理命中(FC)」列对超大库也正确显示。
        java.util.Map<String, Model> perRuleAccum = new java.util.LinkedHashMap<>();
        // 跨块累积聚合规则的部分聚合结果（count/sum/avg/min/max），流式分块下全库聚合在最后合并写回。
        java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggregateAccum = new java.util.ArrayList<>();
        // 跨块累积「被 max_bindings 守卫跳过」的规则名与引擎实际生效上限，供块日志/逐规则 0 命中提示精确表述。
        java.util.Set<String> guardSkippedRuleNames = new java.util.LinkedHashSet<>();
        // 规则名 → 被守卫跳过的块数。用于「该规则整体有命中、但部分块被跳过 → 可能漏推」的提示。
        java.util.Map<String, Integer> guardSkippedBlocksByName = new java.util.HashMap<>();
        java.util.Set<String> timedOutRuleNamesAcc = new java.util.LinkedHashSet<>();
        long engineMaxBindingsAcc = -1L;
        boolean oxirsAttemptedAcc = false;
        int configuredMaxBindings = resolveOxirsMaxBindingsPerRule();
        int blockCount = 0;
        // 被异常隔离跳过的块数（不影响其余块写回，最终汇总告警）。
        int failedBlocks = 0;
        // OxiRS 超时/超限导致推断缺失的块数（块本身继续走 Jena/跳过，任务不失败，但结果不完整）。
        int oxirsFailedBlocks = 0;
        long totalInferred = 0;
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model tdb2Model = tdb2Dataset.getNamedModel(ontologyId);

            // 规则 body/head 类实例普查 + 维表上下文类识别。
            // 判据：BranchDailyLineLoss 这类「全局有实例但块里 0」的问题，先看这里计数是 0（类IRI/映射）
            // 还是 >0（分块/日期分区把实例甩出日块）。
            java.util.Set<String> bodyClassUris = new java.util.LinkedHashSet<>(proj.bodyClassUris);
            java.util.Set<String> headTargetClasses = new java.util.LinkedHashSet<>();
            for (Rule r : fcJenaRules) {
                headTargetClasses.addAll(extractAllTargetClassesFromRule(r, schemaModel));
            }
            java.util.Set<String> allRuleClasses = new java.util.LinkedHashSet<>(bodyClassUris);
            allRuleClasses.addAll(headTargetClasses);
            java.util.Map<String, Integer> ruleClassCounts = new java.util.LinkedHashMap<>();
            for (String cls : allRuleClasses) {
                ruleClassCounts.put(cls, countClassInstancesUpTo(tdb2Model, cls, 10000));
            }
            log.info("[Jena-SWRL] 规则类实例普查（全局，cap=10000；超过显示 10001）: {}", ruleClassCounts);
            int dimClassMax = resolveDimensionClassMaxInstances();
            long dimCtxMax = resolveDimensionContextMaxBytes();
            java.util.Set<String> dimensionClassUris = new java.util.LinkedHashSet<>();
            if (dimClassMax > 0) {
                for (String cls : bodyClassUris) {
                    if (headTargetClasses.contains(cls)) continue;
                    if (ruleClassCounts.getOrDefault(cls, Integer.MAX_VALUE) <= dimClassMax) {
                        dimensionClassUris.add(cls);
                    }
                }
            }
            // 子类/等价类展开：规则写父类 ClassAtom 时，实例可能只被断言为子类。
            java.util.Set<String> expandedDimClasses = dimensionClassUris.isEmpty()
                    ? java.util.Collections.emptySet()
                    : expandTargetClassesWithTbox(dimensionClassUris, schemaModel);
            // 展开出的 head 目标类（含其子类）不能进维表上下文：它们是聚合/写回目标，
            // 随日块复制会破坏日期分区与聚合 replace 语义。
            if (!expandedDimClasses.isEmpty() && !headTargetClasses.isEmpty()) {
                expandedDimClasses.removeAll(expandTargetClassesWithTbox(headTargetClasses, schemaModel));
            }
            java.util.Set<String> dimensionSubjects = new java.util.LinkedHashSet<>();
            for (String cls : expandedDimClasses) {
                int n = ruleClassCounts.containsKey(cls)
                        ? ruleClassCounts.get(cls)
                        : countClassInstancesUpTo(tdb2Model, cls, Math.max(1, dimClassMax + 1));
                if (n > dimClassMax) continue;
                org.apache.jena.rdf.model.ResIterator diIt = tdb2Model.listResourcesWithProperty(
                        RDF.type, ResourceFactory.createResource(cls));
                try {
                    while (diIt.hasNext()) {
                        String uri = diIt.nextResource().getURI();
                        if (uri != null && proj.projectedInstanceUris.contains(uri)) {
                            dimensionSubjects.add(uri);
                        }
                    }
                } finally {
                    diIt.close();
                }
            }
            log.info("[Jena-SWRL] 维表上下文类(≤{} 实例、非 head 目标) {} 个={}，子类展开 {} 个，实例 {} 个；复制预算 {}MB",
                    dimClassMax, dimensionClassUris.size(), dimensionClassUris,
                    expandedDimClasses.size(), dimensionSubjects.size(),
                    Math.max(0L, dimCtxMax) / (1024 * 1024));

            // 1) union-find：任意对象属性边连接的两端投影主体归入同一分量（兜底放宽：不限于 bodyObjProps，
            //    避免某条 body 对象属性漏进 bodyObjProps 时，相关实例被拆到不同块导致漏推）。
            java.util.Set<String> schemaObjProps = getKnownObjectProperties(schemaModel);
            java.util.Set<String> allObjProps = expandRulePropsWithTbox(getKnownObjectProperties(tdb2Model), tdb2Model);
            // 跨主体数据属性 join（areaCode/meterAssetNo 等）没有对象属性边，必须按字面量值并入同分量，
            // 否则全量/实例化分块时两端被拆开 → 每块 OxiRS 0 bindings（单条规则执行整批发送则有结果）。
            // 带「规则声明的类集合」约束：只合并真正参与该 join 的类实例，避免 areaCode/dataTime 这类
            // 全库共用谓词把所有类的主体串成一个巨大分量（随后被硬切、join 再次断裂）。
            DataJoinSpec joinSpec = expandDataJoinSpec(
                    extractDataJoinSpec(fcJenaRules, schemaModel, schemaObjProps), schemaModel);
            // 同一扫描顺带收集投影主体的日期键，供超预算分量按日期分区（只对需要的分量生效）。
            // dateKeyProps 从投影属性里预过滤，避免逐条三元组做本地名/模式匹配。
            java.util.Map<String, String> dayBySubject = new java.util.HashMap<>();
            java.util.Map<String, java.util.Set<String>> multiDayBySubject = new java.util.HashMap<>();
            java.util.List<String> datePatterns = dateKeyPatterns();
            java.util.Set<String> explicitDateProps = explicitDateProps();
            java.util.Set<String> dateKeyProps = new java.util.HashSet<>();
            for (Property p : proj.relevantProps) {
                if (p == null) continue;
                if (isDateLikePredicate(p.getURI(), datePatterns)
                        || matchesExplicitDateProp(p.getURI(), explicitDateProps)) {
                    dateKeyProps.add(p.getURI());
                }
            }
            // 日期键口径必须可见：配置写错（例如只有 "date" 没有 "time"）会让 dataTime 既不被识别为
            // 日期键（无法按天分区），也不会被 head 重置豁免，症状就是「库里有时序、块里全 0」。
            log.info("[Jena-SWRL] 日期键模式={}，显式日期属性={}，命中投影属性 {} 个",
                    datePatterns, explicitDateProps, dateKeyProps.size());
            java.util.Set<String> projectedPropUris = new java.util.HashSet<>();
            projectedPropUris.add(RDF.type.getURI());
            for (Property p : proj.relevantProps) {
                if (p != null) projectedPropUris.add(p.getURI());
            }
            java.util.Map<String, long[]> subjectProjectedSize = new java.util.HashMap<>();
            java.util.Map<String, java.util.List<String>> components = buildProjectionComponents(
                    tdb2Model, proj.projectedInstanceUris, allObjProps, joinSpec,
                    dayBySubject, dateKeyProps, multiDayBySubject,
                    projectedPropUris, subjectProjectedSize);

            // 2) 按分量根分组；孤立分量（size==1）作为全局上下文并入每块，其余分量各自成块
            java.util.List<String> globalContext = new java.util.ArrayList<>();
            java.util.List<java.util.List<String>> regularComponents = new java.util.ArrayList<>();
            for (java.util.List<String> comp : components.values()) {
                if (comp.size() == 1) globalContext.addAll(comp);
                else regularComponents.add(comp);
            }
            // 无对象属性 join（全孤立）时退化：全部主体作为单个分量按预算切块，行为等价于原 SPO 切块。
            // 此时没有真正的「全局引用」概念，须清空 globalContext 避免与 regularComponents 重复投影。
            if (regularComponents.isEmpty()) {
                java.util.List<String> all = new java.util.ArrayList<>();
                for (String u : proj.projectedInstanceUris) if (u != null) all.add(u);
                regularComponents.add(all);
                globalContext.clear();
            }
            Model globalModel = readProjectedTriples(tdb2Model, proj, globalContext);
            long globalBytes = grpcTriplesWireBytes(IncrementalUpdateService.convertToGrpcTriples(globalModel));
            // 全局上下文过大（超过复制阈值或本身超一块预算）时，不再并入每块共享，改为常规分量按预算切块；
            // 否则每块都带着超大 globalModel，块预算失效、单块超 frame 被拒（孤立主体过多时的退化场景）。
            long globalCap = globalContextCap(blockByteBudget);
            if (globalBytes > globalCap && !globalContext.isEmpty()) {
                String globalMsg = String.format("[SWRL] 全局引用上下文 %dMB 超过复制阈值 %dMB，改为独立分量（不再逐块复制）",
                        globalBytes / (1024 * 1024), globalCap / (1024 * 1024));
                log.warn("[Jena-SWRL] 流式分块：{}", globalMsg);
                if (logSink != null) logSink.accept("warn", globalMsg);
                regularComponents.add(new java.util.ArrayList<>(globalContext));
                globalContext.clear();
                globalModel = ModelFactory.createDefaultModel();
                globalBytes = 0;
            }
            int globalTriples = (int) globalModel.size();
            log.info("[Jena-SWRL] 流式分块：连通分量 {} 个（常规 {} 个 / 全局引用 {} 个主体 {} 条 {}MB），数据 join 键 {} 个={}",
                    components.size(), regularComponents.size(), globalContext.size(), globalTriples,
                    globalBytes / (1024 * 1024), joinSpec.predicates().size(), joinSpec.predicates());
            // 诊断：各分量大小 + 关键类的实例落在哪个分量（globalContext vs regularComponents），
            // 定位「投影有实例但 OxiRS 块里 0 命中」是分块顺序/漏块，还是真没进块。
            // 性能：先一次性建 inst->分量大小 索引（O(实例数)），再按类 listResourcesWithProperty 反查（只查该类实例），
            // 避免对每个实例×类做 TDB2 contains（磁盘查询）。
            java.util.List<Integer> compSizeList = new java.util.ArrayList<>();
            java.util.Map<String, Integer> compSizeByInst = new java.util.HashMap<>();
            for (java.util.List<String> c : regularComponents) {
                compSizeList.add(c.size());
                for (String inst : c) if (inst != null) compSizeByInst.put(inst, c.size());
            }
            java.util.Collections.sort(compSizeList, java.util.Collections.reverseOrder());
            java.util.Set<String> globalSet = new java.util.HashSet<>(globalContext);
            java.util.Map<String, String> diagClassLoc = new java.util.LinkedHashMap<>();
            for (String clsUri : new String[]{
                    "http://ontomind.org/ontology#TransformerArea",
                    "http://ontomind.org/ontology#TransformerAreaTopologySnapshot",
                    "http://ontomind.org/ontology#TransformerArea15MinLineLoss",
                    "http://ontomind.org/ontology#BranchTopologySnapshot"}) {
                String loc = "absent";
                Resource clsRes = ResourceFactory.createResource(clsUri);
                org.apache.jena.rdf.model.ResIterator diagIt = tdb2Model.listResourcesWithProperty(RDF.type, clsRes);
                try {
                    while (diagIt.hasNext()) {
                        String instUri = diagIt.nextResource().getURI();
                        if (instUri == null) continue;
                        if (globalSet.contains(instUri)) { loc = "global"; break; }
                        Integer sz = compSizeByInst.get(instUri);
                        if (sz != null) { loc = "regular(" + sz + ")"; break; }
                    }
                } finally {
                    diagIt.close();
                }
                diagClassLoc.put(clsUri.substring(clsUri.indexOf('#') + 1), loc);
            }
            log.info("[Jena-SWRL] 流式分块诊断：常规分量大小(降序)={}，关键类归属={}，globalContext={} 主体",
                    compSizeList, diagClassLoc, globalContext.size());
            updateSwrlSubProgress(ontologyId, 66, "流式分块推理");

            // 3) 每个常规分量 + 全局上下文 → 逐块推理（三元组数 + 字节数双约束切块，胖 subject 中途拆块）
            boolean hasSelfJoinRule = fcProfiles.stream().anyMatch(p -> p.isSelfJoin() && p.hasBuiltin());
            int compIndex = 0;
            int dataJoinSplitComps = 0;
            int dataJoinSplitCompsLogged = 0;
            int daySplitComps = 0;
            int daySplitCompsLogged = 0;
            // 日期分区策略：重叠天数（配置 ∪ 规则 dateAdd 自动探测）+ 聚合规则目标类（避免复制导致聚合重复）。
            DatePartitionPolicy datePolicy = buildDatePartitionPolicy(fcProfiles, ruleByUri, schemaModel);
            int overlapN = datePolicy.overlapDays;
            java.util.Set<String> aggTargetClasses = datePolicy.aggregateTargetClasses;
            java.util.Map<String, Boolean> aggSubjectCache = new java.util.HashMap<>();
            int aggExcludedSubjects = 0;
            boolean excludeAgg = resolveExcludeAggregateSubjects();
            int maxDaysPerSubject = resolveMaxDaysPerSubject();
            long noDateCtxCap = noDateContextCap(blockByteBudget);
            for (java.util.List<String> comp : regularComponents) {
                // ── 1) 组装本分量的「(日期, 主体)」对；多日期主体复制进多个日期组 ──
                int maxDays = maxDaysPerSubject;
                java.util.List<String[]> dayPairs = new java.util.ArrayList<>();
                java.util.List<String> noDaySubjects = new java.util.ArrayList<>();
                boolean compHasDay = false;
                // 整分量（含所有日期）体积 ≤ 单块预算时不做日期分区：一次整块推理即可保留全部
                // 跨天/跨主体 join 配对。否则按天分区会把单日超半预算的分量硬拆成多块 →
                // 跨块数据 join / 自连接配对丢失（规则全 0 命中）且重叠数据被重复计算。
                long compTotalTriples = 0;
                long compTotalBytes = 0;
                for (String s : comp) {
                    long[] sz = subjectProjectedSize.get(s);
                    if (sz != null) { compTotalTriples += sz[0]; compTotalBytes += sz[1]; }
                }
                boolean wholeCompFitsSingleBlock = !dayBySubject.isEmpty()
                        && globalTriples + compTotalTriples <= blockLimit
                        && globalBytes + compTotalBytes <= blockByteBudget;
                if (wholeCompFitsSingleBlock) {
                    for (String s : comp) dayPairs.add(new String[]{null, s});
                } else if (!dayBySubject.isEmpty()) {
                    for (String s : comp) {
                        String p = dayBySubject.get(s);
                        if (p == null) { noDaySubjects.add(s); continue; }
                        compHasDay = true;
                        dayPairs.add(new String[]{p, s});
                        java.util.Set<String> extras = multiDayBySubject.get(s);
                        // 聚合规则目标类主体不跨天复制，避免同一聚合头在多块各算一次后被求和。
                        boolean extraIsAgg = extras != null && excludeAgg
                                && isAggregateSubject(aggSubjectCache, s, aggTargetClasses, tdb2Model);
                        if (extraIsAgg) aggExcludedSubjects++;
                        if (extras != null && !extraIsAgg) {
                            int extraCount = 0;
                            for (String d : extras) {
                                if (d.equals(p)) continue;
                                if (++extraCount > maxDays) break;
                                dayPairs.add(new String[]{d, s});
                            }
                        }
                    }
                } else {
                    noDaySubjects.addAll(comp);
                }
                if (compHasDay) {
                    java.util.LinkedHashMap<String, String[]> uniq = new java.util.LinkedHashMap<>();
                    for (String[] pr : dayPairs) uniq.putIfAbsent(pr[0] + '\u0000' + pr[1], pr);
                    dayPairs = new java.util.ArrayList<>(uniq.values());
                    dayPairs.sort((x, y) -> {
                        int c = x[0].compareTo(y[0]);
                        return c != 0 ? c : x[1].compareTo(y[1]);
                    });
                } else if (dayPairs.isEmpty()) {
                    dayPairs.clear();
                    for (String s : comp) dayPairs.add(new String[]{null, s});
                }
                if (wholeCompFitsSingleBlock
                        && (compTotalTriples > blockLimit / 2 || compTotalBytes > blockByteBudget / 2)) {
                    log.info("[Jena-SWRL] 流式分块：分量 {} 主体 / {} 条 / {}MB 未超单块预算（{} 条 / {}MB），跳过日期分区整块推理",
                            comp.size(), compTotalTriples, compTotalBytes / (1024 * 1024),
                            blockLimit, blockByteBudget / (1024 * 1024));
                }
                // 日期分区时把块目标压到预算的一半：这样「前一天重叠 + 新一天」仍能落在单块预算内。
                int dayTripleBudget = compHasDay ? (int) Math.max(1L, blockLimit / 2) : (int) blockLimit;
                long dayByteBudget = compHasDay ? Math.max(1L, blockByteBudget / 2) : blockByteBudget;

                // ── 2) 无日期主体：小体积作为本地上下文复制进每个日块；过大则单独分组 ──
                Model noDayContext = ModelFactory.createDefaultModel();
                long noDayContextBytes = 0;
                java.util.List<String> residualNoDay = new java.util.ArrayList<>();
                if (compHasDay && !noDaySubjects.isEmpty()) {
                    // 聚合规则目标类主体不进本地上下文（否则每个日块都算一次聚合，跨块求和重复）。
                    java.util.List<String> ctxCandidates = new java.util.ArrayList<>();
                    for (String s : noDaySubjects) {
                        if (excludeAgg
                                && isAggregateSubject(aggSubjectCache, s, aggTargetClasses, tdb2Model)) {
                            aggExcludedSubjects++;
                            residualNoDay.add(s);
                        } else {
                            ctxCandidates.add(s);
                        }
                    }
                    // 规则 body 依赖的小维表类（台区/分支/用户等）实例必须随每个日块复制，
                    // 否则日期分区把维表甩到独立分组，生成/关联规则的 class atom 在日块里 0 bindings。
                    Model dimTmp = ModelFactory.createDefaultModel();
                    Model otherTmp = ModelFactory.createDefaultModel();
                    long dimBytes = 0;
                    long otherBytes = 0;
                    java.util.List<String> dimCandidates = new java.util.ArrayList<>();
                    java.util.List<String> otherCandidates = new java.util.ArrayList<>();
                    for (String s : ctxCandidates) {
                        boolean isDim = dimensionSubjects.contains(s);
                        Model target = isDim ? dimTmp : otherTmp;
                        if (isDim) dimCandidates.add(s); else otherCandidates.add(s);
                        StmtIterator sit = tdb2Model.listStatements(ResourceFactory.createResource(s), null, (RDFNode) null);
                        try {
                            while (sit.hasNext()) {
                                Statement st = sit.next();
                                String pred = st.getPredicate().getURI();
                                if (!(RDF.type.getURI().equals(pred) || proj.relevantProps.contains(st.getPredicate()))) continue;
                                target.add(st);
                                if (isDim) dimBytes += grpcTripleWireBytes(st);
                                else otherBytes += grpcTripleWireBytes(st);
                            }
                        } finally {
                            sit.close();
                        }
                    }
                    long dimCap = dimCtxMax > 0 ? dimCtxMax : Long.MAX_VALUE;
                    if (!dimTmp.isEmpty()) {
                        if (dimBytes <= dimCap) {
                            noDayContext.add(dimTmp);
                            noDayContextBytes += dimBytes;
                        } else {
                            residualNoDay.addAll(dimCandidates);
                            String msg = String.format("[SWRL] 维表上下文 %d 个 / %dMB 超过复制阈值 %dMB，改为独立分组",
                                    dimCandidates.size(), dimBytes / (1024 * 1024), dimCap / (1024 * 1024));
                            log.warn("[Jena-SWRL] 流式分块：{}", msg);
                            if (logSink != null) logSink.accept("warn", msg);
                        }
                    }
                    long cap = noDateCtxCap;
                    if (!otherTmp.isEmpty()) {
                        if (otherBytes <= cap) {
                            noDayContext.add(otherTmp);
                            noDayContextBytes += otherBytes;
                        } else {
                            residualNoDay.addAll(otherCandidates);
                            String msg = String.format("[SWRL] 分量无日期主体 %d 个 / %dMB 超过本地上下文阈值 %dMB，改为独立分组",
                                    otherCandidates.size(), otherBytes / (1024 * 1024), cap / (1024 * 1024));
                            log.warn("[Jena-SWRL] 流式分块：{}", msg);
                            if (logSink != null) logSink.accept("warn", msg);
                        }
                    }
                } else {
                    residualNoDay.addAll(noDaySubjects);
                }
                for (String s : residualNoDay) dayPairs.add(new String[]{null, s});

                // ── 3) 块状态（基准 = 全局上下文 + 无日期上下文） ──
                int baseTriples = globalTriples + (int) noDayContext.size();
                long baseBytes = globalBytes + noDayContextBytes;
                Model blockModel = ModelFactory.createDefaultModel();
                blockModel.add(globalModel);
                blockModel.add(noDayContext);
                int blockTriples = baseTriples;
                long blockBytes = baseBytes;
                long compProjectedTriples = 0;
                long compProjectedBytes = 0;
                // 超预算分量的 join 键值分布（每个键最多记 1 万个值），用于定位是哪个键把分量撑大。
                java.util.Map<String, java.util.Map<String, Integer>> joinValueCounts = new java.util.HashMap<>();
                int compBlocks = 0;   // 本分量被切成的块数（>1 表示自连接锚点被拆散，跨块配对会漏）
                String currentDay = null;
                DaySlice currentSlice = null;
                java.util.ArrayDeque<DaySlice> recentSlices = new java.util.ArrayDeque<>();
                // 当前块已加入的主体（多日期主体在多个日期组间去重，避免同块重复计入）。
                java.util.Set<String> blockSubjects = new java.util.HashSet<>();
                // 当前块里来自上一块的重叠主体（聚合结果需跳过，避免跨块求和重复）。
                java.util.Set<String> currentBlockOverlapSubjects = java.util.Collections.emptySet();
                boolean daySplit = false;
                // 重叠已把上一块填满时，新块第一个 subject 不应立刻再次 flush（否则会产出只含重叠的块）。
                boolean skipNextBoundaryFlush = false;
                for (String[] pr : dayPairs) {
                    String pairDay = pr[0];
                    String subj = pr[1];
                    boolean dayTransition = (currentDay == null) ? (pairDay != null) : !currentDay.equals(pairDay);
                    if (dayTransition) {
                        // 结束当前天：纳入重叠队列（保留最近 overlapN 天）。
                        if (currentSlice != null && !currentSlice.isEmpty() && overlapN > 0) {
                            recentSlices.addLast(currentSlice);
                            while (recentSlices.size() > overlapN) recentSlices.removeFirst();
                        }
                        // 跨天：当前块临近预算时 flush，并把最近 N 天作为重叠带入下一块。
                        if (blockTriples > baseTriples
                                && (blockTriples >= dayTripleBudget || blockBytes >= dayByteBudget)) {
                            FcBlockOutcome dayFlushOutcome = runFcOnBlockSafely(blockCount + 1, blockModel, schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules,
                                    allCompHeadProps, ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, fcRuleUris != null, aggregateAccum, currentBlockOverlapSubjects);
                            totalInferred += dayFlushOutcome.inferred;
                            if (dayFlushOutcome.blockFailed) failedBlocks++;
                            else if (dayFlushOutcome.oxirsAttempted && !dayFlushOutcome.oxirsSuccess) oxirsFailedBlocks++;
                            guardSkippedRuleNames.addAll(dayFlushOutcome.skippedRuleNames);
                            timedOutRuleNamesAcc.addAll(dayFlushOutcome.timedOutRuleNames);
                            for (String n : dayFlushOutcome.skippedRuleNames) {
                                guardSkippedBlocksByName.merge(n, 1, Integer::sum);
                            }
                            oxirsAttemptedAcc |= dayFlushOutcome.oxirsAttempted;
                            if (dayFlushOutcome.effectiveMaxBindings > 0) engineMaxBindingsAcc = dayFlushOutcome.effectiveMaxBindings;
                            blockCount++;
                            compBlocks++;
                            blockModel = ModelFactory.createDefaultModel();
                            blockModel.add(globalModel);
                            blockModel.add(noDayContext);
                            blockTriples = baseTriples;
                            blockBytes = baseBytes;
                            java.util.Set<String> overlaps = new java.util.HashSet<>();
                            java.util.List<DaySlice> slices = new java.util.ArrayList<>(recentSlices);
                            // 重叠「全有或全无」：部分重叠会让聚合 replace 语义无法判断结果是否完整，
                            // 且更容易触发跨块重复；宁可不带重叠（打 daySplit 告警）也不带残缺窗口。
                            long totalSlBytes = 0;
                            int totalSlTriples = 0;
                            for (DaySlice sl : slices) {
                                totalSlBytes += sl.bytes;
                                totalSlTriples += sl.model.size();
                            }
                            if (!slices.isEmpty()) {
                                if (baseTriples + totalSlTriples <= blockLimit
                                        && baseBytes + totalSlBytes <= blockByteBudget) {
                                    for (DaySlice sl : slices) {
                                        blockModel.add(sl.model);
                                        blockTriples += (int) sl.model.size();
                                        blockBytes += sl.bytes;
                                        overlaps.addAll(sl.subjects);
                                    }
                                } else {
                                    daySplit = true;
                                }
                            }
                            currentBlockOverlapSubjects = overlaps.isEmpty()
                                    ? java.util.Collections.emptySet() : overlaps;
                            skipNextBoundaryFlush = !overlaps.isEmpty();
                            blockSubjects.clear();
                            blockSubjects.addAll(overlaps);
                        }
                        currentDay = pairDay;
                        currentSlice = pairDay == null ? null : new DaySlice(pairDay);
                    }
                    // 多日期主体：同一块内已添加过则跳过（triples 已在块中）。
                    if (blockSubjects.contains(subj)) continue;
                    boolean firstOfSubject = true;
                    long subjectBytesInBlock = 0;
                    StmtIterator sit = tdb2Model.listStatements(ResourceFactory.createResource(subj), null, (RDFNode) null);
                    try {
                        while (sit.hasNext()) {
                            Statement s = sit.next();
                            String pred = s.getPredicate().getURI();
                            if (!(RDF.type.getURI().equals(pred) || proj.relevantProps.contains(s.getPredicate()))) continue;
                            long sz = grpcTripleWireBytes(s);
                            compProjectedTriples++;
                            compProjectedBytes += sz;
                            if (joinSpec != null && !joinSpec.isEmpty()
                                    && joinSpec.predClassSets.containsKey(pred) && s.getObject().isLiteral()) {
                                java.util.Map<String, Integer> counts = joinValueCounts
                                        .computeIfAbsent(pred, k -> new java.util.HashMap<>());
                                String lit = s.getObject().asLiteral().getLexicalForm();
                                if (counts.size() < 10000 || counts.containsKey(lit)) {
                                    counts.merge(lit, 1, Integer::sum);
                                }
                            }
                            // 切块策略：非胖 subject 保持原子（只在 subject 边界 flush）；胖 subject（单 subject 就超预算）中途强制拆块，
                            // 避免单块超 frame 被 OxiRS 拒绝。否则按条数/字节数随便中途切，会把小 subject 拆散导致单 subject 规则漏推。
                            boolean boundaryFlush = firstOfSubject && !skipNextBoundaryFlush
                                    && (blockTriples >= dayTripleBudget || blockBytes >= dayByteBudget);
                            if (firstOfSubject) skipNextBoundaryFlush = false;
                            boolean fatSubjectFlush = !firstOfSubject && subjectBytesInBlock >= dayByteBudget;
                            if (blockTriples > baseTriples && (boundaryFlush || fatSubjectFlush)) {
                                // 同一天内部超预算（或非日期分量）：只能按 subject 切，跨块配对无法保证。
                                if (pairDay != null) daySplit = true;
                                FcBlockOutcome blockOutcome = runFcOnBlockSafely(blockCount + 1, blockModel, schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules,
                                        allCompHeadProps, ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, fcRuleUris != null, aggregateAccum, currentBlockOverlapSubjects);
                                long inferredThisBlock = blockOutcome.inferred;
                                if (blockOutcome.blockFailed) failedBlocks++;
                                else if (blockOutcome.oxirsAttempted && !blockOutcome.oxirsSuccess) oxirsFailedBlocks++;
                                totalInferred += inferredThisBlock;
                                guardSkippedRuleNames.addAll(blockOutcome.skippedRuleNames);
                                timedOutRuleNamesAcc.addAll(blockOutcome.timedOutRuleNames);
                                for (String n : blockOutcome.skippedRuleNames) {
                                    guardSkippedBlocksByName.merge(n, 1, Integer::sum);
                                }
                                oxirsAttemptedAcc |= blockOutcome.oxirsAttempted;
                                if (blockOutcome.effectiveMaxBindings > 0) engineMaxBindingsAcc = blockOutcome.effectiveMaxBindings;
                                blockCount++;
                                compBlocks++;
                                // 前 20 块逐块可见（定位“整块 0 命中”），之后每 50 块一条，避免大库刷屏
                                if (logSink != null && (blockCount <= 20 || blockCount % 50 == 0)) {
                                    logSink.accept(inferredThisBlock > 0 ? "info" : "warn",
                                            "[SWRL] 分块推理 " + blockCount + ": 推断 " + inferredThisBlock
                                                    + " 条, 累计 " + resultModel.size() + " 条（去重后）"
                                                    + (inferredThisBlock == 0 ? "；" + explainZeroBlock(blockOutcome, configuredMaxBindings) : ""));
                                }
                                blockModel = ModelFactory.createDefaultModel();
                                blockModel.add(globalModel);
                                blockModel.add(noDayContext);
                                blockTriples = baseTriples;
                                blockBytes = baseBytes;
                                currentBlockOverlapSubjects = java.util.Collections.emptySet();
                                blockSubjects.clear();
                                if (fatSubjectFlush) subjectBytesInBlock = 0;
                            }
                            blockModel.add(s);
                            blockTriples++;
                            blockBytes += sz;
                            subjectBytesInBlock += sz;
                            if (pairDay != null) {
                                if (currentSlice == null) currentSlice = new DaySlice(pairDay);
                                currentSlice.model.add(s);
                                currentSlice.bytes += sz;
                                currentSlice.subjects.add(subj);
                            }
                            firstOfSubject = false;
                        }
                    } finally {
                        sit.close();
                    }
                    blockSubjects.add(subj);
                }
                if (blockTriples > baseTriples) {  // 本分量产出投影三元组
                    FcBlockOutcome blockOutcome = runFcOnBlockSafely(blockCount + 1, blockModel, schemaModel, tboxSchema, ruleDerivedCache, fcProfiles, fcJenaRules, precomputedGrpcRules,
                            allCompHeadProps, ruleOrder, headDefaults, knownObjProps, knownDataProps, resultModel, logSink, perRuleAccum, fcRuleUris != null, aggregateAccum, currentBlockOverlapSubjects);
                    long inferredThisBlock = blockOutcome.inferred;
                    if (blockOutcome.blockFailed) failedBlocks++;
                    else if (blockOutcome.oxirsAttempted && !blockOutcome.oxirsSuccess) oxirsFailedBlocks++;
                    totalInferred += inferredThisBlock;
                    guardSkippedRuleNames.addAll(blockOutcome.skippedRuleNames);
                    timedOutRuleNamesAcc.addAll(blockOutcome.timedOutRuleNames);
                    for (String n : blockOutcome.skippedRuleNames) {
                        guardSkippedBlocksByName.merge(n, 1, Integer::sum);
                    }
                    oxirsAttemptedAcc |= blockOutcome.oxirsAttempted;
                    if (blockOutcome.effectiveMaxBindings > 0) engineMaxBindingsAcc = blockOutcome.effectiveMaxBindings;
                    blockCount++;
                    compBlocks++;
                    if (logSink != null && (blockCount <= 20 || blockCount % 50 == 0)) {
                        logSink.accept(inferredThisBlock > 0 ? "info" : "warn",
                                "[SWRL] 分块推理 " + blockCount + ": 推断 " + inferredThisBlock
                                        + " 条, 累计 " + resultModel.size() + " 条（去重后）"
                                        + (inferredThisBlock == 0 ? "；" + explainZeroBlock(blockOutcome, configuredMaxBindings) : ""));
                    }
                }
                if (daySplit) {
                    daySplitComps++;
                    if (daySplitCompsLogged < 5) {
                        daySplitCompsLogged++;
                        String warnMsg = "[SWRL] 日期分区后仍有单日/重叠数据超过日块预算被拆块（分量 "
                                + comp.size() + " 主体），跨块配对可能漏推；需调大单块预算或进一步拆分";
                        log.warn("[Jena-SWRL] 流式分块：{}", warnMsg);
                        if (logSink != null) logSink.accept("warn", warnMsg);
                    }
                }
                // 自连接锚点被拆成多块：跨块配对会漏推（单锚点读数超过一块预算的极端场景），明确告警便于定位。
                if (hasSelfJoinRule && compBlocks > 1) {
                    String warnMsg = "[SWRL] 自连接锚点被拆成 " + compBlocks
                            + " 块（超过一块预算），跨块配对可能漏推";
                    log.warn("[Jena-SWRL] 流式分块：{}，分量 {} 主体", warnMsg, comp.size());
                    if (logSink != null) logSink.accept("warn", warnMsg);
                }
                // 数据属性 join 分量被拆块：同一 areaCode/meterAssetNo 分组的实例被预算切开时，
                // 跨块 join 仍可能 0 命中。给出精确判据（主体数/投影三元组/字节/块数 + 可调参数），
                // 避免与「join 键没识别出来」或「规则真没数据」混淆。前 5 个打明细，其余汇总。
                if (joinSpec != null && !joinSpec.isEmpty() && compBlocks > 1) {
                    dataJoinSplitComps++;
                    if (dataJoinSplitCompsLogged < 5) {
                        dataJoinSplitCompsLogged++;
                        // 键值分布：每个 join 键的最大同值组（帮助判断是哪个键把分量撑大）。
                        StringBuilder dist = new StringBuilder();
                        for (java.util.Map.Entry<String, java.util.Map<String, Integer>> e
                                : joinValueCounts.entrySet()) {
                            int max = 0;
                            String maxVal = "";
                            for (java.util.Map.Entry<String, Integer> ve : e.getValue().entrySet()) {
                                if (ve.getValue() > max) { max = ve.getValue(); maxVal = ve.getKey(); }
                            }
                            if (max == 0) continue;
                            if (dist.length() > 0) dist.append("; ");
                            String shown = maxVal.length() > 40 ? maxVal.substring(0, 40) + "…" : maxVal;
                            dist.append(getLocalName(e.getKey())).append(" 最大组=")
                                .append(max).append("(").append(shown).append(")");
                        }
                        String budgetLabel = compHasDay ? "日块预算（单块预算的一半）" : "单块预算";
                        long splitTripleBudget = compHasDay ? dayTripleBudget : blockLimit;
                        long splitByteBudget = compHasDay ? dayByteBudget : blockByteBudget;
                        String warnMsg = String.format("[SWRL] 数据 join 分量被拆成 %d 块（超过%s："
                                        + "分量 %d 主体 / %d 条投影 / %dMB；%s %d 条 / %dMB），跨块 join 可能漏推；"
                                        + "可调大 OXIRS_BATCH_MAX_TRIPLES、OXIRS_MAX_BASE_TRIPLES 与 OxiRS 内存",
                                compBlocks, budgetLabel, comp.size(), compProjectedTriples, compProjectedBytes / (1024 * 1024),
                                budgetLabel, splitTripleBudget, splitByteBudget / (1024 * 1024));
                        if (dist.length() > 0) warnMsg += "；键值分布：" + dist;
                        log.warn("[Jena-SWRL] 流式分块：{}；join 键={}", warnMsg, joinSpec.predicates());
                        if (logSink != null) logSink.accept("warn", warnMsg);
                    }
                }
                compIndex++;
                // 流式分块进度：按已处理分量数在 66%~90% 区间推进，避免大库物化整段卡在 60%。
                int compPct = 66 + (int) ((long) compIndex * 24 / Math.max(1, regularComponents.size()));
                updateSwrlSubProgress(ontologyId, compPct,
                        "流式分块推理 " + compIndex + "/" + regularComponents.size());
            }
            if (dataJoinSplitComps > dataJoinSplitCompsLogged) {
                String restMsg = "[SWRL] 另有 " + (dataJoinSplitComps - dataJoinSplitCompsLogged)
                        + " 个数据 join 分量超过单块预算被拆块（明细已省略）";
                log.warn("[Jena-SWRL] 流式分块：{}", restMsg);
                if (logSink != null) logSink.accept("warn", restMsg);
            }
            if (aggExcludedSubjects > 0) {
                String aggMsg = "[SWRL] 日期分区：" + aggExcludedSubjects
                        + " 个聚合目标类主体未参与跨天/上下文复制"
                        + "（可设 reasoning.swrl.exclude-aggregate-subjects-from-date-replication=false 关闭）";
                log.info("[Jena-SWRL] 流式分块：{}", aggMsg);
                if (logSink != null) logSink.accept("info", aggMsg);
            }
        } finally {
            tdb2Dataset.end();
        }

        // 一次性写回
        int written = 0;
        updateSwrlSubProgress(ontologyId, 92, "写回 TDB2");
        if (!resultModel.isEmpty()) {
            written = writeStreamingResults(tenantId, ontologyId, schemaModel, fcJenaRules, allCompHeadProps,
                    knownObjProps, knownDataProps, resultModel, fcRuleUris != null);
        }

        // 聚合规则：跨块累加部分聚合结果，合并后写回最终 count/sum/avg/min/max（全库聚合）。
        if (!aggregateAccum.isEmpty()) {
            java.util.List<com.ontomind.oxirs.grpc.Triple> aggTriples = combineAggregates(aggregateAccum);
            if (!aggTriples.isEmpty()) {
                Model aggModel = IncrementalUpdateService.convertFromGrpcTriples(aggTriples, resolveAppendBeijingOffset());
                sanitizeLiteralsForLoad(aggModel);
                tenantManager.inWrite(tenantId, ds -> {
                    ds.getNamedModel(ontologyId).add(aggModel);
                    return null;
                }, deleteWriteTimeout());
                written += aggModel.size();
                if (logSink != null) logSink.accept("success", "[SWRL] 聚合规则写回 " + aggModel.size() + " 条（跨块合并）");
                // 聚合规则命中数（head 谓词反查规则名）并入逐规则结果
                accumulateAggregateRuleHits(aggTriples, fcProfiles, ruleHits);
                // 聚合规则溯源写回：主图写了聚合事实、溯源图漏了，导致实例数据浏览 SWRL来源 列为空
                captureAggregateProvenance(tenantId, ontologyId, aggModel, fcProfiles, true);

                // ★ 聚合结果已写回。全量物化时补跑「body 依赖聚合头（如 outputPower）」的下游规则，
                //   让损失电量/线损率/异常判定在同一轮里看到聚合结果；否则它们在前面的分块里已跑完，
                //   聚合头尚未写回，必然 0 命中。勾选子集执行不扩展未选规则（保持选择语义）。
                if (fcRuleUris == null) {
                    try {
                        long[] downstream = materializeAggregateDownstreamPass(
                                tenantId, ontologyId, schemaModel, tboxSchema, ruleDerivedCache,
                                fcProfiles, fcJenaRules, precomputedGrpcRules, ruleOrder,
                                allCompHeadProps, knownObjProps, knownDataProps,
                                resultModel, logSink, perRuleAccum, aggTriples);
                        totalInferred += downstream[0];
                        written += downstream[1];
                    } catch (Exception e) {
                        String msg = "[SWRL] 聚合后下游补跑失败（不影响主流程，下游规则结果可能缺失）: "
                                + e.getMessage();
                        log.warn("[Jena-SWRL] {}", msg, e);
                        if (logSink != null) logSink.accept("warn", msg);
                    }
                }
            }
        }

        // 流式路径 per-rule 溯源写回（replace=true：本次物化为全量重算，覆盖旧溯源图）。
        // 全量路径走 captureOxiRS/captureJena，流式路径此前漏写，导致大库规则浏览 FC 命中恒为「-」。
        if (provenanceService != null && !perRuleAccum.isEmpty()) {
            try {
                provenanceService.captureIncremental(tenantId, ontologyId, perRuleAccum, true);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 流式分块 per-rule 溯源写回失败（不影响主流程）: {}", e.getMessage());
            }
        }

        // BC 规则注册（与全量路径一致）
        registerBcRulesToOxirs(tenantId, ontologyId, classification, schemaModel);

        // ★ swrl:Imp URI → DB 规则名 映射（规避 rdfs:label 漂移）；perRuleAccum 的 key 是 rdfs:label，
        //   这里只把 ruleHits 的 key 反查成 DB 名，perRuleAccum 仍按 rdfs:label 查。
        java.util.Map<String, String> uriToName = buildUriToRuleName(schemaModel, ruleIdToLabel);

        // 逐规则命中数（供前端顶部展示每条规则成功/失败）。用 merge 累加：同一 map 跨实例复用时正确累计。
        if (ruleHits != null) {
            for (RuleProfile p : fcProfiles) {
                String disp = ruleDisplayName(p);
                String dbName = uriToName.getOrDefault(p.getRuleId(), disp);
                Model rm = perRuleAccum.get(disp);
                ruleHits.merge(dbName, (rm == null) ? 0 : (int) rm.size(), Integer::sum);
            }
        }

        // per-rule 命中汇总（UI 定位问题的关键）：逐条规则给命中数，0 命中给根因提示。
        if (logSink != null) {
            for (RuleProfile p : fcProfiles) {
                String disp = ruleDisplayName(p);
                String dbName = uriToName.getOrDefault(p.getRuleId(), disp);
                Model rm = perRuleAccum.get(disp);
                int hit = (rm == null) ? 0 : (int) rm.size();
                int skippedBlocks = guardSkippedBlocksByName.getOrDefault(disp, 0);
                if (hit > 0) {
                    if (skippedBlocks > 0) {
                        long limit = engineMaxBindingsAcc > 0 ? engineMaxBindingsAcc : configuredMaxBindings;
                        logSink.accept("warn", "[SWRL] 规则「" + dbName + "」: 命中 " + hit
                                + " 条；注：该规则在 " + skippedBlocks + " 个块中被 max_bindings 守卫整条跳过（上限 "
                                + String.format("%,d", limit) + "），这些块可能漏推");
                    } else {
                        logSink.accept("success", "[SWRL] 规则「" + dbName + "」: 命中 " + hit + " 条");
                    }
                } else {
                    String hint;
                    if (timedOutRuleNamesAcc.contains(disp)) {
                        hint = "（该规则在至少一个块中因 OxiRS 时间预算到期未完成求值；可调大超时/拆分规则或调小单块预算）";
                    } else if (p.isSelfJoin() && p.hasBuiltin()) {
                        if (selfJoinSparqlSkipped.contains(disp)) {
                            hint = "（自连接+builtin 含聚合/日期等 SPARQL 兜底无法表达的 builtin，仅由 OxiRS 求值；"
                                    + "体模式无匹配或被分块拆断配对）";
                        } else {
                            hint = "（自连接+builtin，SPARQL 求值无匹配或体模式无对应数据；跨块拆分也会丢失配对）";
                        }
                    } else if (guardSkippedRuleNames.contains(disp)) {
                        long limit = engineMaxBindingsAcc > 0 ? engineMaxBindingsAcc : configuredMaxBindings;
                        hint = "（被 max_bindings 守卫整条跳过：单规则中间绑定数超过 "
                                + String.format("%,d", limit)
                                + "；可调大 reasoning.oxirs-max-bindings-per-rule 或拆分规则）";
                    } else if (!oxirsAttemptedAcc) {
                        hint = "（本块未走 OxiRS（Jena 兜底，selfRef/不支持 builtin 的规则会被跳过），无法判定是否未命中）";
                    } else if (engineMaxBindingsAcc > 0) {
                        hint = "（体模式无匹配数据；OxiRS 已回传守卫标记，确认未被 max_bindings 跳过）";
                    } else {
                        hint = "（体模式无匹配数据；OxiRS 旧版未回传守卫标记，无法排除 max_bindings 跳过，"
                                + "可在 OxiRS 容器日志检索 \"exceeded max intermediate bindings\" 确认）";
                    }
                    logSink.accept("warn", "[SWRL] 规则「" + dbName + "」: 0 命中" + hint);
                }
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        log.info("[Jena-SWRL] 流式分块 SWRL 物化完成: {} 块（异常跳过 {} 块 / OxiRS 失败 {} 块）, 原始推断和 {} 条, 去重推断 {} 条, 写回 {} 条, 耗时 {}ms",
                blockCount, failedBlocks, oxirsFailedBlocks, totalInferred, resultModel.size(), written, elapsed);
        if (logSink != null) logSink.accept("success",
                String.format("[SWRL] 流式分块物化: %d 块, 推断 %d 条（去重后）, 写回 %d 条, 耗时 %dms",
                        blockCount, resultModel.size(), written, elapsed));
        if (failedBlocks > 0) {
            String failMsg = "[SWRL] 有 " + failedBlocks + " / " + blockCount
                    + " 个分块推理异常已跳过（其余块结果已正常写回）；这些块的规则推断缺失，"
                    + "请查看 server 日志中「分块推理失败」的堆栈定位数据/规则问题";
            log.warn("[Jena-SWRL] {}", failMsg);
            if (logSink != null) logSink.accept("warn", failMsg);
        }
        if (oxirsFailedBlocks > 0) {
            String partialMsg = "[SWRL] 有 " + oxirsFailedBlocks + " / " + blockCount
                    + " 个分块 OxiRS 推理失败（超时/超限），这些块已降级处理（Jena 兜底或跳过），"
                    + "规则推断可能不完整（其余块结果已正常写回）；可调小 oxirs.batch.max-triples-per-batch "
                    + "或修复慢规则后重跑";
            log.warn("[Jena-SWRL] {}", partialMsg);
            if (logSink != null) logSink.accept("warn", partialMsg);
        }
        updateSwrlSubProgress(ontologyId, 96, "写回 TDB2");
        // 记录「执行了但 0 命中」的 FC 规则（仅全量物化；勾选子集执行不覆盖全库 zero-hit 标记）
        if (fcRuleUris == null) {
            recordZeroHitRules(tenantId, ontologyId, fcProfiles);
        }
        return written;
    }

    /**
     * 聚合结果写回后的下游补跑（全量物化专用）。
     * <p>聚合规则（如 outputPower 求和）在分块阶段只产部分聚合、合并后最后才写回；而损失电量/
     * 线损率/异常判定等下游规则在同一批分块里已经执行过，看不到聚合头 → 恒 0。
     * 这里以聚合结果的主语为种子，读回这些实例的现有属性（type/inputPower 等）+ 聚合三元组，
     * 只跑「body 引用聚合头」的非聚合规则，把结果定向写回，使一次全量即可产出完整链路。</p>
     *
     * @return {推断条数, 写回条数}
     */
    private long[] materializeAggregateDownstreamPass(
            String tenantId, String ontologyId, Model schemaModel, TboxSchema tboxSchema,
            RuleDerivedCache ruleDerivedCache,
            java.util.List<RuleProfile> fcProfiles, java.util.List<Rule> fcJenaRules,
            java.util.List<com.ontomind.oxirs.grpc.Rule> precomputedGrpcRules,
            java.util.Map<String, Integer> ruleOrder,
            java.util.Set<String> allCompHeadProps,
            java.util.Set<String> knownObjProps, java.util.Set<String> knownDataProps,
            Model resultModel, BiConsumer<String, String> logSink,
            java.util.Map<String, Model> perRuleAccum,
            java.util.List<com.ontomind.oxirs.grpc.Triple> aggTriples) {
        if (aggTriples == null || aggTriples.isEmpty() || fcProfiles == null || fcProfiles.isEmpty()) {
            return new long[]{0, 0};
        }
        java.util.Set<String> aggHeadProps = new java.util.LinkedHashSet<>();
        java.util.Set<String> subjectUris = new java.util.LinkedHashSet<>();
        for (com.ontomind.oxirs.grpc.Triple t : aggTriples) {
            if (t.getPredicate() != null && !t.getPredicate().isBlank()) aggHeadProps.add(t.getPredicate());
            if (t.getSubject() != null && !t.getSubject().isBlank()) subjectUris.add(t.getSubject());
        }
        if (aggHeadProps.isEmpty() || subjectUris.isEmpty()) return new long[]{0, 0};

        java.util.Map<String, Rule> jenaByRuleId = new java.util.LinkedHashMap<>();
        for (Rule r : fcJenaRules) {
            if (r != null) jenaByRuleId.put(r.getName(), r);
        }
        // 预计算每条规则的 head/body 属性引用 + 是否聚合规则，避免闭包迭代重复解析规则文本。
        // 聚合判断必须用 buildJenaRuleFromProfile 的完整文本：fcJenaRules.toString() 已剥离
        // 聚合 builtin，detectAggregate 恒 null。
        java.util.Map<String, java.util.Set<String>> headsById = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Set<String>> bodiesById = new java.util.LinkedHashMap<>();
        java.util.Set<String> aggregateRuleIds = new java.util.LinkedHashSet<>();
        for (RuleProfile p : fcProfiles) {
            Rule jr = jenaByRuleId.get(jenaSafeRuleName(p.getRuleId()));
            if (jr == null) continue;
            java.util.Set<String> heads = cachedPropertyRefs(jr, true, ruleDerivedCache);
            java.util.Set<String> bodies = cachedPropertyRefs(jr, false, ruleDerivedCache);
            headsById.put(p.getRuleId(), heads);
            bodiesById.put(p.getRuleId(), bodies);
            // 聚合规则自身（head 就是聚合头）已在上面的跨块合并里处理，不重复跑；
            // 其它聚合规则也不在单块补跑范围（部分聚合无法在单块内正确合并）。
            if (heads.stream().anyMatch(aggHeadProps::contains)
                    || detectAggregate(buildJenaRuleFromProfile(p, schemaModel)) != null) {
                aggregateRuleIds.add(p.getRuleId());
            }
        }

        java.util.List<RuleProfile> downProfiles = new java.util.ArrayList<>();
        java.util.List<Rule> downJenaRules = new java.util.ArrayList<>();
        java.util.Set<String> downRuleIds = new java.util.LinkedHashSet<>();
        java.util.Set<String> downHeadProps = new java.util.LinkedHashSet<>();
        // 传递闭包：先选 body 直接依赖聚合头的规则，再把它们的 head 加入触发集，
        // 继续选依赖这些 head 的规则（outputPower → lossPower → lineLossRate → abnormalType）。
        // 只选直接依赖 outputPower 是不够的：线损率/异常判定读的是 lossPower/lineLossRate。
        java.util.Set<String> triggerProps = new java.util.LinkedHashSet<>(aggHeadProps);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (RuleProfile p : fcProfiles) {
                if (downRuleIds.contains(p.getRuleId()) || aggregateRuleIds.contains(p.getRuleId())) continue;
                java.util.Set<String> heads = headsById.get(p.getRuleId());
                java.util.Set<String> bodies = bodiesById.get(p.getRuleId());
                if (heads == null || bodies == null) continue;
                if (bodies.stream().noneMatch(triggerProps::contains)) continue;
                Rule jr = jenaByRuleId.get(jenaSafeRuleName(p.getRuleId()));
                if (jr == null) continue;
                downProfiles.add(p);
                downJenaRules.add(jr);
                downRuleIds.add(p.getRuleId());
                downHeadProps.addAll(heads);
                triggerProps.addAll(heads);
                changed = true;
            }
        }
        if (downProfiles.isEmpty() || downHeadProps.isEmpty()) {
            log.info("[Jena-SWRL] 聚合后下游补跑：无 body 依赖聚合头的非聚合规则，跳过");
            return new long[]{0, 0};
        }

        // 种子：聚合结果主语在 TDB2 中的现有属性（type/inputPower 等）+ 聚合三元组本身。
        // 聚合头/下游 head 属性不取图里的旧值：聚合值以本次合并结果为准，下游值以本轮回算为准，
        // 否则上一轮遗留的旧值会和新值同时进入种子，导致下游规则对同一属性推出多个值（多值坍缩前的脏数据）。
        java.util.Set<String> seedSkipProps = new java.util.LinkedHashSet<>(aggHeadProps);
        seedSkipProps.addAll(downHeadProps);
        Model seed = ModelFactory.createDefaultModel();
        Dataset dataset = tenantManager.getDataset(tenantId);
        dataset.begin(ReadWrite.READ);
        try {
            Model named = dataset.getNamedModel(ontologyId);
            for (String su : subjectUris) {
                Resource s = ResourceFactory.createResource(su);
                StmtIterator it = named.listStatements(s, null, (RDFNode) null);
                try {
                    while (it.hasNext()) {
                        Statement st = it.next();
                        if (seedSkipProps.contains(st.getPredicate().getURI())) continue;
                        seed.add(st);
                    }
                } finally {
                    it.close();
                }
            }
        } finally {
            dataset.end();
        }
        seed.add(IncrementalUpdateService.convertFromGrpcTriples(aggTriples, resolveAppendBeijingOffset()));

        java.util.List<com.ontomind.oxirs.grpc.Rule> downGrpcRules = null;
        if (precomputedGrpcRules != null) {
            java.util.List<com.ontomind.oxirs.grpc.Rule> filtered = new java.util.ArrayList<>();
            for (com.ontomind.oxirs.grpc.Rule gr : precomputedGrpcRules) {
                if (downRuleIds.contains(gr.getId())) filtered.add(gr);
            }
            if (!filtered.isEmpty()) downGrpcRules = filtered;
        }

        // singleRule=true：不做全目标类 head 重置/默认值注入，仅在 passResult 里做增量补充
        Model passResult = ModelFactory.createDefaultModel();
        FcBlockOutcome outcome = runFcOnBlock(seed, schemaModel, tboxSchema, ruleDerivedCache,
                downProfiles, downJenaRules, downGrpcRules, allCompHeadProps, ruleOrder,
                java.util.Collections.emptyMap(), knownObjProps, knownDataProps,
                passResult, logSink, perRuleAccum, true,
                new java.util.ArrayList<>(), java.util.Collections.emptySet());

        long written = 0;
        if (!passResult.isEmpty()) {
            sanitizeLiteralsForLoad(passResult);
            // 定向写回：只清「本次实际推断的 subject+head」上的旧值/默认值，再写新值；
            // 不触碰其他实例（聚合后补跑是增量补充，不是全量重置）。
            tenantManager.inWrite(tenantId, ds -> {
                Model named = ds.getNamedModel(ontologyId);
                java.util.Set<String> resetDone = new java.util.HashSet<>();
                StmtIterator it = passResult.listStatements();
                try {
                    while (it.hasNext()) {
                        Statement st = it.next();
                        String pred = st.getPredicate().getURI();
                        // 聚合头是本次合并写回的结果，不能被下游补跑的定向清除抹掉
                        if (!downHeadProps.contains(pred) || aggHeadProps.contains(pred)) continue;
                        String key = st.getSubject().getURI() + "\u0000" + pred;
                        if (resetDone.add(key)) {
                            named.removeAll(st.getSubject(), st.getPredicate(), null);
                        }
                    }
                } finally {
                    it.close();
                }
                named.add(passResult);
                return null;
            }, deleteWriteTimeout());
            written = passResult.size();
            resultModel.add(passResult);
        }
        String msg = "[SWRL] 聚合后补跑下游规则 " + downProfiles.size() + " 条（种子 "
                + seed.size() + " 条 / " + subjectUris.size() + " 个主语），推断 "
                + outcome.inferred + " 条，写回 " + written + " 条";
        log.info("[Jena-SWRL] {}", msg);
        if (logSink != null) logSink.accept("info", msg);
        return new long[]{outcome.inferred, written};
    }

    /** 重建 BC 谓词索引 + SPARQL 拦截器；无 BC 规则时清掉旧状态（与全量路径一致）。 */
    private void buildBcPredicateIndex(String ontologyId, SwrlRuleClassifier.ClassificationResult classification) {
        if (classification.hasBcRules()) {
            Map<String, List<RuleProfile>> predicateIndex = new HashMap<>();
            for (RuleProfile profile : classification.getBcRules()) {
                for (String headPred : profile.getHeadPredicates()) {
                    predicateIndex.computeIfAbsent(headPred, k -> new ArrayList<>()).add(profile);
                }
            }
            bcPredicateIndex.put(ontologyId, predicateIndex);
            SparqlQueryInterceptor interceptor = new SparqlQueryInterceptor();
            interceptor.setBcPredicates(predicateIndex.keySet());
            interceptorCache.put(ontologyId, interceptor);
        } else {
            // 规则集已无 BC 规则（删除/改为 FC）：清掉旧拦截索引与 OxiRS 注册，
            // 否则已删除的规则仍会参与 SPARQL 查询拦截，继续产出过期推断。
            clearBcQueryState(ontologyId);
        }
    }

    /** 把 BC 规则注册到 OxiRS（惰性求值，不物化），幂等：先移除旧注册再注册新规则。 */
    private void registerBcRulesToOxirs(String tenantId, String ontologyId,
                                        SwrlRuleClassifier.ClassificationResult classification, Model schemaModel) {
        if (!classification.hasBcRules() || !bcEnabled || oxirsClient == null || !oxirsClient.isEnabled()) return;
        try {
            java.util.List<String> oldIds = registeredRuleIds.remove(ontologyId);
            if (oldIds != null && !oldIds.isEmpty()) {
                try {
                    oxirsClient.removeRules(oldIds, ontologyId);
                } catch (Exception re) {
                    log.warn("[Jena-SWRL] 移除旧规则失败（可能 OxiRS 已重启）: {}", re.getMessage());
                }
            }
            java.util.List<com.ontomind.oxirs.grpc.Rule> bcGrpcRules = convertProfilesToGrpcRules(
                    classification.getBcRules(), schemaModel);
            oxirsClient.registerRules(bcGrpcRules, ontologyId);
            registeredRuleIds.put(ontologyId, bcGrpcRules.stream()
                    .map(com.ontomind.oxirs.grpc.Rule::getId).collect(java.util.stream.Collectors.toList()));
        } catch (Exception e) {
            log.warn("[Jena-SWRL] BC 规则注册到 OxiRS 失败: {}", e.getMessage());
        }
    }

    private long materializeSwrlRules(String tenantId, String ontologyId, BiConsumer<String, String> logSink) {
        return materializeSwrlRules(tenantId, ontologyId, logSink, null);
    }

    /**
     * SWRL 规则物化（全量路径 / 流式路径统一入口）。
     *
     * @param fcRuleUris 非空时只物化这些 FC 规则（勾选规则执行）；null = 物化全部 FC 规则。
     *                   BC 规则注册不受此过滤影响，仍按全量规则幂等重建（BC 惰性求值）。
     */
    private long materializeSwrlRules(String tenantId, String ontologyId, BiConsumer<String, String> logSink,
                                      java.util.Set<String> fcRuleUris) {
        return materializeSwrlRules(tenantId, ontologyId, logSink, fcRuleUris, null, null, null, null);
    }

    /**
     * 同上，附带 ruleHits 回传每条规则的命中数（规则名 → 命中条数），供前端顶部展示规则成功/失败。
     * 非空 map 才会被填充；null 表示调用方不关心逐规则结果。
     * ruleIdToLabel = BusinessRule.id → 规则名，用于把 OxiRS 返回的 rule_name（rdfs:label，可能漂移）
     * 反查回 DB 规则名，保证逐规则命中数与前端/规则浏览口径一致。
     */
    /** 图内是否存在 SWRL 规则骨架（swrl:Imp 类型，或 swrl:body/swrl:head 谓词）。
     *  定向 find（谓词固定）走 TDB2 索引，避免大图全量 listStatements。 */
    private static boolean containsAnySwrlRule(Model model) {
        if (model == null) {
            return false;
        }
        Resource impType = ResourceFactory.createResource(SWRL_NS + "Imp");
        if (model.contains((Resource) null, RDF.type, impType)) {
            return true;
        }
        if (model.contains((Resource) null, ResourceFactory.createProperty(SWRL_NS + "body"), (RDFNode) null)) {
            return true;
        }
        return model.contains((Resource) null, ResourceFactory.createProperty(SWRL_NS + "head"), (RDFNode) null);
    }

    private long materializeSwrlRules(String tenantId, String ontologyId, BiConsumer<String, String> logSink,
                                      java.util.Set<String> fcRuleUris, java.util.Map<String, Integer> ruleHits,
                                      java.util.Map<String, String> ruleIdToLabel,
                                      java.util.List<Map<String, String>> diagnostics,
                                      java.util.List<Map<String, Object>> ruleDebug) {
        long start = System.currentTimeMillis();
        log.info("[Jena-SWRL] 开始 SWRL 规则物化: ontologyId={}", ontologyId);
        if (logSink != null) logSink.accept("info", "[SWRL] 开始 SWRL 规则物化...");
        updateSwrlSubProgress(ontologyId, 62, "读取模型与规则");

        // 从 TDB2 读取模型并复制到内存模型（TDB2 Model 需要活跃事务，不能在事务外使用）
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        final Model[] baseModelHolder = new Model[1];
        RuleRelevantProjection projection = null;
        Model baseSnapshotForProv = null;
        boolean reducedEarly = false;
        try {
            Model tdb2Model = tdb2Dataset.getNamedModel(ontologyId);
            if (tdb2Model.isEmpty()) {
                log.warn("[Jena-SWRL] 跳过 SWRL 物化（本体为空，图内无三元组）: ontologyId={}", ontologyId);
                if (logSink != null) logSink.accept("warn", "[SWRL] 跳过：本体为空（图内无三元组）");
                return 0;
            }
            // 快速短路：图内没有任何 SWRL 规则骨架时，不必再做全图 schema/rule 扫描与规则投影构建。
            // 大库（如 235M 三元组）上这两步都会遍历整图，即便 0 条规则也要花数分钟（查询触发的后台推理尤为明显）。
            // 用定向 find（谓词固定）走 TDB2 索引，代价与图规模无关。
            if (!containsAnySwrlRule(tdb2Model)) {
                log.info("[Jena-SWRL] 跳过 SWRL 物化（图内无 SWRL 规则声明）: ontologyId={}", ontologyId);
                if (logSink != null) logSink.accept("info", "[SWRL] 跳过：图内未定义 SWRL 规则");
                clearBcQueryState(ontologyId);
                return 0;
            }
            // ★ 对象属性实例化预检（与 dry-run 同口径）：提取 schema → 转换规则 → 过滤选中 → 检测 0 三元组。
            //   断链对象属性（声明了但实例化没建出来）会让规则 body 合取必 0 命中，提前在日志里点名。
            try {
                Model schemaModel = extractSchemaAndRuleModel(tdb2Model);
                Map<String, Rule> ruleByUri = convertSwrlToJenaRules(schemaModel);
                java.util.List<Rule> selectedRules = new java.util.ArrayList<>();
                for (Map.Entry<String, Rule> e : ruleByUri.entrySet()) {
                    if (fcRuleUris == null || fcRuleUris.contains(e.getKey())) selectedRules.add(e.getValue());
                }
                java.util.List<String> zeroObjProps = detectZeroTripleObjProps(tdb2Model, selectedRules, logSink);
                java.util.List<String> zeroPropClasses = detectZeroTriplePropsPerClass(tdb2Model, selectedRules, logSink);
                if (diagnostics != null) diagnostics.addAll(buildDiagnostics(zeroObjProps, zeroPropClasses));
                if (ruleDebug != null) {
                    for (Rule r : selectedRules) {
                        java.util.Map<String, Object> rd = new java.util.LinkedHashMap<>();
                        rd.put("ruleName", r.getName());
                        rd.put("steps", debugRuleBody(tdb2Model, r));
                        ruleDebug.add(rd);
                    }
                }
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 对象属性实例化预检失败（忽略）: {}", e.getMessage());
            }
            // ★ 勾选/单条规则执行：直接在 TDB2 上构建裁剪模型，避免先整图复制再删除无关实例
            //   （「测试规则并结果写入TDB2」在中等/大实例库上不再整图进内存）。
            if (fcRuleUris != null) {
                try {
                    Model schemaForSel = extractSchemaAndRuleModel(tdb2Model);
                    Map<String, Rule> ruleByUriForSel = convertSwrlToJenaRules(schemaForSel);
                    java.util.List<Rule> selectedForCut = new java.util.ArrayList<>();
                    for (Map.Entry<String, Rule> e : ruleByUriForSel.entrySet()) {
                        if (fcRuleUris.contains(e.getKey())) selectedForCut.add(e.getValue());
                    }
                    java.util.Set<String> extraBodyClassesSel = new java.util.LinkedHashSet<>();
                    java.util.Set<String> extraBodyPropsSel = new java.util.LinkedHashSet<>();
                    for (String rid : fcRuleUris) {
                        if (ruleByUriForSel.containsKey(rid)) continue;
                        extractBodyAtomsFromSwrl(rid, schemaForSel, extraBodyClassesSel, extraBodyPropsSel,
                                new java.util.LinkedHashSet<>(), null);
                    }
                    if (!selectedForCut.isEmpty() || !extraBodyClassesSel.isEmpty()) {
                        Model reducedModel = buildReducedRuleModelFromTdb2(tdb2Model, selectedForCut,
                                extraBodyClassesSel, extraBodyPropsSel);
                        baseModelHolder[0] = reducedModel;
                        reducedEarly = true;
                        log.info("[Jena-SWRL] 选中规则执行：TDB2 直取裁剪模型 {} 条三元组（跳过整图复制）",
                                reducedModel.size());
                    }
                } catch (Exception e) {
                    log.warn("[Jena-SWRL] 选中规则 TDB2 直取裁剪失败，回退整图复制: {}", e.getMessage());
                }
            }
            // 规模守卫：超大实例库做 SWRL 前向推理需把整库读进内存（baseModel 内存拷贝 + 快照/gRPC 转换），
            // 超过阈值改走增量投影（预期内降级，不视为错误），实例数据仍可浏览/查询。
            if (!reducedEarly) {
                long maxMat = resolveMaxMatTriples();
                long swrlTripleCount = 0;
                StmtIterator cntIt = tdb2Model.listStatements();
                try {
                    while (cntIt.hasNext() && swrlTripleCount <= maxMat) {
                        cntIt.next();
                        swrlTripleCount++;
                    }
                } finally {
                    cntIt.close();
                }
                if (swrlTripleCount > maxMat) {
                    // 流式分块路径：全库进内存做 SWRL 前向推理不可行（OOM），构建「规则相关投影」元数据后，
                    // 交给 materializeSwrlRulesStreaming 单遍流式扫描 + 按 subject 分块推理，内存 O(块大小)。
                    projection = buildRuleRelevantProjection(ontologyId, tdb2Model, maxMat, logSink, fcRuleUris);
                    if (projection == null) {
                        // projection 为 null 有两种原因：图内无规则、或规则全部为 BC（查询时求值），都无需 FC 物化
                        log.info("[Jena-SWRL] 跳过 SWRL FC 物化（模型过大，投影为空：无 FC 规则或规则全部为 BC）: ontologyId={}",
                                ontologyId);
                        if (logSink != null) logSink.accept("info",
                                "[SWRL] 跳过：模型过大，无可物化的 FC 规则（图内无规则或全部为 BC）");
                        return 0;
                    }
                    log.info("[Jena-SWRL] 流式推理：模型三元组数 > {}（超过上限），走规则相关投影流式分块物化: ontologyId={}",
                            maxMat, ontologyId);
                    if (logSink != null) logSink.accept("info",
                            "[SWRL] 流式推理：全库 > " + maxMat + " 条 → 规则相关投影流式分块物化");
                    baseModelHolder[0] = null;
                } else {
                    Model copied = ModelFactory.createDefaultModel();
                    copied.add(tdb2Model);
                    baseModelHolder[0] = copied;
                }
            }
        } finally {
            tdb2Dataset.end();
        }
        final Model baseModel = baseModelHolder[0];

        // 流式路径：投影元数据已在 READ 事务内构建完成，交给流式分块物化（自管事务 + BC 注册）
        if (baseModel == null) {
            return materializeSwrlRulesStreaming(tenantId, ontologyId, projection, logSink, fcRuleUris, ruleHits, ruleIdToLabel);
        }

        // 全量路径在「Pellet 超时/无 TBox 跳过 OWL-DL」时不会物化 TBox（subClassOf/unionOf/intersectionOf 等），
        // 导致依赖这些类层次/布尔类推断的 SWRL 规则漏推。这里统一补物化：无 TBox 时内部早退、Pellet 已物化时幂等无副作用。
        materializeTboxInferences(baseModel, baseModel);

        // 转换 SWRL 规则 → Jena Rule（key = SWRL Imp URI）
        Map<String, Rule> ruleByUri = convertSwrlToJenaRules(baseModel);
        if (ruleByUri.isEmpty()) {
            log.info("[Jena-SWRL] 跳过 SWRL 物化（图内无 swrl:Imp 规则声明）: ontologyId={}", ontologyId);
            if (logSink != null) logSink.accept("info", "[SWRL] 跳过：图内未定义 SWRL 规则（swrl:Imp）");
            // 规则被删光：清掉残留 BC 拦截状态，否则查询仍会按旧规则求值
            clearBcQueryState(ontologyId);
            return 0;
        }
        log.info("[Jena-SWRL] 共转换 {} 条 SWRL 规则", ruleByUri.size());
        if (logSink != null) logSink.accept("info", "[SWRL] 规则转换: " + ruleByUri.size() + " 条");

        // FC/BC 分类
        SwrlRuleClassifier.ClassificationResult classification = swrlClassifier.classify(baseModel);
        log.info("[Jena-SWRL] 规则分类: {} FC + {} BC",
                classification.getFcRules().size(), classification.getBcRules().size());
        if (logSink != null) logSink.accept("info", "[SWRL] 规则分类: " + classification.getFcRules().size() + " FC + " + classification.getBcRules().size() + " BC");
        updateSwrlSubProgress(ontologyId, 70, "规则转换与分类");

        // ★ swrl:Imp URI → DB 规则名 映射（用 ruleId 注解精确反查，规避 rdfs:label 漂移），
        //   供 logOxiRSRound 把 OxiRS 返回的 rule_name 反查回 DB 名
        java.util.Map<String, String> uriToName = buildUriToRuleName(baseModel, ruleIdToLabel);

        // OxiRS 前向链迭代上限：配置值 与 FC 规则依赖链深度 取较大者
        int swrlMaxIter = resolveSwrlMaxIterations(classification.getFcRules());

        // 构建 BC 谓词索引（用于 SPARQL 查询拦截）
        if (classification.hasBcRules()) {
            Map<String, List<RuleProfile>> predicateIndex = new HashMap<>();
            for (RuleProfile profile : classification.getBcRules()) {
                for (String headPred : profile.getHeadPredicates()) {
                    predicateIndex.computeIfAbsent(headPred, k -> new ArrayList<>()).add(profile);
                }
            }
            bcPredicateIndex.put(ontologyId, predicateIndex);

            // 更新 SPARQL 拦截器
            SparqlQueryInterceptor interceptor = new SparqlQueryInterceptor();
            interceptor.setBcPredicates(predicateIndex.keySet());
            interceptorCache.put(ontologyId, interceptor);
            log.info("[Jena-SWRL] BC 谓词索引: {} predicates for {}", predicateIndex.size(), ontologyId);
        } else {
            // 规则集已无 BC 规则（删除/改为 FC）：清掉旧拦截索引与 OxiRS 注册，
            // 否则已删除的规则仍会参与 SPARQL 查询拦截，继续产出过期推断。
            clearBcQueryState(ontologyId);
        }

        // Track whether OxiRS already captured provenance (to avoid redundant Jena attribution)
        boolean provCapturedByOxiRS = false;

        // 构建 FC-only Jena Rule 列表（通过 SWRL Imp URI 匹配，避免中英文名称不一致）
        Set<String> fcRuleIds = classification.getFcRules().stream()
                .map(RuleProfile::getRuleId)
                .collect(Collectors.toSet());
        // 勾选规则执行：只物化选中的 FC 规则（null = 全量；非 null 含空集 = 只物化该子集）
        if (fcRuleUris != null) {
            fcRuleIds = fcRuleIds.stream().filter(fcRuleUris::contains).collect(Collectors.toSet());
        }
        List<Rule> fcJenaRules = new ArrayList<>();
        for (Map.Entry<String, Rule> entry : ruleByUri.entrySet()) {
            if (fcRuleIds.contains(entry.getKey())) {
                fcJenaRules.add(entry.getValue());
            }
        }
        log.info("[Jena-SWRL] FC 规则: {} / {} 条", fcJenaRules.size(), ruleByUri.size());
        if (logSink != null) logSink.accept("info", "[SWRL] FC 规则: " + fcJenaRules.size() + " / " + ruleByUri.size() + " 条");

        // ★ 单条规则执行：把 baseModel 裁剪到「schema + 选中规则目标类实例及其出边」，
        //   只捞相关实例，避免整图所有类的实例都进内存/发给 OxiRS。
        if (fcRuleUris != null && !fcJenaRules.isEmpty() && !reducedEarly) {
            // 兜底：转换失败被 ruleByUri 丢弃的选中规则，其 body 类 + body 对象属性也要保留（否则裁剪掉 0 命中）
            java.util.Set<String> extraBodyClasses = new java.util.LinkedHashSet<>();
            java.util.Set<String> extraBodyProps = new java.util.LinkedHashSet<>();
            for (String rid : fcRuleIds) {
                if (ruleByUri.containsKey(rid)) continue;
                extractBodyAtomsFromSwrl(rid, baseModel, extraBodyClasses, extraBodyProps,
                        new java.util.LinkedHashSet<>(), null);
            }
            reduceBaseModelForSelectedRules(baseModel, fcJenaRules, extraBodyClasses, extraBodyProps);
        }

        // ★ 勾选规则执行：OxiRS 前向链也只喂选中的 FC 规则（与 fcJenaRules 同口径）。
        //   否则 convertProfilesToGrpcRules(classification.getFcRules()) 会把全量 FC 规则发给 OxiRS，
        //   前端「只勾选一个规则」时其它规则仍会被执行。null=全量时 fcRuleIds 含全部 FC，结果不变。
        final java.util.Set<String> selectedFcRuleIds = fcRuleIds;
        java.util.List<RuleProfile> fcProfiles = classification.getFcRules().stream()
                .filter(p -> selectedFcRuleIds.contains(p.getRuleId()))
                .collect(Collectors.toList());

        // ★ 打印本次执行的 FC 规则名称，便于出问题时定位到具体规则
        if (logSink != null && !fcProfiles.isEmpty()) {
            for (RuleProfile p : fcProfiles) {
                logSink.accept("info", "[SWRL] 执行规则「" + ruleDisplayName(p) + "」");
            }
        }

        int newTripleCount = 0;
        // 自连接+builtin 规则的 per-rule 溯源累积（OxiRS 与 Jena 归因都跳过它们，故单独记录）
        java.util.Map<String, Model> perRuleAccum = new java.util.LinkedHashMap<>();
        if (!fcJenaRules.isEmpty()) {
            // ---- 预先收集模型中的对象属性和数据属性集合，用于各阶段守卫 ----
            java.util.Set<String> knownObjProps = getKnownObjectProperties(baseModel);
            java.util.Set<String> knownDataProps = getKnownDatatypeProperties(baseModel);
            // 兜底：union-find 用「任意对象属性 + 子属性/等价属性展开」全集（比 knownObjProps 多 subPropertyOf/等价属性），避免漏边拆块
            java.util.Set<String> unionObjProps = expandRulePropsWithTbox(new java.util.HashSet<>(knownObjProps), baseModel);
            // 跨主体数据属性 join 规格：按「同谓词同字面量值 + 同一规则类集合」合并主体，避免
            // areaCode/dataTime 这类全库共用谓词跨类过度合并，也避免纯数据 join 被拆批后 0 bindings。
            DataJoinSpec joinSpec = expandDataJoinSpec(
                    extractDataJoinSpec(fcJenaRules, baseModel, knownObjProps), baseModel);
            // 日期分区策略（重叠天数自动探测 + 聚合目标类），供分批器使用。
            DatePartitionPolicy datePolicy = buildDatePartitionPolicy(fcProfiles, ruleByUri, baseModel);
            // 规则派生信息缓存：与本方法后续多轮 pre/mid 默认值注入共用，避免同一规则被反复正则解析/
            // 全 Imp 扫描（口径与流式分块一致）。
            RuleDerivedCache ruleDerivedCache = new RuleDerivedCache(baseModel);

            // ---- 收集 FC 规则的 head 属性 ----
            java.util.Set<String> allCompHeadProps = new java.util.LinkedHashSet<>();
            for (Rule r : fcJenaRules) {
                allCompHeadProps.addAll(cachedPropertyRefs(r, true, ruleDerivedCache));
            }
            // DEBUG: 诊断 head 属性检测
            if (!fcJenaRules.isEmpty()) {
                String rule0Str = fcJenaRules.get(0).toString();
                int dbgArrow = rule0Str.indexOf(" -> ");
                log.info("[Jena-SWRL] DEBUG allCompHeadProps={} ({}条), rule[0] head片段={}",
                        allCompHeadProps, allCompHeadProps.size(),
                        dbgArrow > 0 ? rule0Str.substring(dbgArrow, Math.min(dbgArrow + 120, rule0Str.length())) : "NO_ARROW");
            }

            // ---- 0) 清除 head 属性旧值，注入初始默认值 ----
            // SWRL 规则只能新增三元组无法删除，推理前必须清除 head 属性的已有值
            // （如 LLM 在 TTL 中预设的默认值），否则推断值会与旧值并存。
            // 默认值从已有数据中自动推导：取目标实例上该属性出现次数最多的值。
            int headResetCount = 0;
            // ★ 单条规则执行（fcRuleUris != null）跳过 head 重置：否则同名 head 属性（如 A/B/C/D/E 共用 hasGrade）
            //   会被整表清成默认值、只重推选中规则，其它规则的结果被覆盖丢失。
            //   统一在 OxiRS 内执行（小库/大库一致，不再用 Jena probe 探测命中）：让 OxiRS 在原有 head 值上
            //   直接推新值（值不同则推新、相同则保留原值），写回阶段定向到「实际推断实例」。
            if (fcRuleUris == null) {
            for (String headPropUri : allCompHeadProps) {
                // 如果是对象属性，完全跳过 step 0 的默认值注入与重置，避免注入字面量 0（落点 1）
                if (isObjectProperty(headPropUri, baseModel, knownObjProps)) {
                    log.info("[Jena-SWRL] Head 属性 {} 判定为对象属性，跳过默认值注入与重置", headPropUri);
                    continue;
                }
                Property headProp = ResourceFactory.createProperty(headPropUri);
                // ★ 多值属性：只清旧值、不注入默认 0，保留 SWRL 规则推导出的全部值（避免单个默认值坍缩多值）。
                if (isMultiValuedProperty(headPropUri, baseModel)) {
                    java.util.Set<Resource> mvInsts = new java.util.LinkedHashSet<>();
                    StmtIterator mvIt = baseModel.listStatements(null, headProp, (RDFNode) null);
                    while (mvIt.hasNext()) mvInsts.add(mvIt.nextStatement().getSubject());
                    mvIt.close();
                    for (Resource inst : mvInsts) baseModel.removeAll(inst, headProp, null);
                    headResetCount += mvInsts.size();
                    log.info("[Jena-SWRL] Head 属性 {} 为多值属性，仅清旧值不注入默认值（{} 个实例）", headPropUri, mvInsts.size());
                    continue;
                }
                // 收集所有涉及此 head 属性的目标类实例及其旧值
                java.util.Set<Resource> headInstances = new java.util.LinkedHashSet<>();
                java.util.Map<String, Integer> valueFrequency = new java.util.LinkedHashMap<>();
                // 方案B：是否存在「规则覆盖区间外」的目标类实例（当前该 head 属性无值）。
                // 有则说明"无值"是该属性的合法状态（枚举/离散型，如 hasGrade 的 A/B/C/D/E），
                // 跳过默认值注入，避免把"最常见值"临时塞进未命中任何规则的实例
                // （如删掉成绩等级A后 Alice 的 95 分在重物化时被临时塞成 C，污染 OxiRS 输入与 already-known 归因）。
                boolean hasUncovered = false;
                for (Rule rule : fcJenaRules) {
                    if (!cachedPropertyRefs(rule, true, ruleDerivedCache).contains(headPropUri)) continue;
                    java.util.List<String> targetClassUris = cachedTargetClasses(rule, ruleDerivedCache);
                    for (String targetClassUri : targetClassUris) {
                        Resource targetType = ResourceFactory.createResource(targetClassUri);
                        org.apache.jena.rdf.model.ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                        while (instIt.hasNext()) {
                            Resource inst = instIt.nextResource();
                            headInstances.add(inst);
                            StmtIterator it = baseModel.listStatements(inst, headProp, (RDFNode) null);
                            boolean hasValue = false;
                            while (it.hasNext()) {
                                String val = it.next().getObject().toString();
                                valueFrequency.merge(val, 1, Integer::sum);
                                hasValue = true;
                            }
                            it.close();
                            if (!hasValue) hasUncovered = true;
                        }
                        instIt.close();
                    }
                }
                // 第二轮：扫描 baseModel 中所有持有该 head 属性的实例（含 LLM 误放到非目标类上的）
                // 杂散实例只做清理（注入默认值），不参与频率统计（避免污染默认值推导）
                StmtIterator allHeadIt = baseModel.listStatements(null, headProp, (RDFNode) null);
                while (allHeadIt.hasNext()) {
                    Resource s = allHeadIt.nextStatement().getSubject();
                    if (!headInstances.contains(s)) {
                        headInstances.add(s);
                    }
                }
                allHeadIt.close();
                // 方案B：存在未覆盖实例时，仅清旧值、不注入默认值。
                // 否则「最常见值」会短暂污染 OxiRS 输入（下游读该属性的规则如自动评级会误判）
                // 与 already-known 归因，未命中实例最终虽被写回阶段丢弃，但会产生可见的中间错误值。
                if (hasUncovered) {
                    for (Resource inst : headInstances) {
                        baseModel.removeAll(inst, headProp, null);
                        headResetCount++;
                    }
                    log.info("[Jena-SWRL] Head 属性 {} 存在规则覆盖区间外的实例，跳过默认值注入（仅重置旧值）",
                            headPropUri);
                    continue;
                }
                // 推导默认值：取出现频率最高的值；若无旧值则用 0
                Literal defaultValue;
                String mostFrequent = valueFrequency.entrySet().stream()
                        .max(java.util.Map.Entry.comparingByValue())
                        .map(java.util.Map.Entry::getKey).orElse(null);
                if (mostFrequent != null) {
                    // 保持原始字面量类型（字符串/数值）
                    defaultValue = ResourceFactory.createPlainLiteral(
                            mostFrequent.replaceAll("^\"|\"\\^\\^.*$|\"$", "").replaceAll("^'|'$", ""));
                    // 尝试还原为数值字面量
                    try {
                        double d = Double.parseDouble(defaultValue.getLexicalForm());
                        defaultValue = ResourceFactory.createTypedLiteral(d);
                    } catch (NumberFormatException ignored) { }
                } else {
                    defaultValue = ResourceFactory.createTypedLiteral(0);
                }
                // 为每个实例：移除旧值 → 注入默认值
                for (Resource inst : headInstances) {
                    baseModel.removeAll(inst, headProp, null);
                    baseModel.add(inst, headProp, defaultValue);
                    headResetCount++;
                }
            }
            }
            log.info("[Jena-SWRL] Head 属性初始化完成: headResetCount={}, allCompHeadProps.size()={}",
                    headResetCount, allCompHeadProps.size());
            if (logSink != null) logSink.accept("info", "[SWRL] Head 属性重置/默认值注入: " + headResetCount + " 个实例");
            updateSwrlSubProgress(ontologyId, 76, "初始化规则属性");

            // ---- 1) 注入默认值：仅非中间属性（raw data props） ----
            int preDefaults = 0;
            for (Rule rule : fcJenaRules) {
                java.util.List<String> bodyPropUris = cachedAggregateBodyProps(rule, ruleDerivedCache, knownObjProps);
                java.util.List<String> targetClassUris = cachedTargetClasses(rule, ruleDerivedCache);
                if (bodyPropUris.isEmpty() || targetClassUris.isEmpty()) continue;
                for (String targetClassUri : targetClassUris) {
                    Resource targetType = ResourceFactory.createResource(targetClassUri);
                    org.apache.jena.rdf.model.ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                    // 循环体会向 baseModel 写入默认值，须在遍历前截取目标类实例快照，
                    // 避免 Jena 内存模型在遍历期间被并发修改导致迭代器失效。
                    java.util.List<Resource> targetInsts = new java.util.ArrayList<>();
                    while (instIt.hasNext()) targetInsts.add(instIt.nextResource());
                    instIt.close();
                    for (Resource inst : targetInsts) {
                        for (String propUri : bodyPropUris) {
                            if (allCompHeadProps.contains(propUri)) continue;
                            if (isObjectProperty(propUri, baseModel, knownObjProps)) continue;
                            Property prop = ResourceFactory.createProperty(propUri);
                            if (!inst.hasProperty(prop)) {
                                baseModel.add(inst, prop, ResourceFactory.createTypedLiteral(0));
                                preDefaults++;
                            }
                        }
                    }
                }
            }
            log.info("[Jena-SWRL] 前置注入 {} 条默认值(raw props)", preDefaults);
            if (logSink != null && preDefaults > 0) logSink.accept("info", "[SWRL] 前置默认值注入(raw props): " + preDefaults + " 条");

            // 溯源快照：head重置+默认值注入之后、推理之前拍摄。
            // ProvenanceService 基于此快照重放规则，准确归因每个规则从空白状态推导出的三元组。
            // 内存开销已由上方规模守卫兜底（超大库走增量投影、全量路径走不到这里），
            // 故始终保留快照，确保「OxiRS 启用但中途失败、兜底 Jena」时溯源归因仍可用。
            baseSnapshotForProv = ModelFactory.createDefaultModel().add(baseModel);

            // ---- 2) 第一轮 OxiRS → leaf 规则触发，产出部分中间属性 ----
            Model inferredModel = ModelFactory.createDefaultModel();
            // 聚合部分结果：取「最后一轮」的响应（派生属性聚合在 round 2 才完整，base 属性聚合 round 2 不触发用 round 1）。
            java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggPartial = new java.util.ArrayList<>();
            // OxiRS 已命中的规则：这些规则无需再做 SPARQL 自连接兜底（避免重复求值）。
            // 仅单批模式收集：批模式下某批命中不代表其它批未被 max_bindings 守卫跳过，
            // 按批命中跳过整模型 SPARQL 会漏推，故批模式保持全量兜底。
            java.util.Set<String> oxirsHitRuleNames = new java.util.HashSet<>();
            java.util.Map<String, String> ruleIdToDisplay = new java.util.LinkedHashMap<>();
            for (RuleProfile p : fcProfiles) {
                ruleIdToDisplay.put(p.getRuleId(), ruleDisplayName(p));
            }
            // useOxiRS 是「SWRL 前向推理走 OxiRS 还是 Jena」的唯一切换点：
            // 设计初衷是 Jena 不支持部分 SWRL builtin（concat/abs/not/contains 等），
            // 故 OxiRS 优先；只要 OxiRS 成功返回，就绝不兜底 Jena FC（含 0 推断：真推不出或被 max_bindings 守卫安全跳过），
            // 仅当 OxiRS 不可用 / 首轮失败 / 分批全部失败时才兜底到 Jena GenericRuleReasoner（下方 !useOxiRS 分支）。
            boolean useOxiRS = oxirsClient != null && oxirsClient.isEnabled();
            updateSwrlSubProgress(ontologyId, 80, "SWRL 前向推理中");
            if (useOxiRS) {
                try {
                    List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = grpcRulesForOxiRS(
                            fcProfiles, baseModel);
                    List<com.ontomind.oxirs.grpc.Triple> baseGrpcTriples = IncrementalUpdateService.convertToGrpcTriples(baseModel);
                    if (logSink != null) {
                        logSink.accept("info", "[SWRL] 发送 OxiRS 推理: " + baseGrpcTriples.size()
                                + " 条三元组, " + fcGrpcRules.size() + " 条规则, 迭代上限 " + swrlMaxIter + " 轮");
                        // 输出相关三元组样例（最多 20 条 + 总数截断），便于定位规则 body 匹配情况
                        final int sampleCap = 20;
                        int shown = 0;
                        for (com.ontomind.oxirs.grpc.Triple t : baseGrpcTriples) {
                            if (shown >= sampleCap) break;
                            logSink.accept("info", "[SWRL] OxiRS 输入: " + formatGrpcTriple(t));
                            shown++;
                        }
                        if (baseGrpcTriples.size() > sampleCap) {
                            logSink.accept("info", "[SWRL] OxiRS 输入: …（其余 " + (baseGrpcTriples.size() - sampleCap) + " 条略）");
                        }
                    }

                    if (baseGrpcTriples.size() <= effectiveMaxTriplesPerBatch()
                            && grpcTriplesWireBytes(baseGrpcTriples) <= effectiveBlockByteBudget()) {
                        // 单批模式：直接全量发送
                        long requestedMaxBindings = resolveOxirsMaxBindingsPerRule();
                        com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                                baseGrpcTriples, fcGrpcRules, swrlMaxIter, false, requestedMaxBindings, resolveFcForwardChainDeadlineSec());
                        FcBlockOutcome round1Outcome = new FcBlockOutcome();
                        captureOxiRsStats(resp, baseGrpcTriples.size(), fcGrpcRules.size(), round1Outcome, fcProfiles);
                        logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                        round1Outcome.requestedMaxBindings = requestedMaxBindings;
                        // 收集第一轮聚合部分结果（派生属性聚合时会在 round 2 被更完整的结果覆盖）。
                        aggPartial = resp.getAggregatesList();
                        collectOxiRsHitRuleNames(resp, oxirsHitRuleNames);
                        if (resp.getSuccess() && resp.getInferredTriplesCount() > 0) {
                            Model round1 = IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                            filterInvalidInferredTriples(round1, baseModel, knownObjProps, knownDataProps);
                            baseModel.add(round1);
                            inferredModel.add(round1);
                            log.info("[Jena-SWRL] 第一轮 OxiRS → {} 条推断 ({}ms)", round1.size(), resp.getElapsedMs());
                            accumulatePerRuleInferredNamed(resp, perRuleAccum, ruleIdToDisplay);
                            if (resp.getPerRuleInferredCount() > 0) provCapturedByOxiRS = true;
                            logOxiRSRound(logSink, "第1轮", resp, round1.size(), null, uriToName, false);
                        } else if (!resp.getSuccess()) {
                            log.warn("[Jena-SWRL] 第一轮 OxiRS 失败: {}", resp.getErrorMessage());
                            if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS 第1轮失败: " + resp.getErrorMessage());
                            useOxiRS = false;
                        } else {
                            // OxiRS 成功但返回 0 条推断：接受 0（真推不出，或被 max_bindings 守卫安全跳过）。
                            // 绝不兜底 Jena FC —— 兜底会把「安全跳过」变成「指数爆炸 + 不可中断的 prepare()」（2026-11-13 事故根因）。
                            log.info("[Jena-SWRL] 第一轮 OxiRS 返回 0 条推断，保持 OxiRS 结果，不兜底 Jena（{}）",
                                    explainZeroBlock(round1Outcome, resolveOxirsMaxBindingsPerRule()));
                            // 0 推断 ≠ 没命中：可能是「命中但结论已存在」(already_known) 或「聚合规则产出部分聚合」，
                            // 也可能真没匹配到数据。逐规则透出（含 already_known / aggregates），供前端与 AI 分析区分，
                            // 避免把「命中但已存在」误判成「缺数据/规则没匹配到」。
                            logOxiRSRound(logSink, "第1轮", resp, 0, null, uriToName, false);
                            if (aggPartial.isEmpty() && resp.getPerRuleInferredCount() == 0) {
                                if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS 第1轮: 0 条推断；"
                                        + explainZeroBlock(round1Outcome, resolveOxirsMaxBindingsPerRule()));
                            }
                            // 0 新推导也可能有 already-known（命中但结论已存在），须刷新这些实例的 provenance
                            if (resp.getPerRuleInferredCount() > 0) {
                                accumulatePerRuleInferredNamed(resp, perRuleAccum, ruleIdToDisplay);
                                provCapturedByOxiRS = true;
                            }
                        }
                    } else {
                        // 大批量模式：按连通分量分组拆批（body 对象属性连接的同分量同批），保持跨 subject join 语义
                        useOxiRS = runBatchedOxiRSRound1(baseGrpcTriples, fcGrpcRules, swrlMaxIter, baseModel,
                                inferredModel, ontologyId, unionObjProps, joinSpec, logSink, aggPartial, datePolicy,
                                perRuleAccum, ruleIdToDisplay, fcProfiles);
                        if (useOxiRS && !perRuleAccum.isEmpty()) provCapturedByOxiRS = true;
                    }
                } catch (Exception e) {
                    log.warn("[Jena-SWRL] 第一轮 OxiRS 异常: {} - {}", e.getClass().getSimpleName(), e.getMessage(), e);
                    if (logSink != null) logSink.accept("error", "[SWRL] OxiRS 第1轮异常: " + e.getMessage());
                    useOxiRS = false;
                }
            }
            updateSwrlSubProgress(ontologyId, 84, "SWRL 前向推理中");

            // ---- 3) OxiRS 第二轮：注入中间属性默认值，再跑一轮让 Aggregate 规则触发（落点 3） ----
            if (useOxiRS) {
                int midDefaults = 0;
                for (Rule rule : fcJenaRules) {
                    java.util.List<String> bodyPropUris = cachedAggregateBodyProps(rule, ruleDerivedCache, knownObjProps);
                    java.util.List<String> targetClassUris = cachedTargetClasses(rule, ruleDerivedCache);
                    if (bodyPropUris.isEmpty() || targetClassUris.isEmpty()) continue;
                    for (String targetClassUri : targetClassUris) {
                        Resource targetType = ResourceFactory.createResource(targetClassUri);
                        org.apache.jena.rdf.model.ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                        // 循环体会向 baseModel 写入默认值，须在遍历前截取目标类实例快照，
                        // 避免 Jena 内存模型在遍历期间被并发修改导致迭代器失效。
                        java.util.List<Resource> targetInsts = new java.util.ArrayList<>();
                        while (instIt.hasNext()) targetInsts.add(instIt.nextResource());
                        instIt.close();
                        for (Resource inst : targetInsts) {
                            for (String propUri : bodyPropUris) {
                                if (!allCompHeadProps.contains(propUri)) continue;
                                if (isObjectProperty(propUri, baseModel, knownObjProps)) continue;
                                Property prop = ResourceFactory.createProperty(propUri);
                                if (!inst.hasProperty(prop)) {
                                    baseModel.add(inst, prop, ResourceFactory.createTypedLiteral(0));
                                    midDefaults++;
                                }
                            }
                        }
                    }
                }
                if (midDefaults > 0) {
                    log.info("[Jena-SWRL] 中间属性补默认值 {} 条", midDefaults);
                    if (logSink != null) logSink.accept("info", "[SWRL] 中间属性默认值注入: " + midDefaults + " 条");
                }
                // ---- 4) 第二轮 OxiRS → Aggregate 规则消费完整数据 ----
                if (midDefaults > 0) {
                try {
                    List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = grpcRulesForOxiRS(
                            fcProfiles, baseModel);
                    List<com.ontomind.oxirs.grpc.Triple> baseGrpcTriples = IncrementalUpdateService.convertToGrpcTriples(baseModel);
                    if (baseGrpcTriples.size() <= effectiveMaxTriplesPerBatch()
                            && grpcTriplesWireBytes(baseGrpcTriples) <= effectiveBlockByteBudget()) {
                        // 单批：直接全量发送
                        com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                                baseGrpcTriples, fcGrpcRules, swrlMaxIter, false, resolveOxirsMaxBindingsPerRule(), resolveFcForwardChainDeadlineSec());
                        logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                        // 第二轮：用更完整的聚合部分结果覆盖第一轮（派生属性聚合在此才完整）；无聚合结果则保留第一轮。
                        if (resp.getAggregatesCount() > 0) {
                            aggPartial = resp.getAggregatesList();
                        }
                        collectOxiRsHitRuleNames(resp, oxirsHitRuleNames);
                        if (resp.getSuccess() && resp.getInferredTriplesCount() > 0) {
                            Model round2 = IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                            filterInvalidInferredTriples(round2, baseModel, knownObjProps, knownDataProps);
                            baseModel.add(round2);
                            inferredModel.add(round2);
                            log.info("[Jena-SWRL] 第二轮 OxiRS → {} 条推断 ({}ms)", round2.size(), resp.getElapsedMs());
                            accumulatePerRuleInferredNamed(resp, perRuleAccum, ruleIdToDisplay);
                            if (resp.getPerRuleInferredCount() > 0) provCapturedByOxiRS = true;
                            logOxiRSRound(logSink, "第2轮", resp, round2.size(), null, uriToName, false);
                        } else if (!resp.getSuccess()) {
                            log.warn("[Jena-SWRL] 第二轮 OxiRS 失败: {}", resp.getErrorMessage());
                            if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS 第2轮失败: " + resp.getErrorMessage());
                        } else if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
                            // 第二轮 0 推断且确有规则被守卫跳过：必须显式告知，避免只看到「0 条推断」。
                            logOxiRSRound(logSink, "第2轮", resp, 0, null, uriToName, false);
                        }
                    } else {
                        // 大批量：分批发送（聚合跨批合并后覆盖第一轮，不再单发全量避免超 frame 被拒）
                        java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> round2Agg = new java.util.ArrayList<>();
                        java.util.List<java.util.Set<String>> round2AggSkips = new java.util.ArrayList<>();
                        java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> batches = buildSubjectBatches(
                                baseGrpcTriples, unionObjProps, joinSpec, logSink, datePolicy, round2AggSkips);
                        int round2Inferred = 0;
                        long round2Elapsed = 0;
                        int round2MaxIter = 0;
                        // 守卫跳过同样要跨批汇总，否则第二轮 0 推断仍无法区分「未命中」与「守卫跳过」。
                        java.util.Set<String> round2SkippedRuleIds = new java.util.LinkedHashSet<>();
                        long round2EffectiveMaxBindings = -1L;
                        int round2BatchesWithGuardSkip = 0;
                        // 跨批合并 per-rule 结果（供 logOxiRSRound + captureOxiRS 一次性处理，不丢逐规则命中/溯源）
                        java.util.Map<String, com.ontomind.oxirs.grpc.RuleInferredTriples.Builder> perRuleBuilders = new java.util.LinkedHashMap<>();
                        for (int bi = 0; bi < batches.size(); bi++) {
                            List<com.ontomind.oxirs.grpc.Triple> batch = batches.get(bi);
                            com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                                    batch, fcGrpcRules, swrlMaxIter, false, resolveOxirsMaxBindingsPerRule(), resolveFcForwardChainDeadlineSec());
                            logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                            if (resp.getEffectiveMaxBindingsPerRule() > 0) {
                                round2EffectiveMaxBindings = resp.getEffectiveMaxBindingsPerRule();
                            }
                            if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
                                round2SkippedRuleIds.addAll(resp.getSkippedMaxBindingsRuleIdsList());
                                round2BatchesWithGuardSkip++;
                            }
                            if (!resp.getSuccess()) {
                                log.warn("[Jena-SWRL] 第二轮分批失败: {}", resp.getErrorMessage());
                                continue;
                            }
                            addAggregates(resp, round2Agg, bi < round2AggSkips.size() ? round2AggSkips.get(bi) : null);
                            round2Elapsed += resp.getElapsedMs();
                            round2MaxIter = Math.max(round2MaxIter, resp.getIterations());
                            if (resp.getInferredTriplesCount() > 0) {
                                Model round2 = IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset());
                                filterInvalidInferredTriples(round2, baseModel, knownObjProps, knownDataProps);
                                baseModel.add(round2);
                                inferredModel.add(round2);
                                round2Inferred += round2.size();
                            }
                            for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
                                String key = (rit.getRuleId() != null && !rit.getRuleId().isBlank())
                                        ? rit.getRuleId() : rit.getRuleName();
                                if (key == null || key.isBlank()) key = "?";
                                com.ontomind.oxirs.grpc.RuleInferredTriples.Builder b = perRuleBuilders.get(key);
                                if (b == null) {
                                    b = com.ontomind.oxirs.grpc.RuleInferredTriples.newBuilder()
                                            .setRuleId(rit.getRuleId())
                                            .setRuleName(rit.getRuleName());
                                    perRuleBuilders.put(key, b);
                                }
                                b.addAllInferredTriples(rit.getInferredTriplesList());
                                b.addAllAlreadyKnownTriples(rit.getAlreadyKnownTriplesList());
                                b.setAlreadyKnownCount(b.getAlreadyKnownCount() + rit.getAlreadyKnownCount());
                            }
                        }
                        if (!round2Agg.isEmpty()) {
                            aggPartial = round2Agg;  // 用第二轮（更完整）的聚合覆盖第一轮
                        }
                        if (!round2SkippedRuleIds.isEmpty()) {
                            long limit = round2EffectiveMaxBindings > 0
                                    ? round2EffectiveMaxBindings : resolveOxirsMaxBindingsPerRule();
                            java.util.List<String> skippedNames = new java.util.ArrayList<>();
                            for (String ruleId : round2SkippedRuleIds) skippedNames.add(getLocalName(ruleId));
                            String msg = "[SWRL] OxiRS 第2轮分批: " + skippedNames.size()
                                    + " 条规则因单规则中间绑定数超过 max_bindings=" + String.format("%,d", limit)
                                    + " 被守卫整条跳过（涉及 " + round2BatchesWithGuardSkip + " 个批）："
                                    + String.join("、", skippedNames);
                            log.warn("[Jena-SWRL] {}", msg);
                            if (logSink != null) logSink.accept("warn", msg);
                        }
                        if (round2Inferred > 0 || !perRuleBuilders.isEmpty()) {
                            com.ontomind.oxirs.grpc.ForwardChainResponse.Builder merged = com.ontomind.oxirs.grpc.ForwardChainResponse.newBuilder()
                                    .setSuccess(true)
                                    .setIterations(round2MaxIter)
                                    .setElapsedMs(round2Elapsed);
                            for (com.ontomind.oxirs.grpc.RuleInferredTriples.Builder b : perRuleBuilders.values()) {
                                merged.addPerRuleInferred(b.build());
                            }
                            merged.addAllAggregates(round2Agg);
                            com.ontomind.oxirs.grpc.ForwardChainResponse mergedResp = merged.build();
                            accumulatePerRuleInferredNamed(mergedResp, perRuleAccum, ruleIdToDisplay);
                            if (mergedResp.getPerRuleInferredCount() > 0) provCapturedByOxiRS = true;
                            logOxiRSRound(logSink, "第2轮", mergedResp, round2Inferred, null, uriToName, false);
                        }
                    }
                } catch (Exception e) {
                    log.warn("[Jena-SWRL] 第二轮 OxiRS 异常: {}", e.getMessage());
                    if (logSink != null) logSink.accept("error", "[SWRL] OxiRS 第2轮异常: " + e.getMessage());
                }
                } // if (midDefaults > 0)
            } // if (useOxiRS)
            updateSwrlSubProgress(ontologyId, 87, "SWRL 前向推理中");

            // ---- Jena 兜底：OxiRS 不可用时使用 Jena GenericRuleReasoner ----
            // 关键优化：将自引用规则（body 和 head 含同一属性，如 sum(?cur,5,?new)→同一属性）
            // 与普通规则分开处理，避免自引用循环在前向推理中导致组合爆炸
            if (!useOxiRS) {
                java.util.List<Rule> normalRules = new java.util.ArrayList<>();
                java.util.List<Rule> selfRefRules = new java.util.ArrayList<>();
                java.util.List<Rule> unsafeBuiltinRules = new java.util.ArrayList<>();
                java.util.Map<String, RuleProfile> profileByJenaName = new java.util.HashMap<>();
                for (RuleProfile p : fcProfiles) {
                    profileByJenaName.put(jenaSafeRuleName(p.getRuleId()), p);
                }
                for (Rule r : fcJenaRules) {
                    // Jena 规则转换会静默丢弃 swrlx 日期函数/聚合等不支持的 builtin；残缺规则执行会
                    // 丢约束或聚合变量未绑定，故 Jena 兜底直接跳过，避免错误推断。
                    RuleProfile p = profileByJenaName.get(r.getName());
                    if (p != null && hasSparqlUnsafeBuiltin(baseModel, p)) {
                        unsafeBuiltinRules.add(r);
                        continue;
                    }
                    // 自引用（head 属性在 body）与自连接+builtin 都会让 Jena 朴素前向链组合爆炸；
                    // 后者交由下方 evaluateSelfJoinRules 的 SPARQL 求值，不喂给 GenericRuleReasoner。
                    if (isSelfReferencingRule(r) || (isSelfJoinRule(r) && ruleHasBuiltin(r))) {
                        selfRefRules.add(r);
                    } else {
                        normalRules.add(r);
                    }
                }
                if (!unsafeBuiltinRules.isEmpty()) {
                    log.warn("[Jena-SWRL] Jena 兜底跳过 {} 条含不支持 builtin 的规则（swrlx 日期/聚合等），避免残缺规则产生错误推断",
                            unsafeBuiltinRules.size());
                }
                log.info("[Jena-SWRL] 规则拆分: {} normal (无自引用) + {} self-referencing (自引用累加器)",
                        normalRules.size(), selfRefRules.size());
                for (Rule sr : selfRefRules) {
                    log.info("[Jena-SWRL]   selfRef: {}", sr.getName());
                }

                // Phase 1: 普通规则 → 快速收敛（DAG 无环，通常 1-3 轮即固定点）
                if (!normalRules.isEmpty()) {
                    log.info("[Jena-SWRL] Phase 1: {} normal rules → Jena FC", normalRules.size());
                    GenericRuleReasoner reasoner = new GenericRuleReasoner(normalRules);
                    reasoner.setMode(GenericRuleReasoner.FORWARD);
                    InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
                    Future<Void> fcFuture = jenaFcExecutor.submit(() -> {
                        infModel.prepare();
                        return null;
                    });
                    try {
                        fcFuture.get(jenaFcTimeoutSec, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        log.error("[Jena-SWRL] Phase 1 normal rules FC 超时（{}s），终止 Jena 兜底推理。" +
                                " 请检查 OxiRS 服务是否可用。", jenaFcTimeoutSec);
                        fcFuture.cancel(true);
                    } catch (ExecutionException e) {
                        log.warn("[Jena-SWRL] Phase 1 normal rules FC 执行异常: {} - {}",
                                e.getCause() != null ? e.getCause().getClass().getSimpleName() : "Unknown",
                                e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        log.warn("[Jena-SWRL] Phase 1 normal rules FC 被中断");
                        fcFuture.cancel(true);
                    }
                    if (!fcFuture.isCancelled()) {
                        Model jenaNew1 = infModel.difference(baseModel);
                        if (jenaNew1.size() > 0) {
                            filterInvalidInferredTriples(jenaNew1, baseModel, knownObjProps, knownDataProps);
                            // ★ Jena 兜底（OxiRS 不可用）逐规则命中归属：在 baseModel 被 jenaNew1 污染前，
                            //   对每条 normal 规则短超时单独重跑，把新推断并入 perRuleAccum（去重）。
                            attributeJenaFallbackHits(normalRules, fcProfiles, baseModel, knownObjProps, knownDataProps, perRuleAccum);
                            baseModel.add(jenaNew1);
                            inferredModel.add(jenaNew1);
                            log.info("[Jena-SWRL] Phase 1 normal rules → {} 条推断", jenaNew1.size());
                        }
                    }
                }

                // Phase 2: 自引用累加规则 —— 直接跳过，不喂给 Jena FC。
                // Jena FC 对自引用规则（如 sum(?cur, 5, ?new) → sameProp）指数爆炸，且 prepare() 不可中断，
                // 30s 超时后线程仍继续烧 CPU（2026-11-13 事故：30s 超时 ×2、推断仍 0）。
                // 这类规则本就由 OxiRS 的 max_bindings 守卫安全跳过，Jena 兜底时同样跳过，不丢结果。
                if (!selfRefRules.isEmpty()) {
                    log.info("[Jena-SWRL] 跳过 {} selfRef 规则（Jena FC 对自引用规则指数爆炸，交由 OxiRS 守卫处理）",
                            selfRefRules.size());
                    for (Rule sr : selfRefRules) {
                        log.info("[Jena-SWRL]   skip selfRef: {}", sr.getName());
                    }
                }

                // 注入中间属性默认值（未计算到的分量补 0，落点 4）
                int jenaMidDefaults = 0;
                for (Rule rule : fcJenaRules) {
                    java.util.List<String> bodyPropUris = cachedAggregateBodyProps(rule, ruleDerivedCache, knownObjProps);
                    java.util.List<String> targetClassUris = cachedTargetClasses(rule, ruleDerivedCache);
                    if (bodyPropUris.isEmpty() || targetClassUris.isEmpty()) continue;
                    for (String targetClassUri : targetClassUris) {
                        Resource targetType = ResourceFactory.createResource(targetClassUri);
                        org.apache.jena.rdf.model.ResIterator instIt = baseModel.listResourcesWithProperty(RDF.type, targetType);
                        // 循环体会向 baseModel 写入默认值，须在遍历前截取目标类实例快照，
                        // 避免 Jena 内存模型在遍历期间被并发修改导致迭代器失效。
                        java.util.List<Resource> targetInsts = new java.util.ArrayList<>();
                        while (instIt.hasNext()) targetInsts.add(instIt.nextResource());
                        instIt.close();
                        for (Resource inst : targetInsts) {
                            for (String propUri : bodyPropUris) {
                                if (!allCompHeadProps.contains(propUri)) continue;
                                if (isObjectProperty(propUri, baseModel, knownObjProps)) continue;
                                Property prop = ResourceFactory.createProperty(propUri);
                                if (!inst.hasProperty(prop)) {
                                    baseModel.add(inst, prop, ResourceFactory.createTypedLiteral(0));
                                    jenaMidDefaults++;
                                }
                            }
                        }
                    }
                }
                if (jenaMidDefaults > 0) {
                    log.info("[Jena-SWRL] 中间属性补默认值 {} 条", jenaMidDefaults);
                }
            }

            // 自连接 + builtin 规则 SPARQL 求值（OxiRS 对自连接笛卡尔积触发 max_bindings 守卫跳过 0 推断），
            // 与流式路径同口径，避免 ≤3M 实例的全量路径漏推。
            Model sjModel = evaluateSelfJoinRules(fcJenaRules, fcProfiles, baseModel, knownObjProps, knownDataProps,
                    perRuleAccum, oxirsHitRuleNames);
            if (!sjModel.isEmpty()) {
                baseModel.add(sjModel);
                inferredModel.add(sjModel);
            }

            // ---- 通用去重：同 S+P 保留最大值（落点 6） ----
            java.util.Map<String, java.util.List<Statement>> spGroups = new java.util.LinkedHashMap<>();
            StmtIterator spIt = inferredModel.listStatements();
            while (spIt.hasNext()) {
                Statement stmt = spIt.nextStatement();
                spGroups.computeIfAbsent(
                        stmt.getSubject().getURI() + "|" + stmt.getPredicate().getURI(),
                        k -> new java.util.ArrayList<>()).add(stmt);
            }
            spIt.close();
            int deduped = 0;
            for (java.util.Map.Entry<String, java.util.List<Statement>> e : spGroups.entrySet()) {
                if (e.getValue().size() <= 1) continue;
                String predUri = e.getValue().get(0).getPredicate().getURI();
                // 守卫：对象属性或含 URI 宾语的分组跳过去重，保护一对多关系
                if (isObjectProperty(predUri, baseModel, knownObjProps)) continue;
                // 多值属性：跳过去重坍缩，保留 SWRL 推导出的全部值
                if (isMultiValuedProperty(predUri, baseModel)) continue;
                boolean hasNonLiteral = e.getValue().stream().anyMatch(s -> !s.getObject().isLiteral());
                if (hasNonLiteral) continue;

                Statement best = e.getValue().get(0);
                double bestVal = Double.NEGATIVE_INFINITY;
                for (Statement s : e.getValue()) {
                    if (!s.getObject().isLiteral()) continue; // 跳过非字面量（如 predicted_result → Team_11 URI）
                    try {
                        double v = Double.parseDouble(s.getObject().asLiteral().getLexicalForm());
                        if (v > bestVal) { bestVal = v; best = s; }
                    } catch (NumberFormatException ex) { best = s; }
                }
                // 移除该 S+P 的所有旧值，再写入最大值
                inferredModel.removeAll(best.getSubject(), best.getPredicate(), null);
                inferredModel.add(best);
                deduped += e.getValue().size() - 1;
            }
            if (deduped > 0) {
                log.info("[Jena-SWRL] 去重 {} 条（同S+P保留最大值）", deduped);
                if (logSink != null) logSink.accept("info", "[SWRL] 去重 " + deduped + " 条（同S+P保留最大值）");
            }

            // ---- 字符串 head 属性去重 ----
            // 对于字符串值的 head 属性，如果同 S+P 存在多个值（默认值 + 推断值），
            // 保留非默认值。通用策略：默认值为出现次数最多的值（step 0 注入），
            // 其余值为规则推断结果；若多条规则均触发则取规则列表中靠前者（优先级更高）。
            java.util.Map<String, Integer> ruleOrder = new java.util.LinkedHashMap<>();
            for (int i = 0; i < fcJenaRules.size(); i++) {
                // 使用 rule.toString() 拆分获取 head 文本（getHead() 返回数组引用，不可用）
                String ruleStr = fcJenaRules.get(i).toString();
                int rArrow = ruleStr.indexOf(" -> ");
                String headText = rArrow > 0 ? ruleStr.substring(rArrow + 4) : ruleStr;
                for (String headPropUri : allCompHeadProps) {
                    java.util.regex.Matcher hm = java.util.regex.Pattern.compile(
                            "<" + java.util.regex.Pattern.quote(headPropUri) + ">\\s+([^)]+)\\)")
                            .matcher(headText);
                    if (hm.find()) {
                        // 用词法形式（去引号）做 key，确保与 Literal.getLexicalForm() 匹配
                        String rawVal = hm.group(1).trim();
                        String lexical = rawVal.replaceAll("^['\"]|['\"]$", "");
                        ruleOrder.putIfAbsent(headPropUri + "|" + lexical, i);
                    }
                }
            }
            int strDeduped = 0;
            for (java.util.Map.Entry<String, java.util.List<Statement>> e : spGroups.entrySet()) {
                if (e.getValue().size() <= 1) continue;
                Statement first = e.getValue().get(0);
                if (!first.getObject().isLiteral()) continue;
                // 跳过纯数值属性（已被上方数值去重处理）
                try {
                    Double.parseDouble(first.getObject().asLiteral().getLexicalForm());
                    continue;
                } catch (NumberFormatException ignored) { }
                if (!allCompHeadProps.contains(first.getPredicate().getURI())) continue;
                // 多值属性：跳过去重坍缩，保留 SWRL 推导出的全部值
                if (isMultiValuedProperty(first.getPredicate().getURI(), baseModel)) continue;

                // 按规则顺序选优先级最高的值（规则 index 越小优先级越高）
                Statement best = null;
                int bestOrder = Integer.MAX_VALUE;
                for (Statement s : e.getValue()) {
                    if (!s.getObject().isLiteral()) continue; // 同S+P组内可能混有URI和字面量
                    String lexical = s.getObject().asLiteral().getLexicalForm();
                    String key = s.getPredicate().getURI() + "|" + lexical;
                    int order = ruleOrder.getOrDefault(key, Integer.MAX_VALUE);
                    if (order <= bestOrder) { bestOrder = order; best = s; }
                }
                if (best != null) {
                    inferredModel.removeAll(best.getSubject(), best.getPredicate(), null);
                    inferredModel.add(best);
                    strDeduped += e.getValue().size() - 1;
                }
            }
            if (strDeduped > 0) log.info("[Jena-SWRL] 去重 {} 条（字符串head属性，按规则优先级）", strDeduped);
            updateSwrlSubProgress(ontologyId, 89, "推断去重与整理");

            // 聚合规则：合并「最后一轮」的部分聚合结果（派生属性聚合取 round 2、base 属性聚合取 round 1），并入 inferredModel 一起写回。
            if (!aggPartial.isEmpty()) {
                java.util.List<com.ontomind.oxirs.grpc.Triple> aggTriples = combineAggregates(aggPartial);
                if (!aggTriples.isEmpty()) {
                    Model aggModel = IncrementalUpdateService.convertFromGrpcTriples(aggTriples, resolveAppendBeijingOffset());
                    filterInvalidInferredTriples(aggModel, baseModel, knownObjProps, knownDataProps);
                    baseModel.add(aggModel);
                    inferredModel.add(aggModel);
                    log.info("[Jena-SWRL] 聚合规则合并 {} 条", aggModel.size());
                    if (logSink != null) logSink.accept("success", "[SWRL] 聚合规则合并写回 "
                            + aggModel.size() + " 条（sum/count/avg/min/max）");
                    // 聚合结果按 head 谓词归属到规则，并入统一逐规则后处理（命中数/溯源与最终推断集对齐）
                    attributeAggregateTriplesToRaw(aggModel, fcProfiles, perRuleAccum);
                }
            }

            // ---- 数值精度规范化：消除浮点误差 + 统一 integer 类型 ----
            normalizeNumericPrecision(baseModel);
            normalizeNumericPrecision(inferredModel);

            // 逐规则归属与最终（过滤/去重/规范化后的）推断集对齐，再用于命中统计/日志/溯源写回
            java.util.Map<String, Model> alignedPerRule = new java.util.LinkedHashMap<>();
            mergePerRuleAfterNormalization(perRuleAccum, inferredModel, alignedPerRule);
            perRuleAccum = alignedPerRule;
            if (logSink != null) {
                for (RuleProfile p : fcProfiles) {
                    String disp = ruleDisplayName(p);
                    String dbName = uriToName.getOrDefault(p.getRuleId(), disp);
                    Model rm = perRuleAccum.get(disp);
                    int hit = (rm == null) ? 0 : (int) rm.size();
                    if (hit > 0) {
                        logSink.accept("success", "[SWRL] 规则「" + dbName + "」: 命中 " + hit + " 条");
                    } else {
                        logSink.accept("warn", "[SWRL] 规则「" + dbName + "」: 0 命中");
                    }
                }
            }

            newTripleCount = (int) inferredModel.size();
            updateSwrlSubProgress(ontologyId, 92, "写回 TDB2");
            if (newTripleCount > 0) {
                // 诊断：关键谓词分布（流式 + 每谓词最多保留 100 个样例值，避免大推断集的内存/日志爆炸）
                java.util.Map<String, java.util.Set<String>> predVals = new java.util.LinkedHashMap<>();
                java.util.Map<String, Integer> predTotalCounts = new java.util.LinkedHashMap<>();
                StmtIterator diagIt = inferredModel.listStatements();
                while (diagIt.hasNext()) {
                    Statement stmt = diagIt.nextStatement();
                    String predUri = stmt.getPredicate().getURI();
                    predTotalCounts.merge(predUri, 1, Integer::sum);
                    java.util.Set<String> vals = predVals.computeIfAbsent(predUri, k -> new java.util.LinkedHashSet<>());
                    if (vals.size() < 100) {
                        vals.add(stmt.getObject().toString());
                    }
                }
                diagIt.close();
                log.info("[Jena-SWRL] 推断谓词分布 ({} 条, {} 个谓词):", newTripleCount, predVals.size());
                for (java.util.Map.Entry<String, java.util.Set<String>> e : predVals.entrySet()) {
                    log.info("[Jena-SWRL]   {} → {} 条(样例 {} 个不同值): {}", e.getKey(),
                            predTotalCounts.get(e.getKey()), e.getValue().size(), e.getValue());
                }

                // 规则 builtin（dateAdd/now 等）可能产出非法词法 → 写回前按装载口径规范化（写锁外完成）
                sanitizeLiteralsForLoad(inferredModel);
                tenantManager.inWrite(tenantId, ds -> {
                    Model namedModel = ds.getNamedModel(ontologyId);
                    // 对于 head 属性：先移除 TDB2 中的旧值，再从 baseModel 写入最终值
                    // （SWRL 规则只能新增三元组，无法删除 TDB2 中原有的默认值）
                    for (String headPropUri : allCompHeadProps) {
                        Property headProp = ResourceFactory.createProperty(headPropUri);
                        // 守卫：该 head 属性无真实推断（规则未命中或被守卫跳过）时，跳过清除与写回，
                        // 避免把 step0 注入的默认值当「推断」写回覆盖 TDB2 旧值。
                        if (!inferredModel.contains(null, headProp, (RDFNode) null)) {
                            continue;
                        }
                        boolean isHeadObjProp = isObjectProperty(headPropUri, baseModel, knownObjProps);
                        boolean isMultiValued = isMultiValuedProperty(headPropUri, baseModel);
                        // 第一轮：规则目标类实例（应该持有该属性）
                        java.util.Set<Resource> targetInstances = new java.util.LinkedHashSet<>();
                        for (Rule rule : fcJenaRules) {
                            if (!extractPropertyRefs(rule, true).contains(headPropUri)) continue;
                            for (String targetClassUri : extractAllTargetClassesFromRule(rule, baseModel)) {
                                Resource targetType = ResourceFactory.createResource(targetClassUri);
                                org.apache.jena.rdf.model.ResIterator tgtIt = namedModel.listResourcesWithProperty(RDF.type, targetType);
                                while (tgtIt.hasNext()) {
                                    targetInstances.add(tgtIt.nextResource());
                                }
                                tgtIt.close();
                            }
                        }
                        // 守卫：如果 targetInstances 为空（如规则未显式声明目标类且无 domain），跳过 stray 抹除，防止误删整个图（落点 9）
                        if (targetInstances.isEmpty()) {
                            log.warn("[Jena-SWRL] 属性 {} 的目标类集合为空，跳过 stray 抹除与重置，仅做推断追加", headPropUri);
                            continue;
                        }
                        // 所有实例 = 目标类 + 杂散（LLM 误放）→ 全部移除旧值
                        // ★ 单条规则执行：只动「本规则实际推断出的实例」，保留其它规则/断言在同名 head 属性
                        //   （如 A/B/C/D/E 共用 hasGrade）上的既有结果，否则整表清空会把其它规则的结果覆盖丢失。
                        java.util.Set<Resource> allInstances;
                        if (fcRuleUris != null) {
                            allInstances = new java.util.LinkedHashSet<>();
                            StmtIterator infHeadIt = inferredModel.listStatements(null, headProp, (RDFNode) null);
                            while (infHeadIt.hasNext()) {
                                allInstances.add(infHeadIt.nextStatement().getSubject());
                            }
                            infHeadIt.close();
                        } else {
                            allInstances = new java.util.LinkedHashSet<>(targetInstances);
                            StmtIterator strayIt = namedModel.listStatements(null, headProp, (RDFNode) null);
                            while (strayIt.hasNext()) {
                                allInstances.add(strayIt.nextStatement().getSubject());
                            }
                            strayIt.close();
                        }
                        int writeCount = 0, skipCount = 0, strayRemoveCount = 0;
                        for (Resource inst : allInstances) {
                            // 移除 TDB2 中该 head 属性的所有旧值
                            namedModel.removeAll(inst, headProp, null);
                            boolean isTarget = targetInstances.contains(inst);
                            if (!isTarget) {
                                // 杂散实例（如 LLM 把 voltage_status_daily 写到了 StationMonthly）→ 只删不写
                                strayRemoveCount++;
                                continue;
                            }
                            // 从 inferredModel 收集该 head 属性的真实推断值并去重后写入（不含 step0 默认值）
                            java.util.List<Statement> vals = inferredModel.listStatements(inst, headProp, (RDFNode) null).toList();
                            if (vals.isEmpty()) { skipCount++; continue; }
                            writeCount++;
                            // ★ 多值属性：写回全部推断值（数据属性写字面量、对象属性写 URI），不做「留最大/最高优先级」的坍缩
                            if (isMultiValued) {
                                for (Statement s : vals) {
                                    boolean isLiteral = s.getObject().isLiteral();
                                    if (isHeadObjProp && isLiteral) continue;
                                    if (!isHeadObjProp && !isLiteral) continue;
                                    namedModel.add(s);
                                }
                                continue;
                            }
                            Statement best = null;
                            if (!isHeadObjProp) {
                                // 尝试数值去重：保留最大值
                                double bestNum = Double.NEGATIVE_INFINITY;
                                boolean isNumeric = true;
                                for (Statement s : vals) {
                                    if (!s.getObject().isLiteral()) { isNumeric = false; break; }
                                    try {
                                        double v = Double.parseDouble(s.getObject().asLiteral().getLexicalForm());
                                        if (v > bestNum) { bestNum = v; best = s; }
                                    } catch (NumberFormatException ex) { isNumeric = false; break; }
                                }
                                if (!isNumeric) {
                                    // 字符串去重：按规则顺序选优先级最高的值
                                    int bestOrder = Integer.MAX_VALUE;
                                    for (Statement s : vals) {
                                        if (!s.getObject().isLiteral()) continue;
                                        String lexical = s.getObject().asLiteral().getLexicalForm();
                                        String key = headPropUri + "|" + lexical;
                                        int order = ruleOrder.getOrDefault(key, Integer.MAX_VALUE);
                                        // 使用 <= 而非 <，确保默认值（不在 ruleOrder 中，order=MAX_VALUE）也能被选中
                                        if (order <= bestOrder) { bestOrder = order; best = s; }
                                    }
                                }
                                // 守卫：对象属性严禁写入字面量（落点 5）
                                if (best != null && best.getObject().isLiteral()) {
                                    namedModel.add(best);
                                }
                            }
                            // 对于 mixed 类型的 head 属性（如 predicted_result 同时有 URI+字符串）或对象属性，
                            // 写入所有非字面量值（URI），避免 A胜/B胜 的 Team URI 或对象关联被去重丢弃
                            for (Statement s : vals) {
                                if (!s.getObject().isLiteral()) {
                                    namedModel.add(s);
                                }
                            }
                        }
                        log.info("[Jena-SWRL] TDB2 head属性写入: {} → {} 个已写, {} 个跳过(无值), {} 个杂散移除 (isObjProp={})",
                                headPropUri, writeCount, skipCount, strayRemoveCount, isHeadObjProp);
                    }
                    // 写入非 head 属性的推断三元组（head 属性已从 baseModel 写入）
                    Model inferredNonHead = ModelFactory.createDefaultModel();
                    StmtIterator infIt = inferredModel.listStatements();
                    while (infIt.hasNext()) {
                        Statement stmt = infIt.nextStatement();
                        if (!allCompHeadProps.contains(stmt.getPredicate().getURI())) {
                            inferredNonHead.add(stmt);
                        }
                    }
                    infIt.close();
                    filterInvalidInferredTriples(inferredNonHead, baseModel, knownObjProps, knownDataProps);
                    namedModel.add(inferredNonHead);
                    return null;
                }, deleteWriteTimeout());
                if (logSink != null) logSink.accept("success", "[SWRL] 推断写回 TDB2: " + newTripleCount + " 条");
            }
        }
        updateSwrlSubProgress(ontologyId, 96, "写回 TDB2");

        // ---- Provenance: Jena 兜底 attribution (hooks ③④⑤) ----
        // Runs only when OxiRS did NOT already capture per-rule provenance.
        if (!provCapturedByOxiRS && provenanceService != null && baseSnapshotForProv != null && !fcJenaRules.isEmpty()) {
            try {
                // 自引用规则（head 属性同时出现在 body）和带 builtin 的规则在 Jena 朴素前向链下会组合爆炸：
                // 主物化已把它们拆到 Phase 2 用短超时独立处理，溯源归因按规则单跑同样会爆炸，
                // 故归因前先过滤，只归因普通规则。爆炸兜底由 ProvenanceService 内部 30s 硬超时保证。
                java.util.List<Rule> attributableRules = new java.util.ArrayList<>();
                for (Rule r : fcJenaRules) {
                    if (isSelfReferencingRule(r)) {
                        log.info("[Jena-SWRL] 溯源归因跳过自引用规则: {}", r.getName());
                    } else if (ruleHasBuiltin(r)) {
                        log.info("[Jena-SWRL] 溯源归因跳过带 builtin 规则: {}", r.getName());
                    } else {
                        attributableRules.add(r);
                    }
                }
                if (!attributableRules.isEmpty()) {
                    provenanceService.captureJena(tenantId, ontologyId, baseSnapshotForProv, attributableRules, true, 10);
                }
            } catch (Exception e) {
                log.debug("[Prov] Jena attribution skipped: {}", e.getMessage());
            }
        }

        // 全量路径逐规则命中数（统一后处理后的 perRuleAccum）并入 ruleHits；key 映射为 DB 规则名
        if (ruleHits != null) {
            java.util.Map<String, String> dispToDb = new java.util.HashMap<>();
            for (RuleProfile p : fcProfiles) {
                String disp = ruleDisplayName(p);
                dispToDb.put(disp, uriToName.getOrDefault(p.getRuleId(), disp));
            }
            for (java.util.Map.Entry<String, Model> e : perRuleAccum.entrySet()) {
                String dbName = dispToDb.getOrDefault(e.getKey(), e.getKey());
                ruleHits.merge(dbName, (int) e.getValue().size(), Integer::sum);
            }
        }

        // 自连接+builtin 规则的 per-rule 溯源（OxiRS 与 Jena 归因都跳过了它们）
        if (provenanceService != null && !perRuleAccum.isEmpty()) {
            try {
                provenanceService.captureIncremental(tenantId, ontologyId, perRuleAccum, true);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 全量路径自连接 per-rule 溯源写回失败（不影响主流程）: {}", e.getMessage());
            }
        }

        // BC 规则注册到 OxiRS（不物化），需同时启用 BC 查询拦截
        if (classification.hasBcRules() && bcEnabled && oxirsClient != null && oxirsClient.isEnabled()) {
            try {
                // 先移除该 ontologyId 下旧版本的规则，避免 OxiRS 积累脏规则
                java.util.List<String> oldIds = registeredRuleIds.remove(ontologyId);
                if (oldIds != null && !oldIds.isEmpty()) {
                    try {
                        oxirsClient.removeRules(oldIds, ontologyId);
                        log.info("[Jena-SWRL] 已从 OxiRS 移除旧版 {} 条规则", oldIds.size());
                    } catch (Exception re) {
                        log.warn("[Jena-SWRL] 移除旧规则失败（可能 OxiRS 已重启）: {}", re.getMessage());
                    }
                }
                List<com.ontomind.oxirs.grpc.Rule> bcGrpcRules = convertProfilesToGrpcRules(
                        classification.getBcRules(), baseModel);
                oxirsClient.registerRules(bcGrpcRules, ontologyId);
                // 缓存新注册的规则 ID
                registeredRuleIds.put(ontologyId, bcGrpcRules.stream()
                        .map(com.ontomind.oxirs.grpc.Rule::getId).collect(java.util.stream.Collectors.toList()));
                log.info("[Jena-SWRL] 已注册 {} 条 BC 规则到 OxiRS", bcGrpcRules.size());
            } catch (Exception e) {
                log.warn("[Jena-SWRL] BC 规则注册到 OxiRS 失败，改按 FC 执行: {}",
                        e.getMessage());
                // 兜底：对 BC 规则也执行 FC
                newTripleCount += materializeFallbackRules(tenantId, classification.getBcRules(), baseModel,
                        ontologyId);
            }
        } else if (classification.hasBcRules()) {
            log.info("[Jena-SWRL] OxiRS 未启用，{} 条 BC 规则改按 FC 执行",
                    classification.getBcRules().size());
            newTripleCount += materializeFallbackRules(tenantId, classification.getBcRules(), baseModel,
                    ontologyId);
        }

        long elapsed = System.currentTimeMillis() - start;
        log.info("[Jena-SWRL] SWRL 规则物化完成: ontologyId={}, 推断三元组数={}, FC={}, BC={}, 耗时={}ms",
                ontologyId, newTripleCount, fcJenaRules.size(),
                classification.getBcRules().size(), elapsed);
        if (logSink != null) logSink.accept("success",
                String.format("[SWRL] 规则物化完成: %d 条推断, 耗时 %dms", newTripleCount, elapsed));
        // 记录「执行了但 0 命中」的 FC 规则（仅全量物化；勾选子集执行不覆盖全库 zero-hit 标记）
        if (fcRuleUris == null) {
            recordZeroHitRules(tenantId, ontologyId, fcProfiles);
        }
        return newTripleCount;
    }

    /**
     * 把 OxiRS forwardChain 响应的迭代轮次与 per-rule 推断数输出到前端日志（logSink），
     * 便于规则不命中时定位到「哪条规则、跑了多少轮、推了几条」。
     * <p>同时透出 per-rule 的 already_known（命中但结论已存在）与聚合部分结果数量，
     * 让前端与 AI 洞察分析能区分「0 推断」的三种情形：真没命中 / 命中但已存在 / 聚合已产出。</p>
     */
    /**
     * OxiRS 内部时间预算到期返回部分结果时告警并点名未完成规则。
     * 已完成规则的推断/聚合/逐规则结果仍在响应里正常生效，仅 timed_out_rule_ids 需要降级。
     */
    private void logOxiRsPartialIfAny(com.ontomind.oxirs.grpc.ForwardChainResponse resp,
                                      java.util.List<RuleProfile> fcProfiles,
                                      BiConsumer<String, String> logSink) {
        if (resp == null || !resp.getPartial()) return;
        java.util.Map<String, String> idToName = new java.util.HashMap<>();
        if (fcProfiles != null) {
            for (RuleProfile p : fcProfiles) idToName.put(p.getRuleId(), ruleDisplayName(p));
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String rid : resp.getTimedOutRuleIdsList()) {
            String n = idToName.get(rid);
            names.add((n != null && !n.isBlank()) ? n : getLocalName(rid));
        }
        String msg = "[SWRL] OxiRS 时间预算到期：已返回部分结果（已完成推断 "
                + resp.getInferredTriplesCount() + " 条），未完成规则 "
                + (names.isEmpty() ? "未知（截止时无规则在执行）" : String.join("、", names))
                + "；其余规则结果已采用，仅这些规则需降级处理";
        log.warn("[Jena-SWRL] {}", msg);
        if (logSink != null) logSink.accept("warn", msg);
    }

    private void logOxiRSRound(BiConsumer<String, String> logSink, String roundLabel,
                               com.ontomind.oxirs.grpc.ForwardChainResponse resp, long totalInferred,
                               java.util.Map<String, Integer> ruleHits, java.util.Map<String, String> uriToName,
                               boolean logPerRuleDetail) {
        if (logSink == null) return;
        logSink.accept("success", String.format("[SWRL] OxiRS %s: 迭代 %d 轮, 共 %d 条推断 (%dms)",
                roundLabel, resp.getIterations(), totalInferred, resp.getElapsedMs()));
        // 引擎精确回传的守卫跳过规则：与「规则未命中」区分开，避免 0 推断被误判为缺数据。
        if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
            java.util.List<String> skippedNames = new java.util.ArrayList<>();
            for (String ruleId : resp.getSkippedMaxBindingsRuleIdsList()) {
                String n = (uriToName != null) ? uriToName.get(ruleId) : null;
                if (n == null || n.isBlank()) n = getLocalName(ruleId);
                skippedNames.add(n);
            }
            long limit = resp.getEffectiveMaxBindingsPerRule() > 0
                    ? resp.getEffectiveMaxBindingsPerRule() : resolveOxirsMaxBindingsPerRule();
            logSink.accept("warn", "[SWRL] OxiRS " + roundLabel + ": " + skippedNames.size()
                    + " 条规则因单规则中间绑定数超过 max_bindings=" + String.format("%,d", limit)
                    + " 被守卫整条跳过（未求值，不是 0 命中）：" + String.join("、", skippedNames));
        }
        if (logPerRuleDetail) {
            for (com.ontomind.oxirs.grpc.RuleInferredTriples rit : resp.getPerRuleInferredList()) {
                int c = rit.getInferredTriplesCount();
                long alreadyKnown = rit.getAlreadyKnownCount();
                // 优先用 swrl:Imp URI 反查 DB 规则名（规避 rdfs:label 漂移），再回退 OxiRS 返回的 rule_name
                String name = (uriToName != null) ? uriToName.get(rit.getRuleId()) : null;
                if (name == null || name.isBlank()) name = rit.getRuleName();
                if (name == null || name.isBlank()) name = getLocalName(rit.getRuleId());
                if (name == null || name.isBlank()) name = "?";
                if (c > 0) {
                    String suffix = alreadyKnown > 0 ? "，另有 " + alreadyKnown + " 条命中但已存在" : "";
                    logSink.accept("info", "[SWRL] OxiRS 规则「" + name + "」: 推断 " + c + " 条" + suffix);
                    if (ruleHits != null) ruleHits.merge(name, c, Integer::sum);
                } else if (alreadyKnown > 0) {
                    // 0 推断但命中：规则 body 匹配到了实例、只是推导结论已在库里（非漏命中，勿误判为「缺数据」）。
                    logSink.accept("info", "[SWRL] OxiRS 规则「" + name + "」: 0 推断，命中 " + alreadyKnown
                            + " 条但结论已存在（规则匹配到了实例，结果已落库，非漏命中/非缺数据）");
                }
            }
        }
        // 聚合规则（count/sum/avg/min/max）结果走 aggregates 字段而非 inferred_triples，
        // 这里把分组数透出，避免「0 推断」被误判成「聚合没算出来」。
        if (resp.getAggregatesCount() > 0) {
            logSink.accept("info", "[SWRL] OxiRS 聚合规则产出 " + resp.getAggregatesCount()
                    + " 组部分聚合结果（count/sum/avg/min/max，将由后端跨块累加合并写回）");
        }
    }

    /** 建立 swrl:Imp URI → DB 规则名 映射：优先用 ruleId 注解（BusinessRule.id）反查 ruleIdToLabel，
     *  规避 TTL rdfs:label 与 BusinessRule.name 漂移导致的逐规则命中错配；反查不到再回退 rdfs:label / IRI 本地名。 */
    private java.util.Map<String, String> buildUriToRuleName(Model base, java.util.Map<String, String> ruleIdToLabel) {
        java.util.Map<String, String> uriToName = new java.util.HashMap<>();
        if (base == null || base.isEmpty()) return uriToName;
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Property ruleIdProp = ResourceFactory.createProperty(SWRL_RULE_ID_PROP);
        Property rdfsLabel = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#label");
        for (Resource imp : base.listResourcesWithProperty(RDF.type, swrlImpType).toList()) {
            if (imp.getURI() == null) continue;
            Statement idStmt = imp.getProperty(ruleIdProp);
            String dbId = idStmt != null ? literalString(idStmt.getObject()) : null;
            String name = null;
            if (dbId != null && !dbId.isBlank() && ruleIdToLabel != null && ruleIdToLabel.containsKey(dbId)) {
                name = ruleIdToLabel.get(dbId);
            }
            if (name == null || name.isBlank()) {
                Statement labelStmt = imp.getProperty(rdfsLabel);
                name = (labelStmt != null) ? literalString(labelStmt.getObject()) : getLocalName(imp.getURI());
            }
            uriToName.put(imp.getURI(), name);
        }
        return uriToName;
    }

    /** 规则展示名：优先人类可读名，缺失时回退到规则 IRI 本地名。 */
    private String ruleDisplayName(RuleProfile p) {
        String name = p.getRuleName();
        if (name != null && !name.isBlank()) return name;
        return getLocalName(p.getRuleId());
    }

    /**
     * 物化结束后统一记录「执行了但 0 命中」的 FC 规则：读回本次物化写入的 per-rule 溯源，
     * 全集 FC 规则 − 有溯源（含命中但已存在、聚合产出）的规则 = 0 命中。
     * 统一覆盖单批/分批/流式/Jena 兜底/聚合各路径，避免各路径各自拼命中集导致口径不一致。
     */
    private void recordZeroHitRules(String tenantId, String ontologyId, java.util.List<RuleProfile> fcProfiles) {
        if (provenanceService == null || fcProfiles == null || fcProfiles.isEmpty()) return;
        try {
            java.util.List<String> all = fcProfiles.stream().map(this::ruleDisplayName).collect(Collectors.toList());
            java.util.List<String> zeroHit = provenanceService.computeZeroHitRules(tenantId, ontologyId, all);
            // 空集合也调用：清掉上次物化残留的 0 命中标记，保证本次无 0 命中规则时不误标。
            provenanceService.recordZeroHitRules(tenantId, ontologyId, new java.util.LinkedHashSet<>(zeroHit));
        } catch (Exception e) {
            log.warn("[Jena-SWRL] 记录 0 命中规则失败: {}", e.getMessage());
        }
    }

    /** 把一条 gRPC 三元组格式化成可读文本（本地名 subject predicate object），供前端日志样例展示。 */
    private String formatGrpcTriple(com.ontomind.oxirs.grpc.Triple t) {
        String s = getLocalName(t.getSubject());
        String p = getLocalName(t.getPredicate());
        String o;
        if (t.getIsLiteral()) {
            String dt = t.getDatatype();
            o = "\"" + (t.getObject() == null ? "" : t.getObject()) + "\""
                    + (dt != null && !dt.isBlank() ? "^^" + getLocalName(dt) : "");
        } else {
            o = getLocalName(t.getObject());
        }
        return (s == null ? "?" : s) + " " + (p == null ? "?" : p) + " " + (o == null ? "?" : o);
    }

    /**
     * 兜底执行 BC 规则的前向链物化（OxiRS 未启用或不可用时）
     */
    private long materializeFallbackRules(String tenantId, List<RuleProfile> bcProfiles, Model baseModel,
                                           String ontologyId) {
        List<Rule> jenaRules = new ArrayList<>();
        for (RuleProfile profile : bcProfiles) {
            try {
                String ruleStr = buildJenaRuleFromProfile(profile, baseModel);
                Rule rule = Rule.parseRule(ruleStr);
                jenaRules.add(rule);
            } catch (Exception e) {
                log.warn("[Jena-SWRL] 兜底规则转换失败: name={}, error={}",
                        profile.getRuleName(), e.getMessage());
            }
        }
        if (jenaRules.isEmpty()) return 0;

        GenericRuleReasoner reasoner = new GenericRuleReasoner(jenaRules);
        reasoner.setMode(GenericRuleReasoner.FORWARD);
        InfModel infModel = ModelFactory.createInfModel(reasoner, baseModel);
        // BC 转 FC 与自引用/自连接规则同源，Jena 朴素前向链可能组合爆炸，必须硬超时
        Future<Void> fbFuture = jenaFcExecutor.submit(() -> {
            infModel.prepare();
            return null;
        });
        try {
            fbFuture.get(jenaFcTimeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("[Jena-SWRL] BC 转 FC 超时（{}s），跳过该批规则物化", jenaFcTimeoutSec);
            fbFuture.cancel(true);
            return 0;
        } catch (ExecutionException e) {
            log.warn("[Jena-SWRL] BC 转 FC 执行异常: {}", e.getMessage());
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fbFuture.cancel(true);
            return 0;
        }
        if (fbFuture.isCancelled()) return 0;
        Model newTriples = infModel.difference(baseModel);
        filterInvalidInferredTriples(newTriples, baseModel, null, null);
        sanitizeLiteralsForLoad(newTriples);
        int count = (int) newTriples.size();
        if (count > 0) {
            tenantManager.inWrite(tenantId, ds -> {
                ds.getNamedModel(ontologyId).add(newTriples);
                return null;
            }, deleteWriteTimeout());
        }
        return count;
    }

    private String buildJenaRuleFromProfile(RuleProfile profile, Model model) {
        // 必须用 model.getResource() 而非 ResourceFactory.createResource()，否则 getProperty() 抛 HasNoModelException
        Resource swrlImp = model.getResource(profile.getRuleId());
        String ruleName = jenaSafeRuleName(profile.getRuleId());
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        Property swrlHead = ResourceFactory.createProperty(SWRL_NS + "head");
        Property rdfFirst = ResourceFactory.createProperty(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#first");
        Property rdfRest = ResourceFactory.createProperty(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#rest");
        Resource rdfNil = ResourceFactory.createResource(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#nil");

        Resource classAtomType = ResourceFactory.createResource(SWRL_NS + "ClassAtom");
        Resource dataPropAtomType = ResourceFactory.createResource(SWRL_NS + "DatavaluedPropertyAtom");
        Resource indPropAtomType = ResourceFactory.createResource(SWRL_NS + "IndividualPropertyAtom");
        Resource objPropAtomType = ResourceFactory.createResource(SWRL_NS + "ObjectPropertyAtom");
        Resource builtinAtomType = ResourceFactory.createResource(SWRL_NS + "BuiltinAtom");
        Property classPred = ResourceFactory.createProperty(SWRL_NS + "classPredicate");
        Property propertyPred = ResourceFactory.createProperty(SWRL_NS + "propertyPredicate");
        Property builtinAttr = ResourceFactory.createProperty(SWRL_NS + "builtin");
        Resource variableType = ResourceFactory.createResource(SWRL_NS + "Variable");
        Property arg1 = ResourceFactory.createProperty(SWRL_NS + "argument1");
        Property arg2 = ResourceFactory.createProperty(SWRL_NS + "argument2");
        Property argumentsProp = ResourceFactory.createProperty(SWRL_NS + "arguments");

        List<Resource> bodyAtoms = traverseRdfList(model, swrlImp.getProperty(swrlBody),
                rdfFirst, rdfRest, rdfNil);
        List<Resource> headAtoms = traverseRdfList(model, swrlImp.getProperty(swrlHead),
                rdfFirst, rdfRest, rdfNil);

        List<String> bodyClauses = new ArrayList<>();
        for (Resource atom : bodyAtoms) {
            java.util.List<String> clauses = convertAtomToJenaClause(model, atom, classAtomType,
                    dataPropAtomType, indPropAtomType, objPropAtomType, builtinAtomType,
                    variableType, classPred, propertyPred, arg1, arg2,
                    builtinAttr, argumentsProp, rdfFirst, rdfRest, rdfNil, false);
            if (clauses != null) bodyClauses.addAll(clauses);
        }
        List<String> headClauses = new ArrayList<>();
        for (Resource atom : headAtoms) {
            java.util.List<String> clauses = convertAtomToJenaClause(model, atom, classAtomType,
                    dataPropAtomType, indPropAtomType, objPropAtomType, builtinAtomType,
                    variableType, classPred, propertyPred, arg1, arg2,
                    builtinAttr, argumentsProp, rdfFirst, rdfRest, rdfNil, false);
            if (clauses != null) headClauses.addAll(clauses);
        }
        return "[" + ruleName + ": " + String.join(" ", bodyClauses)
                + " -> " + String.join(" ", headClauses) + "]";
    }

    /**
     * 发给 OxiRS 的规则列表：把「Java SPARQL 可完整求值的自连接+builtin 规则」从 OxiRS 前向链中剔除，
     * 交由 evaluateSelfJoinRules（ARQ hash join）求值。避免 OxiRS 对自连接笛卡尔积做无谓中间绑定展开
     * 甚至触发 max_bindings 守卫/慢 pattern（P2 规则分流：局部规则走 OxiRS，自连接+builtin 走 Java）。
     */
    private List<com.ontomind.oxirs.grpc.Rule> grpcRulesForOxiRS(List<RuleProfile> profiles, Model model) {
        if (profiles == null || profiles.isEmpty()) return new ArrayList<>();
        List<RuleProfile> sent = new ArrayList<>();
        for (RuleProfile p : profiles) {
            if (p.isSelfJoin() && p.hasBuiltin() && !hasSparqlUnsafeBuiltin(model, p)) {
                log.info("[Jena-SWRL] 规则分流：{} 为自连接+builtin（SPARQL 可求值），不发送 OxiRS，交由 Java SPARQL hash join",
                        ruleDisplayName(p));
                continue;
            }
            sent.add(p);
        }
        return convertProfilesToGrpcRules(sent, model);
    }

    private List<com.ontomind.oxirs.grpc.Rule> convertProfilesToGrpcRules(
            List<RuleProfile> profiles, Model model) {
        List<com.ontomind.oxirs.grpc.Rule> result = new ArrayList<>();
        for (RuleProfile profile : profiles) {
            String jenaRuleText = buildJenaRuleFromProfile(profile, model);
            com.ontomind.oxirs.grpc.Rule.Builder builder = com.ontomind.oxirs.grpc.Rule.newBuilder()
                    .setId(profile.getRuleId())
                    .setName(profile.getRuleName())
                    .setSwrlText(profile.getSwrlText())
                    .setJenaRuleText(jenaRuleText)
                    .setClassification(profile.isFC()
                            ? com.ontomind.oxirs.grpc.RuleClassification.FC
                            : com.ontomind.oxirs.grpc.RuleClassification.BC);
            // 聚合规则：SWRL body 里的 count(?r) / sum(?r, ?a) 等标记 → 填充 aggregate 字段，
            // 由 OxiRS 引擎按 head 的 subject/predicate 分组归约（OxiRS 侧聚合结果会覆盖 body builtin 的临时绑定）。
            // 注意：须用 jenaRuleText（含真实 builtin 调用如 sum(?total, ?score)）而非 profile.getSwrlText()
            // —— 后者是规则 rdfs:label（规则名），不含任何 builtin 文本，detectAggregate 恒返回 null，
            // 导致 sum/count/avg/min/max 聚合规则被 OxiRS 当成逐绑定普通 builtin（sum 退化为恒等）而 0 命中。
            com.ontomind.oxirs.grpc.AggregateSpec agg = detectAggregate(jenaRuleText);
            if (agg != null) {
                builder.setAggregate(agg);
            }
            result.add(builder.build());
        }
        return result;
    }

    /** 从 SWRL 原文检测聚合规则：body 里出现 count(?r) 或 sum/avg/mean/min/max(?r, ?a)。 */
    private static com.ontomind.oxirs.grpc.AggregateSpec detectAggregate(String swrlText) {
        if (swrlText == null || swrlText.isBlank()) return null;
        // 聚合结果变量必须等于 head 的 object（最后一个参数）。这样 body 里普通的两参
        // sum/avg/min/max（结果变量不是 head object）不会被误判为聚合，消除与 n-ary 语义的重叠。
        String headObject = headObjectTerm(swrlText);
        if (headObject == null || !headObject.startsWith("?")) return null;
        // count(?result)
        java.util.regex.Matcher count = java.util.regex.Pattern
                .compile("\\bcount\\s*\\(\\s*\\?([A-Za-z_][A-Za-z0-9_]*)\\s*\\)")
                .matcher(swrlText);
        if (count.find() && ("?" + count.group(1)).equals(headObject)) {
            return com.ontomind.oxirs.grpc.AggregateSpec.newBuilder()
                    .setFunc("count")
                    .setArg("")
                    .build();
        }
        // func(?result, ?arg)，func ∈ {sum, avg, mean, min, max}
        java.util.regex.Matcher agg = java.util.regex.Pattern
                .compile("\\b(sum|avg|mean|min|max)\\s*\\(\\s*\\?([A-Za-z_][A-Za-z0-9_]*)\\s*,\\s*\\?([A-Za-z_][A-Za-z0-9_]*)\\s*\\)")
                .matcher(swrlText);
        if (agg.find() && ("?" + agg.group(2)).equals(headObject)) {
            return com.ontomind.oxirs.grpc.AggregateSpec.newBuilder()
                    .setFunc(agg.group(1))
                    .setArg("?" + agg.group(3))
                    .build();
        }
        return null;
    }

    /** 提取 SWRL head 的 object（最后一个参数，变量或常量）；无 head 或 head 无括号时返回 null。 */
    private static String headObjectTerm(String swrlText) {
        int arrow = swrlText.indexOf("->");
        if (arrow < 0) return null;
        String head = swrlText.substring(arrow + 2).trim();
        int open = head.indexOf('(');
        int close = head.lastIndexOf(')');
        if (open < 0 || close < 0 || close <= open) return null;
        String args = head.substring(open + 1, close).trim();
        // 兼容两种 head 表示：
        //   1) 逗号分隔（功能语法 / rdfs:comment）：hasScore(?x, ?total)
        //   2) 空格分隔（Jena rule 文本）：(?x <...hasScore> ?total)
        String last;
        if (args.contains(",")) {
            last = args.substring(args.lastIndexOf(',') + 1).trim();
        } else {
            String[] tokens = args.split("\\s+");
            last = tokens.length == 0 ? "" : tokens[tokens.length - 1];
        }
        return last;
    }

    /** 把 OxiRS 返回的部分聚合结果跨块累加合并，产出最终 head 三元组 (subject, predicate, value)。 */
    private static java.util.List<com.ontomind.oxirs.grpc.Triple> combineAggregates(
            java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> aggregates) {
        // key = func + \u0000 + subject + \u0000 + predicate → 累加器 [count, sum, min, max]
        java.util.Map<String, double[]> acc = new java.util.LinkedHashMap<>();
        java.util.Map<String, String[]> keyParts = new java.util.LinkedHashMap<>();
        for (com.ontomind.oxirs.grpc.RuleAggregate a : aggregates) {
            String key = a.getFunc() + "\u0000" + a.getGroupSubject() + "\u0000" + a.getGroupPredicate();
            double[] v = acc.computeIfAbsent(key, k -> {
                keyParts.put(k, new String[]{a.getFunc(), a.getGroupSubject(), a.getGroupPredicate()});
                return new double[]{0, 0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
            });
            v[0] += a.getCount();
            v[1] += a.getSum();
            v[2] = Math.min(v[2], a.getMin());
            v[3] = Math.max(v[3], a.getMax());
        }
        java.util.List<com.ontomind.oxirs.grpc.Triple> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, double[]> e : acc.entrySet()) {
            String[] parts = keyParts.get(e.getKey());
            String func = parts[0];
            double[] v = e.getValue();
            String value;
            switch (func) {
                case "count": value = String.valueOf((long) v[0]); break;
                case "sum": value = String.valueOf(v[1]); break;
                case "avg": case "mean": value = v[0] > 0 ? String.valueOf(v[1] / v[0]) : "0"; break;
                case "min": value = String.valueOf(v[2]); break;
                case "max": value = String.valueOf(v[3]); break;
                default: continue;
            }
            out.add(com.ontomind.oxirs.grpc.Triple.newBuilder()
                    .setSubject(parts[1])
                    .setPredicate(parts[2])
                    .setObject(value)
                    .setIsLiteral(true)
                    .build());
        }
        return out;
    }

    /**
     * 把聚合规则产出的聚合事实（combineAggregates 的结果）计入逐规则命中数。
     * RuleAggregate 消息不带 rule 标识，只能靠 head 谓词 URI 反查规则名：聚合事实的
     * predicate 就是聚合规则 head 谓词，与 fcProfiles 的 headPredicates 对齐。
     */
    private void accumulateAggregateRuleHits(
            java.util.List<com.ontomind.oxirs.grpc.Triple> aggTriples,
            java.util.List<RuleProfile> fcProfiles,
            java.util.Map<String, Integer> ruleHits) {
        if (aggTriples == null || aggTriples.isEmpty() || ruleHits == null) return;
        java.util.Map<String, String> headToRule = new java.util.LinkedHashMap<>();
        for (RuleProfile p : fcProfiles) {
            String name = ruleDisplayName(p);
            for (String headPred : p.getHeadPredicates()) {
                if (headPred != null && !headPred.isBlank()) headToRule.putIfAbsent(headPred, name);
            }
        }
        for (com.ontomind.oxirs.grpc.Triple t : aggTriples) {
            String ruleName = headToRule.get(t.getPredicate());
            if (ruleName != null) ruleHits.merge(ruleName, 1, Integer::sum);
        }
    }

    /**
     * 把聚合规则产出的聚合事实（sum/count/avg/min/max）写入 per-rule 溯源图。
     * <p>聚合结果走 OxiRS 的 aggregates 字段而非 per_rule_inferred，主物化写回了主图却漏了溯源，
     * 导致「实例数据浏览」的 SWRL来源 列为空。这里按 head 谓词反查规则名（与
     * {@link #accumulateAggregateRuleHits} 同口径）归入对应规则溯源图。</p>
     */
    private void captureAggregateProvenance(String tenantId, String ontologyId, Model aggModel,
                                            java.util.List<RuleProfile> fcProfiles, boolean replace) {
        if (provenanceService == null || aggModel == null || aggModel.isEmpty() || fcProfiles == null) return;
        try {
            java.util.Map<String, String> headToRule = new java.util.LinkedHashMap<>();
            for (RuleProfile p : fcProfiles) {
                String name = ruleDisplayName(p);
                for (String headPred : p.getHeadPredicates()) {
                    if (headPred != null && !headPred.isBlank()) headToRule.putIfAbsent(headPred, name);
                }
            }
            java.util.Map<String, Model> perRule = new java.util.LinkedHashMap<>();
            StmtIterator it = aggModel.listStatements();
            while (it.hasNext()) {
                Statement st = it.next();
                String ruleName = headToRule.get(st.getPredicate().getURI());
                if (ruleName == null) continue;
                perRule.computeIfAbsent(ruleName, k -> ModelFactory.createDefaultModel()).add(st);
            }
            it.close();
            if (!perRule.isEmpty()) {
                provenanceService.captureIncremental(tenantId, ontologyId, perRule, replace);
            }
        } catch (Exception e) {
            log.warn("[Jena-SWRL] 聚合规则溯源写回失败（不影响主流程）: {}", e.getMessage());
        }
    }

    /**
     * 获取指定本体的 FC (Forward-Chaining) gRPC 规则列表，用于 OxiRS 增量推理。
     * 返回空列表表示该本体没有 FC 规则或分类失败，增量推理将跳过。
     */
    private List<com.ontomind.oxirs.grpc.Rule> getFcGrpcRules(String tenantId, String ontologyId) {
        if (oxirsClient == null || !oxirsClient.isEnabled()) {
            return Collections.emptyList();
        }
        try {
            Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
            tdb2Dataset.begin(ReadWrite.READ);
            Model tdb2Model;
            try {
                tdb2Model = tdb2Dataset.getNamedModel(ontologyId);
                if (tdb2Model.isEmpty()) {
                    return Collections.emptyList();
                }
                Model baseModel = ModelFactory.createDefaultModel();
                baseModel.add(tdb2Model);
                SwrlRuleClassifier.ClassificationResult classification = swrlClassifier.classify(baseModel);
                if (classification.getFcRules().isEmpty()) {
                    return Collections.emptyList();
                }
                return convertProfilesToGrpcRules(classification.getFcRules(), baseModel);
            } finally {
                tdb2Dataset.end();
            }
        } catch (Exception e) {
            log.warn("[Incremental] 获取 FC 规则失败: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 将 TDB2 Model 中的 SWRL 规则（swrl:Imp）转换为 Jena GenericRuleReasoner Rule 列表
     */
    private Map<String, Rule> convertSwrlToJenaRules(Model model) {
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Resource classAtomType = ResourceFactory.createResource(SWRL_NS + "ClassAtom");
        Resource dataPropAtomType = ResourceFactory.createResource(SWRL_NS + "DatavaluedPropertyAtom");
        Resource indPropAtomType = ResourceFactory.createResource(SWRL_NS + "IndividualPropertyAtom");
        Resource objPropAtomType2 = ResourceFactory.createResource(SWRL_NS + "ObjectPropertyAtom");
        Resource builtinAtomType = ResourceFactory.createResource(SWRL_NS + "BuiltinAtom");
        Resource variableType = ResourceFactory.createResource(SWRL_NS + "Variable");

        Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        Property swrlHead = ResourceFactory.createProperty(SWRL_NS + "head");
        Property classPred = ResourceFactory.createProperty(SWRL_NS + "classPredicate");
        Property propertyPred = ResourceFactory.createProperty(SWRL_NS + "propertyPredicate");
        Property arg1 = ResourceFactory.createProperty(SWRL_NS + "argument1");
        Property arg2 = ResourceFactory.createProperty(SWRL_NS + "argument2");
        Property builtinAttr = ResourceFactory.createProperty(SWRL_NS + "builtin");
        Property argumentsProp = ResourceFactory.createProperty(SWRL_NS + "arguments");

        String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
        Property rdfFirst = ResourceFactory.createProperty(rdfNs + "first");
        Property rdfRest = ResourceFactory.createProperty(rdfNs + "rest");
        Resource rdfNil = ResourceFactory.createResource(rdfNs + "nil");

        List<Resource> swrlImps = model.listResourcesWithProperty(RDF.type, swrlImpType).toList();
        Map<String, Rule> ruleByUri = new LinkedHashMap<>();

        for (Resource swrlImp : swrlImps) {
            try {
                String ruleName = jenaSafeRuleName(swrlImp.getURI());

                List<Resource> bodyAtoms = traverseRdfList(model, swrlImp.getProperty(swrlBody),
                        rdfFirst, rdfRest, rdfNil);
                List<Resource> headAtoms = traverseRdfList(model, swrlImp.getProperty(swrlHead),
                        rdfFirst, rdfRest, rdfNil);

                if (bodyAtoms.isEmpty() && headAtoms.isEmpty()) continue;

                List<String> bodyClauses = new ArrayList<>();
                List<String> headClauses = new ArrayList<>();

                // 重置临时变量计数器（每个 SWRL Imp 独立计数）
                tmpVarCounter.get().set(0);

                for (Resource atom : bodyAtoms) {
                    java.util.List<String> clauses = convertAtomToJenaClause(model, atom, classAtomType,
                            dataPropAtomType, indPropAtomType, objPropAtomType2, builtinAtomType, variableType,
                            classPred, propertyPred, arg1, arg2,
                            builtinAttr, argumentsProp, rdfFirst, rdfRest, rdfNil, true);
                    if (clauses != null) bodyClauses.addAll(clauses);
                }

                for (Resource atom : headAtoms) {
                    java.util.List<String> clauses = convertAtomToJenaClause(model, atom, classAtomType,
                            dataPropAtomType, indPropAtomType, objPropAtomType2, builtinAtomType, variableType,
                            classPred, propertyPred, arg1, arg2,
                            builtinAttr, argumentsProp, rdfFirst, rdfRest, rdfNil, true);
                    if (clauses != null) headClauses.addAll(clauses);
                }

                String bodyStr = String.join(" ", bodyClauses);
                String headStr = String.join(" ", headClauses);
                String ruleStr = "[" + ruleName + ": " + bodyStr + " -> " + headStr + "]";

                log.info("[Jena-SWRL] 转换规则: {}", ruleStr);
                Rule rule = Rule.parseRule(ruleStr);
                if (swrlImp.getURI() != null) {
                    ruleByUri.put(swrlImp.getURI(), rule);
                }
            } catch (Exception e) {
                log.warn("[Jena-SWRL] SWRL 规则转换失败: imp={}, error={}",
                        swrlImp.getURI(), e.getMessage());
            }
        }

        return ruleByUri;
    }

    /** 遍历 rdf:first/rdf:rest 链表，返回有序的资源列表 */
    private List<Resource> traverseRdfList(Model model, Statement listStmt,
                                           Property rdfFirst, Property rdfRest, Resource rdfNil) {
        List<Resource> items = new ArrayList<>();
        if (listStmt == null || !listStmt.getObject().isResource()) return items;

        Resource current = listStmt.getResource();
        Set<Resource> visited = new HashSet<>();
        while (current != null && !current.equals(rdfNil)) {
            if (!visited.add(current)) {
                log.warn("[Jena-SWRL] rdf:List 成环：节点 {} 环回到已访问节点", current);
                break;
            }
            Statement firstStmt = current.getProperty(rdfFirst);
            if (firstStmt != null && firstStmt.getObject().isResource()) {
                items.add(firstStmt.getResource());
            }
            // 多 rest 检测：skolemization 合并空白节点会在 TDB2 图里产生一个节点多个 rdf:rest，
            // getProperty 只取其一（非确定）→ 每次 run 原子顺序/数量不同。这里打全量 rest 便于定位。
            java.util.List<Resource> rests = new java.util.ArrayList<>();
            for (StmtIterator rit = current.listProperties(rdfRest); rit.hasNext(); ) {
                RDFNode o = rit.next().getObject();
                if (o.isResource()) rests.add(o.asResource());
            }
            if (rests.size() > 1) {
                log.warn("[Jena-SWRL] rdf:List 多 rest：节点 {} 有 {} 个 rest：{}", current, rests.size(), rests);
            }
            Statement restStmt = current.getProperty(rdfRest);
            if (restStmt != null && restStmt.getObject().isResource()) {
                current = restStmt.getResource();
            } else {
                break;
            }
        }
        return items;
    }

    /** 将单个 SWRL 原子转换为 Jena 规则子句（可返回多个，因多参数 builtin 会拆分为链式子句） */
    private java.util.List<String> convertAtomToJenaClause(Model model, Resource atom,
                                           Resource classAtomType, Resource dataPropAtomType,
                                           Resource indPropAtomType, Resource objPropAtomType,
                                           Resource builtinAtomType,
                                           Resource variableType,
                                           Property classPred, Property propertyPred,
                                           Property arg1, Property arg2,
                                           Property builtinAttr, Property argumentsProp,
                                           Property rdfFirst, Property rdfRest, Resource rdfNil,
                                           boolean reorderForJena) {
        Statement typeStmt = atom.getProperty(RDF.type);
        if (typeStmt == null || !typeStmt.getObject().isResource()) return null;
        String typeUri = typeStmt.getResource().getURI();

        if (typeUri.equals(classAtomType.getURI())) {
            String clsIri = getResourceIri(atom, classPred);
            // 第 1 位既可能是变量（?x rdf:type :C），也可能是常量个体（:Anom_Vib rdf:type :Anomaly）
            String arg = getSwrlArgAsValue(model, atom, arg1, variableType);
            return (clsIri != null && arg != null) ? List.of("(" + arg + " rdf:type <" + clsIri + ">)") : null;
        }

        if (typeUri.equals(indPropAtomType.getURI()) || typeUri.equals(objPropAtomType.getURI())) {
            String propIri = getResourceIri(atom, propertyPred);
            // 第 1 位（主体）同样可能是常量个体，须与第 2 位一致区分变量/常量，不能一律当变量
            String v1 = getSwrlArgAsValue(model, atom, arg1, variableType);
            String v2 = getSwrlArgAsValue(model, atom, arg2, variableType);
            return (propIri != null && v1 != null && v2 != null)
                    ? List.of("(" + v1 + " <" + propIri + "> " + v2 + ")") : null;
        }

        if (typeUri.equals(dataPropAtomType.getURI())) {
            String propIri = getResourceIri(atom, propertyPred);
            String v1 = getSwrlArgAsValue(model, atom, arg1, variableType);
            String v2 = getSwrlArgAsValue(model, atom, arg2, variableType);
            return (propIri != null && v1 != null && v2 != null)
                    ? List.of("(" + v1 + " <" + propIri + "> " + v2 + ")") : null;
        }

        if (typeUri.equals(builtinAtomType.getURI())) {
            return convertBuiltinAtom(model, atom, builtinAttr, argumentsProp,
                    rdfFirst, rdfRest, rdfNil, variableType, reorderForJena);
        }

        return null;
    }

    /** 临时变量计数器（每轮 SWRL→Jena 转换期间复用） */
    private static final ThreadLocal<java.util.concurrent.atomic.AtomicInteger> tmpVarCounter =
            ThreadLocal.withInitial(() -> new java.util.concurrent.atomic.AtomicInteger(0));

    /** 将 SWRL BuiltinAtom 转换为 Jena builtin 调用子句（可返回多个子句） */
    private java.util.List<String> convertBuiltinAtom(Model model, Resource atom,
                                      Property builtinAttr, Property argumentsProp,
                                      Property rdfFirst, Property rdfRest, Resource rdfNil,
                                      Resource variableType, boolean reorderForJena) {
        Statement builtinStmt = atom.getProperty(builtinAttr);
        if (builtinStmt == null || !builtinStmt.getObject().isResource()) return List.of();
        String builtinUri = builtinStmt.getResource().getURI();

        // 防御：同一原子出现多份 swrl:builtin（TTL 里 Atom_XX 撞车），说明旧 SWRL 段没 strip 干净，
        // builtin 参数会串成别的规则的原子 IRI（变量被写成别的原子），静默 0 命中/产错。
        // 此处明确告警并跳过该原子，避免错误推断；根治在 OntologyController.stripSwrlSection 兜底。
        int builtinCount = 0;
        for (java.util.Iterator<Statement> it = atom.listProperties(builtinAttr); it.hasNext(); it.next()) builtinCount++;
        if (builtinCount > 1) {
            log.warn("[Jena-SWRL] 跳过损坏的 builtin 原子（swrl:builtin 重复 {} 份，builtin={}）: {} —— 根因是 TTL 旧 SWRL 段未 strip 干净，需重新生成 TTL",
                    builtinCount, builtinUri, atom);
            return List.of();
        }

        // 诊断：dump builtin atom 的完整 RDF 及其 swrl:arguments 列表元素，定位 LLM 生成的 SWRL 参数表示
        // （变量 / 字面量 / 匿名节点+rdf:value / 命名资源）
        if (log.isInfoEnabled()) {
            StringBuilder diag = new StringBuilder("[BuiltinAtom-diag] builtin=").append(builtinUri).append("  atomRDF=");
            for (java.util.Iterator<Statement> it = atom.listProperties(); it.hasNext(); ) {
                diag.append('[').append(it.next()).append("] ");
            }
            Statement diagArgs = atom.getProperty(argumentsProp);
            if (diagArgs != null && diagArgs.getObject().isResource()) {
                diag.append("  args=");
                Resource cur = diagArgs.getResource();
                java.util.Set<Resource> seen = new java.util.HashSet<>();
                int idx = 0;
                while (cur != null && !cur.equals(rdfNil) && seen.add(cur)) {
                    Statement fs = cur.getProperty(rdfFirst);
                    if (fs != null) {
                        RDFNode n = fs.getObject();
                        diag.append("arg").append(idx).append("=");
                        if (n.isLiteral()) {
                            diag.append("LIT:").append(n);
                        } else if (n.isAnon()) {
                            diag.append("ANON:").append(n.asResource().getId()).append("{");
                            for (java.util.Iterator<Statement> pi = n.asResource().listProperties(); pi.hasNext(); ) {
                                diag.append(pi.next()).append(";");
                            }
                            diag.append("}");
                        } else {
                            diag.append("URI:").append(n);
                        }
                        diag.append("  ");
                    }
                    Statement rs = cur.getProperty(rdfRest);
                    cur = (rs != null && rs.getObject().isResource()) ? rs.getResource() : null;
                    idx++;
                }
            }
            log.info("{}", diag);
        }

        // 对于 OxiRS 路径（reorderForJena=false），使用原始 SWRL builtin 名（如 abs, concat）
        // OxiRS 原生支持所有标准 SWRL builtin，不需要 Jena 自定义名
        String jenaBuiltin;
        if (!reorderForJena) {
            jenaBuiltin = builtinUri.contains("#") ? builtinUri.substring(builtinUri.lastIndexOf('#') + 1) : builtinUri;
        } else {
            jenaBuiltin = mapSwrlBuiltin(builtinUri);
        }
        if (jenaBuiltin == null) {
            // 聚合内置（sum/count/avg/mean/min/max）由 OxiRS 侧按 head 主语归约；
            // swrlx 日期时间函数（now/dateAdd/year/month/day…）由 OxiRS 原生求值。
            // 二者 Jena 兜底都不支持、丢弃属预期，不打误导性 WARN（每次物化会刷几十条）。
            if (builtinUri.startsWith(OntologyNamespaces.SWRLX_NS)) {
                log.debug("[Jena-SWRL] swrlx builtin 由 OxiRS 原生求值，Jena 转换跳过: {}", builtinUri);
            } else if (!isAggregateBuiltinUri(builtinUri)) {
                log.warn("[Jena-SWRL] 不支持的 SWRL builtin: {}", builtinUri);
            }
            return List.of();
        }

        // 遍历 swrl:arguments RDF 列表获取参数
        List<String> argStrs = new ArrayList<>();
        Statement argsListStmt = atom.getProperty(argumentsProp);
        if (argsListStmt != null && argsListStmt.getObject().isResource()) {
            Resource current = argsListStmt.getResource();
            Set<Resource> visited = new HashSet<>();
            while (current != null && !current.equals(rdfNil)) {
                if (!visited.add(current)) break;
                Statement firstStmt = current.getProperty(rdfFirst);
                if (firstStmt != null) {
                    String arg = rdfNodeToJenaValue(firstStmt.getObject(), model, variableType);
                    if (arg != null) argStrs.add(arg);
                }
                Statement restStmt = current.getProperty(rdfRest);
                if (restStmt != null && restStmt.getObject().isResource()) {
                    current = restStmt.getResource();
                } else {
                    break;
                }
            }
        }

        // SWRL builtins: result FIRST. Jena builtins: result LAST.
        // Only reorder for Jena path; OxiRS expects SWRL order.
        if (reorderForJena && argStrs.size() >= 2) {
            String swrlBuiltinLocal = builtinUri.substring(builtinUri.lastIndexOf('#') + 1);
            if (swrlBuiltinLocal.equals("concat")) {
                // SWRL concat: (arg1, arg2, ..., result) → Jena strConcat: (result, arg1, arg2, ...)
                String resultVar = argStrs.remove(argStrs.size() - 1);
                argStrs.add(0, resultVar);
            } else if (swrlBuiltinLocal.equals("add") || swrlBuiltinLocal.equals("multiply")) {
                // SWRL: result is args[0], move it to the end (Jena convention)
                List<String> reordered = new ArrayList<>(argStrs.subList(1, argStrs.size()));
                reordered.add(argStrs.get(0));
                argStrs = reordered;
                // Jena sum/product builtin 只接受 3 个参数。
                // 多参数（>3）需拆分为链式 3 参数调用：
                //   sum(a,b,c,d,result) → sum(a,b,__t0) sum(__t0,c,__t1) sum(__t1,d,result)
                if (argStrs.size() > 3) {
                    java.util.List<String> clauses = new java.util.ArrayList<>();
                    String prevTmp = argStrs.get(0); // first input
                    int counter = tmpVarCounter.get().getAndIncrement();
                    for (int i = 1; i < argStrs.size() - 1; i++) {
                        String tmpVar = (i == argStrs.size() - 2)
                                ? argStrs.get(argStrs.size() - 1) // last one → actual result var
                                : ("?__swrl_t" + counter + "_" + i);
                        clauses.add(jenaBuiltin + "(" + prevTmp + ", " + argStrs.get(i) + ", " + tmpVar + ")");
                        prevTmp = tmpVar;
                    }
                    return clauses;
                }
            } else if (argStrs.size() == 3
                    && (swrlBuiltinLocal.equals("subtract") || swrlBuiltinLocal.equals("divide"))) {
                // Jena difference/quotient: args[2] = args[0] OP args[1]
                argStrs = List.of(argStrs.get(1), argStrs.get(2), argStrs.get(0));
            }
            // 注意：comparison builtins (equal, notEqual, greaterThan, lessThan, ge, le)
            // 在 SWRL 和 Jena 中参数顺序一致（都是 input, input），无需 reorder
        }

        return List.of(jenaBuiltin + "(" + String.join(", ", argStrs) + ")");
    }

    /** SWRL builtin IRI → Jena builtin 名称映射 */
    private String mapSwrlBuiltin(String builtinUri) {
        // 内置数学/比较 builtins
        if (builtinUri.equals(SWRLB_NS + "greaterThan")) return "greaterThan";
        if (builtinUri.equals(SWRLB_NS + "lessThan")) return "lessThan";
        if (builtinUri.equals(SWRLB_NS + "lessThanOrEqual")) return "le";
        if (builtinUri.equals(SWRLB_NS + "greaterThanOrEqual")) return "ge";
        if (builtinUri.equals(SWRLB_NS + "equal")) return "ontomindEqual";
        if (builtinUri.equals(SWRLB_NS + "notEqual")) return "notEqual";
        if (builtinUri.equals(SWRLB_NS + "add")) return "sum";
        if (builtinUri.equals(SWRLB_NS + "subtract")) return "difference";
        if (builtinUri.equals(SWRLB_NS + "multiply")) return "product";
        if (builtinUri.equals(SWRLB_NS + "divide")) return "quotient";
        // 字符串 builtins（OxiRS 原生支持，Jena 需自定义 Builtin 或参数重排）
        if (builtinUri.equals(SWRLB_NS + "stringLength")) return "stringLength";
        if (builtinUri.equals(SWRLB_NS + "stringEqualIgnoreCase")) return "stringEqualIgnoreCase";
        if (builtinUri.equals(SWRLB_NS + "bound")) return "swrlBound";
        if (builtinUri.equals(SWRLB_NS + "concat")) return "strConcat";
        if (builtinUri.equals(SWRLB_NS + "contains")) return "swrlStrContains";
        if (builtinUri.equals(SWRLB_NS + "abs")) return "swrlAbs";
        if (builtinUri.equals(SWRLB_NS + "not")) return "swrlNot";
        return null;
    }

    /** 聚合内置（sum/count/avg/mean/min/max）：Jena 兜底无对应 functor，归约由 OxiRS 侧完成，丢弃属预期。 */
    private boolean isAggregateBuiltinUri(String builtinUri) {
        if (builtinUri == null) return false;
        return builtinUri.equals(SWRLB_NS + "count") || builtinUri.equals(SWRLB_NS + "sum")
                || builtinUri.equals(SWRLB_NS + "avg") || builtinUri.equals(SWRLB_NS + "mean")
                || builtinUri.equals(SWRLB_NS + "min") || builtinUri.equals(SWRLB_NS + "max");
    }

    /** 获取资源的 IRI 字符串 */
    private String getResourceIri(Resource subject, Property predicate) {
        Statement stmt = subject.getProperty(predicate);
        if (stmt != null && stmt.getObject().isResource()) {
            return stmt.getResource().getURI();
        }
        return null;
    }

    /** 获取 SWRL 参数作为 Jena 值（变量 ?x / 字面量 "值" / 命名个体 <IRI>）*/
    private String getSwrlArgAsValue(Model model, Resource subject, Property argProp,
                                     Resource variableType) {
        Statement stmt = subject.getProperty(argProp);
        if (stmt == null) return null;
        RDFNode node = stmt.getObject();
        return rdfNodeToJenaValue(node, model, variableType);
    }

    /** 将 RDFNode 转换为 Jena 规则中的值表示 */
    private String rdfNodeToJenaValue(RDFNode node, Model model, Resource variableType) {
        if (node.isLiteral()) {
            Literal lit = node.asLiteral();
            String dtUri = lit.getDatatypeURI();
            String lex = lit.getString()
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"");
            // 数值类型 → "VAL"^^xsd:TYPE（Jena GenericRuleReasoner 和 OxiRS 均可处理）
            if (dtUri != null && isNumericDatatype(dtUri)) {
                String xsdLocal = dtUri.substring(dtUri.lastIndexOf('#') + 1);
                return "\"" + lex + "\"^^xsd:" + xsdLocal;
            }
            return "\"" + lex + "\"";
        }
        if (node.isResource()) {
            Resource res = node.asResource();
            // 变量
            if (model.contains(res, RDF.type, variableType)) {
                String local = getLocalName(res.getURI());
                return "?" + sanitizeVarName(local != null ? local : res.getId().getLabelString());
            }
            // 匿名变量
            if (res.isAnon()) {
                String label = res.getId().getLabelString();
                return "?" + (label != null ? sanitizeVarName(label) : "anon");
            }
            // 变量：URI 中包含 /variable# 或 /Variable# 模式（部分 TTL 序列化省略了 rdf:type swrl:Variable）
            String uri = res.getURI();
            if (uri != null) {
                String local = getLocalName(uri);
                if (local != null && (uri.contains("/variable#") || uri.contains("/Variable#"))) {
                    return "?" + sanitizeVarName(local);
                }
                // 变量：local name 以 Var_ 开头（LLM Protégé 约定，如 :Var_score）。
                // addSwrlVariableDeclarations 混用 var:/: 前缀时会声明错命名空间，或 LLM 直接缺 swrl:Variable 声明，
                // 此时按 Var_ 前缀兜底识别，避免被当成命名资源 <...#Var_score> 导致规则恒 0 触发。
                if (local != null && local.startsWith("Var_")) {
                    return "?" + sanitizeVarName(local);
                }
                // 解析 rdf:value 间接引用（如 :Arg_X_bodyY_Z a rdf:Statement ; rdf:value "90"^^xsd:string）
                // SWRL builtin 常量参数可能被 LLM 编码为包装资源，需提取真实字面量值
                if (res.hasProperty(RDF.value)) {
                    RDFNode valNode = res.getProperty(RDF.value).getObject();
                    return rdfNodeToJenaValue(valNode, model, variableType);
                }
            }
            // 命名资源 → IRI 引用
            return "<" + res.getURI() + ">";
        }
        return null;
    }

    /** 判断是否为数值型 XSD 数据类型 */
    private boolean isNumericDatatype(String dtUri) {
        String xsd = "http://www.w3.org/2001/XMLSchema#";
        return dtUri.equals(xsd + "integer") || dtUri.equals(xsd + "int")
                || dtUri.equals(xsd + "long") || dtUri.equals(xsd + "short")
                || dtUri.equals(xsd + "decimal") || dtUri.equals(xsd + "float")
                || dtUri.equals(xsd + "double");
    }

    /** 从 IRI 提取本地名 */
    private String getLocalName(String uri) {
        if (uri == null) return null;
        int hash = uri.lastIndexOf('#');
        int slash = uri.lastIndexOf('/');
        int sep = Math.max(hash, slash);
        return sep >= 0 && sep < uri.length() - 1 ? uri.substring(sep + 1) : uri;
    }

    /**
     * 从 SWRL Imp URI 派生一个 Jena 规则名（ASCII + 唯一）。
     *
     * <p>不能用中文名：中文规则名会被 ASCII 消毒压成 {@code ______}，导致不同规则
     * 在 Jena 兜底溯源（{@code ProvenanceService.captureJena}）里互相覆盖。Jena 规则名不能含
     * {@code ':'}（Jena 用 {@code ':'} 分隔 name 与 body），故取本地名并消毒，再追加短哈希
     * 保证跨命名空间唯一（{@code String.hashCode} 确定，跨重物化稳定，溯源图 key 可复现）。</p>
     */
    private String jenaSafeRuleName(String ruleId) {
        if (ruleId == null || ruleId.isBlank()) return "rule";
        String local = ruleId;
        int idx = Math.max(ruleId.lastIndexOf('#'), ruleId.lastIndexOf('/'));
        if (idx >= 0 && idx + 1 < ruleId.length()) {
            local = ruleId.substring(idx + 1);
        }
        String safe = local.replaceAll("[^a-zA-Z0-9_-]", "_");
        if (safe.isBlank()) safe = "rule";
        if (Character.isDigit(safe.charAt(0))) safe = "r_" + safe;
        return safe + "_" + Integer.toHexString(ruleId.hashCode() & 0xffff);
    }

    /** 清理变量名（确保 Jena 规则兼容） */
    private String sanitizeVarName(String name) {
        if (name == null || name.isBlank()) return "v";
        if (name.startsWith("Var_")) name = name.substring(4);
        return name.replaceAll("[^a-zA-Z0-9_]", "_");
    }

    /** 从 Jena Rule 的 head(ispHead=true) 或 body(ispHead=false) 中提取属性 IRI */
    private java.util.Set<String> extractPropertyRefs(Rule rule, boolean isHead) {
        java.util.Set<String> props = new java.util.LinkedHashSet<>();
        // 使用 rule.toString() 而非 getHead().toString()，因为后者对 ClauseEntry[] 返回 Java 数组引用
        String ruleStr = rule.toString();
        int arrowIdx = ruleStr.indexOf(" -> ");
        String text;
        if (isHead && arrowIdx > 0) {
            text = ruleStr.substring(arrowIdx + 4);  // head 部分（" -> " 之后）
        } else if (!isHead && arrowIdx > 0) {
            text = ruleStr.substring(0, arrowIdx);   // body 部分（" -> " 之前）
        } else {
            text = ruleStr;  // 无箭头时使用整条规则文本
        }
        // 匹配 (?var <propUri> ?var) 和 (?var <propUri> "literal"/'literal') 形式
        // Jena Rule.toString() 对字面量可能用双引号或单引号，需同时兼容
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\(\\?\\w+ <([^>]+)> (\\?\\w+|['\"][^'\"]*['\"](?:\\^\\^[^)]+)?|[0-9]+\\.?[0-9]*)\\)").matcher(text);
        while (m.find()) props.add(m.group(1));
        return props;
    }

    /** 判断规则是否自引用：head 中至少有一个属性也出现在 body 中。
     *  自引用规则（如 sum(?cur, 5, ?new) → 同一个属性）在前向链式推理中会被反复触发，
     *  导致事实爆炸而非收敛，需要在兜底路径中单独处理。 */
    private boolean isSelfReferencingRule(Rule rule) {
        java.util.Set<String> headProps = extractPropertyRefs(rule, true);
        java.util.Set<String> bodyProps = extractPropertyRefs(rule, false);
        for (String hp : headProps) {
            if (bodyProps.contains(hp)) return true;
        }
        return false;
    }

    /** 判断规则体是否含 builtin（Functor）。Jena 前向链对带 builtin 的规则在
     *  {@code FRuleEngine.matchClauseList} 里反复求值/匹配，自连接 + builtin 会组合爆炸
     *  （jstack 栈顶 {@code Functor.isFunctor → matchClauseList} 无限递归烧 CPU）。
     *  这类规则主物化已按 FC/BC 分类处理，溯源归因按规则单跑同样会爆炸，故跳过。 */
    private boolean ruleHasBuiltin(Rule rule) {
        if (rule == null) return false;
        for (Object clause : rule.getBody()) {
            if (clause instanceof org.apache.jena.reasoner.rulesys.Functor) return true;
        }
        return false;
    }

    /**
     * 规则 body 是否含「Jena 规则转换会丢弃 / SPARQL 兜底无法正确表达」的 builtin。
     * <p>{@code convertSwrlToJenaRules} 用 {@link #mapSwrlBuiltin} 映射 builtin，未映射的
     * （swrlx: 日期时间、聚合 sum/count/avg、其余未支持的标准 builtin）会被静默丢弃。
     * 用这种残缺规则做 SPARQL 求值：日期约束消失 → 结果过宽；聚合结果变量未绑定 → 恒空。
     * 因此这类规则必须跳过 SPARQL 兜底，交由 OxiRS 原生求值。</p>
     */
    private boolean hasSparqlUnsafeBuiltin(Model model, RuleProfile profile) {
        if (model == null || profile == null || profile.getRuleId() == null) return false;
        try {
            Resource imp = model.getResource(profile.getRuleId());
            Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
            Property rdfFirst = ResourceFactory.createProperty(RDF_NS + "first");
            Property rdfRest = ResourceFactory.createProperty(RDF_NS + "rest");
            Resource rdfNil = ResourceFactory.createResource(RDF_NS + "nil");
            Property builtinAttr = ResourceFactory.createProperty(SWRL_NS + "builtin");
            for (Resource atom : traverseRdfList(model, imp.getProperty(swrlBody),
                    rdfFirst, rdfRest, rdfNil)) {
                Statement st = atom.getProperty(builtinAttr);
                if (st == null || !st.getObject().isResource()) continue;
                String uri = st.getResource().getURI();
                if (uri == null) continue;
                if (uri.startsWith(OntologyNamespaces.SWRLX_NS)) return true;
                if (isAggregateBuiltinUri(uri)) return true;
                if (mapSwrlBuiltin(uri) == null) return true;
            }
        } catch (Exception e) {
            // 规则结构异常时保守跳过 SPARQL 兜底：残缺规则跑出错误结果比不跑更糟。
            return true;
        }
        return false;
    }

    /** 判断规则体是否自连接：同一类谓词（rdf:type C）绑定 ≥2 个不同变量（如 ?r rdf:type C、?rPrev rdf:type C），
     *  前向链会产生笛卡尔积 O(N²)。 */
    private boolean isSelfJoinRule(Rule rule) {
        return findSelfJoinVars(rule) != null;
    }

    /** 返回自连接同一类的所有变量名（如 {"r", "rPrev"}，三个以上同类变量时也全返回），非自连接返回 null。 */
    private java.util.List<String> findSelfJoinVars(Rule rule) {
        if (rule == null) return null;
        java.util.Map<String, java.util.Set<String>> classVars = new java.util.LinkedHashMap<>();
        for (Object clause : rule.getBody()) {
            // 规则 body 原子是 TriplePattern（实现 ClauseEntry），不是 graph.Triple；
            // 统一走 ruleAtomNodes，否则规则体被当成空 → 自连接恒 false（旧实现即因此失效）。
            Node[] spo = ruleAtomNodes(clause);
            if (spo == null) continue;
            Node s = spo[0], p = spo[1], o = spo[2];
            if (!(p.isURI() && p.getURI().equals(RDF.type.getURI()))) continue;
            if (!s.isVariable() || !o.isURI()) continue;
            classVars.computeIfAbsent(o.getURI(), k -> new java.util.LinkedHashSet<>()).add(ruleVarName(s));
        }
        // 收集完所有类原子后，返回第一个 ≥2 变量的同类变量组（全部变量，三个以上也全返回）
        for (java.util.Set<String> vars : classVars.values()) {
            if (vars.size() >= 2) {
                return new java.util.ArrayList<>(vars);
            }
        }
        return null;
    }

    /** 生成自连接变量的两两 != 过滤（如 ?r != ?rPrev && ?r != ?rNext && ?rPrev != ?rNext）。非自连接返回 null。 */
    private String selfJoinDistinctFilter(java.util.List<String> vars) {
        if (vars == null || vars.size() < 2) return null;
        StringBuilder sb = new StringBuilder("  FILTER(");
        boolean first = true;
        for (int i = 0; i < vars.size(); i++) {
            for (int j = i + 1; j < vars.size(); j++) {
                if (!first) sb.append(" && ");
                sb.append("?").append(vars.get(i)).append(" != ?").append(vars.get(j));
                first = false;
            }
        }
        sb.append(")\n");
        return sb.toString();
    }

    /** 自连接 + builtin 规则在 Java 侧用 SPARQL 求值（ARQ 自带索引/hash join 优化），
     *  规避 OxiRS 前向链对自连接笛卡尔积触发 max_bindings 守卫跳过（0 推断）的漏推。
     *  只支持数学/比较类 builtin，其余返回 null 放弃；有结果数上限 + 超时双重护栏。 */
    private Model evaluateSelfJoinRuleViaSparql(Rule rule, Model data) {
        try {
            org.apache.jena.reasoner.rulesys.ClauseEntry[] body = rule.getBody();
            org.apache.jena.reasoner.rulesys.ClauseEntry[] head = rule.getHead();
            if (body == null || body.length == 0 || head == null || head.length == 0) return null;

            java.util.LinkedHashSet<String> headVars = new java.util.LinkedHashSet<>();
            for (org.apache.jena.reasoner.rulesys.ClauseEntry ce : head) {
                Node[] spo = ruleAtomNodes(ce);
                if (spo == null) continue;
                for (Node n : spo) if (n.isVariable()) headVars.add(ruleVarName(n));
            }
            if (headVars.isEmpty()) return null;

            // 头部变量必须能在 body 找到绑定来源：若聚合 sum/count 等 builtin 在 Jena 规则转换阶段被丢弃
            // （mapSwrlBuiltin 不映射聚合），head 的聚合结果变量恒未绑定，SPARQL 结果必为空且无约束的
            // 笛卡尔积可能跑到 120s 超时（每块空转十余分钟）。提前放弃，这类规则交由 OxiRS 求值。
            java.util.Set<String> bodyVars = new java.util.HashSet<>();
            for (org.apache.jena.reasoner.rulesys.ClauseEntry ce : body) {
                Node[] spo = ruleAtomNodes(ce);
                if (spo != null) {
                    for (Node n : spo) if (n.isVariable()) bodyVars.add(ruleVarName(n));
                } else if (ce instanceof org.apache.jena.reasoner.rulesys.Functor) {
                    for (Node arg : ((org.apache.jena.reasoner.rulesys.Functor) ce).getArgs()) {
                        if (arg.isVariable()) bodyVars.add(ruleVarName(arg));
                    }
                }
            }
            java.util.List<String> unboundHeadVars = headVars.stream()
                    .filter(v -> !bodyVars.contains(v)).collect(Collectors.toList());
            if (!unboundHeadVars.isEmpty()) {
                // debug：流式分块每块都会调用，info 会刷屏（一个超大库可达数百块）。
                log.debug("[Jena-SWRL] 自连接规则「{}」head 变量 {} 在 body 无绑定来源"
                        + "（聚合/日期 builtin 已在 Jena 规则转换时丢弃），跳过 SPARQL 求值，交由 OxiRS",
                        rule.getName(), unboundHeadVars);
                return null;
            }

            // 保持 body 原序逐条翻译（SPARQL 里 BIND/FILTER 是有序算子，顺序敏感）：
            // 1) 模式按原序 → builtin 的输出变量可被后面的模式继续使用（如 multiply(?z,..) 后再 (?z prop ?w)）；
            // 2) 自连接对 != 过滤 → 插在第一个 builtin 之前（自连接变量由前序类原子绑定），剔除 ?r==?rPrev 自比较；
            // 3) builtin 保持原序 → 链式依赖（如 multiply 产 ?half 再被 lessThan 消费）不被破坏。
            String sjFilter = selfJoinDistinctFilter(findSelfJoinVars(rule));
            StringBuilder where = new StringBuilder();
            boolean selfJoinFilterInserted = (sjFilter == null);
            for (org.apache.jena.reasoner.rulesys.ClauseEntry ce : body) {
                Node[] spo = ruleAtomNodes(ce);
                if (spo != null) {
                    where.append("  ").append(sparqlTerm(spo[0])).append(' ')
                         .append(sparqlTerm(spo[1])).append(' ')
                         .append(sparqlTerm(spo[2])).append(" .\n");
                } else if (ce instanceof org.apache.jena.reasoner.rulesys.Functor) {
                    if (!selfJoinFilterInserted) {
                        where.append(sjFilter);
                        selfJoinFilterInserted = true;
                    }
                    String f = sparqlBuiltin((org.apache.jena.reasoner.rulesys.Functor) ce);
                    if (f == null) {
                        log.warn("[Jena-SWRL] 自连接规则「{}」含不支持的 builtin「{}」，SPARQL 求值放弃该规则",
                                rule.getName(), ((org.apache.jena.reasoner.rulesys.Functor) ce).getName());
                        return null; // 不支持的 builtin → 放弃该规则
                    }
                    where.append(f);
                }
            }
            if (!selfJoinFilterInserted) {
                where.append(sjFilter);
            }
            String sel = String.join(" ", headVars.stream().map(v -> "?" + v).toList());
            int cap = Math.max(100_000, resolveOxirsMaxBindingsPerRule());
            Query query = QueryFactory.create("SELECT " + sel + " WHERE {\n" + where + "} LIMIT " + cap);

            Model out = ModelFactory.createDefaultModel();
            try (QueryExecution qe = QueryExecution.model(data).query(query)
                    .timeout(120_000, TimeUnit.MILLISECONDS).build()) {
                ResultSet rs = qe.execSelect();
                int guard = 0;
                while (rs.hasNext()) {
                    if (++guard > cap) {
                        log.warn("[Jena-SWRL] 自连接规则 SPARQL 求值结果超上限({})，截断: {}", cap, rule.getName());
                        break;
                    }
                    QuerySolution sol = rs.next();
                    for (org.apache.jena.reasoner.rulesys.ClauseEntry ce : head) {
                        Node[] spo = ruleAtomNodes(ce);
                        if (spo == null) continue;
                        RDFNode s = sparqlInstantiate(spo[0], sol);
                        RDFNode p = sparqlInstantiate(spo[1], sol);
                        RDFNode o = sparqlInstantiate(spo[2], sol);
                        if (s != null && s.isURIResource() && p != null && p.isURIResource() && o != null) {
                            out.add(ResourceFactory.createResource(s.asResource().getURI()),
                                    ResourceFactory.createProperty(p.asResource().getURI()), o);
                        }
                    }
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[Jena-SWRL] 自连接规则 SPARQL 求值失败: {} - {}", rule.getName(), e.getMessage());
            return null;
        }
    }

    /** 将 Jena Rule 的 Node 转成 SPARQL 术语（变量 ?x / URI <u> / 字面量，数值字面量直接裸写以参与算术）。 */
    private String sparqlTerm(Node n) {
        if (n.isVariable()) return "?" + ruleVarName(n);
        if (n.isURI()) return "<" + n.getURI() + ">";
        if (n.isLiteral()) {
            String lex = n.getLiteralLexicalForm();
            if (lex.matches("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")) return lex;
            return "\"" + lex.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return "?__unbound";
    }

    /** 将 Jena builtin Functor 转成 SPARQL BIND/FILTER。
     *  fcJenaRules 由 convertSwrlToJenaRules(reorderForJena=true) 构建，采用 Jena builtin 名 + 「结果在后」约定。 */
    private String sparqlBuiltin(org.apache.jena.reasoner.rulesys.Functor f) {
        String n = f.getName();
        Node[] a = f.getArgs();
        switch (n) {
            case "product": case "multiply":
                if (a.length < 3) return null;
                return "  BIND((" + sparqlTerm(a[0]) + " * " + sparqlTerm(a[1]) + ") AS " + sparqlTerm(a[2]) + ")\n";
            case "sum": case "add":
                if (a.length < 3) return null;
                return "  BIND((" + sparqlTerm(a[0]) + " + " + sparqlTerm(a[1]) + ") AS " + sparqlTerm(a[2]) + ")\n";
            case "difference": case "subtract":
                if (a.length < 3) return null;
                return "  BIND((" + sparqlTerm(a[0]) + " - " + sparqlTerm(a[1]) + ") AS " + sparqlTerm(a[2]) + ")\n";
            case "quotient": case "divide":
                if (a.length < 3) return null;
                return "  BIND((" + sparqlTerm(a[0]) + " / " + sparqlTerm(a[1]) + ") AS " + sparqlTerm(a[2]) + ")\n";
            case "lessThan":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " < " + sparqlTerm(a[1]) + ")\n";
            case "greaterThan":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " > " + sparqlTerm(a[1]) + ")\n";
            case "le": case "lessThanOrEqual":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " <= " + sparqlTerm(a[1]) + ")\n";
            case "ge": case "greaterThanOrEqual":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " >= " + sparqlTerm(a[1]) + ")\n";
            case "ontomindEqual": case "equal":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " = " + sparqlTerm(a[1]) + ")\n";
            case "notEqual":
                if (a.length < 2) return null;
                return "  FILTER(" + sparqlTerm(a[0]) + " != " + sparqlTerm(a[1]) + ")\n";
            // 字符串 builtin（Jena 名，convertSwrlToJenaRules 未对其做参数重排）
            case "strConcat": case "concat":
                // Jena strConcat: (result, arg1, arg2, ...) — result 在前
                if (a.length < 3) return null;
                StringBuilder cb = new StringBuilder();
                for (int i = 1; i < a.length; i++) {
                    if (i > 1) cb.append(", ");
                    cb.append(sparqlTerm(a[i]));
                }
                return "  BIND(CONCAT(" + cb + ") AS " + sparqlTerm(a[0]) + ")\n";
            case "swrlStrContains": case "contains":
                if (a.length < 2) return null;
                return "  FILTER(CONTAINS(" + sparqlTerm(a[0]) + ", " + sparqlTerm(a[1]) + "))\n";
            case "stringEqualIgnoreCase":
                if (a.length < 2) return null;
                return "  FILTER(LCASE(" + sparqlTerm(a[0]) + ") = LCASE(" + sparqlTerm(a[1]) + "))\n";
            case "swrlAbs": case "abs":
                if (a.length < 2) return null;
                return "  BIND(ABS(" + sparqlTerm(a[0]) + ") AS " + sparqlTerm(a[1]) + ")\n";
            // 绑定/长度 builtin
            case "swrlBound": case "bound":
                // swrlBound(?x, ...) → 全部参数已绑定才满足
                if (a.length < 1) return null;
                StringBuilder bb = new StringBuilder();
                for (int i = 0; i < a.length; i++) {
                    if (i > 0) bb.append(" && ");
                    bb.append("BOUND(").append(sparqlTerm(a[i])).append(")");
                }
                return "  FILTER(" + bb + ")\n";
            case "stringLength":
                // swrlb:stringLength(?str, ?len) → ?len = STRLEN(?str)（与 abs 一致：输入在前、结果在后）
                if (a.length < 2) return null;
                return "  BIND(STRLEN(" + sparqlTerm(a[0]) + ") AS " + sparqlTerm(a[1]) + ")\n";
            case "swrlNot": case "not":
                // swrlNot(?x) → 未绑定为真，否则取 EBV 的否定（布尔/数值语义与 SWRL 一致；字符串「false」在 SPARQL EBV 下视为真，属已知差异）
                if (a.length < 1) return null;
                return "  FILTER(!BOUND(" + sparqlTerm(a[0]) + ") || !(" + sparqlTerm(a[0]) + "))\n";
            default:
                return null;
        }
    }

    /** 将 SPARQL 结果绑定实例化为 RDFNode（变量取值 / URI 常量 / 字面量常量）。 */
    private RDFNode sparqlInstantiate(Node n, QuerySolution sol) {
        if (n.isVariable()) return sol.get(ruleVarName(n));
        if (n.isURI()) return ResourceFactory.createResource(n.getURI());
        if (n.isLiteral()) {
            String lex = n.getLiteralLexicalForm();
            String dt = n.getLiteralDatatypeURI();
            String lang = n.getLiteralLanguage();
            if (lang != null && !lang.isEmpty()) return ResourceFactory.createLangLiteral(lex, lang);
            if (dt != null && !dt.isEmpty()) {
                try {
                    return ResourceFactory.createTypedLiteral(lex,
                            org.apache.jena.datatypes.TypeMapper.getInstance().getSafeTypeByName(dt));
                } catch (Exception e) {
                    return ResourceFactory.createPlainLiteral(lex);
                }
            }
            return ResourceFactory.createPlainLiteral(lex);
        }
        return null;
    }

    /** 计算规则体中对象属性链的最大跳数（跨主语 join 深度）。
     *  返回 0=无对象属性链；1=一条对象属性 join（?x p ?y 且读 ?y 数据）；2=两跳链，以此类推。
     *  增量投影按「目标实例 → 对象属性 → 邻居」逐层扩展，链深度超过配置扩展跳数即可能漏推断。 */
    private int maxObjectPropChainDepth(Rule rule, java.util.Set<String> knownObjProps) {
        if (knownObjProps == null || knownObjProps.isEmpty()) return 0;
        String ruleStr = rule.toString();
        int arrowIdx = ruleStr.indexOf(" -> ");
        String body = arrowIdx > 0 ? ruleStr.substring(0, arrowIdx) : ruleStr;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+<([^>]+)>\\s+\\?(\\w+)\\)").matcher(body);
        java.util.List<String[]> edges = new java.util.ArrayList<>();
        java.util.Set<String> vars = new java.util.LinkedHashSet<>();
        while (m.find()) {
            if (!knownObjProps.contains(m.group(2))) continue;
            edges.add(new String[]{m.group(1), m.group(3)});
            vars.add(m.group(1));
            vars.add(m.group(3));
        }
        if (edges.isEmpty()) return 0;
        // 有向图最长路径（规则原子数极少，用不动点松弛；环最多自增一轮即被 guard 截断）
        java.util.Map<String, Integer> depth = new java.util.HashMap<>();
        for (String v : vars) depth.put(v, 0);
        boolean changed = true;
        int guard = vars.size() + 1;
        while (changed && guard-- > 0) {
            changed = false;
            for (String[] e : edges) {
                int nd = depth.get(e[0]) + 1;
                if (nd > depth.get(e[1])) {
                    depth.put(e[1], nd);
                    changed = true;
                }
            }
        }
        int max = 0;
        for (int d : depth.values()) max = Math.max(max, d);
        return max;
    }

    /** 用 TBox 类层次扩展目标类（rdfs:subClassOf 向下 + owl:equivalentClass 双向）：把父类 B 展开到
     *  {B ∪ 全部子类 ∪ 等价类}，用于决定「收集哪些实例」——实例可能只被显式断言为子类/等价类 C。仅命名类。 */
    private java.util.Set<String> expandTargetClassesWithTbox(java.util.Set<String> targetClasses, Model schemaModel) {
        return expandViaTbox(targetClasses, schemaModel, RDFS_NS + "subClassOf", OWL_NS + "equivalentClass");
    }

    /** 用 TBox 属性层次扩展规则属性（rdfs:subPropertyOf 向下 + owl:equivalentProperty 双向）：把父属性 P
     *  展开到 {P ∪ 全部子属性 ∪ 等价属性}，用于决定「投影哪些属性」——数据可能只有子属性 Q 的断言。仅命名属性。 */
    private java.util.Set<String> expandRulePropsWithTbox(java.util.Set<String> propUris, Model schemaModel) {
        return expandViaTbox(propUris, schemaModel, RDFS_NS + "subPropertyOf", OWL_NS + "equivalentProperty");
    }

    /** 通用 TBox 向下/双向闭包：沿 down 谓词（子→父，反向存成 父→[子]）向下、沿 bidir 谓词双向 BFS。
     *  返回 seeds 及其可达的全部子节点/等价节点（含 seeds 自身）。 */
    private java.util.Set<String> expandViaTbox(java.util.Set<String> seeds, Model schemaModel,
                                                String downPredicate, String bidirPredicate) {
        java.util.Set<String> expanded = new java.util.LinkedHashSet<>();
        if (seeds == null || seeds.isEmpty()) return expanded;
        expanded.addAll(seeds);
        if (schemaModel == null || schemaModel.isEmpty()) return expanded;

        Property down = ResourceFactory.createProperty(downPredicate);
        Property bidir = ResourceFactory.createProperty(bidirPredicate);

        // 交集节点 → 成员类（已递归扁平化）：D ⊑ (A1∩A2…) 等价于若干 D ⊑ Ai，解析 down/bidir 边时把「父=交集节点」展开为对各成员的子类边，
        // 否则规则引用成员类 A1、实例声明在交集子类 D 上时 D 不会被向下展开到（投影漏推）。属性层次(subPropertyOf)不会命中交集节点，无副作用。
        java.util.Map<String, java.util.List<String>> intersectionMembers = buildIntersectionMembers(schemaModel);

        // 反向「向下」边：父 -> [子...]；「双向」边：a -> [b...]（两方向都存）
        java.util.Map<String, java.util.List<String>> downOf = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> bidirOf = new java.util.HashMap<>();
        StmtIterator it = schemaModel.listStatements();
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
                String subj = s.getSubject().getURI();
                String obj = s.getObject().asResource().getURI();
                String pred = s.getPredicate().getURI();
                if (down.getURI().equals(pred)) {
                    java.util.List<String> members = intersectionMembers.get(obj);
                    if (members != null) {
                        for (String m : members) downOf.computeIfAbsent(m, k -> new java.util.ArrayList<>()).add(subj);
                    } else {
                        downOf.computeIfAbsent(obj, k -> new java.util.ArrayList<>()).add(subj);
                    }
                } else if (bidir.getURI().equals(pred)) {
                    java.util.List<String> subjMembers = intersectionMembers.get(subj);
                    java.util.List<String> objMembers = intersectionMembers.get(obj);
                    if (subjMembers != null) {
                        // 交集 ≡ D：D ⊑ 各成员 → 向下子类边（交集⊑D 的合取方向由投影 step 3.7 负责）
                        for (String m : subjMembers) downOf.computeIfAbsent(m, k -> new java.util.ArrayList<>()).add(obj);
                    } else if (objMembers != null) {
                        for (String m : objMembers) downOf.computeIfAbsent(m, k -> new java.util.ArrayList<>()).add(subj);
                    } else {
                        bidirOf.computeIfAbsent(subj, k -> new java.util.ArrayList<>()).add(obj);
                        bidirOf.computeIfAbsent(obj, k -> new java.util.ArrayList<>()).add(subj);
                    }
                }
            }
        } finally {
            it.close();
        }

        // unionOf 并集展开：C ≡ unionOf(A,B) → A⊑C、B⊑C，等价于 C→[A,B] 向下边。
        // 仅类层次展开需要（属性层次无 unionOf），以 downPredicate 是否为 subClassOf 判断。
        if (downPredicate.equals(RDFS_NS + "subClassOf")) {
            java.util.Map<String, java.util.List<String>> unionMembers = buildUnionMembers(schemaModel);
            for (java.util.Map.Entry<String, java.util.List<String>> e : unionMembers.entrySet()) {
                for (String member : e.getValue()) {
                    downOf.computeIfAbsent(e.getKey(), k -> new java.util.ArrayList<>()).add(member);
                }
            }
        }

        java.util.Set<String> visited = new java.util.LinkedHashSet<>();
        for (String seed : seeds) {
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
            queue.add(seed);
            while (!queue.isEmpty()) {
                String c = queue.poll();
                if (!visited.add(c)) continue;
                expanded.add(c);
                java.util.List<String> ds = downOf.get(c);
                if (ds != null) for (String d : ds) queue.add(d);
                java.util.List<String> bs = bidirOf.get(c);
                if (bs != null) for (String b : bs) queue.add(b);
            }
        }
        return expanded;
    }

    /** 对投影后的 baseModel 做 TBox 层次推断物化，补偿增量路径跳过 OWL-DL 后缺失的「可正向物化」推断：
     *  rdfs:subClassOf / owl:equivalentClass / rdfs:subPropertyOf / owl:equivalentProperty（层次闭包）、
     *  owl:inverseOf（逆属性）、owl:SymmetricProperty（对称反向边）、owl:TransitiveProperty（传递闭包）、
     *  owl:propertyChainAxiom（属性链 join）、owl:sameAs（个体别名合并复制）、
     *  匿名限制 owl:someValuesFrom / owl:hasValue / owl:allValuesFrom（正向）/ owl:hasSelf、匿名交集 owl:intersectionOf（正向合取）、
     *  匿名并集 owl:unionOf（正向析取）、枚举 owl:oneOf（正向）、Functional/InverseFunctional（合并 sameAs）、Reflexive（补自反边）。
     *  下游 Jena GenericRuleReasoner 只做精确三元组匹配、不应用任何公理，故需把这些断言显式物化进投影。
     *  各规则相互依赖（sameAs 补类型→类闭包；逆/对称/链/传递/自反补属性→属性闭包；限制/交集/并集/枚举补类型→类闭包…），
     *  用不动点迭代到收敛，并受投影上界护栏：任一规则把投影撑过 maxMat 即提前中止，由调用方判超限回退跳过（绝不 OOM）。
     *  不含需否定/计数的基数约束（maxCardinality/qualifiedMaxCardinality 等）、complementOf——那属于完整 DL，由全量 Pellet 路径负责。 */
    private void materializeTboxInferences(Model baseModel, Model schemaModel) {
        materializeTboxInferences(baseModel, parseTboxSchema(schemaModel));
    }

    /** TBox 公理解析结果（只依赖 schema，不依赖块数据）。供流式分块入口解析一次、每个块复用。 */
    private static final class TboxSchema {
        boolean empty;
        java.util.Map<String, java.util.List<String>> superOf = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> superPropOf = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> inverseOfMap = new java.util.HashMap<>();
        java.util.Set<String> transitiveProps = new java.util.LinkedHashSet<>();
        java.util.Set<String> symmetricProps = new java.util.LinkedHashSet<>();
        java.util.List<String[]> chains = new java.util.ArrayList<>();
        java.util.Set<String> functionalProps = new java.util.LinkedHashSet<>();
        java.util.Set<String> inverseFunctionalProps = new java.util.LinkedHashSet<>();
        java.util.Set<String> reflexiveProps = new java.util.LinkedHashSet<>();
        java.util.Map<String, java.util.List<String>> propDomain = new java.util.HashMap<>();
        java.util.Map<String, java.util.List<String>> propRange = new java.util.HashMap<>();
        IntersectionAxioms iAxioms;
        java.util.List<RestrictionRule> restrictionRules = java.util.Collections.emptyList();
        java.util.Map<String, java.util.List<String>> oneOfMembers = java.util.Collections.emptyMap();
        java.util.List<String[]> allValuesFromRules = java.util.Collections.emptyList();
        java.util.List<String[]> hasSelfRules = java.util.Collections.emptyList();
        java.util.Map<String, java.util.List<String>> sameAsGroups = java.util.Collections.emptyMap();
        // 闭包缓存只依赖边集（schema），跨块复用安全。
        final java.util.Map<String, java.util.Set<String>> classClosureCache = new java.util.HashMap<>();
        final java.util.Map<String, java.util.Set<String>> propClosureCache = new java.util.HashMap<>();
    }

    /**
     * 解析 schema 中的 TBox 公理。流式分块每个块都会调用 TBox 物化，入口解析一次复用，
     * 避免每块重复全量扫描 schema（大库数百块时收益线性）。
     */
    private TboxSchema parseTboxSchema(Model schemaModel) {
        TboxSchema t = new TboxSchema();
        if (schemaModel == null || schemaModel.isEmpty()) {
            t.empty = true;
            return t;
        }
        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");
        Property subPropertyOf = ResourceFactory.createProperty(RDFS_NS + "subPropertyOf");
        Property equivalentProperty = ResourceFactory.createProperty(OWL_NS + "equivalentProperty");
        Property inverseOf = ResourceFactory.createProperty(OWL_NS + "inverseOf");
        Property sameAs = ResourceFactory.createProperty(OWL_NS + "sameAs");
        Property chainPred = ResourceFactory.createProperty(OWL_NS + "propertyChainAxiom");
        Property domain = ResourceFactory.createProperty(RDFS_NS + "domain");
        Property range = ResourceFactory.createProperty(RDFS_NS + "range");
        Resource transitiveCls = ResourceFactory.createResource(OWL_NS + "TransitiveProperty");
        Resource symmetricCls = ResourceFactory.createResource(OWL_NS + "SymmetricProperty");
        Resource functionalCls = ResourceFactory.createResource(OWL_NS + "FunctionalProperty");
        Resource inverseFunctionalCls = ResourceFactory.createResource(OWL_NS + "InverseFunctionalProperty");
        Resource reflexiveCls = ResourceFactory.createResource(OWL_NS + "ReflexiveProperty");

        java.util.List<String[]> sameAsEdges = new java.util.ArrayList<>();
        // 交集类公理（先于主循环解析，主循环据此跳过交集节点，避免把 skolem 匿名类当普通类塞进 superOf）
        t.iAxioms = parseIntersectionAxioms(schemaModel);
        StmtIterator it = schemaModel.listStatements();
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                String pred = s.getPredicate().getURI();
                if (pred == null) continue;
                if (subClassOf.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && !t.iAxioms.nodes.contains(s.getSubject().getURI())
                        && !t.iAxioms.nodes.contains(s.getObject().asResource().getURI())) {
                    t.superOf.computeIfAbsent(s.getSubject().getURI(), k -> new java.util.ArrayList<>())
                            .add(s.getObject().asResource().getURI());
                } else if (equivalentClass.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && !t.iAxioms.nodes.contains(s.getSubject().getURI())
                        && !t.iAxioms.nodes.contains(s.getObject().asResource().getURI())) {
                    String a = s.getSubject().getURI();
                    String b = s.getObject().asResource().getURI();
                    t.superOf.computeIfAbsent(a, k -> new java.util.ArrayList<>()).add(b);
                    t.superOf.computeIfAbsent(b, k -> new java.util.ArrayList<>()).add(a);
                } else if (subPropertyOf.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    t.superPropOf.computeIfAbsent(s.getSubject().getURI(), k -> new java.util.ArrayList<>())
                            .add(s.getObject().asResource().getURI());
                } else if (equivalentProperty.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    String a = s.getSubject().getURI();
                    String b = s.getObject().asResource().getURI();
                    t.superPropOf.computeIfAbsent(a, k -> new java.util.ArrayList<>()).add(b);
                    t.superPropOf.computeIfAbsent(b, k -> new java.util.ArrayList<>()).add(a);
                } else if (inverseOf.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    String a = s.getSubject().getURI();
                    String b = s.getObject().asResource().getURI();
                    t.inverseOfMap.computeIfAbsent(a, k -> new java.util.ArrayList<>()).add(b);
                    t.inverseOfMap.computeIfAbsent(b, k -> new java.util.ArrayList<>()).add(a);
                } else if (sameAs.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    sameAsEdges.add(new String[]{s.getSubject().getURI(), s.getObject().asResource().getURI()});
                } else if (RDF.type.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && transitiveCls.getURI().equals(s.getObject().asResource().getURI())) {
                    t.transitiveProps.add(s.getSubject().getURI());
                } else if (RDF.type.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && symmetricCls.getURI().equals(s.getObject().asResource().getURI())) {
                    t.symmetricProps.add(s.getSubject().getURI());
                } else if (RDF.type.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && functionalCls.getURI().equals(s.getObject().asResource().getURI())) {
                    t.functionalProps.add(s.getSubject().getURI());
                } else if (RDF.type.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && inverseFunctionalCls.getURI().equals(s.getObject().asResource().getURI())) {
                    t.inverseFunctionalProps.add(s.getSubject().getURI());
                } else if (RDF.type.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()
                        && reflexiveCls.getURI().equals(s.getObject().asResource().getURI())) {
                    t.reflexiveProps.add(s.getSubject().getURI());
                } else if (domain.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    t.propDomain.computeIfAbsent(s.getSubject().getURI(), k -> new java.util.ArrayList<>())
                            .add(s.getObject().asResource().getURI());
                } else if (range.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isURIResource()) {
                    t.propRange.computeIfAbsent(s.getSubject().getURI(), k -> new java.util.ArrayList<>())
                            .add(s.getObject().asResource().getURI());
                } else if (chainPred.getURI().equals(pred) && s.getSubject().isURIResource() && s.getObject().isResource()) {
                    java.util.List<String> steps = parseRdfList(schemaModel, s.getObject().asResource());
                    if (!steps.isEmpty()) {
                        String[] c = new String[steps.size() + 1];
                        c[0] = s.getSubject().getURI();
                        for (int i = 0; i < steps.size(); i++) c[i + 1] = steps.get(i);
                        t.chains.add(c);
                    }
                }
            }
        } finally {
            it.close();
        }
        // 交集类 D⊑(A1∩A2…) 展开为若干 D⊑Ai 子类边，并入 superOf（与普通 subClassOf 同走 applyClassClosure）
        for (String[] e : t.iAxioms.subClassEdges) {
            t.superOf.computeIfAbsent(e[0], k -> new java.util.ArrayList<>()).add(e[1]);
        }
        // unionOf 并集 C ≡ unionOf(A,B) → A⊑C、B⊑C：成员→并集类的 superOf 边，走 applyClassClosure 补 rdf:type
        java.util.Map<String, java.util.List<String>> unionMembers = buildUnionMembers(schemaModel);
        for (java.util.Map.Entry<String, java.util.List<String>> e : unionMembers.entrySet()) {
            String unionClass = e.getKey();
            for (String member : e.getValue()) {
                t.superOf.computeIfAbsent(member, k -> new java.util.ArrayList<>()).add(unionClass);
            }
        }
        t.restrictionRules = parseRestrictionRules(schemaModel);
        t.oneOfMembers = parseOneOfMembers(schemaModel);
        t.allValuesFromRules = parseAllValuesFromRules(schemaModel);
        t.hasSelfRules = parseHasSelfRules(schemaModel);
        t.empty = t.superOf.isEmpty() && t.superPropOf.isEmpty() && t.inverseOfMap.isEmpty()
                && t.transitiveProps.isEmpty() && t.symmetricProps.isEmpty()
                && t.functionalProps.isEmpty() && t.inverseFunctionalProps.isEmpty() && t.reflexiveProps.isEmpty()
                && t.chains.isEmpty() && sameAsEdges.isEmpty()
                && t.restrictionRules.isEmpty() && t.iAxioms.superRules.isEmpty()
                && unionMembers.isEmpty() && t.oneOfMembers.isEmpty()
                && t.allValuesFromRules.isEmpty() && t.hasSelfRules.isEmpty()
                && t.propDomain.isEmpty() && t.propRange.isEmpty();
        if (t.empty) return t;

        // owl:sameAs 并查集 → 按等价类分组（只覆盖出现在 sameAs 边里的个体）
        java.util.Map<String, String> uf = new java.util.HashMap<>();
        for (String[] e : sameAsEdges) unionRoot(uf, e[0], e[1]);
        java.util.Map<String, java.util.List<String>> sameAsGroups = new java.util.HashMap<>();
        for (String node : uf.keySet()) {
            sameAsGroups.computeIfAbsent(findRoot(uf, node), k -> new java.util.ArrayList<>()).add(node);
        }
        t.sameAsGroups = sameAsGroups;
        return t;
    }

    /** 在单个块上应用 TBox 闭包（解析结果由 {@link #parseTboxSchema} 提供，可跨块复用）。 */
    private void materializeTboxInferences(Model baseModel, TboxSchema t) {
        if (t == null || t.empty) return;
        long maxMat = resolveMaxMatTriples();
        // 不动点迭代到收敛（护栏防超限，超限即交给调用方回退）
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 20 && baseModel.size() <= maxMat) {
            changed = false;
            changed |= applySameAs(baseModel, t.sameAsGroups, maxMat);
            changed |= applyClassClosure(baseModel, t.superOf, t.classClosureCache, maxMat);
            changed |= applyPropertyClosure(baseModel, t.superPropOf, t.propClosureCache, maxMat);
            changed |= applyInverseOf(baseModel, t.inverseOfMap, maxMat);
            changed |= applySymmetric(baseModel, t.symmetricProps, maxMat);
            changed |= applyTransitive(baseModel, t.transitiveProps, maxMat);
            changed |= applyChains(baseModel, t.chains, maxMat);
            changed |= applySomeValuesFrom(baseModel, t.restrictionRules, maxMat);
            changed |= applyHasValue(baseModel, t.restrictionRules, maxMat);
            changed |= applyIntersectionOf(baseModel, t.iAxioms.superRules, maxMat);
            changed |= applyOneOf(baseModel, t.oneOfMembers, maxMat);
            changed |= applyHasSelf(baseModel, t.hasSelfRules, maxMat);
            changed |= applyAllValuesFrom(baseModel, t.allValuesFromRules, maxMat);
            changed |= applyFunctionalProperty(baseModel, t.functionalProps, maxMat);
            changed |= applyInverseFunctionalProperty(baseModel, t.inverseFunctionalProps, maxMat);
            changed |= applyReflexiveProperty(baseModel, t.reflexiveProps, t.propDomain, maxMat);
            changed |= applyDomain(baseModel, t.propDomain, maxMat);
            changed |= applyRange(baseModel, t.propRange, maxMat);
        }
    }

    /** 有向图传递闭包（不含起点自身），记忆化；visited 防环。 */
    private java.util.Set<String> tboxClosure(String start, java.util.Map<String, java.util.List<String>> edges,
                                              java.util.Map<String, java.util.Set<String>> cache) {
        java.util.Set<String> cached = cache.get(start);
        if (cached != null) return cached;
        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        java.util.Set<String> visited = new java.util.LinkedHashSet<>();
        visited.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            String c = queue.poll();
            java.util.List<String> nexts = edges.get(c);
            if (nexts == null) continue;
            for (String n : nexts) {
                if (visited.add(n)) {
                    result.add(n);
                    queue.add(n);
                }
            }
        }
        cache.put(start, result);
        return result;
    }

    /** 类层次物化：?x rdf:type C → 补 ?x rdf:type S（S 为 C 的传递超类/等价类）。返回是否有新增。 */
    private boolean applyClassClosure(Model baseModel, java.util.Map<String, java.util.List<String>> superOf,
                                      java.util.Map<String, java.util.Set<String>> cache, long maxMat) {
        if (superOf.isEmpty()) return false;
        boolean changed = false;
        java.util.List<Statement> typeStmts = baseModel.listStatements(null, RDF.type, (RDFNode) null).toList();
        for (Statement ts : typeStmts) {
            if (!ts.getObject().isURIResource()) continue;
            String cls = ts.getObject().asResource().getURI();
            for (String s : tboxClosure(cls, superOf, cache)) {
                if (baseModel.contains(ts.getSubject(), RDF.type, ResourceFactory.createResource(s))) continue;
                baseModel.add(ts.getSubject(), RDF.type, ResourceFactory.createResource(s));
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 属性层次物化：?x P ?v → 补 ?x S ?v（S 为 P 的传递超属性/等价属性）。返回是否有新增。 */
    private boolean applyPropertyClosure(Model baseModel, java.util.Map<String, java.util.List<String>> superPropOf,
                                         java.util.Map<String, java.util.Set<String>> cache, long maxMat) {
        if (superPropOf.isEmpty()) return false;
        boolean changed = false;
        java.util.List<Statement> propStmts = new java.util.ArrayList<>();
        StmtIterator pit = baseModel.listStatements();
        while (pit.hasNext()) {
            Statement s = pit.next();
            if (!RDF.type.getURI().equals(s.getPredicate().getURI())) propStmts.add(s);
        }
        pit.close();
        for (Statement ps : propStmts) {
            String prop = ps.getPredicate().getURI();
            if (prop == null) continue;
            for (String s : tboxClosure(prop, superPropOf, cache)) {
                if (baseModel.contains(ps.getSubject(), ResourceFactory.createProperty(s), ps.getObject())) continue;
                baseModel.add(ps.getSubject(), ResourceFactory.createProperty(s), ps.getObject());
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 逆属性物化：?x P ?y 且 P inverseOf Q → 补 ?y Q ?x（仅对象属性：宾语须为 URI 资源）。 */
    private boolean applyInverseOf(Model baseModel, java.util.Map<String, java.util.List<String>> inverseOfMap, long maxMat) {
        if (inverseOfMap.isEmpty()) return false;
        boolean changed = false;
        java.util.List<Statement> snapshot = new java.util.ArrayList<>();
        StmtIterator it = baseModel.listStatements();
        while (it.hasNext()) {
            Statement s = it.next();
            if (!RDF.type.getURI().equals(s.getPredicate().getURI()) && s.getObject().isURIResource()) snapshot.add(s);
        }
        it.close();
        for (Statement s : snapshot) {
            java.util.List<String> inverses = inverseOfMap.get(s.getPredicate().getURI());
            if (inverses == null) continue;
            Resource obj = s.getObject().asResource();
            for (String q : inverses) {
                if (baseModel.contains(obj, ResourceFactory.createProperty(q), s.getSubject())) continue;
                baseModel.add(obj, ResourceFactory.createProperty(q), s.getSubject());
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 对称属性物化：P 为 owl:SymmetricProperty，对 ?x P ?y 补 ?y P ?x（仅对象属性：宾语须为 URI 资源）。 */
    private boolean applySymmetric(Model baseModel, java.util.Set<String> symmetricProps, long maxMat) {
        if (symmetricProps.isEmpty()) return false;
        boolean changed = false;
        for (String pUri : symmetricProps) {
            Property p = ResourceFactory.createProperty(pUri);
            java.util.List<Statement> snapshot = baseModel.listStatements(null, p, (RDFNode) null).toList();
            for (Statement s : snapshot) {
                if (!s.getObject().isURIResource()) continue;
                Resource obj = s.getObject().asResource();
                if (baseModel.contains(obj, p, s.getSubject())) continue;
                baseModel.add(obj, p, s.getSubject());
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 传递属性物化：P 为 owl:TransitiveProperty，对 ?x P ?y、?y P ?z 补 ?x P ?z（每个起点 BFS 求可达闭包）。 */
    private boolean applyTransitive(Model baseModel, java.util.Set<String> transitiveProps, long maxMat) {
        if (transitiveProps.isEmpty()) return false;
        boolean changed = false;
        for (String pUri : transitiveProps) {
            Property p = ResourceFactory.createProperty(pUri);
            java.util.Map<Resource, java.util.Set<Resource>> adj = new java.util.HashMap<>();
            StmtIterator it = baseModel.listStatements(null, p, (RDFNode) null);
            while (it.hasNext()) {
                Statement s = it.next();
                if (s.getObject().isResource()) {
                    adj.computeIfAbsent(s.getSubject(), k -> new java.util.HashSet<>()).add(s.getObject().asResource());
                }
            }
            it.close();
            for (Resource start : new java.util.ArrayList<>(adj.keySet())) {
                java.util.Set<Resource> visited = new java.util.HashSet<>();
                java.util.ArrayDeque<Resource> q = new java.util.ArrayDeque<>();
                q.add(start);
                while (!q.isEmpty()) {
                    Resource cur = q.poll();
                    java.util.Set<Resource> nexts = adj.get(cur);
                    if (nexts == null) continue;
                    for (Resource n : nexts) {
                        if (visited.add(n)) {
                            if (!baseModel.contains(start, p, n)) {
                                baseModel.add(start, p, n);
                                changed = true;
                                if (baseModel.size() > maxMat) return changed;
                            }
                            q.add(n);
                        }
                    }
                }
            }
        }
        return changed;
    }

    /** 属性链物化：head owl:propertyChainAxiom (p1 p2 … pn) → ?x p1 ?y1 ∧ ?y1 p2 ?y2 … → 补 ?x head ?z。 */
    private boolean applyChains(Model baseModel, java.util.List<String[]> chains, long maxMat) {
        if (chains.isEmpty()) return false;
        boolean changed = false;
        for (String[] c : chains) {
            Property headProp = ResourceFactory.createProperty(c[0]);
            java.util.List<Resource[]> current = new java.util.ArrayList<>();
            Property p1 = ResourceFactory.createProperty(c[1]);
            StmtIterator it1 = baseModel.listStatements(null, p1, (RDFNode) null);
            while (it1.hasNext()) {
                Statement s = it1.next();
                if (s.getObject().isResource()) current.add(new Resource[]{s.getSubject(), s.getObject().asResource()});
            }
            it1.close();
            for (int i = 2; i < c.length; i++) {
                Property pi = ResourceFactory.createProperty(c[i]);
                java.util.List<Resource[]> next = new java.util.ArrayList<>();
                for (Resource[] pair : current) {
                    StmtIterator iti = baseModel.listStatements(pair[1], pi, (RDFNode) null);
                    while (iti.hasNext()) {
                        Statement s = iti.next();
                        if (s.getObject().isResource()) next.add(new Resource[]{pair[0], s.getObject().asResource()});
                    }
                    iti.close();
                }
                current = next;
            }
            for (Resource[] pair : current) {
                if (baseModel.contains(pair[0], headProp, pair[1])) continue;
                baseModel.add(pair[0], headProp, pair[1]);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** owl:sameAs 个体别名：等价类内合并复制彼此的 (属性,值) 到所有别名（含 rdf:type）。 */
    private boolean applySameAs(Model baseModel, java.util.Map<String, java.util.List<String>> groups, long maxMat) {
        if (groups.isEmpty()) return false;
        boolean changed = false;
        for (java.util.List<String> members : groups.values()) {
            if (members.size() < 2) continue;
            java.util.Map<Property, java.util.Set<RDFNode>> union = new java.util.HashMap<>();
            for (String mUri : members) {
                Resource m = ResourceFactory.createResource(mUri);
                StmtIterator it = baseModel.listStatements(m, null, (RDFNode) null);
                while (it.hasNext()) {
                    Statement s = it.next();
                    union.computeIfAbsent(s.getPredicate(), k -> new java.util.HashSet<>()).add(s.getObject());
                }
                it.close();
            }
            for (String mUri : members) {
                Resource m = ResourceFactory.createResource(mUri);
                for (java.util.Map.Entry<Property, java.util.Set<RDFNode>> e : union.entrySet()) {
                    for (RDFNode o : e.getValue()) {
                        if (baseModel.contains(m, e.getKey(), o)) continue;
                        baseModel.add(m, e.getKey(), o);
                        changed = true;
                        if (baseModel.size() > maxMat) return changed;
                    }
                }
            }
        }
        return changed;
    }

    /** 解析 RDF 列表（owl:propertyChainAxiom 的步骤列表），返回元素 URI 序列（空/异常则空列表）。 */
    private java.util.List<String> parseRdfList(Model m, Resource head) {
        java.util.List<String> items = new java.util.ArrayList<>();
        java.util.Set<Resource> seen = new java.util.HashSet<>();
        Resource cur = head;
        while (cur != null && !RDF.nil.equals(cur) && seen.add(cur)) {
            Statement firstStmt = cur.getProperty(RDF.first);
            if (firstStmt != null && firstStmt.getObject().isURIResource()) {
                items.add(firstStmt.getObject().asResource().getURI());
            }
            Statement restStmt = cur.getProperty(RDF.rest);
            cur = (restStmt != null && restStmt.getObject().isResource())
                    ? restStmt.getObject().asResource() : null;
        }
        return items;
    }

    /** 并查集 find（路径压缩）。 */
    private String findRoot(java.util.Map<String, String> parent, String x) {
        String root = x;
        while (parent.containsKey(root) && !parent.get(root).equals(root)) {
            root = parent.get(root);
        }
        String cur = x;
        while (!cur.equals(root)) {
            String next = parent.get(cur);
            parent.put(cur, root);
            cur = next;
        }
        parent.putIfAbsent(root, root);
        return root;
    }

    /** 并查集 union。 */
    private void unionRoot(java.util.Map<String, String> parent, String a, String b) {
        String ra = findRoot(parent, a);
        String rb = findRoot(parent, b);
        if (!ra.equals(rb)) parent.put(ra, rb);
    }

    /** 交集类公理解析结果：(A1∩A2∩…)⊑D 正向合取可物化；D⊑(A1∩A2∩…) 等价于若干 D⊑Ai 子类边。 */
    private static final class IntersectionAxioms {
        final java.util.Set<String> nodes;            // 交集节点 IRI（主循环据此跳过，避免把 skolem 匿名类当普通类塞进 superOf）
        final java.util.List<String[]> subClassEdges; // [D, Ai]：D ⊑ Ai（追加进 superOf）
        final java.util.List<String[]> superRules;    // [D, A1, A2, …]：(A1∩A2∩…) ⊑ D（正向合取物化）
        IntersectionAxioms(java.util.Set<String> n, java.util.List<String[]> e, java.util.List<String[]> r) {
            nodes = n; subClassEdges = e; superRules = r;
        }
    }

    /** 解析 owl:intersectionOf 匿名交集类（导入时已 skolem 化为 urn:ontomind:bnid:N 的 IRI），
     *  将涉及交集节点的 subClassOf/equivalentClass 归一化为「D⊑Ai 子类边」与「(A1∩…∩An)⊑D 合取规则」两类正向结构。
     *  两个交集节点互相等价/包含的嵌套表达式暂不展开。 */
    private IntersectionAxioms parseIntersectionAxioms(Model m) {
        java.util.Set<String> nodes = new java.util.HashSet<>();
        java.util.List<String[]> subClassEdges = new java.util.ArrayList<>();
        java.util.List<String[]> superRules = new java.util.ArrayList<>();
        if (m == null || m.isEmpty()) return new IntersectionAxioms(nodes, subClassEdges, superRules);

        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");

        // 1) 交集节点及其（递归扁平化后的）成员类
        java.util.Map<String, java.util.List<String>> members = buildIntersectionMembers(m);
        nodes.addAll(members.keySet());
        if (members.isEmpty()) return new IntersectionAxioms(nodes, subClassEdges, superRules);

        // 2) 涉及交集节点的 subClassOf/equivalentClass
        StmtIterator it2 = m.listStatements();
        while (it2.hasNext()) {
            Statement s = it2.next();
            String pred = s.getPredicate().getURI();
            if (pred == null) continue;
            boolean isSub = subClassOf.getURI().equals(pred);
            boolean isEq = equivalentClass.getURI().equals(pred);
            if (!isSub && !isEq) continue;
            if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            String subjUri = s.getSubject().getURI();
            String objUri = s.getObject().asResource().getURI();
            java.util.List<String> subjMembers = members.get(subjUri);
            java.util.List<String> objMembers = members.get(objUri);
            if (subjMembers == null && objMembers == null) continue;
            if (subjMembers != null && objMembers != null) continue; // 两交集互相等价/包含，嵌套表达式忽略
            if (subjMembers == null) {
                // 命名类 subj ⊑ 交集 obj：D ⊑ (A1∩A2…) → 每条 D⊑Ai 展开
                String d = subjUri;
                for (String a : objMembers) subClassEdges.add(new String[]{d, a});
                if (isEq) superRules.add(prependMember(d, objMembers)); // 反向：交集 ⊑ D
            } else {
                // 交集 subj ⊑ 命名类 obj：(A1∩A2…) ⊑ D
                String d = objUri;
                superRules.add(prependMember(d, subjMembers));
                if (isEq) for (String a : subjMembers) subClassEdges.add(new String[]{d, a}); // 反向：D⊑Ai
            }
        }
        it2.close();
        return new IntersectionAxioms(nodes, subClassEdges, superRules);
    }

    /** 组装交集规则数组：[D, m1, m2, …]。 */
    private String[] prependMember(String d, java.util.List<String> members) {
        String[] r = new String[members.size() + 1];
        r[0] = d;
        for (int i = 0; i < members.size(); i++) r[i + 1] = members.get(i);
        return r;
    }

    /** 收集 owl:intersectionOf 交集节点 → 成员类，并将嵌套交集递归扁平化为叶子命名类。
     *  供 parseIntersectionAxioms（物化侧）与 expandViaTbox（投影侧）共用，保证两处对交集展开语义一致。 */
    private java.util.Map<String, java.util.List<String>> buildIntersectionMembers(Model m) {
        java.util.Map<String, java.util.List<String>> raw = new java.util.HashMap<>();
        if (m == null || m.isEmpty()) return raw;
        Property intersectionOf = ResourceFactory.createProperty(OWL_NS + "intersectionOf");
        StmtIterator it = m.listStatements(null, intersectionOf, (RDFNode) null);
        while (it.hasNext()) {
            Statement s = it.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isResource()) continue;
            java.util.List<String> ms = parseRdfList(m, s.getObject().asResource());
            if (!ms.isEmpty()) raw.put(s.getSubject().getURI(), ms);
        }
        it.close();
        java.util.Map<String, java.util.List<String>> flat = new java.util.HashMap<>();
        for (String node : raw.keySet()) {
            flat.put(node, flattenIntersectionMembers(raw.get(node), raw));
        }
        return flat;
    }

    /** 收集 owl:unionOf 并集类：返回「命名并集类 → 成员类列表」。
     *  处理两种形式：
     *  1) 直接形式 C owl:unionOf (A B …)
     *  2) 等价形式 C owl:equivalentClass _:b 且 _:b owl:unionOf (A B …)（导入时 skolem 化为 urn:ontomind:bnid:N）
     *  语义 C ≡ A∪B → A⊑C、B⊑C：投影侧按 C→成员 向下展开、物化侧按 成员→C 补 rdf:type。
     *  只把命名类（非 bnid）作为 key，匿名并集节点不物化（规则引用的是等价命名类）。 */
    private java.util.Map<String, java.util.List<String>> buildUnionMembers(Model m) {
        java.util.Map<String, java.util.List<String>> raw = new java.util.HashMap<>();
        if (m == null || m.isEmpty()) return raw;
        Property unionOf = ResourceFactory.createProperty(OWL_NS + "unionOf");
        Property disjointUnionOf = ResourceFactory.createProperty(OWL_NS + "disjointUnionOf");
        for (Property p : new Property[]{unionOf, disjointUnionOf}) {
            StmtIterator it = m.listStatements(null, p, (RDFNode) null);
            while (it.hasNext()) {
                Statement s = it.next();
                if (!s.getSubject().isURIResource() || !s.getObject().isResource()) continue;
                java.util.List<String> ms = parseRdfList(m, s.getObject().asResource());
                if (!ms.isEmpty()) raw.put(s.getSubject().getURI(), ms);
            }
            it.close();
        }
        // 直接形式的命名并集类（非 bnid）
        java.util.Map<String, java.util.List<String>> resolved = new java.util.LinkedHashMap<>();
        for (String node : raw.keySet()) {
            if (!node.startsWith(SKOLEM_BNID_PREFIX)) resolved.put(node, raw.get(node));
        }
        // 等价形式：C owl:equivalentClass node（node 为并集节点）→ C 的成员 = node 的成员
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");
        StmtIterator eqIt = m.listStatements(null, equivalentClass, (RDFNode) null);
        while (eqIt.hasNext()) {
            Statement s = eqIt.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            String a = s.getSubject().getURI();
            String b = s.getObject().asResource().getURI();
            java.util.List<String> aM = raw.get(a);
            java.util.List<String> bM = raw.get(b);
            if (aM == null && bM != null) resolved.put(a, bM);
            else if (bM == null && aM != null) resolved.put(b, aM);
        }
        eqIt.close();
        // subClassOf 形式：[owl:unionOf (A B)] rdfs:subClassOf C → (A∪B) ⊆ C → A⊑C、B⊑C。
        // 并集节点作主语、命名类 C 作宾语，C 是并集超类，成员并入 C（反向 C ⊆ union 是析取子集，不可物化、跳过）。
        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        StmtIterator subIt = m.listStatements(null, subClassOf, (RDFNode) null);
        while (subIt.hasNext()) {
            Statement s = subIt.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            java.util.List<String> subjM = raw.get(s.getSubject().getURI());
            if (subjM != null) {
                resolved.put(s.getObject().asResource().getURI(), subjM);
            }
        }
        subIt.close();
        return resolved;
    }

    /** 递归扁平化交集成员：成员若是嵌套交集节点则展开为叶子命名类（去重、防环）。 */
    private java.util.List<String> flattenIntersectionMembers(java.util.List<String> nodes,
                                                              java.util.Map<String, java.util.List<String>> members) {
        java.util.List<String> result = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.Set<String> visiting = new java.util.HashSet<>();
        flattenIntersectionInto(nodes, members, result, seen, visiting);
        return result;
    }

    private void flattenIntersectionInto(java.util.List<String> nodes, java.util.Map<String, java.util.List<String>> members,
                                         java.util.List<String> result, java.util.Set<String> seen, java.util.Set<String> visiting) {
        for (String n : nodes) {
            if (!visiting.add(n)) continue; // 防环
            java.util.List<String> ms = members.get(n);
            if (ms == null) {
                if (seen.add(n)) result.add(n); // 叶子命名类
            } else {
                flattenIntersectionInto(ms, members, result, seen, visiting);
            }
            visiting.remove(n);
        }
    }

    /** 匿名限制规则：限制 (onProperty P, someValuesFrom C 或 hasValue v) 被断言为命名类 D 的子类/等价类（R⊑D），
     *  满足限制的实例可推为 D。用于兜底路径物化 someValuesFrom/hasValue。 */
    private static final class RestrictionRule {
        final String onProperty;
        final String someValuesFromClass; // 可空
        final RDFNode hasValue;           // 可空
        final String targetClass;
        RestrictionRule(String onProperty, String someValuesFromClass, RDFNode hasValue, String targetClass) {
            this.onProperty = onProperty;
            this.someValuesFromClass = someValuesFromClass;
            this.hasValue = hasValue;
            this.targetClass = targetClass;
        }
    }

    /** 从 schemaModel 解析所有 someValuesFrom/hasValue 匿名限制规则（限制 ⊑ 命名类）。 */
    private java.util.List<RestrictionRule> parseRestrictionRules(Model m) {
        java.util.List<RestrictionRule> rules = new java.util.ArrayList<>();
        if (m == null || m.isEmpty()) return rules;
        Property onProperty = ResourceFactory.createProperty(OWL_NS + "onProperty");
        Property someValuesFrom = ResourceFactory.createProperty(OWL_NS + "someValuesFrom");
        Property hasValue = ResourceFactory.createProperty(OWL_NS + "hasValue");
        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");

        java.util.Set<Resource> restrictionRes = new java.util.HashSet<>();
        StmtIterator it = m.listStatements(null, onProperty, (RDFNode) null);
        while (it.hasNext()) restrictionRes.add(it.next().getSubject());
        it.close();
        if (restrictionRes.isEmpty()) return rules;

        java.util.Map<Resource, String> propOf = new java.util.HashMap<>();
        java.util.Map<Resource, String> svfOf = new java.util.HashMap<>();
        java.util.Map<Resource, RDFNode> hvOf = new java.util.HashMap<>();
        for (Resource r : restrictionRes) {
            Statement op = r.getProperty(onProperty);
            if (op != null && op.getObject().isURIResource()) propOf.put(r, op.getObject().asResource().getURI());
            Statement svf = r.getProperty(someValuesFrom);
            if (svf != null && svf.getObject().isURIResource()) svfOf.put(r, svf.getObject().asResource().getURI());
            Statement hv = r.getProperty(hasValue);
            if (hv != null) hvOf.put(r, hv.getObject());
        }

        StmtIterator it2 = m.listStatements();
        while (it2.hasNext()) {
            Statement s = it2.next();
            String pred = s.getPredicate().getURI();
            if (pred == null || !s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            Resource subj = s.getSubject();
            Resource obj = s.getObject().asResource();
            if (subClassOf.getURI().equals(pred)) {
                if (restrictionRes.contains(subj)) emitRestrictionRule(rules, subj, obj, propOf, svfOf, hvOf);
            } else if (equivalentClass.getURI().equals(pred)) {
                if (restrictionRes.contains(subj)) emitRestrictionRule(rules, subj, obj, propOf, svfOf, hvOf);
                else if (restrictionRes.contains(obj)) emitRestrictionRule(rules, obj, subj, propOf, svfOf, hvOf);
            }
        }
        it2.close();
        return rules;
    }

    private void emitRestrictionRule(java.util.List<RestrictionRule> rules, Resource restriction, Resource namedClass,
                                     java.util.Map<Resource, String> propOf, java.util.Map<Resource, String> svfOf,
                                     java.util.Map<Resource, RDFNode> hvOf) {
        String p = propOf.get(restriction);
        if (p == null) return;
        String c = svfOf.get(restriction);
        RDFNode v = hvOf.get(restriction);
        if (c == null && v == null) return;
        rules.add(new RestrictionRule(p, c, v, namedClass.getURI()));
    }

    /** 扫描 schemaModel，若有兜底路径未物化、可能造成漏推的 OWL 构造，输出 warn（方便后续定位）。 */
    private void logUnmaterializedTboxConstructs(Model schemaModel, BiConsumer<String, String> logSink) {
        if (schemaModel == null || schemaModel.isEmpty()) return;
        java.util.Map<String, Integer> hitPreds = new java.util.LinkedHashMap<>();
        java.util.Map<String, Integer> hitTypes = new java.util.LinkedHashMap<>();
        StmtIterator it = schemaModel.listStatements();
        while (it.hasNext()) {
            Statement s = it.next();
            String p = s.getPredicate().getURI();
            if (p != null && UNMATERIALIZED_INFERENCE_PREDICATES.contains(p)) {
                hitPreds.merge(p, 1, Integer::sum);
            }
            if (RDF.type.getURI().equals(p) && s.getObject().isURIResource()
                    && UNMATERIALIZED_INFERENCE_TYPES.contains(s.getObject().asResource().getURI())) {
                hitTypes.merge(s.getObject().asResource().getURI(), 1, Integer::sum);
            }
        }
        it.close();
        if (!hitPreds.isEmpty() || !hitTypes.isEmpty()) {
            log.warn("[Jena-SWRL] 增量投影：本体含兜底路径未物化的 OWL 构造，依赖这些构造的规则可能漏推。构造谓词={}、属性特征={}",
                    hitPreds, hitTypes);
            if (logSink != null) {
                logSink.accept("warn", "[SWRL] 增量投影：本体含未物化 OWL 构造（" + hitPreds.size() + " 类谓词 / "
                        + hitTypes.size() + " 类特征），依赖它们的规则可能漏推");
            }
        }
    }

    /** someValuesFrom 物化：R=(P some C) 且 R⊑D，则 ?x P ?y、?y type C → 补 ?x type D。 */
    private boolean applySomeValuesFrom(Model baseModel, java.util.List<RestrictionRule> rules, long maxMat) {
        boolean changed = false;
        for (RestrictionRule r : rules) {
            if (r.someValuesFromClass == null) continue;
            Property p = ResourceFactory.createProperty(r.onProperty);
            Resource c = ResourceFactory.createResource(r.someValuesFromClass);
            Resource d = ResourceFactory.createResource(r.targetClass);
            java.util.Set<Resource> cInstances = new java.util.HashSet<>();
            org.apache.jena.rdf.model.ResIterator ri = baseModel.listResourcesWithProperty(RDF.type, c);
            while (ri.hasNext()) cInstances.add(ri.nextResource());
            ri.close();
            if (cInstances.isEmpty()) continue;
            java.util.List<Statement> pStmts = baseModel.listStatements(null, p, (RDFNode) null).toList();
            for (Statement s : pStmts) {
                if (!s.getObject().isResource()) continue;
                if (!cInstances.contains(s.getObject().asResource())) continue;
                if (baseModel.contains(s.getSubject(), RDF.type, d)) continue;
                baseModel.add(s.getSubject(), RDF.type, d);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** hasValue 物化：R=(P hasValue v) 且 R⊑D，则 ?x P v → 补 ?x type D。 */
    private boolean applyHasValue(Model baseModel, java.util.List<RestrictionRule> rules, long maxMat) {
        boolean changed = false;
        for (RestrictionRule r : rules) {
            if (r.hasValue == null) continue;
            Property p = ResourceFactory.createProperty(r.onProperty);
            Resource d = ResourceFactory.createResource(r.targetClass);
            java.util.List<Statement> pStmts = baseModel.listStatements(null, p, r.hasValue).toList();
            for (Statement s : pStmts) {
                if (baseModel.contains(s.getSubject(), RDF.type, d)) continue;
                baseModel.add(s.getSubject(), RDF.type, d);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 交集类物化：(A1∩A2∩…)⊑D，则 ?x 同时 type A1、A2… → 补 ?x type D。 */
    private boolean applyIntersectionOf(Model baseModel, java.util.List<String[]> rules, long maxMat) {
        if (rules.isEmpty()) return false;
        boolean changed = false;
        for (String[] rule : rules) {
            Resource d = ResourceFactory.createResource(rule[0]);
            // 取第一个成员的实例集合，再依次与后续成员求交
            java.util.Set<Resource> instances = new java.util.HashSet<>();
            org.apache.jena.rdf.model.ResIterator ri =
                    baseModel.listResourcesWithProperty(RDF.type, ResourceFactory.createResource(rule[1]));
            while (ri.hasNext()) instances.add(ri.nextResource());
            ri.close();
            for (int i = 2; i < rule.length && !instances.isEmpty(); i++) {
                java.util.Set<Resource> cur = new java.util.HashSet<>();
                org.apache.jena.rdf.model.ResIterator ri2 =
                        baseModel.listResourcesWithProperty(RDF.type, ResourceFactory.createResource(rule[i]));
                while (ri2.hasNext()) cur.add(ri2.nextResource());
                ri2.close();
                instances.retainAll(cur);
            }
            for (Resource x : instances) {
                if (baseModel.contains(x, RDF.type, d)) continue;
                baseModel.add(x, RDF.type, d);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 双向合并两个个体（Functional/InverseFunctional 的 sameAs 语义）：把 a、b 各自的全部三元组互相拷贝，
     *  使两者在正向物化下不可区分。返回是否新增三元组。 */
    private boolean mergeTwoResources(Model baseModel, Resource a, Resource b, long maxMat) {
        boolean changed = false;
        for (Resource[] pair : new Resource[][]{{a, b}, {b, a}}) {
            java.util.List<Statement> stmts = baseModel.listStatements(pair[0], null, (RDFNode) null).toList();
            for (Statement s : stmts) {
                if (!baseModel.contains(pair[1], s.getPredicate(), s.getObject())) {
                    baseModel.add(pair[1], s.getPredicate(), s.getObject());
                    changed = true;
                    if (baseModel.size() > maxMat) return changed;
                }
            }
        }
        return changed;
    }

    /** oneOf 正向物化：C ≡ {a,b,…} → a type C、b type C …（枚举成员补类型）。 */
    private boolean applyOneOf(Model baseModel, java.util.Map<String, java.util.List<String>> oneOfMembers, long maxMat) {
        if (oneOfMembers.isEmpty()) return false;
        boolean changed = false;
        for (java.util.Map.Entry<String, java.util.List<String>> e : oneOfMembers.entrySet()) {
            Resource c = ResourceFactory.createResource(e.getKey());
            for (String member : e.getValue()) {
                Resource m = ResourceFactory.createResource(member);
                if (baseModel.contains(m, RDF.type, c)) continue;
                baseModel.add(m, RDF.type, c);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** hasSelf 物化：C ⊑ ∃P.Self → ?x type C 补 ?x P ?x。 */
    private boolean applyHasSelf(Model baseModel, java.util.List<String[]> rules, long maxMat) {
        if (rules.isEmpty()) return false;
        boolean changed = false;
        for (String[] r : rules) {
            Property p = ResourceFactory.createProperty(r[1]);
            Resource c = ResourceFactory.createResource(r[0]);
            java.util.List<Resource> insts = baseModel.listResourcesWithProperty(RDF.type, c).toList();
            for (Resource x : insts) {
                if (baseModel.contains(x, p, x)) continue;
                baseModel.add(x, p, x);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** allValuesFrom 正向物化：C ⊑ ∀P.D → ?x type C、?x P ?y 补 ?y type D。 */
    private boolean applyAllValuesFrom(Model baseModel, java.util.List<String[]> rules, long maxMat) {
        if (rules.isEmpty()) return false;
        boolean changed = false;
        for (String[] r : rules) {
            Property p = ResourceFactory.createProperty(r[1]);
            Resource c = ResourceFactory.createResource(r[0]);
            Resource d = ResourceFactory.createResource(r[2]);
            java.util.List<Resource> insts = baseModel.listResourcesWithProperty(RDF.type, c).toList();
            for (Resource x : insts) {
                java.util.List<Statement> pStmts = baseModel.listStatements(x, p, (RDFNode) null).toList();
                for (Statement s : pStmts) {
                    if (!s.getObject().isResource()) continue;
                    Resource y = s.getObject().asResource();
                    if (baseModel.contains(y, RDF.type, d)) continue;
                    baseModel.add(y, RDF.type, d);
                    changed = true;
                    if (baseModel.size() > maxMat) return changed;
                }
            }
        }
        return changed;
    }

    /** FunctionalProperty：?x P ?y、?x P ?z（y≠z）→ y sameAs z（双向合并）。 */
    private boolean applyFunctionalProperty(Model baseModel, java.util.Set<String> functionalProps, long maxMat) {
        if (functionalProps.isEmpty()) return false;
        boolean changed = false;
        for (String propUri : functionalProps) {
            Property p = ResourceFactory.createProperty(propUri);
            java.util.Set<Resource> subjects = new java.util.HashSet<>();
            StmtIterator it = baseModel.listStatements(null, p, (RDFNode) null);
            while (it.hasNext()) subjects.add(it.nextStatement().getSubject());
            it.close();
            for (Resource x : subjects) {
                java.util.List<RDFNode> vals = new java.util.ArrayList<>();
                StmtIterator vit = baseModel.listStatements(x, p, (RDFNode) null);
                while (vit.hasNext()) vals.add(vit.nextStatement().getObject());
                vit.close();
                if (vals.size() < 2 || !vals.get(0).isResource()) continue;
                for (int i = 1; i < vals.size(); i++) {
                    if (!vals.get(i).isResource()) continue;
                    changed |= mergeTwoResources(baseModel, vals.get(0).asResource(), vals.get(i).asResource(), maxMat);
                    if (baseModel.size() > maxMat) return changed;
                }
            }
        }
        return changed;
    }

    /** InverseFunctionalProperty：?x P ?y、?z P ?y（x≠z）→ x sameAs z（双向合并）。 */
    private boolean applyInverseFunctionalProperty(Model baseModel, java.util.Set<String> invFunctionalProps, long maxMat) {
        if (invFunctionalProps.isEmpty()) return false;
        boolean changed = false;
        for (String propUri : invFunctionalProps) {
            Property p = ResourceFactory.createProperty(propUri);
            java.util.Set<Resource> objects = new java.util.HashSet<>();
            StmtIterator it = baseModel.listStatements(null, p, (RDFNode) null);
            while (it.hasNext()) {
                Statement s = it.nextStatement();
                if (s.getObject().isResource()) objects.add(s.getObject().asResource());
            }
            it.close();
            for (Resource y : objects) {
                java.util.List<Resource> subs = baseModel.listStatements(null, p, y).mapWith(Statement::getSubject).toList();
                if (subs.size() < 2) continue;
                for (int i = 1; i < subs.size(); i++) {
                    changed |= mergeTwoResources(baseModel, subs.get(0), subs.get(i), maxMat);
                    if (baseModel.size() > maxMat) return changed;
                }
            }
        }
        return changed;
    }

    /** ReflexiveProperty：?x type D（D 为 P 的 domain）→ ?x P ?x；无 domain 声明时退化为全部 typed 个体。 */
    private boolean applyReflexiveProperty(Model baseModel, java.util.Set<String> reflexiveProps,
                                           java.util.Map<String, java.util.List<String>> propDomain, long maxMat) {
        if (reflexiveProps.isEmpty()) return false;
        boolean changed = false;
        for (String propUri : reflexiveProps) {
            Property p = ResourceFactory.createProperty(propUri);
            java.util.Set<Resource> individuals = new java.util.HashSet<>();
            java.util.List<String> domains = propDomain.getOrDefault(propUri, java.util.List.of());
            if (domains.isEmpty()) {
                StmtIterator it = baseModel.listStatements(null, RDF.type, (RDFNode) null);
                while (it.hasNext()) individuals.add(it.nextStatement().getSubject());
                it.close();
            } else {
                for (String d : domains) {
                    ResIterator it = baseModel.listResourcesWithProperty(RDF.type, ResourceFactory.createResource(d));
                    while (it.hasNext()) individuals.add(it.nextResource());
                    it.close();
                }
            }
            for (Resource x : individuals) {
                if (baseModel.contains(x, p, x)) continue;
                baseModel.add(x, p, x);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /**
     * rdfs:domain 物化：?x P ?y 且 P rdfs:domain C → 补 ?x rdf:type C。
     * <p>与 OWLMicroReasoner 的 RDFS domain 推断对齐，补上超大库跳过 OWL-DL 后
     * 流式路径缺失的 domain 类型推断（此前 propDomain 只用于 ReflexiveProperty 的个体域）。</p>
     */
    private boolean applyDomain(Model baseModel, java.util.Map<String, java.util.List<String>> propDomain, long maxMat) {
        if (propDomain.isEmpty()) return false;
        boolean changed = false;
        java.util.List<Statement> snapshot = new java.util.ArrayList<>();
        StmtIterator it = baseModel.listStatements();
        while (it.hasNext()) {
            Statement s = it.next();
            if (RDF.type.getURI().equals(s.getPredicate().getURI())) continue;
            String pred = s.getPredicate().getURI();
            if (pred != null && propDomain.containsKey(pred)) snapshot.add(s);
        }
        it.close();
        for (Statement s : snapshot) {
            for (String d : propDomain.get(s.getPredicate().getURI())) {
                Resource cls = ResourceFactory.createResource(d);
                if (baseModel.contains(s.getSubject(), RDF.type, cls)) continue;
                baseModel.add(s.getSubject(), RDF.type, cls);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /**
     * rdfs:range 物化：?x P ?y 且 P rdfs:range C → 补 ?y rdf:type C。
     * <p>仅对象属性（宾语须 URI 资源）：数据属性的 range 是 xsd 类型，字面量已自带类型，
     * 无需也不该补 rdf:type。与 OWLMicroReasoner 的 RDFS range 推断对齐。</p>
     */
    private boolean applyRange(Model baseModel, java.util.Map<String, java.util.List<String>> propRange, long maxMat) {
        if (propRange.isEmpty()) return false;
        boolean changed = false;
        java.util.List<Statement> snapshot = new java.util.ArrayList<>();
        StmtIterator it = baseModel.listStatements();
        while (it.hasNext()) {
            Statement s = it.next();
            if (RDF.type.getURI().equals(s.getPredicate().getURI())) continue;
            if (!s.getObject().isURIResource()) continue;
            String pred = s.getPredicate().getURI();
            if (pred != null && propRange.containsKey(pred)) snapshot.add(s);
        }
        it.close();
        for (Statement s : snapshot) {
            Resource obj = s.getObject().asResource();
            for (String r : propRange.get(s.getPredicate().getURI())) {
                Resource cls = ResourceFactory.createResource(r);
                if (baseModel.contains(obj, RDF.type, cls)) continue;
                baseModel.add(obj, RDF.type, cls);
                changed = true;
                if (baseModel.size() > maxMat) return changed;
            }
        }
        return changed;
    }

    /** 解析 owl:oneOf 枚举类（直接 C owl:oneOf (…) 与等价 C owl:equivalentClass [owl:oneOf(…)]），返回命名类 → 成员列表。 */
    private java.util.Map<String, java.util.List<String>> parseOneOfMembers(Model m) {
        java.util.Map<String, java.util.List<String>> raw = new java.util.HashMap<>();
        if (m == null || m.isEmpty()) return raw;
        Property oneOf = ResourceFactory.createProperty(OWL_NS + "oneOf");
        StmtIterator it = m.listStatements(null, oneOf, (RDFNode) null);
        while (it.hasNext()) {
            Statement s = it.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isResource()) continue;
            java.util.List<String> ms = parseRdfList(m, s.getObject().asResource());
            if (!ms.isEmpty()) raw.put(s.getSubject().getURI(), ms);
        }
        it.close();
        java.util.Map<String, java.util.List<String>> resolved = new java.util.LinkedHashMap<>();
        for (String node : raw.keySet()) {
            if (!node.startsWith(SKOLEM_BNID_PREFIX)) resolved.put(node, raw.get(node));
        }
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");
        StmtIterator eqIt = m.listStatements(null, equivalentClass, (RDFNode) null);
        while (eqIt.hasNext()) {
            Statement s = eqIt.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            String a = s.getSubject().getURI();
            String b = s.getObject().asResource().getURI();
            java.util.List<String> aM = raw.get(a);
            java.util.List<String> bM = raw.get(b);
            if (aM == null && bM != null) resolved.put(a, bM);
            else if (bM == null && aM != null) resolved.put(b, aM);
        }
        eqIt.close();
        return resolved;
    }

    /** 解析 allValuesFrom 正向规则：C ⊑ ∀P.D（或 C ≡ ∀P.D）→ [C, P, D]（反向 ∀P.D ⊑ C 是「全值皆 D」的否定，跳过）。 */
    private java.util.List<String[]> parseAllValuesFromRules(Model m) {
        java.util.List<String[]> rules = new java.util.ArrayList<>();
        if (m == null || m.isEmpty()) return rules;
        Property onProperty = ResourceFactory.createProperty(OWL_NS + "onProperty");
        Property allValuesFrom = ResourceFactory.createProperty(OWL_NS + "allValuesFrom");
        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");
        java.util.Map<Resource, String[]> restOf = new java.util.HashMap<>();
        StmtIterator it = m.listStatements(null, allValuesFrom, (RDFNode) null);
        while (it.hasNext()) {
            Statement s = it.next();
            if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
            Statement op = s.getSubject().getProperty(onProperty);
            if (op == null || !op.getObject().isURIResource()) continue;
            restOf.put(s.getSubject(), new String[]{op.getObject().asResource().getURI(), s.getObject().asResource().getURI()});
        }
        it.close();
        for (Property pred : new Property[]{subClassOf, equivalentClass}) {
            StmtIterator lit = m.listStatements(null, pred, (RDFNode) null);
            while (lit.hasNext()) {
                Statement s = lit.next();
                if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
                String[] pd = restOf.get(s.getObject().asResource());
                if (pd != null) {
                    rules.add(new String[]{s.getSubject().getURI(), pd[0], pd[1]});
                } else if (equivalentClass.getURI().equals(pred)) {
                    pd = restOf.get(s.getSubject());
                    if (pd != null) rules.add(new String[]{s.getObject().asResource().getURI(), pd[0], pd[1]});
                }
            }
            lit.close();
        }
        return rules;
    }

    /** 解析 hasSelf 正向规则：C ⊑ ∃P.Self（或 C ≡ ∃P.Self）→ [C, P]。 */
    private java.util.List<String[]> parseHasSelfRules(Model m) {
        java.util.List<String[]> rules = new java.util.ArrayList<>();
        if (m == null || m.isEmpty()) return rules;
        Property onProperty = ResourceFactory.createProperty(OWL_NS + "onProperty");
        Property hasSelf = ResourceFactory.createProperty(OWL_NS + "hasSelf");
        Property subClassOf = ResourceFactory.createProperty(RDFS_NS + "subClassOf");
        Property equivalentClass = ResourceFactory.createProperty(OWL_NS + "equivalentClass");
        java.util.Map<Resource, String> restOf = new java.util.HashMap<>();
        StmtIterator it = m.listStatements(null, hasSelf, (RDFNode) null);
        while (it.hasNext()) {
            Statement s = it.next();
            if (!s.getSubject().isURIResource()) continue;
            Statement op = s.getSubject().getProperty(onProperty);
            if (op == null || !op.getObject().isURIResource()) continue;
            restOf.put(s.getSubject(), op.getObject().asResource().getURI());
        }
        it.close();
        for (Property pred : new Property[]{subClassOf, equivalentClass}) {
            StmtIterator lit = m.listStatements(null, pred, (RDFNode) null);
            while (lit.hasNext()) {
                Statement s = lit.next();
                if (!s.getSubject().isURIResource() || !s.getObject().isURIResource()) continue;
                String p = restOf.get(s.getObject().asResource());
                if (p != null) {
                    rules.add(new String[]{s.getSubject().getURI(), p});
                } else if (equivalentClass.getURI().equals(pred)) {
                    p = restOf.get(s.getSubject());
                    if (p != null) rules.add(new String[]{s.getObject().asResource().getURI(), p});
                }
            }
            lit.close();
        }
        return rules;
    }

    /** 收集模型中所有已知的对象属性 IRI */
    private java.util.Set<String> getKnownObjectProperties(Model model) {
        java.util.Set<String> objProps = new java.util.HashSet<>();
        if (model == null) return objProps;
        Resource owlObjProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#ObjectProperty");
        StmtIterator it = model.listStatements(null, RDF.type, owlObjProp);
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                if (s.getSubject().isURIResource()) {
                    objProps.add(s.getSubject().getURI());
                }
            }
        } finally {
            it.close();
        }
        // 对象属性原子可能以标准 IndividualPropertyAtom 或本代码库兼容的 ObjectPropertyAtom 序列化
        Resource indPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#IndividualPropertyAtom");
        Resource objPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#ObjectPropertyAtom");
        Property propertyPred = ResourceFactory.createProperty("http://www.w3.org/2003/11/swrl#propertyPredicate");
        for (Resource atomType : new Resource[]{indPropAtomType, objPropAtomType}) {
            StmtIterator atomIt = model.listStatements(null, RDF.type, atomType);
            try {
                while (atomIt.hasNext()) {
                    Statement atomStmt = atomIt.next();
                    Statement propStmt = atomStmt.getSubject().getProperty(propertyPred);
                    if (propStmt != null && propStmt.getObject().isURIResource()) {
                        objProps.add(propStmt.getObject().asResource().getURI());
                    }
                }
            } finally {
                atomIt.close();
            }
        }
        return objProps;
    }

    /** 收集模型中所有已知的数据属性 IRI */
    private java.util.Set<String> getKnownDatatypeProperties(Model model) {
        java.util.Set<String> dataProps = new java.util.HashSet<>();
        if (model == null) return dataProps;
        Resource owlDataProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#DatatypeProperty");
        StmtIterator it = model.listStatements(null, RDF.type, owlDataProp);
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                if (s.getSubject().isURIResource()) {
                    dataProps.add(s.getSubject().getURI());
                }
            }
        } finally {
            it.close();
        }
        Resource dataPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#DatavaluedPropertyAtom");
        Property propertyPred = ResourceFactory.createProperty("http://www.w3.org/2003/11/swrl#propertyPredicate");
        StmtIterator atomIt = model.listStatements(null, RDF.type, dataPropAtomType);
        try {
            while (atomIt.hasNext()) {
                Statement atomStmt = atomIt.next();
                Statement propStmt = atomStmt.getSubject().getProperty(propertyPred);
                if (propStmt != null && propStmt.getObject().isURIResource()) {
                    dataProps.add(propStmt.getObject().asResource().getURI());
                }
            }
        } finally {
            atomIt.close();
        }
        return dataProps;
    }

    /** 判断属性是否为对象属性 */
    public static boolean isObjectProperty(String propUri, Model model, java.util.Set<String> knownObjProps) {
        if (propUri == null) return false;
        if (knownObjProps != null && knownObjProps.contains(propUri)) return true;
        if (model == null) return false;
        Resource propRes = ResourceFactory.createResource(propUri);
        Resource owlObjProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#ObjectProperty");
        if (model.contains(propRes, RDF.type, owlObjProp)) return true;
        Resource indPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#IndividualPropertyAtom");
        Resource objPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#ObjectPropertyAtom");
        Property propertyPred = ResourceFactory.createProperty("http://www.w3.org/2003/11/swrl#propertyPredicate");
        StmtIterator it = model.listStatements(null, propertyPred, propRes);
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                if (model.contains(s.getSubject(), RDF.type, indPropAtomType)
                        || model.contains(s.getSubject(), RDF.type, objPropAtomType)) {
                    return true;
                }
            }
        } finally {
            it.close();
        }
        return false;
    }

    /** 判断属性是否为数据属性 */
    public static boolean isDatatypeProperty(String propUri, Model model, java.util.Set<String> knownDataProps) {
        if (propUri == null) return false;
        if (knownDataProps != null && knownDataProps.contains(propUri)) return true;
        if (model == null) return false;
        Resource propRes = ResourceFactory.createResource(propUri);
        Resource owlDataProp = ResourceFactory.createResource("http://www.w3.org/2002/07/owl#DatatypeProperty");
        if (model.contains(propRes, RDF.type, owlDataProp)) return true;
        Resource dataPropAtomType = ResourceFactory.createResource("http://www.w3.org/2003/11/swrl#DatavaluedPropertyAtom");
        Property propertyPred = ResourceFactory.createProperty("http://www.w3.org/2003/11/swrl#propertyPredicate");
        StmtIterator it = model.listStatements(null, propertyPred, propRes);
        try {
            while (it.hasNext()) {
                Statement s = it.next();
                if (model.contains(s.getSubject(), RDF.type, dataPropAtomType)) return true;
            }
        } finally {
            it.close();
        }
        return false;
    }

    /** 校验并过滤非法推断三元组（落点 7） */
    public static int filterInvalidInferredTriples(Model inferred, Model schemaModel,
                                                   java.util.Set<String> knownObjProps,
                                                   java.util.Set<String> knownDataProps) {
        if (inferred == null || inferred.isEmpty()) return 0;
        java.util.List<Statement> invalidStmts = new java.util.ArrayList<>();
        StmtIterator fit = inferred.listStatements();
        while (fit.hasNext()) {
            Statement stmt = fit.nextStatement();
            String pred = stmt.getPredicate().getURI();
            if (isObjectProperty(pred, schemaModel, knownObjProps) && stmt.getObject().isLiteral()) {
                invalidStmts.add(stmt);
                log.warn("[Reasoning-Guard] 拦截非法推断三元组(对象属性含字面量): <{}> <{}> \"{}\"",
                        stmt.getSubject().getURI(), pred, stmt.getObject().asLiteral().getLexicalForm());
            } else if (isDatatypeProperty(pred, schemaModel, knownDataProps) && !stmt.getObject().isLiteral()) {
                invalidStmts.add(stmt);
                log.warn("[Reasoning-Guard] 拦截非法推断三元组(数据属性含URI): <{}> <{}> <{}>",
                        stmt.getSubject().getURI(), pred, stmt.getObject().asResource().getURI());
            }
        }
        fit.close();
        if (!invalidStmts.isEmpty()) {
            inferred.remove(invalidStmts);
            log.info("[Reasoning-Guard] 共剔除 {} 条类型违规推断三元组", invalidStmts.size());
        }
        return invalidStmts.size();
    }

    /** 判定某 Jena Rule 对应的 SWRL 规则是否为聚合规则（body 含 count/sum/avg/mean/min/max 聚合 builtin）。 */
    private boolean isAggregateSwrlRule(Model model, Rule rule) {
        if (model == null || rule == null) return false;
        String ruleName = rule.getName();
        if (ruleName == null || ruleName.isBlank()) return false;
        Resource swrlImpType = ResourceFactory.createResource(SWRL_NS + "Imp");
        Resource builtinAtomType = ResourceFactory.createResource(SWRL_NS + "BuiltinAtom");
        Property builtinAttr = ResourceFactory.createProperty(SWRL_NS + "builtin");
        Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        String rdfNs = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
        Property rdfFirst = ResourceFactory.createProperty(rdfNs + "first");
        Property rdfRest = ResourceFactory.createProperty(rdfNs + "rest");
        Resource rdfNil = ResourceFactory.createResource(rdfNs + "nil");

        for (Resource imp : model.listResourcesWithProperty(RDF.type, swrlImpType).toList()) {
            if (imp.getURI() == null || !ruleName.equals(jenaSafeRuleName(imp.getURI()))) continue;
            java.util.List<Resource> bodyAtoms = traverseRdfList(model, imp.getProperty(swrlBody),
                    rdfFirst, rdfRest, rdfNil);
            for (Resource atom : bodyAtoms) {
                if (!model.contains(atom, RDF.type, builtinAtomType)) continue;
                Statement builtinStmt = atom.getProperty(builtinAttr);
                if (builtinStmt == null || !builtinStmt.getObject().isResource()) continue;
                String builtinUri = builtinStmt.getResource().getURI();
                if (builtinUri != null
                        && (builtinUri.equals(SWRLB_NS + "count") || builtinUri.equals(SWRLB_NS + "sum")
                            || builtinUri.equals(SWRLB_NS + "avg") || builtinUri.equals(SWRLB_NS + "mean")
                            || builtinUri.equals(SWRLB_NS + "min") || builtinUri.equals(SWRLB_NS + "max"))) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    private java.util.List<String> extractBodyPropsFromSumRule(Rule rule, Model model, java.util.Set<String> knownObjProps) {
        java.util.List<String> props = new java.util.ArrayList<>();
        String ruleStr = rule.toString();
        // 前置/中间 0 默认注入只为「聚合规则」喂底（sum/count/avg/mean/min/max 分组归约，需从缺失分量补 0 起步）。
        // 纯过滤/链式规则（equal/ge/le/lessThan 等，如「自动评级」`(?s hasGrade ?g) equal(?g,"E") -> (?s hasGrade "E")`）
        // 读 head 属性不参与聚合，补 0 属过提取：会把 0 塞进未命中任何规则的实例，污染 OxiRS 输入与 already-known 归因。
        // 注意：不能对 fcJenaRules 的 rule.toString() 做 detectAggregate——该路径（reorderForJena=true）已把聚合 builtin
        // （swrlb:sum/count/...）经 mapSwrlBuiltin 返回 null 而剥离，detectAggregate 恒为 null 会误伤聚合规则。
        // 故回查原始 swrl:Imp 的 body builtin 判定聚合。
        if (!isAggregateSwrlRule(model, rule)) {
            return props;
        }
        int arrowIdx = ruleStr.indexOf(" -> ");
        String body = arrowIdx > 0 ? ruleStr.substring(0, arrowIdx) : ruleStr;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\(\\?\\w+ <([^>]+)> \\?\\w+\\)").matcher(body);
        while (m.find()) {
            String uri = m.group(1);
            if (!uri.equals("http://www.w3.org/1999/02/22-rdf-syntax-ns#type")
                    && !isObjectProperty(uri, model, knownObjProps)
                    && !props.contains(uri)) {
                props.add(uri);
            }
        }
        return props;
    }

    private java.util.List<String> extractBodyPropsFromSumRule(Rule rule) {
        return extractBodyPropsFromSumRule(rule, null, null);
    }

    /** 从规则中提取 head 属性主体变量在 body 中所绑定的目标类 IRI（落点 8） */
    private java.util.List<String> extractAllTargetClassesFromRule(Rule rule, Model schemaModel) {
        java.util.List<String> classes = new java.util.ArrayList<>();
        String ruleStr = rule.toString();
        int arrowIdx = ruleStr.indexOf(" -> ");
        if (arrowIdx <= 0) {
            return extractAllTargetClassesFallback(ruleStr);
        }
        String body = ruleStr.substring(0, arrowIdx);
        String head = ruleStr.substring(arrowIdx + 4);

        // 1. 提取 head 中原子的主体变量名和谓词 URI
        java.util.regex.Matcher headMatcher = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+<([^>]+)>").matcher(head);
        java.util.Set<String> headSubjVars = new java.util.LinkedHashSet<>();
        java.util.Set<String> headPropUris = new java.util.LinkedHashSet<>();
        while (headMatcher.find()) {
            headSubjVars.add(headMatcher.group(1));
            headPropUris.add(headMatcher.group(2));
        }

        // 2. 在 body 中只寻找匹配 head 主体变量的 ClassAtom: (?var rdf:type <clsUri>)
        for (String var : headSubjVars) {
            java.util.regex.Matcher bodyTypeMatcher = java.util.regex.Pattern.compile(
                    "\\(\\?" + java.util.regex.Pattern.quote(var) + "\\s+(?:rdf:type|<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)").matcher(body);
            while (bodyTypeMatcher.find()) {
                String cls = bodyTypeMatcher.group(1);
                if (!classes.contains(cls)) classes.add(cls);
            }
        }

        // 3. 若 body 未显式为该主体变量声明 ClassAtom，回退查询 head 属性的 rdfs:domain。
        //    本体里「多个类共用同一数据属性」会声明成 rdfs:domain [ owl:unionOf (...) ]（空白节点），
        //    旧实现只认 URI domain，union 会被跳过 → 退到「body 全部 ClassAtom」的错误兜底，
        //    写回目标类算错（例：台区日线损 inputPower 被算成 TransformerArea），
        //    规则命中了但推断结果写不出去。这里展开 union 的成员类。
        if (classes.isEmpty() && schemaModel != null) {
            Property rdfsDomain = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#domain");
            Property owlUnionOf = ResourceFactory.createProperty("http://www.w3.org/2002/07/owl#unionOf");
            for (String propUri : headPropUris) {
                Property p = ResourceFactory.createProperty(propUri);
                StmtIterator it = schemaModel.listStatements(p, rdfsDomain, (RDFNode) null);
                try {
                    while (it.hasNext()) {
                        Statement s = it.next();
                        RDFNode dom = s.getObject();
                        if (dom == null || !dom.isResource()) continue;
                        Resource domRes = dom.asResource();
                        // 命名类 domain：直接作为目标类
                        if (dom.isURIResource()) {
                            String domainUri = domRes.getURI();
                            if (domainUri != null && !classes.contains(domainUri)) classes.add(domainUri);
                        }
                        // 匿名（或命名）union 节点：展开 owl:unionOf 列表中的成员类
                        Statement unionStmt = domRes.getProperty(owlUnionOf);
                        if (unionStmt != null && unionStmt.getObject().isResource()) {
                            collectUnionMemberClasses(unionStmt.getResource(), classes);
                        }
                    }
                } finally {
                    it.close();
                }
            }
        }

        // 4. 若依然为空，作为最后兜底提取 body 内的所有 ClassAtom
        if (classes.isEmpty()) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "\\(\\?\\w+\\s+(?:rdf:type|<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)").matcher(body);
            while (m.find()) {
                String clsUri = m.group(1);
                if (!classes.contains(clsUri)) classes.add(clsUri);
            }
            if (!classes.isEmpty()) {
                log.warn("[Jena-SWRL] 规则 Head 主体变量未绑定 ClassAtom 且无 domain 声明，降级使用 body 全部类: {}", classes);
            }
        }
        return classes;
    }

    /**
     * 展开 {@code owl:unionOf} 的 RDF 列表，把成员类 URI 加入 {@code out}。
     * <p>用于 head 主体变量没有 ClassAtom 时的 domain 回退：本体把「多个类共用同一属性」
     * 声明成 {@code rdfs:domain [ owl:unionOf (A B C) ]}，不展开会把写回目标类算错。
     * 防御环/畸形 RDF 列表（seen 去重）。匿名成员（如 owl:Restriction）跳过。</p>
     */
    private void collectUnionMemberClasses(Resource listHead, java.util.List<String> out) {
        java.util.Set<Resource> seen = new java.util.HashSet<>();
        Resource cur = listHead;
        while (cur != null && !RDF.nil.equals(cur) && seen.add(cur)) {
            Statement first = cur.getProperty(RDF.first);
            if (first != null && first.getObject().isURIResource()) {
                String cls = first.getResource().getURI();
                if (cls != null && !out.contains(cls)) out.add(cls);
            }
            Statement rest = cur.getProperty(RDF.rest);
            cur = (rest != null && rest.getObject().isResource()) ? rest.getResource() : null;
        }
    }

    private java.util.List<String> extractAllTargetClassesFallback(String ruleStr) {
        java.util.List<String> classes = new java.util.ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\(\\?\\w+\\s+(?:rdf:type|<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)").matcher(ruleStr);
        while (m.find()) {
            String clsUri = m.group(1);
            if (!classes.contains(clsUri)) classes.add(clsUri);
        }
        return classes;
    }

    private java.util.List<String> extractAllTargetClassesFromRule(Rule rule) {
        return extractAllTargetClassesFromRule(rule, null);
    }

    /**
     * 提取规则体（body）内的所有 ClassAtom 类 URI（规则触发的输入类，如 ?s rdf:type Station）。
     * 与 {@link #extractAllTargetClassesFromRule} 不同：那个返回 head 主体（输出）类、用于写回清旧值；
     * 这个返回 body 全部输入类、用于投影收集实例。「head 主体是派生子对象、body 引用 Station/Branch」的
     * 规则必须把 Station/Branch 一并投影，否则输入类实例缺失 → 0 bindings。
     */
    /** 最多数到 cap+1 个实例，避免大类全量遍历；用于维表类判定。 */
    private int countClassInstancesUpTo(Model model, String classUri, int cap) {
        if (model == null || classUri == null || classUri.isEmpty() || cap < 0) return 0;
        int n = 0;
        org.apache.jena.rdf.model.ResIterator it =
                model.listResourcesWithProperty(RDF.type, ResourceFactory.createResource(classUri));
        try {
            while (it.hasNext() && n <= cap) {
                it.nextResource();
                n++;
            }
        } finally {
            it.close();
        }
        return n;
    }

    private java.util.List<String> extractBodyClassUris(Rule rule) {
        java.util.List<String> classes = new java.util.ArrayList<>();
        String ruleStr = rule.toString();
        int arrowIdx = ruleStr.indexOf(" -> ");
        String body = arrowIdx > 0 ? ruleStr.substring(0, arrowIdx) : ruleStr;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\(\\?\\w+\\s+(?:rdf:type|<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)").matcher(body);
        while (m.find()) {
            String clsUri = m.group(1);
            if (!classes.contains(clsUri)) classes.add(clsUri);
        }
        return classes;
    }

    /**
     * 从 SWRL TTL 结构直接提取规则 body 的 ClassAtom 类 URI 与属性原子谓词 URI，
     * 供「转换失败被 ruleByUri 丢弃的 FC 规则」兜底投影。这类规则（通常含复杂 builtin 的自连接规则）
     * 拿不到 Jena Rule 对象，但其 body 引用的输入类/属性仍必须进投影，否则自连接 SPARQL 求值因投影漏类 0 命中。
     */
    private void extractBodyAtomsFromSwrl(String ruleUri, Model schemaModel,
                                          java.util.Set<String> targetClasses,
                                          java.util.Set<String> bodyPropUris,
                                          java.util.Set<String> headPropUris,
                                          java.util.Set<String> bodyClassUris) {
        if (ruleUri == null || schemaModel == null) return;
        Resource imp = schemaModel.getResource(ruleUri);
        if (imp == null) return;
        Property swrlBody = ResourceFactory.createProperty(SWRL_NS + "body");
        Property swrlHead = ResourceFactory.createProperty(SWRL_NS + "head");
        Property classPred = ResourceFactory.createProperty(SWRL_NS + "classPredicate");
        Property propertyPred = ResourceFactory.createProperty(SWRL_NS + "propertyPredicate");
        Resource classAtomType = ResourceFactory.createResource(SWRL_NS + "ClassAtom");
        Property rdfFirst = ResourceFactory.createProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#first");
        Property rdfRest = ResourceFactory.createProperty("http://www.w3.org/1999/02/22-rdf-syntax-ns#rest");
        Resource rdfNil = ResourceFactory.createResource("http://www.w3.org/1999/02/22-rdf-syntax-ns#nil");

        java.util.List<Resource> bodyAtoms = traverseRdfList(schemaModel, imp.getProperty(swrlBody), rdfFirst, rdfRest, rdfNil);
        for (Resource atom : bodyAtoms) {
            if (schemaModel.contains(atom, RDF.type, classAtomType)) {
                Resource cls = atom.getPropertyResourceValue(classPred);
                if (cls != null && cls.getURI() != null) {
                    targetClasses.add(cls.getURI());
                    if (bodyClassUris != null) bodyClassUris.add(cls.getURI());
                }
            } else {
                Resource prop = atom.getPropertyResourceValue(propertyPred);
                if (prop != null && prop.getURI() != null) bodyPropUris.add(prop.getURI());
            }
        }
        java.util.List<Resource> headAtoms = traverseRdfList(schemaModel, imp.getProperty(swrlHead), rdfFirst, rdfRest, rdfNil);
        for (Resource atom : headAtoms) {
            if (schemaModel.contains(atom, RDF.type, classAtomType)) continue;
            Resource prop = atom.getPropertyResourceValue(propertyPred);
            if (prop != null && prop.getURI() != null) headPropUris.add(prop.getURI());
        }
    }

    // ==================== Jena SWRL 方法结束 ====================

    /**
     * 解析 SPARQL 查询结果行的公共逻辑。
     */
    private List<Map<String, String>> collectSparqlResultRows(ResultSet results) {
        List<String> variables = results.getResultVars();
        List<Map<String, String>> resultList = new ArrayList<>();
        while (results.hasNext()) {
            QuerySolution solution = results.next();
            Map<String, String> row = new HashMap<>();
            for (String var : variables) {
                org.apache.jena.rdf.model.RDFNode node = solution.get(var);
                if (node == null) {
                    row.put(var, null);
                } else if (node.isURIResource()) {
                    row.put(var, node.asResource().getURI());
                } else if (node.isLiteral()) {
                    row.put(var, node.asLiteral().getString());
                } else if (node.isAnon()) {
                    row.put(var, node.asResource().getId().getLabelString());
                } else {
                    row.put(var, node.toString());
                }
            }
            resultList.add(row);
        }
        return resultList;
    }

    /**
     * 构建成功 SPARQL 结果。
     */
    private SparqlQueryResult buildSparqlSuccessResult(ResultSet results) {
        List<Map<String, String>> resultList = collectSparqlResultRows(results);
        return SparqlQueryResult.builder()
                .success(true)
                .variables(results.getResultVars())
                .results(resultList)
                .resultCount(resultList.size())
                .build();
    }

    /**
     * 在硬超时看门狗下执行 SELECT 并物化结果。
     * 到点由独立线程 {@code qexec.abort()} 中断查询——即使卡在 GROUP BY / UNION / DISTINCT /
     * 属性路径等急算算子内部也会抛 QueryCancelledException，使外层 READ 事务的 finally
     * 能及时 {@code end()} 释放读锁，而不是无限期占用 TDB2 读锁阻塞同租户写/删除。
     */
    private SparqlQueryResult runSelectWithHardTimeout(QueryExecution qexec, long timeoutMs) {
        // 与 .timeout() 语义一致：<=0 视为不设超时，不挂看门狗（避免误杀所有查询）。
        ScheduledFuture<?> watchdog = timeoutMs > 0
                ? sparqlWatchdog.schedule(qexec::abort, timeoutMs, TimeUnit.MILLISECONDS)
                : null;
        try {
            ResultSet results = qexec.execSelect();
            return buildSparqlSuccessResult(results);
        } finally {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
        }
    }

    /**
     * 执行 SPARQL 查询（基于 Dataset，保留命名图结构）
     * 相比旧版 executeSparqlQuery(Model, String)，此方法直接对 Dataset 执行查询，
     * SPARQL 中的 GRAPH <uri> 子句可正确解析命名图。
     */
    public SparqlQueryResult executeSparqlQuery(Dataset dataset, String sparqlQuery) {
        return executeSparqlQuery(dataset, sparqlQuery, sparqlTimeoutMs);
    }

    /**
     * 执行 SPARQL 查询（基于 Dataset，保留命名图结构），指定查询超时（毫秒）。
     * chat 侧用更短超时快速失败，避免坏查询熬满全局默认超时。
     */
    public SparqlQueryResult executeSparqlQuery(Dataset dataset, String sparqlQuery, long timeoutMs) {
        try {
            String enrichedQuery = injectResultLimit(ensureSparqlPrefixes(sparqlQuery));
            log.debug("执行SPARQL查询 (Dataset, 保留命名图): {}", enrichedQuery.substring(0, Math.min(200, enrichedQuery.length())));

            Query query = QueryFactory.create(enrichedQuery);
            try (QueryExecution qexec = QueryExecution.dataset(dataset)
                    .query(query)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()) {
                return runSelectWithHardTimeout(qexec, timeoutMs);
            }
        } catch (Exception e) {
            log.error("SPARQL查询执行失败", e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    /**
     * 执行 SPARQL 查询（基于 Model，无命名图）
     * 注意：不保留 GRAPH 上下文，仅适用于 BC 内部或不需要 GRAPH 子句的场景。
     * 需要 GRAPH 子句的查询请使用 executeSparqlQuery(Dataset, String)。
     */
    public SparqlQueryResult executeSparqlQuery(Model model, String sparqlQuery) {
        return executeSparqlQuery(model, sparqlQuery, sparqlTimeoutMs);
    }

    /**
     * 执行 SPARQL 查询（基于 Model，无命名图），指定查询超时（毫秒）。
     * 注意：不保留 GRAPH 上下文，仅适用于 BC 内部或不需要 GRAPH 子句的场景。
     */
    public SparqlQueryResult executeSparqlQuery(Model model, String sparqlQuery, long timeoutMs) {
        try {
            String enrichedQuery = injectResultLimit(ensureSparqlPrefixes(sparqlQuery));
            log.debug("执行SPARQL查询 (Model, 无命名图): {}", enrichedQuery.substring(0, Math.min(200, enrichedQuery.length())));

            Query query = QueryFactory.create(enrichedQuery);
            try (QueryExecution qexec = QueryExecution.model(model)
                    .query(query)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()) {
                return runSelectWithHardTimeout(qexec, timeoutMs);
            }
        } catch (Exception e) {
            log.error("SPARQL查询执行失败", e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    /**
     * 执行 SPARQL 查询（按 ontologyId 从 TDB2 查找模型）
     * 首次查询时自动触发 Pellet 推理物化（后台异步，本次查询立即返回）
     */
    public SparqlQueryResult executeSparqlQuery(String tenantId, String ontologyId, String sparqlQuery) {
        return executeSparqlQueryInternal(tenantId, ontologyId, sparqlQuery, sparqlTimeoutMs);
    }

    /**
     * 执行 SPARQL 查询（按 ontologyId 从 TDB2 查找模型），指定查询超时（毫秒）。
     * chat 侧用更短超时（10s）快速失败，避免坏查询熬满全局 30s。
     */
    public SparqlQueryResult executeSparqlQuery(String tenantId, String ontologyId, String sparqlQuery, long timeoutMs) {
        return executeSparqlQueryInternal(tenantId, ontologyId, sparqlQuery, timeoutMs);
    }

    private SparqlQueryResult executeSparqlQueryInternal(String tenantId, String ontologyId, String sparqlQuery, long timeoutMs) {
        // IAM 细粒度权限：实例级读授权（按 graphUri 判定 READ，祖先链覆盖租户/组织级；
        // 堵住「租户级放行但实例级授权未生效」的横向越权；内部服务/后台线程经 CurrentSubject 放行）
        sparqlGuard.checkInstanceRead(tenantId, ontologyId);
        // P3：谓词级 + 类级 deny 改写（先谓词 FILTER 排除，再类级 FILTER NOT EXISTS 排除；一次赋值保持 effectively final）
        String guardedSparql = sparqlGuard.applyClassFilter(
                sparqlGuard.applyPredicateFilter(sparqlQuery, tenantId, ontologyId), tenantId, ontologyId);
        // 首次查询时检查 TDB2 元数据，若已持久化物化标记则恢复，否则后台触发 Pellet 推理
        // 注意：如果之前物化已失败（如数据问题导致异常），跳过物化避免死循环重试
        if (!pelletMaterialized.containsKey(materializeCacheKey(tenantId, ontologyId))) {
            if (rematerializingInFlight.contains(materializeCacheKey(tenantId, ontologyId))) {
                // 正在显式重物化（clearAndRematerialize 在途）：不把 TDB2 旧标记读回内存、不重复触发后台物化，
                // 否则旧标记会让 3591 双重检查误判「已物化」而跳过重物化。本次查询直接以当前数据执行。
            } else if (isPelletMaterializedInTdb2(tenantId, ontologyId)) {
                pelletMaterialized.put(materializeCacheKey(tenantId, ontologyId), true);
                pelletMaterializeFailed.remove(materializeCacheKey(tenantId, ontologyId));
                pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, ontologyId));
                log.info("[Pellet] 从 TDB2 元数据恢复物化状态: {}", ontologyId);
            } else if (pelletMaterializeSkipped.containsKey(materializeCacheKey(tenantId, ontologyId))) {
                // 设计内跳过（如模型过大），静默跳过，不反复告警
                log.debug("[Pellet] 推理物化已跳过 ({}): {}", ontologyId, pelletMaterializeSkipped.get(materializeCacheKey(tenantId, ontologyId)));
            } else if (pelletMaterializeFailed.containsKey(materializeCacheKey(tenantId, ontologyId))) {
                log.warn("[Pellet] 推理物化之前已失败 ({}), 跳过重试。前次错误: {}",
                        ontologyId, pelletMaterializeFailed.get(materializeCacheKey(tenantId, ontologyId)));
            } else {
                // 后台异步物化：本次查询立即以无推理结果执行，避免查询线程同步跑 Pellet 卡死百秒
                materializePelletInferencesAsync(tenantId, ontologyId, null);
            }
        }

        // 读事务带超时：并发写锁（数据源构建/推理/落库）占用时快速失败而非无限挂起。
        // 读超时必须 ≥ 查询自身超时（timeoutMs），否则查询还没跑完就被外层读事务放弃，
        // 留下孤儿 worker + 二次报错；加 READ_TIMEOUT_GRACE_SECONDS 缓冲覆盖 begin(READ)/end() 开销。
        long readTimeoutSec = Math.max(sparqlReadTimeoutSec, timeoutMs / 1000 + READ_TIMEOUT_GRACE_SECONDS);
        try {
            return readWithTimeout(tenantId, ontologyId, tdb2Dataset -> {
                Model model = tdb2Dataset.getNamedModel(ontologyId);
                if (model.isEmpty()) {
                    // 诊断：列出该租户 TDB2 里实际存在的命名图名，定位数据是否落到别的图名（中文/编码
                    // 归一化）或别的租户目录（读错 tenant）。只列名字不做 size()，避免大库计数开销。
                    java.util.List<String> existing = new java.util.ArrayList<>();
                    Iterator<String> nit = tdb2Dataset.listNames();
                    while (nit.hasNext()) {
                        existing.add(nit.next());
                        if (existing.size() >= 50) break; // 防异常大量图刷屏，截断
                    }
                    log.warn("[TDB2] 命名图为空: graphUri={}, tenant={}, 该租户现有命名图({})={}",
                            ontologyId, tenantId, existing.size(), existing);
                    return SparqlQueryResult.builder()
                            .success(false)
                            .errorMessage("本体未加载到 TDB2: " + ontologyId)
                            .build();
                }

                // 构造「仅包含目标命名图」的 scoped Dataset，避免查询跨到其他本体实例。
                // 关键优化：用 DatasetGraphMapLink 按引用挂载 TDB2 的图，而非旧版
                // scopedDs.setDefaultModel(model) 那样把整个实例图拷贝进内存——实例图可能达上百万三元组。
                DatasetGraph dsg = DatasetGraphFactory.create(model.getGraph());
                dsg.addGraph(NodeFactory.createURI(ontologyId), model.getGraph());

                // 同时挂入本体的溯源命名图（只引用、不拷贝），让 SPARQL 的 GRAPH 子句能查询到
                String provPrefix = ontologyId + ":prov:rule:";
                Iterator<String> allNames = tdb2Dataset.listNames();
                while (allNames.hasNext()) {
                    String name = allNames.next();
                    if (name.startsWith(provPrefix)) {
                        dsg.addGraph(NodeFactory.createURI(name), tdb2Dataset.getNamedModel(name).getGraph());
                    }
                }
                Dataset scopedDs = DatasetFactory.wrap(dsg);

                // BC 拦截: 检查 SPARQL 是否命中 BC 规则
                SparqlQueryInterceptor interceptor = interceptorCache.get(ontologyId);
                if (bcEnabled && oxirsClient != null && oxirsClient.isEnabled()
                        && interceptor != null && interceptor.hasBcPredicates()) {
                    SparqlQueryInterceptor.InterceptionResult intercepted = interceptor.analyze(guardedSparql);
                    if (intercepted.hasBc()) {
                        return executeSparqlWithBC(tenantId, scopedDs, model, guardedSparql, ontologyId, intercepted);
                    }
                }

                return executeSparqlQuery(scopedDs, guardedSparql, timeoutMs);
            }, readTimeoutSec);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            // 读超时（并发写锁占用）或事务体内异常统一转失败结果，保持「不抛非业务异常」的原契约
            log.error("SPARQL查询执行失败", e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("SPARQL查询失败: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 执行 SPARQL 1.1 Update（INSERT DATA / DELETE DATA / DELETE WHERE / DELETE{...}INSERT{...}WHERE）。
     * <p>
     * 写入范围限定在 {@code graphUri} 对应的命名图：面板查询默认不带 GRAPH 子句，这里直接对该命名图的
     * Graph 执行更新，因此增删改只会落在当前选中的实例/本体库上，不会误改同租户下的其它命名图。
     * <p>
     * 注意：这是绕过实例化流水线的直写入口——写入不生成溯源三元组、不触发 BC/Pellet 推理；
     * 调用方须在成功后刷新概览统计（{@code OverviewStatsService.onGraphMutated}）。
     */
    public SparqlQueryResult executeSparqlUpdate(String tenantId, String graphUri, String sparqlUpdate) {
        if (graphUri == null || graphUri.isBlank()) {
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("缺少目标命名图，无法执行 SPARQL 更新")
                    .build();
        }
        // IAM 细粒度权限：实例级写授权（按 graphUri 判定 WRITE，祖先链覆盖租户/组织级；
        // 堵住「租户级写放行但实例级授权未生效」的横向越权）
        sparqlGuard.checkInstanceWrite(tenantId, graphUri);
        UpdateRequest updateRequest;
        try {
            // 复用查询侧的前缀兜底：rdf:/rdfs:/owl: 等未声明时自动补齐，PREFIX 块对 Update 同样合法
            updateRequest = UpdateFactory.create(ensureSparqlPrefixes(sparqlUpdate));
        } catch (Exception e) {
            log.warn("SPARQL 更新语句解析失败: graph={}, error={}", graphUri, e.getMessage());
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("SPARQL 更新语法错误: " + e.getMessage())
                    .build();
        }
        // IAM 谓词级 deny：写入触及 DENY PREDICATE 策略的谓词则整体拒绝（fail-closed）
        sparqlGuard.checkUpdatePredicates(updateRequest, graphUri);
        try {
            // 走租户单写队列 + 写事务：TDB2 是单写者模型，直接 begin(WRITE) 会与其它写入互撞
            Boolean graphExisted = tenantManager.inWrite(tenantId, ds -> {
                boolean existed = ds.containsNamedModel(graphUri);
                Graph target = ds.asDatasetGraph().getGraph(NodeFactory.createURI(graphUri));
                UpdateAction.execute(updateRequest, target);
                return existed;
            }, deleteWriteTimeout());
            if (!Boolean.TRUE.equals(graphExisted)) {
                // 命名图此前不存在：写入会新建一个只含本次三元组的图。多半是选错实例/图名拼错，
                // 或该实例数据已被清空——留日志便于排查「写入成功但查不到原数据」。
                log.warn("[SPARQL更新] 目标命名图此前不存在，已按更新内容新建: tenant={}, graph={}", tenantId, graphUri);
            }
            log.info("SPARQL 更新执行成功: tenant={}, graph={}, update={}", tenantId, graphUri,
                    sparqlUpdate.length() > 200 ? sparqlUpdate.substring(0, 200) + "..." : sparqlUpdate);
            return SparqlQueryResult.builder()
                    .success(true)
                    .variables(List.of())
                    .results(List.of())
                    .resultCount(0)
                    .build();
        } catch (Exception e) {
            log.error("SPARQL 更新执行失败: tenant={}, graph={}", tenantId, graphUri, e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("SPARQL 更新执行失败: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 数据集级 SPARQL 查询：对某个租户的整个 TDB2 Dataset 执行查询。
     * <p>不限定单个本体，默认图查询会命中该租户下所有命名图（{@code TDB2.symUnionDefaultGraph=true}），
     * {@code GRAPH ?g} 则遍历全部命名图。直接对 TDB2 的 Dataset 执行，不做任何图拷贝。</p>
     */
    public SparqlQueryResult executeSparqlQueryOnDataset(String tenantId, String sparqlQuery) {
        // IAM 细粒度权限：图级读授权（租户/组织级→不限制；实例级→注入 FROM/FILTER 限定授权图）
        // 再叠加谓词/类级限制（fail-closed）：DENY 取各可读图并集全局应用，ALLOW 白名单无法安全合并则拒绝。
        // 单次赋值保持 effectively final，供下方 readWithTimeout 的 lambda 捕获。
        String guardedSparql = sparqlGuard.applyDatasetPredicateClassFilter(
                sparqlGuard.applyGraphRestriction(sparqlQuery, tenantId), tenantId);
        // 与 executeSparqlQueryInternal 一致走 readWithTimeout：begin(READ) 在并发写锁占用时无限阻塞，
        // 用独立线程 + 超时快速失败，避免数据集级查询把请求线程永久挂死（此前是裸 begin(READ)）。
        long readTimeoutSec = Math.max(sparqlReadTimeoutSec, sparqlTimeoutMs / 1000 + READ_TIMEOUT_GRACE_SECONDS);
        try {
            return readWithTimeout(tenantId, tenantId, ds -> executeSparqlQuery(ds, guardedSparql), readTimeoutSec);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("数据集级 SPARQL 查询失败", e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("数据集级 SPARQL 查询失败: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 执行 SPARQL 查询并合并 OxiRS BC 推理结果。
     */
    private SparqlQueryResult executeSparqlWithBC(String tenantId, Dataset dataset, Model model, String sparqlQuery,
                                                   String ontologyId,
                                                   SparqlQueryInterceptor.InterceptionResult intercepted) {
        log.info("[BC-Query] BC 拦截命中: {} BC patterns, ontologyId={}",
                intercepted.getBcPatterns().size(), ontologyId);

        // TDB2 direct 查询使用 Dataset（保留命名图结构，支持 GRAPH 子句）
        SparqlQueryResult tdb2Result = executeSparqlQuery(dataset, sparqlQuery);

        List<Map<String, String>> bcResults = List.of();
        List<String> matchedRules = new ArrayList<>();
        if (oxirsClient != null && oxirsClient.isEnabled()) {
            Map<String, List<RuleProfile>> predicateIndex = bcPredicateIndex.get(ontologyId);
            if (predicateIndex != null) {
                // 收集 BC 规则
                List<com.ontomind.oxirs.grpc.Rule> bcRules = new ArrayList<>();
                for (SparqlQueryInterceptor.TriplePattern pattern : intercepted.getBcPatterns()) {
                    String pred = pattern.getPredicate();
                    if (pred != null && predicateIndex.containsKey(pred)) {
                        for (RuleProfile rp : predicateIndex.get(pred)) {
                            bcRules.add(com.ontomind.oxirs.grpc.Rule.newBuilder()
                                    .setId(rp.getRuleId())
                                    .setName(rp.getRuleName())
                                    .setSwrlText(rp.getSwrlText())
                                    .setJenaRuleText(buildJenaRuleFromProfile(rp, model))
                                    .setClassification(rp.isFC()
                            ? com.ontomind.oxirs.grpc.RuleClassification.FC
                            : com.ontomind.oxirs.grpc.RuleClassification.BC)
                                    .build());
                        }
                    }
                }

                if (!bcRules.isEmpty()) {
                    BcQueryExecutor bcExecutor = new BcQueryExecutor(oxirsClient, bcTimeoutMs, bcMaxDepth);
                    bcResults = bcExecutor.execute(intercepted.getBcPatterns(), model, bcRules);
                    // Provenance hook ⑧: BC proof trace → 提取命中规则名并持久化，供后续结果跟踪参考
                    if (!bcExecutor.getLastProofTrace().isEmpty()) {
                        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                        for (String step : bcExecutor.getLastProofTrace()) {
                            String name = extractRuleNameFromProofTrace(step);
                            if (!name.isBlank()) seen.add(name);
                        }
                        matchedRules.addAll(seen);
                        log.info("[Prov] BC rule hits for {}: {}", ontologyId, matchedRules);
                        if (provenanceService != null) {
                            provenanceService.recordBcRuleHits(tenantId, ontologyId, matchedRules);
                        }
                    }
                }
            }
        }

        // 合并结果
        if (bcResults.isEmpty()) {
            tdb2Result.setMatchedRules(matchedRules);
            return tdb2Result;
        }
        SparqlQueryResult merged = mergeResults(tdb2Result, bcResults);
        merged.setMatchedRules(matchedRules);
        return merged;
    }

    private SparqlQueryResult mergeResults(SparqlQueryResult tdb2Result,
                                            List<Map<String, String>> bcResults) {
        if (!tdb2Result.isSuccess() && bcResults.isEmpty()) {
            return tdb2Result;
        }

        List<Map<String, String>> merged = new ArrayList<>(tdb2Result.getResults());
        // 简单去重合并
        for (Map<String, String> bcRow : bcResults) {
            if (!merged.contains(bcRow)) {
                merged.add(bcRow);
            }
        }

        return SparqlQueryResult.builder()
                .success(true)
                .variables(tdb2Result.getVariables())
                .results(merged)
                .resultCount(merged.size())
                .build();
    }

    /** 从 BC 证明轨迹字符串中防御式提取规则名（格式未知：取首个分隔符之前的 token，并去掉 rule:/Rule: 前缀）。 */
    private String extractRuleNameFromProofTrace(String step) {
        if (step == null || step.isBlank()) return "";
        String s = step.trim();
        int idx = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == ' ' || c == ':' || c == '(' || c == '-' || c == '>' || c == '=') { idx = i; break; }
        }
        String name = s.substring(0, idx);
        int colon = name.indexOf(':');
        if (colon >= 0) name = name.substring(colon + 1);
        return name.trim();
    }

    /** Dry-run：只跑选中规则（不写 TDB2、不清 head、不写 provenance），返回 命中/新推导/已存在 计数。 */
    public Map<String, Object> dryRunSwrlRules(String tenantId, String ontologyId, java.util.List<String> ruleIds) {
        java.util.Map<String, String> idToLabel = new java.util.LinkedHashMap<>();
        for (String id : ruleIds) idToLabel.put(id, null);
        return dryRunSwrlRules(tenantId, ontologyId, idToLabel, null);
    }

    /** 同上，附带 logSink 回传 dry-run 过程日志（供前端分段展示）。ruleIdToLabel = ruleId → 规则名（rdfs:label 回退匹配用）。 */
    public Map<String, Object> dryRunSwrlRules(String tenantId, String ontologyId,
                                               java.util.Map<String, String> ruleIdToLabel,
                                               BiConsumer<String, String> logSink) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("matched", 0);
        result.put("derived", 0);
        result.put("alreadyKnown", 0);
        if (logSink != null) logSink.accept("info", "[SWRL] 开始 dry-run（只读试算），读取实例图...");
        try {
            Model base = null;
            java.util.Set<String> matchingUris = new java.util.LinkedHashSet<>();
            // swrl:Imp URI → 规则显示名（与 ruleResults 循环 key 口径一致），供 Jena 兜底路径逐规则归因
            java.util.Map<String, String> uriToDisplay = new java.util.HashMap<>();
            Map<String, Rule> ruleByUri = new java.util.LinkedHashMap<>();
            java.util.List<Rule> selected = new java.util.ArrayList<>();
            java.util.List<String> zeroTripleObjProps = new java.util.ArrayList<>();
            java.util.List<String> zeroTriplePropClasses = new java.util.ArrayList<>();
            java.util.List<Map<String, Object>> ruleDebug = new java.util.ArrayList<>();

            // TDB2 索引直查 + 只构建规则相关裁剪模型，不再把整张命名图复制进内存（大库规则测试防 OOM）
            Dataset ds = tenantManager.getDataset(tenantId);
            ds.begin(ReadWrite.READ);
            try {
                Model tdb2Model = ds.getNamedModel(ontologyId);
                if (tdb2Model.isEmpty()) {
                    if (logSink != null) logSink.accept("warn", "[SWRL] 实例图为空，dry-run 无数据可算");
                    return result;
                }
                if (logSink != null) logSink.accept("info", "[SWRL] 实例图读取（TDB2 索引直查，不整图复制）...");

                // 解析 ruleId（BusinessRule.id）→ swrl:Imp URI：优先 ruleId 注解精确匹配，
                // 旧图/无注解时回退 rdfs:label 规则名匹配（与 replaceSwrlRulesInGraph 合入口径一致）
                Property ruleIdProp = ResourceFactory.createProperty(SWRL_RULE_ID_PROP);
                Property rdfsLabel = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#label");
                java.util.Set<String> idSet = ruleIdToLabel.keySet();
                java.util.Set<String> labelSet = ruleIdToLabel.values().stream()
                        .filter(l -> l != null && !l.isBlank()).collect(Collectors.toSet());
                ResIterator rit = tdb2Model.listSubjectsWithProperty(RDF.type, tdb2Model.getResource(SWRL_NS + "Imp"));
                while (rit.hasNext()) {
                    Resource imp = rit.nextResource();
                    if (imp.getURI() == null) continue;
                    Statement idStmt = imp.getProperty(ruleIdProp);
                    Statement labelStmt = imp.getProperty(rdfsLabel);
                    String idVal = idStmt != null ? literalString(idStmt.getObject()) : null;
                    String labelVal = labelStmt != null ? literalString(labelStmt.getObject()) : null;
                    boolean matched = (idVal != null && idSet.contains(idVal))
                            || (labelVal != null && labelSet.contains(labelVal));
                    if (matched) {
                        matchingUris.add(imp.getURI());
                        // 显示名须与下方 ruleResults 循环的 key 完全一致：ruleId 注解命中 → DB 规则名(空则回退 ruleId)；
                        // label 命中 → label；避免 TTL 与 DB 名漂移导致逐规则计数对不上
                        String disp;
                        if (idVal != null && !idVal.isBlank() && ruleIdToLabel.containsKey(idVal)) {
                            String dbName = ruleIdToLabel.get(idVal);
                            disp = (dbName != null && !dbName.isBlank()) ? dbName : idVal;
                        } else {
                            disp = (labelVal != null && !labelVal.isBlank()) ? labelVal
                                    : (idVal != null && !idVal.isBlank()) ? idVal
                                    : getLocalName(imp.getURI());
                        }
                        uriToDisplay.put(imp.getURI(), disp);
                    }
                }
                rit.close();

                ruleByUri = convertSwrlToJenaRules(tdb2Model);
                selected = matchingUris.stream()
                        .map(ruleByUri::get)
                        .filter(java.util.Objects::nonNull)
                        .collect(Collectors.toList());
                if (selected.isEmpty()) {
                    if (logSink != null) logSink.accept("warn", "[SWRL] 未匹配到选中规则（ruleId 注解与 rdfs:label 均无对应）");
                    return result;
                }
                if (logSink != null) logSink.accept("info", "[SWRL] 解析到 " + selected.size() + " 条选中规则");

                // ★ 实例化预检：统计选中规则 body 对象属性在实例图里的三元组数，0 条的在诊断里点名
                //   （如 topologyRelatesToUser/recordsUser 声明了但实例化时没建出来 → 规则 body 合取必 0 命中）
                zeroTripleObjProps = detectZeroTripleObjProps(tdb2Model, selected, logSink);
                zeroTriplePropClasses = detectZeroTriplePropsPerClass(tdb2Model, selected, logSink);

                // ★ 单步调试：逐规则拆 body 原子，统计每个原子在实例图的匹配数（0 = 该原子是 0 命中断点）
                for (String uri : matchingUris) {
                    Rule r = ruleByUri.get(uri);
                    if (r == null) continue;
                    String disp = uriToDisplay.getOrDefault(uri, getLocalName(uri));
                    java.util.Map<String, Object> rd = new java.util.LinkedHashMap<>();
                    rd.put("ruleName", disp);
                    rd.put("steps", debugRuleBody(tdb2Model, r));
                    ruleDebug.add(rd);
                }

                // ★ 只捞相关实例：构建裁剪模型（schema/规则子图 + 目标类实例及其出边 BFS 邻居）
                //   兜底：转换失败被 ruleByUri 丢弃的选中规则，其 body 类 + body 对象属性也要保留（否则裁剪掉 0 命中）
                java.util.Set<String> extraBodyClasses = new java.util.LinkedHashSet<>();
                java.util.Set<String> extraBodyProps = new java.util.LinkedHashSet<>();
                for (String uri : matchingUris) {
                    if (ruleByUri.containsKey(uri)) continue;
                    extractBodyAtomsFromSwrl(uri, tdb2Model, extraBodyClasses, extraBodyProps,
                            new java.util.LinkedHashSet<>(), null);
                }
                base = buildReducedRuleModelFromTdb2(tdb2Model, selected, extraBodyClasses, extraBodyProps);
                if (logSink != null) logSink.accept("info",
                        "[SWRL] 已裁剪实例图（TDB2 直取）：" + base.size() + " 条三元组，只保留规则相关类实例及其出边");
            } finally {
                ds.end();
            }
            // ★ 结构化诊断：把预检结果（对象属性断链/属性类漂移/类无实例）回传给前端规则测试弹窗
            result.put("diagnostics", buildDiagnostics(zeroTripleObjProps, zeroTriplePropClasses));
            result.put("ruleDebug", ruleDebug);

            // head 属性 + head 属性→规则显示名（first-wins，供 Jena 兜底路径逐规则归因命中/推导）
            java.util.Set<String> headProps = new java.util.LinkedHashSet<>();
            java.util.Map<String, String> headPropToRule = new java.util.LinkedHashMap<>();
            for (String uri : matchingUris) {
                Rule r = ruleByUri.get(uri);
                if (r == null) continue;
                String disp = uriToDisplay.getOrDefault(uri, getLocalName(uri));
                for (String hp : extractPropertyRefs(r, true)) {
                    headProps.add(hp);
                    headPropToRule.putIfAbsent(hp, disp);
                }
            }

            // 分类 + 过滤选中规则的 RuleProfile（供 OxiRS gRPC 转换；Jena 兜底路径用不到）
            SwrlRuleClassifier.ClassificationResult classification = swrlClassifier.classify(base);
            java.util.List<RuleProfile> fcProfiles = classification.getFcRules().stream()
                    .filter(p -> matchingUris.contains(p.getRuleId()))
                    .collect(Collectors.toList());

            int matched = 0, derived = 0;
            java.util.List<Map<String, String>> matchedSubjects = new java.util.ArrayList<>();
            java.util.List<Map<String, String>> inferredTriples = new java.util.ArrayList<>();
            // 逐规则命中计数（规则名 → [derived, alreadyKnown]），供前端顶部展示每条规则成功/失败
            java.util.Map<String, long[]> perRuleCounts = new java.util.HashMap<>();
            // dry-run 逐规则候选推断模型：与正式物化同口径，最终与过滤/去重/规范化后的结果求交再计数
            java.util.Map<String, Model> dryPerRuleModels = new java.util.LinkedHashMap<>();
            java.util.Set<String> dryHitRuleNames = new java.util.LinkedHashSet<>();

            boolean oxirsDone = false;
            if (oxirsClient != null && oxirsClient.isEnabled() && !fcProfiles.isEmpty()) {
                try {
                    if (logSink != null) logSink.accept("info", "[SWRL] 单遍 OxiRS 推理（命中判定，含 already_known 计数）...");
                    java.util.List<com.ontomind.oxirs.grpc.Rule> fcGrpcRules = grpcRulesForOxiRS(fcProfiles, base);
                    java.util.List<com.ontomind.oxirs.grpc.Triple> baseGrpcTriples = IncrementalUpdateService.convertToGrpcTriples(base);
                    int swrlMaxIter = resolveSwrlMaxIterations(fcProfiles);
                    // ★ body 对象属性（连通分量分块：把自连接/跨类 join 的相关主体收进同一批，避免拆散漏推）。
                    //   大库 dry-run 的 base 可能数百 MB，单发超 OxiRS frame 被拒，须切批逐发。
                    java.util.Set<String> knownObjProps = getKnownObjectProperties(base);
                    java.util.Set<String> bodyObjProps = new java.util.LinkedHashSet<>();
                    for (RuleProfile p : fcProfiles) {
                        Rule r = ruleByUri.get(p.getRuleId());
                        if (r == null) continue;
                        for (String prop : extractPropertyRefs(r, false)) {
                            if (isObjectProperty(prop, base, knownObjProps)) bodyObjProps.add(prop);
                        }
                    }
                    bodyObjProps = expandRulePropsWithTbox(bodyObjProps, base);
                    // 跨主体数据属性 join 规格：dry-run 与正式物化同口径（含规则类约束），避免被拆批 0 命中。
                    DataJoinSpec joinSpec = expandDataJoinSpec(
                            extractDataJoinSpec(selected, base, knownObjProps), base);
                    DatePartitionPolicy dryDatePolicy = buildDatePartitionPolicy(fcProfiles, ruleByUri, base);
                    java.util.List<java.util.Set<String>> batchAggSkips = new java.util.ArrayList<>();
                    java.util.List<java.util.List<com.ontomind.oxirs.grpc.Triple>> batches = buildSubjectBatches(
                            baseGrpcTriples, bodyObjProps, joinSpec, logSink, dryDatePolicy, batchAggSkips);

                    // 逐批推理，累积推断三元组 / 逐规则命中 / 聚合部分结果
                    Model inferredModel = ModelFactory.createDefaultModel();
                    java.util.List<com.ontomind.oxirs.grpc.RuleInferredTriples> cumPerRule = new java.util.ArrayList<>();
                    java.util.List<com.ontomind.oxirs.grpc.RuleAggregate> cumAggregates = new java.util.ArrayList<>();
                    boolean allBatchesOk = true;
                    String failReason = null;
                    // dry-run 同样要能区分「0 命中」与「max_bindings 守卫跳过」。
                    java.util.Set<String> drySkippedRuleIds = new java.util.LinkedHashSet<>();
                    long dryEffectiveMaxBindings = -1L;
                    for (int bi = 0; bi < batches.size(); bi++) {
                        com.ontomind.oxirs.grpc.ForwardChainResponse resp = oxirsClient.forwardChain(
                                batches.get(bi), fcGrpcRules, swrlMaxIter, false, resolveOxirsMaxBindingsPerRule(), resolveFcForwardChainDeadlineSec());
                        logOxiRsPartialIfAny(resp, fcProfiles, logSink);
                        if (resp.getEffectiveMaxBindingsPerRule() > 0) {
                            dryEffectiveMaxBindings = resp.getEffectiveMaxBindingsPerRule();
                        }
                        if (resp.getSkippedMaxBindingsRuleIdsCount() > 0) {
                            drySkippedRuleIds.addAll(resp.getSkippedMaxBindingsRuleIdsList());
                        }
                        if (!resp.getSuccess()) {
                            allBatchesOk = false;
                            failReason = resp.getErrorMessage();
                            break;
                        }
                        inferredModel.add(IncrementalUpdateService.convertFromGrpcTriples(resp.getInferredTriplesList(), resolveAppendBeijingOffset()));
                        cumPerRule.addAll(resp.getPerRuleInferredList());
                        collectOxiRsHitRuleNames(resp, dryHitRuleNames);
                        for (com.ontomind.oxirs.grpc.RuleInferredTriples pit : resp.getPerRuleInferredList()) {
                            if (pit.getInferredTriplesCount() == 0) continue;
                            String pname = uriToDisplay.getOrDefault(pit.getRuleId(),
                                    (pit.getRuleName() != null && !pit.getRuleName().isBlank())
                                            ? pit.getRuleName() : pit.getRuleId());
                            Model pm = IncrementalUpdateService.convertFromGrpcTriples(
                                    pit.getInferredTriplesList(), resolveAppendBeijingOffset());
                            if (!pm.isEmpty()) {
                                dryPerRuleModels.computeIfAbsent(pname, k -> ModelFactory.createDefaultModel()).add(pm);
                            }
                        }
                        addAggregates(resp, cumAggregates,
                                bi < batchAggSkips.size() ? batchAggSkips.get(bi) : null);
                    }
                    if (!drySkippedRuleIds.isEmpty()) {
                        long limit = dryEffectiveMaxBindings > 0
                                ? dryEffectiveMaxBindings : resolveOxirsMaxBindingsPerRule();
                        java.util.List<String> skippedNames = new java.util.ArrayList<>();
                        for (String ruleId : drySkippedRuleIds) {
                            skippedNames.add(uriToDisplay.getOrDefault(ruleId, getLocalName(ruleId)));
                        }
                        result.put("maxBindingsSkippedRules", skippedNames);
                        String msg = "[SWRL] dry-run: " + skippedNames.size()
                                + " 条规则因单规则中间绑定数超过 max_bindings=" + String.format("%,d", limit)
                                + " 被守卫整条跳过（未求值，不是 0 命中）：" + String.join("、", skippedNames);
                        log.warn("[Jena-SWRL] {}", msg);
                        if (logSink != null) logSink.accept("warn", msg);
                    }
                    if (allBatchesOk) {
                        // 与正式物化同口径：过滤非法推断 → 自连接 SPARQL 兜底 → 去重/规范化。
                        java.util.Set<String> knownDataProps = getKnownDatatypeProperties(base);
                        filterInvalidInferredTriples(inferredModel, base, knownObjProps, knownDataProps);
                        Model drySj = evaluateSelfJoinRules(selected, fcProfiles, base, knownObjProps, knownDataProps,
                                dryPerRuleModels, dryHitRuleNames, uriToDisplay);
                        if (!drySj.isEmpty()) {
                            base.add(drySj);
                            inferredModel.add(drySj);
                        }
                        dedupInferredStatements(inferredModel, base, headProps, buildRuleOrderMap(selected), knownObjProps);
                        normalizeNumericPrecision(inferredModel);
                        // 逐规则 derived 与最终推导集求交（去重/过滤后），避免跨批重复与幽灵推断虚高
                        for (java.util.Map.Entry<String, Model> pe : dryPerRuleModels.entrySet()) {
                            Model rm = pe.getValue();
                            if (rm == null || rm.isEmpty()) continue;
                            normalizeNumericPrecision(rm);
                            java.util.List<Statement> dropped = new java.util.ArrayList<>();
                            StmtIterator rit2 = rm.listStatements();
                            try {
                                while (rit2.hasNext()) {
                                    Statement st = rit2.nextStatement();
                                    if (!inferredModel.contains(st)) dropped.add(st);
                                }
                            } finally {
                                rit2.close();
                            }
                            if (!dropped.isEmpty()) rm.remove(dropped);
                            if (!rm.isEmpty()) {
                                perRuleCounts.computeIfAbsent(pe.getKey(), k -> new long[]{0, 0})[0] = rm.size();
                            }
                        }
                        // 新推导（head 属性）→ derived + inferredTriples + matchedSubjects（仅新推导实例）
                        for (String headPropUri : headProps) {
                            Property headProp = ResourceFactory.createProperty(headPropUri);
                            StmtIterator it = inferredModel.listStatements(null, headProp, (RDFNode) null);
                            while (it.hasNext()) {
                                Statement st = it.next();
                                derived++;
                                String s = st.getSubject().getURI() != null ? st.getSubject().getURI() : st.getSubject().toString();
                                Map<String, String> row = new java.util.LinkedHashMap<>();
                                row.put("subject", s);
                                row.put("subjectName", resourceDisplayName(st.getSubject(), base));
                                row.put("predicate", st.getPredicate().getURI());
                                row.put("object", st.getObject().toString());
                                inferredTriples.add(row);
                                boolean exists = matchedSubjects.stream().anyMatch(m -> s.equals(m.get("uri")));
                                if (!exists) {
                                    Map<String, String> m = new java.util.LinkedHashMap<>();
                                    m.put("uri", s);
                                    m.put("name", resourceDisplayName(st.getSubject(), base));
                                    matchedSubjects.add(m);
                                }
                            }
                            it.close();
                        }
                        // 已存在（命中但结论已存在）→ already_known_count 累加 + already_known_triples 补齐 matchedSubjects
                        long alreadyKnownCount = 0;
                        for (com.ontomind.oxirs.grpc.RuleInferredTriples pit : cumPerRule) {
                            alreadyKnownCount += pit.getAlreadyKnownCount();
                            // 用 ruleId 注解反查 DB 规则名（uriToDisplay 已按 ruleId 注解精确匹配），
                            // 规避 TTL rdfs:label 与 BusinessRule.name 漂移导致逐规则计数错配
                            String pname = uriToDisplay.getOrDefault(pit.getRuleId(),
                                    (pit.getRuleName() != null && !pit.getRuleName().isBlank())
                                            ? pit.getRuleName() : pit.getRuleId());
                            // 逐规则 derived 已按最终推断集对齐，这里只累加已存在命中数
                            long[] prev = perRuleCounts.computeIfAbsent(pname, k -> new long[]{0, 0});
                            prev[1] += pit.getAlreadyKnownCount();
                            for (com.ontomind.oxirs.grpc.Triple t : pit.getAlreadyKnownTriplesList()) {
                                String s = t.getSubject();
                                boolean exists = matchedSubjects.stream().anyMatch(m -> s.equals(m.get("uri")));
                                if (!exists) {
                                    Map<String, String> m = new java.util.LinkedHashMap<>();
                                    m.put("uri", s);
                                    m.put("name", resourceDisplayName(ResourceFactory.createResource(s), base));
                                    matchedSubjects.add(m);
                                }
                            }
                        }
                        // 聚合规则：合并跨批 partials（count/sum/avg/mean/min/max），计入 derived/inferredTriples + 逐规则命中。
                        if (!cumAggregates.isEmpty()) {
                            java.util.List<com.ontomind.oxirs.grpc.Triple> aggTriples = combineAggregates(cumAggregates);
                            if (!aggTriples.isEmpty()) {
                                java.util.Map<String, String> headToRule = new java.util.LinkedHashMap<>();
                                for (RuleProfile p : fcProfiles) {
                                    String rn = uriToDisplay.getOrDefault(p.getRuleId(), ruleDisplayName(p));
                                    for (String headPred : p.getHeadPredicates()) {
                                        if (headPred != null && !headPred.isBlank()) headToRule.putIfAbsent(headPred, rn);
                                    }
                                }
                                for (com.ontomind.oxirs.grpc.Triple t : aggTriples) {
                                    String pred = t.getPredicate();
                                    derived++;
                                    String s = t.getSubject();
                                    Map<String, String> row = new java.util.LinkedHashMap<>();
                                    row.put("subject", s);
                                    row.put("subjectName", resourceDisplayName(ResourceFactory.createResource(s), base));
                                    row.put("predicate", pred);
                                    row.put("object", t.getObject());
                                    inferredTriples.add(row);
                                    boolean exists = matchedSubjects.stream().anyMatch(m -> s.equals(m.get("uri")));
                                    if (!exists) {
                                        Map<String, String> m = new java.util.LinkedHashMap<>();
                                        m.put("uri", s);
                                        m.put("name", resourceDisplayName(ResourceFactory.createResource(s), base));
                                        matchedSubjects.add(m);
                                    }
                                    String ruleName = headToRule.get(pred);
                                    if (ruleName != null) {
                                        long[] v = perRuleCounts.computeIfAbsent(ruleName, k -> new long[]{0, 0});
                                        v[0]++;
                                    }
                                }
                                if (logSink != null) logSink.accept("success", "[SWRL] 聚合规则合并 " + aggTriples.size() + " 条（计入新推导）");
                            }
                        }
                        matched = derived + (int) alreadyKnownCount;
                        if (logSink != null) logSink.accept("info", "[SWRL] OxiRS 单遍推理完成：新推导 " + derived
                                + " 条，已存在 " + alreadyKnownCount + " 条");
                        oxirsDone = true;
                    } else {
                        if (logSink != null) logSink.accept("warn", "[SWRL] OxiRS dry-run 失败，兜底 Jena: " + failReason);
                    }
                } catch (Exception e) {
                    log.warn("[Jena-SWRL] OxiRS dry-run 异常，兜底 Jena: {}", e.getMessage());
                }
            }
            if (!oxirsDone) {
                // Jena 兜底（OxiRS 不可用/失败）：两遍 GenericRuleReasoner 求 matched + derived
                for (String headPropUri : headProps) {
                    Property headProp = ResourceFactory.createProperty(headPropUri);
                    String ruleName = headPropToRule.get(headPropUri);
                    String headShort = headPropUri.contains("#")
                            ? headPropUri.substring(headPropUri.lastIndexOf('#') + 1)
                            : headPropUri.substring(headPropUri.lastIndexOf('/') + 1);
                    if (logSink != null) logSink.accept("info", "[SWRL] 推理 head 属性 " + headShort + "（命中判定）...");
                    // 命中数：副本去 head 后跑规则，推导出的 head 三元组数 = 规则会命中的条数
                    Model probe = ModelFactory.createDefaultModel().add(base);
                    probe.removeAll(null, headProp, null);
                    GenericRuleReasoner reasoner = new GenericRuleReasoner(selected);
                    reasoner.setMode(GenericRuleReasoner.FORWARD);
                    InfModel inf = ModelFactory.createInfModel(reasoner, probe);
                    java.util.List<Statement> matchedStmts = inf.listStatements(null, headProp, (RDFNode) null).toList();
                    int matchedForProp = matchedStmts.size();
                    matched += matchedForProp;
                    if (logSink != null) logSink.accept("info", "[SWRL] " + headShort + " 命中 " + matchedStmts.size() + " 条，继续计算新推导...");
                    for (Statement st : matchedStmts) {
                        String s = st.getSubject().getURI() != null ? st.getSubject().getURI() : st.getSubject().toString();
                        boolean exists = matchedSubjects.stream().anyMatch(m -> s.equals(m.get("uri")));
                        if (!exists) {
                            Map<String, String> m = new java.util.LinkedHashMap<>();
                            m.put("uri", s);
                            m.put("name", resourceDisplayName(st.getSubject(), base));
                            matchedSubjects.add(m);
                        }
                    }
                    inf.close();
                    // 新推导数：base 不去 head，跑规则，统计 base 中没有的 head 三元组
                    GenericRuleReasoner reasoner2 = new GenericRuleReasoner(selected);
                    reasoner2.setMode(GenericRuleReasoner.FORWARD);
                    InfModel inf2 = ModelFactory.createInfModel(reasoner2, base);
                    int derivedForProp = 0;
                    StmtIterator it = inf2.listStatements(null, headProp, (RDFNode) null);
                    while (it.hasNext()) {
                        Statement st = it.next();
                        if (!base.contains(st)) {
                            derived++;
                            derivedForProp++;
                            Map<String, String> row = new java.util.LinkedHashMap<>();
                            row.put("subject", st.getSubject().getURI() != null ? st.getSubject().getURI() : st.getSubject().toString());
                            row.put("subjectName", resourceDisplayName(st.getSubject(), base));
                            row.put("predicate", st.getPredicate().getURI());
                            row.put("object", st.getObject().toString());
                            inferredTriples.add(row);
                        }
                    }
                    it.close();
                    inf2.close();
                    // 逐规则归因：head 属性 → 规则（first-wins），matched = derived + alreadyKnown
                    if (ruleName != null) {
                        long[] v = perRuleCounts.computeIfAbsent(ruleName, k -> new long[]{0, 0});
                        v[0] += derivedForProp;
                        v[1] += Math.max(0, matchedForProp - derivedForProp);
                    }
                }
            }
            // 逐规则结果：规则名 → 命中/新推导（未命中=0），供前端顶部展示每条规则成功/失败
            java.util.List<Map<String, Object>> ruleResults = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, String> e : ruleIdToLabel.entrySet()) {
                String label = e.getValue();
                String name = (label != null && !label.isBlank()) ? label : e.getKey();
                long[] v = perRuleCounts.get(name);
                int m = (v == null) ? 0 : (int) (v[0] + v[1]);
                int d = (v == null) ? 0 : (int) v[0];
                Map<String, Object> r = new java.util.LinkedHashMap<>();
                r.put("ruleName", name);
                r.put("matched", m);
                r.put("derived", d);
                ruleResults.add(r);
            }
            result.put("ruleResults", ruleResults);

            result.put("matched", matched);
            result.put("derived", derived);
            result.put("alreadyKnown", Math.max(0, matched - derived));
            result.put("matchedSubjects", matchedSubjects);
            result.put("inferredTriples", inferredTriples);
            if (logSink != null) logSink.accept("success", "[SWRL] dry-run 结果：命中 " + matched
                    + " 条，新推导 " + derived + " 条，已存在 " + Math.max(0, matched - derived) + " 条");
            // 0 命中诊断
            String diagnosis;
            if (matched == 0) {
                if (!zeroTripleObjProps.isEmpty()) {
                    diagnosis = "规则引用了未实例化的对象属性 "
                            + zeroTripleObjProps.stream().map(this::getLocalName).collect(Collectors.joining("、"))
                            + "（实例图中 0 三元组），body 合取必然 0 命中。建议改用数据属性 join 关联类，或回「实例化流水线 Step2」对象属性映射检查该属性的 join 键（源表外键/目标表主键），或先补齐这些对象属性的实例化。";
                } else {
                    diagnosis = "规则未命中任何实例：请检查规则 body 的条件（类/属性/阈值）是否与实例数据匹配，或数据里根本没有满足条件的实例。";
                }
            } else if (derived == 0) {
                diagnosis = "规则命中了 " + matched + " 个实例，但结论值已存在于数据中（不重复推导）。若要重新推导，请用「测试规则并结果写入TDB2」正式写入。";
            } else {
                diagnosis = "规则正常推导了 " + derived + " 条新结论。";
            }
            result.put("diagnosis", diagnosis);
            if (logSink != null) logSink.accept(matched == 0 ? "warn" : "success", "[SWRL] " + diagnosis);
        } catch (Exception e) {
            log.warn("[Jena-SWRL] dry-run 失败: {}", e.getMessage());
            if (logSink != null) logSink.accept("error", "[SWRL] dry-run 异常: " + e.getMessage());
            // 真正执行异常须上抛，让 controller 把任务标为 failed，避免被误显示成「成功 · 0 条」
            throw new RuntimeException(e.getMessage() != null ? e.getMessage() : "未知错误", e);
        }
        return result;
    }

    /** 资源可读名：rdfs:label → 本体 name 属性 → 短 IRI（dry-run 展示用）。 */
    private String resourceDisplayName(Resource r, Model base) {
        String iri = r.getURI() != null ? r.getURI() : r.toString();
        // 1) rdfs:label
        Statement labelStmt = r.getProperty(base.getProperty("http://www.w3.org/2000/01/rdf-schema#label"));
        if (labelStmt != null && labelStmt.getObject().isLiteral()) {
            String v = labelStmt.getObject().asLiteral().getLexicalForm();
            if (v != null && !v.isBlank()) return v;
        }
        // 2) 本体 name 属性（predicate 以 #name 或 /name 结尾）
        StmtIterator it = base.listStatements(r, null, (RDFNode) null);
        while (it.hasNext()) {
            Statement st = it.next();
            String p = st.getPredicate().getURI();
            if (p != null && (p.endsWith("#name") || p.endsWith("/name")) && st.getObject().isLiteral()) {
                String v = st.getObject().asLiteral().getLexicalForm();
                it.close();
                if (v != null && !v.isBlank()) return v;
            }
        }
        it.close();
        // 3) 短 IRI
        int idx = Math.max(iri.lastIndexOf('/'), iri.lastIndexOf('#'));
        return idx >= 0 ? iri.substring(idx + 1) : iri;
    }

    /**
     * 从 Jena 规则体提取「对象属性 → 宾语变量声明类」映射，供 BFS 做类型约束：
     * body 里 (?x <objProp> ?y) 且 (?y rdf:type <C>) 时，沿 objProp 只收类型 C 的宾语。
     * 用于避免沿 topologyRelatesToUser / hasUserDailyFreezeReading 这类边，把数据里实际指向
     * 15 分钟大类（13.9 万实例）的宾语全收进投影/裁剪（规则用 User(?y) 才把它筛成 722 个）。
     */
    private java.util.Map<String, java.util.Set<String>> extractBodyObjectPropTargetClasses(Rule rule) {
        java.util.Map<String, java.util.Set<String>> propTargets = new java.util.LinkedHashMap<>();
        if (rule == null) return propTargets;
        String ruleStr = rule.toString();
        int arrowIdx = ruleStr.indexOf(" -> ");
        String body = arrowIdx > 0 ? ruleStr.substring(0, arrowIdx) : ruleStr;
        // 1) 变量 → 声明类
        java.util.Map<String, String> varClass = new java.util.HashMap<>();
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+(?:rdf:type|<http://www.w3.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)").matcher(body);
        while (cm.find()) varClass.put(cm.group(1), cm.group(2));
        // 2) 对象属性原子 (?s <prop> ?o)，且 ?o 有声明类 → prop 只收该类宾语
        java.util.regex.Matcher pm = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+<([^>]+)>\\s+\\?(\\w+)\\)").matcher(body);
        while (pm.find()) {
            String prop = pm.group(2);
            String objVar = pm.group(3);
            String cls = varClass.get(objVar);
            if (cls != null) {
                propTargets.computeIfAbsent(prop, k -> new java.util.LinkedHashSet<>()).add(cls);
            }
        }
        return propTargets;
    }

    /**
     * 检查选中规则 body 引用的对象属性在实例图里是否已实例化，0 三元组即「断链」，打 warn 日志并返回名单。
     * dry-run 与「测试规则并写入 TDB2」两处共用，统一暴露「声明了但实例化没建出来」的对象属性（必 0 命中）。
     *
     * @param fullModel     实例图（含 schema 声明 + ABox 实例）
     * @param selectedRules 选中的 Jena 规则
     * @param logSink       可选日志回传
     * @return 0 三元组的对象属性 URI 名单
     */
    private java.util.List<String> detectZeroTripleObjProps(Model fullModel, java.util.List<Rule> selectedRules,
                                                            BiConsumer<String, String> logSink) {
        java.util.List<String> zero = new java.util.ArrayList<>();
        if (selectedRules == null || selectedRules.isEmpty()) return zero;
        java.util.Set<String> knownObjProps = getKnownObjectProperties(fullModel);
        java.util.Set<String> objProps = new java.util.LinkedHashSet<>();
        for (Rule rule : selectedRules) {
            for (String prop : extractPropertyRefs(rule, false)) {
                if (isObjectProperty(prop, fullModel, knownObjProps)) objProps.add(prop);
            }
        }
        for (String prop : objProps) {
            if (!fullModel.contains(null, ResourceFactory.createProperty(prop), (RDFNode) null)) {
                zero.add(prop);
                log.warn("[Jena-SWRL] 对象属性未实例化（0 三元组），规则会 0 命中: {}", prop);
                if (logSink != null) logSink.accept("warn", "[对象属性断链] " + getLocalName(prop) + " 未实例化（0 三元组），规则会 0 命中");
            }
        }
        return zero;
    }

    /**
     * 类粒度实例化预检：检查选中规则 body 里每个属性原子（对象属性 + 数据属性）的主语类上，
     * 该属性是否至少有一条实例三元组。
     *
     * <p>与 {@link #detectZeroTripleObjProps}（只查对象属性全局 0 三元组）互补：它下沉到
     * 「属性 × 主语类」粒度，能抓住「属性实际挂在 A 类、规则却从 B 类读取」的漂移——
     * 例如 areaName 只实例化在台区(TransformerArea) 3 个实例上，规则却写成从台区15分钟表码
     * (TransformerArea15MinMeterReading) 读，全局 areaName>0 不报，但该类上 areaName=0 必 0 命中。</p>
     *
     * <p>主语变量无 ClassAtom 声明、或属性不是本体已声明属性（对象/数据属性）时跳过。
     * 每个「属性@类」用一次 SPARQL ASK 走 TDB2 索引求交集，避免全量扫描属性主语。</p>
     *
     * @param fullModel     实例图（含 schema + ABox）
     * @param selectedRules 选中的 Jena 规则
     * @param logSink       可选日志回传
     * @return 0 三元组的「属性@类」名单
     */
    private java.util.List<String> detectZeroTriplePropsPerClass(Model fullModel, java.util.List<Rule> selectedRules,
                                                                  BiConsumer<String, String> logSink) {
        java.util.List<String> zero = new java.util.ArrayList<>();
        if (fullModel == null || selectedRules == null || selectedRules.isEmpty()) return zero;
        java.util.Set<String> knownObjProps = getKnownObjectProperties(fullModel);
        java.util.Set<String> knownDataProps = getKnownDatatypeProperties(fullModel);
        java.util.Map<String, java.util.Set<String>> subClassClosure = buildSubClassClosure(fullModel);
        // 推断结果属性（任一规则 head 的谓词）：预检在规则执行前跑，这类属性本来就 0，跳过避免误报。
        // 但「既是 head 又是 body」的属性不能跳过：它靠别的规则产出，产出规则自己又需要它，
        // 一旦 body 侧断链，整条链永久 0（典型：areaName 在生成规则里既读又写，
        // 映射只给了 TransformerArea 3 条，生成规则永远不触发，下游全部 0）。
        java.util.Set<String> headProps = new java.util.HashSet<>();
        java.util.Set<String> bodyProps = new java.util.HashSet<>();
        for (Rule r : selectedRules) {
            headProps.addAll(extractPropertyRefs(r, true));
            bodyProps.addAll(extractPropertyRefs(r, false));
        }
        headProps.removeAll(bodyProps);

        java.util.regex.Pattern classAtom = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+(?:rdf:type|<http://www\\.w3\\.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)");
        java.util.regex.Pattern propAtom = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+<([^>]+)>\\s+");

        // 类实例缓存 + 已告警「类无实例」集合：body 引用的类若 0 实例，其属性必然全 0，
        // 按「类无实例」告警一次（比喷 N 条「属性 0」更可读），属性级检查对这类跳过。
        java.util.Map<String, Boolean> classInstanceCache = new java.util.HashMap<>();
        java.util.Set<String> warnedUninstantiated = new java.util.LinkedHashSet<>();

        for (Rule rule : selectedRules) {
            String ruleStr = rule.toString();
            int arrow = ruleStr.indexOf(" -> ");
            String body = arrow > 0 ? ruleStr.substring(0, arrow) : ruleStr;

            // body 内 ClassAtom → 变量类型绑定
            java.util.Map<String, String> varToClass = new java.util.LinkedHashMap<>();
            java.util.regex.Matcher cm = classAtom.matcher(body);
            while (cm.find()) varToClass.put(cm.group(1), cm.group(2));

            for (String clsUri : new java.util.LinkedHashSet<>(varToClass.values())) {
                Boolean has = classInstanceCache.get(clsUri);
                if (has == null) {
                    has = classHasInstances(fullModel, clsUri);
                    classInstanceCache.put(clsUri, has);
                }
                if (!has && warnedUninstantiated.add(clsUri)) {
                    log.warn("[Jena-SWRL] 类 {} 无实例（引用它的规则 body 必 0 命中）", getLocalName(clsUri));
                    if (logSink != null) logSink.accept("warn", "[类无实例] " + getLocalName(clsUri) + " 无实例（规则会 0 命中）");
                    zero.add("CLASS@" + clsUri); // 与「prop@class」并列进返回，供前端结构化诊断
                }
            }

            java.util.regex.Matcher pm = propAtom.matcher(body);
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            while (pm.find()) {
                String prop = pm.group(2);
                String cls = varToClass.get(pm.group(1));
                if (cls == null) continue;
                if (!knownObjProps.contains(prop) && !knownDataProps.contains(prop)) continue;
                if (headProps.contains(prop)) continue; // 推断结果属性（规则 head），规则执行前 0 是预期非漂移
                if (warnedUninstantiated.contains(cls)) continue; // 类无实例，属性必然 0，已由类级告警覆盖
                String key = prop + "\u0000" + cls;
                if (!seen.add(key)) continue;

                // 子类闭包（含自身）：实例 rdf:type 是 cls 或其子类都算命中。
                // 用 ASK 走 TDB2 索引求「类型 × 属性」交集，O(min(类实例数, 属性主语数))，远快于全量扫属性主语。
                java.util.Set<String> closure = subClassClosure.get(cls);
                if (closure == null) closure = java.util.Collections.singleton(cls);
                if (!classHasProperty(fullModel, prop, closure)) {
                    zero.add(prop + "@" + cls);
                    log.warn("[Jena-SWRL] 属性 {} 在类 {} 上 0 三元组（规则从该类读该属性，将 0 命中；属性实际可能挂在别的类，请核对 domain）",
                            getLocalName(prop), getLocalName(cls));
                    if (logSink != null) logSink.accept("warn", "[属性断链] " + getLocalName(prop)
                            + " 未实例化于 " + getLocalName(cls) + "（规则会 0 命中）");
                }
            }
        }
        return zero;
    }

    /**
     * ASK 查询：类 clsUri 是否至少有一个实例（存在 rdf:type 该类的三元组）。
     * 失败时返回 true（视为有实例，跳过告警），避免误报。
     */
    private boolean classHasInstances(Model model, String clsUri) {
        try {
            String q = "ASK { ?s <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <" + clsUri + "> }";
            try (org.apache.jena.query.QueryExecution qe =
                         org.apache.jena.query.QueryExecutionFactory.create(q, model)) {
                return qe.execAsk();
            }
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * ASK 查询：是否存在实例 ?s，?s rdf:type ∈ classUris 且 ?s 具有 propUri。
     * 用 TDB2 索引求「类型 × 属性」交集，复杂度 O(min(类实例数, 属性主语数))，远快于全量扫描属性主语。
     * ASK 失败（模型不支持 SPARQL 等）时返回 true（视为存在，跳过告警），避免误报。
     */
    private boolean classHasProperty(Model model, String propUri, java.util.Set<String> classUris) {
        try {
            StringBuilder values = new StringBuilder();
            for (String c : classUris) values.append('<').append(c).append('>').append(' ');
            String q = "ASK { VALUES ?c { " + values + "} ?s <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> ?c . ?s <"
                    + propUri + "> ?o }";
            try (org.apache.jena.query.QueryExecution qe =
                         org.apache.jena.query.QueryExecutionFactory.create(q, model)) {
                return qe.execAsk();
            }
        } catch (Exception e) {
            log.warn("[Jena-SWRL] 类粒度属性预检 ASK 失败（视为存在）: prop={}, error={}", propUri, e.getMessage());
            return true;
        }
    }

    /**
     * 规则 body 单步调试：拆出每个 body 原子，统计其在实例图里的匹配数。
     * 匹配数为 0 的原子即规则 0 命中的断点；builtin 无法直接计数，标 -1。
     * 用 rule.toString() 字符串解析（与 detectZeroTriplePropsPerClass 同口径），
     * 避免 rule.getBody() 的 ClauseEntry 里 Jena 规则原子用 @简写 导致 isURI() 判断失败。
     */
    private java.util.List<Map<String, Object>> debugRuleBody(Model base, Rule rule) {
        java.util.List<Map<String, Object>> steps = new java.util.ArrayList<>();
        String ruleStr = rule.toString();
        int arrow = ruleStr.indexOf(" -> ");
        String body = arrow > 0 ? ruleStr.substring(0, arrow) : ruleStr;
        String rdfTypeUri = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

        // 按顺序匹配：类原子 (?x rdf:type <C>) / 属性原子 (?x <P> ...) / builtin swrlb:xx(...)
        java.util.regex.Pattern atomPattern = java.util.regex.Pattern.compile(
                "\\(\\?(\\w+)\\s+(rdf:type|<http://www\\.w3\\.org/1999/02/22-rdf-syntax-ns#type>)\\s+<([^>]+)>\\)"
                + "|\\(\\?(\\w+)\\s+<([^>]+)>\\s+([^)]*)\\)"
                + "|(swrlb:\\w+|swrlx:\\w+)\\s*\\([^)]*\\)");

        java.util.regex.Matcher m = atomPattern.matcher(body);
        while (m.find()) {
            java.util.Map<String, Object> step = new java.util.LinkedHashMap<>();
            step.put("atom", m.group(0));
            if (m.group(1) != null) {
                // 类原子
                String clsUri = m.group(3);
                step.put("type", "类原子");
                int cnt = 0;
                ResIterator it = base.listSubjectsWithProperty(
                        ResourceFactory.createProperty(rdfTypeUri), ResourceFactory.createResource(clsUri));
                while (it.hasNext()) { it.next(); cnt++; }
                it.close();
                step.put("matchCount", cnt);
                if (cnt == 0) step.put("suggestion", "该类无实例，建议回实例化流水线 Step2 检查类-表匹配（映射的表是否有数据）。");
            } else if (m.group(4) != null) {
                // 属性原子
                String propUri = m.group(5);
                step.put("type", "属性原子");
                int cnt = 0;
                StmtIterator it = base.listStatements(null, ResourceFactory.createProperty(propUri), (RDFNode) null);
                while (it.hasNext()) { it.next(); cnt++; }
                it.close();
                step.put("matchCount", cnt);
                if (cnt == 0) step.put("suggestion", "该属性在该类上 0 三元组，建议检查属性映射（Step2）或规则 body 从哪个类读该属性。");
            } else {
                // builtin
                step.put("type", "builtin");
                step.put("matchCount", -1);
            }
            steps.add(step);
        }
        return steps;
    }

    /** 从预检返回值构建结构化诊断列表（对象属性断链 / 属性类漂移 / 类无实例），供 dry-run 与「测试并写入」共用。 */
    private java.util.List<Map<String, String>> buildDiagnostics(java.util.List<String> zeroObjProps,
                                                                  java.util.List<String> zeroPropClasses) {
        java.util.List<Map<String, String>> diagnostics = new java.util.ArrayList<>();
        if (zeroObjProps != null) {
            for (String prop : zeroObjProps) {
                java.util.Map<String, String> d = new java.util.LinkedHashMap<>();
                d.put("type", "对象属性断链");
                d.put("message", "对象属性 " + getLocalName(prop) + " 未实例化（0 三元组），body 合取必 0 命中");
                d.put("suggestion", "回实例化流水线 Step2 检查该对象属性的 join 键（源表外键/目标表主键），或改用数据属性 join 关联类，或先补齐该对象属性的实例化。");
                diagnostics.add(d);
            }
        }
        if (zeroPropClasses != null) {
            for (String pc : zeroPropClasses) {
                java.util.Map<String, String> d = new java.util.LinkedHashMap<>();
                if (pc.startsWith("CLASS@")) {
                    d.put("type", "类无实例");
                    d.put("message", "类 " + getLocalName(pc.substring("CLASS@".length())) + " 无实例（引用它的规则 body 必 0 命中）");
                    d.put("suggestion", "回 Step2 检查该类的类-表匹配（映射的表是否有数据），或确认本体里该类的映射是否正确。");
                } else {
                    int at = pc.lastIndexOf('@');
                    String prop = at > 0 ? pc.substring(0, at) : pc;
                    String cls = at > 0 ? pc.substring(at + 1) : "";
                    d.put("type", "属性类漂移");
                    d.put("message", "属性 " + getLocalName(prop) + " 在类 " + getLocalName(cls) + " 上 0 三元组（规则从该类读该属性，属性可能挂在别的类）");
                    d.put("suggestion", "把规则 body 里从 " + getLocalName(cls) + " 读该属性的原子，改成从该属性真实 domain 的类读取；或回 Step2 给 " + getLocalName(cls) + " 也映射该属性。");
                }
                diagnostics.add(d);
            }
        }
        return diagnostics;
    }

    /**
     * 从实例图收集 rdfs:subClassOf 关系，返回「类 → 所有传递子类（含自身）」闭包。
     * 供 {@link #detectZeroTriplePropsPerClass} 做子类兼容：规则声明父类、实例却挂子类时不误报。
     * 仅对在 rdfs:subClassOf 里作为超类出现过的类建条目；叶子类（无子类）不在 map 中。
     */
    private java.util.Map<String, java.util.Set<String>> buildSubClassClosure(Model model) {
        java.util.Map<String, java.util.Set<String>> direct = new java.util.HashMap<>();
        if (model == null) return direct;
        Property subClassOf = ResourceFactory.createProperty("http://www.w3.org/2000/01/rdf-schema#subClassOf");
        StmtIterator it = model.listStatements(null, subClassOf, (RDFNode) null);
        try {
            while (it.hasNext()) {
                Statement st = it.next();
                if (st.getSubject().isURIResource() && st.getObject().isURIResource()) {
                    String sub = st.getSubject().getURI();
                    String sup = st.getObject().asResource().getURI();
                    direct.computeIfAbsent(sup, k -> new java.util.HashSet<>()).add(sub);
                }
            }
        } finally {
            it.close();
        }
        java.util.Map<String, java.util.Set<String>> closure = new java.util.HashMap<>();
        for (String root : direct.keySet()) {
            java.util.Set<String> subs = new java.util.HashSet<>();
            java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
            stack.push(root);
            while (!stack.isEmpty()) {
                String cur = stack.pop();
                if (!subs.add(cur)) continue;
                java.util.Set<String> children = direct.get(cur);
                if (children != null) for (String ch : children) stack.push(ch);
            }
            closure.put(root, subs);
        }
        return closure;
    }

    /** 单条规则执行：把 baseModel 裁剪到「schema + 选中规则目标类实例及其出边」，只捞相关实例，不整图拷贝。 */
    private void reduceBaseModelForSelectedRules(Model baseModel, List<Rule> selectedRules, java.util.Set<String> extraBodyClasses, java.util.Set<String> extraBodyProps) {
        java.util.Set<Resource> keepSubjects = collectRuleRelevantSubjects(baseModel, selectedRules, extraBodyClasses, extraBodyProps);
        // 删除非保留 subject 的「实例」三元组（schema 谓词 rdf:/rdfs:/owl:/swrl: 保留）。
        // ★ rdf: 必须保留：swrl:body/swrl:head/swrl:arguments 的 RDF 列表单元是空白节点
        //   （只有 rdf:first/rdf:rest，无 schema 类型，不在 keepSubjects）。若按实例三元组裁掉，
        //   traverseRdfList 读不到任何原子 → buildJenaRuleFromProfile 产出空 body/head →
        //   OxiRS rule_count=0、SWRL 推断恒为 0（单条规则「测试规则并结果写入TDB2」全走此裁剪路径）。
        java.util.List<Statement> toRemove = new java.util.ArrayList<>();
        StmtIterator it2 = baseModel.listStatements();
        while (it2.hasNext()) {
            Statement st = it2.next();
            if (keepSubjects.contains(st.getSubject())) continue;
            String p = st.getPredicate().getURI();
            if (p != null
                    && (p.startsWith(RDF_NS)
                        || p.startsWith(RDFS_NS)
                        || p.startsWith(OWL_NS)
                        || p.startsWith(SWRL_NS))) {
                continue; // schema / 规则列表骨架谓词保留
            }
            toRemove.add(st);
        }
        it2.close();
        baseModel.remove(toRemove);
        log.info("[Jena-SWRL] 单条执行裁剪 baseModel: 保留 {} 个主体，移除 {} 条非相关实例三元组",
                keepSubjects.size(), toRemove.size());
    }

    /**
     * 直接在 TDB2 模型上构建选中规则的裁剪模型（不先把整图复制进内存再删）：
     * schema/规则子图 + 规则相关主体（目标/body 类实例、BFS 邻居）的完整三元组。
     * 供「规则测试 dry-run」与「测试规则并结果写入TDB2」在中等/大实例库上避免整图 OOM。
     */
    private Model buildReducedRuleModelFromTdb2(Model source, List<Rule> selectedRules,
                                               java.util.Set<String> extraBodyClasses,
                                               java.util.Set<String> extraBodyProps) {
        Model reduced = extractSchemaAndRuleModel(source);
        long schemaTriples = reduced.size();
        java.util.Set<Resource> keepSubjects = collectRuleRelevantSubjects(
                source, selectedRules, extraBodyClasses, extraBodyProps);
        for (Resource subj : keepSubjects) {
            StmtIterator sit = source.listStatements(subj, null, (RDFNode) null);
            try {
                while (sit.hasNext()) reduced.add(sit.next());
            } finally {
                sit.close();
            }
        }
        log.info("[Jena-SWRL] 单条执行裁剪（TDB2 直取）: 保留 {} 个主体，schema {} 条 → 裁剪后 {} 条",
                keepSubjects.size(), schemaTriples, reduced.size());
        return reduced;
    }

    private java.util.Set<Resource> collectRuleRelevantSubjects(Model baseModel, List<Rule> selectedRules,
                                                                 java.util.Set<String> extraBodyClasses,
                                                                 java.util.Set<String> extraBodyProps) {
        java.util.Set<Resource> keepSubjects = new java.util.LinkedHashSet<>();
        // TBox 展开只需 schema 子图：source 可能是 TDB2 大图，expandViaTbox 会 listStatements() 全扫，
        // 不能直接传整图模型（必须先抽 schema 子图，走定向谓词查询）。
        Model schemaForTbox = extractSchemaAndRuleModel(baseModel);
        // schema 实体（规则/原子/变量/类/属性）
        String[] schemaTypes = {
            SWRL_NS + "Imp", SWRL_NS + "BuiltinAtom",
            SWRL_NS + "ClassAtom", SWRL_NS + "IndividualPropertyAtom",
            SWRL_NS + "DatavaluedPropertyAtom", SWRL_NS + "Variable",
            OWL_NS + "Class", OWL_NS + "ObjectProperty",
            OWL_NS + "DatatypeProperty", OWL_NS + "AnnotationProperty",
        };
        for (String t : schemaTypes) {
            Resource type = baseModel.getResource(t);
            ResIterator it = baseModel.listSubjectsWithProperty(RDF.type, type);
            while (it.hasNext()) keepSubjects.add(it.nextResource());
            it.close();
        }
        // 目标类 / body 类实例（BFS 起点）。类集合按 TBox 展开子类/等价类：
        // dry-run 不先跑 OWL-DL、TDB2 直取裁剪早于 TBox 物化，实例可能只断言在最具体子类上，
        // 必须把子类实例一并纳入（与流式投影 expandTargetClassesWithTbox 同口径），否则选中规则 0 命中。
        java.util.Set<String> ruleClasses = new java.util.LinkedHashSet<>();
        for (Rule rule : selectedRules) {
            ruleClasses.addAll(extractAllTargetClassesFromRule(rule, baseModel));
            // ★ 聚合规则：body 类实例（如 Student）及其数据属性值也是推理输入，须一并保留。
            ruleClasses.addAll(extractBodyClassUris(rule));
        }
        // 兜底：转换失败被 ruleByUri 丢弃的选中规则（自连接+builtin 等），其 body 类实例也要保留，
        // 否则裁剪掉 → 该规则 body 0 命中（与「投影漏类」同根因）。
        if (extraBodyClasses != null) ruleClasses.addAll(extraBodyClasses);
        java.util.Set<String> expandedRuleClasses = expandTargetClassesWithTbox(ruleClasses, schemaForTbox);
        java.util.Set<Resource> targetInstances = new java.util.LinkedHashSet<>();
        for (String classUri : expandedRuleClasses) {
            Resource targetType = ResourceFactory.createResource(classUri);
            ResIterator it = baseModel.listSubjectsWithProperty(RDF.type, targetType);
            while (it.hasNext()) targetInstances.add(it.nextResource());
            it.close();
        }
        keepSubjects.addAll(targetInstances);
        // 跨类 join：目标实例出边指向的邻居实例也保留（BFS 2 跳）。
        // ★ 只沿选中规则的 body 对象属性走 BFS，且宾语类型受规则 body 类约束：
        //   否则 User 的 hasUser15MinMeterReading 等无关边 / topologyRelatesToUser 实际指向的 15 分钟大类
        //   会被收进裁剪集 → 自连接被拆到数百批、跨批配对漏推 → 0 命中。
        java.util.Set<String> knownObjProps = getKnownObjectProperties(baseModel);
        java.util.Set<String> bodyObjProps = new java.util.LinkedHashSet<>();
        java.util.Map<String, java.util.Set<String>> bodyObjPropTargetClasses = new java.util.LinkedHashMap<>();
        for (Rule rule : selectedRules) {
            for (String prop : extractPropertyRefs(rule, false)) {
                if (isObjectProperty(prop, baseModel, knownObjProps)) bodyObjProps.add(prop);
            }
            for (java.util.Map.Entry<String, java.util.Set<String>> e : extractBodyObjectPropTargetClasses(rule).entrySet()) {
                bodyObjPropTargetClasses.computeIfAbsent(e.getKey(), k -> new java.util.LinkedHashSet<>()).addAll(e.getValue());
            }
        }
        for (java.util.Map.Entry<String, java.util.Set<String>> e : bodyObjPropTargetClasses.entrySet()) {
            e.setValue(expandTargetClassesWithTbox(e.getValue(), schemaForTbox));
        }
        // 兜底：被丢弃规则的 body 对象属性也纳入 BFS（邻居实例保留）。这些规则拿不到 Jena Rule，
        // 无法推导宾语类型约束，故不设类型约束、沿该属性全收邻居——宁可多收不可漏收（漏收才会 0 命中）。
        if (extraBodyProps != null) {
            for (String prop : extraBodyProps) {
                if (isObjectProperty(prop, baseModel, knownObjProps)) bodyObjProps.add(prop);
            }
        }
        bodyObjProps = expandRulePropsWithTbox(bodyObjProps, schemaForTbox);
        java.util.Set<Resource> frontier = new java.util.LinkedHashSet<>(targetInstances);
        for (int hop = 0; hop < 2 && !frontier.isEmpty(); hop++) {
            java.util.Set<Resource> next = new java.util.LinkedHashSet<>();
            for (Resource inst : frontier) {
                StmtIterator eit = baseModel.listStatements(inst, null, (RDFNode) null);
                while (eit.hasNext()) {
                    Statement s = eit.nextStatement();
                    String pred = s.getPredicate().getURI();
                    if (pred == null || !bodyObjProps.contains(pred)) continue; // 只沿 body 对象属性
                    RDFNode obj = s.getObject();
                    if (!obj.isResource() || keepSubjects.contains(obj.asResource())) continue;
                    // 类型约束：宾语必须是规则 body 声明的类实例（否则不收 15 分钟大类）
                    java.util.Set<String> targetCls = bodyObjPropTargetClasses.get(pred);
                    if (targetCls != null && !targetCls.isEmpty()) {
                        boolean typeOk = false;
                        Resource objRes = obj.asResource();
                        for (String tc : targetCls) {
                            if (baseModel.contains(objRes, RDF.type, baseModel.getResource(tc))) { typeOk = true; break; }
                        }
                        if (!typeOk) continue;
                    }
                    keepSubjects.add(obj.asResource());
                    next.add(obj.asResource());
                }
                eit.close();
            }
            frontier = next;
        }
        return keepSubjects;
    }

    /**
     * 执行多图联合 SPARQL 查询（跨多个 Jena 命名图）
     * 将多个命名图合并为 Union Model 后执行查询
     */
    public SparqlQueryResult executeMultiGraphSparqlQuery(String tenantId, List<String> modelNames, String sparqlQuery) {
        // 在事务外完成 Pellet 推理物化，避免嵌套事务导致死锁
        // 优先从 TDB2 元数据恢复，避免重复推理
        for (String modelName : modelNames) {
            if (!pelletMaterialized.containsKey(materializeCacheKey(tenantId, modelName))) {
                if (rematerializingInFlight.contains(materializeCacheKey(tenantId, modelName))) {
                    // 正在显式重物化：不把 TDB2 旧标记读回内存、不重复触发后台物化
                } else if (isPelletMaterializedInTdb2(tenantId, modelName)) {
                    pelletMaterialized.put(materializeCacheKey(tenantId, modelName), true);
                    pelletMaterializeFailed.remove(materializeCacheKey(tenantId, modelName));
                    pelletMaterializeSkipped.remove(materializeCacheKey(tenantId, modelName));
                    log.info("[Pellet] 从 TDB2 元数据恢复物化状态: {}", modelName);
                } else if (pelletMaterializeSkipped.containsKey(materializeCacheKey(tenantId, modelName))) {
                    log.debug("[Pellet] 推理物化已跳过 ({}): {}", modelName, pelletMaterializeSkipped.get(materializeCacheKey(tenantId, modelName)));
                } else if (pelletMaterializeFailed.containsKey(materializeCacheKey(tenantId, modelName))) {
                    log.warn("[Pellet] 推理物化之前已失败 ({}), 跳过重试。前次错误: {}",
                            modelName, pelletMaterializeFailed.get(materializeCacheKey(tenantId, modelName)));
                } else {
                    // 后台异步物化：本次多图查询立即以无推理结果执行，避免查询线程同步跑 Pellet 卡死
                    materializePelletInferencesAsync(tenantId, modelName, null);
                }
            }
        }
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            // 构建 Dataset：defaultModel 合并多图（兼容无 GRAPH 查询），
            // 同时保留每个命名图（支持 GRAPH <uri> 查询）
            Dataset queryDataset = DatasetFactory.create();
            Model unionModel = ModelFactory.createDefaultModel();
            long totalNamedTriples = 0;
            for (String modelName : modelNames) {
                Model namedModel = tdb2Dataset.getNamedModel(modelName);
                long modelSize = (namedModel != null) ? namedModel.size() : -1;
                totalNamedTriples += (modelSize > 0) ? modelSize : 0;
                log.info("[多图SPARQL] modelName={}, exists={}, triples={}",
                        modelName, namedModel != null, modelSize);
                if (namedModel != null && !namedModel.isEmpty()) {
                    unionModel.add(namedModel);
                    queryDataset.addNamedModel(modelName, namedModel);
                }
            }
            queryDataset.setDefaultModel(unionModel);
            log.info("[多图SPARQL] 请求 {} 个图, 合并后 defaultModel 三元组数={}, 各图三元组合计={}",
                    modelNames.size(), unionModel.size(), totalNamedTriples);
            if (unionModel.isEmpty()) {
                return SparqlQueryResult.builder()
                        .success(false)
                        .errorMessage("所有指定本体均未加载到 TDB2")
                        .build();
            }
            return executeSparqlQuery(queryDataset, sparqlQuery);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("多图SPARQL查询执行失败", e);
            return SparqlQueryResult.builder()
                    .success(false)
                    .errorMessage("多图SPARQL查询失败: " + e.getMessage())
                    .build();
        } finally {
            tdb2Dataset.end();
        }
    }

    /**
     * 导出一个命名图的 RDF 数据为 Turtle 格式字符串
     */
    public String exportModelAsTurtle(String tenantId, String ontologyId, int limit) {
        Dataset tdb2Dataset = tenantManager.getDataset(tenantId);
        tdb2Dataset.begin(ReadWrite.READ);
        try {
            Model model = tdb2Dataset.getNamedModel(ontologyId);
            if (model.isEmpty()) {
                return "# Jena TDB2 命名图为空: " + ontologyId + "\n";
            }
            String constructQuery = "CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o } LIMIT " + limit;
            Query query = QueryFactory.create(constructQuery);
            try (QueryExecution qexec = QueryExecutionFactory.create(query, model)) {
                Model resultModel = qexec.execConstruct();
                java.io.StringWriter sw = new java.io.StringWriter();
                resultModel.write(sw, "TURTLE");
                log.info("导出 Turtle: ontologyId={}, triples={}, chars={}",
                        ontologyId, resultModel.size(), sw.toString().length());
                return sw.toString();
            }
        } catch (Exception e) {
            log.error("导出 Turtle 失败: ontologyId={}", ontologyId, e);
            return "# 导出失败: " + e.getMessage() + "\n";
        } finally {
            tdb2Dataset.end();
        }
    }

    // ==================== Schema 拓扑图探测 ====================

    /**
     * 探测对象属性的实际 domain→range 连接（仅对有实例数据的属性）
     * 返回每个对象属性连接了哪些类对，以及三元组数量
     */
    public List<Map<String, Object>> probeObjectPropertyConnections(
            String tenantId, String modelName, List<String> objPropsWithData) {
        List<Map<String, Object>> connections = new ArrayList<>();
        if (objPropsWithData == null || objPropsWithData.isEmpty()) return connections;

        for (String propIri : objPropsWithData) {
            String sparql = String.format(
                "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n" +
                "SELECT DISTINCT ?domainClass ?rangeClass (COUNT(DISTINCT ?s) AS ?tripleCount)\n" +
                "WHERE {\n" +
                "  ?s a ?domainClass .\n" +
                "  ?s <%s> ?o .\n" +
                "  ?o a ?rangeClass .\n" +
                "  FILTER(?domainClass != <http://www.w3.org/2002/07/owl#NamedIndividual>)\n" +
                "  FILTER(?rangeClass != <http://www.w3.org/2002/07/owl#NamedIndividual>)\n" +
                "}\n" +
                "GROUP BY ?domainClass ?rangeClass\n" +
                "ORDER BY DESC(?tripleCount)\n" +
                "LIMIT 9999",
                propIri);
            try {
                SparqlQueryResult result = executeSparqlQuery(tenantId, modelName, sparql);
                if (result.isSuccess() && result.getResults() != null) {
                    for (Map<String, String> row : result.getResults()) {
                        Map<String, Object> conn = new LinkedHashMap<>();
                        conn.put("propIri", propIri);
                        conn.put("domainClass", row.get("domainClass"));
                        conn.put("rangeClass", row.get("rangeClass"));
                        conn.put("tripleCount", row.get("tripleCount") != null
                                ? Integer.parseInt(row.get("tripleCount")) : 0);
                        connections.add(conn);
                    }
                }
            } catch (Exception e) {
                log.debug("探测对象属性连接失败: propIri={}, error={}", propIri, e.getMessage());
            }
        }
        log.info("[SchemaGraph] 对象属性连接探测完成: {} 个属性 → {} 条连接",
                objPropsWithData.size(), connections.size());
        return connections;
    }

    /**
     * 探测标识属性的类共享情况。
     * 对每个业务数据属性，检测哪些类包含该属性的实例。
     * 如果多个类共享同一个标识属性（如 station_name），则它们是同一实体的不同视图。
     */
    public List<Map<String, Object>> probeIdentityOverlaps(
            String tenantId, String modelName, List<String> businessPredicates) {
        List<Map<String, Object>> overlaps = new ArrayList<>();
        if (businessPredicates == null || businessPredicates.isEmpty()) return overlaps;

        // 对每个业务谓词探测其 domain 类分布
        for (String propIri : businessPredicates) {
            String propLocal = propIri.contains("#")
                    ? propIri.substring(propIri.lastIndexOf('#') + 1)
                    : propIri.substring(propIri.lastIndexOf('/') + 1);
            // 只检查可能是标识属性的属性（名称、编号、代码类）
            String propLower = propLocal.toLowerCase();
            boolean isIdProp = propLower.contains("name") || propLower.contains("code")
                    || propLower.contains("id") || propLower.contains("名称")
                    || propLower.contains("编号") || propLower.contains("代码")
                    || propLower.contains("label") || propLower.contains("title");
            if (!isIdProp) continue;

            String sparql = String.format(
                "PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>\n" +
                "SELECT ?class (COUNT(DISTINCT ?s) AS ?cnt)\n" +
                "WHERE {\n" +
                "  ?s a ?class .\n" +
                "  ?s <%s> ?val .\n" +
                "  FILTER(isLiteral(?val))\n" +
                "  FILTER(?class != <http://www.w3.org/2002/07/owl#NamedIndividual>)\n" +
                "}\n" +
                "GROUP BY ?class\n" +
                "HAVING (COUNT(?s) >= 1)",
                propIri);
            try {
                SparqlQueryResult result = executeSparqlQuery(tenantId, modelName, sparql);
                if (result.isSuccess() && result.getResults() != null && result.getResults().size() >= 2) {
                    List<String> classes = new ArrayList<>();
                    for (Map<String, String> row : result.getResults()) {
                        String cls = row.get("class");
                        if (cls != null && !cls.isBlank()) classes.add(cls);
                    }
                    if (classes.size() >= 2) {
                        Map<String, Object> overlap = new LinkedHashMap<>();
                        overlap.put("propIri", propIri);
                        overlap.put("propLocal", propLocal);
                        overlap.put("classes", classes);
                        overlaps.add(overlap);
                    }
                }
            } catch (Exception e) {
                log.debug("探测标识属性重叠失败: propIri={}, error={}", propIri, e.getMessage());
            }
        }
        log.info("[SchemaGraph] 标识属性重叠探测完成: {} 个属性 → {} 个共享组",
                businessPredicates.size(), overlaps.size());
        return overlaps;
    }

    // ==================== SPARQL 前缀自动注入 (continued) ====================

    private static final Map<String, String> STANDARD_SPARQL_PREFIXES = new LinkedHashMap<>();
    static {
        // 平台本体默认命名空间：LLM 生成的查询常用 ont:LocalName 但不带 PREFIX 声明（_extract_ontology_prefixes 会下发 ont: 前缀）
        STANDARD_SPARQL_PREFIXES.put("ont", "http://ontomind.org/ontology#");
        STANDARD_SPARQL_PREFIXES.put("owl", "http://www.w3.org/2002/07/owl#");
        STANDARD_SPARQL_PREFIXES.put("rdf", "http://www.w3.org/1999/02/22-rdf-syntax-ns#");
        STANDARD_SPARQL_PREFIXES.put("rdfs", "http://www.w3.org/2000/01/rdf-schema#");
        STANDARD_SPARQL_PREFIXES.put("xsd", "http://www.w3.org/2001/XMLSchema#");
        STANDARD_SPARQL_PREFIXES.put("swrl", "http://www.w3.org/2003/11/swrl#");
        STANDARD_SPARQL_PREFIXES.put("swrlb", "http://www.w3.org/2003/11/swrlb#");
        STANDARD_SPARQL_PREFIXES.put("dc", "http://purl.org/dc/elements/1.1/");
        STANDARD_SPARQL_PREFIXES.put("dcterms", "http://purl.org/dc/terms/");
        STANDARD_SPARQL_PREFIXES.put("foaf", "http://xmlns.com/foaf/0.1/");
        STANDARD_SPARQL_PREFIXES.put("skos", "http://www.w3.org/2004/02/skos/core#");
    }

    private static final Pattern PREFIX_PATTERN = Pattern.compile("PREFIX\\s+(\\w+)\\s*:\\s*<[^>]+>", Pattern.CASE_INSENSITIVE);

    /**
     * 自动为 SPARQL 查询注入缺失的标准前缀声明。
     * 仅在查询中实际使用了对应前缀但未声明时才注入。
     */
    /**
     * 为宽查询服务端兜底注入 LIMIT（仅 SELECT），避免几十万条结果全量物化 + JSON 序列化。
     * 已带更小 LIMIT 的查询原样保留；无 LIMIT 或超过上限的查询裁到 {@link #sparqlMaxResults}。
     */
    private String injectResultLimit(String sparqlQuery) {
        try {
            Query q = QueryFactory.create(sparqlQuery);
            if (q.isSelectType()) {
                long current = q.hasLimit() ? q.getLimit() : Long.MAX_VALUE;
                if (current > sparqlMaxResults) {
                    q.setLimit(sparqlMaxResults);
                    return q.toString();
                }
            }
        } catch (Exception e) {
            log.warn("SPARQL 注入 LIMIT 失败，使用原始查询: {}", e.getMessage());
        }
        return sparqlQuery;
    }

    private String ensureSparqlPrefixes(String sparqlQuery) {
        // 收集已声明的前缀
        Set<String> declaredPrefixes = new HashSet<>();
        Matcher matcher = PREFIX_PATTERN.matcher(sparqlQuery);
        while (matcher.find()) {
            declaredPrefixes.add(matcher.group(1).toLowerCase());
        }

        // 找出查询中实际使用但未声明的前缀
        // 匹配查询正文中 word:localName 形式的前缀引用（排除已声明的）
        StringBuilder prefixBlock = new StringBuilder();
        for (Map.Entry<String, String> entry : STANDARD_SPARQL_PREFIXES.entrySet()) {
            String prefix = entry.getKey();
            if (!declaredPrefixes.contains(prefix.toLowerCase())) {
                // 检查查询正文（去掉已有PREFIX行）是否使用了该前缀
                String body = PREFIX_PATTERN.matcher(sparqlQuery).replaceAll("").trim();
                // 匹配 prefix: 后跟字母/下划线/数字，排除字符串内的
                if (body.matches("(?s).*\\b" + Pattern.quote(prefix) + "\\s*:\\s*\\w+.*")) {
                    prefixBlock.append("PREFIX ").append(prefix).append(": <").append(entry.getValue()).append(">\n");
                }
            }
        }

        if (prefixBlock.length() > 0) {
            log.debug("自动注入SPARQL前缀:\n{}", prefixBlock);
            return prefixBlock.toString() + "\n" + sparqlQuery;
        }
        return sparqlQuery;
    }

    // ==================== 结果 DTO ====================

    @Data
    @Builder
    public static class HermiTCheckResult {
        private boolean consistent;
        private List<String> inconsistencies;
        private List<String> unsatisfiableClasses;
        private Map<String, List<String>> inferredHierarchy;
        private Map<String, List<String>> inferredPropertyHierarchy;
        private int totalClasses;
        private int totalObjectProperties;
        private int totalDatatypeProperties;
        private int totalAxioms;
        private String reasonerName;
        private String reasonerVersion;
        private long preparationTimeMs;
        // 推理是否超时（超时后 consistent 等详细推断字段均为默认值，仅 timedOut 与 inconsistencies 有意义）
        private boolean timedOut;
        // 能力1增强: 本体一致性检测 — 等价类、互斥类
        private Map<String, List<String>> equivalentClasses;
        private Map<String, List<String>> disjointClasses;
        // 能力2增强: 类层级关系推理 — 推断超类
        private Map<String, List<String>> inferredSuperClasses;
        // 能力3: 实例归属判断
        private int totalIndividuals;
        private Map<String, List<String>> inferredIndividualTypes;
        private Map<String, List<String>> classInstances;
        // 能力4: 属性与关系推导
        private Map<String, List<String>> propertyCharacteristics;
        private Map<String, String> inverseProperties;
        private Map<String, List<String>> equivalentProperties;
        // 能力5: 数据属性推导
        private Map<String, List<String>> inferredDataPropertyHierarchy;
        private Map<String, List<String>> dataPropertyDomains;
        // 能力6: SWRL 规则推导
        private List<String> swrlRuleResults;
    }

    @Data
    @Builder
    public static class SparqlQueryResult {
        private boolean success;
        private List<String> variables;
        private List<Map<String, String>> results;
        private int resultCount;
        private String errorMessage;
        /** 命中的规则名列表（BC 证明轨迹提取的去重规则名），供智能体/前端展示「该结果由哪些规则推导」 */
        private List<String> matchedRules;
    }

    // ==================== 辅助方法 ====================

    /**
     * 将短格式的 XSD 类型名（如 "xsd:string"）展开为完整 URI（如 "http://www.w3.org/2001/XMLSchema#string"）。
     * 如果输入已经是完整 URI 或无法识别的短格式，则原样返回。
     */
    private static String expandXsdTypeUri(String typeUri) {
        if (typeUri == null || typeUri.isBlank()) return typeUri;
        // 已经是完整 URI
        if (typeUri.startsWith("http://") || typeUri.startsWith("https://")) return typeUri;
        // 常见前缀映射
        Map<String, String> prefixMap = Map.of(
                "xsd:", "http://www.w3.org/2001/XMLSchema#",
                "owl:", "http://www.w3.org/2002/07/owl#",
                "rdf:", "http://www.w3.org/1999/02/22-rdf-syntax-ns#",
                "rdfs:", "http://www.w3.org/2000/01/rdf-schema#"
        );
        for (Map.Entry<String, String> entry : prefixMap.entrySet()) {
            if (typeUri.startsWith(entry.getKey())) {
                return entry.getValue() + typeUri.substring(entry.getKey().length());
            }
        }
        // 无前缀的常见 XSD 类型名（如 "string", "integer", "decimal" 等）
        Set<String> xsdTypes = Set.of("string", "integer", "int", "decimal", "float", "double",
                "boolean", "date", "dateTime", "time", "anyURI", "byte", "short", "long",
                "nonNegativeInteger", "positiveInteger", "nonPositiveInteger", "negativeInteger",
                "unsignedInt", "unsignedLong", "unsignedShort", "unsignedByte");
        String localName = typeUri.contains(":") ? typeUri.substring(typeUri.lastIndexOf(':') + 1) : typeUri;
        if (xsdTypes.contains(localName)) {
            return "http://www.w3.org/2001/XMLSchema#" + localName;
        }
        return typeUri;
    }

    // ==================== 自定义 Jena Builtins ====================

    /**
     * 实现 SWRL swrlb:equal 的完整语义：双方已绑定时测试相等，
     * 仅一方绑定时将未绑定变量绑定到已绑定的值。
     * Jena 内置的 equal 仅支持测试模式，无法绑定未绑定变量，
     * 导致 {@code equal(?res, "literal")} 这种 SWRL 常见模式静默失败。
     */
    public static class OntomindEqual extends BaseBuiltin {
        @Override
        public String getName() { return "ontomindEqual"; }

        @Override
        public boolean bodyCall(org.apache.jena.graph.Node[] args, int length, RuleContext context) {
            checkArgs(2, context);
            org.apache.jena.graph.Node n0 = getArg(0, args, context);
            org.apache.jena.graph.Node n1 = getArg(1, args, context);

            // getArg 对未绑定变量返回变量节点而非 null，用 isVariable() 判定
            boolean n0Unbound = (n0 == null || n0.isVariable());
            boolean n1Unbound = (n1 == null || n1.isVariable());

            // 双方都未绑定 → 无法判定
            if (n0Unbound && n1Unbound) return false;

            // 仅一方绑定 → 将未绑定变量绑定到已绑定的值（SWRL 赋值语义）
            if (n0Unbound && !n1Unbound) {
                if (args[0].isVariable()) {
                    context.getEnv().bind(args[0], n1);
                    return true;
                }
                return false;
            }
            if (!n0Unbound && n1Unbound) {
                if (args[1].isVariable()) {
                    context.getEnv().bind(args[1], n0);
                    return true;
                }
                return false;
            }

            // 双方都已绑定 → 测试相等
            return n0.sameValueAs(n1);
        }
    }

    /**
     * 覆盖 Jena 内置 {@code quotient} 的除零保护：除数为 0 / 未绑定 / 非数值时返回 false（不抛
     * {@link ArithmeticException}），避免客户规则引用未绑定变量（如 {@code quotient(?valid, ?total, ?complete)}
     * 中 {@code ?total} 从未被绑定）在 Jena 前向推理中抛 / by zero 导致整个实例 FC 中途夭折、推断全丢。
     */
    public static class SafeQuotient extends BaseBuiltin {
        @Override
        public String getName() { return "quotient"; }

        @Override
        public boolean bodyCall(Node[] args, int length, RuleContext context) {
            checkArgs(3, context);
            Node dividend = getArg(0, args, context);
            Node divisor = getArg(1, args, context);
            Node result = getArg(2, args, context);

            // 未绑定或非数值字面量 → 无法计算，判为不满足（不抛异常）
            if (dividend == null || dividend.isVariable() || !dividend.isLiteral()) return false;
            if (divisor == null || divisor.isVariable() || !divisor.isLiteral()) return false;

            Object nv1 = dividend.getLiteralValue();
            Object nv2 = divisor.getLiteralValue();
            if (!(nv1 instanceof Number) || !(nv2 instanceof Number)) return false;

            double divisorVal = ((Number) nv2).doubleValue();
            if (divisorVal == 0.0) return false; // 除零保护：视为无解而非崩溃

            Node quotientNode;
            if (nv1 instanceof Float || nv1 instanceof Double
                    || nv2 instanceof Float || nv2 instanceof Double) {
                quotientNode = NodeFactory.createLiteralByValue(((Number) nv1).doubleValue() / divisorVal);
            } else {
                long q = ((Number) nv1).longValue() / ((Number) nv2).longValue();
                quotientNode = NodeFactory.createLiteralByValue(q);
            }

            if (result == null || result.isVariable()) {
                return context.getEnv().bind(args[2], quotientNode);
            }
            return result.sameValueAs(quotientNode);
        }
    }

    /**
     * 实现 SWRL swrlb:bound 语义的 Jena Builtin。
     * SWRL 中 bound(?x) 检查变量是否已被绑定（赋值），
     * 在 Jena 前向链式推理中，所有 body 变量均由前序原子绑定，
     * 因此 bound(?x) 等价于检查 ?x 是否已解析为具体值（非变量节点）。
     */
    public static class SwrlBound extends BaseBuiltin {
        @Override
        public String getName() { return "swrlBound"; }

        @Override
        public boolean bodyCall(org.apache.jena.graph.Node[] args, int length, RuleContext context) {
            if (length < 1) return false;
            for (int i = 0; i < length; i++) {
                org.apache.jena.graph.Node n = getArg(i, args, context);
                if (n == null || n.isVariable()) return false;
            }
            return true;
        }
    }
}
