package com.ontomind.instantiation.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 实例化流水线 TTL 后处理工具。
 *
 * 从 Python 端 {@code src/ontomind_knowledge/pipeline.py} 平移而来，用于在 RML 生成引擎 Java 化后
 * 保持 TTL 处理行为与历史一致。全部为纯字符串/正则处理，无外部依赖，可单测。
 *
 * 对应 Python 函数：
 * <ul>
 *   <li>{@link #maskStringLiterals} ← {@code _mask_string_literals}</li>
 *   <li>{@link #filterRmlMapperSchemaDuplicates} ← {@code _filter_rmlmapper_schema_duplicates}</li>
 *   <li>{@link #stripNamedIndividuals} ← {@code _strip_named_individuals}</li>
 *   <li>{@link #deduplicateTurtleDeclarations} ← {@code _deduplicate_turtle_declarations}</li>
 *   <li>{@link #addInverseOfDeclarations} ← {@code _add_inverse_of_declarations}</li>
 * </ul>
 */
public final class TtlPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(TtlPostProcessor.class);

    private TtlPostProcessor() {
    }

    // ==================== 掩码字符串字面量 ====================

    /**
     * 将 Turtle 字符串字面量的内容掩码（仅保留引号），供正则匹配前调用。
     *
     * <p>schema 判定正则（如 rdfs:subClassOf）若直接作用于整条 Turtle 语句，会误匹配到字符串字面量
     * 中的文本。例如实例的 :requirementBrief 值里出现 "rdfs:subClassOf" 字样时，不应被当作 schema
     * 声明而误删该实例。</p>
     *
     * <p>支持双/单引号、三引号（可跨行）、反斜杠转义；语言标签(@xx)与数据类型(^^...) 后缀位于
     * 闭合引号之外，无需特殊处理。</p>
     */
    public static String maskStringLiterals(String text) {
        if (text == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            // 三引号字符串：可跨行，内部允许未转义引号与换行
            if (text.startsWith("\"\"\"", i) || text.startsWith("'''", i)) {
                String quote = text.substring(i, i + 3);
                out.append(quote);
                int j = text.indexOf(quote, i + 3);
                if (j == -1) { // 未闭合：原样保留剩余内容，避免丢数据
                    out.append(text.substring(i + 3));
                    break;
                }
                out.append(quote);
                i = j + 3;
                continue;
            }
            // 单行字符串（双引号或单引号）
            if (c == '"' || c == '\'') {
                out.append(c);
                int j = i + 1;
                boolean closed = false;
                while (j < n) {
                    char cc = text.charAt(j);
                    if (cc == '\\') {
                        j += 2; // 跳过转义字符及其后一个字符
                        continue;
                    }
                    if (cc == c) {
                        closed = true;
                        break;
                    }
                    if (cc == '\n') { // 单行字符串不允许裸换行，视为未闭合
                        break;
                    }
                    j++;
                }
                if (closed) {
                    out.append(c);
                    i = j + 1;
                } else {
                    // 未闭合：原样保留已扫描内容（j 可能越界，需夹紧）
                    int end = Math.min(j, n);
                    out.append(text, i + 1, end);
                    i = j;
                }
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    // ==================== 过滤 RMLMapper 重复 schema 声明 ====================

    private static final Pattern PREFIX_DECL = Pattern.compile("@prefix\\s+\\S+\\s*<[^>]+>\\s*\\.\\s*\\n?");
    private static final Pattern BASE_DECL = Pattern.compile("@base\\s+<[^>]+>\\s*\\.\\s*\\n?");
    private static final Pattern SCHEMA_TYPE = Pattern.compile("\\b(?:a|rdf:type)\\s+(?:owl:)?(?:Class|DatatypeProperty|ObjectProperty)\\b");
    private static final Pattern SUBCLASS_OF = Pattern.compile("\\brdfs:subClassOf\\b");
    private static final Pattern HAS_DOMAIN = Pattern.compile("\\brdfs:domain\\b");
    private static final Pattern HAS_RANGE = Pattern.compile("\\brdfs:range\\b");
    private static final Pattern NAMED_INDIVIDUAL = Pattern.compile("owl:NamedIndividual");

    /**
     * 过滤 RMLMapper 输出中与本体 TTL 重复的类/属性/子类声明。
     *
     * <p>RMLMapper 可能在输出中重新声明 rr:class 引用的类和属性，但这些在本体 TTL 中已存在。
     * 只保留实例（个体）三元组。按 Turtle 语句（以 . 结尾）过滤：整个语句块包含 schema 声明则整体丢弃。</p>
     */
    public static String filterRmlMapperSchemaDuplicates(String content) {
        if (content == null) {
            return null;
        }

        // 移除 RMLMapper 添加的 @prefix/@base 声明（本体 TTL 已有）
        String processed = PREFIX_DECL.matcher(content).replaceAll("");
        processed = BASE_DECL.matcher(processed).replaceAll("");

        List<String> statements = splitStatements(processed);

        List<String> kept = new ArrayList<>();
        int removedCount = 0;
        List<String> removedPreview = new ArrayList<>();
        for (String stmt : statements) {
            if (isSchemaStatement(stmt)) {
                removedCount++;
                if (removedPreview.size() < 3) {
                    removedPreview.add(stmt.length() > 200 ? stmt.substring(0, 200) : stmt);
                }
                continue;
            }
            kept.add(stmt);
        }

        if (removedCount > 0) {
            log.info("[RMLMapper过滤] 已移除 {}/{} 条 schema 声明，保留 {} 条，样例: {}",
                    removedCount, statements.size(), kept.size(), removedPreview);
        }
        return String.join("\n", kept);
    }

    /**
     * 流式过滤实例 TTL：跳过顶部 @prefix/@base 声明与重复的 schema 声明，逐条写出其余语句到 dst。
     *
     * <p>用于超大实例文件（数 GB）的场景，避免 {@link Files#readString(Path)} 一次性把整个文件
     * 驻留内存导致 OutOfMemoryError / "Required array size too large"。语句切分与
     * {@link #filterRmlMapperSchemaDuplicates} 一致（以行尾 "." 结尾的语句为边界）。</p>
     *
     * @return 被移除的声明数（@prefix/@base + schema 声明），供日志统计
     */
    public static long streamFilterSchemaDuplicates(Path src, Writer dst) throws IOException {
        long removed = 0;
        try (BufferedReader reader = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
            StringBuilder stmt = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                String stripped = line.strip();
                // 顶部 @prefix/@base 声明整体丢弃（本体 TTL 已声明）
                if (stmt.length() == 0 && (stripped.startsWith("@prefix") || stripped.startsWith("@base"))) {
                    removed++;
                    continue;
                }
                if (stmt.length() > 0) {
                    stmt.append('\n');
                }
                stmt.append(line);
                if (stripped.endsWith(".") && !stripped.startsWith("#")) {
                    String s = stmt.toString();
                    stmt.setLength(0);
                    if (isSchemaStatement(s)) {
                        removed++;
                        continue;
                    }
                    dst.write(s);
                    dst.write('\n');
                }
            }
            // 未闭合的尾随语句
            if (stmt.length() > 0) {
                String s = stmt.toString();
                if (isSchemaStatement(s)) {
                    removed++;
                } else {
                    dst.write(s);
                    dst.write('\n');
                }
            }
        }
        return removed;
    }

    /**
     * 流式过滤实例 TTL 并以 {@link InputStream} 返回，供一步到位加载直接流式解析
     * （跳过 merged.ttl 二次落盘与重读）。
     *
     * <p>内部用 {@link PipedOutputStream} 桥接：过滤线程逐条写出过滤后语句，消费方（Jena RDFParser）
     * 同步读取。过滤语义与 {@link #streamFilterSchemaDuplicates(Path, Writer)} 完全一致，
     * 消费方提前关闭管道时过滤线程静默结束（daemon）。</p>
     */
    public static InputStream schemaDuplicatesFilterStream(Path src) throws IOException {
        PipedOutputStream out = new PipedOutputStream();
        PipedInputStream in = new PipedInputStream(out, 1 << 20); // 1MB 缓冲，减少写阻塞
        String name = (src.getFileName() != null) ? src.getFileName().toString() : "ttl";
        Thread producer = new Thread(() -> {
            try (Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
                streamFilterSchemaDuplicates(src, w);
            } catch (IOException ignored) {
                // 消费方提前关闭管道时静默结束
            } finally {
                try { out.close(); } catch (IOException ignored) {}
            }
        }, "ttl-filter-" + name);
        producer.setDaemon(true);
        producer.start();
        return in;
    }

    private static boolean isSchemaStatement(String stmtLines) {
        String joined = maskStringLiterals(stmtLines);
        // 完整 IRI 或前缀形式的 owl:Class / owl:DatatypeProperty / owl:ObjectProperty 声明
        if (SCHEMA_TYPE.matcher(joined).find()) {
            return true;
        }
        // rdfs:subClassOf 声明
        if (SUBCLASS_OF.matcher(joined).find()) {
            return true;
        }
        // domain + range 同时出现且无实例数据（是属性 schema 声明而非实例断言）
        boolean hasDomain = HAS_DOMAIN.matcher(joined).find();
        boolean hasRange = HAS_RANGE.matcher(joined).find();
        boolean hasNamedIndividual = NAMED_INDIVIDUAL.matcher(joined).find();
        return hasDomain && hasRange && !hasNamedIndividual;
    }

    // ==================== 剥离 NamedIndividual ====================

    /**
     * 从 TTL 内容中移除 owl:NamedIndividual 声明块，但保留被引用的参考个体。
     *
     * <p>用于 db_only 模式：个体数据全部来自数据库，本体 TTL 中不应保留 LLM 生成的示例个体。</p>
     */
    public static String stripNamedIndividuals(String content) {
        if (content == null) {
            return null;
        }
        // 收集 SWRL 规则中引用的 IRI（这些是参考个体，必须保留）
        Set<String> referencedIris = new LinkedHashSet<>();
        Matcher refMatcher = Pattern.compile("swrl:argument\\d+\\s+:(\\w+)").matcher(content);
        while (refMatcher.find()) {
            referencedIris.add(refMatcher.group(1));
        }

        String[] lines = content.split("\n", -1);
        List<String> resultLines = new ArrayList<>();
        boolean inIndividual = false;
        boolean keepMode = false;

        Pattern namedIndividualDecl = Pattern.compile(":(\\w+)\\s+a\\s+owl:NamedIndividual\\b");

        for (String line : lines) {
            String stripped = line.strip();

            if (inIndividual) {
                if (keepMode) {
                    resultLines.add(line);
                }
                // 等待闭合 " ." 出现
                if (stripped.endsWith(".") && !stripped.endsWith("..")) {
                    inIndividual = false;
                    keepMode = false;
                }
                continue;
            }

            Matcher m = namedIndividualDecl.matcher(stripped);
            if (m.find()) {
                String iriName = m.group(1);
                boolean isSingleLine = stripped.endsWith(".") && !stripped.endsWith("..");

                if (referencedIris.contains(iriName)) {
                    // 参考个体，保留全部行
                    resultLines.add(line);
                    if (!isSingleLine) {
                        inIndividual = true;
                        keepMode = true;
                    }
                } else if (!isSingleLine) {
                    // 非引用的多行个体 → 跳过全部行
                    inIndividual = true;
                    keepMode = false;
                }
                // 非引用的单行个体 → 跳过
                continue;
            }

            resultLines.add(line);
        }

        String result = String.join("\n", resultLines);
        result = result.replaceAll("\\n{3,}", "\n\n");
        return result.strip();
    }

    // ==================== 去重声明 ====================

    private static final Pattern CLS_PAT = Pattern.compile(":(\\w+)\\s+a\\s+owl:Class\\b");
    private static final Pattern PROP_PAT = Pattern.compile(":(\\w+)\\s+a\\s+owl:(DatatypeProperty|ObjectProperty)\\b");
    private static final Pattern SUBCLASS_PAT = Pattern.compile(":(\\w+)\\s+rdfs:subClassOf\\s+");

    /**
     * 移除重复的类/属性/子类声明，保留有 rdfs:label 的完整版本。
     */
    public static String deduplicateTurtleDeclarations(String content) {
        if (content == null || content.isBlank()) {
            return content;
        }

        List<String> statements = splitStatements(content);

        // iri -> [(index, score, kind), ...]
        // score: 0=裸声明, 1=含 domain+range / subClassOf, 2=含 rdfs:label
        Map<String, List<int[]>> iriDecls = new LinkedHashMap<>();
        // 记录含 rdfs:subClassOf 的完整类声明（同时含 a owl:Class）
        Set<String> clsWithSubclass = new LinkedHashSet<>();

        for (int i = 0; i < statements.size(); i++) {
            String stmt = statements.get(i);

            Matcher clsMatcher = CLS_PAT.matcher(stmt);
            if (clsMatcher.find()) {
                String iri = clsMatcher.group(1);
                int score = 0;
                if (stmt.contains("rdfs:label")) {
                    score = 2;
                } else if (stmt.contains("rdfs:subClassOf")) {
                    score = 1;
                }
                iriDecls.computeIfAbsent(iri, k -> new ArrayList<>()).add(new int[]{i, score, 0});
                if (stmt.contains("rdfs:subClassOf")) {
                    clsWithSubclass.add(iri);
                }
                continue;
            }

            Matcher propMatcher = PROP_PAT.matcher(stmt);
            if (propMatcher.find()) {
                String iri = propMatcher.group(1);
                int score = 0;
                if (stmt.contains("rdfs:label")) {
                    score = 2;
                } else if (stmt.contains("rdfs:domain") && stmt.contains("rdfs:range")) {
                    score = 1;
                }
                iriDecls.computeIfAbsent(iri, k -> new ArrayList<>()).add(new int[]{i, score, 1});
                continue;
            }

            Matcher subclassMatcher = SUBCLASS_PAT.matcher(stmt);
            if (subclassMatcher.find()) {
                String iri = subclassMatcher.group(1);
                // 只有不含 a owl:Class 的才是独立声明
                if (!CLS_PAT.matcher(stmt).find()) {
                    iriDecls.computeIfAbsent(iri, k -> new ArrayList<>()).add(new int[]{i, 0, 2});
                }
            }
        }

        Set<Integer> toRemove = new LinkedHashSet<>();
        for (Map.Entry<String, List<int[]>> entry : iriDecls.entrySet()) {
            List<int[]> decls = entry.getValue();
            if (decls.size() <= 1) {
                continue;
            }
            String iri = entry.getKey();
            int maxScore = 0;
            for (int[] d : decls) {
                if (d[1] > maxScore) {
                    maxScore = d[1];
                }
            }
            // 找最高分中的最后一个索引
            int bestIdx = -1;
            for (int[] d : decls) {
                if (d[1] == maxScore && d[0] > bestIdx) {
                    bestIdx = d[0];
                }
            }
            for (int[] d : decls) {
                if (d[0] == bestIdx) {
                    continue;
                }
                int kind = d[2];
                // 独立的 subClassOf 声明：只有当已有含 subClassOf 的完整类声明时才移除
                if (kind == 2 && clsWithSubclass.contains(iri)) {
                    toRemove.add(d[0]);
                } else if (kind != 2) {
                    toRemove.add(d[0]);
                }
            }
        }

        if (!toRemove.isEmpty()) {
            List<String> kept = new ArrayList<>();
            for (int i = 0; i < statements.size(); i++) {
                if (!toRemove.contains(i)) {
                    kept.add(statements.get(i));
                }
            }
            log.info("[TTL去重] 移除 {} 条重复声明，保留 {} 条", toRemove.size(), kept.size());
            return String.join("\n", kept);
        }
        return content;
    }

    // ==================== SWRL 变量声明去重 ====================

    /**
     * SWRL 变量类型声明：<主体> a/rdf:type swrl:Variable .（按行匹配，主体覆盖全 IRI / var: / : / 裸名）。
     *
     * <p>LLM/引擎序列化 SWRL 规则时，同一变量（?s/?score 等）在每条引用它的规则里都会再 emit 一条
     * <code>a swrl:Variable</code> 声明，IRI 相同于是撞成重复。TDB2 虽按集合语义兜底去重，但源头清理
     * 可让「解析 = 唯一」、日志干净。纯字符串处理，仅去除完全重复的声明行，不影响其他三元组。</p>
     */
    private static final Pattern SWRL_VAR_DECL = Pattern.compile(
            "(<[^>]+>|[\\w-]*:[\\w-]+|[\\w-]+)\\s+(?:a|rdf:type)\\s+(?:swrl:Variable|<[^>]*#Variable>)\\s*\\.\\s*");

    /**
     * 移除重复的 swrl:Variable 类型声明，每个变量 IRI 仅保留首条。
     */
    public static String deduplicateSwrlVariableDeclarations(String content) {
        if (content == null || content.isBlank()) {
            return content;
        }

        Set<String> seenVars = new LinkedHashSet<>();
        List<String> kept = new ArrayList<>();
        int removed = 0;

        for (String line : content.split("\n", -1)) {
            Matcher m = SWRL_VAR_DECL.matcher(line.trim());
            if (m.matches()) {
                if (!seenVars.add(m.group(1))) {
                    removed++;
                    continue; // 丢弃重复声明行
                }
            }
            kept.add(line);
        }

        if (removed > 0) {
            log.info("[SWRL变量去重] 移除 {} 条重复 swrl:Variable 声明，保留 {} 个变量", removed, seenVars.size());
            return String.join("\n", kept);
        }
        return content;
    }

    // ==================== 互逆属性声明 ====================

    /**
     * 自动检测互逆对象属性对，添加 owl:inverseOf 声明。
     */
    public static String addInverseOfDeclarations(String ttlContent) {
        if (ttlContent == null) {
            return null;
        }

        // 匹配 ObjectProperty 定义块
        Pattern blockPattern = Pattern.compile(
                "(:[\\w]+)\\s+a\\s+owl:ObjectProperty\\s*[;\\n](.*?)(?=\\n:[\\w]+\\s+a\\s+(?:owl:ObjectProperty|owl:DatatypeProperty|owl:Class|owl:Ontology|swrl:)|$)",
                Pattern.DOTALL);
        Pattern domainPattern = Pattern.compile("rdfs:domain\\s+(:[\\w]+)");
        Pattern rangePattern = Pattern.compile("rdfs:range\\s+(:[\\w]+)");

        Map<String, String[]> propInfo = new LinkedHashMap<>();
        Matcher blockMatcher = blockPattern.matcher(ttlContent);
        while (blockMatcher.find()) {
            String propName = blockMatcher.group(1);
            String block = blockMatcher.group(2);
            String fullBlock = propName + " a owl:ObjectProperty ;\n" + block;

            Matcher dm = domainPattern.matcher(fullBlock);
            Matcher rm = rangePattern.matcher(fullBlock);
            String domain = dm.find() ? dm.group(1) : null;
            String rangeVal = rm.find() ? rm.group(1) : null;

            if (domain != null && rangeVal != null) {
                propInfo.put(propName, new String[]{domain, rangeVal});
            }
        }

        if (propInfo.size() < 2) {
            return ttlContent;
        }

        List<String> propNames = new ArrayList<>(propInfo.keySet());
        List<String[]> inversePairs = new ArrayList<>();
        for (int i = 0; i < propNames.size(); i++) {
            for (int j = i + 1; j < propNames.size(); j++) {
                String p1 = propNames.get(i);
                String p2 = propNames.get(j);
                String[] info1 = propInfo.get(p1);
                String[] info2 = propInfo.get(p2);
                if (info1[0].equals(info2[1]) && info1[1].equals(info2[0])) {
                    inversePairs.add(new String[]{p1, p2});
                }
            }
        }

        if (inversePairs.isEmpty()) {
            return ttlContent;
        }

        // 检查是否已有 owl:inverseOf 声明，避免重复添加
        Set<String> existingInverses = new LinkedHashSet<>();
        Matcher invMatcher = Pattern.compile("(:[\\w]+)\\s+owl:inverseOf\\s+(:[\\w]+)").matcher(ttlContent);
        while (invMatcher.find()) {
            existingInverses.add(invMatcher.group(1) + " " + invMatcher.group(2));
        }

        List<String> declarations = new ArrayList<>();
        for (String[] pair : inversePairs) {
            String p1 = pair[0];
            String p2 = pair[1];
            boolean has12 = existingInverses.contains(p1 + " " + p2);
            boolean has21 = existingInverses.contains(p2 + " " + p1);
            if (!has12 && !has21) {
                declarations.add(p1 + " owl:inverseOf " + p2 + " .");
                declarations.add(p2 + " owl:inverseOf " + p1 + " .");
            } else if (!has12) {
                declarations.add(p1 + " owl:inverseOf " + p2 + " .");
            } else if (!has21) {
                declarations.add(p2 + " owl:inverseOf " + p1 + " .");
            }
        }

        if (declarations.isEmpty()) {
            return ttlContent;
        }

        // 找到 ObjectProperty 段的结束位置（DatatypeProperty 段开始之前或最后一个 OP 定义之后）
        int insertPoint = -1;

        Matcher dpStart = Pattern.compile("\\n:[\\w]+\\s+a\\s+owl:DatatypeProperty").matcher(ttlContent);
        if (dpStart.find()) {
            insertPoint = dpStart.start();
        } else {
            Matcher lastOp = Pattern.compile(
                    ":[\\w]+\\s+a\\s+owl:ObjectProperty\\s*[;\\n].*?\\.(?=\\s*\\n\\s*:|\\s*\\n\\s*#|\\s*\\Z)",
                    Pattern.DOTALL).matcher(ttlContent);
            int lastEnd = -1;
            while (lastOp.find()) {
                lastEnd = lastOp.end();
            }
            if (lastEnd >= 0) {
                insertPoint = lastEnd;
            }
        }

        if (insertPoint < 0) {
            return ttlContent;
        }

        String declarationsBlock = "\n" + String.join("\n", declarations) + "\n";
        String result = ttlContent.substring(0, insertPoint) + declarationsBlock + ttlContent.substring(insertPoint);

        log.info("[inverseOf] 自动声明 {} 对互逆属性", inversePairs.size());
        return result;
    }

    // ==================== 语句拆分 ====================

    /**
     * 按 Turtle 语句拆分（累积到行尾 . 为止），与 Python 端行为一致。
     */
    static List<String> splitStatements(String content) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String[] lines = content.split("\n", -1);
        for (String line : lines) {
            if (current.length() > 0) {
                current.append('\n');
            }
            current.append(line);
            String stripped = line.strip();
            if (stripped.endsWith(".") && !stripped.startsWith("#")) {
                statements.add(current.toString());
                current.setLength(0);
            }
        }
        if (current.length() > 0) {
            statements.add(current.toString());
        }
        return statements;
    }
}
