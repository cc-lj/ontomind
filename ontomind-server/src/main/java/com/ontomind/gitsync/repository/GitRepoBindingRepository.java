package com.ontomind.gitsync.repository;

import com.ontomind.gitsync.model.GitRepoBinding;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * Notebook Git 仓库绑定仓储
 */
@Repository
public interface GitRepoBindingRepository extends JpaRepository<GitRepoBinding, String> {

    Optional<GitRepoBinding> findByUsernameAndNotebookPath(String username, String notebookPath);

    Optional<GitRepoBinding> findByIdAndUsername(String id, String username);
}
