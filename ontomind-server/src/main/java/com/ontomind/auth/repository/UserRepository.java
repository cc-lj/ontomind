package com.ontomind.auth.repository;

import com.ontomind.auth.model.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 用户 Repository
 */
@Repository
public interface UserRepository extends JpaRepository<User, String> {

    Optional<User> findByUsername(String username);

    boolean existsByUsername(String username);

    /** 大小写不敏感用户名查询（防止 "Admin"/"ADMIN" 变体绕过唯一性检查） */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(u) > 0 FROM User u WHERE LOWER(u.username) = LOWER(:username)")
    boolean existsByUsernameIgnoreCase(String username);

    /** 大小写不敏感用户名查找（用户登录时忽略大小写） */
    @org.springframework.data.jpa.repository.Query("SELECT u FROM User u WHERE LOWER(u.username) = LOWER(:username)")
    Optional<User> findByUsernameIgnoreCase(String username);

    boolean existsByEmail(String email);

    /** 大小写不敏感邮箱查询（防止 "Admin@x.com" / "admin@x.com" 变体绕过） */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(u) > 0 FROM User u WHERE LOWER(u.email) = LOWER(:email)")
    boolean existsByEmailIgnoreCase(String email);

    /** 大小写不敏感用户名/邮箱搜索（管理后台用户列表） */
    @org.springframework.data.jpa.repository.Query("SELECT u FROM User u WHERE LOWER(u.username) LIKE LOWER(CONCAT('%', :username, '%')) OR LOWER(u.email) LIKE LOWER(CONCAT('%', :email, '%'))")
    Page<User> findByUsernameContainingOrEmailContaining(String username, String email, org.springframework.data.domain.Pageable pageable);

    Optional<User> findByEmail(String email);

    /** 大小写不敏感邮箱查找 */
    @org.springframework.data.jpa.repository.Query("SELECT u FROM User u WHERE LOWER(u.email) = LOWER(:email)")
    Optional<User> findByEmailIgnoreCase(String email);

    /** 查询在线的用户（lastActiveAt 在阈值之后） */
    @Query("SELECT u FROM User u WHERE u.lastActiveAt IS NOT NULL AND u.lastActiveAt > :threshold")
    Page<User> findOnlineUsers(@Param("threshold") LocalDateTime threshold, Pageable pageable);

    /** 查询离线的用户（lastActiveAt 为 null 或在阈值之前） */
    @Query("SELECT u FROM User u WHERE u.lastActiveAt IS NULL OR u.lastActiveAt <= :threshold")
    Page<User> findOfflineUsers(@Param("threshold") LocalDateTime threshold, Pageable pageable);

    /** 统计在线用户数 */
    @Query("SELECT COUNT(u) FROM User u WHERE u.lastActiveAt IS NOT NULL AND u.lastActiveAt > :threshold")
    long countOnlineUsers(@Param("threshold") LocalDateTime threshold);
}
