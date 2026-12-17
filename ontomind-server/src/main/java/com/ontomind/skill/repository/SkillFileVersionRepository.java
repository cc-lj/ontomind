package com.ontomind.skill.repository;

import com.ontomind.skill.model.SkillFileVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Skill 文件版本快照数据访问层
 */
@Repository
public interface SkillFileVersionRepository extends JpaRepository<SkillFileVersion, String> {

    /**
     * 根据文件 ID 查找所有版本，按版本号降序
     */
    List<SkillFileVersion> findBySkillFileIdOrderByVersionNumberDesc(String skillFileId);

    /**
     * 获取最新版本
     */
    Optional<SkillFileVersion> findFirstBySkillFileIdOrderByVersionNumberDesc(String skillFileId);

    /**
     * 根据 Skill 版本 ID 查找该版本下所有文件的快照
     */
    List<SkillFileVersion> findBySkillVersionIdOrderBySkillFileId(String skillVersionId);
}
