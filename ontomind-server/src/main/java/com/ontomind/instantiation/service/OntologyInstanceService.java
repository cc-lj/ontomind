package com.ontomind.instantiation.service;

import com.ontomind.instantiation.model.OntologyInstance;

import java.util.List;

public interface OntologyInstanceService {
    OntologyInstance create(OntologyInstance instance);
    OntologyInstance get(String id);
    /** @param withStorage 是否附带统计实例命名图三元组数并估算占用空间（实时计数，大图可能超时） */
    List<OntologyInstance> listByTenant(String tenantId, boolean withStorage);
    List<OntologyInstance> listAll(boolean withStorage);
    OntologyInstance update(String id, OntologyInstance updates);
    void delete(String id);
    /** 清空实例数据（保留实例记录，仅清除TDB2命名图数据） */
    void clearData(String id);
    /** 根据本体实例ID获取命名图URI */
    String getGraphUri(String instanceId);
}
