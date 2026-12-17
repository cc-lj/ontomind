package com.ontomind.oxirs;

import com.ontomind.oxirs.grpc.ForwardChainResponse;
import com.ontomind.oxirs.grpc.RuleInferredTriples;
import com.ontomind.oxirs.grpc.Triple;
import org.apache.jena.rdf.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Coordinates incremental reasoning: when new triples are loaded into TDB2,
 * uses OxiRS forwardChain (incremental_mode=true) to compute FC inferences
 * on delta triples without full rematerialization.
 *
 * Falls back to empty result on failure — caller is responsible for
 * triggering Jena full rematerialization as a safety net.
 */
public class IncrementalUpdateService {

    private static final Logger log = LoggerFactory.getLogger(IncrementalUpdateService.class);

    /**
     * Result of an incremental forward-chain call.
     * <p>
     * {@code inferred} is the flat set of all inferred triples (maintained for
     * backward compatibility). {@code perRuleInferred} maps rule name → triples
     * derived solely by that rule, for provenance tracking.
     */
    public record IncrementalResult(
            Model inferred,
            Map<String, Model> perRuleInferred
    ) {}

    private final OxiRSClient oxirsClient;
    private final List<com.ontomind.oxirs.grpc.Rule> fcRules;
    private final boolean appendBeijingOffset;

    public IncrementalUpdateService(OxiRSClient oxirsClient,
                                    List<com.ontomind.oxirs.grpc.Rule> fcRules) {
        this(oxirsClient, fcRules, false);
    }

    public IncrementalUpdateService(OxiRSClient oxirsClient,
                                    List<com.ontomind.oxirs.grpc.Rule> fcRules,
                                    boolean appendBeijingOffset) {
        this.oxirsClient = oxirsClient;
        this.fcRules = fcRules != null ? fcRules : Collections.emptyList();
        this.appendBeijingOffset = appendBeijingOffset;
    }

    /**
     * Run OxiRS forwardChain in incremental mode on new triples.
     *
     * @param newTriples the triples just added to TDB2
     * @param graphUri   the named graph URI (ontology ID)
     * @return inferred triples as a Jena Model (empty if OxiRS fails or produces nothing)
     */
    public Model onTriplesAdded(Model newTriples, String graphUri) {
        return onTriplesAddedWithProv(newTriples, graphUri).inferred();
    }

    /**
     * Run OxiRS forwardChain in incremental mode and return both flat and per-rule results.
     * <p>
     * The flat {@code inferred} model is used for the main data write-back (unchanged).
     * The {@code perRuleInferred} map is consumed by {@link ProvenanceService} for
     * per-rule provenance tracking.
     *
     * @param newTriples the triples just added to TDB2
     * @param graphUri   the named graph URI (ontology ID)
     * @return combined result with flat model + per-rule breakdown
     */
    public IncrementalResult onTriplesAddedWithProv(Model newTriples, String graphUri) {
        if (!oxirsClient.isEnabled() || fcRules.isEmpty()) {
            return new IncrementalResult(ModelFactory.createDefaultModel(), Map.of());
        }

        List<Triple> grpcTriples = convertToGrpcTriples(newTriples);
        if (grpcTriples.isEmpty()) {
            return new IncrementalResult(ModelFactory.createDefaultModel(), Map.of());
        }

        try {
            ForwardChainResponse resp = oxirsClient.forwardChain(
                    grpcTriples, fcRules, 100, true, 0);
            if (resp.getSuccess() && resp.getInferredTriplesCount() > 0) {
                log.info("[Incremental] forwardChain(incremental=true): {} delta → {} inferred for {}",
                        grpcTriples.size(), resp.getInferredTriplesCount(), graphUri);
                Model flat = convertFromGrpcTriples(resp.getInferredTriplesList(), appendBeijingOffset);

                // Extract per-rule provenance from the response
                Map<String, Model> perRule = new LinkedHashMap<>();
                for (RuleInferredTriples rit : resp.getPerRuleInferredList()) {
                    if (rit.getInferredTriplesCount() > 0) {
                        perRule.put(rit.getRuleName(), convertFromGrpcTriples(rit.getInferredTriplesList(), appendBeijingOffset));
                    }
                }
                return new IncrementalResult(flat, perRule);
            }
            if (!resp.getSuccess()) {
                log.warn("[Incremental] OxiRS forwardChain failed: {}", resp.getErrorMessage());
            }
        } catch (Exception e) {
            log.warn("[Incremental] OxiRS forwardChain exception, will fall back to Jena: {}", e.getMessage());
        }
        return new IncrementalResult(ModelFactory.createDefaultModel(), Map.of());
    }

