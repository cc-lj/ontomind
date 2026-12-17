package com.ontomind.skill.repository;

import com.ontomind.skill.model.SkillVersion;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Skill 版本快照数据访问层
 */
@Repository
public interface SkillVersionRepository extends JpaRepository<SkillVersion, String> {

    /**
     * 根据 Skill ID 查找所有版本，按版本号降序
     */
    List<SkillVersion> findBySkillIdOrderByVersionNumberDesc(String skillId);

    /**
     * 获取最新版本（普通读取，用于列表展示等无竞争场景）
     */
    Optional<SkillVersion> findFirstBySkillIdOrderByVersionNumberDesc(String skillId);

    /**
     * 获取最新版本（悲观锁：SELECT FOR UPDATE）
     * 用于 saveMarkdown 中版本号计算，防止两个并发事务读到同一个最大版本号
     * 而各自创建 versionNumber+1 导致版本跳跃（即 version+2 bug）
     * findTop 等同于 findFirst，Spring Data JPA 自动加 LIMIT 1
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<SkillVersion> findTopBySkillIdOrderByVersionNumberDesc(String skillId);
}
