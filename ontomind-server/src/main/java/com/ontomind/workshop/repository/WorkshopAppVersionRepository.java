package com.ontomind.workshop.repository;

import com.ontomind.workshop.model.WorkshopAppVersion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface WorkshopAppVersionRepository extends JpaRepository<WorkshopAppVersion, String> {

    /** 获取某个应用的所有版本，按版本号降序 */
    List<WorkshopAppVersion> findByAppIdOrderByVersionNumberDesc(String appId);

    /** 获取最大版本号 */
    Optional<WorkshopAppVersion> findTopByAppIdOrderByVersionNumberDesc(String appId);

    /** 按版本号删除 */
    void deleteByAppIdAndVersionNumber(String appId, Integer versionNumber);
}
