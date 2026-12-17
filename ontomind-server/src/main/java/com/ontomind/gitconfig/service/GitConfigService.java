package com.ontomind.gitconfig.service;

import com.ontomind.gitconfig.model.GitConnection;
import com.ontomind.gitconfig.model.NotebookGitInfo;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Notebook AI 全局 Git 连接 + notebook 工程 Git 信息服务
 */
public interface GitConfigService {

    /** 查连接配置（不存在返回 null），token 不返回 */
    GitConnection getConnection(String username);

    /** 创建/更新连接配置（token 加密落库） */
    GitConnection saveConnection(String username, String gitlabBaseUrl, String projectId,
                                 String projectPath, String repoUrl, String branch, String token);

    /** 删除连接配置 */
    void deleteConnection(String username);

    /** 解密返回 token（供 notebook 服务端扩展取用），无配置返回 null */
    String getToken(String username);

    /** 解密返回掩码后的 token（部分显示，其余用 *），无配置返回 null */
    String getTokenMasked(String username);

    /** 回写 notebook 工程的 git 同步信息 */
    NotebookGitInfo upsertGitInfo(String username, String notebookId, String projectFolder,
                                  String branch, String commitHash, String commitMessage,
                                  LocalDateTime commitTime);

    /** 列出某用户全部 notebook 工程的 git 信息 */
    List<NotebookGitInfo> listGitInfo(String username);
}
