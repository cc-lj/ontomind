package com.ontomind.skill.repository;

import com.ontomind.skill.model.SkillFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Skill 附属文件数据访问层
 */
@Repository
public interface SkillFileRepository extends JpaRepository<SkillFile, String> {

    /**
     * 根据 Skill ID 查找所有文件，按文件名升序
     */
    List<SkillFile> findBySkillIdOrderByFileNameAsc(String skillId);

    /**
     * 根据 Skill ID 和文件名查找（用于 upsert 去重）
     */
    Optional<SkillFile> findBySkillIdAndFileName(String skillId, String fileName);
}
