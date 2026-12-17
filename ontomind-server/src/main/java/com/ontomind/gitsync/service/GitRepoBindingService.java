package com.ontomind.gitsync.service;

import com.ontomind.gitsync.model.GitRepoBinding;

/**
 * Notebook Git 仓库绑定服务
 */
public interface GitRepoBindingService {

    /** 查绑定（不存在返回 null），token 不返回 */
    GitRepoBinding getBinding(String username, String notebookPath);

    /** 创建/更新绑定（token 加密落库） */
    GitRepoBinding upsert(String username, String notebookPath,
                          String repoUrl, String branch, String token);

    /** 解密返回 token（供 notebook 服务端扩展取用） */
    String getCredential(String id, String username);

    /** 删除绑定 */
    void delete(String id, String username);
}
