package com.ontomind.connector.repository;

import com.ontomind.connector.model.DataImportJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 数据导入任务 Repository
 */
@Repository
public interface DataImportJobRepository extends JpaRepository<DataImportJob, String> {

    List<DataImportJob> findByTenantId(String tenantId);

    List<DataImportJob> findByFileUploadId(String fileUploadId);

    List<DataImportJob> findByDatasourceId(String datasourceId);

    Optional<DataImportJob> findByVirtualTableId(String virtualTableId);

    List<DataImportJob> findByStatus(DataImportJob.ImportStatus status);

    List<DataImportJob> findByTenantIdAndDatasourceId(String tenantId, String datasourceId);

    /**
     * 批量删除创建时间早于 cutoff 且状态为指定终态（成功/失败/已取消）的记录。
     * 不删 PENDING/PROCESSING，避免与仍在执行的任务发生写冲突。
     */
    @Modifying
    @Query("delete from DataImportJob j where j.createdAt < :cutoff and j.status in :statuses")
    int deleteByCreatedAtBeforeAndStatusIn(@Param("cutoff") LocalDateTime cutoff,
                                           @Param("statuses") Collection<DataImportJob.ImportStatus> statuses);
}