    /**
     * Notify OxiRS of removed triples.
     */
    public int onTriplesRemoved(Model removedTriples, String graphUri) {
        if (!oxirsClient.isEnabled()) return 0;

        List<Triple> grpcTriples = convertToGrpcTriples(removedTriples);
        if (grpcTriples.isEmpty()) return 0;

        var response = oxirsClient.incrementalRemove(grpcTriples, graphUri);
        if (response.getSuccess()) {
            log.info("[Incremental] Removed {} triples for {}", grpcTriples.size(), graphUri);
            return response.getFcInferredCount();
        }
        return 0;
    }

    // ============================================================
    // Model ↔ gRPC Triple conversion (public for use by ReasoningService)
    // ============================================================

    /**
     * Convert Jena model statements to gRPC Triple messages.
     */
    public static List<Triple> convertToGrpcTriples(Model model) {
        List<Triple> result = new ArrayList<>();
        StmtIterator it = model.listStatements();
        try {
            while (it.hasNext()) {
                result.add(convertStatement(it.nextStatement()));
            }
        } finally {
            it.close();
        }
        return result;
    }

    /**
     * 返回单条 Statement 序列化为 gRPC {@link Triple} 后的精确线上字节数（含 protobuf tag/长度前缀）。
     * 供推理服务按字节预算切块：长字面量下按三元组数切块仍可能撞服务端 frame 上限（OUT_OF_RANGE）。
     * <p>按 proto3 wire format 直接计算，不再构造 {@link Triple.Builder}：
     * 大库预扫描/分块热路径上每条投影语句都会调用，避免百万级 protobuf 临时对象分配。
     * 字段编号/语义须与 {@code oxirs.proto} 的 {@code Triple} 保持一致（单测对比 {@code convertStatement(...).getSerializedSize()}）。</p>
     */
    public static long serializedSizeOf(Statement stmt) {
        String subject = stmt.getSubject().isURIResource()
                ? stmt.getSubject().getURI()
                : "_:" + stmt.getSubject().getId().getLabelString();
        long size = stringFieldSize(subject) + stringFieldSize(stmt.getPredicate().getURI());
        if (stmt.getObject().isLiteral()) {
            Literal lit = stmt.getObject().asLiteral();
            size += stringFieldSize(lit.getString());
            size += 2; // field 4 is_literal = true: (tag 1 byte + varint 1 byte)
            String dtUri = lit.getDatatypeURI();
            if (dtUri != null) size += stringFieldSize(dtUri);
            String lang = lit.getLanguage();
            if (lang != null && !lang.isEmpty()) size += stringFieldSize(lang);
        } else {
            String obj = stmt.getObject().isURIResource()
                    ? stmt.getObject().asResource().getURI()
                    : "_:" + stmt.getObject().asResource().getId().getLabelString();
            size += stringFieldSize(obj);
        }
        return size;
    }

    /** proto3 string 字段线上字节数：空串不序列化；否则 tag(1) + varint(utf8Len) + utf8Len。 */
    private static long stringFieldSize(String s) {
        if (s == null || s.isEmpty()) return 0;
        int len = utf8Length(s);
        return 1L + varintSize(len) + len;
    }

    private static int varintSize(int v) {
        if ((v & ~0x7F) == 0) return 1;
        if ((v & ~0x3FFF) == 0) return 2;
        if ((v & ~0x1FFFFF) == 0) return 3;
        if ((v & ~0x0FFFFFFF) == 0) return 4;
        return 5;
    }

