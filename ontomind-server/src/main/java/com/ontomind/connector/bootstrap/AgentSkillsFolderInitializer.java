package com.ontomind.connector.bootstrap;

import com.ontomind.connector.model.Folder;
import com.ontomind.connector.repository.FolderRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 启动时确保「agent-skills」默认目录在「非结构化数据管理」目录树中默认存在（幂等）。
 *
 * <p>背景：本体智能体（Agent）会把用户上传的技能 SKILL.md 持久化到 MinIO 的
 * {@code agent-skills/} 前缀下作为恢复兜底，但 Agent 只写 MinIO 对象、不写后端数据库；
 * 而「非结构化数据管理」的目录树由 {@code tm_folder} 表驱动（并非实时列举 MinIO），
 * 因此需要一条默认 Folder 记录来占位显示该目录。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentSkillsFolderInitializer {

    /** 与 Agent 侧 MinIO {@code agent-skills/} 前缀对应的虚拟目录路径 */
    private static final String SKILL_FOLDER_NAME = "agent-skills";
    private static final String SKILL_FOLDER_PATH = "/" + SKILL_FOLDER_NAME;

    private final FolderRepository folderRepository;

    @PostConstruct
    public void init() {
        try {
            if (folderRepository.existsByPath(SKILL_FOLDER_PATH)) {
                return;
            }
            folderRepository.save(Folder.builder()
                    .name(SKILL_FOLDER_NAME)
                    .path(SKILL_FOLDER_PATH)
                    .tenantId("default")
                    .parentPath(null)
                    .storageType(Folder.StorageType.MINIO)
                    .build());
            log.info("[技能目录] 自动创建默认目录: {}", SKILL_FOLDER_PATH);
        } catch (Exception e) {
            log.warn("[技能目录] 初始化默认目录失败（不影响启动）: {}", e.getMessage());
        }
    }
}
