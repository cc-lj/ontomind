package com.ontomind.sop.repository;

import com.ontomind.sop.model.SopRequirementVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * SOP 业务需求版本快照数据访问层
 */
@Repository
public interface SopRequirementVersionRepository extends JpaRepository<SopRequirementVersion, String> {

    /**
     * 根据 SOP ID 查找所有版本，按版本号降序
     */
    List<SopRequirementVersion> findBySopIdOrderByVersionNumberDesc(String sopId);

    /**
     * 获取最新版本
     */
    Optional<SopRequirementVersion> findFirstBySopIdOrderByVersionNumberDesc(String sopId);

    /**
     * 根据 SOP ID 删除所有版本
     */
    void deleteBySopId(String sopId);
}
