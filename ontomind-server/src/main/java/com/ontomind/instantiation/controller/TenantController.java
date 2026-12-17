package com.ontomind.instantiation.controller;

import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.Tenant;
import com.ontomind.instantiation.service.TenantService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "租户管理", description = "多租户组织单元管理")
@RestController
@RequestMapping("/api/v1/tenants")
@RequiredArgsConstructor
public class TenantController {

    private final TenantService tenantService;

    @Operation(summary = "创建租户")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<Tenant> createTenant(@Valid @RequestBody Tenant tenant) {
        return Result.success(tenantService.createTenant(tenant));
    }

    @Operation(summary = "获取租户详情")
    @GetMapping("/{id}")
    public Result<Tenant> getTenant(@PathVariable String id) {
        return Result.success(tenantService.getTenant(id));
    }

    @Operation(summary = "获取租户列表")
    @GetMapping
    public Result<List<Tenant>> listTenants(
            @RequestParam(name = "withStorage", defaultValue = "false") boolean withStorage) {
        return Result.success(tenantService.listTenants(withStorage));
    }

    @Operation(summary = "更新租户")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<Tenant> updateTenant(@PathVariable String id, @RequestBody Tenant tenant) {
        return Result.success(tenantService.updateTenant(id, tenant));
    }

    @Operation(summary = "删除租户")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> deleteTenant(@PathVariable String id) {
        tenantService.deleteTenant(id);
        return Result.success(null);
    }
}
