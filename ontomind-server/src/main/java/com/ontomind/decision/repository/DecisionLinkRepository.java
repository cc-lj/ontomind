package com.ontomind.decision.repository;

import com.ontomind.decision.model.DecisionLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface DecisionLinkRepository extends JpaRepository<DecisionLink, String> {

    List<DecisionLink> findBySourceDecisionIdIn(List<String> sourceIds);

    List<DecisionLink> findByTargetDecisionIdIn(List<String> targetIds);

    /** 批量删除：单条 DELETE ... IN (:ids)，避免派生删除的「先查后删」N+1 */
    @Modifying
    @Query("DELETE FROM DecisionLink l WHERE l.sourceDecisionId IN :sourceIds")
    void deleteBySourceDecisionIdIn(@Param("sourceIds") List<String> sourceIds);

    @Modifying
    @Query("DELETE FROM DecisionLink l WHERE l.targetDecisionId IN :targetIds")
    void deleteByTargetDecisionIdIn(@Param("targetIds") List<String> targetIds);
}
