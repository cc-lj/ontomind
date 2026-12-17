package com.ontomind.systemconfig.service;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.systemconfig.event.SystemConfigUpdatedEvent;
import com.ontomind.systemconfig.model.SystemConfig;
import com.ontomind.systemconfig.repository.SystemConfigRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class SystemConfigService {

    private final SystemConfigRepository repository;

    private final ApplicationEventPublisher publisher;

    /** 自引用（静态访问桥）：供非 Spring bean 的静态工具（如 TtlSyntaxFixer）读取本服务配置。 */
    private static volatile SystemConfigService INSTANCE;

    /** 测试用覆盖值（null=自动从 bean 读取）；仅单测设置，生产环境恒为 null。 */
    private static volatile Boolean APPEND_BEIJING_OFFSET_OVERRIDE;

    @PostConstruct
    void initStaticBridge() {
        INSTANCE = this;
    }

    /** 静态读取「无时区 datetime 是否补 +08:00」，与实例方法 getBoolean 同口径；bean 未就绪时回退默认值。 */
    public static boolean isAppendBeijingOffsetEnabled() {
        Boolean override = APPEND_BEIJING_OFFSET_OVERRIDE;
        if (override != null) {
            return override;
        }
        SystemConfigService svc = INSTANCE;
        if (svc == null) {
            return DEFAULT_TDB2_DATETIME_APPEND_BEIJING_OFFSET;
        }
        return svc.getBoolean(KEY_TDB2_DATETIME_APPEND_BEIJING_OFFSET, DEFAULT_TDB2_DATETIME_APPEND_BEIJING_OFFSET);
    }

    /** 仅测试用：直接覆盖「补 +08:00」开关（传 null 恢复自动读取）。 */
    public static void setAppendBeijingOffsetForTests(Boolean override) {
        APPEND_BEIJING_OFFSET_OVERRIDE = override;
    }

    /** 小数型配置的允许范围（int[] 版本只校验整数；比例/系数这类用 double 校验） */
    private static final Map<String, double[]> DECIMAL_BOUNDS = Map.ofEntries(
            Map.entry("tdb2.bulk-load.io-throttle-ratio", new double[]{0.1, 1.0}),
            Map.entry("tdb2.bulk-load.io-throttle-ratio-idle", new double[]{0.1, 1.0})
    );

    /** 数值型配置的允许范围（防止手滑输入异常值导致 OOM / 行为异常） */
    private static final Map<String, int[]> NUMERIC_BOUNDS = Map.ofEntries(
            Map.entry("mcp.sparql.default-limit", new int[]{1, 100000}),
            Map.entry("mcp.sparql.max-limit", new int[]{1, 200000}),
            Map.entry("mcp.sparql.cell-truncate", new int[]{10, 2000}),
            Map.entry("mcp.individuals.max-limit", new int[]{1, 10000}),
            Map.entry("mcp.entity-profile.max-entities", new int[]{1, 1000}),
            Map.entry("mcp.cache.ttl-seconds", new int[]{0, 3600}),
            Map.entry("decision.audit.retention-days", new int[]{1, 3650}),
            Map.entry("monitor.container-alert.retention-days", new int[]{1, 30}),
            Map.entry("chat.session.retention-days", new int[]{1, 3650}),
            Map.entry("agent.schedule.output-retention-days", new int[]{1, 3650}),
            Map.entry("notebook.chat.max-tool-iterations", new int[]{1, 500}),
            Map.entry("notebook.chat.exec-output-max-chars", new int[]{1000, 200000}),
            Map.entry("notebook.chat.tool-output-max-chars", new int[]{1000, 500000}),
            Map.entry("notebook.chat.display-output-max-chars", new int[]{500, 10000000}),
            Map.entry("notebook.chat.max-code-retries", new int[]{0, 10}),
            Map.entry("notebook.chat.kernel-cache-ttl", new int[]{30, 3600}),
            Map.entry("notebook.chat.known-context-ttl-seconds", new int[]{60, 86400}),
            Map.entry("notebook.chat.known-context-max-tables", new int[]{1, 200}),
            Map.entry("notebook.chat.known-context-max-domains", new int[]{1, 100}),
            Map.entry("notebook.chat.known-context-max-chars", new int[]{1000, 50000}),
            Map.entry("notebook.osql.default-limit", new int[]{1, 100000}),
            Map.entry("notebook.osql.max-limit", new int[]{1, 200000}),
            Map.entry("notebook.spawn.mem-limit-gb", new int[]{0, 128}),
            Map.entry("shacl.instance.b1.max-chars", new int[]{1000, 50_000_000}),
            Map.entry("shacl.instance.max-validate-triples", new int[]{10_000, 50_000_000}),
            Map.entry("doris.stream-load.http-port", new int[]{1, 65535}),
            Map.entry("doris.stream-load.chunk-mb", new int[]{1, 100}),
            Map.entry("agent.chat.memory.max-turns", new int[]{1, 50}),
            Map.entry("agent.chat.memory.max-total-chars", new int[]{1000, 2_000_000}),
            Map.entry("agent.chat.memory.max-single-chars", new int[]{1000, 2_000_000}),
            Map.entry("agent.chat.memory.summary-max-chars", new int[]{200, 20000}),
            Map.entry("agent.chat.memory.redis-history-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.chat.memory.redis-summary-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.chat.memory.redis-facts-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.chat.memory.redis-profile-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.chat.memory.episodic-top-k", new int[]{1, 50}),
            Map.entry("agent.chat.memory.redis-episodic-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.chat.max-concurrent-chats", new int[]{1, 100}),
            Map.entry("agent.chat.max-idle-seconds", new int[]{30, 86400}),
            Map.entry("agent.chat.stale-giveup-cooldown-seconds", new int[]{5, 3600}),
            Map.entry("agent.chat.stale-giveup-attempts", new int[]{1, 10}),
            Map.entry("agent.dots.memory.max-turns", new int[]{1, 50}),
            Map.entry("agent.dots.memory.max-total-chars", new int[]{1000, 2_000_000}),
            Map.entry("agent.dots.memory.max-single-chars", new int[]{1000, 2_000_000}),
            Map.entry("agent.dots.memory.summary-max-chars", new int[]{200, 20000}),
            Map.entry("agent.dots.memory.redis-history-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.dots.memory.redis-summary-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.dots.memory.redis-facts-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.dots.memory.redis-profile-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.dots.memory.episodic-top-k", new int[]{1, 50}),
            Map.entry("agent.dots.memory.redis-episodic-ttl-days", new int[]{1, 3650}),
            Map.entry("agent.dots.max-concurrent-chats", new int[]{1, 100}),
            Map.entry("agent.chat.hermes-timeout-seconds", new int[]{60, 86400}),
            Map.entry("agent.chat.session-scope-ttl-seconds", new int[]{60, 86400}),
            Map.entry("agent.dots.hermes-timeout-seconds", new int[]{60, 86400}),
            Map.entry("agent.chat.max-iterations", new int[]{1, 500}),
            Map.entry("agent.dots.max-iterations", new int[]{1, 500}),
            Map.entry("tdb2.write.batch-size", new int[]{10000, 5_000_000}),
            Map.entry("tdb2.compact.midflight-free-space-floor-gib", new int[]{1, 1024}),
            Map.entry("tdb2.compact.retry-delay-minutes", new int[]{5, 1440}),
            Map.entry("tdb2.compact.retry-max-attempts", new int[]{1, 48}),
            Map.entry("tdb2.bulk-load.timeout-minutes", new int[]{10, 10080}),
            Map.entry("tdb2.bulk-load.stall-timeout-minutes", new int[]{5, 720}),
            Map.entry("tdb2.bulk-load.heap-gb", new int[]{0, 64}),
            Map.entry("tdb2.bulk-load.iops-threshold", new int[]{1000, 200000}),
            Map.entry("tdb2.bulk-load.max-concurrent", new int[]{1, 8}),
            Map.entry("tdb2.bulk-load.small-job-heap-gb", new int[]{2, 64}),
            Map.entry("tdb2.bulk-load.node-budget-gb", new int[]{0, 256}),
            Map.entry("tdb2.bulk-load.memory-reserve-gb", new int[]{0, 128}),
            Map.entry("tdb2.bulk-load.gen-reserve-gb", new int[]{0, 128}),
            Map.entry("tdb2.bulk-load.basic-bytes-per-triple", new int[]{64, 256}),
            Map.entry("reasoning.max-materialize-triples", new int[]{100_000, 50_000_000}),
            Map.entry("reasoning.max-projection-hops", new int[]{0, 5}),
            Map.entry("reasoning.swrl-max-iterations", new int[]{1, 100}),
            Map.entry("oxirs.batch.max-triples-per-batch", new int[]{100_000, 10_000_000}),
            Map.entry("oxirs.batch.max-block-bytes", new int[]{16_777_216, 2_000_000_000}),
            Map.entry("oxirs.fc.forward-chain-deadline-seconds", new int[]{60, 3600}),
            Map.entry("reasoning.swrl.date-block-overlap-days", new int[]{0, 31}),
            Map.entry("reasoning.swrl.max-overlap-days", new int[]{1, 3_660}),
            Map.entry("reasoning.swrl.max-days-per-subject", new int[]{1, 3_660}),
            Map.entry("reasoning.swrl.no-date-context-max-bytes", new int[]{0, 1_073_741_824}),
            Map.entry("reasoning.swrl.global-context-max-bytes", new int[]{0, 1_073_741_824}),
            Map.entry("reasoning.swrl.dimension-class-max-instances", new int[]{0, 100_000}),
            Map.entry("reasoning.swrl.dimension-context-max-bytes", new int[]{0, 1_073_741_824}),
            Map.entry("instantiation.keyset.batch-rows", new int[]{1000, 500_000}),
            Map.entry("pipeline.rmlmapper.timeout", new int[]{60, 86400}),
            Map.entry("pipeline.rmlmapper.concurrency", new int[]{1, 50}),
            Map.entry("agent.chat.data-source-query-limit", new int[]{1, 100000}),
            Map.entry("agent.dots.data-source-query-limit", new int[]{1, 100000}),
            Map.entry("agent.chat.tool-memoization-max-result-chars", new int[]{1000, 10_000_000}),
            Map.entry("agent.dots.tool-memoization-max-result-chars", new int[]{1000, 10_000_000}),
            Map.entry("agent.chat.graph-max-hops", new int[]{1, 10}),
            Map.entry("agent.chat.graph-class-expand-depth", new int[]{1, 10})
    );

    /** Notebook AI 对话工具调用回合上限（默认 50） */
    public static final String KEY_NOTEBOOK_MAX_TOOL_ITERATIONS = "notebook.chat.max-tool-iterations";
    public static final int DEFAULT_NOTEBOOK_MAX_TOOL_ITERATIONS = 50;

    /** Notebook 单用户容器内存上限（GB，0/空 = 按宿主机自适应）。
     *  仅在容器 spawn 时由 JupyterHub 读取生效，Docker 无法调整运行中容器的 mem_limit。 */
    public static final String KEY_NOTEBOOK_MEM_LIMIT_GB = "notebook.spawn.mem-limit-gb";
    public static final int DEFAULT_NOTEBOOK_MEM_LIMIT_GB = 0;

    /** Notebook AI 对话 %%osql / %osql 未显式指定 -l 时的默认返回行数上限（默认 1000） */
    public static final String KEY_NOTEBOOK_OSQL_DEFAULT_LIMIT = "notebook.osql.default-limit";
    public static final int DEFAULT_NOTEBOOK_OSQL_DEFAULT_LIMIT = 1000;

    /** Notebook AI 对话 %%osql / %osql 返回行数硬上限（显式 -l 也受此钳制，防 OOM，默认 100000） */
    public static final String KEY_NOTEBOOK_OSQL_MAX_LIMIT = "notebook.osql.max-limit";
    public static final int DEFAULT_NOTEBOOK_OSQL_MAX_LIMIT = 100000;

    /** Notebook AI 对话：execute_user_code 执行结果回灌给模型的最大字符数（默认 20000） */
    public static final String KEY_NOTEBOOK_EXEC_OUTPUT_MAX_CHARS = "notebook.chat.exec-output-max-chars";
    public static final int DEFAULT_NOTEBOOK_EXEC_OUTPUT_MAX_CHARS = 20000;

    /** Notebook AI 对话：工具结果（含代码）回灌给模型的最大字符数，须 ≥ 执行结果上限（默认 40000） */
    public static final String KEY_NOTEBOOK_TOOL_OUTPUT_MAX_CHARS = "notebook.chat.tool-output-max-chars";
    public static final int DEFAULT_NOTEBOOK_TOOL_OUTPUT_MAX_CHARS = 40000;

    /** Notebook AI 对话：执行结果在聊天面板展示的最大字符数（默认 1000000） */
    public static final String KEY_NOTEBOOK_DISPLAY_OUTPUT_MAX_CHARS = "notebook.chat.display-output-max-chars";
    public static final int DEFAULT_NOTEBOOK_DISPLAY_OUTPUT_MAX_CHARS = 1000000;

    /** Notebook AI 对话：代码执行失败后最多重新生成的次数（默认 2，原硬编码 1） */
    public static final String KEY_NOTEBOOK_MAX_CODE_RETRIES = "notebook.chat.max-code-retries";
    public static final int DEFAULT_NOTEBOOK_MAX_CODE_RETRIES = 2;

    /** Notebook AI 对话：内核缓存空闲存活秒数（默认 600，原硬编码 300） */
    public static final String KEY_NOTEBOOK_KERNEL_CACHE_TTL = "notebook.chat.kernel-cache-ttl";
    public static final int DEFAULT_NOTEBOOK_KERNEL_CACHE_TTL = 600;

    /** Notebook AI 对话：会话级「已获取结构」缓存（跨轮复用 schema/关系）。
     *  只缓存完整成功结果，用户要求刷新或执行报「表/列不存在」时失效。 */
    public static final String KEY_NOTEBOOK_KNOWN_CONTEXT_ENABLED = "notebook.chat.known-context-enabled";
    public static final boolean DEFAULT_NOTEBOOK_KNOWN_CONTEXT_ENABLED = true;
    public static final String KEY_NOTEBOOK_KNOWN_CONTEXT_TTL_SECONDS = "notebook.chat.known-context-ttl-seconds";
    public static final int DEFAULT_NOTEBOOK_KNOWN_CONTEXT_TTL_SECONDS = 1800;
    public static final String KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_TABLES = "notebook.chat.known-context-max-tables";
    public static final int DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_TABLES = 25;
    public static final String KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_DOMAINS = "notebook.chat.known-context-max-domains";
    public static final int DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_DOMAINS = 8;
    public static final String KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_CHARS = "notebook.chat.known-context-max-chars";
    public static final int DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_CHARS = 8000;

    /** 列名匹配发现：通用列名黑名单（逗号分隔小写列名，永不作关联键）。
     *  只收录时间戳/序号/日期/审计备注等「绝不可能是外键」的列；
     *  id/name 这类「可能是合法外键」的列不在此列，交由主键门控（仅一侧主键才成关系）判定。 */
    public static final String KEY_COLUMN_MATCH_GENERIC_COLUMNS = "discovery.column-match.generic-columns";
    public static final String DEFAULT_COLUMN_MATCH_GENERIC_COLUMNS =
            "description,created_at,updated_at,create_time,update_time,status,type,remark,note,comment,memo,"
            + "seq,sn,serial,idx,order_no,sort_no,"
            + "data_date,date,day,month,year,period,stat_date,stat_time,biz_date,hour,minute";

    /** 列名匹配发现：通用列名正则（逗号分隔，匹配即排除，如 time_?[0-9]+ 覆盖 time_00~time_23）。
     *  注意：正则里**不能出现逗号**（{m,n} 量词里的逗号会与 CSV 分隔逗号冲突，被 splitCsv 劈坏），
     *  需要「一或多位数字」时用 + 而非 {1,2}。 */
    public static final String KEY_COLUMN_MATCH_GENERIC_PATTERNS = "discovery.column-match.generic-column-patterns";
    public static final String DEFAULT_COLUMN_MATCH_GENERIC_PATTERNS = "time_?[0-9]+";

    /** 实例化增量过滤更新时间列白名单（逗号分隔小写列名）。遥测/量测表的时间列（data_time/time/ymd/rq/sj 等）
     *  不在默认名单时，可在「系统配置参数」追加，使 timeRange 增量过滤真正生效；名单命中才做增量，否则该表退化为全量抽取。 */
    public static final String KEY_UPDATE_TIME_COLUMNS = "instantiation.update-time-columns";
    public static final String DEFAULT_UPDATE_TIME_COLUMNS =
            "updated_at,update_time,modified_at,modify_time,last_modified,last_modified_at,gmt_modified,gmt_updated,data_time,collect_time";

    /** 实例化有主键表 keyset 分页单批行数（默认 100000）。批越大往返越少、但单批在内存物化的行越多；
     *  MySQL 驱动忽略正数 fetchSize 会把整批读进内存，内存吃紧的机器可下调。 */
    public static final String KEY_INSTANTIATION_KEYSET_BATCH_ROWS = "instantiation.keyset.batch-rows";
    public static final int DEFAULT_INSTANTIATION_KEYSET_BATCH_ROWS = 100000;

    /** Step2 AI 映射提示词的数据样例上限：最多采样多少张表 / 每表多少行。
     *  大库选中表很多时逐表采样会让「点击生成 → 首个输出」等待很久，默认只采样前 40 张表、每表 20 行。 */
    public static final String KEY_INSTANTIATION_MAPPING_SAMPLE_TABLES_MAX = "instantiation.mapping.sample-tables-max";
    public static final int DEFAULT_INSTANTIATION_MAPPING_SAMPLE_TABLES_MAX = 40;
    public static final String KEY_INSTANTIATION_MAPPING_SAMPLE_ROWS = "instantiation.mapping.sample-rows";
    public static final int DEFAULT_INSTANTIATION_MAPPING_SAMPLE_ROWS = 20;

    /** 大对象单值读取上限（字符数/字节数，默认 65536 = 64KB）。
     *  字符大对象(CLOB/LONG/MEDIUMTEXT/LONGTEXT 等)有界截断、二进制(BLOB/RAW 等)base64 前 N 字节，
     *  防止单行巨值拖垮流式读/CSV 导出；对 MySQL 驱动（TEXT 族由驱动整值物化）仅能截下游存储，峰值仍受驱动限制。 */
    public static final String KEY_DATASOURCE_LOB_MAX_CHARS = "datasource.lob-max-chars";
    public static final int DEFAULT_DATASOURCE_LOB_MAX_CHARS = 65536;

    /** 实例化 Step3 生成引擎（SDM-RDFizer/RMLMapper）子进程执行超时（秒，默认 3600 = 1 小时）。
     *  按「每个分片」单独计时：调大只是让每个分片白等更久；卡死根因是 N:N 笛卡尔积 join，
     *  应由 Step2 多对多校验 / Step3 实时跳过解决，而非放大超时。 */
    public static final String KEY_PIPELINE_RMLMAPPER_TIMEOUT = "pipeline.rmlmapper.timeout";
    public static final int DEFAULT_PIPELINE_RMLMAPPER_TIMEOUT = 3600;

    /** 实例化 pipeline 最大并发数（同时运行的 RMLMapper/SDM-RDFizer 子进程数，默认 2）。
     *  运行时读取系统配置参数、保存后立即生效（区别于 @Value 启动时固定）。
     *  内存关系：理论峰值 ≈ server JVM 堆(compose 默认 8g) + 并发数 × 子进程堆(默认 4g)，
     *  容器 memory 上限需 ≥ 理论峰值 + 10~20% 非堆/系统余量；并发 2 建议容器 ≥ 18g、并发 4 ≥ 26g。 */
    public static final String KEY_PIPELINE_RMLMAPPER_CONCURRENCY = "pipeline.rmlmapper.concurrency";
    public static final int DEFAULT_PIPELINE_RMLMAPPER_CONCURRENCY = 2;

    /** Doris Stream Load：全局开关（关闭后 Doris 导入回退 JDBC 批量 INSERT） */
    public static final String KEY_DORIS_STREAM_LOAD_ENABLED = "doris.stream-load.enabled";
    public static final boolean DEFAULT_DORIS_STREAM_LOAD_ENABLED = true;

    /** Doris Stream Load：上传 HTTP 端口（默认 8030 = FE，走 FE→307→BE 两跳；
     *  应用够不到 FE 内部地址时可填 BE 的 8040 直连 BE、绕过 FE） */
    public static final String KEY_DORIS_STREAM_LOAD_HTTP_PORT = "doris.stream-load.http-port";
    public static final int DEFAULT_DORIS_STREAM_LOAD_HTTP_PORT = 8030;

    /** Doris Stream Load：单次上传分块大小（MB，默认 20，超出即触发一次 HTTP PUT） */
    public static final String KEY_DORIS_STREAM_LOAD_CHUNK_MB = "doris.stream-load.chunk-mb";
    public static final int DEFAULT_DORIS_STREAM_LOAD_CHUNK_MB = 20;

    /** 本体智能体 chat 并发：进程池最大 bridge 数 = 最大同时对话数（默认 20，超出排队等待）。
     *  每个 bridge 是一个持久化 Hermes AIAgent 子进程，调大需评估宿主机内存与 LLM 并发。 */
    public static final String KEY_AGENT_CHAT_MAX_CONCURRENT_CHATS = "agent.chat.max-concurrent-chats";
    public static final int DEFAULT_AGENT_CHAT_MAX_CONCURRENT_CHATS = 20;

    /** 本体智能体 Hermes 进程池 bridge 空闲回收秒数（默认 600 = 10 分钟）。
     *  bridge 空闲（未被占用）超过该值后由 agent 后台周期回收，释放持久化 AIAgent 子进程；
     *  卡死/熔断（如「Provider has been unresponsive」）的 bridge 也因此更快被重建，
     *  避免后续会话复用熔断状态。 */
    public static final String KEY_AGENT_CHAT_MAX_IDLE_SECONDS = "agent.chat.max-idle-seconds";
    public static final int DEFAULT_AGENT_CHAT_MAX_IDLE_SECONDS = 600;

    /** 本体智能体 Hermes 熔断（stale-giveup）后的冷却重试秒数（默认 60 = 1 分钟）。
     *  供应商连续无响应触发熔断后，回收 bridge 并冷却该秒数；冷却期内新对话先提示等待，
     *  冷却结束后自动走全新进程真实重试，避免供应商未恢复就被立刻重连打爆。 */
    public static final String KEY_AGENT_CHAT_STALE_GIVEUP_COOLDOWN_SECONDS = "agent.chat.stale-giveup-cooldown-seconds";
    public static final int DEFAULT_AGENT_CHAT_STALE_GIVEUP_COOLDOWN_SECONDS = 60;

    /** 本体智能体 Hermes 熔断前连续无响应次数（默认 1）。
     *  Hermes 单次无响应判定超时约 180s（HERMES_STREAM_STALE_TIMEOUT），连续该次数无响应即熔断；
     *  默认 1 = 约 180s 后熔断（Hermes 原始默认 5 = 约 15 分钟，太长，故平台默认压到 1）。 */
    public static final String KEY_AGENT_CHAT_STALE_GIVEUP_ATTEMPTS = "agent.chat.stale-giveup-attempts";
    public static final int DEFAULT_AGENT_CHAT_STALE_GIVEUP_ATTEMPTS = 1;

    /** 本体智能体 Hermes 单次对话/技能执行超时（秒，默认 3600 = 60 分钟） */
    public static final String KEY_AGENT_CHAT_HERMES_TIMEOUT_SECONDS = "agent.chat.hermes-timeout-seconds";
    public static final int DEFAULT_AGENT_CHAT_HERMES_TIMEOUT_SECONDS = 3600;

    /** 本体智能体 Hermes「思考→调工具→观察」反思执行循环的最大迭代轮数（默认 30） */
    public static final String KEY_AGENT_CHAT_MAX_ITERATIONS = "agent.chat.max-iterations";
    public static final int DEFAULT_AGENT_CHAT_MAX_ITERATIONS = 30;

    /** 本体智能体 Hermes 模型未显式配置思考强度时的默认档位（low/medium/high/max；空串=跟随模型默认）。默认 low。 */
    public static final String KEY_AGENT_CHAT_DEFAULT_REASONING_EFFORT = "agent.chat.default-reasoning-effort";
    public static final String DEFAULT_AGENT_CHAT_DEFAULT_REASONING_EFFORT = "low";

    /** 本体智能体 Hermes 启用工具集（逗号分隔，勾选=启用；可选全集 25 项，未勾选即禁用）。
     *  与前端「系统配置参数 → Hermes 工具集」多选对齐；file/memory/skills/clarify/todo
     *  这 5 个核心工具集始终开启、不在可选全集内。值 none 表示空启用集（= 25 项全禁用）。 */
    public static final String KEY_AGENT_HERMES_ENABLED_TOOLSETS = "agent.hermes.enabled-toolsets";
    public static final String KEY_AGENT_DOTS_ENABLED_TOOLSETS = "agent.dots.enabled-toolsets";
    public static final String DEFAULT_AGENT_HERMES_ENABLED_TOOLSETS = "terminal,code_execution,x_search";
    public static final String DEFAULT_AGENT_DOTS_ENABLED_TOOLSETS = "terminal,code_execution,x_search";

    /** 本体智能体 Hermes 禁用默认技能（逗号分隔的「禁用」名单）。哨兵 all=全部禁用（默认），
     *  none=全部启用，其余为显式禁用名单（取消勾选=禁用）。与 Hermes config.yaml 的 skills.disabled
     *  对齐，agent 每次对话前把该值写入 skills.disabled，Hermes 技能发现据此过滤（按 SKILL.md
     *  frontmatter 的 name 匹配）。ontomind-kb（内置 MCP 知识库技能）与 MCP 工具、用户自建技能
     *  不在可选全集内，始终开启、不可禁用；可选全集是动态的，all 由 agent 运行时展开为当前扫描
     *  到的全部默认技能名。 */
    public static final String KEY_AGENT_HERMES_DISABLED_SKILLS = "agent.hermes.disabled-skills";
    public static final String DEFAULT_AGENT_HERMES_DISABLED_SKILLS = "all";
    public static final String DISABLED_SKILLS_ALL_SENTINEL = "all";
    public static final String DISABLED_SKILLS_NONE_SENTINEL = "none";

    /** 本体智能体结果缓存开关：同「技能+问题」在短 TTL 内复用上次回答，跳过 LLM 推理+工具执行。默认开启。 */
    public static final String KEY_AGENT_CHAT_RESULT_CACHE_ENABLED = "agent.chat.result-cache-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_RESULT_CACHE_ENABLED = true;

    /** 本体智能体结果缓存命中窗口（秒，默认 300 = 5 分钟）。窗口内同请求直接返回上次回答。 */
    public static final String KEY_AGENT_CHAT_RESULT_CACHE_TTL_SECONDS = "agent.chat.result-cache-ttl-seconds";
    public static final int DEFAULT_AGENT_CHAT_RESULT_CACHE_TTL_SECONDS = 300;

    /** 本体智能体结果缓存屏蔽名单（逗号分隔技能名子串），命中则每次真跑不缓存。默认空=不屏蔽。 */
    public static final String KEY_AGENT_CHAT_RESULT_CACHE_BLOCKED_SKILLS = "agent.chat.result-cache-blocked-skills";
    public static final String DEFAULT_AGENT_CHAT_RESULT_CACHE_BLOCKED_SKILLS = "";

    /** 本体智能体只读工具结果缓存开关（read_file/search_files/Doris execute_query 等）。默认开启。 */
    public static final String KEY_AGENT_CHAT_TOOL_MEMOIZATION_ENABLED = "agent.chat.tool-memoization-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_ENABLED = true;

    /** 本体智能体只读工具结果缓存命中窗口（秒，默认 300）。 */
    public static final String KEY_AGENT_CHAT_TOOL_MEMOIZATION_TTL_SECONDS = "agent.chat.tool-memoization-ttl-seconds";
    public static final int DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_TTL_SECONDS = 300;

    /** 本体智能体查询外部数据源（Doris/MySQL 经 MCP 暴露）时明细查询默认 LIMIT 行数（默认 10000）。 */
    public static final String KEY_AGENT_CHAT_DATA_SOURCE_QUERY_LIMIT = "agent.chat.data-source-query-limit";
    public static final int DEFAULT_AGENT_CHAT_DATA_SOURCE_QUERY_LIMIT = 10000;

    /** 本体智能体查询本体实例库时，图谱多跳关联扩展的最大跳数（默认 5，最大 10）。
     *  跳数越大能串起越远的关联实体，但每跳多一次 SPARQL 查询，耗时与结果规模随之增大。 */
    public static final String KEY_AGENT_CHAT_GRAPH_MAX_HOPS = "agent.chat.graph-max-hops";
    public static final int DEFAULT_AGENT_CHAT_GRAPH_MAX_HOPS = 5;

    /** 本体智能体确定查询范围时，从种子类沿对象属性关系链展开相关类的 BFS 深度（默认 5，最大 10）。
     *  深度越大能纳入更远跳的关联类，但查询范围也随之扩大、耗时上升。 */
    public static final String KEY_AGENT_CHAT_GRAPH_CLASS_EXPAND_DEPTH = "agent.chat.graph-class-expand-depth";
    public static final int DEFAULT_AGENT_CHAT_GRAPH_CLASS_EXPAND_DEPTH = 5;

    /** 本体智能体是否允许在 chat 过程中直接访问数据库（Doris/MySQL）：默认 true（可直连），
     *  关闭后只能经 MCP 工具访问第三方数据库（禁止在脚本里直连数据库）。 */
    public static final String KEY_AGENT_CHAT_DIRECT_DB_ACCESS_ENABLED = "agent.chat.direct-db-access-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_DIRECT_DB_ACCESS_ENABLED = true;

    /** 会话级数据源作用域（范围化 token 白名单）的服务端登记 TTL（秒，默认 43200 = 12 小时）。
     *  每次对话轮次重新铸范围化 token 并刷新登记；登记态过期/删除后旧 token 对数据源访问
     *  fail-closed 为「禁止任何数据源」。 */
    public static final String KEY_AGENT_CHAT_SESSION_SCOPE_TTL_SECONDS = "agent.chat.session-scope-ttl-seconds";
    public static final int DEFAULT_AGENT_CHAT_SESSION_SCOPE_TTL_SECONDS = 43200;

    /** 本体智能体只读工具结果缓存单条大小上限（字符数，默认 50000）。超过则不缓存，防止 Doris 大明细
     *  查询（如 LIMIT 10000 的 SELECT *）把几 MB 字符串塞进进程内缓存、撑爆内存。 */
    public static final String KEY_AGENT_CHAT_TOOL_MEMOIZATION_MAX_RESULT_CHARS = "agent.chat.tool-memoization-max-result-chars";
    public static final int DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_MAX_RESULT_CHARS = 50000;

    /** 本体智能体工具事件/决策审计/trace 里工具入参·结果、最终回答的截断上限（字符数，默认 50000）。
     *  决定决策审计「中间结果」与「查看流程」trace 详情能展示多长；超过仍截断，防几 MB 工具输出撑爆 JSON。 */
    public static final String KEY_AGENT_CHAT_TOOL_TRACE_MAX_CHARS = "agent.chat.tool-trace-max-chars";
    public static final int DEFAULT_AGENT_CHAT_TOOL_TRACE_MAX_CHARS = 50000;

    /** 本体智能体返回给模型的单条工具结果字符上限（默认 12000）。超过时完整结果落盘、模型仅收到头部+文件指针，
     *  避免大表/大 SPARQL dump 每轮重发撑大上下文拖慢单轮 LLM。 */
    public static final String KEY_AGENT_CHAT_TOOL_RESULT_MAX_CHARS = "agent.chat.tool-result-max-chars";
    public static final int DEFAULT_AGENT_CHAT_TOOL_RESULT_MAX_CHARS = 12000;

    /** Dots（主动值守 watch + 交互式建模 modeling）禁用默认技能，哨兵 all=全部禁用（默认）、none=全部启用，
     *  其余为显式禁用名单。与本体智能体的 agent.hermes.disabled-skills 语义一致，但独立于本体智能体，
     *  键换成 agent.dots.*，供主动值守/交互式建模单独调节。 */
    public static final String KEY_AGENT_DOTS_DISABLED_SKILLS = "agent.dots.disabled-skills";
    public static final String DEFAULT_AGENT_DOTS_DISABLED_SKILLS = "all";

    /** Dots（主动值守 + 交互式建模）结果缓存开关：同「技能+问题」短 TTL 内复用上次回答。默认开启。 */
    public static final String KEY_AGENT_DOTS_RESULT_CACHE_ENABLED = "agent.dots.result-cache-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_RESULT_CACHE_ENABLED = true;

    /** Dots 结果缓存命中窗口（秒，默认 300 = 5 分钟）。 */
    public static final String KEY_AGENT_DOTS_RESULT_CACHE_TTL_SECONDS = "agent.dots.result-cache-ttl-seconds";
    public static final int DEFAULT_AGENT_DOTS_RESULT_CACHE_TTL_SECONDS = 300;

    /** Dots 结果缓存屏蔽名单（逗号分隔技能名子串），命中则每次真跑不缓存。默认空=不屏蔽。 */
    public static final String KEY_AGENT_DOTS_RESULT_CACHE_BLOCKED_SKILLS = "agent.dots.result-cache-blocked-skills";
    public static final String DEFAULT_AGENT_DOTS_RESULT_CACHE_BLOCKED_SKILLS = "";

    /** Dots 只读工具结果缓存开关（read_file/search_files/Doris execute_query 等）。默认开启。 */
    public static final String KEY_AGENT_DOTS_TOOL_MEMOIZATION_ENABLED = "agent.dots.tool-memoization-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_ENABLED = true;

    /** Dots 只读工具结果缓存命中窗口（秒，默认 300）。 */
    public static final String KEY_AGENT_DOTS_TOOL_MEMOIZATION_TTL_SECONDS = "agent.dots.tool-memoization-ttl-seconds";
    public static final int DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_TTL_SECONDS = 300;

    /** Dots 查询外部数据源时明细查询默认 LIMIT 行数（默认 10000）。 */
    public static final String KEY_AGENT_DOTS_DATA_SOURCE_QUERY_LIMIT = "agent.dots.data-source-query-limit";
    public static final int DEFAULT_AGENT_DOTS_DATA_SOURCE_QUERY_LIMIT = 10000;

    /** Dots（主动值守 + 交互式建模）是否允许在交互中直接访问数据库（Doris/MySQL）：默认 true（可直连），
     *  关闭后只能经 MCP 工具访问第三方数据库（禁止在脚本里直连数据库）。 */
    public static final String KEY_AGENT_DOTS_DIRECT_DB_ACCESS_ENABLED = "agent.dots.direct-db-access-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_DIRECT_DB_ACCESS_ENABLED = true;

    /** Dots 只读工具结果缓存单条大小上限（字符数，默认 50000）。超过则不缓存。 */
    public static final String KEY_AGENT_DOTS_TOOL_MEMOIZATION_MAX_RESULT_CHARS = "agent.dots.tool-memoization-max-result-chars";
    public static final int DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_MAX_RESULT_CHARS = 50000;

    /** Dots（主动值守/建模）工具事件/决策审计/trace 截断上限（字符数，默认 50000）。 */
    public static final String KEY_AGENT_DOTS_TOOL_TRACE_MAX_CHARS = "agent.dots.tool-trace-max-chars";
    public static final int DEFAULT_AGENT_DOTS_TOOL_TRACE_MAX_CHARS = 50000;

    /** Dots 返回给模型的单条工具结果字符上限（默认 12000），语义同 agent.chat.tool-result-max-chars。 */
    public static final String KEY_AGENT_DOTS_TOOL_RESULT_MAX_CHARS = "agent.dots.tool-result-max-chars";
    public static final int DEFAULT_AGENT_DOTS_TOOL_RESULT_MAX_CHARS = 12000;
    private static final List<String> TOGGLEABLE_TOOLSETS = List.of(
            "bfl", "browser", "browser-cdp", "browser-use", "code_execution", "computer_use",
            "cronjob", "delegation", "desktop_ui", "discord", "discord_admin", "feishu_doc", "feishu_drive",
            "homeassistant", "image_gen", "kanban", "project", "session_search", "terminal",
            "tts", "video", "video_gen", "vision", "web", "x_search");
    private static final String ENABLED_TOOLSETS_EMPTY_SENTINEL = "none";

    /** 本体智能体 chat 多轮对话：带入上下文的最近轮数（user+assistant 各算一轮，默认 5） */
    public static final String KEY_AGENT_CHAT_MAX_TURNS = "agent.chat.memory.max-turns";
    public static final int DEFAULT_AGENT_CHAT_MAX_TURNS = 5;

    /** 本体智能体 chat 多轮对话：历史消息内容合计字符预算，超预算丢弃最老消息（默认 96000） */
    public static final String KEY_AGENT_CHAT_MAX_TOTAL_CHARS = "agent.chat.memory.max-total-chars";
    public static final int DEFAULT_AGENT_CHAT_MAX_TOTAL_CHARS = 96000;

    /** 本体智能体 chat 多轮对话：单条助手回答超过该长度即截断（默认 64000） */
    public static final String KEY_AGENT_CHAT_MAX_SINGLE_CHARS = "agent.chat.memory.max-single-chars";
    public static final int DEFAULT_AGENT_CHAT_MAX_SINGLE_CHARS = 64000;

    /** 本体智能体 chat 多轮对话：滚动摘要开关（把超过最近 max_turns 轮的旧消息折叠成摘要注入，默认开启） */
    public static final String KEY_AGENT_CHAT_MEMORY_SUMMARY_ENABLED = "agent.chat.memory.summary-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_MEMORY_SUMMARY_ENABLED = true;

    /** 本体智能体 chat 多轮对话：滚动摘要文本上限（合并时截断，默认 2000 字） */
    public static final String KEY_AGENT_CHAT_MEMORY_SUMMARY_MAX_CHARS = "agent.chat.memory.summary-max-chars";
    public static final int DEFAULT_AGENT_CHAT_MEMORY_SUMMARY_MAX_CHARS = 2000;

    /** 本体智能体 chat 多轮对话：对话事实萃取开关（每轮结束后抽取结构化事实，默认开启） */
    public static final String KEY_AGENT_CHAT_MEMORY_FACTS_ENABLED = "agent.chat.memory.facts-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_MEMORY_FACTS_ENABLED = true;

    /** 本体智能体 chat 多轮对话：用户行为画像开关（累计常用本体/输出偏好/追问习惯，默认开启） */
    public static final String KEY_AGENT_CHAT_MEMORY_PROFILE_ENABLED = "agent.chat.memory.profile-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_MEMORY_PROFILE_ENABLED = true;

    /** 本体智能体 chat 多轮对话：Redis 会话原始历史保留天数（默认 7） */
    public static final String KEY_AGENT_CHAT_REDIS_HISTORY_TTL_DAYS = "agent.chat.memory.redis-history-ttl-days";
    public static final int DEFAULT_AGENT_CHAT_REDIS_HISTORY_TTL_DAYS = 7;

    /** 本体智能体 chat 多轮对话：Redis 滚动摘要保留天数（默认 7，与原始历史同生命周期） */
    public static final String KEY_AGENT_CHAT_REDIS_SUMMARY_TTL_DAYS = "agent.chat.memory.redis-summary-ttl-days";
    public static final int DEFAULT_AGENT_CHAT_REDIS_SUMMARY_TTL_DAYS = 7;

    /** 本体智能体 chat 多轮对话：Redis 萃取事实保留天数（默认 30） */
    public static final String KEY_AGENT_CHAT_REDIS_FACTS_TTL_DAYS = "agent.chat.memory.redis-facts-ttl-days";
    public static final int DEFAULT_AGENT_CHAT_REDIS_FACTS_TTL_DAYS = 30;

    /** 本体智能体 chat 多轮对话：Redis 用户画像保留天数（默认 90） */
    public static final String KEY_AGENT_CHAT_REDIS_PROFILE_TTL_DAYS = "agent.chat.memory.redis-profile-ttl-days";
    public static final int DEFAULT_AGENT_CHAT_REDIS_PROFILE_TTL_DAYS = 90;

    /** 本体智能体 chat 长期记忆（episodic）：跨会话片段向量检索开关（默认开启） */
    public static final String KEY_AGENT_CHAT_MEMORY_EPISODIC_ENABLED = "agent.chat.memory.episodic-enabled";
    public static final boolean DEFAULT_AGENT_CHAT_MEMORY_EPISODIC_ENABLED = true;

    /** 本体智能体 chat 长期记忆（episodic）：向量检索召回片段条数（默认 5） */
    public static final String KEY_AGENT_CHAT_MEMORY_EPISODIC_TOP_K = "agent.chat.memory.episodic-top-k";
    public static final int DEFAULT_AGENT_CHAT_MEMORY_EPISODIC_TOP_K = 5;

    /** 本体智能体 chat 长期记忆（episodic）：embedding 模型名（复用模型供应商的 OpenAI 兼容 /embeddings；
     *  留空则自动识别模型管理中带 embedding 能力标签或名称含 embed/embedding 的活跃模型） */
    public static final String KEY_AGENT_CHAT_MEMORY_EMBEDDING_MODEL = "agent.chat.memory.embedding-model";
    public static final String DEFAULT_AGENT_CHAT_MEMORY_EMBEDDING_MODEL = "";

    /** 本体智能体 chat 长期记忆（episodic）：Redis 跨会话片段保留天数（默认 90） */
    public static final String KEY_AGENT_CHAT_REDIS_EPISODIC_TTL_DAYS = "agent.chat.memory.redis-episodic-ttl-days";
    public static final int DEFAULT_AGENT_CHAT_REDIS_EPISODIC_TTL_DAYS = 90;

    /** Dots 对话并发：主动值守 + 交互式建模合用的最大同时对话数（默认 20）。
     *  在共享 Hermes 进程池之上再限一层 Dots 并发，独立于 agent.chat.max-concurrent-chats。 */
    public static final String KEY_AGENT_DOTS_MAX_CONCURRENT_CHATS = "agent.dots.max-concurrent-chats";
    public static final int DEFAULT_AGENT_DOTS_MAX_CONCURRENT_CHATS = 20;

    /** Dots Hermes 单次对话执行超时（秒，默认 3600 = 60 分钟） */
    public static final String KEY_AGENT_DOTS_HERMES_TIMEOUT_SECONDS = "agent.dots.hermes-timeout-seconds";
    public static final int DEFAULT_AGENT_DOTS_HERMES_TIMEOUT_SECONDS = 3600;

    /** Dots Hermes「思考→调工具→观察」反思执行循环的最大迭代轮数（默认 30） */
    public static final String KEY_AGENT_DOTS_MAX_ITERATIONS = "agent.dots.max-iterations";
    public static final int DEFAULT_AGENT_DOTS_MAX_ITERATIONS = 30;

    /** Dots Hermes 模型未显式配置思考强度时的默认档位（low/medium/high/max；空串=跟随模型默认）。默认 low。 */
    public static final String KEY_AGENT_DOTS_DEFAULT_REASONING_EFFORT = "agent.dots.default-reasoning-effort";
    public static final String DEFAULT_AGENT_DOTS_DEFAULT_REASONING_EFFORT = "low";

    /** Dots 对话记忆：带入上下文的最近轮数（默认 5） */
    public static final String KEY_AGENT_DOTS_MAX_TURNS = "agent.dots.memory.max-turns";
    public static final int DEFAULT_AGENT_DOTS_MAX_TURNS = 5;

    /** Dots 对话记忆：历史消息内容合计字符预算（默认 96000） */
    public static final String KEY_AGENT_DOTS_MAX_TOTAL_CHARS = "agent.dots.memory.max-total-chars";
    public static final int DEFAULT_AGENT_DOTS_MAX_TOTAL_CHARS = 96000;

    /** Dots 对话记忆：单条助手回答截断上限（默认 64000） */
    public static final String KEY_AGENT_DOTS_MAX_SINGLE_CHARS = "agent.dots.memory.max-single-chars";
    public static final int DEFAULT_AGENT_DOTS_MAX_SINGLE_CHARS = 64000;

    /** Dots 对话记忆：滚动摘要开关（默认开启） */
    public static final String KEY_AGENT_DOTS_MEMORY_SUMMARY_ENABLED = "agent.dots.memory.summary-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_MEMORY_SUMMARY_ENABLED = true;

    /** Dots 对话记忆：滚动摘要文本上限（默认 2000） */
    public static final String KEY_AGENT_DOTS_MEMORY_SUMMARY_MAX_CHARS = "agent.dots.memory.summary-max-chars";
    public static final int DEFAULT_AGENT_DOTS_MEMORY_SUMMARY_MAX_CHARS = 2000;

    /** Dots 对话记忆：对话事实萃取开关（默认开启） */
    public static final String KEY_AGENT_DOTS_MEMORY_FACTS_ENABLED = "agent.dots.memory.facts-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_MEMORY_FACTS_ENABLED = true;

    /** Dots 对话记忆：用户行为画像开关（默认开启） */
    public static final String KEY_AGENT_DOTS_MEMORY_PROFILE_ENABLED = "agent.dots.memory.profile-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_MEMORY_PROFILE_ENABLED = true;

    /** Dots 对话记忆：Redis 会话原始历史保留天数（默认 7） */
    public static final String KEY_AGENT_DOTS_REDIS_HISTORY_TTL_DAYS = "agent.dots.memory.redis-history-ttl-days";
    public static final int DEFAULT_AGENT_DOTS_REDIS_HISTORY_TTL_DAYS = 7;

    /** Dots 对话记忆：Redis 滚动摘要保留天数（默认 7） */
    public static final String KEY_AGENT_DOTS_REDIS_SUMMARY_TTL_DAYS = "agent.dots.memory.redis-summary-ttl-days";
    public static final int DEFAULT_AGENT_DOTS_REDIS_SUMMARY_TTL_DAYS = 7;

    /** Dots 对话记忆：Redis 萃取事实保留天数（默认 30） */
    public static final String KEY_AGENT_DOTS_REDIS_FACTS_TTL_DAYS = "agent.dots.memory.redis-facts-ttl-days";
    public static final int DEFAULT_AGENT_DOTS_REDIS_FACTS_TTL_DAYS = 30;

    /** Dots 对话记忆：Redis 用户画像保留天数（默认 90） */
    public static final String KEY_AGENT_DOTS_REDIS_PROFILE_TTL_DAYS = "agent.dots.memory.redis-profile-ttl-days";
    public static final int DEFAULT_AGENT_DOTS_REDIS_PROFILE_TTL_DAYS = 90;

    /** Dots 对话记忆：长期记忆（episodic）开关（默认开启） */
    public static final String KEY_AGENT_DOTS_MEMORY_EPISODIC_ENABLED = "agent.dots.memory.episodic-enabled";
    public static final boolean DEFAULT_AGENT_DOTS_MEMORY_EPISODIC_ENABLED = true;

    /** Dots 对话记忆：长期记忆向量检索召回条数（默认 5） */
    public static final String KEY_AGENT_DOTS_MEMORY_EPISODIC_TOP_K = "agent.dots.memory.episodic-top-k";
    public static final int DEFAULT_AGENT_DOTS_MEMORY_EPISODIC_TOP_K = 5;

    /** Dots 对话记忆：embedding 模型名（默认留空自动识别） */
    public static final String KEY_AGENT_DOTS_MEMORY_EMBEDDING_MODEL = "agent.dots.memory.embedding-model";
    public static final String DEFAULT_AGENT_DOTS_MEMORY_EMBEDDING_MODEL = "";

    /** Dots 对话记忆：Redis 跨会话片段保留天数（默认 90） */
    public static final String KEY_AGENT_DOTS_REDIS_EPISODIC_TTL_DAYS = "agent.dots.memory.redis-episodic-ttl-days";
    public static final int DEFAULT_AGENT_DOTS_REDIS_EPISODIC_TTL_DAYS = 90;

    /** TDB2 流式写入每批提交的三元组数（覆盖写旧图的分批删除与流式加载共用，默认 1000000） */
    public static final String KEY_TDB2_WRITE_BATCH_SIZE = "tdb2.write.batch-size";
    public static final int DEFAULT_TDB2_WRITE_BATCH_SIZE = 1_000_000;

    /** TDB2 批量装载（tdb2.tdbloader）开关：默认开启，档1/档3 装载统一走离线批量装载（排序+自底向上建索引）而非逐条流式写入 */
    public static final String KEY_TDB2_BULK_LOAD_ENABLED = "tdb2.bulk-load.enabled";
    public static final boolean DEFAULT_TDB2_BULK_LOAD_ENABLED = true;

    /** TDB2 批量装载（tdb2.tdbloader）单次总超时（分钟，默认 720 = 12 小时）。
     *  157M 三元组量级 Data+Index 两阶段全程可超 6h，Index 阶段尾部建 BTree 索引越建越慢，6h 会被误杀。 */
    public static final String KEY_TDB2_BULK_LOAD_TIMEOUT_MINUTES = "tdb2.bulk-load.timeout-minutes";
    public static final int DEFAULT_TDB2_BULK_LOAD_TIMEOUT_MINUTES = 720;

    /** TDB2 批量装载（tdb2.tdbloader）输出停滞阈值（分钟，默认 60）：超过该时长无任何 stdout 输出即判为卡死强杀。
     *  心跳只判断子进程「活着」，无法区分「慢但仍在推进」与「真卡死」，故用 last-output 时间做二次判据。 */
    public static final String KEY_TDB2_BULK_LOAD_STALL_TIMEOUT_MINUTES = "tdb2.bulk-load.stall-timeout-minutes";
    public static final int DEFAULT_TDB2_BULK_LOAD_STALL_TIMEOUT_MINUTES = 60;

    /** TDB2 批量装载（tdb2.tdbloader）装载器类型：auto/basic/phased/sequential/parallel/light，默认 auto。
     *  auto 先判断内存：本次子进程堆能装下 basic 的内存排序（≈146 B/三元组，235M≈32G）时选 basic（最快，顺序建索引），
     *  否则再探测磁盘随机写能力，慢盘选 phased、快盘选 parallel（探测失败回退 phased）；
     *  basic：内存排序后顺序建索引，不受随机写 IOPS 拖累，但吃堆（不足会 OOM）；
     *  phased（Jena 默认）：回放阶段一次一棵树、独占块缓存与盘 IOPS，慢盘更稳；
     *  parallel：无回放，但三棵树并发抢同一块盘 IOPS，慢盘（~8K IOPS）散列索引退化更狠（235M 实测掉到 ~2K/s）。 */
    public static final String KEY_TDB2_BULK_LOAD_LOADER = "tdb2.bulk-load.loader";
    public static final String DEFAULT_TDB2_BULK_LOAD_LOADER = "auto";

    /** TDB2 批量装载（tdb2.tdbloader）子进程最大堆（GB，默认 0 = 自动推导：取「容器上限 × 3/4 − 2G」与
     *  「MemAvailable − 预留」的较小者，clamp [2,48]；容器 limit 大于宿主机物理内存时以前者为准会把整机打满）：
     *  以 -Xmx 追加在 bullload.jvm-args 之后（jvm-args 不再写死 -Xmx），对任意装载器生效；>0 = 单次堆上限，
     *  <b>不是预算来源</b>：实际授予 = min(本值, 容器 cgroup 单进程安全堆, 节点预算 − 生成预留 − 小任务车道预留)，
     *  并发时仍受 node-budget-gb 与节点内存预算约束；要让 48G 真正可用须同时设置 node-budget-gb。
     *  parallel 并发构建与 basic 内存排序都吃堆（不足 OOM），basic 235M 三元组需 ~32GB；
     *  64G 机器想稳定跑 basic 优先设 node-budget-gb≈40（跳过 MemAvailable 推导）。 */
    public static final String KEY_TDB2_BULK_LOAD_HEAP_GB = "tdb2.bulk-load.heap-gb";
    public static final int DEFAULT_TDB2_BULK_LOAD_HEAP_GB = 0;

    /** TDB2 批量装载（tdb2.tdbloader）磁盘快慢盘探测阈值（等效 IOPS，默认 15000）：auto 模式下探测值低于此判慢盘选 phased、高于判快盘选 parallel。
     *  本探测口径带 fsync（非 fio 的 O_DIRECT），数值偏小；调低更偏向 parallel、调高更偏向 phased。 */
    public static final String KEY_TDB2_BULK_LOAD_IOPS_THRESHOLD = "tdb2.bulk-load.iops-threshold";
    public static final int DEFAULT_TDB2_BULK_LOAD_IOPS_THRESHOLD = 15000;

    /** 批量装载期间 server 容器写 IOPS 限流占比（0.1~1.0，默认 0.7）。
     *  仅由宿主机脚本 docker/io-throttle.sh 通过内部接口 /api/v1/system-configs/tdb2/bulk-load 读取：
     *  写 IOPS 上限 = 磁盘写 IOPS（声明或现场采样）× 本比例；装载期间给 Docker create / Postgres / MinIO
     *  留出 IOPS，避免宿主 I/O 被打满时 Notebook spawn 的 docker create 卡超 60s 留下同名孤儿容器。
     *  该接口对本机内部直连（无 X-Real-IP）注入 OPERATOR，免 JWT。 */
    public static final String KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO = "tdb2.bulk-load.io-throttle-ratio";
    public static final double DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO = 0.7;

    /** 无 Notebook 用户容器运行时的写 IOPS 限流占比（0.1~1.0，默认 0.9）。
     *  由 io-throttle.sh watch 动态判断：没有 jupyter-* 容器时用本值（装载可占 90%），
     *  有用户容器时回落到 io-throttle-ratio（默认 0.7），给 docker create/容器启动留余量。
     *  不设 1.0：装载占满 100% 时 docker create 会被拖过 60s，再次产生同名孤儿容器。 */
    public static final String KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE = "tdb2.bulk-load.io-throttle-ratio-idle";
    public static final double DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE = 0.9;

    /** TDB2 批量装载节点级并发上限（默认 2）：不同租户可并行装载；同租户始终串行（TDB2 单写者 + tdb.lock）。
     *  并发槽按「大任务车道 1 个 + 小任务车道 max-concurrent−1 个」分配，避免多个大堆子进程把整机内存打穿。 */
    public static final String KEY_TDB2_BULK_LOAD_MAX_CONCURRENT = "tdb2.bulk-load.max-concurrent";
    public static final int DEFAULT_TDB2_BULK_LOAD_MAX_CONCURRENT = 2;

    /** TDB2 批量装载「小任务车道」的堆上限（GB，默认 4）：估算 basic 需要堆 ≤ 本值的装载走小任务车道，
     *  与大任务并行、互不抢满内存；大装载拿剩余预算但不能挤占该上限以下的空间。 */
    public static final String KEY_TDB2_BULK_LOAD_SMALL_JOB_HEAP_GB = "tdb2.bulk-load.small-job-heap-gb";
    public static final int DEFAULT_TDB2_BULK_LOAD_SMALL_JOB_HEAP_GB = 4;

    /** TDB2 批量装载节点级堆预算（GB，默认 0=自动）：本节点所有并发装载器子进程可用的堆总量。
     *  >0 时直接使用该值（不再按 MemAvailable 推导），用于在专用大内存机器上把内存尽量分给装载（如 64G 机器设 40~48）。
     *  设置前须确保「节点预算 + 主进程实际/最大堆 + 其它容器」不超过物理内存。 */
    public static final String KEY_TDB2_BULK_LOAD_NODE_BUDGET_GB = "tdb2.bulk-load.node-budget-gb";
    public static final int DEFAULT_TDB2_BULK_LOAD_NODE_BUDGET_GB = 0;

    /** TDB2 批量装载自动预算时「预留给主进程增长 + OS」的内存（GB，默认 0=自动：主进程最大堆 + max(3G, 容器上限×12.5%)）。
     *  小内存/专用机器可显式调小（如 64G 机器设 8~10）以把剩余内存尽量分给装载器。 */
    public static final String KEY_TDB2_BULK_LOAD_MEMORY_RESERVE_GB = "tdb2.bulk-load.memory-reserve-gb";
    public static final int DEFAULT_TDB2_BULK_LOAD_MEMORY_RESERVE_GB = 0;

    /** 显式 `node-budget-gb` 时，从节点装载预算中扣除「并发生成/compact 预留」的堆（GB）。
     *  默认 0=自动=max(3G, 容器上限×12.5%)（与自动推导口径一致，约等于一个 RMLMapper 子进程堆）；
     *  装载期间若有生成任务并发（或 compact），它们不会被装载器抢光内存。
     *  `pipeline.rmlmapper.concurrency>1` 或显式调大 RML 子进程堆时，应显式设置本项（如 2×RML 堆）。
     *  注意：自动预算路径已内置同一口径的预留，本项只作用于 node-budget-gb。 */
    public static final String KEY_TDB2_BULK_LOAD_GEN_RESERVE_GB = "tdb2.bulk-load.gen-reserve-gb";
    public static final int DEFAULT_TDB2_BULK_LOAD_GEN_RESERVE_GB = 0;

    /** auto 选择 basic 时的经验堆占用（字节/三元组，默认 128）：235M ≈ 28G。
     *  Jena 官方经验约 146 B/三元组（235M≈32G）；调低会更积极选 basic（更快），但堆不足时会 OOM，
     *  由「basic OOM 自动回退 phased」兜底，代价是先失败一次再重跑。实际占用取决于唯一节点数/字面量长度，可按实测调。 */
    public static final String KEY_TDB2_BULK_LOAD_BASIC_BYTES_PER_TRIPLE = "tdb2.bulk-load.basic-bytes-per-triple";
    public static final int DEFAULT_TDB2_BULK_LOAD_BASIC_BYTES_PER_TRIPLE = 128;

    /** 容器日志告警保留天数（默认 30 天 = 1 个月，最多 1 个月），超期由扫描任务自动清理 */
    public static final String KEY_CONTAINER_ALERT_RETENTION_DAYS = "monitor.container-alert.retention-days";
    public static final int DEFAULT_CONTAINER_ALERT_RETENTION_DAYS = 30;

    /** 容器日志告警 AI 分析开关：关闭后扫描落库不再主动调用大模型生成 aiTitle/aiSummary/aiSuggestion（省 token），默认开 */
    public static final String KEY_CONTAINER_ALERT_AI_ANALYSIS_ENABLED = "monitor.container-alert.ai-analysis-enabled";
    public static final boolean DEFAULT_CONTAINER_ALERT_AI_ANALYSIS_ENABLED = true;

    /** 聊天会话历史自动清理保留天数（默认 30，ChatSessionCleanupScheduler 每天扫描删除超期会话及消息） */
    public static final String KEY_CHAT_SESSION_RETENTION_DAYS = "chat.session.retention-days";
    public static final int DEFAULT_CHAT_SESSION_RETENTION_DAYS = 30;

    /** 日程任务输出历史（hermes_schedule 会话消息）自动清理保留天数（默认 30），超期消息按条清理，保留会话与日程本身 */
    public static final String KEY_AGENT_SCHEDULE_OUTPUT_RETENTION_DAYS = "agent.schedule.output-retention-days";
    public static final int DEFAULT_AGENT_SCHEDULE_OUTPUT_RETENTION_DAYS = 30;

    /** 数据加载记录（tm_data_import_job）自动清理保留天数（默认 30），每天凌晨定时删除超期记录，不影响已导入的物理表 */
    public static final String KEY_DATA_IMPORT_HISTORY_RETENTION_DAYS = "data.import.history-retention-days";
    public static final int DEFAULT_DATA_IMPORT_HISTORY_RETENTION_DAYS = 30;

    /** TDB2 定时压缩整理（compact）开关：默认开启，按 schedule-time 每天自动回收死三元组，管理员可关闭 */
    public static final String KEY_TDB2_COMPACT_ENABLED = "tdb2.compact.enabled";
    public static final boolean DEFAULT_TDB2_COMPACT_ENABLED = true;

    /** TDB2 定时压缩整理执行时间（HH:mm 24 小时制，逗号分隔可配多个时间点，默认凌晨 3 点低峰执行） */
    public static final String KEY_TDB2_COMPACT_SCHEDULE_TIME = "tdb2.compact.schedule-time";
    public static final String DEFAULT_TDB2_COMPACT_SCHEDULE_TIME = "03:00";

    /** TDB2 压缩运行中磁盘看门狗安全下限（GiB，默认 5）：压缩期间可用空间跌破此值强杀子进程中止，
     *  防止峰值叠加并发写入把盘写满到 100%。单位 GiB（5 GiB = 5368709120 字节超出 int 范围，故存整数 GiB）。 */
    public static final String KEY_TDB2_COMPACT_MIDFLIGHT_FREE_SPACE_FLOOR_GIB = "tdb2.compact.midflight-free-space-floor-gib";
    public static final int DEFAULT_TDB2_COMPACT_MIDFLIGHT_FREE_SPACE_FLOOR_GIB = 5;

    /** compact 因「批量装载 / 推理物化在途」跳过后的补跑间隔（分钟，默认 30）：
     *  装载/推理常持续几十分钟到数小时，跳过时不再作废当天，而是延迟重试。 */
    public static final String KEY_TDB2_COMPACT_RETRY_DELAY_MINUTES = "tdb2.compact.retry-delay-minutes";
    public static final int DEFAULT_TDB2_COMPACT_RETRY_DELAY_MINUTES = 30;

    /** compact 单次计划窗口内最多补跑次数（默认 8）：30 分钟 × 8 ≈ 4 小时；超过则等下一次定时触发。 */
    public static final String KEY_TDB2_COMPACT_RETRY_MAX_ATTEMPTS = "tdb2.compact.retry-max-attempts";
    public static final int DEFAULT_TDB2_COMPACT_RETRY_MAX_ATTEMPTS = 8;

    /** 后台删旧图是否在批量/流式装载期间暂停（默认 false）。
     *  false=利用「NT 生成」窗口并行删旧图：略抢磁盘 IOPS、本次装载稍慢，但能减少下一轮 tdbloader 的整库索引量；
     *  true=装载全程不删（含 NT 生成），单次装载 IO 干扰最小，但清理积压更慢、下一轮索引量可能更大。
     *  注意：tdbloader 窗口租户被 suspend，本进程无论开关如何都无法删除，删除只会在 NT 生成窗口或装载结束后执行。 */
    public static final String KEY_TDB2_DELETE_PAUSE_DURING_LOAD = "tdb2.delete.pause-during-load";
    public static final boolean DEFAULT_TDB2_DELETE_PAUSE_DURING_LOAD = false;

    /** Pellet/SWRL 推理物化的模型规模上限（三元组数），缺省 3000000。超过则改走 SWRL 规则相关投影的增量路径。 */
    public static final String KEY_REASONING_MAX_MATERIALIZE_TRIPLES = "reasoning.max-materialize-triples";
    public static final int DEFAULT_REASONING_MAX_MATERIALIZE_TRIPLES = 3_000_000;

    /** 增量推理投影中跨主语对象属性链的最大扩展跳数（缺省 2）。
     *  0=只投目标实例不扩展邻居；1=覆盖 ?x p ?y 且读 ?y 数据的一跳 join；2=覆盖两跳链（如 ?s 档案 ?a 记录 ?c），以此类推。
     *  缺省 2 是因为典型诊断类规则常见「主体→档案→用户/事件」两跳链，缺省 1 会静默漏投第二跳实例导致规则不触发。
     *  每多一跳会多一次全库流式扫描，跳数过大对 1.5 亿级库会很慢，故上限 5。 */
    public static final String KEY_REASONING_MAX_PROJECTION_HOPS = "reasoning.max-projection-hops";
    public static final int DEFAULT_REASONING_MAX_PROJECTION_HOPS = 2;

    /** OxiRS 前向链单条规则中间绑定数上限（缺省 10000000）。
     *  超过即跳过该规则防止笛卡尔积 OOM；正常大聚合规则被误跳过时可后台调大。
     *  注意：自连接规则（同类型绑定多变量）应判 BC 惰性求值，而非放大此值。 */
    public static final String KEY_OXIRS_MAX_BINDINGS_PER_RULE = "reasoning.oxirs-max-bindings-per-rule";
    public static final int DEFAULT_OXIRS_MAX_BINDINGS_PER_RULE = 10_000_000;

    /** OxiRS 单批三元组上限（缺省 3000000）。与 OxiRS 端 OXIRS_MAX_BASE_TRIPLES 配套，运行时修改即时生效；
     *  单图串行推理可正常处理数百万条，若遇到 OxiRS 单次超时可调小（超时也会自动拆半重试一次）。 */
    public static final String KEY_OXIRS_BATCH_MAX_TRIPLES = "oxirs.batch.max-triples-per-batch";
    public static final int DEFAULT_OXIRS_BATCH_MAX_TRIPLES = 3_000_000;

    /** OxiRS 单请求字节预算（缺省 1073741824 = 1GB）。实际有效预算 = min(本值, frame - max(8MB, frame/8))。 */
    public static final String KEY_OXIRS_BATCH_MAX_BLOCK_BYTES = "oxirs.batch.max-block-bytes";
    public static final int DEFAULT_OXIRS_BATCH_MAX_BLOCK_BYTES = 1_073_741_824;

    /** OxiRS 前向链单次 gRPC 请求超时（秒，缺省 900）。推理锁等待超时自动 ≥ 本值 + 120s。 */
    public static final String KEY_OXIRS_FC_DEADLINE = "oxirs.fc.forward-chain-deadline-seconds";
    public static final int DEFAULT_OXIRS_FC_DEADLINE = 900;

    /** SWRL 日期分区：日期键谓词本地名匹配模式（逗号分隔，缺省 date,time）。 */
    public static final String KEY_REASONING_SWRL_DATE_KEY_PATTERNS = "reasoning.swrl.date-key-patterns";
    public static final String DEFAULT_REASONING_SWRL_DATE_KEY_PATTERNS = "date,time";

    /** SWRL 日期分区：额外显式日期键属性（逗号分隔 URI/本地名，缺省空）。 */
    public static final String KEY_REASONING_SWRL_DATE_KEY_PROPERTIES = "reasoning.swrl.date-key-properties";
    public static final String DEFAULT_REASONING_SWRL_DATE_KEY_PROPERTIES = "";

    /** SWRL 日期分区：块边界重叠天数（缺省 1）。 */
    public static final String KEY_REASONING_SWRL_DATE_BLOCK_OVERLAP_DAYS = "reasoning.swrl.date-block-overlap-days";
    public static final int DEFAULT_REASONING_SWRL_DATE_BLOCK_OVERLAP_DAYS = 1;

    /** SWRL 日期分区：规则窗口自动探测上限（天，缺省 31）。 */
    public static final String KEY_REASONING_SWRL_MAX_OVERLAP_DAYS = "reasoning.swrl.max-overlap-days";
    public static final int DEFAULT_REASONING_SWRL_MAX_OVERLAP_DAYS = 31;

    /** SWRL 日期分区：同一多日期主体最多复制天数（缺省 31）。 */
    public static final String KEY_REASONING_SWRL_MAX_DAYS_PER_SUBJECT = "reasoning.swrl.max-days-per-subject";
    public static final int DEFAULT_REASONING_SWRL_MAX_DAYS_PER_SUBJECT = 31;

    /** SWRL 日期分区：无日期主体本地上下文复制字节上限（缺省 4MB）。 */
    public static final String KEY_REASONING_SWRL_NO_DATE_CONTEXT_MAX_BYTES = "reasoning.swrl.no-date-context-max-bytes";
    public static final int DEFAULT_REASONING_SWRL_NO_DATE_CONTEXT_MAX_BYTES = 4_194_304;

    /** SWRL 日期分区：全局引用上下文复制字节上限（缺省 8MB）。 */
    public static final String KEY_REASONING_SWRL_GLOBAL_CONTEXT_MAX_BYTES = "reasoning.swrl.global-context-max-bytes";
    public static final int DEFAULT_REASONING_SWRL_GLOBAL_CONTEXT_MAX_BYTES = 8_388_608;

    /** SWRL 日期分区：维表上下文类判定阈值（实例数，缺省 2000）；0=关闭该优化。 */
    public static final String KEY_REASONING_SWRL_DIMENSION_CLASS_MAX_INSTANCES =
            "reasoning.swrl.dimension-class-max-instances";
    public static final int DEFAULT_REASONING_SWRL_DIMENSION_CLASS_MAX_INSTANCES = 2_000;

    /** SWRL 日期分区：维表上下文复制预算（字节，缺省 32MB）。 */
    public static final String KEY_REASONING_SWRL_DIMENSION_CONTEXT_MAX_BYTES =
            "reasoning.swrl.dimension-context-max-bytes";
    public static final int DEFAULT_REASONING_SWRL_DIMENSION_CONTEXT_MAX_BYTES = 33_554_432;

    /** SWRL 日期分区：聚合目标类主体是否排除跨天/逐块复制（缺省 true）。 */
    public static final String KEY_REASONING_SWRL_EXCLUDE_AGGREGATE_SUBJECTS =
            "reasoning.swrl.exclude-aggregate-subjects-from-date-replication";
    public static final boolean DEFAULT_REASONING_SWRL_EXCLUDE_AGGREGATE_SUBJECTS = true;

    /** OxiRS 前向链迭代上限（缺省 10）。实际 max_iter = max(本配置, FC 规则依赖 DAG 最长链深度)，
     *  链式依赖（r1 后件属性被 r2 前件消费）深度超过配置时自动抬升，避免欠推导。
     *  设 10 而非 3：OxiRS 到 fixpoint 自动提前收敛（step 返回 0 新事实即 break），收敛库多留余量不增加轮次，
     *  却能兜住依赖图看不见的链（靠数据值/自引用串联，图只按属性名建边、算不出真实深度），避免静默欠推导。 */
    public static final String KEY_SWRL_MAX_ITERATIONS = "reasoning.swrl-max-iterations";
    public static final int DEFAULT_SWRL_MAX_ITERATIONS = 10;

    /** SWRL 推理写回需保留多值结果的数据属性清单（逗号分隔属性 IRI 或短名，缺省空=关闭该特性）。
     *  命中该清单的数据属性跳过「同 S+P 去重坍缩（数值留最大 / 字符串留最高规则优先级）+ step0 默认 0 注入 + 写回只写单值」，
     *  保留 SWRL 规则在实例化/推理过程中推导出的全部值（如一个主体的多个标签、多个关联设备、多个诊断结论等）。
     *  留空即维持单值语义（现状）；需多值时后台填入属性 IRI（完整或短名均可，短名取 # 或 / 之后的部分）。 */
    public static final String KEY_SWRL_MULTI_VALUED_PROPERTIES = "reasoning.swrl-multi-valued-properties";
    public static final String DEFAULT_SWRL_MULTI_VALUED_PROPERTIES = "";

    /** TDB2 覆盖加载时打印 TTL 内部重复三元组样例（用于定位 RML 映射冗余 vs 源数据重复）。
     *  默认关闭：开启后覆盖模式每次 add 前多一次索引探针（contains），百万级加载会有 ~10-20% 额外耗时，仅排查时打开。 */
    public static final String KEY_TDB2_LOG_DUPLICATES = "tdb2.load.log-duplicates";
    public static final boolean DEFAULT_TDB2_LOG_DUPLICATES = false;

    /** TDB2 时间字面量统一时区：无时区的 xsd:dateTime / xsd:dateTimeStamp 是否补 +08:00（北京时间）。
     *  默认关闭（不加时区）：datetime 以「无时区」裸存，实例化/规则/查询口径统一为 naive，
     *  规避「实例化补了时区、规则推导没补 → 字面量字符串不相等 → SWRL 匹配失败」的口径漂移。
     *  如需显式北京时间，后台打开此开关即可全局补 +08:00（加载/推理写回/OWL 导入三处联动）。
     *  注意：只影响之后新加载/写回的数据；存量已带 +08:00 的旧数据需重新加载实例才会按新口径覆盖。 */
    public static final String KEY_TDB2_DATETIME_APPEND_BEIJING_OFFSET = "tdb2.datetime.append-beijing-offset";
    public static final boolean DEFAULT_TDB2_DATETIME_APPEND_BEIJING_OFFSET = false;

    /** Redis 持久化：AOF 开关（默认开启，关闭后仅靠 RDB 快照） */
    public static final String KEY_REDIS_PERSISTENCE_APPENDONLY = "redis.persistence.appendonly";
    public static final boolean DEFAULT_REDIS_PERSISTENCE_APPENDONLY = true;

    /** Redis 持久化：AOF 刷盘频率（always 每次写同步 / everysec 每秒同步 / no 交给操作系统），默认 everysec */
    public static final String KEY_REDIS_PERSISTENCE_APPENDFSYNC = "redis.persistence.appendfsync";
    public static final String DEFAULT_REDIS_PERSISTENCE_APPENDFSYNC = "everysec";

    /** Redis 持久化：RDB 快照触发点（"秒 写次数" 多组空格分隔），填 off 关闭快照，默认与 Redis 内置一致 */
    public static final String KEY_REDIS_PERSISTENCE_SAVE = "redis.persistence.save";
    public static final String DEFAULT_REDIS_PERSISTENCE_SAVE = "3600 1 300 100 60 10000";

    /** 本体提取后处理：数据属性 label 去重合并的同义后缀组（分号分隔组、组内逗号分隔，归一化到组内首个 token）。
     *  例「编号,编码」使「台区编号」「台区编码」归并为一条；「名称,名字」同理。
     *  代码默认值置空 = 留空关闭同义归一化；实际默认词表由 V135 迁移写入 tm_system_config。 */
    public static final String KEY_ONTOLOGY_MERGE_LABEL_SYNONYM_GROUPS = "ontology.merge.label-synonym-groups";
    public static final String DEFAULT_ONTOLOGY_MERGE_LABEL_SYNONYM_GROUPS = "";

    /** 本体提取后处理：数据属性 label 去重合并前要剥离的冗余限定后缀（逗号分隔）。
     *  例「全称」使「台区名称全称」归一化为「台区名称」。代码默认值置空 = 留空不剥离；
     *  实际默认词表由 V135 迁移写入 tm_system_config。 */
    public static final String KEY_ONTOLOGY_MERGE_LABEL_REDUNDANT_SUFFIXES = "ontology.merge.label-redundant-suffixes";
    public static final String DEFAULT_ONTOLOGY_MERGE_LABEL_REDUNDANT_SUFFIXES = "";

    /** ontomind-kb 内置 MCP 知识库工具开关（禁用名单，逗号分隔，全局统一——本体智能体与 Dots 共用）。
     *  空/none=全部启用（默认）；all=全部禁用；否则为被关闭的工具名清单。
     *  KB_TOOL_ALL 仅为展开 all 哨兵而维护，全集须与 McpToolService.TOOLS 保持一致（17 个）。 */
    public static final String KEY_MCP_KB_DISABLED_TOOLS = "mcp.kb.disabled-tools";
    public static final List<String> KB_TOOL_ALL = List.of(
            "sparql_query", "get_ontology_schema", "search_concepts", "describe_class", "get_class_hierarchy",
            "get_property_info", "list_ontologies", "get_individuals", "get_individual_details",
            "get_statistics", "entity_full_profile", "knowledge_update",
            "shacl_validate", "ontology_overview", "delete_swrl_rule", "datasource_query",
            "list_datasources");

    public List<SystemConfig> getAll() {
        return repository.findAll();
    }

    /** 读取字符串配置，缺失或为空时回退到 defaultValue */
    public String getString(String key, String defaultValue) {
        return repository.findById(key)
                .map(SystemConfig::getConfigValue)
                .filter(v -> v != null && !v.isBlank())
                .orElse(defaultValue);
    }

    /** 读取整型配置，缺失或解析失败时回退到 defaultValue */
    public int getInt(String key, int defaultValue) {
        String v = getString(key, null);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 读取小数配置，缺失或解析失败时回退到 defaultValue */
    public double getDouble(String key, double defaultValue) {
        String v = getString(key, null);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        try {
            double d = Double.parseDouble(v.trim());
            return Double.isFinite(d) ? d : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 读取布尔配置，缺失或非法时回退到 defaultValue */
    public boolean getBoolean(String key, boolean defaultValue) {
        String v = getString(key, null);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(v.trim());
    }

    /** 供 Notebook 容器（内部直连注入 OPERATOR）读取的 AI 对话运行参数 */
    public Map<String, Object> getNotebookChatConfig() {
        return Map.<String, Object>ofEntries(
                Map.entry("maxToolIterations",
                        getInt(KEY_NOTEBOOK_MAX_TOOL_ITERATIONS, DEFAULT_NOTEBOOK_MAX_TOOL_ITERATIONS)),
                Map.entry("osqlDefaultLimit",
                        getInt(KEY_NOTEBOOK_OSQL_DEFAULT_LIMIT, DEFAULT_NOTEBOOK_OSQL_DEFAULT_LIMIT)),
                Map.entry("osqlMaxLimit",
                        getInt(KEY_NOTEBOOK_OSQL_MAX_LIMIT, DEFAULT_NOTEBOOK_OSQL_MAX_LIMIT)),
                Map.entry("execOutputMaxChars",
                        getInt(KEY_NOTEBOOK_EXEC_OUTPUT_MAX_CHARS, DEFAULT_NOTEBOOK_EXEC_OUTPUT_MAX_CHARS)),
                Map.entry("toolOutputMaxChars",
                        getInt(KEY_NOTEBOOK_TOOL_OUTPUT_MAX_CHARS, DEFAULT_NOTEBOOK_TOOL_OUTPUT_MAX_CHARS)),
                Map.entry("displayOutputMaxChars",
                        getInt(KEY_NOTEBOOK_DISPLAY_OUTPUT_MAX_CHARS, DEFAULT_NOTEBOOK_DISPLAY_OUTPUT_MAX_CHARS)),
                Map.entry("maxCodeRetries",
                        getInt(KEY_NOTEBOOK_MAX_CODE_RETRIES, DEFAULT_NOTEBOOK_MAX_CODE_RETRIES)),
                Map.entry("kernelCacheTtlSeconds",
                        getInt(KEY_NOTEBOOK_KERNEL_CACHE_TTL, DEFAULT_NOTEBOOK_KERNEL_CACHE_TTL)),
                Map.entry("knownContextEnabled",
                        getBoolean(KEY_NOTEBOOK_KNOWN_CONTEXT_ENABLED, DEFAULT_NOTEBOOK_KNOWN_CONTEXT_ENABLED)),
                Map.entry("knownContextTtlSeconds",
                        getInt(KEY_NOTEBOOK_KNOWN_CONTEXT_TTL_SECONDS, DEFAULT_NOTEBOOK_KNOWN_CONTEXT_TTL_SECONDS)),
                Map.entry("knownContextMaxTables",
                        getInt(KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_TABLES, DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_TABLES)),
                Map.entry("knownContextMaxDomains",
                        getInt(KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_DOMAINS, DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_DOMAINS)),
                Map.entry("knownContextMaxChars",
                        getInt(KEY_NOTEBOOK_KNOWN_CONTEXT_MAX_CHARS, DEFAULT_NOTEBOOK_KNOWN_CONTEXT_MAX_CHARS))
        );
    }

    /** 供 JupyterHub pre_spawn_hook（内部直连注入 OPERATOR）读取的 spawn 参数 */
    public Map<String, Object> getNotebookSpawnConfig() {
        return Map.<String, Object>of(
                "memLimitGb",
                getInt(KEY_NOTEBOOK_MEM_LIMIT_GB, DEFAULT_NOTEBOOK_MEM_LIMIT_GB)
        );
    }

    /** 供宿主机 docker/io-throttle.sh（内部直连注入 OPERATOR）读取的批量装载写 IOPS 限流比例。
     *  active：存在 jupyter-* 用户容器时用；idle：无用户容器、装载可独占更多 IOPS 时用。 */
    public Map<String, Object> getTdb2BulkLoadIoSettings() {
        return Map.<String, Object>of(
                "ioThrottleRatio",
                getDouble(KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO, DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO),
                "ioThrottleRatioIdle",
                getDouble(KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE, DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE)
        );
    }

    /** 供本体智能体容器（内部直连注入 OPERATOR）读取的多轮对话记忆参数 */
    public Map<String, Object> getAgentChatMemoryConfig() {
        return Map.<String, Object>ofEntries(
                Map.entry("maxConcurrentChats", getInt(KEY_AGENT_CHAT_MAX_CONCURRENT_CHATS, DEFAULT_AGENT_CHAT_MAX_CONCURRENT_CHATS)),
                Map.entry("maxIdleSeconds", getInt(KEY_AGENT_CHAT_MAX_IDLE_SECONDS, DEFAULT_AGENT_CHAT_MAX_IDLE_SECONDS)),
                Map.entry("staleGiveupCooldownSeconds", getInt(KEY_AGENT_CHAT_STALE_GIVEUP_COOLDOWN_SECONDS, DEFAULT_AGENT_CHAT_STALE_GIVEUP_COOLDOWN_SECONDS)),
                Map.entry("staleGiveupAttempts", getInt(KEY_AGENT_CHAT_STALE_GIVEUP_ATTEMPTS, DEFAULT_AGENT_CHAT_STALE_GIVEUP_ATTEMPTS)),
                Map.entry("hermesTimeoutSeconds", getInt(KEY_AGENT_CHAT_HERMES_TIMEOUT_SECONDS, DEFAULT_AGENT_CHAT_HERMES_TIMEOUT_SECONDS)),
                Map.entry("maxIterations", getInt(KEY_AGENT_CHAT_MAX_ITERATIONS, DEFAULT_AGENT_CHAT_MAX_ITERATIONS)),
                Map.entry("defaultReasoningEffort", getString(KEY_AGENT_CHAT_DEFAULT_REASONING_EFFORT, DEFAULT_AGENT_CHAT_DEFAULT_REASONING_EFFORT)),
                Map.entry("maxTurns", getInt(KEY_AGENT_CHAT_MAX_TURNS, DEFAULT_AGENT_CHAT_MAX_TURNS)),
                Map.entry("maxTotalChars", getInt(KEY_AGENT_CHAT_MAX_TOTAL_CHARS, DEFAULT_AGENT_CHAT_MAX_TOTAL_CHARS)),
                Map.entry("maxSingleChars", getInt(KEY_AGENT_CHAT_MAX_SINGLE_CHARS, DEFAULT_AGENT_CHAT_MAX_SINGLE_CHARS)),
                Map.entry("summaryEnabled", getBoolean(KEY_AGENT_CHAT_MEMORY_SUMMARY_ENABLED, DEFAULT_AGENT_CHAT_MEMORY_SUMMARY_ENABLED)),
                Map.entry("summaryMaxChars", getInt(KEY_AGENT_CHAT_MEMORY_SUMMARY_MAX_CHARS, DEFAULT_AGENT_CHAT_MEMORY_SUMMARY_MAX_CHARS)),
                Map.entry("factsEnabled", getBoolean(KEY_AGENT_CHAT_MEMORY_FACTS_ENABLED, DEFAULT_AGENT_CHAT_MEMORY_FACTS_ENABLED)),
                Map.entry("profileEnabled", getBoolean(KEY_AGENT_CHAT_MEMORY_PROFILE_ENABLED, DEFAULT_AGENT_CHAT_MEMORY_PROFILE_ENABLED)),
                Map.entry("redisHistoryTtlDays", getInt(KEY_AGENT_CHAT_REDIS_HISTORY_TTL_DAYS, DEFAULT_AGENT_CHAT_REDIS_HISTORY_TTL_DAYS)),
                Map.entry("redisSummaryTtlDays", getInt(KEY_AGENT_CHAT_REDIS_SUMMARY_TTL_DAYS, DEFAULT_AGENT_CHAT_REDIS_SUMMARY_TTL_DAYS)),
                Map.entry("redisFactsTtlDays", getInt(KEY_AGENT_CHAT_REDIS_FACTS_TTL_DAYS, DEFAULT_AGENT_CHAT_REDIS_FACTS_TTL_DAYS)),
                Map.entry("redisProfileTtlDays", getInt(KEY_AGENT_CHAT_REDIS_PROFILE_TTL_DAYS, DEFAULT_AGENT_CHAT_REDIS_PROFILE_TTL_DAYS)),
                Map.entry("episodicEnabled", getBoolean(KEY_AGENT_CHAT_MEMORY_EPISODIC_ENABLED, DEFAULT_AGENT_CHAT_MEMORY_EPISODIC_ENABLED)),
                Map.entry("episodicTopK", getInt(KEY_AGENT_CHAT_MEMORY_EPISODIC_TOP_K, DEFAULT_AGENT_CHAT_MEMORY_EPISODIC_TOP_K)),
                Map.entry("embeddingModel", getString(KEY_AGENT_CHAT_MEMORY_EMBEDDING_MODEL, DEFAULT_AGENT_CHAT_MEMORY_EMBEDDING_MODEL)),
                Map.entry("redisEpisodicTtlDays", getInt(KEY_AGENT_CHAT_REDIS_EPISODIC_TTL_DAYS, DEFAULT_AGENT_CHAT_REDIS_EPISODIC_TTL_DAYS)),
                Map.entry("disabledToolsets", getDisabledToolsets(KEY_AGENT_HERMES_ENABLED_TOOLSETS, DEFAULT_AGENT_HERMES_ENABLED_TOOLSETS)),
                Map.entry("disabledSkills", getDisabledSkills(KEY_AGENT_HERMES_DISABLED_SKILLS, DEFAULT_AGENT_HERMES_DISABLED_SKILLS)),
                Map.entry("resultCacheEnabled", getBoolean(KEY_AGENT_CHAT_RESULT_CACHE_ENABLED, DEFAULT_AGENT_CHAT_RESULT_CACHE_ENABLED)),
                Map.entry("resultCacheTtlSeconds", getInt(KEY_AGENT_CHAT_RESULT_CACHE_TTL_SECONDS, DEFAULT_AGENT_CHAT_RESULT_CACHE_TTL_SECONDS)),
                Map.entry("resultCacheBlockedSkills", getString(KEY_AGENT_CHAT_RESULT_CACHE_BLOCKED_SKILLS, DEFAULT_AGENT_CHAT_RESULT_CACHE_BLOCKED_SKILLS)),
                Map.entry("toolMemoizationEnabled", getBoolean(KEY_AGENT_CHAT_TOOL_MEMOIZATION_ENABLED, DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_ENABLED)),
                Map.entry("toolMemoizationTtlSeconds", getInt(KEY_AGENT_CHAT_TOOL_MEMOIZATION_TTL_SECONDS, DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_TTL_SECONDS)),
                Map.entry("toolMemoizationMaxResultChars", getInt(KEY_AGENT_CHAT_TOOL_MEMOIZATION_MAX_RESULT_CHARS, DEFAULT_AGENT_CHAT_TOOL_MEMOIZATION_MAX_RESULT_CHARS)),
                Map.entry("toolTraceMaxChars", getInt(KEY_AGENT_CHAT_TOOL_TRACE_MAX_CHARS, DEFAULT_AGENT_CHAT_TOOL_TRACE_MAX_CHARS)),
                Map.entry("toolResultMaxChars", getInt(KEY_AGENT_CHAT_TOOL_RESULT_MAX_CHARS, DEFAULT_AGENT_CHAT_TOOL_RESULT_MAX_CHARS)),
                Map.entry("dataSourceQueryLimit", getInt(KEY_AGENT_CHAT_DATA_SOURCE_QUERY_LIMIT, DEFAULT_AGENT_CHAT_DATA_SOURCE_QUERY_LIMIT)),
                Map.entry("directDbAccessEnabled", getBoolean(KEY_AGENT_CHAT_DIRECT_DB_ACCESS_ENABLED, DEFAULT_AGENT_CHAT_DIRECT_DB_ACCESS_ENABLED)),
                Map.entry("graphMaxHops", getInt(KEY_AGENT_CHAT_GRAPH_MAX_HOPS, DEFAULT_AGENT_CHAT_GRAPH_MAX_HOPS)),
                Map.entry("graphClassExpandDepth", getInt(KEY_AGENT_CHAT_GRAPH_CLASS_EXPAND_DEPTH, DEFAULT_AGENT_CHAT_GRAPH_CLASS_EXPAND_DEPTH)),
                Map.entry("kbEnabled", isKbEnabled()),
                Map.entry("kbDisabledTools", getDisabledKbTools())
        );
    }

    /** 供 Dots 容器（内部直连注入 OPERATOR）读取的并发与多轮对话记忆参数。
     *  与本体智能体的 getAgentChatMemoryConfig() 结构完全一致，仅键换成 agent.dots.*，
     *  使主动值守（watch）+ 交互式建模（modeling）的并发/记忆/画像可独立于本体智能体调节。 */
    public Map<String, Object> getAgentDotsConfig() {
        return Map.<String, Object>ofEntries(
                Map.entry("maxConcurrentChats", getInt(KEY_AGENT_DOTS_MAX_CONCURRENT_CHATS, DEFAULT_AGENT_DOTS_MAX_CONCURRENT_CHATS)),
                Map.entry("hermesTimeoutSeconds", getInt(KEY_AGENT_DOTS_HERMES_TIMEOUT_SECONDS, DEFAULT_AGENT_DOTS_HERMES_TIMEOUT_SECONDS)),
                Map.entry("maxIterations", getInt(KEY_AGENT_DOTS_MAX_ITERATIONS, DEFAULT_AGENT_DOTS_MAX_ITERATIONS)),
                Map.entry("defaultReasoningEffort", getString(KEY_AGENT_DOTS_DEFAULT_REASONING_EFFORT, DEFAULT_AGENT_DOTS_DEFAULT_REASONING_EFFORT)),
                Map.entry("maxTurns", getInt(KEY_AGENT_DOTS_MAX_TURNS, DEFAULT_AGENT_DOTS_MAX_TURNS)),
                Map.entry("maxTotalChars", getInt(KEY_AGENT_DOTS_MAX_TOTAL_CHARS, DEFAULT_AGENT_DOTS_MAX_TOTAL_CHARS)),
                Map.entry("maxSingleChars", getInt(KEY_AGENT_DOTS_MAX_SINGLE_CHARS, DEFAULT_AGENT_DOTS_MAX_SINGLE_CHARS)),
                Map.entry("summaryEnabled", getBoolean(KEY_AGENT_DOTS_MEMORY_SUMMARY_ENABLED, DEFAULT_AGENT_DOTS_MEMORY_SUMMARY_ENABLED)),
                Map.entry("summaryMaxChars", getInt(KEY_AGENT_DOTS_MEMORY_SUMMARY_MAX_CHARS, DEFAULT_AGENT_DOTS_MEMORY_SUMMARY_MAX_CHARS)),
                Map.entry("factsEnabled", getBoolean(KEY_AGENT_DOTS_MEMORY_FACTS_ENABLED, DEFAULT_AGENT_DOTS_MEMORY_FACTS_ENABLED)),
                Map.entry("profileEnabled", getBoolean(KEY_AGENT_DOTS_MEMORY_PROFILE_ENABLED, DEFAULT_AGENT_DOTS_MEMORY_PROFILE_ENABLED)),
                Map.entry("redisHistoryTtlDays", getInt(KEY_AGENT_DOTS_REDIS_HISTORY_TTL_DAYS, DEFAULT_AGENT_DOTS_REDIS_HISTORY_TTL_DAYS)),
                Map.entry("redisSummaryTtlDays", getInt(KEY_AGENT_DOTS_REDIS_SUMMARY_TTL_DAYS, DEFAULT_AGENT_DOTS_REDIS_SUMMARY_TTL_DAYS)),
                Map.entry("redisFactsTtlDays", getInt(KEY_AGENT_DOTS_REDIS_FACTS_TTL_DAYS, DEFAULT_AGENT_DOTS_REDIS_FACTS_TTL_DAYS)),
                Map.entry("redisProfileTtlDays", getInt(KEY_AGENT_DOTS_REDIS_PROFILE_TTL_DAYS, DEFAULT_AGENT_DOTS_REDIS_PROFILE_TTL_DAYS)),
                Map.entry("episodicEnabled", getBoolean(KEY_AGENT_DOTS_MEMORY_EPISODIC_ENABLED, DEFAULT_AGENT_DOTS_MEMORY_EPISODIC_ENABLED)),
                Map.entry("episodicTopK", getInt(KEY_AGENT_DOTS_MEMORY_EPISODIC_TOP_K, DEFAULT_AGENT_DOTS_MEMORY_EPISODIC_TOP_K)),
                Map.entry("embeddingModel", getString(KEY_AGENT_DOTS_MEMORY_EMBEDDING_MODEL, DEFAULT_AGENT_DOTS_MEMORY_EMBEDDING_MODEL)),
                Map.entry("redisEpisodicTtlDays", getInt(KEY_AGENT_DOTS_REDIS_EPISODIC_TTL_DAYS, DEFAULT_AGENT_DOTS_REDIS_EPISODIC_TTL_DAYS)),
                Map.entry("disabledToolsets", getDisabledToolsets(KEY_AGENT_DOTS_ENABLED_TOOLSETS, DEFAULT_AGENT_DOTS_ENABLED_TOOLSETS)),
                Map.entry("disabledSkills", getDisabledSkills(KEY_AGENT_DOTS_DISABLED_SKILLS, DEFAULT_AGENT_DOTS_DISABLED_SKILLS)),
                Map.entry("resultCacheEnabled", getBoolean(KEY_AGENT_DOTS_RESULT_CACHE_ENABLED, DEFAULT_AGENT_DOTS_RESULT_CACHE_ENABLED)),
                Map.entry("resultCacheTtlSeconds", getInt(KEY_AGENT_DOTS_RESULT_CACHE_TTL_SECONDS, DEFAULT_AGENT_DOTS_RESULT_CACHE_TTL_SECONDS)),
                Map.entry("resultCacheBlockedSkills", getString(KEY_AGENT_DOTS_RESULT_CACHE_BLOCKED_SKILLS, DEFAULT_AGENT_DOTS_RESULT_CACHE_BLOCKED_SKILLS)),
                Map.entry("toolMemoizationEnabled", getBoolean(KEY_AGENT_DOTS_TOOL_MEMOIZATION_ENABLED, DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_ENABLED)),
                Map.entry("toolMemoizationTtlSeconds", getInt(KEY_AGENT_DOTS_TOOL_MEMOIZATION_TTL_SECONDS, DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_TTL_SECONDS)),
                Map.entry("toolMemoizationMaxResultChars", getInt(KEY_AGENT_DOTS_TOOL_MEMOIZATION_MAX_RESULT_CHARS, DEFAULT_AGENT_DOTS_TOOL_MEMOIZATION_MAX_RESULT_CHARS)),
                Map.entry("toolTraceMaxChars", getInt(KEY_AGENT_DOTS_TOOL_TRACE_MAX_CHARS, DEFAULT_AGENT_DOTS_TOOL_TRACE_MAX_CHARS)),
                Map.entry("toolResultMaxChars", getInt(KEY_AGENT_DOTS_TOOL_RESULT_MAX_CHARS, DEFAULT_AGENT_DOTS_TOOL_RESULT_MAX_CHARS)),
                Map.entry("dataSourceQueryLimit", getInt(KEY_AGENT_DOTS_DATA_SOURCE_QUERY_LIMIT, DEFAULT_AGENT_DOTS_DATA_SOURCE_QUERY_LIMIT)),
                Map.entry("directDbAccessEnabled", getBoolean(KEY_AGENT_DOTS_DIRECT_DB_ACCESS_ENABLED, DEFAULT_AGENT_DOTS_DIRECT_DB_ACCESS_ENABLED)),
                Map.entry("kbEnabled", isKbEnabled()),
                Map.entry("kbDisabledTools", getDisabledKbTools())
        );
    }

    /** 解析「启用工具集」：逗号分隔的可选工具集名。缺失/空回退 defaultVal；none 哨兵表示空启用集（全禁用）。 */
    public List<String> getEnabledToolsets(String key, String defaultVal) {
        String raw = getString(key, null);
        if (raw == null || raw.isBlank() || raw.trim().equalsIgnoreCase(ENABLED_TOOLSETS_EMPTY_SENTINEL)) {
            return raw != null && raw.trim().equalsIgnoreCase(ENABLED_TOOLSETS_EMPTY_SENTINEL)
                    ? List.of() : Arrays.asList(defaultVal.split(","));
        }
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 供容器读取的禁用工具集（JSON 数组）= 可选全集 − 启用集，agent 直接用作 disabled_toolsets。
     *  key/defaultVal 区分 Hermes（agent.hermes.enabled-toolsets）与 Dots（agent.dots.enabled-toolsets）两套独立配置。 */
    public List<String> getDisabledToolsets(String key, String defaultVal) {
        Set<String> enabled = new HashSet<>(getEnabledToolsets(key, defaultVal));
        return TOGGLEABLE_TOOLSETS.stream().filter(t -> !enabled.contains(t)).toList();
    }

    /** 供容器读取的禁用默认技能（JSON 数组，禁用名单）。逗号分隔技能名；哨兵 all=全部禁用（透传给
     *  agent 展开为当前扫描到的全部默认技能名）、none=全部启用（空名单）。技能的可选全集是动态的
     *  （随 Hermes 安装的官方技能变化），后端不维护全集，只原样透传；agent 写进 skills.disabled 由
     *  Hermes 过滤。 */
    public List<String> getDisabledSkills(String key, String defaultVal) {
        String raw = getString(key, defaultVal);
        String trimmed = (raw == null ? "" : raw).trim();
        if (trimmed.equalsIgnoreCase(DISABLED_SKILLS_NONE_SENTINEL)) {
            return List.of();  // none = 全部启用
        }
        if (trimmed.equalsIgnoreCase(DISABLED_SKILLS_ALL_SENTINEL)) {
            return List.of(DISABLED_SKILLS_ALL_SENTINEL);  // all 哨兵透传，agent 展开为全部技能名
        }
        return Arrays.stream(trimmed.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 读取 ontomind-kb MCP 工具禁用名单：空/none=全部启用（默认），all=全部禁用，否则逗号分隔禁用工具名。 */
    public List<String> getDisabledKbTools() {
        String raw = getString(KEY_MCP_KB_DISABLED_TOOLS, null);
        String trimmed = (raw == null ? "" : raw).trim();
        if (trimmed.isEmpty() || trimmed.equalsIgnoreCase(DISABLED_SKILLS_NONE_SENTINEL)) {
            return List.of();
        }
        if (trimmed.equalsIgnoreCase(DISABLED_SKILLS_ALL_SENTINEL)) {
            return KB_TOOL_ALL;
        }
        return Arrays.stream(trimmed.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** KB 是否启用 = 工具开关是否全部关闭（禁用名单覆盖全集即视为关闭，等价于旧总开关关闭）。
     *  供 agent 决定是否挂载 ontomind-kb、注入 KB 规则；全部关闭时不加载 KB（trace 不展示 KB 技能）。 */
    public boolean isKbEnabled() {
        return getDisabledKbTools().size() < KB_TOOL_ALL.size();
    }

    /** 批量 upsert，键已存在则更新值，否则插入新行 */
    @Transactional
    public void upsert(Map<String, String> entries) {
        if (entries == null) {
            return;
        }
        validateBounds(entries);
        for (Map.Entry<String, String> e : entries.entrySet()) {
            String key = e.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            SystemConfig cfg = repository.findById(key).orElseGet(() -> {
                SystemConfig n = new SystemConfig();
                n.setConfigKey(key);
                return n;
            });
            cfg.setConfigValue(e.getValue());
            repository.save(cfg);
        }
        publisher.publishEvent(new SystemConfigUpdatedEvent(entries));
    }

    private void validateBounds(Map<String, String> entries) {
        for (Map.Entry<String, String> e : entries.entrySet()) {
            String raw = e.getValue();
            double[] dbound = DECIMAL_BOUNDS.get(e.getKey());
            if (dbound != null) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                double dv;
                try {
                    dv = Double.parseDouble(raw.trim());
                } catch (NumberFormatException ex) {
                    throw new BusinessException(400, "配置 " + e.getKey() + " 必须是小数，当前值: " + raw);
                }
                if (!Double.isFinite(dv) || dv < dbound[0] || dv > dbound[1]) {
                    throw new BusinessException(400, "配置 " + e.getKey() + " 超出允许范围 ["
                            + dbound[0] + ", " + dbound[1] + "]，当前值: " + dv);
                }
                continue;
            }
            int[] bound = NUMERIC_BOUNDS.get(e.getKey());
            if (bound == null) {
                continue;
            }
            if (raw == null || raw.isBlank()) {
                continue;
            }
            int v;
            try {
                v = Integer.parseInt(raw.trim());
            } catch (NumberFormatException ex) {
                throw new BusinessException(400, "配置 " + e.getKey() + " 必须是整数，当前值: " + raw);
            }
            if (v < bound[0] || v > bound[1]) {
                throw new BusinessException(400, "配置 " + e.getKey() + " 超出允许范围 ["
                        + bound[0] + ", " + bound[1] + "]，当前值: " + v);
            }
        }
        // 交叉校验：默认行数不能超过硬上限
        int defaultLimit = resolveInt(entries, "mcp.sparql.default-limit", getInt("mcp.sparql.default-limit", 5000));
        int maxLimit = resolveInt(entries, "mcp.sparql.max-limit", getInt("mcp.sparql.max-limit", 100000));
        if (defaultLimit > maxLimit) {
            throw new BusinessException(400, "sparql_query 默认返回行数(" + defaultLimit
                    + ")不能大于硬上限(" + maxLimit + ")");
        }
        // 交叉校验：%osql 默认行数不能超过硬上限
        int osqlDefault = resolveInt(entries, "notebook.osql.default-limit",
                getInt("notebook.osql.default-limit", 1000));
        int osqlMax = resolveInt(entries, "notebook.osql.max-limit",
                getInt("notebook.osql.max-limit", 100000));
        if (osqlDefault > osqlMax) {
            throw new BusinessException(400, "%osql 默认返回行数(" + osqlDefault
                    + ")不能大于硬上限(" + osqlMax + ")");
        }
        // 交叉校验：工具结果截断上限须 ≥ 执行结果截断上限（否则工具级截断会提前砍掉执行结果）
        int execOutput = resolveInt(entries, "notebook.chat.exec-output-max-chars",
                getInt("notebook.chat.exec-output-max-chars", 20000));
        int toolOutput = resolveInt(entries, "notebook.chat.tool-output-max-chars",
                getInt("notebook.chat.tool-output-max-chars", 40000));
        if (toolOutput < execOutput) {
            throw new BusinessException(400, "工具结果截断上限(" + toolOutput
                    + ")不能小于执行结果截断上限(" + execOutput + ")");
        }
        // 交叉校验：有 Notebook 时的写 IOPS 占比不能高于无 Notebook 时的占比
        double activeRatio = resolveDouble(entries, KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO,
                getDouble(KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO, DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO));
        double idleRatio = resolveDouble(entries, KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE,
                getDouble(KEY_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE, DEFAULT_TDB2_BULK_LOAD_IO_THROTTLE_RATIO_IDLE));
        if (activeRatio > idleRatio) {
            throw new BusinessException(400, "有 Notebook 时的写 IOPS 占比(" + activeRatio
                    + ")不能高于无 Notebook 时的占比(" + idleRatio + ")");
        }
    }

    private double resolveDouble(Map<String, String> entries, String key, double fallback) {
        String raw = entries.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            double d = Double.parseDouble(raw.trim());
            return Double.isFinite(d) ? d : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int resolveInt(Map<String, String> entries, String key, int fallback) {
        String raw = entries.get(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
