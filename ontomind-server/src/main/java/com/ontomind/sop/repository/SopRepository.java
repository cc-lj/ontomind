package com.ontomind.sop.repository;

import com.ontomind.sop.model.Sop;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * SOP 数据访问层
 */
@Repository
public interface SopRepository extends JpaRepository<Sop, String> {

    /**
     * 根据状态查找
     */
    List<Sop> findByStatus(Sop.SopStatus status);

    /**
     * 根据所属本体ID查找
     */
    List<Sop> findByOntologyId(String ontologyId);
}
