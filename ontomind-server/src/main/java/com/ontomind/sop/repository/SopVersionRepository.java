package com.ontomind.sop.repository;

import com.ontomind.sop.model.SopVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * SOP 版本快照数据访问层
 */
@Repository
public interface SopVersionRepository extends JpaRepository<SopVersion, String> {

    /**
     * 根据 SOP ID 查找所有版本，按版本号降序
     */
    List<SopVersion> findBySopIdOrderByVersionNumberDesc(String sopId);

    /**
     * 获取最新版本
     */
    java.util.Optional<SopVersion> findFirstBySopIdOrderByVersionNumberDesc(String sopId);

    /**
     * 根据 SOP ID 删除所有版本
     */
    void deleteBySopId(String sopId);
}
