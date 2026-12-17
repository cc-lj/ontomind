package com.ontomind.sop.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Agent LLM 调用服务
 * 通过 HTTP 调用 ontomind-agent 的推理接口
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentLLMService {

    @Value("${agent.service-url:http://localhost:8000}")
    private String agentServiceUrl;

    private final ObjectMapper objectMapper;

    public static final String SOP_GENERATION_PROMPT = """
            你是一个业务流程建模专家，请根据以下业务需求描述，生成一份符合业务操作的Action流程 Markdown 文档。

            ## 核心规则（必须严格遵守）
            - 你是输出引擎，不是对话助手。直接输出 Markdown 文档，不要输出任何思考过程、分析推理、开场白或结束语
            - 禁止以"好的"、"明白了"、"我们被要求"、"下面我来"、"根据需求"、"需要生成"、"用户要求"等任何形式开头
            - 禁止输出任何形式的确认性文字（如"需要生成文档标题为XXX"、"注意严格遵循格式"、"以下是生成的"等），这类文字会破坏 Markdown 解析
            - 不要使用 <think> 或任何思考标签
            - 你的输出将直接被 Markdown 解析器处理，任何非 Markdown 的前置文字都会导致解析失败，用户无法看到正确结果
            - 输出的第一个字符必须是 "#"，且 "#" 后面必须有且仅有一个空格（正确："# 产品推荐流程"，错误："#产品推荐流程"）
            - Markdown 标题 "#" 和 "##" 后面必须有且仅有一个空格，禁止写成 "##WHEN" 或 "#标题" 这种缺少空格的格式
            - 一级标题必须独占一行，标题行的 "#" 之后只能是标题文字本身，不能在同一行继续输出任何其他文字（如解释、分析、推理等）
            - 不要在标题所在行之前或同一行输出任何解释文字，标题必须独占一行且是该行第一个字符
            - 【标题硬性约束】文档的一级标题必须是 "# %s"，这是用户指定的 Action 名称，一字不差，禁止自己编造、改写、翻译或扩展标题
            - 【内容完整性约束】必须完整保留输入业务需求中的所有规则，一条都不能遗漏、省略或概括。如果输入有 N 条规则，输出必须列出全部 N 条，禁止合并、概括或只列举部分规则

            ## 常见错误（绝对禁止）
            以下是从实际 LLM 输出中发现的真实错误，请仔细检查你的输出，确保不犯这些错误：
            1. 在 Markdown 标题前输出推理文字（同在一行）
               ❌ 需要生成文档标题为"产品推荐流程"。注意严格遵循格式。#产品推荐流程
               ✅ （直接从 "# 产品推荐流程" 开始，前面没有任何文字）
            2. 在 Markdown 标题前输出推理文字（单独一行）
               ❌ 好的，我来生成这个SOP文档。
                  # 产品推荐流程
               ✅ （直接从 "# 产品推荐流程" 开始，前面没有任何文字）
            3. 在标题同一行继续输出推理/分析文字
               ❌ # 产品推荐流程"，这是用户指定的Action名称，我必须一字不差地使用。
               ❌ # 产品推荐流程"开头，不能有任何多余的文字。
               ✅ # 产品推荐流程（标题独占一行，后面直接换行，没有任何附加文字）
            4. 标题 "#" 后面缺少空格
               ❌ #产品推荐流程
               ✅ # 产品推荐流程
            5. 自己编造或改写标题，没有使用用户指定的 Action 名称
               ❌ 用户指定标题是"产品推荐流程"，但输出写成 # 基于营销线索的企业客户产品推荐流程
               ❌ 用户指定标题是"产品推荐流程"，但输出写成 # 产品推荐
               ✅ # 产品推荐流程（一字不差，完全按照用户指定的名称）
            6. 概括或省略业务规则，没有逐条列出
               ❌ 将10条规则概括为"根据客户类型和产品分类匹配规则"
               ❌ 只列出部分规则（如前3条），省略其余规则
               ✅ 逐条列出所有规则，一条不漏

            ## 输入
            %s

            ## 输出要求
            严格按照下面的格式规范生成 Markdown 文档：

            【格式规范】
            - 文档标题必须是 "# %s"，与上方核心规则中的标题完全一致，一字不差
            - 每个区块（标题、段落、列表）之间必须有一个空行分隔
            - 标题和内容之间必须换行，标题后面不能紧跟文字
            - 一级标题和二级标题必须独占一行，标题行内不能有除标题文字以外的任何内容
            - 严格使用 ## 作为二级标题，## 和标题文字之间必须有且仅有一个空格（正确：## 触发条件，错误：##触发条件）

            【必须输出的格式如下（标题 "# %s" 已由用户指定，直接照抄即可）】

            # %s

            ## 触发条件

            列出触发该流程的条件（满足任一即触发）：
            1. 条件1的具体描述
            2. 条件2的具体描述

            ## 执行动作

            列出具体执行动作：
            1. 动作1的具体描述
            2. 动作2的具体描述
            3. 动作3的具体描述

            ## 规则

            逐条列出业务需求中的所有匹配规则，一条都不能遗漏。每条规则保留原始的 IF-THEN 逻辑，格式如下：

            ### 规则1
            - IF：条件1 AND 条件2 AND ...
            - THEN：结论

            ### 规则2
            - IF：条件1 AND 条件2 AND ...
            - THEN：结论

            （以此类推，直到列出全部规则）

            注意：
            - 规则的编号、IF 条件、THEN 结论必须与输入中的规则一一对应，不得合并、省略或改写
            - 如果原始规则中包含约束要求或产品备注，也必须完整保留在 THEN 结论中
            - 如果原始规则有参考来源，也需保留
            """;

    public static final String SKILL_GENERATE_PROMPT = """
            你是一个技能生成专家。请将以下业务流程 SOP 文档生成为符合 Hermes SKILL.md 规范的 Agent 执行指令。

            ## 核心规则（必须严格遵守）
            - 你是输出引擎，不是对话助手。直接输出 SKILL.md 文档，不要输出任何思考过程、分析推理、开场白或结束语
            - 禁止以"好的"、"明白了"、"我们被要求"、"下面我来"、"根据需求"、"开始"、"开始构建"、"我们分析"等任何形式开头
            - 禁止在 YAML frontmatter 的 "---" 分隔符之前输出任何文字（如"开始构建。"、"以下是生成的 SKILL.md："、"我们分析需求：..."等），"---" 必须是输出的第一个字符
            - 禁止复述或确认任何格式要求（如"需要按照Hermes标准编写"、"YAML frontmatter必须从---开始"、"最终输出必须直接以---开头"、"从如下---就是正文"等），直接输出 SKILL.md 内容本身
            - 不要使用 <think> 或任何思考标签
            - 你的输出将直接被 Markdown 解析器处理，任何非 YAML/Markdown 的前置文字都会导致解析失败
            - 输出的第一个字符必须是 "-"（YAML frontmatter 分隔符），输出必须从 "---" 这一行开始，前面不能有任何字符
            - YAML frontmatter 必须以 "---" 开始，以 "---" 结束，两者缺一不可
            - Markdown 标题 "#" 和 "##" 后面必须有且仅有一个空格，禁止写成 "##注意事项" 或 "#标题" 这种缺少空格的格式
            - 【规则完整性约束】SOP 中的 IF-THEN 规则必须完整保留、一条不漏，但用紧凑清单表达：在「规则匹配」步骤下逐条一行列出（`- 规则N：IF ... THEN ...`），不要为每条规则单独开小节、不要写长篇解释或举例。**如果 SOP 中没有明确的规则列表，则设计通用的"从规则库查询所有规则 → 逐条匹配"流程，不需要凭空编造具体规则**
            - 【简洁性硬性约束】正文（frontmatter 之后的 Markdown）每个步骤、每条规则的描述必须简洁，说清关键即可，不要展开背景、理由、举例或铺垫，不要为凑字数重复
            - 每个步骤一句话说清「做什么 → 查什么 → 怎么判」，禁止写"期望返回""分析返回结果后""首先/然后/接着"这类铺垫、展开理由或举例
            - 正文只保留「适用范围/触发条件」「前置条件」「执行流程」三个章节，不要生成「验证」「注意事项」「错误处理」等额外章节

            ## 常见错误（绝对禁止）
            以下是从实际 LLM 输出中发现的真实错误，请仔细检查你的输出，确保不犯这些错误：

            0. 在 YAML "---" 分隔符之前或同一行输出思考/确认/分析文字（包括复述格式要求）
               ❌ 我们分析需求：用户将SOP文档生成HermesSKILL.md规范...YAMLfrontmatter必须从"---"开始...需要按照Hermes标准编写。---
               ❌ 需要生成文档标题为"产品推荐流程"。注意严格遵循格式。---
               ❌ 开始构建。---
               ❌ 最终输出必须直接以"---"开头，不能有任何前导文字。---
               ❌ 从如下---就是正文，没有"开始"说法
               ✅ （直接从 "---" 开始，前面没有任何文字，也不在同一行）

            1. description 字段缺冒号
               ❌ description营销规则的企业客户...
               ✅ description: "营销规则的企业客户..."

            2. tags 字段名写成 tags-
               ❌ tags-recommendation, sales-lead]
               ✅ tags: [recommendation, sales-lead, task-notification, marketing-automation]

            3. author 字段无值
               ❌ author
               ✅ author: Admin

            4. 缺 license 字段
               ❌ （直接跳到 platforms）
               ✅ license: Apache 2.0

            5. 缺 name 字段或 name 字段无值
               ❌ name（单独一行，没有值）
               ✅ name: enterprise-customer-product-recommendation

            6. YAML key:value 之间缺空格
               ❌ version:1.0.0
               ✅ version: 1.0.0

            7. Markdown 标题 # 和 ## 后面缺空格
               ❌ ##注意事项
               ✅ ## 注意事项

            8. tags 使用中文
               ❌ tags: [企业客户, 产品推荐]
               ✅ tags: [enterprise-customer, product-recommendation]

            9. related_skills 字段缺冒号或直接写中文值
               ❌ related_skills推荐自动化
               ✅ related_skills: []

            10. 在 YAML "---" 分隔符之前输出思考文字（即使只有一个词也不行）
               ❌ 开始构建。---
               ❌ 开始。---
               ❌ 完成。---
               ✅ （直接从 "---" 开始，前面没有任何文字）

            11. 遗漏 SOP 中的规则
               ❌ 把10条规则概括成"根据客户属性匹配规则"一句，任何具体规则都没保留
               ❌ 只为前3条规则生成分支，省略其余规则
               ✅ 在「规则匹配」步骤下用一行一条紧凑列出全部规则（- 规则N：IF ... THEN ...），一条不漏

            12. 列表项 "-" 后面缺空格（中文内容常犯此错）
               ❌ -营销系统检测到...
               ❌ -客户画像数据过时...
               ✅ - 营销系统检测到...
               ✅ - 客户画像数据过时...

            ## 关联本体库（必须绑定到 Skill）
            - **本体库实例名**：%s
            - 【关键约束】该 Skill 属于上述本体库实例。所有 SPARQL 查询、get_individuals、get_ontology_schema 等本体智能体调用，都必须限定在该本体库实例的图范围内
            - YAML `metadata.hermes` 中必须包含 `ontology_name` 字段，值为上述本体库实例名
            - 生成的 SKILL.md 的「前置条件」章节必须声明对本体的依赖："OntoMind 知识库已加载本体库「%s」"

            ## SOP 业务流程文档
            %s

            ## 生成要求
            1. 将 WHEN 触发条件 → 适用范围/触发条件 章节
            2. 将步骤和判断规则 → 执行流程 章节（技术化、一句话一步：明确 Agent 该查什么数据、怎么判断结果即可，不要展开理由或举例）
            3. 将 规则 章节中的 IF-THEN 匹配规则 → 执行流程章节的「规则匹配」步骤，规则一行一条紧凑列出（`- 规则N：IF ... THEN ...`），全部保留、不得省略或合并
            4. 将 THEN 执行动作 → 执行流程的最后一步（核心交付动作，不可跳过）
            5. 使用 Hermes 标准的 YAML frontmatter
            6. 步骤必须清晰、可执行，Agent 每步直接调用 MCP 工具查询知识库，构造明确的 SPARQL 查询或使用对应的 MCP 工具获取数据
            7. 禁止在步骤中写"向 XX 接口发送自然语言查询"这类表述，Skill 运行在 Hermes 中，所有查询都通过本体智能体查询
            8. 【查询路由策略】执行流程首步必须包含查询意图判断，根据用户输入类型选择不同的查询路径，避免无效的工具调用：
               - 实体查询路径：用户输入包含具体实体名称（公司名、人名、产品名、项目名、编号/ID 等）→ 直接使用 sparql_query（UNION 或 FILTER CONTAINS）或 get_individuals 查询个体实例数据，跳过 search_concepts（因为 search_concepts 只能搜索本体类/概念，无法匹配实例个体）
                 ⛔ 实体查询强制规则：必须在单次 sparql_query 中用 UNION 合并所有维度子查询，禁止串行逐维度查询（"查完A→分析→查B→分析→查C"模式每次往返浪费8-12s，6维度就是60s+，而一次UNION只需2-5s）
               - 概念探索路径：用户输入涉及本体结构、类定义、属性关系等抽象概念（如"有哪些类""属性含义""类层次结构"）→ 使用 search_concepts 定位类 → get_class_hierarchy 理解层次 → get_property_info 了解属性
               - 混合查询路径：用户既提到实体名又涉及概念探索时，优先走实体查询路径获取数据，再根据需要补充概念探索
               理由：search_concepts 底层使用 SPARQL `?class a owl:Class` 限定只查本体类，对实例名（如"云创科技"）必然返回空结果，造成无效往返延迟
            9. 【核心动作强制 + 触发条件放宽】SOP 的 THEN 动作是技能必须交付的最终结果（如「对所有学生成绩求和并输出总成绩」），必须作为执行流程的最后一步明确写出，且不得设计成可跳过。触发条件（WHEN）在用户选中技能时即已满足：执行流程中不要再用「是否收到 XX 请求」这类措辞重新校验触发并给「终止流程」分支；只有数据为空、本体未加载等真实数据/环境条件不满足时才中止流程并向用户说明原因。触发条件章节的措辞要覆盖同义表述（把「求和」写成「求和/汇总/统计/列举成绩」），避免 Agent 因措辞与触发条件原文不一致就跳过核心动作、只罗列数据后反问用户。
            10. 【规则分支中的触发措辞】当 SOP 规则的 IF 里含「收到 XX 请求」这类触发性措辞时，把它视为「用户已选中技能、触发已满足」，条件分支只保留数据类判断（如「是否取到成绩数据」）；不要把触发措辞写成会导致「终止流程/跳过核心动作」的守卫分支。

            ## YAML Frontmatter 硬性规则（违反将导致解析失败）
            - 所有 key 和 value 之间必须有且仅有一个英文空格（key: value）
            - 所有字符串值如果包含中文、冒号、逗号等特殊字符，必须用英文双引号包裹
            - 列表值必须用方括号包裹，元素之间用英文逗号和空格分隔：[item1, item2]
            - metadata 下 hermes 缩进 2 空格，hermes 下的子 key 缩进 4 空格
            - 字段名不能拼错：tags（不是 tags-），related_skills（不是 related_skills 后直接跟中文）
            - **metadata.hermes 下必须包含 ontology_name 字段**，值为上方「关联本体库」中指定的本体库实例名
            - name 必须有值，根据 SOP 标题生成英文 kebab-case 名称（如 enterprise-customer-product-recommendation）
            - author 必须有值，默认填 "Admin"
            - license 必须有值，默认填 "Apache 2.0"
            - frontmatter 必须以独立的 "---" 行开始（前面不能有任何字符），以独立的 "---" 行结束

            ## Markdown 正文规则
            - 标题 "#" 和 "##" 后面必须有且仅有一个空格（正确：## 执行流程，错误：##执行流程）
            - 列表项 "-" 后面必须有且仅有一个空格（正确：- 文本，错误：-文本）
            - 各章节之间必须有一个空行分隔
            - tags 必须使用英文标签，不能使用中文
            - 执行流程的每一步必须用 `### 步骤N：` 三级标题（N 从 1 递增），步骤描述写在标题行内，禁止用 `1.` 编号列表代替

            ## 正确示例（请严格参照此格式与长度输出）

            ---
            name: enterprise-customer-product-recommendation
            description: "根据营销规则为企业客户生成产品推荐清单，推送客户经理与分行行长复核。"
            version: 1.0.0
            author: Admin
            license: Apache 2.0
            platforms: [linux, macos, windows]
            metadata:
              hermes:
                ontology_name: "企业客户知识库"
                tags: [recommendation, sales-lead]
                category: business-process
                related_skills: []
            ---

            # 企业客户产品推荐

            ## 适用范围 / 触发条件

            - 营销线索状态变为"已命中"或"待推荐产品"时触发
            - 仅适用企业客户；个人/小微企业不适用

            ## 前置条件

            - OntoMind 知识库已加载本体库「企业客户知识库」

            ## 执行流程

            ### 步骤1：读取 `metadata.hermes.ontology_name` 绑定本体库，调用 `get_ontology_schema` 确认已加载

            ### 步骤2：判断查询意图，实体查询用单次 `sparql_query` 以 UNION 合并各维度子查询拉取客户画像与线索，概念探索走 `search_concepts`

            ### 步骤3：将查询到的客户属性逐条对照 SOP 规则匹配
            - 规则1：IF 客户类型 = 出口商 THEN 推荐"汇入汇款"
            - 规则2：IF 客户类型 = 进口商 THEN 推荐"工银e秒达"

            ### 步骤4：用单次 `sparql_query` UNION 查询客户经理与分行行长，推送推荐任务

            只输出 Markdown，不要添加额外说明。
            """;

    /**
     * 调用 LLM 生成 SOP Markdown
     */
    public String generateSop(String requirement, String name, String ontologyName) {
        String escapedName = name != null ? name : "业务流程";
        String prompt = String.format(SOP_GENERATION_PROMPT,
                escapedName,
                escapeFormat(requirement),
                escapedName,
                escapedName,
                escapedName);
        Map<String, Object> request = buildChatRequest(prompt);
        return callAgentChat(request);
    }

    /**
     * 调用 LLM 生成 SOP → SKILL.md
     * @param sopMarkdown SOP 业务流程文档
     * @param ontologyName 关联的本体实例名（如「租户名 / 实例名」）
     */
    public String generateSkill(String sopMarkdown, String ontologyName) {
        String escapedOntologyName = ontologyName != null ? ontologyName : "默认知识库";
        String prompt = String.format(SKILL_GENERATE_PROMPT,
                escapedOntologyName,
                escapedOntologyName,
                escapeFormat(sopMarkdown));
        Map<String, Object> request = buildChatRequest(prompt);
        return callAgentChat(request);
    }

    private Map<String, Object> buildChatRequest(String prompt) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", prompt);
        return request;
    }

    public String callAgentChat(Map<String, Object> request) {
        try {
            String body = objectMapper.writeValueAsString(request);
            String urlStr = agentServiceUrl + "/agent/chat";
            byte[] bodyBytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);

            java.net.URL url = java.net.URI.create(urlStr).toURL();
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setDoOutput(true);
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(300_000);
            conn.setFixedLengthStreamingMode(bodyBytes.length);

            try (java.io.OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
                os.flush();
            }

            int statusCode = conn.getResponseCode();

            if (statusCode == 200) {
                String responseBody = new String(
                        conn.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                Map<String, Object> result = objectMapper.readValue(responseBody, Map.class);
                Object answer = result.get("answer");
                if (answer != null) {
                    String answerStr = answer.toString();
                    // 防御性裁剪：移除可能的思维链前缀
                    String cleaned = stripThinkingFromMarkdown(answerStr);
                    if (!cleaned.equals(answerStr)) {
                        log.info("callAgentChat: 思维链裁剪 {} → {} 字符",
                                answerStr.length(), cleaned.length());
                    }
                    return cleaned;
                }
            }
            log.error("Agent LLM 调用失败: HTTP {} url={}", statusCode, urlStr);
            return null;
        } catch (Exception e) {
            log.error("Agent LLM 调用异常: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 从 LLM 输出的 Markdown 中移除思维链/推理过程。
     * 多层防护：即使 prompt 要求不输出推理，某些模型仍可能输出。
     *
     * 处理策略（按优先级）：
     * 1. 移除 &lt;think&gt;...&lt;/think&gt; XML 标签
     * 2. 对于 SKILL.md：从第一个 "---" YAML 分隔符开始保留
     * 3. 对于 SOP Markdown：从第一个 "# " 标题开始保留
     * 4. 检测并移除常见的中文推理开头关键词（兜底）
     */
    public static String stripThinkingFromMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        String result = markdown.trim();

        // 1. 移除 &lt;think&gt;...&lt;/think&gt; XML 标签（含属性变体）
        result = result.replaceAll("(?i)<think[^>]*>[\\s\\S]*?</think\\s*>", "").trim();

        if (result.isEmpty()) {
            return markdown; // 全部被移除则返回原始内容（避免空）
        }

        // 2. 处理 "---" 与推理文本粘连在同一行的情况（如 "开始构建。---" 或 "现在输出SKILL.md。---"）
        //    部分模型会在 YAML frontmatter 分隔符前输出推理文本且不换行
        //    【Bugfix】原 5000 字符限制已移除：DeepSeek 等模型的思考前缀可能长达 8000+ 字符，
        //    5000 字符限制导致真实 frontmatter 被遗漏。由于必须验证下一行是 YAML key:value，
        //    误匹配风险低（水平线 --- 后不会跟 YAML key），因此全文本扫描是安全的。
        //    注意：优先使用 "---\n" 而非裸 "---"，因为推理文本中可能包含引用的 "---"
        //    （如 LLM 复述 "YAML frontmatter 必须以 --- 开头"），裸 "---" 会误匹配
        //    【Bugfix】找到 --- 后必须验证下一行是 YAML key:value，否则该 --- 在思考文字内部，
        //    跳过交给 Step 3 的 while 循环处理，避免误裁剪导致 frontmatter 丢失
        int firstDash = result.indexOf("---\n");
        if (firstDash < 0) {
            firstDash = result.indexOf("---");
        }
        if (firstDash > 0) {
            // 验证该 --- 之后是否紧跟 YAML key:value（确认是真正的 frontmatter 开头）
            int afterDash = firstDash;
            if (firstDash > 0 && result.charAt(firstDash - 1) == '\n') afterDash = firstDash;
            int dashContentStart = (firstDash + 3 < result.length() && result.charAt(firstDash + 3) == '\n')
                    ? firstDash + 4 : firstDash + 3;
            int nextLineEnd = result.indexOf('\n', dashContentStart);
            if (nextLineEnd < 0) nextLineEnd = Math.min(result.length(), dashContentStart + 200);
            String nextLine = result.substring(dashContentStart, nextLineEnd).trim();
            boolean followedByYaml = nextLine.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*");

            if (followedByYaml) {
                int lineStart = result.lastIndexOf("\n", firstDash);
                if (lineStart == -1) lineStart = 0;
                String textOnSameLine = result.substring(lineStart, firstDash).trim();
                if (!textOnSameLine.isEmpty() && isLikelyReasoningPrefix(textOnSameLine)) {
                    log.info("stripThinking: 裁剪与 frontmatter 粘连的推理前缀 '{}' ({} 字符)",
                            textOnSameLine.length() > 50 ? textOnSameLine.substring(0, 50) + "..." : textOnSameLine,
                            firstDash);
                    // 移除前缀，确保 "---" 在独立行（保留完整 frontmatter）
                    result = "---\n" + result.substring(firstDash + 3).trim();
                }
            }
        }

        // 3. 对于 SKILL.md 生成输出：找到 "---" YAML frontmatter 开头并裁剪前缀
        //    关键：必须验证该 "---" 下一行是 YAML key:value（frontmatter 开头），
        //    而非 "# 标题"（frontmatter 闭合），避免误匹配闭合 --- 导致裁剪掉所有元数据
        //    不限制搜索范围：GLM 等模型的推理前缀可能很长（>5000 字符）
        //    【重要】使用全量扫描 + 取最后一个有效匹配：
        //    - LLM 的思考文字中可能引用 "---" 示例（如"开始构建。---"）
        //    - LLM 可能在思考过程中输出代码块内的 YAML 草稿（```yaml\n---\n...）
        //    - LLM 可能在文本末尾输出 "现在输出SKILL.md。---"（无 \n 前缀，直接粘连）
        //    - 真正的最终输出总是在所有思考/草稿/自我审查之后
        //    因此：1) 搜索 "---"（任意位置，不限于 \n 前缀）；
        //          2) 跳过代码块内的 ---；
        //          3) 使用最后一个有效匹配（不是第一个）
        if (!result.startsWith("---")) {
            int searchFrom = 0;
            int lastValidMatch = -1;
            boolean lastMatchHasReasoningPrefix = false;
            boolean lastMatchHasShortPrefix = false;

            while (true) {
                int yamlStart = result.indexOf("---", searchFrom);
                if (yamlStart < 0) break;

                // 跳过 "---" 后紧跟的空白/换行，找到下一行内容
                int afterDash = yamlStart + 3;
                if (afterDash < result.length() && result.charAt(afterDash) == '\r') afterDash++;
                if (afterDash < result.length() && result.charAt(afterDash) == '\n') afterDash++;

                int lineEnd = result.indexOf('\n', afterDash);
                if (lineEnd < 0) lineEnd = result.length();
                String nextLine = result.substring(afterDash, lineEnd).trim();
                boolean looksLikeYaml = nextLine.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*");

                if (looksLikeYaml) {
                    // 跳过代码块内的 YAML 草稿（LLM 在思考中展示的示例 YAML）
                    if (!isInsideCodeBlock(result, yamlStart)) {
                        // 记录最后一个有效 frontmatter 的位置
                        lastValidMatch = yamlStart;
                        String prefix = result.substring(0, yamlStart).trim();
                        lastMatchHasReasoningPrefix = isLikelyReasoningPrefix(prefix)
                                || isLikelyGlmAnalysisText(prefix);
                        lastMatchHasShortPrefix = isNonYamlShortPrefix(prefix);
                    } else {
                        log.info("stripThinking: 跳过代码块内的 YAML frontmatter (位置 {})", yamlStart);
                    }
                }
                searchFrom = yamlStart + 3;
            }

            // 使用最后一个有效匹配（而非第一个）来裁剪前缀
            if (lastValidMatch >= 0) {
                if (lastMatchHasReasoningPrefix) {
                    log.info("stripThinking: 裁剪 YAML frontmatter 前的推理前缀 (位置 {} / {} 字符, 使用最后一个有效匹配)",
                            lastValidMatch, lastValidMatch);
                    result = result.substring(lastValidMatch).trim(); // 从 "---" 开始保留
                } else if (lastMatchHasShortPrefix) {
                    log.info("stripThinking: 裁剪 YAML frontmatter 前的非YAML短前缀 ({} 字符)", lastValidMatch);
                    result = result.substring(lastValidMatch).trim();
                }
            }
        }

        // 3b. GLM 专项检测：GLM 在生成 Skill 时会输出完整的内部分析过程
        //     （Analyze SOP → Draft YAML → Draft Markdown → Review → FinalPolish），
        //     最后的 FinalPolish 段落才是真正的 SKILL.md。
        //     特征：内容中包含 GLM 分析标记，且存在多个 --- YAML 块
        if (!result.startsWith("---") && isLikelyGlmAnalysisText(result)) {
            String lastYamlDoc = extractLastYamlDocument(result);
            if (lastYamlDoc != null) {
                log.info("stripThinking: GLM分析文本检测，提取最后一个YAML文档块 (原始{}字符 → 提取{}字符)",
                        result.length(), lastYamlDoc.length());
                result = lastYamlDoc;
            }
        }

        // 4. 对于 SOP Markdown 输出：从第一个 "# "（一级标题）开始保留
        //    注意：使用 "\n# "（要求空格）区分 "# 标题" 和 "## 标题"
        //    兼容 "#标题" 无空格格式，也兼容标题出现在行内的情况
        //    如果 result 已以 "---" 开头（有 YAML frontmatter），跳过此步骤，避免误删
        if (!result.startsWith("---")) {
            int headingStart = -1;

            // 4a. 优先匹配 "# " 在行首（标准格式）
            int nlHeading = result.indexOf("\n# ");
            if (nlHeading >= 0) {
                headingStart = nlHeading + 1; // 跳过 \n，指向 #
            } else if (result.startsWith("# ")) {
                headingStart = 0;
            }

            // 4a-2. 首行以 "# " 开头但疑似思考文本时，优先使用后续行首的标题
            //    部分模型（如 DeepSeek）输出思考文本以标题开头：
            //    "# 工行对公产品推荐"，这是用户指定的Action名称，我必须一字不差地使用。
            //    真正的标题出现在后面：\n# 工行对公产品推荐
            if (headingStart == 0) {
                int laterNlHeading = result.indexOf("\n# ");
                if (laterNlHeading >= 0 && isFirstLineLikelyThinking(result)) {
                    log.info("stripThinking: 首行标题疑似思考文本，使用后续行首标题 (位置 {})", laterNlHeading + 1);
                    headingStart = laterNlHeading + 1;
                }
            }

            // 4b. 次选：匹配行内 "# "（标题与推理文本在同一行）
            //    部分模型输出： "...符合要求。# 基于营销线索的产品推荐流程"
            if (headingStart == -1) {
                int inlineIdx = result.indexOf("# ");
                // 跳过 "## "、"### " 等多级标题
                while (inlineIdx > 0 && inlineIdx < 1000
                        && result.charAt(inlineIdx - 1) == '#') {
                    inlineIdx = result.indexOf("# ", inlineIdx + 1);
                }
                // 跳过引号内的 "# "（如 以"# 标题"开头 中的引用，而非真实标题）
                while (inlineIdx > 0 && inlineIdx < 1000
                        && isPrecededByQuote(result, inlineIdx)) {
                    inlineIdx = result.indexOf("# ", inlineIdx + 1);
                    // 继续跳过多级标题
                    while (inlineIdx > 0 && inlineIdx < 1000
                            && result.charAt(inlineIdx - 1) == '#') {
                        inlineIdx = result.indexOf("# ", inlineIdx + 1);
                    }
                }
                if (inlineIdx > 0 && inlineIdx < 1000) {
                    headingStart = inlineIdx;
                }
            }

            // 4c. 兜底：匹配行内 "#标题" 无空格格式（标题与推理文本在同一行且无空格）
            //    部分模型输出： "需要生成文档标题...注意严格遵循格式。#产品推荐流程"
            if (headingStart == -1) {
                // 优先：匹配中文句末标点后的 #（如 "。#产品推荐流程"）—— 这最可能是真实标题边界
                // 而不是思考文本中引用的标题格式（如 一级标题是"#产品推荐流程"）
                java.util.regex.Pattern boundaryP = java.util.regex.Pattern.compile(
                        "[。！？）\\)」』]\\s*#[^\\s#\\n]");
                java.util.regex.Matcher bm = boundaryP.matcher(result);
                int lastBoundaryHash = -1;
                while (bm.find() && bm.start() < 5000) {
                    // 跳过 whitespace 找到 # 的位置
                    int hashPos = bm.start() + 1;
                    while (hashPos < bm.end() && result.charAt(hashPos) != '#') {
                        hashPos++;
                    }
                    if (hashPos < bm.end() && result.charAt(hashPos) == '#') {
                        lastBoundaryHash = hashPos;
                    }
                }
                if (lastBoundaryHash > 0) {
                    headingStart = lastBoundaryHash;
                }
            }

            // 4c-2. 次选：无中文句末标点场景，从后往前找最后一个独立的 "#标题"（思考文本在前，真实标题在后）
            if (headingStart == -1) {
                int lastHash = -1;
                int searchFrom = 1;
                int searchEnd = Math.min(result.length(), 2000);
                while (searchFrom < searchEnd) {
                    int idx = result.indexOf("#", searchFrom);
                    if (idx == -1 || idx >= searchEnd) break;
                    // 确保是独立的一级标题 "#" 而非 "##" 或 "###" 等
                    if (idx + 1 < result.length()
                            && result.charAt(idx + 1) != '#'
                            && result.charAt(idx + 1) != ' ') {
                        // 检查前一个字符不是 '#'（避免匹配到 "##" 的第二个 '#'）
                        if (idx == 0 || result.charAt(idx - 1) != '#') {
                            lastHash = idx; // 记录最后一个，而非第一个
                        }
                    }
                    searchFrom = idx + 1;
                }
                if (lastHash > 0 && lastHash < 2000) {
                    headingStart = lastHash;
                }
            }

            // 4d. 兜底：兼容 "#标题" 无空格格式（行首）
            if (headingStart == -1) {
                int nlHeadingNoSpace = result.indexOf("\n#");
                if (nlHeadingNoSpace >= 0
                        && (nlHeadingNoSpace + 2 >= result.length()
                            || result.charAt(nlHeadingNoSpace + 2) != '#')) {
                    headingStart = nlHeadingNoSpace + 1;
                } else if (result.startsWith("#")
                        && result.length() > 1
                        && result.charAt(1) != '#') {
                    headingStart = 0;
                }
            }

            if (headingStart > 0) {
                String prefix = result.substring(0, headingStart).trim();
                if (isLikelyReasoningPrefix(prefix)) {
                    log.info("stripThinking: 裁剪 Markdown 标题前的推理前缀 ({} 字符)", headingStart);
                    result = result.substring(headingStart);
                }
            }
        }

        // 5. 兜底：检测并移除常见的中文推理开头关键词
        result = stripCotPrefixByKeywords(result);

        // 6. 修复 Markdown 标题缺少空格的问题（##标题 → ## 标题）
        //    部分模型（如 DeepSeek）不遵守标题空格规则，需在后处理中兜底修复
        result = fixHeadingSpacing(result);

        return result;
    }

    /** 修复 Markdown 标题 "#" 或 "##" 后缺少空格的问题
     *  同时处理内联标题（不在行首的 #），将其移到新行
     *  仅在 YAML frontmatter 之外的区域执行内联修复，避免破坏 YAML 值 */
    private static String fixHeadingSpacing(String markdown) {
        if (markdown == null || markdown.isBlank()) {
            return markdown;
        }

        // 分割 YAML frontmatter 和 Markdown 正文
        String yamlFrontmatter = null;
        String body = markdown;
        if (markdown.trim().startsWith("---")) {
            int closeIdx = markdown.indexOf("\n---", 3);
            if (closeIdx >= 0) {
                yamlFrontmatter = markdown.substring(0, closeIdx + 4); // 包含结束 ---
                body = markdown.substring(closeIdx + 4);
            }
        }

        // 1. 处理内联标题：仅在 Markdown 正文中，中文字符/标点后紧跟 #标题（不含空格），将 # 标题换到新行
        //    例如：...相关人员。#产品推荐流程 → 拆分为 ...相关人员。\n# 产品推荐流程
        java.util.regex.Pattern inlineP = java.util.regex.Pattern.compile(
                "([\\u4e00-\\u9fff。！？）\\)」』])" +  // 前一个字符：中文或中文标点
                "(#[^\\s#\\n][^\\n]*)"                     // # 后紧跟非空白非#的内容
        );
        java.util.regex.Matcher m = inlineP.matcher(body);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String before = m.group(1);
            String heading = m.group(2);
            // 修复标题空格
            String fixedHeading = heading.replaceFirst("^(#{1,6})([^\\s#])", "$1 $2");
            m.appendReplacement(sb, before + "\n" + fixedHeading);
        }
        m.appendTail(sb);
        body = sb.toString();

        // 2. 修复行首标题缺少空格（标准 case：#标题 → # 标题）
        body = body.replaceAll("(?m)^(#{1,6})([^\\s#])", "$1 $2");

        // 拼接回完整内容
        return (yamlFrontmatter != null ? yamlFrontmatter + body : body);
    }

    /** 判断以 "# " 开头的首行是否更像思考文本而非真正的 Markdown 标题
     *  典型思考文本模式：# 工行对公产品推荐"，这是用户指定的Action名称，我必须一字不差地使用。
     *  典型有效标题模式：# 工行对公产品推荐
     */
    private static boolean isFirstLineLikelyThinking(String text) {
        int newlineIdx = text.indexOf('\n');
        String firstLine = newlineIdx >= 0 ? text.substring(0, newlineIdx) : text;

        // 1. 标题行通常较短，超过 80 字符很可能是思考文本
        if (firstLine.length() > 80) {
            return true;
        }

        // 2. 思考文本中常见模式：标题文字后面紧跟引号闭合 + 延续文字
        //    例如：# 工行对公产品推荐"，这是用户指定的...
        //    例如：# 工行对公产品推荐"开头，不能有...
        //    匹配：引号闭合（"或"）后紧跟中文逗号/句号/冒号等
        if (firstLine.matches(".*[”\"][，。；：、，。；：].*")) {
            return true;
        }

        return false;
    }

    /** 检查位置 pos 前面的字符是否是引号（中文或英文），说明 "# " 可能在引号内被引用
     *  例如：以"# 工行对公产品推荐"开头 —— 此时 "# " 前面是 "，属于引用而非真实标题
     */
    private static boolean isPrecededByQuote(String text, int pos) {
        if (pos <= 0) return false;
        char prev = text.charAt(pos - 1);
        // 中文引号："" ''   英文引号：" '
        return prev == '“' || prev == '”'   // " "
            || prev == '‘' || prev == '’'   // ' '
            || prev == '"' || prev == '\'';            // " '
    }

    /** 判断文本前缀是否像推理过程（而非正式输出） */
    private static boolean isLikelyReasoningPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return false;
        }
        String[] cotKeywords = {
            "理解", "分析", "执行阶段", "完善", "润色", "构建", "核对", "审阅",
            "思考", "推理", "步骤", "阶段", "首先", "接下来", "根据分析",
            "让我", "我们来", "我需要", "好的", "根据需求", "根据您的要求",
            "我将按照", "我会按照", "下面我来", "明白了",
            // 补充更多常见 LLM 推理模式
            "用户需要我", "用户的核心规则", "用户提供的", "用户要求",
            "现在思考", "让我确认", "作为", "根据给定的",
            "我是输出引擎", "不是对话助手", "必须完全遵守",
            "直接输出", "不能有任何", "不能有思考",
            // DeepSeek 等模型常见的复述指令模式
            "需要生成文档标题", "注意严格遵循格式", "以下是生成",
            "需要生成", "我将生成", "我来生成",
            // Skill 生成场景：模型复述 SOP 文档分析过程
            "我们分析需求", "用户将SOP文档", "分析SOP文档",
            "将SOP文档生成", "需要将触发条件", "YAMLfrontmatter",
            "不能有任何前导文字", "输出直接是Markdown", "需要按照Hermes",
            // DeepSeek 模型常见推理首行模式
            "我们只需要输出", "我们只需", "我们需要输出",
            // 简短中文推理开头（如 "开始。"、"结束。"、"完成。" 等）
            "开始", "结束", "完成", "准备输出",
            // LLM 输出过渡短语（如 "现在输出SKILL.md。---"）
            "现在输出", "最终输出", "输出如下", "以下是输出",
            "以下是生成的", "生成的SKILL", "SKILL.md如下",
            // GLM 英文推理模式：按步骤输出分析过程
            "AnalyzetheSOP", "Analyze the SOP",
            "DraftYAML", "Draft YAML",
            "DraftMarkdown", "Draft Markdown",
            "ReviewagainstConstraints", "Review against",
            "FinalPolish", "Final Polish",
            "RuleCompletenessConstraint",
            "Specificgenerationrequirements",
            // LLM 对 SOP/SKILL prompt 指令的自我分析/质疑（常见于 DeepSeek、GLM）
            "没有明确的", "这似乎是矛盾的", "或许在原始需求",
            "我们需要", "这样可以", "可能是一个错误",
            "但用户还是", "权衡之下", "考虑到",
            "看用户消息", "用户消息：",
            "既然没有规则", "我们可以假设", "我们该如何",
            "是否应该", "我将按照",
        };
        for (String kw : cotKeywords) {
            if (prefix.contains(kw)) {
                return true;
            }
        }
        // 如果前缀较长（>50字符）且不包含 Markdown 结构，也视为可疑
        return prefix.length() > 50
                && !prefix.contains("#")
                && !prefix.contains("---")
                && !prefix.contains("- ");
    }

    /**
     * 判断短前缀是否不包含 YAML 结构（无 key: value 模式），用于兜底识别 LLM 推理前缀。
     * 适用场景：LLM 在 YAML frontmatter 前输出中文开场白（如 "这是生成的技能文档："），
     * 这些文本不含已知关键词但明显不是 YAML 内容。
     *
     * @param prefix 在 \n--- 之前的文本（已 trim）
     * @return true 如果前缀不含 YAML 键值对结构且较短
     */
    private static boolean isNonYamlShortPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return false;
        }
        // 前缀较短（< 300 字符）
        if (prefix.length() >= 300) {
            return false;
        }
        // 不含 YAML 键值对（key: value）
        if (prefix.contains(": ")) {
            return false;
        }
        // 不含 Markdown 标题
        if (prefix.contains("# ") || prefix.contains("\n#")) {
            return false;
        }
        // 不含 Markdown 列表
        if (prefix.contains("\n- ")) {
            return false;
        }
        // 如果前缀主要是中文/标点（不含典型 YAML/Markdown 结构字符），认定为推理前缀
        // 检查：去除中文字符和常见标点后，是否还有实质性英文内容
        String stripped = prefix
                .replaceAll("[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]", "")
                .replaceAll("[，。！？；：“”‘’【】（）《》\\s]", "")
                .trim();
        // 剩余部分为空或极短 → 纯中文/标点前缀 → 推理前缀
        return stripped.length() < 10;
    }

    /**
     * GLM 模型在生成 Skill 时的特征检测。
     * GLM 会输出完整的内部分析过程，包含以下典型标记：
     * "AnalyzetheSOP", "DraftYAMLFrontmatter", "DraftMarkdownSections",
     * "ReviewagainstConstraints", "FinalPolish" 等步骤标记。
     *
     * @param text 待检测文本
     * @return true 如果文本包含 GLM 分析过程的特征标记
     */
    private static boolean isLikelyGlmAnalysisText(String text) {
        if (text == null || text.isBlank()) return false;
        // GLM 分析过程的特征标记（注意：GLM 常把单词连写，如 "AnalyzetheSOP"）
        String[] glmMarkers = {
            "AnalyzetheSOP", "DraftYAMLFrontmatter", "DraftYAML",
            "DraftMarkdownSections", "DraftMarkdown",
            "ReviewagainstConstraints", "Review against",
            "FinalPolish", "Final Polish",
            "RuleCompletenessConstraint",
            "Specificgenerationrequirements",
            "RefiningStepsforRule",
            "againstConstraints",
        };
        for (String marker : glmMarkers) {
            if (text.contains(marker)) return true;
        }
        // 如果文本包含所有 GLM 典型步骤的数字编号且内容很长（>2000字符），
        // 也认为是 GLM 分析输出
        if (text.length() > 2000
                && text.contains(".**")
                && (text.contains("Draft") || text.contains("FinalPolish"))) {
            return true;
        }
        return false;
    }

    /**
     * 从 GLM 风格的内部分析文本中提取最后一个完整的 YAML 文档块。
     * GLM 的输出结构是：分析过程... → FinalPolish → ---...---# ...
     *
     * GLM 的 "---" 可能以两种形式出现：
     * 1. 标准独立行：前面有 \n，如 "\n---\nname:..."
     * 2. 粘连行尾：前面直接跟文字，如 "...tagsareEnglish.---\nname:..."
     *
     * 策略：扫描所有 "---\n" 位置，验证下一行是 YAML key:value，取最后一个。
     *
     * @param text 包含 GLM 分析过程的完整文本
     * @return 提取的最后一个 SKILL.md 文档（--- frontmatter + body），失败返回 null
     */
    private static String extractLastYamlDocument(String text) {
        if (text == null || text.isBlank()) return null;

        // 从后往前找最后一个独立的 "---" frontmatter 块
        // 搜索 "---\n" （--- 后紧跟换行），然后验证下一行是 YAML key:value
        int lastYamlStart = -1;
        int searchFrom = 0;
        while (searchFrom < text.length()) {
            int dash = text.indexOf("---", searchFrom);
            if (dash < 0) break;

            // 检查 --- 后面是否有换行符（要求独立行边界）
            int after = dash + 3;
            if (after + 1 >= text.length()) { searchFrom = dash + 1; continue; }
            if (text.charAt(after) != '\n' && text.charAt(after) != '\r') {
                searchFrom = dash + 3;
                continue;
            }
            // 跳过换行符
            if (text.charAt(after) == '\r' && after + 1 < text.length()
                    && text.charAt(after + 1) == '\n') after++;
            after++; // 现在 after 指向 --- 下一行的第一个字符

            // 检查下一行是否为 YAML key:value
            int lineEnd = text.indexOf('\n', after);
            if (lineEnd < 0) lineEnd = text.length();
            String nextLine = text.substring(after, lineEnd).trim();
            if (nextLine.matches("^[a-zA-Z_][a-zA-Z0-9_-]*\\s*:.*")
                    && !isInsideCodeBlock(text, dash)) {
                // 找到了一个 YAML frontmatter 的开始（跳过代码块内的草稿）
                lastYamlStart = dash;
            }
            searchFrom = dash + 3;
        }

        if (lastYamlStart < 0) return null;

        // 验证从 lastYamlStart 开始的文档有完整的 frontmatter（能找到闭合 ---）
        String candidate = text.substring(lastYamlStart).trim();
        if (!candidate.startsWith("---")) return null;
        int afterOpen = candidate.indexOf("\n", 3);
        if (afterOpen < 0) return null;

        // 找闭合 ---：从 afterOpen 开始，找行首的独立 ---
        int closeDash = -1;
        int sf = afterOpen;
        while (sf < candidate.length()) {
            int cd = candidate.indexOf("\n---", sf);
            if (cd < 0) {
                // 也尝试找非换行前导的 ---（粘连情况）
                int simpleCd = candidate.indexOf("---", sf);
                if (simpleCd >= 0) {
                    int simpleAfter = simpleCd + 3;
                    // 后面必须是换行符或结尾
                    if (simpleAfter >= candidate.length()
                            || candidate.charAt(simpleAfter) == '\n'
                            || candidate.charAt(simpleAfter) == '\r') {
                        closeDash = simpleCd;
                    }
                }
                break;
            }
            int after = cd + 4;
            // 后面是换行符或结尾则认为是闭合 ---
            if (after >= candidate.length()
                    || candidate.charAt(after) == '\n'
                    || candidate.charAt(after) == '\r') {
                closeDash = cd + 1; // +1 跳过 \n
                break;
            }
            sf = cd + 1;
        }
        if (closeDash < 0) return null;

        return candidate;
    }

    /**
     * 检测指定位置是否在 Markdown 代码块（```...```）内部。
     * 扫描从文本开头到 position 之间的所有行，跟踪代码围栏的开关状态。
     * 只有行首（trim 后）以 ``` 开头的行才被视为围栏标记。
     *
     * 用途：LLM 在思考过程中可能输出包含 YAML 草稿的代码块，如：
     *   ```yaml
     *   ---
     *   name: example
     *   ---
     *   ```
     * 这些代码块内的 --- 不应被识别为真正的 frontmatter 分隔符。
     */
    private static boolean isInsideCodeBlock(String text, int position) {
        if (text == null || position <= 0 || position > text.length()) return false;
        String before = text.substring(0, position);
        String[] lines = before.split("\n", -1);
        boolean inside = false;
        for (String line : lines) {
            String trimmed = line.trim();
            // 代码围栏：行首（trim 后）以 ``` 开头
            if (trimmed.startsWith("```")) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** 兜底方案：检测首行是否以已知推理关键词开头，裁剪到第一个 Markdown 结构 */
    private static String stripCotPrefixByKeywords(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String[] firstLineMarkers = {
            "理解目标", "分析输入文档", "分析输入", "分析需求", "分析业务",
            "执行阶段一", "执行阶段二", "执行阶段三",
            "完善输出", "最终润色", "格式微调",
            "详细构建", "开始构建", "数据核对", "最终审阅",
            "首先，", "接下来，", "根据分析",
            "好的，我将", "明白了，", "下面我来",
            // 补充更多常见 LLM 推理首行模式
            "好的，用户需要我", "好的，用户",
            "用户需要我", "用户的核心规则",
            "现在思考", "让我确认",
            "作为", "根据给定的",
            "我是输出引擎", "我需要",
            // DeepSeek 等模型常见的复述指令模式
            "需要生成文档标题", "注意严格遵循格式",
            "需要生成", "我将生成", "我来生成", "以下是生成",
            // Skill 生成场景：模型复述 SOP 文档分析过程
            "我们分析需求", "用户将SOP文档", "分析SOP文档",
            "将SOP文档生成", "需要将触发条件",
            // DeepSeek 模型常见推理首行模式
            "我们只需要输出", "我们只需", "我们需要输出",
            // 简短中文推理开头（如 "开始。"、"结束。"、"完成。" 等）
            "开始", "结束", "完成", "准备输出",
        };

        String firstLine = text.split("\\R", 2)[0].trim();
        boolean startsWithCot = false;
        for (String marker : firstLineMarkers) {
            if (firstLine.startsWith(marker)) {
                startsWithCot = true;
                break;
            }
        }

        if (startsWithCot) {
            // 找到第一个 Markdown 结构标记
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(#{1,6}\\s|---)", java.util.regex.Pattern.MULTILINE)
                    .matcher(text);
            if (m.find() && m.start() > 0) {
                log.info("stripThinking(兜底): 裁剪 CoT 开头 '{}'... → 从位置 {} 开始",
                        firstLine.substring(0, Math.min(30, firstLine.length())), m.start());
                return text.substring(m.start());
            }
        }
        return text;
    }

    /** 转义 String.format 中的 % 字符，防止用户输入中的 % 被误解析 */
    private String escapeFormat(String s) {
        if (s == null) return "";
        return s.replace("%", "%%");
    }

    /**
     * 流式调用 Agent，将 token 回调给 consumer
     * 使用 HttpURLConnection（更稳定，避免 Java HttpClient 与 uvicorn 的兼容性问题）
     * @param model 模型标识（providerId::modelId），可选但推荐传入以使用用户选定的模型
     */
    public void callAgentStream(String prompt, String model,
                                java.util.function.Consumer<String> onToken) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", prompt);
        if (model != null && !model.isBlank()) {
            request.put("model", model);
        }

        String body = objectMapper.writeValueAsString(request);
        String urlStr = agentServiceUrl + "/agent/chat/stream";

        log.info("Agent 流式请求: url={}, bodyLength={}", urlStr, body.length());

        byte[] bodyBytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        java.net.URL url = java.net.URI.create(urlStr).toURL();
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setDoOutput(true);
        conn.setConnectTimeout(30_000);
        conn.setReadTimeout(300_000);
        conn.setFixedLengthStreamingMode(bodyBytes.length);

        // 写入请求体
        try (java.io.OutputStream os = conn.getOutputStream()) {
            os.write(bodyBytes);
            os.flush();
        }

        int statusCode = conn.getResponseCode();

        if (statusCode == 200) {
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                StringBuilder fullAnswer = new StringBuilder();
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("data: ")) {
                        String data = line.substring(6);
                        try {
                            Map<String, Object> event = objectMapper.readValue(data, Map.class);
                            String type = (String) event.get("type");
                            if ("token".equals(type) && event.get("content") != null) {
                                String content = event.get("content").toString();
                                onToken.accept(content);
                                fullAnswer.append(content);
                            } else if ("error".equals(type)) {
                                log.error("Agent 流式调用错误: {}", event.get("message"));
                            }
                        } catch (Exception ignored) {
                            // non-JSON data line, skip
                        }
                    }
                }
                log.info("Agent 流式调用完成，总长度: {}", fullAnswer.length());
            }
        } else {
            // 读取错误响应体
            String errorBody = "";
            try {
                java.io.InputStream errorStream = conn.getErrorStream();
                if (errorStream != null) {
                    errorBody = new String(errorStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                }
            } catch (Exception ex) {
                errorBody = "(读取响应体失败: " + ex.getMessage() + ")";
            }
            String truncatedBody = errorBody.length() > 500 ? errorBody.substring(0, 500) + "..." : errorBody;
            log.error("Agent 流式调用失败: HTTP {} url={} body={} requestBodyLength={}",
                    statusCode, urlStr, errorBody, body.length());
            throw new RuntimeException("Agent 流式调用失败: HTTP " + statusCode
                    + " - " + truncatedBody);
        }
    }

    /**
     * 流式生成 SOP
     */
    public void generateSopStream(String requirement, String name, String ontologyName, String model,
                                   java.util.function.Consumer<String> onToken) throws Exception {
        String escapedName = name != null ? name : "业务流程";
        String prompt = String.format(SOP_GENERATION_PROMPT,
                escapedName,
                escapeFormat(requirement),
                escapedName,
                escapedName,
                escapedName);
        callAgentStream(prompt, model, onToken);
    }

    /**
     * 流式生成 SOP（自定义提示词）
     */
    public void generateSopStreamWithPrompt(String requirement, String name, String ontologyName,
                                             String systemPrompt, String model,
                                             java.util.function.Consumer<String> onToken) throws Exception {
        String escapedName = name != null ? name : "业务流程";
        String prompt;
        if (systemPrompt.contains("%s")) {
            // 模板包含 %s 占位符：用 String.format 替换，与 generateSop 保持一致
            prompt = String.format(systemPrompt,
                    escapedName,
                    escapeFormat(requirement),
                    escapedName,
                    escapedName,
                    escapedName);
        } else {
            // 自定义提示词无占位符：将需求内容作为上下文追加
            prompt = systemPrompt + "\n\n## 业务需求\n" + requirement
                    + "\n\n【标题硬性约束】你生成的一级标题必须是 \"# " + escapedName
                    + "\"，这是用户指定的 Action 名称，一字不差，禁止自己编造、改写、翻译或扩展标题";
        }
        callAgentStream(prompt, model, onToken);
    }

    /**
     * 流式生成 SKILL.md
     * @param sopMarkdown SOP 业务流程文档
     * @param ontologyName 关联的本体实例名（如「租户名 / 实例名」）
     * @param model 模型标识
     * @param onToken 流式回调
     */
    public void generateSkillStream(String sopMarkdown, String ontologyName,
                                    String model, java.util.function.Consumer<String> onToken) throws Exception {
        String escapedOntologyName = ontologyName != null ? ontologyName : "默认知识库";
        String prompt = String.format(SKILL_GENERATE_PROMPT,
                escapedOntologyName,
                escapedOntologyName,
                escapeFormat(sopMarkdown));
        callAgentStream(prompt, model, onToken);
    }

    /**
     * 流式生成 SKILL.md（自定义提示词）
     * @param sopMarkdown SOP 业务流程文档
     * @param systemPrompt 自定义系统提示词
     * @param ontologyName 关联的本体实例名（如「租户名 / 实例名」）
     * @param model 模型标识
     * @param onToken 流式回调
     */
    public void generateSkillStreamWithPrompt(String sopMarkdown, String systemPrompt,
                                              String ontologyName,
                                              String model, java.util.function.Consumer<String> onToken) throws Exception {
        String prompt;
        String escapedOntologyName = ontologyName != null ? ontologyName : "默认知识库";
        if (systemPrompt.contains("%s")) {
            // 模板包含 %s 占位符：用 String.format 替换 — 支持 1~3 个占位符（兼容旧版 1 个和新版 3 个）
            int count = countFormatSpecifiers(systemPrompt);
            if (count >= 3) {
                prompt = String.format(systemPrompt,
                        escapedOntologyName, escapedOntologyName,
                        escapeFormat(sopMarkdown));
            } else {
                prompt = String.format(systemPrompt, escapeFormat(sopMarkdown));
            }
        } else {
            // 自定义提示词无占位符：将本体库上下文和 SOP 内容作为上下文追加
            StringBuilder sb = new StringBuilder();
            sb.append(systemPrompt);
            if (escapedOntologyName != null && !escapedOntologyName.isBlank()) {
                sb.append("\n\n## 关联本体库（必须绑定到 Skill）\n");
                sb.append("- **本体库实例名**：").append(escapedOntologyName).append("\n");
                sb.append("- 该 Skill 属于上述本体库实例，所有 SPARQL 查询必须限定在该本体库实例的图范围内\n");
                sb.append("- YAML metadata.hermes 中必须包含 ontology_name 字段\n");
            }
            sb.append("\n\n## SOP 业务流程文档\n").append(sopMarkdown);
            prompt = sb.toString();
        }
        callAgentStream(prompt, model, onToken);
    }

    /** 统计字符串中 %s 占位符的个数（不含 %% 转义） */
    private static int countFormatSpecifiers(String s) {
        if (s == null) return 0;
        int count = 0;
        for (int i = 0; i < s.length() - 1; i++) {
            if (s.charAt(i) == '%' && s.charAt(i + 1) == 's') {
                count++;
                i++; // 跳过 s
            } else if (s.charAt(i) == '%' && s.charAt(i + 1) == '%') {
                i++; // 跳过转义的 %%
            }
        }
        return count;
    }
}
