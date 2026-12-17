package com.ontomind.gitconfig.controller;

import com.ontomind.common.response.Result;
import com.ontomind.gitconfig.model.GitConnection;
import com.ontomind.gitconfig.service.GitConfigService;
import com.ontomind.gitconfig.service.GitLabClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Notebook AI 全局 Git 连接接口
 * - 配置读写：web 首页（真实 JWT 用户）
 * - 源端读取：POST /projects /branches 临时传 GitLab 地址 + token（不落库）
 * - /credential：内部接口，供 notebook 服务端扩展取解密 token（InternalServiceAuthFilter 注入 OPERATOR）
 */
@RestController
@RequestMapping("/api/v1/git-config")
@RequiredArgsConstructor
@Tag(name = "Notebook AI Git 连接", description = "每用户一个 GitLab 仓库的连接配置 + 源端信息读取")
public class GitConfigController {

    private final GitConfigService service;
    private final GitLabClient gitLabClient;

    @GetMapping
    @Operation(summary = "查当前用户连接配置（不含 token，返回掩码后的 tokenMasked）")
    public Result<GitConnection> get(@RequestParam(required = false) String username) {
        String resolved = resolveUsername(username);
        GitConnection conn = service.getConnection(resolved);
        if (conn != null) {
            conn.setTokenMasked(service.getTokenMasked(resolved));
        }
        return Result.success(conn);
    }

    @PutMapping
    @Operation(summary = "保存连接配置（token 加密落库）")
    public Result<GitConnection> save(@RequestBody Map<String, String> body) {
        return Result.success(service.saveConnection(
                resolveUsername(body.get("username")),
                body.get("gitlabBaseUrl"),
                body.get("projectId"),
                body.get("projectPath"),
                body.get("repoUrl"),
                body.get("branch"),
                body.get("token")));
    }

    @DeleteMapping
    @Operation(summary = "删除连接配置")
    public Result<Void> delete() {
        service.deleteConnection(resolveUsername(null));
        return Result.success();
    }

    @PostMapping("/projects")
    @Operation(summary = "读取 GitLab 项目列表（临时，不落库；地址/Token 留空时沿用已保存配置）")
    public Result<Object> listProjects(@RequestBody Map<String, String> body) {
        String resolved = resolveUsername(body.get("username"));
        String token = resolveToken(resolved, body.get("token"));
        String base = resolveBaseUrl(resolved, body.get("gitlabBaseUrl"));
        return Result.success(gitLabClient.listProjects(base, token));
    }

    @PostMapping("/branches")
    @Operation(summary = "读取 GitLab 分支列表（临时，不落库；地址/Token 留空时沿用已保存配置）")
    public Result<Object> listBranches(@RequestBody Map<String, String> body) {
        String resolved = resolveUsername(body.get("username"));
        String token = resolveToken(resolved, body.get("token"));
        String base = resolveBaseUrl(resolved, body.get("gitlabBaseUrl"));
        return Result.success(gitLabClient.listBranches(base, token, body.get("projectId")));
    }

    @GetMapping("/credential")
    @Operation(summary = "解密返回 token + 仓库/分支（内部接口）")
    public Result<Map<String, String>> credential(@RequestParam String username) {
        String resolved = resolveUsername(username);
        GitConnection conn = service.getConnection(resolved);
        Map<String, String> result = new LinkedHashMap<>();
        if (conn == null) {
            return Result.success(result);
        }
        result.put("repoUrl", conn.getRepoUrl());
        result.put("branch", conn.getBranch());
        String token = service.getToken(resolved);
        result.put("token", token == null ? "" : token);
        return Result.success(result);
    }

    @GetMapping("/token")
    @Operation(summary = "返回当前用户解密后的完整 token（前端点击显示时按需获取）")
    public Result<Map<String, String>> token() {
        String resolved = resolveUsername(null);
        String token = service.getToken(resolved);
        Map<String, String> result = new LinkedHashMap<>();
        result.put("token", token == null ? "" : token);
        return Result.success(result);
    }

    /** Token 留空时沿用该用户已保存的 token（真实用户强制取自身配置，防止越权） */
    private String resolveToken(String resolvedUsername, String passedToken) {
        if (passedToken != null && !passedToken.isBlank()) {
            return passedToken.trim();
        }
        String saved = service.getToken(resolvedUsername);
        return saved == null ? "" : saved;
    }

    /** GitLab 地址留空时沿用该用户已保存的地址 */
    private String resolveBaseUrl(String resolvedUsername, String passedBaseUrl) {
        if (passedBaseUrl != null && !passedBaseUrl.isBlank()) {
            return passedBaseUrl.trim();
        }
        GitConnection conn = service.getConnection(resolvedUsername);
        return conn == null || conn.getGitlabBaseUrl() == null ? "" : conn.getGitlabBaseUrl();
    }

    /**
     * 解析有效 username：
     * - 内部直连（InternalServiceAuthFilter 注入 OPERATOR，principal 为 "internal-service"）→ 信任传入的 username；
     * - 真实登录用户（带 JWT）→ 强制使用其自身用户名，防止越权取他人 token。
     */
    private String resolveUsername(String passedUsername) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && "internal-service".equals(auth.getName())) {
            return passedUsername == null ? "anonymous" : passedUsername;
        }
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())
                ? auth.getName()
                : "anonymous";
    }
}
