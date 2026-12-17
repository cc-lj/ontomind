package com.ontomind.gitconfig.repository;

import com.ontomind.gitconfig.model.NotebookGitInfo;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * notebook 工程 Git 信息仓储
 */
@Repository
public interface NotebookGitInfoRepository extends JpaRepository<NotebookGitInfo, String> {

    Optional<NotebookGitInfo> findByUsernameAndNotebookId(String username, String notebookId);

    List<NotebookGitInfo> findByUsername(String username);
}
