package com.ontomind.instantiation.service;

import com.ontomind.instantiation.model.Tenant;

import java.util.List;

public interface TenantService {
    Tenant createTenant(Tenant tenant);
    Tenant getTenant(String id);
    /** @param withStorage 是否附带统计租户下所有实例占用磁盘空间（TDB2 目录大小，需遍历目录，慢） */
    List<Tenant> listTenants(boolean withStorage);
    Tenant updateTenant(String id, Tenant tenant);
    void deleteTenant(String id);
}
