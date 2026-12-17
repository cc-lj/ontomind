package com.ontomind.connector.controller;

import com.ontomind.common.response.Result;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.service.FolderService;
import com.ontomind.mdp.MdpCatalogNotifier;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 文件夹管理控制器
 */
@Slf4j
@Tag(name = "文件夹管理", description = "文件夹的创建、查询和删除")
@RestController
@RequestMapping("/api/v1/folders")
@RequiredArgsConstructor
public class FolderController {

    private final FolderService folderService;
    private final MdpCatalogNotifier mdpCatalogNotifier;

    @Operation(summary = "获取所有文件夹列表")
    @GetMapping
    public Result<List<Folder>> listFolders(
            @RequestParam(defaultValue = "default") String tenantId,
            @RequestParam(required = false) String storageType) {
        return Result.success(folderService.listFoldersByTenantIdAndStorageType(tenantId, storageType));
    }

    @Operation(summary = "创建文件夹")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PostMapping
    public Result<Folder> createFolder(@RequestBody Map<String, String> body) {
        String name = body.get("name");
        String path = body.get("path");
        String tenantId = body.getOrDefault("tenantId", "default");
        String storageType = body.get("storageType");

        if (name == null || name.isBlank()) {
            throw new com.ontomind.common.exception.BusinessException(400, "文件夹名称不能为空");
        }
        if (path == null || path.isBlank()) {
            throw new com.ontomind.common.exception.BusinessException(400, "文件夹路径不能为空");
        }

        // 业务异常（重名/文件同名冲突 409）交由全局异常处理器返回明确状态码与文案
        Folder folder = folderService.createFolder(name, path, tenantId, storageType);
        return Result.success(folder);
    }

    @Operation(summary = "重命名文件夹")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @PutMapping("/{id}")
    public Result<Folder> renameFolder(@PathVariable String id, @RequestBody Map<String, String> body) {
        String newName = body.get("name");
        if (newName == null || newName.isBlank()) {
            throw new com.ontomind.common.exception.BusinessException(400, "文件夹名称不能为空");
        }
        Folder folder = folderService.renameFolder(id, newName);
        return Result.success(folder);
    }

    @Operation(summary = "删除文件夹")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/{id}")
    public Result<Void> deleteFolder(@PathVariable String id) {
        // 异常交由全局异常处理器返回明确状态码，避免 HTTP 200 + 错误码被前端当成功
        folderService.deleteFolder(id);
        return Result.success(null);
    }

    @Operation(summary = "按路径删除文件夹记录", description = "删除指定路径的文件夹记录（幂等），供技能删除时同步清理目录占位")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
    @DeleteMapping("/by-path")
    public Result<Void> deleteFolderByPath(@RequestParam String path) {
        folderService.deleteFolderByPath(path);
        mdpCatalogNotifier.notifyRefresh("FolderController.deleteFolderByPath");
        return Result.success(null);
    }
}
