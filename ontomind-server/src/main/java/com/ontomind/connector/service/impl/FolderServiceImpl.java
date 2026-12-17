package com.ontomind.connector.service.impl;

import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.exception.NotFoundException;
import com.ontomind.connector.model.FileUpload;
import com.ontomind.connector.model.Folder;
import com.ontomind.connector.repository.FileUploadRepository;
import com.ontomind.connector.repository.FolderRepository;
import com.ontomind.connector.service.FolderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 文件夹服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FolderServiceImpl implements FolderService {

    private final FolderRepository folderRepository;
    private final FileUploadRepository fileUploadRepository;

    @Override
    public List<Folder> listAllFolders() {
        return folderRepository.findAllByOrderByPathAsc();
    }

    @Override
    public List<Folder> listFoldersByTenantId(String tenantId) {
        return folderRepository.findByTenantIdOrderByPathAsc(tenantId);
    }

    @Override
    public List<Folder> listFoldersByTenantIdAndStorageType(String tenantId, String storageType) {
        if (storageType == null || storageType.isBlank()) {
            return listFoldersByTenantId(tenantId);
        }
        try {
            Folder.StorageType st = Folder.StorageType.valueOf(storageType.toUpperCase());
            return folderRepository.findByTenantIdAndStorageTypeOrderByPathAsc(tenantId, st);
        } catch (IllegalArgumentException e) {
            log.warn("无效的存储类型参数: {}, 返回全部文件夹", storageType);
            return listFoldersByTenantId(tenantId);
        }
    }

    @Override
    @Transactional
    public Folder createFolder(String name, String path, String tenantId) {
        return createFolder(name, path, tenantId, null);
    }

    @Override
    @Transactional
    public Folder createFolder(String name, String path, String tenantId, String storageType) {
        // 安全检查：拒绝路径穿越攻击
        validateFolderName(name);
        validateFolderPath(path);

        // 检查路径是否已存在（大小写不敏感）
        if (folderRepository.existsByPathIgnoreCase(path)) {
            throw new BusinessException(409, "已存在同名文件夹路径: " + path);
        }

        // 计算父路径
        String parentPath = null;
        if (path != null && path.contains("/")) {
            String[] parts = path.split("/");
            if (parts.length > 1) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i < parts.length - 1; i++) {
                    sb.append("/").append(parts[i]);
                }
                parentPath = sb.length() > 0 ? sb.toString() : null;
            }
        }

        // 同级目录下不能与已有文件同名（大小写不敏感）
        validateNoSameNameFile(parentPath, name);

        Folder.StorageType st = Folder.StorageType.MINIO;
        if (storageType != null && !storageType.isBlank()) {
            try {
                st = Folder.StorageType.valueOf(storageType.toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("无效的存储类型: {}, 使用默认MINIO", storageType);
            }
        }

        Folder folder = Folder.builder()
                .name(name)
                .path(path)
                .tenantId(tenantId != null ? tenantId : "default")
                .parentPath(parentPath)
                .storageType(st)
                .build();

        Folder saved = folderRepository.save(folder);
        log.info("文件夹创建成功: {} (path={}, storageType={})", name, path, st);
        return saved;
    }

    @Override
    @Transactional
    public void deleteFolderByPath(String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        Folder folder = folderRepository.findByPath(path).orElse(null);
        if (folder == null) {
            return; // 幂等：不存在则跳过
        }
        // 防御：该文件夹下若仍有文件登记记录，先迁移到根目录，避免误删
        List<FileUpload> filesInFolder = fileUploadRepository.findByTenantId(folder.getPath());
        if (!filesInFolder.isEmpty()) {
            moveFilesToRoot(filesInFolder);
            log.info("删除文件夹 {} 前迁移 {} 个文件到根目录", path, filesInFolder.size());
        }
        folderRepository.deleteById(folder.getId());
        log.info("删除文件夹记录: {} (path={})", folder.getName(), path);
    }

    @Override
    @Transactional
    public void deleteFolder(String id) {
        Folder folder = folderRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("文件夹不存在: " + id));
        log.info("删除文件夹: {} (path={})", folder.getName(), folder.getPath());

        // 将该文件夹路径下的文件迁移到根目录（tenantId 改为 default）
        String folderPath = folder.getPath();
        List<FileUpload> filesInFolder = fileUploadRepository.findByTenantId(folderPath);
        if (!filesInFolder.isEmpty()) {
            moveFilesToRoot(filesInFolder);
            log.info("已将 {} 个文件从文件夹 '{}' 迁移到根目录", filesInFolder.size(), folderPath);
        }

        folderRepository.deleteById(id);
    }

    @Override
    @Transactional
    public Folder renameFolder(String id, String newName) {
        if (newName == null || newName.isBlank()) {
            throw new BusinessException("文件夹名称不能为空");
        }
        if (newName.contains("/")) {
            throw new BusinessException("文件夹名称不能包含 '/' 字符");
        }
        validateFolderName(newName);

        Folder folder = folderRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("文件夹不存在: " + id));

        String oldPath = folder.getPath();
        String oldName = folder.getName();

        if (oldName.equals(newName)) {
            return folder;
        }

        // 计算新路径：替换路径最后一段
        int lastSlash = oldPath.lastIndexOf('/');
        String newPath = lastSlash > 0
                ? oldPath.substring(0, lastSlash + 1) + newName
                : "/" + newName;

        // 检查新路径是否已存在（大小写不敏感）
        if (folderRepository.existsByPathIgnoreCaseAndIdNot(newPath, id)) {
            throw new BusinessException(409, "已存在同名文件夹: " + newPath);
        }

        // 同级目录下不能与已有文件同名（大小写不敏感）
        String newParentPath = lastSlash > 0 ? oldPath.substring(0, lastSlash) : null;
        validateNoSameNameFile(newParentPath, newName);

        log.info("重命名文件夹: id={}, {} -> {}, path: {} -> {}", id, oldName, newName, oldPath, newPath);

        // 更新当前文件夹
        folder.setName(newName);
        folder.setPath(newPath);
        folderRepository.save(folder);

        // 级联更新所有子文件夹的路径和父路径
        List<Folder> descendants = folderRepository.findByPathStartingWith(oldPath + "/");
        for (Folder descendant : descendants) {
            String updatedPath = newPath + descendant.getPath().substring(oldPath.length());
            String updatedParentPath = descendant.getParentPath() != null
                    ? newPath + descendant.getParentPath().substring(oldPath.length())
                    : null;
            descendant.setPath(updatedPath);
            descendant.setParentPath(updatedParentPath);
            folderRepository.save(descendant);
            log.debug("  级联更新子文件夹: {} -> {}", descendant.getPath().substring(newPath.length()), updatedPath);
        }

        // 级联更新当前文件夹下的所有文件（tenantId 存储的是文件夹路径）
        List<FileUpload> filesInFolder = fileUploadRepository.findByTenantId(oldPath);
        if (!filesInFolder.isEmpty()) {
            for (FileUpload file : filesInFolder) {
                file.setTenantId(newPath);
                fileUploadRepository.save(file);
            }
            log.info("  级联更新文件夹内文件: {} 个文件的 tenantId 从 '{}' 更新为 '{}'",
                    filesInFolder.size(), oldPath, newPath);
        }

        // 级联更新所有子文件夹下的文件（tenantId 前缀替换）
        List<FileUpload> filesInDescendants = fileUploadRepository.findByTenantIdStartingWith(oldPath + "/");
        if (!filesInDescendants.isEmpty()) {
            for (FileUpload file : filesInDescendants) {
                String updatedTenantId = newPath + file.getTenantId().substring(oldPath.length());
                file.setTenantId(updatedTenantId);
                fileUploadRepository.save(file);
            }
            log.info("  级联更新子文件夹内文件: {} 个文件的 tenantId 前缀从 '{}' 更新为 '{}'",
                    filesInDescendants.size(), oldPath, newPath);
        }

        return folder;
    }

    /**
     * 校验同级目录下不存在与将创建的/重命名的文件夹同名的文件（大小写不敏感）。
     * parentPath 为 null 表示根目录（文件中 tenantId 既可能是 default 也可能是 /）。
     */
    private void validateNoSameNameFile(String parentPath, String folderName) {
        boolean isRoot = parentPath == null || parentPath.isBlank();
        String tenantId = isRoot ? "default" : parentPath;
        boolean conflict = fileUploadRepository.existsByTenantIdAndOriginalFilenameIgnoreCase(tenantId, folderName);
        if (!conflict && isRoot) {
            conflict = fileUploadRepository.existsByTenantIdAndOriginalFilenameIgnoreCase("/", folderName);
        }
        if (conflict) {
            throw new BusinessException(409, "当前目录已存在同名文件：" + folderName);
        }
    }

    /**
     * 将文件夹内的文件迁移到根目录；根目录已存在同名文件/文件夹时自动追加序号重命名，
     * 避免触发目录内名称唯一约束。
     */
    private void moveFilesToRoot(List<FileUpload> files) {
        for (FileUpload file : files) {
            String name = file.getOriginalFilename();
            if (name != null && rootNameExists(name, file.getId())) {
                name = generateAvailableRootFilename(name, file.getId());
            }
            file.setTenantId("default");
            if (name != null) {
                file.setOriginalFilename(name);
            }
            // 立即 flush：后续文件的 native 查重需要看到前面文件的新目录/新名称
            fileUploadRepository.saveAndFlush(file);
        }
    }

    private boolean rootNameExists(String filename, String excludeId) {
        boolean exists = fileUploadRepository
                .existsByTenantIdAndOriginalFilenameIgnoreCaseAndIdNot("default", filename, excludeId)
                || fileUploadRepository
                .existsByTenantIdAndOriginalFilenameIgnoreCaseAndIdNot("/", filename, excludeId);
        if (!exists) {
            exists = folderRepository.existsByPathIgnoreCase("/" + filename);
        }
        return exists;
    }

    private String generateAvailableRootFilename(String filename, String excludeId) {
        String base = filename;
        String ext = "";
        int dotIndex = filename.lastIndexOf('.');
        if (dotIndex > 0) {
            base = filename.substring(0, dotIndex);
            ext = filename.substring(dotIndex);
        }
        for (int seq = 1; ; seq++) {
            String suffix = "_" + seq;
            int maxBaseLen = 500 - ext.length() - suffix.length();
            String candidateBase = base.length() > maxBaseLen
                    ? base.substring(0, Math.max(1, maxBaseLen)) : base;
            String candidate = candidateBase + suffix + ext;
            if (!rootNameExists(candidate, excludeId)) {
                return candidate;
            }
        }
    }

    /**
     * 校验文件夹名称安全性：拒绝路径穿越和特殊字符注入。
     */
    private void validateFolderName(String name) {
        if (name == null || name.isBlank()) {
            throw new BusinessException("文件夹名称不能为空");
        }
        // 拒绝路径穿越：.. 和 .
        if (name.equals(".") || name.equals("..")) {
            throw new BusinessException("文件夹名称不合法");
        }
        if (name.contains("./") || name.contains("../") || name.contains("..\\")) {
            throw new BusinessException("文件夹名称包含非法字符");
        }
        // 拒绝 shell 元字符，防止命令注入
        if (name.contains(";") || name.contains("|") || name.contains("&")
                || name.contains("$") || name.contains("`")) {
            throw new BusinessException("文件夹名称包含非法字符");
        }
    }

    /**
     * 校验文件夹路径安全性：拒绝路径穿越和绝对路径逃逸。
     */
    private void validateFolderPath(String path) {
        if (path == null || path.isBlank()) {
            throw new BusinessException("文件夹路径不能为空");
        }
        // 拒绝路径穿越
        String normalized = path.replace('\\', '/');
        if (normalized.contains("/../") || normalized.endsWith("/..")
                || normalized.startsWith("../") || normalized.equals("..")
                || normalized.contains("/./") || normalized.endsWith("/.")
                || normalized.equals(".")) {
            throw new BusinessException("文件夹路径包含非法字符");
        }
        // 路径必须以 / 开头（限制在虚拟根目录内）
        if (!path.startsWith("/")) {
            throw new BusinessException("文件夹路径必须以 / 开头");
        }
    }
}
