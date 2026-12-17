package com.ontomind.instantiation.controller;

import com.ontomind.common.response.Result;
import com.ontomind.instantiation.model.OntologyInstance;
import com.ontomind.instantiation.repository.OntologyInstanceRepository;
import com.ontomind.instantiation.service.OntologyInstanceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Tag(name = "本体实例管理", description = "租户下的本体实例（命名图）CRUD")
@RestController
@RequestMapping("/api/v1/instances")
@RequiredArgsConstructor
public class OntologyInstanceController {

    private final OntologyInstanceService instanceService;
    private final OntologyInstanceRepository instanceRepository;

    @Operation(summary = "获取实例统计（租户数、实例总数，排除default系统租户）")
    @GetMapping("/stats")
    public Result<Map<String, Long>> stats() {
        long tenantCount = instanceRepository.countDistinctTenantsExcludingDefault();
        long totalCount = instanceRepository.countExcludingDefaultTenant();
        return Result.success(Map.of("tenantCount", tenantCount, "totalCount", totalCount));
    }

    @Operation(summary = "创建本体实例")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<OntologyInstance> create(@Valid @RequestBody OntologyInstance instance) {
        return Result.success(instanceService.create(instance));
    }

    @Operation(summary = "获取本体实例详情")
    @GetMapping("/{id}")
    public Result<OntologyInstance> get(@PathVariable String id) {
        return Result.success(instanceService.get(id));
    }

    @Operation(summary = "获取所有本体实例")
    @GetMapping
    public Result<List<OntologyInstance>> listAll(
            @RequestParam(name = "withStorage", defaultValue = "false") boolean withStorage) {
        return Result.success(instanceService.listAll(withStorage));
    }

    @Operation(summary = "获取指定租户下的本体实例列表")
    @GetMapping("/tenant/{tenantId}")
    public Result<List<OntologyInstance>> listByTenant(@PathVariable String tenantId,
            @RequestParam(name = "withStorage", defaultValue = "false") boolean withStorage) {
        return Result.success(instanceService.listByTenant(tenantId, withStorage));
    }

    @Operation(summary = "更新本体实例")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<OntologyInstance> update(@PathVariable String id, @RequestBody OntologyInstance instance) {
        return Result.success(instanceService.update(id, instance));
    }

    @Operation(summary = "删除本体实例")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        instanceService.delete(id);
        return Result.success(null);
    }

    @Operation(summary = "清空本体实例数据（保留实例记录，仅清除命名图数据）")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}/data")
    public Result<Void> clearData(@PathVariable String id) {
        instanceService.clearData(id);
        return Result.success(null);
    }
}
