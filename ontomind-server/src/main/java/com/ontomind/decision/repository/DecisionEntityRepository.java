package com.ontomind.decision.repository;

import com.ontomind.decision.model.DecisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface DecisionEntityRepository extends JpaRepository<DecisionEntity, String> {

    List<DecisionEntity> findByDecisionId(String decisionId);

    List<DecisionEntity> findByDecisionIdIn(List<String> decisionIds);

    /** 批量删除：单条 DELETE ... IN (:ids)，避免派生删除的「先查后删」N+1 */
    @Modifying
    @Query("DELETE FROM DecisionEntity e WHERE e.decisionId IN :decisionIds")
    void deleteByDecisionIdIn(@Param("decisionIds") List<String> decisionIds);
}
