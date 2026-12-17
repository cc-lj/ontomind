package com.ontomind.ha.repository;

import com.ontomind.ha.model.HaFailoverHistory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface HaFailoverHistoryRepository extends JpaRepository<HaFailoverHistory, String> {

    /** 列表：按创建时间倒序（主备管理页「切换历史」） */
    Page<HaFailoverHistory> findAllByOrderByCreatedAtDesc(Pageable pageable);

    /** 最近一条 REQUESTED（新主启动补 COMPLETED 时定位） */
    Optional<HaFailoverHistory> findFirstByStatusOrderByCreatedAtDesc(String status);

    /** 按状态倒序取全部 REQUESTED（用于把「被新切换覆盖的旧请求」标 FAILED） */
    List<HaFailoverHistory> findByStatusOrderByCreatedAtDesc(String status);

    /** 超时未完成的 REQUESTED（列表前扫为 FAILED，避免永远悬挂） */
    List<HaFailoverHistory> findByStatusAndCreatedAtBefore(String status, LocalDateTime before);
}
