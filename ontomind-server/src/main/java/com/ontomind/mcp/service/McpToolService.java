package com.ontomind.mcp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.instantiation.model.InstantiationTask;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.InstantiationTaskRepository;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.mcp.config.McpProperties;
import com.ontomind.mcp.model.*;
import com.ontomind.ontology.model.Ontology;
import com.ontomind.ontology.service.KnowledgeUpdateService;
import com.ontomind.ontology.service.OntologyService;
import com.ontomind.ontology.service.OverviewStatsService;
import com.ontomind.ontology.service.reasoning.ReasoningService;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.common.response.Result;
import com.ontomind.decision.dto.DecisionRecordRequest;
import com.ontomind.decision.model.Decision;
import com.ontomind.decision.service.DecisionService;
import com.ontomind.shacl.model.ShaclValidationResultDto;
import com.ontomind.shacl.model.ShaclViolationDto;
import com.ontomind.shacl.service.ShaclValidationService;
import com.ontomind.systemconfig.service.SystemConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.jena.query.*;
import org.apache.jena.rdf.model.Model;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * MCP 工具服务 - 封装 Jena TDB2 能力
 * 为 Hermes 等智能体提供本体知识库访问能力
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpToolService {

    private final ReasoningService reasoningService;
    private final OntologyInstanceRepository instanceRepository;
    private final InstantiationTaskRepository instantiationTaskRepository;
    private final OntologyService ontologyService;
    private final McpProperties properties;
    private final SystemConfigService systemConfigService;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<McpRequestContext> requestContextProvider;
    private final KnowledgeUpdateService knowledgeUpdateService;
    private final DecisionService decisionService;
    private final ShaclValidationService shaclValidationService;
    private final com.ontomind.iam.ToolAccessGuard toolAccessGuard;
    private final com.ontomind.iam.SparqlGuard sparqlGuard;
    private final com.ontomind.iam.CurrentSubject currentSubject;
    private final com.ontomind.iam.DatasourceGuard datasourceGuard;
    private final com.ontomind.connector.service.DataSourceService dataSourceService;

    @Value("${agent.service-url:${agent.base-url:http://localhost:8000}}")
    private String agentBaseUrl;

    private static final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** 空前缀声明检测：PREFIX : <iri>（含无空格写法 PREFIX :<iri>） */
    private static final Pattern DEFAULT_PREFIX_DECL_PATTERN = Pattern.compile("\\bPREFIX\\s*:\\s*<", Pattern.CASE_INSENSITIVE);
    /** 空前缀使用检测：:LocalName，冒号前非 word/.-（排除 ont:/rdf:/xsd:/http:// 等带名前缀，避免误注入） */
    private static final Pattern DEFAULT_PREFIX_USE_PATTERN = Pattern.compile("(?<![\\w.-]):[A-Za-z_]");

    /**
     * 可缓存的只读工具集合：均为「以 ontology_id/instance_id 参数限定范围、结果确定」的查询工具。
     * 结果短 TTL 缓存，避免智能体在同一任务中重复执行相同查询。
     * list_ontologies 依赖请求级 scope 过滤，故其缓存键额外带上 scopedOntologyId（见 cacheKey）。
     * 排除：knowledge_update（写操作）。
     */
    private static final Set<String> CACHEABLE_READONLY_TOOLS = Set.of(
            "sparql_query", "get_ontology_schema", "search_concepts", "get_class_hierarchy",
            "get_property_info", "get_individuals", "get_individual_details",
            "get_statistics", "entity_full_profile", "ontology_overview", "list_ontologies",
            "describe_class");
    // 注：datasource_query 不缓存——关系型库是活数据，结果缓存会读到陈旧数据（与 /query-sql 直查口径一致）。

    /** 缓存条目硬上限，超限整体清空（短 TTL 下代价可忽略） */
    private static final int CACHE_MAX_ENTRIES = 5000;

    /** TTL 配置本地短缓存：避免每次工具调用都打一次 DB 读 system_config（cachedGet/cachePut 各一次） */
    private static final long TTL_REFRESH_MILLIS = 5000;
    private volatile int cachedTtlSeconds = -1;
    private volatile long ttlLoadedAt = 0;

    /** 只读工具结果缓存: cacheKey(tool::canonicalArgs) → 带过期时间的响应 */
    private final ConcurrentHashMap<String, CachedToolResult> toolResultCache = new ConcurrentHashMap<>();

    private static class CachedToolResult {
        final McpToolCallResponse response;
        final long expiresAt;

        CachedToolResult(McpToolCallResponse response, long expiresAt) {
            this.response = response;
            this.expiresAt = expiresAt;
        }
    }

    /**
     * ID→模型名 / 模型名→租户 解析缓存（短 TTL）。
     * 这些映射在实例/本体创建后保持稳定，而每个 MCP 工具调用都会现查几次 PG 做解析，
     * 造成 N+1 往返；用与只读结果缓存相同的短 TTL 缓存后，重复解析 0 次查库。
     */
    private final ConcurrentHashMap<String, CachedString> modelNameCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedString> tenantIdCache = new ConcurrentHashMap<>();
    /** 解析缓存条目硬上限，超限整体清空（映射数受实例/本体数量约束，本就很小） */
    private static final int RESOLVE_CACHE_MAX_ENTRIES = 2000;

    private static class CachedString {
        final String value;
        final long expiresAt;

        CachedString(String value, long expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    /** 解析缓存取值：未命中或过期返回 null */
    private static String resolveCachedGet(ConcurrentHashMap<String, CachedString> cache, String key) {
        CachedString c = cache.get(key);
        if (c == null) return null;
        if (c.expiresAt < System.currentTimeMillis()) {
            cache.remove(key);
            return null;
        }
        return c.value;
    }

    private static void resolveCachedPut(ConcurrentHashMap<String, CachedString> cache,
                                         String key, String value, int ttlSeconds) {
        if (cache.size() >= RESOLVE_CACHE_MAX_ENTRIES) {
            cache.clear();
        }
        cache.put(key, new CachedString(value, System.currentTimeMillis() + ttlSeconds * 1000L));
    }

    /**
     * 定义所有可用工具
     */
    private static final List<McpTool> TOOLS = List.of(
            // SPARQL 查询工具
            McpTool.builder()
                    .name("sparql_query")
                    .description("执行 SPARQL 查询，从本体知识库中检索数据。支持 SELECT、ASK、CONSTRUCT 查询，以及 COUNT/SUM/AVG/MIN/MAX/GROUP BY 等聚合查询。统计类问题（如\"有多少实例\"\"哪些类/属性最多\"）可直接用本工具聚合查询，也可用 ontology_overview/get_statistics 快速获取预聚合统计。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "instance_id", Map.of(
                                            "type", "string",
                                            "description", "本体实例 ID（优先使用，如 'smic-hdp-demoV15' 或实例 UUID）。传入此参数将直接查询实例的 ABox 数据"
                                    ),
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID（如 '1', 'product_ontology'）。instance_id 和 ontology_id 至少提供一个，instance_id 优先"
                                    ),
                                    "query", Map.of(
                                            "type", "string",
                                            "description", "SPARQL 查询语句。常用前缀已自动注入：owl, rdf, rdfs, xsd"
                                    ),
                                    "limit", Map.of(
                                            "type", "integer",
                                            "description", "结果数量限制（默认 5000，最大 100000，可在后台配置）",
                                            "default", 5000
                                    )
                            ),
                            "required", List.of("query")
                    ))
                    .build(),

            // 获取本体结构
            McpTool.builder()
                    .name("get_ontology_schema")
                    .description("按咨询范围获取本体结构元数据（类/属性/SWRL 规则）。默认只返回类列表 + 属性按类计数汇总 + SWRL 规则，不会一次性展开全部属性（避免大本体返回几十万字符）；查具体某类字段请传 class（或直接用 describe_class），按关键字找类/属性传 keyword；确需全部属性时才传 include_properties=true。当用户询问\"有哪些规则/规则列表\"时使用本工具。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of("type", "string", "description", "本体 ID"),
                                    "class", Map.of("type", "string", "description", "可选：类 IRI 或 类标签/名关键字，只返回该类及其属性"),
                                    "keyword", Map.of("type", "string", "description", "可选：关键字过滤类/属性/规则的标签、注释、IRI（不区分大小写）"),
                                    "include_properties", Map.of("type", "boolean", "description", "可选：无 class/keyword 时是否展开属性明细（默认 false，受 mcp.schema.max-properties 上限约束）；传了 class/keyword 时仍按范围过滤"),
                                    "include_rules", Map.of("type", "boolean", "description", "可选：是否包含 SWRL 规则列表（默认 true）")
                            ),
                            "required", List.of("ontology_id")
                    ))
                    .build(),

            // 紧凑类/指标详情（替代手写属性 SPARQL 扫描）
            McpTool.builder()
                    .name("describe_class")
                    .description("紧凑查看指定类（概念/指标）的定义与全部属性：标签、描述，以及属性 label/来源列(属性IRI本地名)/注释。适用于了解某类有哪些字段、指标的业务含义/计算逻辑/口径/单位/频率等元数据（自动包含 <类IRI>__xxx 形式的指标字典属性）。优先于 sparql_query 扫全部属性，一次调用即可。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of("type", "string", "description", "本体 ID"),
                                    "class", Map.of("type", "string", "description", "类的 IRI 或 类标签/关键字（支持部分匹配）"),
                                    "keyword", Map.of("type", "string", "description", "可选：只返回标签/属性名/注释包含该关键字的属性（大表查特定字段时强烈建议传，减少输出量）")
                            ),
                            "required", List.of("ontology_id", "class")
                    ))
                    .build(),

            // 搜索概念
            McpTool.builder()
                    .name("search_concepts")
                    .description("根据关键词搜索本体中的概念（类），返回匹配的类及其描述。用于快速定位相关知识概念。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "keyword", Map.of(
                                            "type", "string",
                                            "description", "搜索关键词，支持中文"
                                    ),
                                    "limit", Map.of(
                                            "type", "integer",
                                            "description", "返回结果数量限制（默认 10）",
                                            "default", 10
                                    )
                            ),
                            "required", List.of("ontology_id", "keyword")
                    ))
                    .build(),

            // 获取类层次结构
            McpTool.builder()
                    .name("get_class_hierarchy")
                    .description("获取指定类的层次结构，包括父类和子类列表。帮助理解概念之间的继承关系。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "class_iri", Map.of(
                                            "type", "string",
                                            "description", "类的 IRI（完整 URI 或前缀形式如 'owl:Class'）"
                                    )
                            ),
                            "required", List.of("ontology_id", "class_iri")
                    ))
                    .build(),

            // 获取属性信息
            McpTool.builder()
                    .name("get_property_info")
                    .description("获取属性的详细信息，包括定义域、值域、特征（函数性、传递性等）。帮助理解属性的含义和用法。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "property_iri", Map.of(
                                            "type", "string",
                                            "description", "属性的 IRI"
                                    )
                            ),
                            "required", List.of("ontology_id", "property_iri")
                    ))
                    .build(),

            // 列出所有本体
            McpTool.builder()
                    .name("list_ontologies")
                    .description("列出知识库中所有已加载的本体及其基本信息（三元组数量）。用于了解可用的知识库资源。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of()
                    ))
                    .build(),

            // 获取实例列表
            McpTool.builder()
                    .name("get_individuals")
                    .description("获取指定类的所有实例（个体），支持分页。用于查询某个概念下的所有具体数据。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "class_iri", Map.of(
                                            "type", "string",
                                            "description", "类的 IRI"
                                    ),
                                    "offset", Map.of(
                                            "type", "integer",
                                            "description", "偏移量（默认 0）",
                                            "default", 0
                                    ),
                                    "limit", Map.of(
                                            "type", "integer",
                                            "description", "返回数量限制（默认 20，硬上限可在后台配置）",
                                            "default", 20
                                    )
                            ),
                            "required", List.of("ontology_id", "class_iri")
                    ))
                    .build(),

            // 获取实例详情
            McpTool.builder()
                    .name("get_individual_details")
                    .description("获取指定实例的详细属性值。用于查看某个具体数据实体的所有信息。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "individual_iri", Map.of(
                                            "type", "string",
                                            "description", "实例的 IRI"
                                    )
                            ),
                            "required", List.of("ontology_id", "individual_iri")
                    ))
                    .build(),

            // 统计查询
            McpTool.builder()
                    .name("get_statistics")
                    .description("获取本体的统计信息，包括类数量、属性数量、实例数量等（走加载时预聚合，超大库也不超时）。用于快速了解知识库规模，回答\"有多少实例/类/属性\"等统计问题。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    )
                            ),
                            "required", List.of("ontology_id")
                    ))
                    .build(),

            // 实体完整画像（聚合查询）
            McpTool.builder()
                    .name("entity_full_profile")
                    .description("获取实体的完整画像，自动聚合所有维度的关联数据。输入实体名称（如企业名、产品名），一次调用返回该实体的基本信息及所有关联维度详情（线索、产品、项目、评分、触达等）。替代多次 SPARQL 串行查询，大幅提升效率。适用于用户查询具体实体时优先使用。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    ),
                                    "entity_name", Map.of(
                                            "type", "string",
                                            "description", "实体名称（如'云创科技'），支持部分匹配。建议先用 sparql_query 中 CONTAINS 确认实体存在"
                                    )
                            ),
                            "required", List.of("ontology_id", "entity_name")
                    ))
                    .build(),

            // 知识更新（写）工具 — 为 Hermes 提供写图能力
            McpTool.builder()
                    .name("knowledge_update")
                    .description("向本体知识库写入/更新知识。当用户要求纠正、补充、新增或删除知识图谱中的事实时使用此工具。需提供结构化事实列表 facts，每项含 subjectIri、predicateIri、objectValue、objectType、subjectClassIri。可先用 get_ontology_schema 获取类/属性 IRI。默认直接写入（mode=apply），可用 mode=validate 仅校验。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "instance_id", Map.of(
                                            "type", "string",
                                            "description", "本体实例 ID（优先，instance_id 和 ontology_id 至少提供一个）"
                                    ),
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID（instance_id 优先）"
                                    ),
                                    "facts", Map.of(
                                            "type", "array",
                                            "description", "结构化事实列表",
                                            "items", Map.of(
                                                    "type", "object",
                                                    "properties", Map.of(
                                                            "subjectIri", Map.of("type", "string", "description", "主体 IRI"),
                                                            "subjectLabel", Map.of("type", "string", "description", "主体可读标签"),
                                                            "subjectClassIri", Map.of("type", "string", "description", "主体所属类 IRI"),
                                                            "predicateIri", Map.of("type", "string", "description", "属性 IRI（operation=delete 时可省略以删除整个实例）"),
                                                            "predicateLabel", Map.of("type", "string", "description", "属性可读标签"),
                                                            "objectValue", Map.of("type", "string", "description", "对象值（IRI 或字面量；operation=delete 时可省略以删除该属性全部值）"),
                                                            "objectType", Map.of("type", "string", "description", "iri 或 literal"),
                                                            "datatype", Map.of("type", "string", "description", "字面量的 XSD datatype（objectType=literal 时可选，如 xsd:integer/xsd:decimal/xsd:boolean/xsd:date/xsd:dateTime/xsd:string；省略则写无类型字面量）"),
                                                            "operation", Map.of("type", "string", "description", "操作类型：add（新增/覆盖，默认）、delete（删除）、correct（修正，等同 add 覆盖旧值）。delete 时提供 objectValue 删精确三元组；省略 objectValue 删该属性全部值；再省略 predicateIri 删整个实例")
                                                    ),
                                                    "required", List.of("subjectIri")
                                            )
                                    ),
                                    "mode", Map.of(
                                            "type", "string",
                                            "description", "apply（默认，校验+写入）或 validate（仅校验）"
                                    ),
                                    "instruction", Map.of(
                                            "type", "string",
                                            "description", "用户的原始更新指令（用于决策审计溯源，可选）"
                                    )
                            ),
                            "required", List.of("facts")
                    ))
                    .build(),
            // SHACL 实例级约束校验
            McpTool.builder()
                    .name("shacl_validate")
                    .description("对本体实例数据执行 SHACL 约束校验。根据本体实例命名图（graphUri）已配置的 SHACL 形状校验实例命名图，返回不符合约束的条目（错误/警告）。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "instance_id", Map.of(
                                            "type", "string",
                                            "description", "本体实例 ID（优先，instance_id 和 ontology_id 至少提供一个）"
                                    ),
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID（instance_id 优先）"
                                    )
                            ),
                            "required", List.of()
                    ))
                    .build(),

            // 轻量本体概况
            McpTool.builder()
                    .name("ontology_overview")
                    .description("快速获取本体的整体概况：三元组总数、类/对象属性/数据属性/实例数量、Top 类名（含每类实例数）及数据属性样例。走加载时预聚合，超大库也不超时。统计类问题（如\"各类有多少实例\"\"哪些类最多\"）优先用本工具，替代手写 COUNT/DISTINCT/GROUP BY 的 SPARQL。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID"
                                    )
                            ),
                            "required", List.of("ontology_id")
                    ))
                    .build(),

            // 删除 SWRL 规则（写）工具 — 从 TDB2 删除单条规则定义
            McpTool.builder()
                    .name("delete_swrl_rule")
                    .description("从知识库 TDB2 中删除单条 SWRL 规则定义（swrl:Imp）。删除规则本身及其 body/head 原子；当 remove_inferred=true 时同时清除该规则推导出的推断结果，否则保留推断结果、仅删规则定义。当用户要求删除某条规则时使用。规则 IRI 可先用 get_ontology_schema（会列出 SWRL 规则的完整 IRI）或 sparql_query（查询 swrl:Imp）获取。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "instance_id", Map.of(
                                            "type", "string",
                                            "description", "本体实例 ID（优先，instance_id 和 ontology_id 至少提供一个）"
                                    ),
                                    "ontology_id", Map.of(
                                            "type", "string",
                                            "description", "本体 ID（instance_id 优先）"
                                    ),
                                    "rule_iri", Map.of(
                                            "type", "string",
                                            "description", "要删除的 SWRL 规则的完整 IRI（swrl:Imp 的 IRI，如 http://...#SWRLRule_6）"
                                    ),
                                    "remove_inferred", Map.of(
                                            "type", "boolean",
                                            "description", "是否同时清除该规则推导出的推断结果（默认 true，即连同推导结果一起删除）",
                                            "default", true
                                    ),
                                    "instruction", Map.of(
                                            "type", "string",
                                            "description", "用户的原始删除指令（用于决策审计溯源，可选）"
                                    )
                            ),
                            "required", List.of("rule_iri")
                    ))
                    .build(),

            // 关系型数据源查询工具（表/列级 IAM 校验，仅 SELECT）
            McpTool.builder()
                    .name("datasource_query")
                    .description("查询平台关系型数据源（Doris/MySQL/PostgreSQL/StarRocks/OceanBase 等）。仅支持 SELECT 查询，且受「数据库数据策略」的表/列级权限约束（被 DENY 的表/列不可查询）。当用户询问关系型数据库/数据源里的表数据时，优先用本工具，不要直连数据库或使用外部 MCP 查库工具。datasource_id 可先用 list_datasources 获取。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "datasource_id", Map.of(
                                            "type", "string",
                                            "description", "数据源 ID（必填，如数据源 UUID）"
                                    ),
                                    "sql", Map.of(
                                            "type", "string",
                                            "description", "SELECT 查询语句。只允许 SELECT；统计用 COUNT/SUM/AVG/GROUP BY 聚合，明细查询必须带 ORDER BY + 限量子句（MySQL/PostgreSQL/StarRocks/OceanBase MySQL 用 LIMIT，Oracle/OceanBase Oracle/达梦用 FETCH FIRST 或 ROWNUM）。"
                                    )
                            ),
                            "required", List.of("datasource_id", "sql")
                    ))
                    .build(),

            // 列出关系型数据源（供 datasource_query 获取数据源 ID）
            McpTool.builder()
                    .name("list_datasources")
                    .description("列出平台已注册的关系型数据源（ID、名称、类型、状态）。用于获取 datasource_query 所需的 datasource_id。数据源名称列表为元数据，实际数据访问受「数据库数据策略」表/列级权限约束。")
                    .inputSchema(Map.of(
                            "type", "object",
                            "properties", Map.of()
                    ))
                    .build()
    );

    /**
     * 获取所有可用工具列表（支持 enabled-tools 白名单过滤）
     */
    public List<McpTool> listTools() {
        List<McpTool> tools = applyDynamicLimitSchema(TOOLS);
        // 1) application.yml 静态白名单（对外暴露场景的精简）
        List<String> enabledTools = properties.getTools().getEnabledTools();
        if (enabledTools != null && !enabledTools.isEmpty()) {
            tools = tools.stream()
                    .filter(t -> enabledTools.contains(t.getName()))
                    .toList();
        }
        // 2) 系统配置参数页动态开关（mcp.kb.disabled-tools 禁用名单，默认空=全开，none=全开，all=全关）。
        List<String> kbDisabled = systemConfigService.getDisabledKbTools();
        tools = tools.stream()
                .filter(t -> !kbDisabled.contains(t.getName()))
                .toList();
        return tools;
    }

    /**
     * 用后台配置的最新值刷新 sparql_query 工具的 limit 描述/默认值，
     * 避免 schema 中硬编码的默认/上限与 DB 配置脱节。
     */
    private List<McpTool> applyDynamicLimitSchema(List<McpTool> tools) {
        int defaultLimit = systemConfigService.getInt("mcp.sparql.default-limit", 5000);
        int maxLimit = systemConfigService.getInt("mcp.sparql.max-limit", 100000);
        return tools.stream().map(t -> {
            if (!"sparql_query".equals(t.getName())) {
                return t;
            }
            Map<String, Object> schema = new LinkedHashMap<>(t.getInputSchema());
            @SuppressWarnings("unchecked")
            Map<String, Object> props = new LinkedHashMap<>((Map<String, Object>) schema.get("properties"));
            props.put("limit", Map.of(
                    "type", "integer",
                    "description", "结果数量限制（默认 " + defaultLimit + "，最大 " + maxLimit + "，可在后台「MCP服务 → 查询参数」调整）",
                    "default", defaultLimit
            ));
            schema.put("properties", props);
            return McpTool.builder()
                    .name(t.getName())
                    .description(t.getDescription())
                    .inputSchema(schema)
                    .build();
        }).toList();
    }

    /**
     * 调用工具执行。
     * 只读工具带短 TTL 结果缓存，避免智能体在同一任务中重复执行相同查询；
     * 写工具（knowledge_update）执行成功后使缓存整体失效，避免读到旧数据。
     */
    public McpToolCallResponse callTool(String name, Map<String, Object> arguments) {
        return doCallTool(name, arguments, true);
    }

    /**
     * 管理端测试/内部调用入口：绕过工具级禁用开关。
     * 「MCP 服务列表」页通过此入口调用 list_ontologies 加载本体列表，
     * 禁用开关只面向 agent 工具挂载，不应让管理页自身列表因关闭该工具而空白。
     */
    public McpToolCallResponse callToolAdmin(String name, Map<String, Object> arguments) {
        return doCallTool(name, arguments, false);
    }

    private McpToolCallResponse doCallTool(String name, Map<String, Object> arguments, boolean checkDisabled) {
        // 工具级开关校验：被关闭的工具直接拒绝，防止 LLM 绕过 tools/list 直接调用
        if (checkDisabled && systemConfigService.getDisabledKbTools().contains(name)) {
            log.warn("MCP 工具调用被拒（已在系统配置关闭）: tool={}", name);
            return McpToolCallResponse.error("工具 " + name + " 已在系统配置中关闭，无法调用");
        }
        // IAM 工具级策略（P2）：按当前主体有效角色的 DENY TOOL 策略拦截
        String toolDenyReason = toolAccessGuard.checkTool(name);
        if (toolDenyReason != null) {
            log.warn("MCP 工具调用被拒（IAM 策略）: tool={}, reason={}", name, toolDenyReason);
            return McpToolCallResponse.error(toolDenyReason);
        }
        log.info("MCP 工具调用: tool={}, args={}", name, arguments);

        // 写工具：执行成功后使只读缓存失效
        if ("knowledge_update".equals(name) || "delete_swrl_rule".equals(name)) {
            McpToolCallResponse result = executeTool(name, arguments);
            if (result != null && !result.isError()) {
                invalidateToolCache();
            }
            return result;
        }

        // 只读工具：命中短 TTL 缓存直接返回
        if (CACHEABLE_READONLY_TOOLS.contains(name)) {
            McpToolCallResponse cached = cachedGet(name, arguments);
            if (cached != null) {
                log.info("MCP 只读缓存命中: tool={}", name);
                return cached;
            }
            McpToolCallResponse result = executeTool(name, arguments);
            if (result != null && !result.isError()) {
                cachePut(name, arguments, result);
            }
            return result;
        }

        // 其余工具（shacl_validate 等）直接执行，不缓存
        return executeTool(name, arguments);
    }

    /**
     * 实际分发到各工具实现（不含缓存逻辑），异常统一转为错误响应。
     */
    private McpToolCallResponse executeTool(String name, Map<String, Object> arguments) {
        try {
            return switch (name) {
                case "sparql_query" -> executeSparqlQuery(arguments);
                case "get_ontology_schema" -> getOntologySchema(arguments);
                case "search_concepts" -> searchConcepts(arguments);
                case "describe_class" -> describeClass(arguments);
                case "get_class_hierarchy" -> getClassHierarchy(arguments);
                case "get_property_info" -> getPropertyInfo(arguments);
                case "list_ontologies" -> listOntologies();
                case "get_individuals" -> getIndividuals(arguments);
                case "get_individual_details" -> getIndividualDetails(arguments);
                case "get_statistics" -> getStatistics(arguments);
                case "entity_full_profile" -> executeEntityFullProfile(arguments);
                case "knowledge_update" -> executeKnowledgeUpdate(arguments);
                case "shacl_validate" -> executeShaclValidate(arguments);
                case "ontology_overview" -> executeOntologyOverview(arguments);
                case "delete_swrl_rule" -> deleteSwrlRule(arguments);
                case "datasource_query" -> executeDatasourceQuery(arguments);
                case "list_datasources" -> executeListDatasources();
                default -> McpToolCallResponse.error("未知工具: " + name);
            };
        } catch (Exception e) {
            log.error("MCP 工具调用失败: tool={}, error={}", name, e.getMessage(), e);
            return McpToolCallResponse.error("工具执行失败: " + e.getMessage());
        }
    }

    /**
     * shacl_validate：按本体实例命名图（graphUri）取形状，校验实例命名图（B2，零额外堆内存）。
     */
    private McpToolCallResponse executeShaclValidate(Map<String, Object> args) {
        String instanceId = (String) args.get("instance_id");
        String ontologyId = (String) args.get("ontology_id");
        try {
            String targetId = (instanceId != null && !instanceId.isBlank()) ? instanceId : ontologyId;
            if (targetId == null || targetId.isBlank()) {
                return McpToolCallResponse.error("instance_id 或 ontology_id 至少提供一个");
            }
            String graphUri = resolveEffectiveModelName(targetId);
            // 解析 ontologyId：instance_id 给出时反查实例所属本体，否则用入参 ontology_id
            String effectiveOntologyId = ontologyId;
            if ((effectiveOntologyId == null || effectiveOntologyId.isBlank())
                    && instanceId != null && !instanceId.isBlank()) {
                effectiveOntologyId = instanceRepository.findById(instanceId)
                        .map(OntologyInstance::getOntologyId)
                        .orElse(null);
            }
            ShaclValidationResultDto result = shaclValidationService.validateInstances(graphUri, effectiveOntologyId);
            if (result.isShapeInvalid()) {
                return McpToolCallResponse.success("该本体实例的 SHACL 形状 TTL 非法，无法执行校验（请先在「本体模型管理 → SHACL 约束校验」修正形状）。");
            }
            if (!result.isShapeConfigured()) {
                return McpToolCallResponse.success("该本体实例未配置 SHACL 形状，无约束可校验。");
            }
            if (result.isSkipped()) {
                return McpToolCallResponse.success("实例库过大，已跳过在线 SHACL 校验：" + result.getSkippedReason());
            }
            if (result.isConforms()) {
                return McpToolCallResponse.success("SHACL 校验通过（无违规）。");
            }
            StringBuilder sb = new StringBuilder();
            sb.append("SHACL 校验未通过：").append(result.getErrorCount()).append(" 错误 / ")
                    .append(result.getWarningCount()).append(" 警告。\n\n")
                    .append("| 焦点节点 | 路径 | 严重度 | 消息 |\n|---|---|---|---|\n");
            for (ShaclViolationDto v : result.getEntries()) {
                sb.append("| ").append(md(v.getFocusNode()))
                        .append(" | ").append(md(v.getResultPath()))
                        .append(" | ").append(v.getSeverity())
                        .append(" | ").append(md(v.getMessage())).append(" |\n");
            }
            return McpToolCallResponse.success(sb.toString());
        } catch (Exception e) {
            return McpToolCallResponse.error("SHACL 校验失败: " + e.getMessage());
        }
    }

    private static String md(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("|", "\\|").replace("\n", " ").replace("\r", " ");
    }

    /**
     * delete_swrl_rule：按 swrl:Imp 完整 IRI 从 TDB2 删除单条 SWRL 规则定义，
     * 可选同时清除该规则推导出的推断结果（remove_inferred=true）。
     * 同步删除本体命名图与全部实例命名图中的同名规则，不动实例原始数据。
     */
    private McpToolCallResponse deleteSwrlRule(Map<String, Object> args) {
        long startNanos = System.nanoTime();
        String instanceId = (String) args.get("instance_id");
        String ontologyId = (String) args.get("ontology_id");
        String ruleIri = (String) args.get("rule_iri");
        String instruction = (String) args.get("instruction");
        if (ruleIri == null || ruleIri.isBlank()) {
            return McpToolCallResponse.error("参数 rule_iri 不能为空（先用 get_ontology_schema 或 sparql_query 查询规则 IRI）");
        }
        String targetId = (instanceId != null && !instanceId.isBlank()) ? instanceId : ontologyId;
        if (targetId == null || targetId.isBlank()) {
            return McpToolCallResponse.error("参数 instance_id 或 ontology_id 至少提供一个");
        }
        boolean removeInferred = !Boolean.FALSE.equals(args.get("remove_inferred")); // 缺省 true

        // 解析归属本体 ID：instance_id → 反查实例的 ontologyId；否则直接用 ontology_id / targetId
        String effectiveOntologyId = ontologyId;
        if ((effectiveOntologyId == null || effectiveOntologyId.isBlank())
                && instanceId != null && !instanceId.isBlank()) {
            effectiveOntologyId = instanceRepository.findById(instanceId)
                    .map(OntologyInstance::getOntologyId)
                    .orElse(null);
        }
        if (effectiveOntologyId == null || effectiveOntologyId.isBlank()) {
            effectiveOntologyId = targetId; // 兜底：直接当 ontologyId 用
        }

        int totalRemoved = 0;
        int graphsAffected = 0;
        List<String> errors = new ArrayList<>();
        // 本体自身命名图（T-Box 同步了规则定义）
        try {
            int removed = reasoningService.deleteSwrlRuleInGraph(resolveTenantId(effectiveOntologyId),
                    effectiveOntologyId, ruleIri, removeInferred);
            totalRemoved += removed;
            if (removed > 0) graphsAffected++;
        } catch (Exception e) {
            errors.add(effectiveOntologyId + ": " + e.getMessage());
        }
        // 各实例命名图（规则随实例数据固化，须逐一删除）
        try {
            for (OntologyInstance inst : instanceRepository.findByOntologyId(effectiveOntologyId)) {
                if (inst.getGraphUri() == null || inst.getGraphUri().isBlank()) continue;
                try {
                    String tenantId = (inst.getTenantId() != null && !inst.getTenantId().isBlank())
                            ? inst.getTenantId() : resolveTenantId(inst.getGraphUri());
                    int removed = reasoningService.deleteSwrlRuleInGraph(tenantId, inst.getGraphUri(), ruleIri, removeInferred);
                    totalRemoved += removed;
                    if (removed > 0) graphsAffected++;
                } catch (Exception e) {
                    errors.add(inst.getGraphUri() + ": " + e.getMessage());
                }
            }
        } catch (Exception e) {
            errors.add("查询实例失败: " + e.getMessage());
        }

        if (totalRemoved == 0) {
            return McpToolCallResponse.error("未在 TDB2 中找到该规则（ruleIri 不匹配任何 swrl:Imp）：" + ruleIri
                    + "。请先用 get_ontology_schema 确认规则的完整 IRI。");
        }

        // 删除成功后记决策审计（DELETE，与 knowledge_update 的删除决策同口径，供「决策审计」追踪）
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
        recordSwrlRuleDeleteDecision(targetId, ruleIri, removeInferred, totalRemoved, graphsAffected, instruction, durationMs);

        StringBuilder sb = new StringBuilder();
        sb.append("已删除 SWRL 规则定义：").append(ruleIri).append("\n");
        sb.append("- 命中命名图数：").append(graphsAffected).append("\n");
        sb.append("- 删除规则三元组数：").append(totalRemoved).append("\n");
        sb.append("- 推断结果：").append(removeInferred ? "已同时清除该规则推导出的推断结果" : "保留（仅删规则定义）").append("\n");
        if (!errors.isEmpty()) {
            sb.append("- 部分图删除失败：").append(String.join("; ", errors)).append("\n");
        }
        return McpToolCallResponse.success(sb.toString());
    }

    /**
     * datasource_query：通过平台网关查询关系型数据源（仅 SELECT，租户级 READ + 表/列级 IAM 校验）。
     * 与 /query-sql 同口径鉴权，堵住「agent 经外部 MCP 直连数据库绕过数据策略」的口子。
     */
    private McpToolCallResponse executeDatasourceQuery(Map<String, Object> args) {
        String datasourceId = (String) args.get("datasource_id");
        String sql = (String) args.get("sql");
        if (datasourceId == null || datasourceId.isBlank()) {
            return McpToolCallResponse.error("参数 datasource_id 不能为空");
        }
        if (sql == null || sql.isBlank()) {
            return McpToolCallResponse.error("参数 sql 不能为空");
        }
        if (!sql.trim().regionMatches(true, 0, "SELECT", 0, 6)) {
            return McpToolCallResponse.error("仅允许 SELECT 查询语句");
        }
        try {
            com.ontomind.connector.model.DataSource ds = dataSourceService.getById(datasourceId);
            // 租户级 READ（堵内部直连越权）
            sparqlGuard.checkRead(ds.getTenantId());
            // 表/列级数据策略（fail-closed）
            datasourceGuard.checkQuerySql(datasourceId, sql);
        } catch (Exception e) {
            return McpToolCallResponse.error(e.getMessage());
        }
        try {
            com.ontomind.connector.service.DataSourceService.KeysetDataResult result =
                    dataSourceService.queryWithCustomSql(datasourceId, sql);
            List<Map<String, Object>> rows = result.rows() == null ? List.of() : result.rows();
            List<String> columns = result.columns() == null ? List.of() : result.columns();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("columns", columns);
            body.put("rows", rows);
            body.put("hasMore", result.hasMore());
            return McpToolCallResponse.success(objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            log.warn("datasource_query 执行失败: datasource={}, error={}", datasourceId, e.getMessage());
            return McpToolCallResponse.error("查询失败: " + e.getMessage());
        }
    }

    /** list_datasources：列出关系型数据源（ID/名称/类型/状态），供 datasource_query 获取数据源 ID。 */
    private McpToolCallResponse executeListDatasources() {
        try {
            List<com.ontomind.connector.model.DataSource> list = dataSourceService.list("default", null);
            // 会话级数据源收口：范围化 token（智能体勾选了数据库）只返回白名单内的数据源，
            // 与 /api/v1/datasources 列表端点同口径，堵住「经 MCP 枚举未勾选库元数据」的口子。
            Set<String> scope = datasourceGuard.resolveDatasourceScope();
            if (scope != null) {
                list = list.stream().filter(ds -> scope.contains(ds.getId())).toList();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (com.ontomind.connector.model.DataSource ds : list) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", ds.getId());
                item.put("name", ds.getName());
                item.put("type", ds.getType() == null ? null : ds.getType().name());
                item.put("status", ds.getStatus() == null ? null : ds.getStatus().name());
                item.put("tenantId", ds.getTenantId());
                out.add(item);
            }
            return McpToolCallResponse.success(objectMapper.writeValueAsString(out));
        } catch (Exception e) {
            log.warn("list_datasources 失败: {}", e.getMessage());
            return McpToolCallResponse.error("获取数据源列表失败: " + e.getMessage());
        }
    }

    /**
     * best-effort 记录 SWRL 规则删除决策（DELETE），失败仅告警，绝不阻塞删除主链路。
     */
    private void recordSwrlRuleDeleteDecision(String targetId, String ruleIri, boolean removeInferred,
                                              int removedTriples, int graphsAffected, String instruction, long durationMs) {
        try {
            DecisionRecordRequest req = new DecisionRecordRequest();
            req.setInstanceId(targetId);
            req.setType(Decision.TYPE_DELETE);
            req.setActorType("agent");
            req.setActorId("hermes");

            try {
                Optional<OntologyInstance> instOpt = instanceRepository.findById(targetId);
                if (instOpt.isPresent()) {
                    OntologyInstance inst = instOpt.get();
                    if (inst.getTenantId() != null) req.setTenantId(inst.getTenantId());
                    if (inst.getGraphUri() != null) req.setInstanceGraphUri(inst.getGraphUri());
                }
            } catch (Exception ignored) {}

            Map<String, Object> scenario = new LinkedHashMap<>();
            if (instruction != null && !instruction.isBlank()) {
                scenario.put("instruction", truncate(instruction, 500));
            }
            scenario.put("ruleIri", ruleIri);
            scenario.put("removeInferred", removeInferred);
            req.setScenario(scenario);

            Map<String, Object> reasoning = new LinkedHashMap<>();
            reasoning.put("executor", "hermes-mcp");
            reasoning.put("tool", "delete_swrl_rule");
            reasoning.put("ruleIri", ruleIri);
            req.setReasoning(reasoning);

            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("removedTriples", removedTriples);
            outcome.put("graphsAffected", graphsAffected);
            outcome.put("removeInferred", removeInferred);
            req.setOutcome(outcome);

            req.setConfidence(java.math.BigDecimal.ONE);
            req.setDurationMs(durationMs);

            String modelKey = resolveModelKey();
            if (modelKey != null && !modelKey.isBlank()) {
                req.setModel(modelKey.contains("::") ? modelKey.substring(modelKey.indexOf("::") + 2) : modelKey);
            }
            String taskId = resolveTaskId();
            if (taskId != null && !taskId.isBlank()) {
                req.setTaskId(taskId);
            }

            decisionService.record(req);
            log.info("[Decision] MCP delete_swrl_rule 已记录 DELETE: ruleIri={}, removeInferred={}, graphsAffected={}",
                    ruleIri, removeInferred, graphsAffected);
        } catch (Exception e) {
            log.warn("[Decision] MCP delete_swrl_rule 记录失败（忽略）: {}", e.getMessage());
        }
    }

    // ==================== 只读工具短 TTL 结果缓存 ====================

    private McpToolCallResponse cachedGet(String name, Map<String, Object> args) {
        int ttl = cacheTtlSeconds();
        if (ttl <= 0) return null;
        String key = cacheKey(name, args);
        CachedToolResult cached = toolResultCache.get(key);
        if (cached == null) return null;
        if (cached.expiresAt < System.currentTimeMillis()) {
            toolResultCache.remove(key);
            return null;
        }
        // 返回防御性副本，避免下游修改（content 列表 / 元素）污染缓存中的共享实例
        return copyResponse(cached.response);
    }

    /** 深拷贝缓存响应（content 列表与每个 McpContent 均新建），隔离缓存与调用方 */
    private McpToolCallResponse copyResponse(McpToolCallResponse r) {
        if (r == null) return null;
        List<McpContent> content = new ArrayList<>();
        if (r.getContent() != null) {
            for (McpContent c : r.getContent()) {
                content.add(copyContent(c));
            }
        }
        return McpToolCallResponse.builder()
                .content(content)
                .isError(r.isError())
                .build();
    }

    private McpContent copyContent(McpContent c) {
        if (c == null) return null;
        return McpContent.builder()
                .type(c.getType())
                .text(c.getText())
                .data(c.getData())
                .mimeType(c.getMimeType())
                .uri(c.getUri())
                .build();
    }

    private void cachePut(String name, Map<String, Object> args, McpToolCallResponse response) {
        int ttl = cacheTtlSeconds();
        if (ttl <= 0) return;
        if (toolResultCache.size() >= CACHE_MAX_ENTRIES) {
            toolResultCache.clear();
        }
        toolResultCache.put(cacheKey(name, args),
                new CachedToolResult(response, System.currentTimeMillis() + ttl * 1000L));
    }

    private void invalidateToolCache() {
        if (!toolResultCache.isEmpty()) {
            toolResultCache.clear();
            log.info("MCP 只读缓存已失效（写操作触发）");
        }
    }

    private String cacheKey(String name, Map<String, Object> args) {
        // 只读结果缓存必须按主体隔离：不同用户（或服务主体 vs 转发用户）IAM 过滤口径不同，
        // 同 (工具,参数) 命中同一缓存会跨主体泄漏越权数据。
        String subjectKey;
        try {
            com.ontomind.iam.Subject s = currentSubject.resolve();
            subjectKey = (s == null || s.anonymous()) ? "anon"
                    : (s.servicePrincipal() ? "svc:" + s.id() : "user:" + s.id());
        } catch (Exception e) {
            subjectKey = "unknown";
        }
        // list_ontologies 结果受请求级 scope（?ontology_id=xxx）影响，缓存键需带上 scope
        if ("list_ontologies".equals(name)) {
            McpRequestContext ctx = requestContextProvider.getIfAvailable();
            String scope = ctx != null ? ctx.getScopedOntologyId() : null;
            return name + "::" + subjectKey + "::" + (scope == null ? "*" : scope);
        }
        return name + "::" + subjectKey + "::" + canonicalArgs(args);
    }

    private String canonicalArgs(Map<String, Object> args) {
        Map<String, Object> sorted = new TreeMap<>(args == null ? Map.of() : args);
        try {
            return objectMapper.writeValueAsString(sorted);
        } catch (Exception e) {
            return String.valueOf(sorted);
        }
    }

    private int cacheTtlSeconds() {
        long now = System.currentTimeMillis();
        if (cachedTtlSeconds >= 0 && (now - ttlLoadedAt) < TTL_REFRESH_MILLIS) {
            return cachedTtlSeconds;
        }
        cachedTtlSeconds = systemConfigService.getInt("mcp.cache.ttl-seconds", 300);
        ttlLoadedAt = now;
        return cachedTtlSeconds;
    }

    /**
     * 执行 SPARQL 查询
     */
    private McpToolCallResponse executeSparqlQuery(Map<String, Object> args) {
        String instanceId = (String) args.get("instance_id");
        String ontologyId = (String) args.get("ontology_id");
        String query = (String) args.get("query");
        int defaultLimit = systemConfigService.getInt("mcp.sparql.default-limit", 5000);
        int maxLimit = systemConfigService.getInt("mcp.sparql.max-limit", 100000);
        int limit = args.containsKey("limit") ? ((Number) args.get("limit")).intValue() : defaultLimit;
        limit = Math.min(limit, maxLimit); // 最大限制

        // 验证参数：instance_id 优先，降级到 ontology_id
        String targetId = (instanceId != null && !instanceId.isBlank()) ? instanceId : ontologyId;
        if (targetId == null || targetId.isBlank()) {
            return McpToolCallResponse.error("参数 instance_id 或 ontology_id 至少提供一个");
        }
        if (query == null || query.isBlank()) {
            return McpToolCallResponse.error("参数 query 不能为空");
        }

        // 自动补全默认前缀（LLM 生成的 SPARQL 可能用 :property 但没声明 PREFIX :）
        // 仅在「未声明空前缀」且「正文真正使用空前缀 :LocalName」时注入；
        // 用负向后瞻排除 ont:/rdf:/xsd:/http:// 等带名前缀，避免误触发。
        if (!DEFAULT_PREFIX_DECL_PATTERN.matcher(query).find()
                && DEFAULT_PREFIX_USE_PATTERN.matcher(query).find()) {
            query = "PREFIX : <http://ontomind.org/ontology#>\n" + query;
            log.info("SPARQL 自动补全默认前缀 PREFIX : <http://ontomind.org/ontology#>");
        }

        // 服务端注入 LIMIT：防止智能体生成无 LIMIT 的宽查询导致全量物化 OOM
        String queryForPrefixes = query;
        query = injectSparqlLimit(query, maxLimit);

        // 聚合查询开关（mcp.sparql.aggregate-enabled，默认开=支持聚合，直接在线执行）：关闭时才启用拦截。
        // COUNT/DISTINCT/GROUP BY 类查询在超大实例库上会在线全量扫描/物化后超时（ARQ 先物化再去重/排序，
        // LIMIT 在聚合之后才应用）。拦截时改为直接回加载时已持久化的预聚合摘要（instanceCount/classStats/
        // propertyStats），从根上杜绝 chat 侧「数实例/数属性」聚合 SPARQL 落到 TDB2；开启时所有聚合查询走
        // 正常在线执行。解析失败或无法预聚合（未持久化）时回落到正常执行路径。
        if (!systemConfigService.getBoolean("mcp.sparql.aggregate-enabled", true)) {
            McpToolCallResponse aggAnswer = tryAnswerAggregateFromPersisted(targetId, query);
            if (aggAnswer != null) {
                return aggAnswer;
            }
        }

        try {
            // 解析ID到TDB2有效模型名（instance_id 优先，与 OntologyController 相同的解析逻辑）
            String effectiveModelName = resolveEffectiveModelName(targetId);
            // chat 侧收紧超时（默认 10s）：坏查询快速失败供 LLM 重写，而非熬满全局 30s
            int timeoutMs = systemConfigService.getInt("mcp.sparql.timeout-ms", 10000);
            ReasoningService.SparqlQueryResult result =
                    reasoningService.executeSparqlQuery(resolveTenantId(effectiveModelName), effectiveModelName, query, timeoutMs);

            // 如果查询失败（模型为空），尝试自动加载 TTL 到 TDB2
            if (!result.isSuccess() && result.getErrorMessage() != null
                    && result.getErrorMessage().contains("本体未加载到 TDB2")) {
                tryAutoLoadTtl(targetId, effectiveModelName);
                result = reasoningService.executeSparqlQuery(resolveTenantId(effectiveModelName), effectiveModelName, query, timeoutMs);
            }

            if (!result.isSuccess()) {
                return McpToolCallResponse.error("SPARQL 查询失败: " + result.getErrorMessage());
            }

            // 格式化结果为 Markdown 表格（去重 + IRI 紧凑化 + 0 行/schema 扫描提示，压缩上下文）
            StringBuilder sb = new StringBuilder();
            sb.append("## SPARQL 查询结果\n\n");
            sb.append("共 ").append(result.getResultCount()).append(" 条结果\n\n");

            if (!result.getResults().isEmpty()) {
                // 表头
                sb.append("| ").append(String.join(" | ", result.getVariables())).append(" |\n");
                sb.append("|").append(result.getVariables().stream()
                        .map(v -> "---").collect(Collectors.joining("|"))).append("|\n");

                // 数据行：同一行内容去重（部分查询因多值关联产生完全重复行，如规则×单位换算）
                int cellTruncate = systemConfigService.getInt("mcp.sparql.cell-truncate", 1000);
                Map<String, String> prefixMap = extractSparqlPrefixes(queryForPrefixes);
                Set<String> seenRows = new HashSet<>();
                int rowCount = 0;
                int skippedDup = 0;
                for (Map<String, String> row : result.getResults()) {
                    List<String> rawVals = new ArrayList<>();
                    for (String var : result.getVariables()) {
                        String v = row.get(var);
                        rawVals.add(v == null ? "" : v);
                    }
                    String rowSig = String.join("\u0001", rawVals);
                    if (!seenRows.add(rowSig)) {
                        skippedDup++;
                        continue;
                    }
                    if (rowCount >= limit) break;
                    sb.append("| ");
                    for (String raw : rawVals) {
                        String value = compactSparqlValue(raw, prefixMap);
                        // 截断过长的值
                        if (value.length() > cellTruncate) {
                            value = value.substring(0, cellTruncate) + "...";
                        }
                        sb.append(escapeMarkdown(value)).append(" | ");
                    }
                    sb.append("\n");
                    rowCount++;
                }
                if (skippedDup > 0) {
                    sb.append("\n*已去除 ").append(skippedDup).append(" 条重复行*\n");
                }

                if (result.getResultCount() > limit) {
                    sb.append("\n*结果已截断，显示前 ").append(limit).append(" 条*\n");
                }
            } else {
                sb.append("*查询无结果*\n");
                sb.append("\n> 提示：先确认过滤列的取值/非空（可用 SELECT DISTINCT ?列 LIMIT 20 或 get_property_info/describe_class 查列定义），不要连续盲猜同一列；聚合计数优先用 get_statistics / ontology_overview。\n");
            }
            if (looksLikeSchemaScanSparql(query)) {
                sb.append("\n> 提示：本次是类/属性结构扫描。后续请优先用 search_concepts / describe_class / get_ontology_schema / get_property_info，避免全量属性 SPARQL 扫描。\n");
            }

            // 规则命中摘要：告诉智能体该结果由哪些规则推导（供溯源/解释）
            if (result.getMatchedRules() != null && !result.getMatchedRules().isEmpty()) {
                sb.append("\n## 命中规则\n\n");
                sb.append("本次查询触发以下规则（反向链推导）：\n");
                for (String r : result.getMatchedRules()) {
                    sb.append("- ").append(r).append("\n");
                }
            }

            return McpToolCallResponse.success(sb.toString());
        } catch (Exception e) {
            log.error("SPARQL 查询执行失败", e);
            return McpToolCallResponse.error("查询执行失败: " + e.getMessage());
        }
    }

    /**
     * 聚合统计查询拦截：识别 COUNT/DISTINCT/GROUP BY 的 SELECT 查询，改从加载时持久化的
     * 预聚合数据（instanceCount/classStats/propertyStats）直接合成答案，避免超大实例库在线
     * 聚合超时（ARQ 先物化再去重/排序，LIMIT 在聚合之后才应用）。非聚合查询、解析失败、
     * 或预聚合数据缺失时返回 null（回落到正常 TDB2 执行）。
     */
    private McpToolCallResponse tryAnswerAggregateFromPersisted(String targetId, String query) {
        try {
            Query q = QueryFactory.create(query);
            if (!q.isSelectType()) return null;
            if (!q.hasAggregators() && !q.hasGroupBy()) return null;
        } catch (Exception e) {
            return null;
        }

        // IAM 实例级读授权：聚合拦截直接返回持久化统计，与正常 SPARQL 路径（executeSparqlQueryInternal）
        // 同口径鉴权，否则「关闭 mcp.sparql.aggregate-enabled」时聚合查询绕过 checkInstanceRead 越权读统计。
        String modelName;
        String tenantId;
        try {
            modelName = resolveEffectiveModelName(targetId);
            tenantId = resolveTenantId(modelName);
            sparqlGuard.checkInstanceRead(tenantId, modelName);
        } catch (Exception e) {
            // 无权限/解析失败：作为工具错误回传 LLM（与正常路径一致），而非吞掉静默放行
            return McpToolCallResponse.error(e.getMessage());
        }

        Long instCount = readPersistedInstanceCount(targetId);
        // IAM 谓词/类级读侧过滤：持久化统计无 IAM 上下文，须隐藏被 DENY / 未放行 ALLOW 的类与谓词
        List<Map<String, String>> classStats = sparqlGuard.filterClassStats(readPersistedClassStats(targetId), tenantId, modelName);
        List<Map<String, String>> propStats = sparqlGuard.filterPredicateStats(readPersistedPropertyStats(targetId), tenantId, modelName);
        // 预聚合数据完全缺失（尚未实例化/未持久化）：回落到正常执行（小本体在线聚合可接受）
        if (instCount == null && (classStats == null || classStats.isEmpty())
                && (propStats == null || propStats.isEmpty())) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 本体统计（预聚合，全局口径）\n\n");
        sb.append("> 该聚合查询已由服务端用加载时持久化的统计直接回答，未在大库上执行在线 COUNT/GROUP BY。\n");
        sb.append("> 以下为全局统计（总实例数 + 各类实例数 + 业务属性频次）；若你的问题针对特定实体/类/属性的局部统计，请改用 get_individual_details 或去掉聚合的 SPARQL 明细查询。\n\n");
        // 实例图刚被 knowledge_update 直写时统计缓存已标记陈旧、后台重算中：明确提示，避免把旧数当最新答案
        if (isPersistedStatsStale(targetId)) {
            sb.append("> ⚠ 实例数据刚发生写入/删除，服务端正在后台重算统计，以下数字可能滞后；稍后重新查询可获取最新值。\n\n");
        }
        if (instCount != null) {
            sb.append("**实例总数**: ").append(String.format("%,d", instCount)).append("\n\n");
        }
        if (classStats != null && !classStats.isEmpty()) {
            sb.append("### 各类实例数（按实例数降序，Top ").append(Math.min(20, classStats.size())).append("）\n");
            int shown = 0;
            for (Map<String, String> row : classStats) {
                if (shown >= 20) break;
                String type = row.get("type");
                String label = row.get("label");
                String count = row.get("count");
                String shortType = shortenIri(type);
                String displayLabel = (label != null && !label.isBlank())
                        ? label : (shortType != null && !shortType.isBlank() ? shortType : (type != null ? type : "?"));
                String countStr = (count != null && !count.isBlank()) ? count : "0";
                sb.append("- ").append(displayLabel).append(" (`").append(shortType).append("`) — ")
                  .append(countStr).append(" 实例\n");
                shown++;
            }
            sb.append("\n");
        }
        if (propStats != null && !propStats.isEmpty()) {
            sb.append("### 业务属性频次（按频次降序，Top ").append(Math.min(20, propStats.size())).append("）\n");
            int shown = 0;
            for (Map<String, String> row : propStats) {
                if (shown >= 20) break;
                String prop = row.get("property");
                String label = row.get("label");
                String count = row.get("count");
                String shortProp = shortenIri(prop);
                String displayLabel = (label != null && !label.isBlank())
                        ? label : (shortProp != null && !shortProp.isBlank() ? shortProp : (prop != null ? prop : "?"));
                String countStr = (count != null && !count.isBlank()) ? count : "0";
                sb.append("- ").append(displayLabel).append(" (`").append(shortProp).append("`) — ")
                  .append(countStr).append(" 次\n");
                shown++;
            }
        }
        return McpToolCallResponse.success(sb.toString());
    }

    /**
     * 获取本体 Schema
     */
    private McpToolCallResponse getOntologySchema(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String classScope = args.get("class") != null ? String.valueOf(args.get("class")).trim() : "";
        String keywordScope = args.get("keyword") != null ? String.valueOf(args.get("keyword")).trim() : "";
        boolean includeProperties = Boolean.TRUE.equals(args.get("include_properties"));
        boolean includeRules = args.get("include_rules") == null || !Boolean.FALSE.equals(args.get("include_rules"));
        final String kwLower = keywordScope.toLowerCase(Locale.ROOT);
        final String clsScopeLower = classScope.toLowerCase(Locale.ROOT);

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }

        try {
            // 在事务中执行查询
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                // 获取所有类
                List<Map<String, String>> classes = new ArrayList<>();
                String classQuery = """
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?class ?label ?comment WHERE {
                      ?class a owl:Class .
                      OPTIONAL { ?class rdfs:label ?label }
                      OPTIONAL { ?class rdfs:comment ?comment }
                    }
                    ORDER BY ?label
                    """;

                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(classQuery), model);
                ResultSet rs = qe.execSelect();
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    Map<String, String> cls = new LinkedHashMap<>();
                    String iri = sol.getResource("class").getURI();
                    // 过滤掉 owl:Thing 等内置类
                    if (iri != null && !iri.startsWith("http://www.w3.org/2002/07/owl")) {
                        cls.put("iri", iri);
                        cls.put("label", sol.getLiteral("label") != null ? sol.getLiteral("label").getString() : "");
                        cls.put("comment", sol.getLiteral("comment") != null ? sol.getLiteral("comment").getString() : "");
                        classes.add(cls);
                    }
                }
                qe.close();

                // 获取所有属性
                List<Map<String, String>> properties = new ArrayList<>();
                String propQuery = """
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?prop ?label ?comment ?domain ?range ?type WHERE {
                      { ?prop a owl:ObjectProperty } UNION { ?prop a owl:DatatypeProperty }
                      OPTIONAL { ?prop rdfs:label ?label }
                      OPTIONAL { ?prop rdfs:comment ?comment }
                      OPTIONAL { ?prop rdfs:domain ?domain }
                      OPTIONAL { ?prop rdfs:range ?range }
                      OPTIONAL { ?prop a ?type }
                    }
                    ORDER BY ?label
                    """;

                qe = QueryExecutionFactory.create(QueryFactory.create(propQuery), model);
                rs = qe.execSelect();
                Set<String> seenProps = new HashSet<>();
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    String iri = sol.getResource("prop").getURI();
                    if (iri != null && !seenProps.contains(iri)) {
                        seenProps.add(iri);
                        Map<String, String> prop = new LinkedHashMap<>();
                        prop.put("iri", iri);
                        prop.put("label", sol.getLiteral("label") != null ? sol.getLiteral("label").getString() : "");
                        prop.put("comment", sol.getLiteral("comment") != null ? sol.getLiteral("comment").getString() : "");
                        prop.put("domain", sol.getResource("domain") != null ? shortenIri(sol.getResource("domain").getURI()) : "");
                        prop.put("range", sol.getResource("range") != null ? shortenIri(sol.getResource("range").getURI()) : "");
                        properties.add(prop);
                    }
                }
                qe.close();

                // 范围过滤：默认只给类列表 + 属性按类汇总 + 规则；传 class/keyword/include_properties 才展开属性明细
                List<Map<String, String>> shownClasses = new ArrayList<>();
                Set<String> matchedClassIris = new HashSet<>();
                Set<String> matchedClassLabels = new HashSet<>();
                for (Map<String, String> cls : classes) {
                    String iri = cls.get("iri");
                    String label = cls.get("label");
                    String comment = cls.get("comment");
                    boolean match = true;
                    if (!clsScopeLower.isEmpty()) {
                        match = (iri != null && iri.toLowerCase(Locale.ROOT).equals(clsScopeLower))
                                || (iri != null && iri.toLowerCase(Locale.ROOT).contains(clsScopeLower))
                                || (label != null && label.toLowerCase(Locale.ROOT).contains(clsScopeLower))
                                || (localName(iri).toLowerCase(Locale.ROOT).contains(clsScopeLower));
                    }
                    if (match && !kwLower.isEmpty()) {
                        String hay = ((iri == null ? "" : iri) + " "
                                + (label == null ? "" : label) + " "
                                + (comment == null ? "" : comment)).toLowerCase(Locale.ROOT);
                        match = hay.contains(kwLower);
                    }
                    if (match) {
                        shownClasses.add(cls);
                        if (iri != null) matchedClassIris.add(iri);
                        if (label != null && !label.isEmpty()) matchedClassLabels.add(label);
                    }
                }

                boolean scoped = !classScope.isEmpty() || !keywordScope.isEmpty();
                boolean showPropertyDetails = scoped || includeProperties;
                List<Map<String, String>> shownProps = new ArrayList<>();
                if (showPropertyDetails) {
                    for (Map<String, String> prop : properties) {
                        String iri = prop.get("iri");
                        String label = prop.get("label");
                        String comment = prop.get("comment");
                        String domain = prop.get("domain");
                        boolean match = true;
                        if (!classScope.isEmpty()) {
                            boolean inClass = false;
                            if (domain != null && (matchedClassIris.contains(domain) || matchedClassIris.contains(expandIri(domain)))) {
                                inClass = true;
                            }
                            if (!inClass && iri != null) {
                                for (String clsIri : matchedClassIris) {
                                    if (clsIri != null && (iri.equals(clsIri + "__") || iri.startsWith(clsIri + "__"))) {
                                        inClass = true;
                                        break;
                                    }
                                }
                            }
                            // 类未命中时兜底按属性 label/comment/IRI 关键字匹配
                            if (!inClass && matchedClassIris.isEmpty()) {
                                String hay = ((iri == null ? "" : iri) + " "
                                        + (label == null ? "" : label) + " "
                                        + (comment == null ? "" : comment)).toLowerCase(Locale.ROOT);
                                inClass = hay.contains(clsScopeLower);
                            }
                            match = inClass;
                        }
                        if (match && !kwLower.isEmpty()) {
                            String hay = ((iri == null ? "" : iri) + " "
                                    + (label == null ? "" : label) + " "
                                    + (comment == null ? "" : comment)).toLowerCase(Locale.ROOT);
                            match = hay.contains(kwLower);
                        }
                        if (match) shownProps.add(prop);
                    }
                }

                StringBuilder sb = new StringBuilder();
                sb.append("# 本体结构: `").append(ontologyId).append("`");
                if (scoped) {
                    sb.append("（范围");
                    if (!classScope.isEmpty()) sb.append(" class=").append(classScope);
                    if (!keywordScope.isEmpty()) sb.append(" keyword=").append(keywordScope);
                    sb.append("）");
                }
                sb.append("\n\n");

                sb.append("## 类 (").append(scoped ? ("匹配 " + shownClasses.size() + " / 总 " + classes.size()) : classes.size()).append(")\n\n");
                if (shownClasses.isEmpty()) {
                    sb.append(scoped ? "未匹配到类（可换关键词/IRI，或用 ontology_overview 看类清单）。\n" : "*暂无类定义*\n");
                } else {
                    int maxListClasses = systemConfigService.getInt("mcp.schema.max-classes", 100);
                    int listedCls = 0;
                    for (Map<String, String> cls : shownClasses) {
                        if (maxListClasses > 0 && listedCls >= maxListClasses) break;
                        String label = cls.get("label");
                        String iri = shortenIri(cls.get("iri"));
                        sb.append("- **").append(label.isEmpty() ? iri : label).append("**");
                        if (!label.isEmpty()) sb.append(" (`").append(iri).append("`)");
                        if (!cls.get("comment").isEmpty()) sb.append(" — ").append(truncate(cls.get("comment"), 80));
                        sb.append("\n");
                        listedCls++;
                    }
                    if (shownClasses.size() > listedCls) {
                        sb.append("\n*类有 ").append(shownClasses.size()).append(" 个，仅列出前 ")
                          .append(listedCls).append(" 个；请用 keyword=... 缩小范围。*\n");
                    }
                }

                int maxListProps = systemConfigService.getInt("mcp.schema.max-properties", 200);
                if (!showPropertyDetails) {
                    // 默认只给汇总，不一次性展开全部属性
                    sb.append("\n## 属性 (总 ").append(properties.size()).append(")\n\n");
                    if (properties.isEmpty()) {
                        sb.append("*暂无属性定义*\n");
                    } else {
                        Map<String, String> classLabels = new HashMap<>();
                        for (Map<String, String> cls : classes) {
                            String cl = cls.get("label");
                            classLabels.put(cls.get("iri"), (cl == null || cl.isEmpty()) ? localName(cls.get("iri")) : cl);
                        }
                        Map<String, Integer> domainCounts = new LinkedHashMap<>();
                        for (Map<String, String> prop : properties) {
                            String domain = prop.get("domain");
                            String key = (domain == null || domain.isEmpty()) ? "(未指定定义域)"
                                    : classLabels.getOrDefault(domain, domain);
                            domainCounts.merge(key, 1, Integer::sum);
                        }
                        sb.append("属性明细已省略；按范围查询请传 `class=<类IRI/标签>` 或 `keyword=<关键字>`，或 `include_properties=true` 展开全部（受上限约束），也可用 `describe_class`。\n\n");
                        sb.append("按定义域类计数：\n");
                        domainCounts.entrySet().stream()
                                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                                .forEach(e -> sb.append("- ").append(e.getKey())
                                        .append(": ").append(e.getValue()).append(" 个属性\n"));
                    }
                } else {
                    sb.append("\n## 属性 (").append(shownProps.size());
                    if (scoped) sb.append(" 匹配 / 总 ").append(properties.size());
                    sb.append(")\n\n");
                    if (shownProps.isEmpty()) {
                        sb.append("未匹配到属性（可换 class/keyword，或先用 describe_class 查看类）。\n");
                    } else {
                        int listed = 0;
                        for (Map<String, String> prop : shownProps) {
                            if (maxListProps > 0 && listed >= maxListProps) break;
                            String label = prop.get("label");
                            String iri = shortenIri(prop.get("iri"));
                            sb.append("- **").append(label.isEmpty() ? iri : label).append("**");
                            if (!label.isEmpty()) sb.append(" (`").append(iri).append("`)");
                            String domain = prop.get("domain");
                            String range = prop.get("range");
                            if (!domain.isEmpty() || !range.isEmpty()) {
                                sb.append(" [").append(domain.isEmpty() ? "?" : domain);
                                sb.append(" → ").append(range.isEmpty() ? "?" : range).append("]");
                            }
                            sb.append("\n");
                            listed++;
                        }
                        if (shownProps.size() > listed) {
                            sb.append("\n*匹配到 ").append(shownProps.size()).append(" 个属性，仅列出前 ")
                              .append(listed).append(" 个；请用更精确的 keyword/class 缩小范围。*\n");
                        }
                    }
                }

                // 查询 SWRL 规则
                List<Map<String, String>> rules = new ArrayList<>();
                String ruleQuery = """
                    PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?rule ?label ?comment WHERE {
                      ?rule a swrl:Imp .
                      OPTIONAL { ?rule rdfs:label ?label }
                      OPTIONAL { ?rule rdfs:comment ?comment }
                    }
                    ORDER BY ?label
                    """;

                QueryExecution rqe = QueryExecutionFactory.create(QueryFactory.create(ruleQuery), model);
                ResultSet rrs = rqe.execSelect();
                while (rrs.hasNext()) {
                    QuerySolution sol = rrs.next();
                    Map<String, String> rule = new LinkedHashMap<>();
                    String iri = sol.getResource("rule").getURI();
                    rule.put("iri", iri);
                    rule.put("label", sol.getLiteral("label") != null ? sol.getLiteral("label").getString() : "");
                    rule.put("comment", sol.getLiteral("comment") != null ? sol.getLiteral("comment").getString() : "");
                    rules.add(rule);
                }
                rqe.close();

                if (includeRules) {
                    List<Map<String, String>> shownRules = new ArrayList<>();
                    for (Map<String, String> rule : rules) {
                        String label = rule.get("label");
                        String iri = rule.get("iri");
                        String comment = rule.get("comment");
                        boolean match = true;
                        String hay = ((iri == null ? "" : iri) + " "
                                + (label == null ? "" : label) + " "
                                + (comment == null ? "" : comment)).toLowerCase(Locale.ROOT);
                        if (!kwLower.isEmpty()) match = hay.contains(kwLower);
                        if (match && !clsScopeLower.isEmpty()) {
                            boolean classRule = hay.contains(clsScopeLower);
                            for (String lbl : matchedClassLabels) {
                                if (lbl != null && !lbl.isEmpty() && hay.contains(lbl.toLowerCase(Locale.ROOT))) {
                                    classRule = true;
                                    break;
                                }
                            }
                            match = classRule;
                        }
                        if (match) shownRules.add(rule);
                    }
                    sb.append("\n## SWRL 规则 (").append(scoped ? ("匹配 " + shownRules.size() + " / 总 " + rules.size()) : rules.size()).append(")\n\n");
                    if (shownRules.isEmpty()) {
                        sb.append(scoped ? "*该范围内未匹配到 SWRL 规则*\n" : "*暂无 SWRL 规则*\n");
                    } else {
                        for (Map<String, String> rule : shownRules) {
                            String label = rule.get("label");
                            String iri = shortenIri(rule.get("iri"));
                            sb.append("- **").append(label.isEmpty() ? iri : label).append("**");
                            if (!label.isEmpty()) sb.append(" (`").append(iri).append("`)");
                            if (!rule.get("comment").isEmpty()) sb.append(" — ").append(truncate(rule.get("comment"), 100));
                            sb.append("\n");
                        }
                    }
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId + "\n\n请先确保本体已导入到知识库。");
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取本体 Schema 失败", e);
            return McpToolCallResponse.error("获取 Schema 失败: " + e.getMessage());
        }
    }

    /**
     * 搜索概念
     */
    private McpToolCallResponse searchConcepts(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String keyword = (String) args.get("keyword");
        int limit = args.containsKey("limit") ? ((Number) args.get("limit")).intValue() : 10;

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (keyword == null || keyword.isBlank()) {
            return McpToolCallResponse.error("参数 keyword 不能为空");
        }
        final String kw = escapeSparql(keyword);

        try {
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                // 第一轮：标准 owl:Class 匹配（快、噪音少）
                String query = String.format("""
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT DISTINCT ?class ?label ?comment WHERE {
                      ?class a owl:Class .
                      OPTIONAL { ?class rdfs:label ?label }
                      OPTIONAL { ?class rdfs:comment ?comment }
                      FILTER(
                        CONTAINS(LCASE(COALESCE(?label, "")), LCASE("%s")) ||
                        CONTAINS(LCASE(COALESCE(?comment, "")), LCASE("%s")) ||
                        CONTAINS(LCASE(STR(?class)), LCASE("%s"))
                      )
                    }
                    LIMIT %d
                    """, kw, kw, kw, limit);

                List<Map<String, String>> matches = queryConcepts(model, query);

                // 兜底：部分本体（如指标字典类）未显式声明 owl:Class，导致上面查不到。
                // 退化为按 label/comment/IRI 匹配任意非属性/非规则资源，避免模型只能手写全量 SPARQL 扫描。
                if (matches.isEmpty()) {
                    String fallbackQuery = String.format("""
                        PREFIX owl: <http://www.w3.org/2002/07/owl#>
                        PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                        PREFIX swrl: <http://www.w3.org/2003/11/swrl#>
                        SELECT DISTINCT ?class ?label ?comment WHERE {
                          { ?class rdfs:label ?hitLabel }
                          UNION { ?class rdfs:comment ?hitComment }
                          UNION { ?class a owl:Class }
                          OPTIONAL { ?class rdfs:label ?label }
                          OPTIONAL { ?class rdfs:comment ?comment }
                          FILTER(isIRI(?class))
                          FILTER(
                            CONTAINS(LCASE(COALESCE(?label, "")), LCASE("%s")) ||
                            CONTAINS(LCASE(COALESCE(?comment, "")), LCASE("%s")) ||
                            CONTAINS(LCASE(STR(?class)), LCASE("%s"))
                          )
                          FILTER NOT EXISTS { ?class a owl:DatatypeProperty }
                          FILTER NOT EXISTS { ?class a owl:ObjectProperty }
                          FILTER NOT EXISTS { ?class a swrl:Imp }
                          FILTER(!CONTAINS(STR(?class), "__"))
                          FILTER(!CONTAINS(STR(?class), "ref_"))
                        }
                        LIMIT %d
                        """, kw, kw, kw, limit);
                    matches = queryConcepts(model, fallbackQuery);
                }

                StringBuilder sb = new StringBuilder();
                sb.append("## 概念搜索结果: \"").append(keyword).append("\"\n\n");

                int count = 0;
                for (Map<String, String> m : matches) {
                    count++;
                    String label = m.get("label") != null && !m.get("label").isEmpty()
                            ? m.get("label") : shortenIri(m.get("class"));
                    sb.append(count).append(". **").append(label).append("**\n");
                    sb.append("   - IRI: `").append(m.get("class")).append("`\n");
                    if (m.get("comment") != null && !m.get("comment").isEmpty()) {
                        sb.append("   - 描述: ").append(truncate(m.get("comment"), 120)).append("\n");
                    }
                    sb.append("\n");
                }

                if (count == 0) {
                    sb.append("未找到匹配的概念。\n\n建议：\n");
                    sb.append("- 尝试使用不同的关键词（如核心名词/缩写）\n");
                    sb.append("- 使用 `get_ontology_schema` 或 `ontology_overview` 查看所有可用概念\n");
                } else {
                    sb.append("提示：查看某个类/指标的全部字段与元数据，优先用 `describe_class`。\n");
                }
                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("概念搜索失败", e);
            return McpToolCallResponse.error("搜索失败: " + e.getMessage());
        }
    }

    private List<Map<String, String>> queryConcepts(Model model, String query) {
        List<Map<String, String>> matches = new ArrayList<>();
        QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
        try {
            ResultSet rs = qe.execSelect();
            while (rs.hasNext()) {
                QuerySolution sol = rs.next();
                Map<String, String> m = new LinkedHashMap<>();
                m.put("class", sol.getResource("class") != null ? sol.getResource("class").getURI() : "");
                m.put("label", sol.getLiteral("label") != null ? sol.getLiteral("label").getString() : "");
                m.put("comment", sol.getLiteral("comment") != null ? sol.getLiteral("comment").getString() : "");
                matches.add(m);
            }
        } finally {
            qe.close();
        }
        return matches;
    }

    /**
     * 紧凑类/指标详情：一次返回类标签、描述与全部属性（label / 本地名 / 注释），
     * 自动包含 <类IRI>__xxx 形式指标字典属性（如 __businessMeaning/__calculationLogic）。
     */
    private McpToolCallResponse describeClass(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String clsArg = (String) args.get("class");
        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (clsArg == null || clsArg.isBlank()) {
            return McpToolCallResponse.error("参数 class 不能为空（类的 IRI 或标签关键字）");
        }
        final String kw = escapeSparql(clsArg.trim());
        final String propKeyword = args.get("keyword") != null ? String.valueOf(args.get("keyword")).trim() : "";
        try {
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) return null;
                String targetIri = clsArg.trim();
                if (!(targetIri.startsWith("http://") || targetIri.startsWith("https://"))) {
                    // 按 IRI 精确或 label/IRI 包含定位类；优先最短 IRI（避免实例/属性误中）
                    String findQuery = String.format("""
                        PREFIX owl: <http://www.w3.org/2002/07/owl#>
                        PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                        SELECT DISTINCT ?c ?l WHERE {
                          { ?c rdfs:label ?hitLabel }
                          UNION { ?c rdfs:comment ?hitComment }
                          UNION { ?c a owl:Class }
                          OPTIONAL { ?c rdfs:label ?lbl }
                          BIND(COALESCE(?lbl, STR(?c)) AS ?l)
                          FILTER(isIRI(?c))
                          FILTER(STR(?c) = "%1$s" ||
                                 CONTAINS(LCASE(COALESCE(?lbl, "")), LCASE("%1$s")) ||
                                 CONTAINS(LCASE(STR(?c)), LCASE("%1$s")))
                          FILTER NOT EXISTS { ?c a owl:DatatypeProperty }
                          FILTER NOT EXISTS { ?c a owl:ObjectProperty }
                          FILTER NOT EXISTS { ?c a <http://www.w3.org/2003/11/swrl#Imp> }
                          FILTER(!CONTAINS(STR(?c), "__"))
                        }
                        ORDER BY STRLEN(STR(?c)) LIMIT 5
                        """, kw);
                    QueryExecution fqe = QueryExecutionFactory.create(QueryFactory.create(findQuery), model);
                    try {
                        ResultSet frs = fqe.execSelect();
                        if (frs.hasNext()) {
                            targetIri = frs.next().getResource("c").getURI();
                        }
                    } finally {
                        fqe.close();
                    }
                }
                final String clsIri = targetIri;

                String clsQuery = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?label ?comment WHERE {
                      OPTIONAL { <%s> rdfs:label ?label }
                      OPTIONAL { <%s> rdfs:comment ?comment }
                    } LIMIT 5
                    """, clsIri, clsIri);
                String clsLabel = "";
                String clsComment = "";
                QueryExecution cqe = QueryExecutionFactory.create(QueryFactory.create(clsQuery), model);
                try {
                    ResultSet crs = cqe.execSelect();
                    while (crs.hasNext()) {
                        QuerySolution sol = crs.next();
                        if (clsLabel.isEmpty() && sol.getLiteral("label") != null) clsLabel = sol.getLiteral("label").getString();
                        if (clsComment.isEmpty() && sol.getLiteral("comment") != null) clsComment = sol.getLiteral("comment").getString();
                    }
                } finally {
                    cqe.close();
                }

                String propQuery = String.format("""
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?prop ?label ?comment WHERE {
                      {
                        ?prop rdfs:domain <%1$s> .
                      } UNION {
                        ?prop a owl:DatatypeProperty .
                        FILTER(STRSTARTS(STR(?prop), CONCAT(STR(<%1$s>), "__")))
                      } UNION {
                        ?prop a owl:ObjectProperty .
                        FILTER(STRSTARTS(STR(?prop), CONCAT(STR(<%1$s>), "__")))
                      }
                      OPTIONAL { ?prop rdfs:label ?label }
                      OPTIONAL { ?prop rdfs:comment ?comment }
                    }
                    ORDER BY ?label
                    """, clsIri);
                Map<String, Map<String, String>> propMap = new LinkedHashMap<>();
                QueryExecution pqe = QueryExecutionFactory.create(QueryFactory.create(propQuery), model);
                try {
                    ResultSet prs = pqe.execSelect();
                    while (prs.hasNext()) {
                        QuerySolution sol = prs.next();
                        if (sol.getResource("prop") == null) continue;
                        String piri = sol.getResource("prop").getURI();
                        Map<String, String> pm = propMap.computeIfAbsent(piri, k -> {
                            Map<String, String> x = new LinkedHashMap<>();
                            x.put("iri", k);
                            x.put("label", "");
                            x.put("comment", "");
                            return x;
                        });
                        if (pm.get("label").isEmpty() && sol.getLiteral("label") != null) {
                            pm.put("label", sol.getLiteral("label").getString());
                        }
                        if (pm.get("comment").isEmpty() && sol.getLiteral("comment") != null) {
                            pm.put("comment", sol.getLiteral("comment").getString());
                        }
                    }
                } finally {
                    pqe.close();
                }

                if (!propKeyword.isEmpty()) {
                    String kwLower = propKeyword.toLowerCase(Locale.ROOT);
                    propMap.entrySet().removeIf(e -> {
                        Map<String, String> pm = e.getValue();
                        String hay = (pm.get("iri") + " " + pm.get("label") + " " + pm.get("comment"))
                                .toLowerCase(Locale.ROOT);
                        return !hay.contains(kwLower);
                    });
                }
                StringBuilder sb = new StringBuilder();
                String dispLabel = clsLabel.isEmpty() ? localName(clsIri) : clsLabel;
                sb.append("# 类详情: ").append(dispLabel).append("\n");
                sb.append("- IRI: `").append(clsIri).append("`\n");
                if (!clsComment.isEmpty()) {
                    sb.append("- 描述: ").append(truncate(clsComment, 500)).append("\n");
                }
                sb.append("\n## 属性 (").append(propMap.size())
                  .append(propKeyword.isEmpty() ? "" : "，关键字: " + propKeyword).append(")\n\n");
                if (propMap.isEmpty()) {
                    sb.append("*暂无属性定义*\n");
                } else {
                    for (Map<String, String> pm : propMap.values()) {
                        String pLabel = pm.get("label").isEmpty() ? localName(pm.get("iri")) : pm.get("label");
                        sb.append("- **").append(pLabel).append("** (`").append(localName(pm.get("iri"))).append("`)");
                        if (!pm.get("comment").isEmpty()) {
                            sb.append(" — ").append(truncate(pm.get("comment"), 160));
                        }
                        sb.append("\n");
                    }
                }
                return sb.toString();
            });
            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取类详情失败", e);
            return McpToolCallResponse.error("获取类详情失败: " + e.getMessage());
        }
    }

    /**
     * 获取类层次结构
     */
    private McpToolCallResponse getClassHierarchy(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String classIri = (String) args.get("class_iri");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (classIri == null || classIri.isBlank()) {
            return McpToolCallResponse.error("参数 class_iri 不能为空");
        }

        // 确保 IRI 是完整格式
        final String finalClassIri = expandIri(classIri);

        try {
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                // 获取父类
                String superQuery = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    SELECT ?superClass ?label WHERE {
                      <%s> rdfs:subClassOf ?superClass .
                      OPTIONAL { ?superClass rdfs:label ?label }
                      FILTER(?superClass != owl:Thing)
                    }
                    """, finalClassIri);

                List<String> superClasses = new ArrayList<>();
                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(superQuery), model);
                ResultSet rs = qe.execSelect();
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    String label = sol.getLiteral("label") != null ? sol.getLiteral("label").getString() :
                            shortenIri(sol.getResource("superClass").getURI());
                    superClasses.add("- " + label + " (`" + sol.getResource("superClass").getURI() + "`)");
                }
                qe.close();

                // 获取子类
                String subQuery = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?subClass ?label WHERE {
                      ?subClass rdfs:subClassOf <%s> .
                      OPTIONAL { ?subClass rdfs:label ?label }
                    }
                    """, finalClassIri);

                List<String> subClasses = new ArrayList<>();
                qe = QueryExecutionFactory.create(QueryFactory.create(subQuery), model);
                rs = qe.execSelect();
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    String label = sol.getLiteral("label") != null ? sol.getLiteral("label").getString() :
                            shortenIri(sol.getResource("subClass").getURI());
                    subClasses.add("- " + label + " (`" + sol.getResource("subClass").getURI() + "`)");
                }
                qe.close();

                // 获取当前类的标签
                String labelQuery = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?label WHERE {
                      <%s> rdfs:label ?label .
                    }
                    """, finalClassIri);

                String classLabel = shortenIri(finalClassIri);
                qe = QueryExecutionFactory.create(QueryFactory.create(labelQuery), model);
                rs = qe.execSelect();
                if (rs.hasNext()) {
                    classLabel = rs.next().getLiteral("label").getString();
                }
                qe.close();

                StringBuilder sb = new StringBuilder();
                sb.append("## 类层次结构: **").append(classLabel).append("**\n\n");
                sb.append("**IRI**: `").append(finalClassIri).append("`\n\n");

                sb.append("### 父类\n");
                if (superClasses.isEmpty()) {
                    sb.append("*无父类（顶层类）*\n");
                } else {
                    superClasses.forEach(sb::append);
                    sb.append("\n");
                }

                sb.append("\n### 子类\n");
                if (subClasses.isEmpty()) {
                    sb.append("*无子类（叶节点）*\n");
                } else {
                    subClasses.forEach(sb::append);
                    sb.append("\n");
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取类层次结构失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * 获取属性信息
     */
    private McpToolCallResponse getPropertyInfo(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String propertyIri = (String) args.get("property_iri");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (propertyIri == null || propertyIri.isBlank()) {
            return McpToolCallResponse.error("参数 property_iri 不能为空");
        }

        final String finalPropertyIri = expandIri(propertyIri);

        try {
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                String query = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    SELECT ?label ?comment ?domain ?range ?type WHERE {
                      OPTIONAL { <%s> rdfs:label ?label }
                      OPTIONAL { <%s> rdfs:comment ?comment }
                      OPTIONAL { <%s> rdfs:domain ?domain }
                      OPTIONAL { <%s> rdfs:range ?range }
                      OPTIONAL { <%s> a ?type . FILTER(?type = owl:ObjectProperty || ?type = owl:DatatypeProperty) }
                    }
                    """, finalPropertyIri, finalPropertyIri, finalPropertyIri, finalPropertyIri, finalPropertyIri);

                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
                ResultSet rs = qe.execSelect();

                StringBuilder sb = new StringBuilder();
                sb.append("## 属性信息\n\n");
                sb.append("**IRI**: `").append(finalPropertyIri).append("`\n\n");

                if (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    String label = sol.getLiteral("label") != null ? sol.getLiteral("label").getString() : "无";
                    String comment = sol.getLiteral("comment") != null ? sol.getLiteral("comment").getString() : "无";
                    String domain = sol.getResource("domain") != null ? shortenIri(sol.getResource("domain").getURI()) : "未指定";
                    String range = sol.getResource("range") != null ? shortenIri(sol.getResource("range").getURI()) : "未指定";
                    String type = sol.getResource("type") != null ? shortenIri(sol.getResource("type").getURI()) : "未知";

                    sb.append("| 属性 | 值 |\n");
                    sb.append("|------|----|\n");
                    sb.append("| **标签** | ").append(label).append(" |\n");
                    sb.append("| **描述** | ").append(truncate(comment, 200)).append(" |\n");
                    sb.append("| **定义域** | ").append(domain).append(" |\n");
                    sb.append("| **值域** | ").append(range).append(" |\n");
                    sb.append("| **类型** | ").append(type.equals("owl:ObjectProperty") ? "对象属性" :
                            type.equals("owl:DatatypeProperty") ? "数据属性" : type).append(" |\n");
                } else {
                    sb.append("未找到该属性的信息。\n");
                }
                qe.close();

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取属性信息失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * 列出所有本体（仅真正的本体模型，过滤掉实例图、推理中间图等）
     */
    private McpToolCallResponse listOntologies() {
        try {
            // 检查请求级限定（URL 参数 ?ontology_id=xxx）
            McpRequestContext ctx = requestContextProvider.getIfAvailable();
            String scopedOntologyId = ctx != null ? ctx.getScopedOntologyId() : null;

            // 一次性预加载实例/本体/任务到内存，后续逐本体解析走 O(1) 查找，消除 N+1 数据库查询
            OntologyListContext c = new OntologyListContext();
            List<OntologyInstance> allInstances = instanceRepository.findAll();
            for (OntologyInstance inst : allInstances) {
                if (inst.getGraphUri() != null && !inst.getGraphUri().isBlank()) {
                    c.instanceByGraphUri.putIfAbsent(inst.getGraphUri(), inst);
                }
                if (inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                    c.instancesByOntologyId.computeIfAbsent(inst.getOntologyId(), k -> new ArrayList<>()).add(inst);
                }
            }
            for (Ontology ont : ontologyService.findAll()) {
                c.ontologyById.put(ont.getId(), ont);
            }
            for (InstantiationTask t : instantiationTaskRepository.findAllByOrderByCreatedAtDesc()) {
                if (t.getOntologyId() != null && !t.getOntologyId().isBlank()) {
                    c.tasksByOntologyId.computeIfAbsent(t.getOntologyId(), k -> new ArrayList<>()).add(t);
                }
                if (t.getJenaModelName() != null && !t.getJenaModelName().isBlank()) {
                    c.tasksByJenaModelName.computeIfAbsent(t.getJenaModelName(), k -> new ArrayList<>()).add(t);
                }
                if (t.getStatus() == InstantiationTask.TaskStatus.COMPLETED) {
                    c.completedTasks.add(t);
                }
            }

            // 以本体实例表为准构建 MCP 列表，与本体知识库实例列表一一对应
            // key: ontologyId, value: TDB2 modelId (graphUri 或 ontologyId)
            Map<String, String> instanceMap = new LinkedHashMap<>();

            for (OntologyInstance inst : allInstances) {
                // 解析 ontologyId：优先用实例自身字段，为空时从已完成的任务中兜底查找
                String resolvedOntologyId = inst.getOntologyId();
                if (resolvedOntologyId == null || resolvedOntologyId.isBlank()) {
                    resolvedOntologyId = resolveOntologyIdFromTasks(inst.getId(), c.completedTasks);
                }
                if (resolvedOntologyId == null || resolvedOntologyId.isBlank()) continue;
                if (scopedOntologyId != null && !resolvedOntologyId.equals(scopedOntologyId)) continue;
                if (instanceMap.containsKey(resolvedOntologyId)) continue; // 同本体多实例去重

                // 确定 TDB2 中的模型名：优先用实例 graphUri，其次用 ontologyId
                String modelId = inst.getGraphUri();
                if (modelId == null || modelId.isBlank() || !reasoningService.hasModel(resolveTenantId(modelId, c), modelId)) {
                    if (reasoningService.hasModel(resolveTenantId(resolvedOntologyId, c), resolvedOntologyId)) {
                        modelId = resolvedOntologyId;
                    } else {
                        continue; // TDB2 中无数据，跳过
                    }
                }
                instanceMap.put(resolvedOntologyId, modelId);
            }

            // 补全：直接 TTL 导入的本体（有实例化但无实例记录）
            try {
                for (Ontology ont : c.ontologyById.values()) {
                    if (instanceMap.containsKey(ont.getId())) continue;
                    if (scopedOntologyId != null && !ont.getId().equals(scopedOntologyId)) continue;
                    if (Boolean.TRUE.equals(ont.getInstantiated()) && reasoningService.hasModel(resolveTenantId(ont.getId(), c), ont.getId())) {
                        instanceMap.put(ont.getId(), ont.getId());
                    }
                }
            } catch (Exception e) {
                log.warn("补全直接导入本体失败: {}", e.getMessage());
            }

            // IAM 实例级可见性：过滤主体不可读的实例（service principal 全量，实例级用户仅见授权实例）
            try {
                instanceMap.entrySet().removeIf(e ->
                        !sparqlGuard.canReadInstance(resolveTenantId(e.getValue(), c), e.getValue()));
            } catch (Exception ex) {
                log.warn("过滤不可读实例失败: {}", ex.getMessage());
            }

            StringBuilder sb = new StringBuilder();
            sb.append("## 已加载的本体知识库\n\n");

            if (instanceMap.isEmpty()) {
                sb.append("暂无已加载的本体。\n\n");
                sb.append("提示：请先通过本体管理功能导入本体数据。");
            } else {
                sb.append("| 本体 ID | 名称 | 三元组数量 |\n");
                sb.append("|---------|------|-----------|\n");
                for (var entry : instanceMap.entrySet()) {
                    String ontologyId = entry.getKey();
                    String modelId = entry.getValue();
                    long tripleCount = reasoningService.getTripleCount(resolveTenantId(modelId, c), modelId);
                    String ontologyName = resolveOntologyName(modelId, c);

                    sb.append("| ").append(ontologyId)
                      .append(" | ").append(ontologyName != null && !ontologyName.isBlank() ? ontologyName : ontologyId)
                      .append(" | ").append(String.format("%,d", tripleCount)).append(" |\n");
                }
                sb.append("\n共 ").append(instanceMap.size()).append(" 个本体。\n");
                sb.append("\n> 提示：所有本体共享同一个 MCP 端点 `/ontomind/mcp`，调用工具时通过 `ontology_id` 参数指定目标本体。\n");
            }

            return McpToolCallResponse.success(sb.toString());
        } catch (Exception e) {
            log.error("列出本体失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * list_ontologies 预加载上下文：一次性把实例/本体/任务全量加载进内存，
     * 后续逐本体的名称/租户解析走 O(1) 内存查找，消除 N+1 数据库查询。
     */
    private static final class OntologyListContext {
        final Map<String, OntologyInstance> instanceByGraphUri = new HashMap<>();
        final Map<String, List<OntologyInstance>> instancesByOntologyId = new HashMap<>();
        final Map<String, Ontology> ontologyById = new HashMap<>();
        final Map<String, List<InstantiationTask>> tasksByOntologyId = new HashMap<>();
        final Map<String, List<InstantiationTask>> tasksByJenaModelName = new HashMap<>();
        final List<InstantiationTask> completedTasks = new ArrayList<>();
    }

    /**
     * 当 OntologyInstance.ontologyId 为空时，从已完成的任务中兜底查找。
     * 遍历预加载的 COMPLETED 任务，检查 resultInfo JSON 中是否包含目标 instanceId。
     */
    private String resolveOntologyIdFromTasks(String instanceId, List<InstantiationTask> completedTasks) {
        if (instanceId == null || instanceId.isBlank()) return null;
        try {
            for (InstantiationTask t : completedTasks) {
                if (t.getOntologyId() == null || t.getOntologyId().isBlank()) continue;
                if (t.getResultInfo() != null && t.getResultInfo().contains(instanceId)) {
                    log.info("MCP: 从任务 {} 为实例 {} 兜底解析到 ontologyId={}",
                            t.getId(), instanceId, t.getOntologyId());
                    return t.getOntologyId();
                }
            }
        } catch (Exception e) {
            log.warn("从任务兜底解析 ontologyId 失败: instanceId={}, error={}", instanceId, e.getMessage());
        }
        return null;
    }

    /**
     * 解析本体的可读名称（基于预加载上下文，O(1) 内存查找）
     * 优先从 OntologyInstance 表查找，其次从 Ontology 表查找，最后从 InstantiationTask 表查找
     */
    private String resolveOntologyName(String modelId, OntologyListContext c) {
        // 0. 优先从 OntologyInstance 按 graphUri 查找 -> instance name
        OntologyInstance inst = c.instanceByGraphUri.get(modelId);
        if (inst != null) {
            if (inst.getName() != null && !inst.getName().isBlank()) {
                return inst.getName();
            }
            // 如果 instance 有 ontologyId，从 Ontology 表查
            if (inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                Ontology ont = c.ontologyById.get(inst.getOntologyId());
                if (ont != null && ont.getName() != null && !ont.getName().isBlank()) {
                    return ont.getName();
                }
            }
        }

        // 1. 从 Ontology 表按 ID 查找
        Ontology ont = c.ontologyById.get(modelId);
        if (ont != null && ont.getName() != null && !ont.getName().isBlank()) {
            // 如果有关联的 OntologyInstance，优先用实例名称（与本体管理页面一致）
            List<OntologyInstance> instances = c.instancesByOntologyId.get(modelId);
            if (instances != null && !instances.isEmpty()) {
                OntologyInstance firstInst = instances.get(0);
                if (firstInst.getName() != null && !firstInst.getName().isBlank()) {
                    return firstInst.getName();
                }
            }
            return ont.getName();
        }

        // 2. 从 InstantiationTask 表按 ontologyId 查找
        InstantiationTask taskByOntId = firstCompletedTask(c.tasksByOntologyId.get(modelId));
        if (taskByOntId != null && taskByOntId.getName() != null && !taskByOntId.getName().isBlank()) {
            return taskByOntId.getName();
        }

        // 3. 从 InstantiationTask 表按 jenaModelName 查找
        InstantiationTask taskByJena = firstCompletedTask(c.tasksByJenaModelName.get(modelId));
        if (taskByJena != null && taskByJena.getName() != null && !taskByJena.getName().isBlank()) {
            return taskByJena.getName();
        }

        return null;
    }

    /** 取列表中第一个 COMPLETED 任务（无则 null） */
    private static InstantiationTask firstCompletedTask(List<InstantiationTask> tasks) {
        if (tasks == null) return null;
        for (InstantiationTask t : tasks) {
            if (t.getStatus() == InstantiationTask.TaskStatus.COMPLETED) return t;
        }
        return null;
    }

    /**
     * 解析 modelId 对应的"归属本体ID"，用于去重。
     * 如果 modelId 是 OntologyInstance 的 graphUri，返回其 ontologyId；
     * 如果 modelId 是 jenaModelName，返回对应的 ontologyId；
     * 否则直接返回 modelId 本身（直接加载的本体，modelId 就是 ontologyId）。
     */
    private String resolveOwningOntologyId(String modelId) {
        // 1. 检查是否为 OntologyInstance 的 graphUri
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findByGraphUri(modelId);
            if (instOpt.isPresent()) {
                OntologyInstance inst = instOpt.get();
                // 优先用实例上直接关联的 ontologyId
                if (inst.getOntologyId() != null && !inst.getOntologyId().isBlank()) {
                    return inst.getOntologyId();
                }
                // ontologyId 为 null 时，通过任务的 resultInfo 反查（搜索 instanceId）
                String instanceId = inst.getId();
                List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
                for (InstantiationTask t : allTasks) {
                    if (t.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                    if (t.getResultInfo() != null && t.getResultInfo().contains(instanceId)
                            && t.getOntologyId() != null && !t.getOntologyId().isBlank()) {
                        return t.getOntologyId();
                    }
                }
            }
        } catch (Exception ignored) {}

        // 2. 检查是否为 jenaModelName -> 找对应的 ontologyId
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(modelId);
        Optional<InstantiationTask> task = tasksByJena.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (task.isPresent() && task.get().getOntologyId() != null
                && !task.get().getOntologyId().isBlank()) {
            return task.get().getOntologyId();
        }

        // 3. 兼容旧数据：遍历所有 COMPLETED 任务，检查 resultInfo 中是否包含此 modelId
        try {
            List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
            for (InstantiationTask t : allTasks) {
                if (t.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                if (t.getResultInfo() != null && t.getResultInfo().contains(modelId)
                        && t.getOntologyId() != null && !t.getOntologyId().isBlank()) {
                    return t.getOntologyId();
                }
            }
        } catch (Exception ignored) {}

        // 4. 直接返回 modelId（本身就是 ontologyId）
        return modelId;
    }

    /**
     * 检查指定 modelId 是否有已完成实例化的任务。
     * 支持多种匹配方式：ontologyId、jenaModelName、OntologyInstance.graphUri、resultInfo JSON
     */
    private boolean hasCompletedInstantiation(String modelId) {
        // 1. 按 ontologyId 查找
        List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(modelId);
        if (tasks.stream().anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)) {
            return true;
        }

        // 2. 按 jenaModelName 查找（流水线加载的模型）
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(modelId);
        if (tasksByJena.stream().anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)) {
            return true;
        }

        // 3. 按 OntologyInstance.graphUri 查找 -> 再查关联的 ontologyId
        try {
            Optional<OntologyInstance> instOpt = instanceRepository.findByGraphUri(modelId);
            if (instOpt.isPresent() && instOpt.get().getOntologyId() != null) {
                List<InstantiationTask> tasksByInstOntId =
                        instantiationTaskRepository.findByOntologyId(instOpt.get().getOntologyId());
                return tasksByInstOntId.stream()
                        .anyMatch(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED);
            }
        } catch (Exception ignored) {}

        // 4. 遍历所有 COMPLETED 任务，检查 resultInfo 中是否包含此 modelId
        //    （兼容 jenaModelName 未持久化的旧数据 — 流水线执行时 graphUri 仅保存在 resultInfo JSON 中）
        try {
            List<InstantiationTask> allTasks = instantiationTaskRepository.findAllByOrderByCreatedAtDesc();
            for (InstantiationTask t : allTasks) {
                if (t.getStatus() != InstantiationTask.TaskStatus.COMPLETED) continue;
                if (t.getResultInfo() != null && t.getResultInfo().contains(modelId)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}

        return false;
    }

    /**
     * 获取实例列表
     */
    private McpToolCallResponse getIndividuals(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String classIri = (String) args.get("class_iri");
        int offset = args.containsKey("offset") ? ((Number) args.get("offset")).intValue() : 0;
        int limit = args.containsKey("limit") ? ((Number) args.get("limit")).intValue() : 20;
        limit = Math.min(limit, systemConfigService.getInt("mcp.individuals.max-limit", 1000));

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (classIri == null || classIri.isBlank()) {
            return McpToolCallResponse.error("参数 class_iri 不能为空");
        }

        final String finalClassIri = expandIri(classIri);
        final int finalLimit = limit;
        final int finalOffset = offset;

        try {
            final String graphUri = resolveEffectiveModelName(ontologyId);
            final String tenantId = resolveTenantId(graphUri);
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                // 先获取总数
                String countQuery = String.format("""
                    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                    SELECT (COUNT(?individual) AS ?count) WHERE {
                      ?individual rdf:type <%s> .
                    }
                    """, finalClassIri);
                // IAM 类级 deny：排除被禁类的实例，使计数与列表口径一致
                countQuery = sparqlGuard.applyClassFilter(countQuery, tenantId, graphUri);

                int totalCount = 0;
                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(countQuery), model);
                ResultSet rs = qe.execSelect();
                if (rs.hasNext()) {
                    totalCount = rs.next().getLiteral("count").getInt();
                }
                qe.close();

                String query = String.format("""
                    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?individual ?label WHERE {
                      ?individual rdf:type <%s> .
                      OPTIONAL { ?individual rdfs:label ?label }
                    }
                    ORDER BY ?label
                    OFFSET %d
                    LIMIT %d
                    """, finalClassIri, finalOffset, finalLimit);
                // IAM 类级 deny：排除被禁类的实例
                query = sparqlGuard.applyClassFilter(query, tenantId, graphUri);

                qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
                rs = qe.execSelect();

                StringBuilder sb = new StringBuilder();
                sb.append("## 类实例列表\n\n");
                sb.append("**类**: `").append(shortenIri(finalClassIri)).append("`\n\n");

                int count = 0;
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    count++;
                    String label = sol.getLiteral("label") != null ?
                            sol.getLiteral("label").getString() : shortenIri(sol.getResource("individual").getURI());
                    sb.append(count + finalOffset).append(". **").append(label).append("**\n");
                    sb.append("   - IRI: `").append(sol.getResource("individual").getURI()).append("`\n");
                }
                qe.close();

                sb.append("\n---\n");
                sb.append("共 ").append(totalCount).append(" 条结果");
                if (finalOffset > 0 || count >= finalLimit) {
                    sb.append("，当前显示第 ").append(finalOffset + 1).append("-").append(finalOffset + count).append(" 条");
                }
                sb.append("\n");

                if (count == 0 && totalCount == 0) {
                    sb.append("\n该类暂无实例。\n");
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取实例失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * 获取实例详情
     */
    private McpToolCallResponse getIndividualDetails(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String individualIri = (String) args.get("individual_iri");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (individualIri == null || individualIri.isBlank()) {
            return McpToolCallResponse.error("参数 individual_iri 不能为空");
        }

        final String finalIndividualIri = expandIri(individualIri);

        try {
            // 解析 graphUri/tenantId 供 lambda 内 IAM 谓词过滤（executeWithResolvedModelName 内部同源解析，走缓存）
            final String graphUri = resolveEffectiveModelName(ontologyId);
            final String tenantId = resolveTenantId(graphUri);
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                String query = String.format("""
                    SELECT ?p ?o WHERE {
                      <%s> ?p ?o .
                    }
                    ORDER BY ?p
                    """, finalIndividualIri);
                // IAM 谓词级 deny：过滤被禁谓词（如 hasScore）——查询用 ?p 变量，改写为 !?p IN (...) 排除
                query = sparqlGuard.applyPredicateFilter(query, tenantId, graphUri);

                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
                ResultSet rs = qe.execSelect();

                StringBuilder sb = new StringBuilder();
                sb.append("## 实例详情\n\n");
                sb.append("**IRI**: `").append(finalIndividualIri).append("`\n\n");
                sb.append("### 属性值\n\n");
                sb.append("| 属性 | 值 |\n");
                sb.append("|------|----|\n");

                boolean hasData = false;
                while (rs.hasNext()) {
                    hasData = true;
                    QuerySolution sol = rs.next();
                    String pred = shortenIri(sol.getResource("p").getURI());
                    String obj;
                    if (sol.get("o").isLiteral()) {
                        obj = sol.get("o").asLiteral().getString();
                    } else if (sol.get("o").isURIResource()) {
                        obj = "[" + shortenIri(sol.getResource("o").getURI()) + "](" + sol.getResource("o").getURI() + ")";
                    } else {
                        obj = sol.get("o").toString();
                    }
                    sb.append("| ").append(pred).append(" | ").append(escapeMarkdown(truncate(obj, 100))).append(" |\n");
                }
                qe.close();

                if (!hasData) {
                    sb.append("*该实例暂无属性数据*\n");
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取实例详情失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * 获取统计信息
     */
    private McpToolCallResponse getStatistics(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }

        Long persistedInd = readPersistedInstanceCount(ontologyId);
        boolean statsStale = isPersistedStatsStale(ontologyId);
        try {
            final String graphUri = resolveEffectiveModelName(ontologyId);
            final String tenantId = resolveTenantId(graphUri);
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                long tripleCount = model.size();

                // 类/属性计数（TBox，量小）仍在线聚合；实例计数优先读加载时持久化值，
                // 避免超大实例库 COUNT(*) 全量扫描 rdf:type 超时（与概览修复同根因）。
                Map<String, Integer> counts = executeCountsQuery(model, """
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                    SELECT ?classCount ?propCount WHERE {
                      { SELECT (COUNT(?c) AS ?classCount) WHERE { ?c a owl:Class . } }
                      { SELECT (COUNT(?p) AS ?propCount) WHERE {
                          { ?p a owl:ObjectProperty } UNION { ?p a owl:DatatypeProperty }
                        } }
                    }
                    """, "classCount", "propCount");
                int classCount = counts.get("classCount");
                int propCount = counts.get("propCount");
                int indCount;
                if (persistedInd != null) {
                    indCount = persistedInd.intValue();
                } else {
                    String indCountQuery = """
                        PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                        SELECT (COUNT(*) AS ?indCount) WHERE {
                          ?i a ?type .
                          FILTER(!isBlank(?i))
                          FILTER(isIRI(?type))
                          FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/"))
                        }
                        """;
                    // IAM 类级 deny：排除被禁类的实例
                    indCountQuery = sparqlGuard.applyClassFilter(indCountQuery, tenantId, graphUri);
                    indCount = executeCountsQuery(model, indCountQuery, "indCount").get("indCount");
                }

                StringBuilder sb = new StringBuilder();
                sb.append("## 本体统计信息\n\n");
                sb.append("**本体 ID**: `").append(ontologyId).append("`\n\n");
                sb.append("| 指标 | 数量 |\n");
                sb.append("|------|------|\n");
                sb.append("| 三元组总数 | ").append(String.format("%,d", tripleCount)).append(" |\n");
                sb.append("| 类数量 | ").append(classCount).append(" |\n");
                sb.append("| 属性数量 | ").append(propCount).append(" |\n");
                sb.append("| 实例数量 | ").append(indCount).append(" |\n");
                // 实例图刚被 knowledge_update / SPARQL Update 直写：持久化实例数是旧值，重算在后台进行
                if (statsStale) {
                    sb.append("\n> ⚠ 实例数据刚发生写入/删除，服务端正在后台重算统计，实例数量可能滞后。\n");
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取统计信息失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    /**
     * 轻量本体概况 — 单次事务内返回三元组/类/属性/实例计数 + Top 类名 + 数据属性样例。
     * 让 LLM 在正式查询前快速定位本体规模与主题，减少 list_ontologies + get_statistics +
     * get_ontology_schema 的多轮/多并发往返。
     */
    private McpToolCallResponse executeOntologyOverview(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }

        Long persistedInd = readPersistedInstanceCount(ontologyId);
        List<Map<String, String>> persistedClassStats = readPersistedClassStats(ontologyId);
        boolean statsStale = isPersistedStatsStale(ontologyId);
        try {
            final String graphUri = resolveEffectiveModelName(ontologyId);
            final String tenantId = resolveTenantId(graphUri);
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) {
                    return null;
                }

                long tripleCount = model.size();

                // 类/对象属性/数据属性计数（TBox，量小）仍在线聚合；实例计数优先读加载时持久化值，
                // 避免超大实例库 COUNT(*) 全量扫描 rdf:type 超时（与概览修复同根因）。
                Map<String, Integer> counts = executeCountsQuery(model, """
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                    SELECT ?classCount ?objPropCount ?dataPropCount WHERE {
                      { SELECT (COUNT(?c) AS ?classCount) WHERE { ?c a owl:Class . } }
                      { SELECT (COUNT(?op) AS ?objPropCount) WHERE { ?op a owl:ObjectProperty . } }
                      { SELECT (COUNT(?dp) AS ?dataPropCount) WHERE { ?dp a owl:DatatypeProperty . } }
                    }
                    """, "classCount", "objPropCount", "dataPropCount");
                int classCount = counts.get("classCount");
                int objPropCount = counts.get("objPropCount");
                int dataPropCount = counts.get("dataPropCount");
                int indCount;
                if (persistedInd != null) {
                    indCount = persistedInd.intValue();
                } else {
                    String indCountQuery = """
                        PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                        SELECT (COUNT(*) AS ?indCount) WHERE {
                          ?i a ?type .
                          FILTER(!isBlank(?i))
                          FILTER(isIRI(?type))
                          FILTER(!STRSTARTS(STR(?type), "http://www.w3.org/"))
                        }
                        """;
                    // IAM 类级 deny：排除被禁类的实例
                    indCountQuery = sparqlGuard.applyClassFilter(indCountQuery, tenantId, graphUri);
                    indCount = executeCountsQuery(model, indCountQuery, "indCount").get("indCount");
                }

                StringBuilder sb = new StringBuilder();
                sb.append("## 本体概况\n\n");
                sb.append("**本体 ID**: `").append(ontologyId).append("`\n\n");
                sb.append("| 指标 | 数量 |\n|------|------|\n");
                sb.append("| 三元组总数 | ").append(String.format("%,d", tripleCount)).append(" |\n");
                sb.append("| 类数量 | ").append(classCount).append(" |\n");
                sb.append("| 对象属性数量 | ").append(objPropCount).append(" |\n");
                sb.append("| 数据属性数量 | ").append(dataPropCount).append(" |\n");
                sb.append("| 实例数量 | ").append(indCount).append(" |\n");
                if (statsStale) {
                    sb.append("\n> ⚠ 实例数据刚发生写入/删除，服务端正在后台重算统计，实例数与按类实例数可能滞后。\n");
                }

                // 主要类：优先读加载时持久化的按类实例统计（含实例数，Top20），
                // 未持久化时回退在线列举类声明（TBox，量小）。
                // IAM 类级读侧过滤：持久化按类统计无 IAM 上下文，隐藏被 DENY / 未放行 ALLOW 的类。
                List<Map<String, String>> visibleClassStats =
                        sparqlGuard.filterClassStats(persistedClassStats, tenantId, graphUri);
                sb.append("\n### 主要类\n");
                int classShown = 0;
                if (visibleClassStats != null && !visibleClassStats.isEmpty()) {
                    for (Map<String, String> row : visibleClassStats) {
                        if (classShown >= 20) break;
                        String type = row.get("type");
                        String label = row.get("label");
                        String count = row.get("count");
                        String shortType = shortenIri(type);
                        String displayLabel = (label != null && !label.isBlank())
                                ? label
                                : (shortType != null && !shortType.isBlank() ? shortType : (type != null ? type : "?"));
                        String countStr = (count != null && !count.isBlank()) ? count : "0";
                        sb.append("- ").append(displayLabel)
                          .append(" (`").append(shortType).append("`) — ").append(countStr).append(" 实例\n");
                        classShown++;
                    }
                } else {
                    String topClassesQuery = """
                        PREFIX owl: <http://www.w3.org/2002/07/owl#>
                        PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                        SELECT ?class ?label WHERE {
                          ?class a owl:Class .
                          OPTIONAL { ?class rdfs:label ?label }
                        }
                        LIMIT 20
                        """;
                    try (QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(topClassesQuery), model)) {
                        ResultSet rs = qe.execSelect();
                        while (rs.hasNext() && classShown < 20) {
                            QuerySolution sol = rs.next();
                            String classIri = sol.getResource("class") != null ? sol.getResource("class").getURI() : null;
                            String label = sol.getLiteral("label") != null ? sol.getLiteral("label").getString()
                                    : shortenIri(classIri);
                            sb.append("- ").append(label).append(" (`").append(shortenIri(classIri)).append("`)\n");
                            classShown++;
                        }
                    }
                }
                if (classShown == 0) {
                    sb.append("*无类声明*\n");
                }

                // 数据属性样例（前 10）
                sb.append("\n### 数据属性样例\n");
                String sampleDataPropsQuery = """
                    PREFIX owl: <http://www.w3.org/2002/07/owl#>
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?prop ?label WHERE {
                      ?prop a owl:DatatypeProperty .
                      OPTIONAL { ?prop rdfs:label ?label }
                    }
                    LIMIT 10
                    """;
                int propShown = 0;
                try (QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(sampleDataPropsQuery), model)) {
                    ResultSet rs = qe.execSelect();
                    while (rs.hasNext() && propShown < 10) {
                        QuerySolution sol = rs.next();
                        String propIri = sol.getResource("prop") != null ? sol.getResource("prop").getURI() : null;
                        String label = sol.getLiteral("label") != null ? sol.getLiteral("label").getString()
                                : shortenIri(propIri);
                        sb.append("- ").append(label).append(" (`").append(shortenIri(propIri)).append("`)\n");
                        propShown++;
                    }
                }
                if (propShown == 0) {
                    sb.append("*无数据属性声明*\n");
                }

                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体未加载: " + ontologyId);
            }
            return McpToolCallResponse.success(result);
        } catch (Exception e) {
            log.error("获取本体概况失败", e);
            return McpToolCallResponse.error("获取失败: " + e.getMessage());
        }
    }

    // ==================== ID解析与自动加载 ====================

    /**
     * 实体完整画像 — 聚合查询实体在所有维度的数据
     * 一次调用替代多次串行 SPARQL，将 6-7 轮查询合并为 1 轮
     */
    private McpToolCallResponse executeEntityFullProfile(Map<String, Object> args) {
        String ontologyId = (String) args.get("ontology_id");
        String entityName = (String) args.get("entity_name");

        if (ontologyId == null || ontologyId.isBlank()) {
            return McpToolCallResponse.error("参数 ontology_id 不能为空");
        }
        if (entityName == null || entityName.isBlank()) {
            return McpToolCallResponse.error("参数 entity_name 不能为空");
        }

        try {
            // 解析 graphUri/tenantId 供 lambda 内 IAM 谓词过滤（executeWithResolvedModelName 内部同源解析，走缓存）
            final String graphUri = resolveEffectiveModelName(ontologyId);
            final String tenantId = resolveTenantId(graphUri);
            String result = executeWithResolvedModelName(ontologyId, model -> {
                if (model == null) return null;

                String safeName = escapeSparql(entityName);

                // IRI 中的中文可能被 URL 编码，在 Java 层预计算编码形式
                String urlEncodedName;
                try {
                    urlEncodedName = java.net.URLEncoder.encode(entityName, StandardCharsets.UTF_8);
                } catch (Exception e) {
                    urlEncodedName = entityName; // 兜底
                }
                String safeEncodedName = escapeSparql(urlEncodedName);

                // Step 1: 查找匹配的实体（label + IRI 原始中文 + IRI URL 编码）
                String findEntityQuery = String.format("""
                    PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                    SELECT ?entity ?label ?class ?classLabel WHERE {
                      ?entity a ?class .
                      OPTIONAL { ?entity rdfs:label ?label }
                      OPTIONAL { ?class rdfs:label ?classLabel }
                      FILTER(
                        EXISTS { ?entity rdfs:label ?lbl . FILTER(CONTAINS(?lbl, "%1$s")) } ||
                        CONTAINS(STR(?entity), "%1$s") ||
                        CONTAINS(STR(?entity), "%2$s")
                      )
                    }
                    LIMIT 5
                    """, safeName, safeEncodedName);

                QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(findEntityQuery), model);
                ResultSet rs = qe.execSelect();

                List<Map<String, String>> entities = new ArrayList<>();
                while (rs.hasNext()) {
                    QuerySolution sol = rs.next();
                    Map<String, String> ent = new HashMap<>();
                    String entityIriLocal = sol.getResource("entity").getURI();
                    ent.put("iri", entityIriLocal);
                    ent.put("label", sol.getLiteral("label") != null ?
                            sol.getLiteral("label").getString() :
                            entityIriLocal.substring(entityIriLocal.lastIndexOf('#') > 0 ?
                                    entityIriLocal.lastIndexOf('#') + 1 :
                                    entityIriLocal.lastIndexOf('/') + 1));
                    ent.put("class", sol.getResource("class").getURI());
                    ent.put("classLabel", sol.getLiteral("classLabel") != null ?
                            sol.getLiteral("classLabel").getString() : shortenIri(sol.getResource("class").getURI()));
                    entities.add(ent);
                }
                qe.close();

                if (entities.isEmpty()) {
                    return "## 实体完整画像: \"" + entityName + "\"\n\n" +
                           "❌ 未找到匹配的实体。\n\n" +
                           "建议：\n" +
                           "- 尝试使用更精确的实体名称\n" +
                           "- 使用 `get_ontology_schema` 了解本体结构后再查询\n" +
                           "- 使用 `sparql_query` 执行 CONTAINS 搜索确认实体是否存在\n";
                }

                StringBuilder sb = new StringBuilder();
                sb.append("## 实体完整画像: \"").append(entityName).append("\"\n\n");

                // 递归展开参数
                final int MAX_DEPTH = 5;
                Set<String> visited = new HashSet<>();
                int[] totalEntities = {0};
                final int MAX_TOTAL_ENTITIES = systemConfigService.getInt("mcp.entity-profile.max-entities", 500);
                Map<String, String[]> typeCache = new HashMap<>();

                // 递归展开实体的匿名类
                var expander = new Object() {
                    void expand(String iri, String label, String classLabel, String classIri,
                                int depth, StringBuilder out) {
                        if (depth > MAX_DEPTH || visited.contains(iri)
                            || totalEntities[0] >= MAX_TOTAL_ENTITIES) {
                            return;
                        }
                        visited.add(iri);
                        totalEntities[0]++;

                        String indent = "  ".repeat(depth);
                        String prefix = depth == 0 ? "### " : indent + "- **";
                        String suffix = depth == 0 ? "" : "**";

                        if (depth == 0) {
                            out.append("### ").append(label).append("\n\n");
                            out.append("**类型**: ").append(classLabel)
                               .append(" (`").append(shortenIri(classIri)).append("`)\n");
                            out.append("**IRI**: `").append(iri).append("`\n\n");
                        } else {
                            out.append(indent).append("- **").append(label)
                               .append("** (`").append(shortenIri(classIri)).append("`)\n");
                        }

                        // 查询当前实体的所有属性
                        String propsQuery = String.format("""
                            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
                            PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
                            SELECT ?prop ?propLabel ?value ?valueLabel WHERE {
                              <%s> ?prop ?value .
                              OPTIONAL { ?prop rdfs:label ?propLabel }
                              OPTIONAL { ?value rdfs:label ?valueLabel }
                              FILTER(?prop NOT IN (rdf:type, rdfs:label))
                            }
                            ORDER BY ?propLabel
                            """, iri);
                        // IAM 谓词级 deny：过滤被禁谓词（如 hasScore）——查询用 ?prop 变量，改写为 !?prop IN (...) 排除
                        propsQuery = sparqlGuard.applyPredicateFilter(propsQuery, tenantId, graphUri);

                        QueryExecution pqe = QueryExecutionFactory.create(
                                QueryFactory.create(propsQuery), model);
                        ResultSet prs = pqe.execSelect();

                        Map<String, List<String>> datatypeProps = new LinkedHashMap<>();
                        Map<String, List<Map<String, String>>> objectProps = new LinkedHashMap<>();

                        while (prs.hasNext()) {
                            QuerySolution sol = prs.next();
                            String propIri = sol.getResource("prop").getURI();
                            String propLabel = sol.getLiteral("propLabel") != null ?
                                    sol.getLiteral("propLabel").getString() : shortenIri(propIri);
                            // 使用 sol.get() 避免 Literal 转 Resource 的 ClassCastException
                            var valNode = sol.get("value");
                            boolean isObj = valNode != null && valNode.isResource() && valNode.isURIResource();

                            if (isObj && valNode != null) {
                                String valIri = valNode.asResource().getURI();
                                String valLabel = sol.getLiteral("valueLabel") != null ?
                                        sol.getLiteral("valueLabel").getString() : shortenIri(valIri);
                                objectProps.computeIfAbsent(propLabel, k -> new ArrayList<>())
                                        .add(Map.of("iri", valIri, "label", valLabel));
                            } else {
                                String valStr = valNode != null && valNode.isLiteral() ?
                                        valNode.asLiteral().getString() : "";
                                if (!valStr.isEmpty()) {
                                    datatypeProps.computeIfAbsent(propLabel, k -> new ArrayList<>())
                                            .add(valStr);
                                }
                            }
                        }
                        pqe.close();

                        // 输出数据属性
                        if (!datatypeProps.isEmpty()) {
                            if (depth == 0) {
                                out.append("#### 基本信息\n\n");
                                out.append("| 属性 | 值 |\n");
                                out.append("|------|----|\n");
                                for (var e : datatypeProps.entrySet()) {
                                    out.append("| ").append(e.getKey()).append(" | ")
                                       .append(String.join("、", e.getValue())).append(" |\n");
                                }
                                out.append("\n");
                            } else {
                                List<String> parts = new ArrayList<>();
                                for (var e : datatypeProps.entrySet()) {
                                    parts.add(e.getKey() + ": " + String.join("、", e.getValue()));
                                }
                                out.append(indent).append("  ")
                                   .append(String.join(" | ", parts)).append("\n");
                            }
                        }

                        // 输出对象属性并递归展开
                        if (!objectProps.isEmpty() && depth < MAX_DEPTH) {
                            if (depth == 0) {
                                out.append("#### 关联维度\n\n");
                            } else {
                                out.append(indent).append("  关联:\n");
                            }
                            // 批量查询本层所有关联实体的类型（替代逐条 typeQuery，减少查询次数）
                            List<String> pendingIris = new ArrayList<>();
                            for (var entry : objectProps.entrySet()) {
                                for (Map<String, String> linked : entry.getValue()) {
                                    String linkedIri = linked.get("iri");
                                    if (!visited.contains(linkedIri) && !typeCache.containsKey(linkedIri)) {
                                        pendingIris.add(linkedIri);
                                    }
                                }
                            }
                            typeCache.putAll(batchFetchEntityTypes(model, pendingIris));

                            for (var entry : objectProps.entrySet()) {
                                String linkName = entry.getKey();
                                if (depth == 0) {
                                    out.append("##### ").append(linkName).append("\n\n");
                                }

                                for (Map<String, String> linked : entry.getValue()) {
                                    String linkedIri = linked.get("iri");
                                    String linkedLabel = linked.get("label");
                                    String[] typeInfo = typeCache.get(linkedIri);
                                    String linkedClass = typeInfo != null ? typeInfo[0] : "";
                                    String linkedClassLabel = typeInfo != null ? typeInfo[1] : "";

                                    expand(linkedIri, linkedLabel, linkedClassLabel, linkedClass,
                                           depth + 1, out);
                                }
                            }
                        }

                        if (depth == 0) {
                            out.append("\n");
                        }
                    }
                };

                // 从根实体开始展开
                for (int ei = 0; ei < entities.size(); ei++) {
                    Map<String, String> ent = entities.get(ei);
                    if (entities.size() > 1) {
                        sb.append("### 匹配 ").append(ei + 1).append(": ")
                          .append(ent.get("label")).append("\n\n");
                    }
                    expander.expand(ent.get("iri"), ent.get("label"),
                            ent.get("classLabel"), ent.get("class"), 0, sb);
                    if (entities.size() > 1) {
                        sb.append("---\n\n");
                    }
                }

                sb.append("\n*提示：以上为一次递归聚合查询的完整结果（最大深度 ")
                  .append(MAX_DEPTH).append(" 跳），无需再逐维度查询。*");
                return sb.toString();
            });

            if (result == null) {
                return McpToolCallResponse.error("本体模型未找到或为空: " + ontologyId);
            }
            return McpToolCallResponse.success(result);

        } catch (Exception e) {
            log.error("entity_full_profile 执行失败: ontologyId={}, entityName={}, error={}",
                    ontologyId, entityName, e.getMessage(), e);
            return McpToolCallResponse.error("实体画像查询失败: " + e.getMessage());
        }
    }

    /**
     * 知识更新（写）— 为 Hermes 智能体提供写图能力。
     * 复用 {@link KnowledgeUpdateService#applyUpdate}（与 KBQA /apply-update 同源），
     * 写入成功后 best-effort 记录 UPDATE 决策（决策审计 + PROV-O 溯源）。
     */
    private McpToolCallResponse executeKnowledgeUpdate(Map<String, Object> args) {
        long startNanos = System.nanoTime();
        String instanceId = (String) args.get("instance_id");
        String ontologyId = (String) args.get("ontology_id");
        String mode = (String) args.getOrDefault("mode", "apply");
        String instruction = (String) args.get("instruction");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> facts = (List<Map<String, String>>) args.get("facts");

        String targetId = (instanceId != null && !instanceId.isBlank()) ? instanceId : ontologyId;
        if (targetId == null || targetId.isBlank()) {
            return McpToolCallResponse.error("参数 instance_id 或 ontology_id 至少提供一个");
        }
        if (facts == null || facts.isEmpty()) {
            return McpToolCallResponse.error("参数 facts 不能为空");
        }

        Result<Map<String, Object>> result = knowledgeUpdateService.applyUpdate(targetId, null, facts, mode);
        Map<String, Object> data = result.getData();
        if (data == null) {
            return McpToolCallResponse.error(result.getMessage() != null ? result.getMessage() : "知识更新失败");
        }

        boolean applied = Boolean.TRUE.equals(data.get("applied"));

        StringBuilder sb = new StringBuilder();
        sb.append("## 知识更新\n\n");
        sb.append("**模式**: ").append(mode).append("\n\n");
        @SuppressWarnings("unchecked")
        Map<String, Object> validation = (Map<String, Object>) data.get("validation");
        if (validation != null) {
            sb.append("**校验**: ").append(Boolean.TRUE.equals(validation.get("passed")) ? "✅ 通过" : "❌ 未通过").append("\n\n");
        }
        if (applied) {
            Object tripleCount = data.get("tripleCount");
            Object deletedCount = data.get("deletedCount");
            long added = tripleCount == null ? 0 : ((Number) tripleCount).longValue();
            long deleted = deletedCount == null ? 0 : ((Number) deletedCount).longValue();
            if (deleted > 0 && added > 0) {
                sb.append("✅ 已更新：删除 ").append(deleted).append(" 条、新增 ").append(added).append(" 条三元组。\n");
            } else if (deleted > 0) {
                sb.append("✅ 已删除 ").append(deleted).append(" 条三元组。\n");
            } else {
                sb.append("✅ 已写入，新增 ").append(added).append(" 条三元组。\n");
            }
        } else {
            sb.append("❌ 未写入。");
            Object reason = data.get("reason");
            if (reason != null) {
                sb.append(" 原因: ").append(reason);
            }
            sb.append("\n");
        }

        // 写入成功后记知识决策（INSERT/UPDATE/DELETE，决策审计 + PROV-O 溯源）
        if (applied) {
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
            recordKnowledgeDecision(targetId, facts, data, instruction, durationMs);
        }

        return McpToolCallResponse.success(sb.toString());
    }

    /**
     * best-effort 记录知识写入决策（INSERT=新增，UPDATE=修正，DELETE=删除），失败仅告警，绝不阻塞写工具主链路。
     */
    private void recordKnowledgeDecision(String targetId, List<Map<String, String>> facts,
                                         Map<String, Object> applyData, String instruction, long durationMs) {
        try {
            // 按事实 operation 映射决策类型（1:1）：add→INSERT、correct→UPDATE、delete→DELETE；
            // 混合或缺失 operation 兜底为 UPDATE。
            long addCount = facts.stream().filter(f -> {
                String op = f.get("operation");
                return op == null || op.isBlank() || "add".equals(op);
            }).count();
            long correctCount = facts.stream().filter(f -> "correct".equals(f.get("operation"))).count();
            long deleteCount = facts.stream().filter(f -> "delete".equals(f.get("operation"))).count();
            String decisionType;
            if (deleteCount > 0 && deleteCount == facts.size()) {
                decisionType = Decision.TYPE_DELETE;
            } else if (addCount > 0 && addCount == facts.size()) {
                decisionType = Decision.TYPE_INSERT;
            } else {
                decisionType = Decision.TYPE_UPDATE; // 纯修正或混合
            }

            DecisionRecordRequest req = new DecisionRecordRequest();
            req.setInstanceId(targetId);
            req.setType(decisionType);
            req.setActorType("agent");
            req.setActorId("hermes");

            Object graphUri = applyData.get("graphUri");
            if (graphUri != null) {
                req.setInstanceGraphUri(graphUri.toString());
            }
            try {
                Optional<OntologyInstance> instOpt = instanceRepository.findById(targetId);
                if (instOpt.isPresent()) {
                    OntologyInstance inst = instOpt.get();
                    if (inst.getTenantId() != null) req.setTenantId(inst.getTenantId());
                    if (req.getInstanceGraphUri() == null && inst.getGraphUri() != null) {
                        req.setInstanceGraphUri(inst.getGraphUri());
                    }
                }
            } catch (Exception ignored) {}

            Map<String, Object> scenario = new LinkedHashMap<>();
            if (instruction != null && !instruction.isBlank()) {
                scenario.put("instruction", truncate(instruction, 500));
            }
            scenario.put("factCount", facts.size());
            scenario.put("addCount", addCount);
            scenario.put("correctCount", correctCount);
            scenario.put("deleteCount", deleteCount);
            req.setScenario(scenario);

            Map<String, Object> reasoning = new LinkedHashMap<>();
            reasoning.put("executor", "hermes-mcp");
            reasoning.put("ontologyIds", List.of(targetId));
            req.setReasoning(reasoning);

            Map<String, Object> outcome = new LinkedHashMap<>();
            outcome.put("applied", Boolean.TRUE.equals(applyData.get("applied")));
            outcome.put("tripleCount", applyData.get("tripleCount"));
            outcome.put("deletedCount", applyData.get("deletedCount"));
            req.setOutcome(outcome);

            req.setConfidence(java.math.BigDecimal.ONE);
            req.setDurationMs(durationMs);
            // 模型：从 MCP 请求头 X-Ontomind-Model 传入的 modelKey（providerId::modelId）解析出 modelId，
            // 与 hermes.py 根决策埋点的 model 字段口径一致（均为模型管理中的 modelId）。
            String modelKey = resolveModelKey();
            if (modelKey != null && !modelKey.isBlank()) {
                req.setModel(modelKey.contains("::")
                        ? modelKey.substring(modelKey.indexOf("::") + 2)
                        : modelKey);
            }
            // 任务 ID：从 MCP 请求头 X-Ontomind-Task-Id 传入，回填后使本次写入决策
            // 与 hermes.py 的根决策/步骤决策共享同一 taskId，可在「任务流程」中正确串联。
            String taskId = resolveTaskId();
            if (taskId != null && !taskId.isBlank()) {
                req.setTaskId(taskId);
            }

            // 新增与删除的主体均为本次决策涉及的 PROV-O 实体，一并记录（删除主体同样需要溯源）
            List<DecisionRecordRequest.EntityItem> entities = new ArrayList<>();
            for (Map<String, String> f : facts) {
                String subj = f.get("subjectIri");
                if (subj == null || subj.isBlank()) continue;
                DecisionRecordRequest.EntityItem e = new DecisionRecordRequest.EntityItem();
                e.setProvEntityUri(subj);
                e.setEntityType(f.get("subjectClassIri"));
                e.setLabel(f.get("subjectLabel"));
                e.setIri(subj);
                entities.add(e);
            }
            req.setEntities(entities);

            decisionService.record(req);
            log.info("[Decision] MCP knowledge_update 已记录 {}: instance={}, add={}, correct={}, delete={}",
                    decisionType, targetId, addCount, correctCount, deleteCount);
        } catch (Exception e) {
            log.warn("[Decision] MCP knowledge_update 记录失败（忽略）: {}", e.getMessage());
        }
    }

    /**
     * 读取 MCP 请求头 X-Ontomind-Model 传入的模型 Key（providerId::modelId）。
     * 由 McpJsonRpcController 在请求入口写入请求级上下文，供知识写入决策埋点回填 model。
     */
    private String resolveModelKey() {
        try {
            McpRequestContext ctx = requestContextProvider.getIfAvailable();
            return ctx != null ? ctx.getModelKey() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 读取 MCP 请求头 X-Ontomind-Task-Id 传入的任务 ID。
     * 由 McpJsonRpcController 在请求入口写入请求级上下文，供知识写入决策埋点回填 taskId。
     */
    private String resolveTaskId() {
        try {
            McpRequestContext ctx = requestContextProvider.getIfAvailable();
            return ctx != null ? ctx.getTaskId() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析本体ID到TDB2有效模型名（带短 TTL 缓存）。
     * 复制自 OntologyController.executeSparql() 的ID解析逻辑，
     * 支持 instanceId、jenaModelName、ontologyId 多种形式。
     */
    private String resolveEffectiveModelName(String id) {
        if (id == null || id.isBlank()) return id;
        int ttl = cacheTtlSeconds();
        if (ttl > 0) {
            String cached = resolveCachedGet(modelNameCache, id);
            if (cached != null) return cached;
        }
        String result = doResolveEffectiveModelName(id);
        if (ttl > 0) {
            resolveCachedPut(modelNameCache, id, result, ttl);
        }
        return result;
    }

    private String doResolveEffectiveModelName(String id) {
        // Step 0: 尝试作为 instanceId UUID 查找 -> graphUri
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(id);
        if (instanceOpt.isPresent()) {
            String graphUri = instanceOpt.get().getGraphUri();
            log.info("MCP ID解析: instanceId {} -> graphUri {}", id, graphUri);
            return graphUri;
        }

        // Step 0b: 尝试作为 graphUri 或实例名称查找（如 "smic-hdp-demoV15" 或完整 URI）
        Optional<OntologyInstance> byGraphUri = instanceRepository.findByGraphUri(id);
        if (byGraphUri.isPresent()) {
            log.info("MCP ID解析: graphUri/name {} -> {}", id, byGraphUri.get().getGraphUri());
            return byGraphUri.get().getGraphUri();
        }
        // 如果 id 不包含 "://"，尝试拼接标准 graphUri 前缀再查
        if (!id.contains("://")) {
            String fullUri = "http://ontomind.com/instance/" + id;
            Optional<OntologyInstance> byFullUri = instanceRepository.findByGraphUri(fullUri);
            if (byFullUri.isPresent()) {
                log.info("MCP ID解析: name {} -> fullUri {} -> graphUri {}", id, fullUri, byFullUri.get().getGraphUri());
                return byFullUri.get().getGraphUri();
            }
        }

        // Step 1: 尝试作为 jenaModelName 查找
        List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(id);
        Optional<InstantiationTask> completedByJena = tasksByJena.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .findFirst();
        if (completedByJena.isPresent()) {
            String modelName = completedByJena.get().getJenaModelName();
            log.info("MCP ID解析: jenaModelName {} -> {}", id, modelName);
            return modelName;
        }

        // Step 2: 尝试作为 ontologyId -> 最新完成任务关联的 jenaModelName
        List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(id);
        Optional<InstantiationTask> completedTask = tasks.stream()
                .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                .max(Comparator.comparing(InstantiationTask::getVersion,
                        Comparator.nullsLast(Comparator.reverseOrder())));
        if (completedTask.isPresent()) {
            String modelName = completedTask.get().getJenaModelName();
            if (modelName == null || modelName.isBlank()) {
                // jenaModelName 未持久化，通过 OntologyInstance 反查 graphUri
                List<OntologyInstance> instances = instanceRepository.findByOntologyId(id);
                if (!instances.isEmpty()) {
                    modelName = instances.get(0).getGraphUri();
                } else {
                    modelName = "inst_" + completedTask.get().getId();
                }
            }
            log.info("MCP ID解析: ontologyId {} -> {}", id, modelName);
            return modelName;
        }

        // Step 3: 兜底 — 通过 OntologyInstance 反查（无任务但有关联实例）
        try {
            List<OntologyInstance> instances = instanceRepository.findByOntologyId(id);
            if (!instances.isEmpty()) {
                String graphUri = instances.get(0).getGraphUri();
                log.info("MCP ID解析: ontologyId {} -> instance graphUri {}", id, graphUri);
                return graphUri;
            }
        } catch (Exception ignored) {}

        // Step 4: 兜底 — 直接使用入参作为模型名
        log.info("MCP ID解析: 未找到实例/任务，直接使用入参作为模型名: {}", id);
        return id;
    }

    /**
     * 尝试自动加载TTL文件到TDB2（当模型不存在时）。
     * 复制自 OntologyController.executeSparql() 的自动加载逻辑。
     */
    private void tryAutoLoadTtl(String rawId, String effectiveModelName) {
        // 如果模型已存在，无需加载
        if (reasoningService.hasModel(resolveTenantId(effectiveModelName), effectiveModelName)) {
            return;
        }

        // 解析真正的 ontologyId 用于 TTL 文件查找
        String ontologyId = rawId;

        // 如果 rawId 是 instanceId，获取对应的 ontologyId
        Optional<OntologyInstance> instanceOpt = instanceRepository.findById(rawId);
        if (instanceOpt.isPresent()) {
            ontologyId = instanceOpt.get().getOntologyId();
        } else {
            // 尝试通过 jenaModelName -> task -> ontologyId
            List<InstantiationTask> tasksByJena = instantiationTaskRepository.findByJenaModelName(rawId);
            Optional<InstantiationTask> taskByJena = tasksByJena.stream()
                    .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                    .findFirst();
            if (taskByJena.isPresent() && taskByJena.get().getOntologyId() != null
                    && !taskByJena.get().getOntologyId().isBlank()) {
                ontologyId = taskByJena.get().getOntologyId();
            } else {
                // 尝试通过 ontologyId -> task -> ontologyId (确认存在)
                List<InstantiationTask> tasks = instantiationTaskRepository.findByOntologyId(rawId);
                Optional<InstantiationTask> completedTask = tasks.stream()
                        .filter(t -> t.getStatus() == InstantiationTask.TaskStatus.COMPLETED)
                        .findFirst();
                if (completedTask.isPresent() && completedTask.get().getOntologyId() != null
                        && !completedTask.get().getOntologyId().isBlank()) {
                    ontologyId = completedTask.get().getOntologyId();
                }
            }
        }

        log.warn("MCP: 模型 {} 未在TDB2中，尝试自动加载TTL (ontologyId={})", effectiveModelName, ontologyId);
        try {
            Ontology ont = ontologyService.findById(ontologyId);
            if (ont.getTtlPath() != null && Files.exists(Paths.get(ont.getTtlPath()))) {
                String ttl = Files.readString(Paths.get(ont.getTtlPath()), StandardCharsets.UTF_8);
                reasoningService.loadTtlContent(resolveTenantId(effectiveModelName), ttl, effectiveModelName);
                ont.setInstantiated(true);
                ontologyService.update(ontologyId, ont);
                log.info("MCP: 自动加载成功: ontologyId={}, modelName={}", ontologyId, effectiveModelName);
            }
        } catch (NotFoundException e) {
            log.warn("MCP: 自动加载失败，本体未找到: ontologyId={}", ontologyId);
        } catch (Exception e) {
            log.warn("MCP: 自动加载失败: ontologyId={}, error={}", ontologyId, e.getMessage());
        }
    }

    /**
     * 带ID解析和自动加载的 executeInTransaction 包装。
     * 先尝试解析ID到有效模型名，查询失败时自动加载TTL并重试。
     */
    private <T> T executeWithResolvedModelName(String ontologyId, Function<Model, T> operation) {
        String effectiveModelName = resolveEffectiveModelName(ontologyId);
        String tenantId = resolveTenantId(effectiveModelName);

        // IAM 实例级读授权：覆盖所有直接读 Model 的工具（get_individuals / get_individual_details /
        // get_statistics / entity_full_profile / schema 类工具），堵住绕过 sparql_query 的横向越权。
        sparqlGuard.checkInstanceRead(tenantId, effectiveModelName);

        T result = reasoningService.executeInTransaction(tenantId, effectiveModelName, operation);

        if (result == null && !reasoningService.hasModel(tenantId, effectiveModelName)) {
            // 模型未找到，尝试自动加载
            tryAutoLoadTtl(ontologyId, effectiveModelName);
            result = reasoningService.executeInTransaction(tenantId, effectiveModelName, operation);
        }

        return result;
    }

    /**
     * 解析租户 ID：优先从 OntologyInstance 表，其次从 Ontology 表，兜底返回 default。
     * 结果带短 TTL 缓存，避免同一工具调用内多处解析租户重复查 PG。
     */
    private String resolveTenantId(String modelId) {
        if (modelId == null || modelId.isBlank()) return "default";
        int ttl = cacheTtlSeconds();
        if (ttl > 0) {
            String cached = resolveCachedGet(tenantIdCache, modelId);
            if (cached != null) return cached;
        }
        String result = doResolveTenantId(modelId);
        if (ttl > 0) {
            resolveCachedPut(tenantIdCache, modelId, result, ttl);
        }
        return result;
    }

    private String doResolveTenantId(String modelId) {
        // instanceId UUID 优先（与 QueryController 一致）：部分调用点可能直接传 instanceId，
        // 先按主键反查，避免 findByGraphUri 因同名实例撞图（非唯一）抛异常静默丢租户。
        try {
            Optional<OntologyInstance> byId = instanceRepository.findById(modelId);
            if (byId.isPresent() && byId.get().getTenantId() != null && !byId.get().getTenantId().isBlank()) {
                return byId.get().getTenantId();
            }
        } catch (Exception ignored) {}
        try {
            Optional<OntologyInstance> inst = instanceRepository.findByGraphUri(modelId);
            if (inst.isPresent() && inst.get().getTenantId() != null && !inst.get().getTenantId().isBlank()) {
                return inst.get().getTenantId();
            }
        } catch (Exception ignored) {}
        // graphUri 与 jenaModelName 同值（流水线加载即如此），按任务反查兜底，
        // 覆盖 findByGraphUri 非唯一/中文图名漂移导致反查失败的回退。
        try {
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(modelId);
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        } catch (Exception ignored) {}
        try {
            Ontology ont = ontologyService.findById(modelId);
            if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
                return ont.getTenantId();
            }
        } catch (Exception ignored) {}
        return "default";
    }

    /** 基于预加载上下文解析租户 ID（O(1) 内存查找，供 list_ontologies 使用） */
    private String resolveTenantId(String modelId, OntologyListContext c) {
        if (modelId == null || modelId.isBlank()) return "default";
        OntologyInstance inst = c.instanceByGraphUri.get(modelId);
        if (inst != null && inst.getTenantId() != null && !inst.getTenantId().isBlank()) {
            return inst.getTenantId();
        }
        // 兜底：流水线加载时 graphUri 与 jenaModelName 同值，租户可能只存在实例化任务表，
        // 否则回落 default 会让 hasModel/getTripleCount 查错租户的 TDB2 数据集、
        // 把本体误判为不存在而跳过，导致 MCP 服务列表为空。
        List<InstantiationTask> tasks = c.tasksByJenaModelName.get(modelId);
        if (tasks != null) {
            for (InstantiationTask t : tasks) {
                if (t.getTenantId() != null && !t.getTenantId().isBlank()) {
                    return t.getTenantId();
                }
            }
        }
        Ontology ont = c.ontologyById.get(modelId);
        if (ont != null && ont.getTenantId() != null && !ont.getTenantId().isBlank()) {
            return ont.getTenantId();
        }
        return "default";
    }

    // ==================== 辅助方法 ====================

    /**
     * 执行多计数聚合查询：把多次 COUNT 合并成一次 SPARQL 执行（聚合下推，减少往返）。
     * 各计数变量由查询内子查询直接投影，外层 SELECT 仅做单行拼接。
     * 未命中/异常时返回默认 0。
     */
    private Map<String, Integer> executeCountsQuery(Model model, String query, String... vars) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String v : vars) {
            counts.put(v, 0);
        }
        QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
        try {
            ResultSet rs = qe.execSelect();
            if (rs.hasNext()) {
                QuerySolution sol = rs.next();
                for (String v : vars) {
                    if (sol.get(v) != null && sol.get(v).isLiteral()) {
                        counts.put(v, sol.getLiteral(v).getInt());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("多计数聚合查询失败: {}", e.getMessage());
        } finally {
            qe.close();
        }
        return counts;
    }

    /**
     * 解析 id → jenaModelName → COMPLETED 任务的 resultInfo JSON（失败/未持久化返回 null）。
     */
    private Map<String, Object> readPersistedResultInfo(String id) {
        try {
            String modelName = resolveEffectiveModelName(id);
            List<InstantiationTask> tasks = instantiationTaskRepository.findByJenaModelName(modelName);
            for (InstantiationTask t : tasks) {
                if (t.getResultInfo() == null || t.getResultInfo().isBlank()) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> ri = objectMapper.readValue(t.getResultInfo(), Map.class);
                if (ri != null) return ri;
            }
        } catch (Exception e) {
            log.debug("读取任务持久化统计失败: id={}, error={}", id, e.getMessage());
        }
        return null;
    }

    /** 持久化统计是否已因实例数据直写而标记陈旧（后台重算中）。 */
    private boolean isPersistedStatsStale(String id) {
        Map<String, Object> ri = readPersistedResultInfo(id);
        return ri != null && ri.get(OverviewStatsService.KEY_STALE_AT) != null;
    }

    /**
     * 读取加载时已持久化的实例计数（resultInfo.instanceCount），避免超大实例库在线
     * {@code COUNT(*) WHERE { ?i a ?type }} 全量扫描超时。未持久化返回 null（调用方回退在线 COUNT）。
     */
    private Long readPersistedInstanceCount(String id) {
        Map<String, Object> ri = readPersistedResultInfo(id);
        if (ri == null) return null;
        Object v = ri.get("instanceCount");
        if (v instanceof Number n) return n.longValue();
        if (v != null) {
            try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception ignore) {}
        }
        return null;
    }

    /**
     * 读取加载时已持久化的按类实例统计（resultInfo.classStats），返回 [{type, label, count}]（count 为字符串）。
     * 未持久化返回 null（调用方回退在线查询）。
     */
    private List<Map<String, String>> readPersistedClassStats(String id) {
        Map<String, Object> ri = readPersistedResultInfo(id);
        if (ri == null) return null;
        Object v = ri.get("classStats");
        if (!(v instanceof List<?> list)) return null;
        List<Map<String, String>> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            Map<String, String> row = new LinkedHashMap<>();
            m.forEach((k, val) -> row.put(String.valueOf(k), val == null ? null : String.valueOf(val)));
            out.add(row);
        }
        return out;
    }

    /**
     * 读取加载时已持久化的业务谓词频次（resultInfo.propertyStats），返回 [{property, label, count}]（count 为字符串）。
     * 未持久化返回 null（调用方回退在线查询/拒绝聚合）。
     */
    private List<Map<String, String>> readPersistedPropertyStats(String id) {
        Map<String, Object> ri = readPersistedResultInfo(id);
        if (ri == null) return null;
        Object v = ri.get("propertyStats");
        if (!(v instanceof List<?> list)) return null;
        List<Map<String, String>> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            Map<String, String> row = new LinkedHashMap<>();
            m.forEach((k, val) -> row.put(String.valueOf(k), val == null ? null : String.valueOf(val)));
            out.add(row);
        }
        return out;
    }

    private String shortenIri(String iri) {
        if (iri == null) return "";
        return iri
                .replace("http://www.w3.org/2002/07/owl#", "owl:")
                .replace("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "rdf:")
                .replace("http://www.w3.org/2000/01/rdf-schema#", "rdfs:")
                .replace("http://www.w3.org/2001/XMLSchema#", "xsd:");
    }

    /** 取 IRI 本地名（# 或最后一个 / 之后的部分） */
    private String localName(String iri) {
        if (iri == null) return "";
        int h = iri.lastIndexOf('#');
        if (h >= 0 && h + 1 < iri.length()) return iri.substring(h + 1);
        int slash = iri.lastIndexOf('/');
        return slash >= 0 && slash + 1 < iri.length() ? iri.substring(slash + 1) : iri;
    }

    /** 从 SPARQL 查询中提取 PREFIX 映射（用于结果 IRI 紧凑化） */
    private Map<String, String> extractSparqlPrefixes(String query) {
        Map<String, String> map = new LinkedHashMap<>();
        if (query != null) {
            java.util.regex.Matcher m = Pattern.compile(
                    "(?i)PREFIX\\s+([A-Za-z0-9_]*)\\s*:\\s*<([^>]+)>").matcher(query);
            while (m.find()) {
                String prefix = m.group(1);
                String base = m.group(2);
                if (!base.isEmpty() && !map.containsKey(base)) {
                    map.put(base, prefix.isEmpty() ? "local" : prefix);
                }
            }
        }
        map.putIfAbsent("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "rdf");
        map.putIfAbsent("http://www.w3.org/2000/01/rdf-schema#", "rdfs");
        map.putIfAbsent("http://www.w3.org/2002/07/owl#", "owl");
        map.putIfAbsent("http://www.w3.org/2001/XMLSchema#", "xsd");
        map.putIfAbsent("http://www.w3.org/2003/11/swrl#", "swrl");
        map.putIfAbsent("http://ontomind.org/ontology#", "ont");
        return map;
    }

    /** 结果单元格 IRI 紧凑化：把常见命名空间/查询 PREFIX 替换为 prefix:Local，显著降低 token */
    private String compactSparqlValue(String value, Map<String, String> prefixMap) {
        if (value == null || value.isEmpty()) return "";
        if (!value.startsWith("http://") && !value.startsWith("https://") && !value.contains("://")) {
            return value;
        }
        String out = value;
        List<Map.Entry<String, String>> entries = new ArrayList<>(prefixMap.entrySet());
        entries.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));
        for (Map.Entry<String, String> e : entries) {
            String base = e.getKey();
            if (out.contains(base)) {
                String local = out.substring(out.indexOf(base) + base.length());
                // 仅当整值以该 base 开头时缩短为 prefix:Local；包含内部 IRI 的做保守替换
                if (out.startsWith(base)) {
                    out = e.getValue() + ":" + local;
                } else {
                    out = out.replace(base, e.getValue() + ":");
                }
            }
        }
        return out;
    }

    /** 判断查询是否属于“类/属性 schema 扫描”模式，用于追加改用结构工具的提示。
     *  注意区分「实例数据全属性读取」（如 ?s a Student . ?s ?p ?o）与真正的 schema 探查，
     *  避免对正常实例明细查询误报。 */
    private boolean looksLikeSchemaScanSparql(String query) {
        if (query == null) return false;
        String q = query.toLowerCase(Locale.ROOT);
        boolean schemaLiteralScan = q.contains("?s ?p ?o")
                && (q.contains("rdfs:label") || q.contains("rdfs:comment") || q.contains("contains("));
        boolean predicateScan = q.contains("?p ?o") && !q.contains("?s ?p ?o") && !q.contains("count(");
        boolean labelScan = (q.contains("rdfs:label") || q.contains("rdfs:comment")
                || q.contains("rdfs:domain") || q.contains("rdfs:range")) && q.contains("?p ?o");
        // 类/属性元数据遍历（如 ?p a owl:DatatypeProperty 查全部字段 label/comment）
        boolean metaScan = (q.contains("owl:datatypeproperty") || q.contains("owl:objectproperty"))
                && (q.contains("rdfs:label") || q.contains("rdfs:comment") || q.contains("contains("));
        boolean classMetaScan = q.contains("owl:class") && q.contains("a owl:class")
                && (q.contains("rdfs:label") || q.contains("rdfs:comment"));
        return schemaLiteralScan || predicateScan || labelScan || metaScan || classMetaScan;
    }

    private String expandIri(String iri) {
        if (iri == null) return null;
        // 如果已经是完整 URI，直接返回
        if (iri.startsWith("http://") || iri.startsWith("https://")) {
            return iri;
        }
        // 展开常见前缀
        return iri
                .replace("owl:", "http://www.w3.org/2002/07/owl#")
                .replace("rdf:", "http://www.w3.org/1999/02/22-rdf-syntax-ns#")
                .replace("rdfs:", "http://www.w3.org/2000/01/rdf-schema#")
                .replace("xsd:", "http://www.w3.org/2001/XMLSchema#");
    }

    private String truncate(String text, int maxLength) {
        if (text == null) return "";
        if (text.length() <= maxLength) return text;
        return text.substring(0, maxLength) + "...";
    }

    private String escapeMarkdown(String text) {
        if (text == null) return "";
        return text.replace("|", "\\|").replace("\n", " ");
    }

    private String escapeSparql(String text) {
        if (text == null) return "";
        return text.replace("\"", "\\\"").replace("\\", "\\\\");
    }

    /**
     * 服务端注入 LIMIT：对 SELECT/CONSTRUCT 查询，若未写 LIMIT 则追加、若写超过硬上限则收紧，
     * 防止智能体生成无 LIMIT 或超大 LIMIT 的宽查询导致全量物化 OOM。
     */
    private String injectSparqlLimit(String queryStr, int maxLimit) {
        try {
            Query q = QueryFactory.create(queryStr);
            if (q.isSelectType() || q.isConstructType()) {
                long current = q.hasLimit() ? q.getLimit() : Long.MAX_VALUE;
                if (current > maxLimit) {
                    q.setLimit(maxLimit);
                    return q.toString();
                }
            }
        } catch (Exception e) {
            log.warn("SPARQL 注入 LIMIT 失败，使用原始查询: {}", e.getMessage());
        }
        return queryStr;
    }

    /**
     * 批量查询一批实体的类型（类 IRI + 类标签），用 VALUES 一次查询替代逐条 typeQuery。
     */
    private Map<String, String[]> batchFetchEntityTypes(Model model, List<String> iris) {
        Map<String, String[]> result = new HashMap<>();
        if (iris == null || iris.isEmpty()) {
            return result;
        }
        String values = iris.stream()
                .map(iri -> "<" + iri + ">")
                .collect(Collectors.joining(" "));
        String query = String.format("""
            PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
            SELECT ?iri ?class ?classLabel WHERE {
              VALUES ?iri { %s }
              ?iri a ?class .
              OPTIONAL { ?class rdfs:label ?classLabel }
            }
            """, values);
        try {
            QueryExecution qe = QueryExecutionFactory.create(QueryFactory.create(query), model);
            ResultSet rs = qe.execSelect();
            while (rs.hasNext()) {
                QuerySolution sol = rs.next();
                String iri = sol.getResource("iri").getURI();
                if (result.containsKey(iri)) {
                    continue; // 每个实体取第一个类型即可（与原 LIMIT 1 行为一致）
                }
                String cls = sol.getResource("class").getURI();
                String clsLabel = sol.getLiteral("classLabel") != null
                        ? sol.getLiteral("classLabel").getString()
                        : shortenIri(cls);
                result.put(iri, new String[]{cls, clsLabel});
            }
            qe.close();
        } catch (Exception e) {
            log.warn("批量查询关联实体类型失败: {}", e.getMessage());
        }
        return result;
    }
}
