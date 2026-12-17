package com.ontomind.backup.bootstrap;

import com.ontomind.connector.model.Folder;
import com.ontomind.connector.repository.FolderRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 启动时确保「系统备份」目录在「非结构化数据管理」目录树中默认存在（幂等）。
 *
 * <p>背景：系统备份产物持久化到 MinIO 的 {@code backup/} 前缀下，但「非结构化数据管理」
 * 的目录树由 {@code tm_folder} 表驱动（并非实时列举 MinIO），因此需要一条默认 Folder
 * 记录来占位显示该目录，用户无需登录 MinIO 控制台即可浏览备份条目。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BackupFolderInitializer {

    /** 与备份 MinIO {@code backup/} 前缀对应的虚拟目录路径 */
    private static final String FOLDER_NAME = "系统备份";
    private static final String FOLDER_PATH = "/" + FOLDER_NAME;

    private final FolderRepository folderRepository;

    @PostConstruct
    public void init() {
        try {
            if (folderRepository.existsByPath(FOLDER_PATH)) {
                return;
            }
            folderRepository.save(Folder.builder()
                    .name(FOLDER_NAME)
                    .path(FOLDER_PATH)
                    .tenantId("default")
                    .parentPath(null)
                    .storageType(Folder.StorageType.MINIO)
                    .build());
            log.info("[备份目录] 自动创建默认目录: {}", FOLDER_PATH);
        } catch (Exception e) {
            log.warn("[备份目录] 初始化默认目录失败（不影响启动）: {}", e.getMessage());
        }
    }
}
