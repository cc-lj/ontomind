package com.ontomind.rule.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 相似规则对 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SimilarRulePair {

    /** 规则 A */
    private BusinessRule rule1;

    /** 规则 B */
    private BusinessRule rule2;

    /** 综合相似度得分 (0.0 - 1.0)，= 0.4 * headSimilarity + 0.6 * bodySimilarity（未启用语义时）
     *  启用语义后 = 0.5 * structuralScore + 0.5 * semanticScore */
    private double similarityScore;

    /** Head (结论) 部分相似度 */
    private double headSimilarity;

    /** Body (条件) 部分相似度 */
    private double bodySimilarity;

    /** 语义相似度得分（LLM 评估，0.0 - 1.0），仅当启用语义分析时有值 */
    private Double semanticScore;

    /** 语义相似度解释文本，说明为什么两条规则语义相似/不相似 */
    private String semanticExplanation;

    /** 两个规则共有的 atom 签名列表 */
    private List<String> commonAtoms;

    /** Atom 级别的差异条目 */
    private List<AtomDiffEntry> diffAtoms;

    /** 规则1的 Body 解析结果（供前端渲染） */
    private List<Map<String, Object>> rule1ParsedBody;

    /** 规则1的 Head 解析结果 */
    private List<Map<String, Object>> rule1ParsedHead;

    /** 规则2的 Body 解析结果 */
    private List<Map<String, Object>> rule2ParsedBody;

    /** 规则2的 Head 解析结果 */
    private List<Map<String, Object>> rule2ParsedHead;

    /**
     * Atom 差异条目
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AtomDiffEntry {
        /** 规范化的 atom 签名 */
        private String signature;

        /** 差异状态：MATCH / ONLY_IN_RULE1 / ONLY_IN_RULE2 */
        private String status;

        /** 所在位置：body / head */
        private String side;

        /** 原始 Atom 数据 */
        private Map<String, Object> atom;
    }
}