    /** UTF-8 字节长度（零分配；与 {@link String#getBytes(java.nio.charset.StandardCharsets)} 一致）。 */
    private static int utf8Length(String s) {
        int len = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                len += 1;
            } else if (c < 0x800) {
                len += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                len += 4;
                i++;
            } else if (Character.isSurrogate(c)) {
                // 孤立代理项：Java UTF-8 编码器以 '?' 替代（1 字节）
                len += 1;
            } else {
                len += 3;
            }
        }
        return len;
    }

    private static Triple convertStatement(Statement stmt) {
        Triple.Builder builder = Triple.newBuilder();

        if (stmt.getSubject().isURIResource()) {
            builder.setSubject(stmt.getSubject().getURI());
        } else {
            builder.setSubject("_:" + stmt.getSubject().getId().getLabelString());
        }

        builder.setPredicate(stmt.getPredicate().getURI());

        if (stmt.getObject().isLiteral()) {
            builder.setObject(stmt.getObject().asLiteral().getString())
                    .setIsLiteral(true);
            String dtUri = stmt.getObject().asLiteral().getDatatypeURI();
            if (dtUri != null) builder.setDatatype(dtUri);
            String lang = stmt.getObject().asLiteral().getLanguage();
            if (lang != null && !lang.isEmpty()) builder.setLanguage(lang);
        } else if (stmt.getObject().isURIResource()) {
            builder.setObject(stmt.getObject().asResource().getURI())
                    .setIsLiteral(false);
        } else {
            builder.setObject("_:" + stmt.getObject().asResource().getId().getLabelString())
                    .setIsLiteral(false);
        }
        return builder.build();
    }

    /** 无时区全秒 datetime（dateAdd/now 输出形如 {@code YYYY-MM-DDTHH:MM:SS[.f]}），补 +08:00 用。 */
    private static final Pattern TZ_LESS_DATETIME =
            Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?");

    /**
     * Convert gRPC Triple list back to a Jena Model（默认不补时区，与系统配置 tdb2.datetime.append-beijing-offset 默认一致）。
     */
    public static Model convertFromGrpcTriples(List<Triple> triples) {
        return convertFromGrpcTriples(triples, false);
    }

    /**
     * Convert gRPC Triple list back to a Jena Model，并按 {@code appendBeijingOffset} 对无时区 datetime 补 +08:00。
     * <p>OxiRS 的 swrlx:dateAdd / swrlx:now 输出的是无时区 naive datetime，而加载侧已统一补 +08:00；
     * 这里补回时区，保证推理写回与实例化加载的字面量口径一致，避免字符串匹配失败。</p>
     */
    public static Model convertFromGrpcTriples(List<Triple> triples, boolean appendBeijingOffset) {
        Model model = ModelFactory.createDefaultModel();
        for (Triple t : triples) {
            Resource s = model.createResource(t.getSubject());
            Property p = model.createProperty(t.getPredicate());
            RDFNode o;
            if (t.getIsLiteral()) {
                if (!t.getLanguage().isEmpty()) {
                    o = model.createLiteral(t.getObject(), t.getLanguage());
                } else if (!t.getDatatype().isEmpty()) {
                    String lex = normalizeInferredDatetimeLexical(t.getObject(), t.getDatatype(), appendBeijingOffset);
                    o = model.createTypedLiteral(lex, t.getDatatype());
                } else {
                    o = model.createLiteral(t.getObject());
                }
            } else {
                o = model.createResource(t.getObject());
            }
            model.add(s, p, o);
        }
        return model;
    }

    /** 无时区 xsd:dateTime/dateTimeStamp 补 +08:00（与 ReasoningService#normalizeTemporalLiteral 加载口径一致）；其余原样返回。 */
    private static String normalizeInferredDatetimeLexical(String lex, String dtUri, boolean appendBeijingOffset) {
        if (!appendBeijingOffset || lex == null || dtUri == null || dtUri.isEmpty()) {
            return lex;
        }
        String xsd = "http://www.w3.org/2001/XMLSchema#";
        if ((xsd + "dateTime").equals(dtUri) || (xsd + "dateTimeStamp").equals(dtUri)) {
            if (TZ_LESS_DATETIME.matcher(lex).matches()) {
                return lex + "+08:00";
            }
        }
        return lex;
    }
}
