package com.ontomind.skill.repository;

import com.ontomind.skill.model.Skill;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 技能数据访问层
 */
@Repository
public interface SkillRepository extends JpaRepository<Skill, String> {

    /**
     * 根据本体ID查找技能列表
     */
    List<Skill> findByOntologyId(String ontologyId);

    /** 分页查询指定本体下的技能 */
    Page<Skill> findByOntologyId(String ontologyId, Pageable pageable);

    /**
     * 根据本体ID和状态查找技能列表
     */
    List<Skill> findByOntologyIdAndStatus(String ontologyId, Skill.SkillStatus status);

    /**
     * 根据本体ID、名称和版本查找技能（同名不同版本视为不同技能）
     */
    Optional<Skill> findByOntologyIdAndNameAndVersion(String ontologyId, String name, String version);

    /**
     * 根据本体ID和名称查找所有技能（同一名称可能有多个版本）
     */
    List<Skill> findByOntologyIdAndName(String ontologyId, String name);
}
