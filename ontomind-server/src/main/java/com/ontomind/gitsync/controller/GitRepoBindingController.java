package com.ontomind.gitsync.controller;

import com.ontomind.common.response.Result;
import com.ontomind.gitsync.model.GitRepoBinding;
import com.ontomind.gitsync.service.GitRepoBindingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Notebook Git 仓库绑定接口
 * 调用方为 notebook 服务端扩展（内部直连 → InternalServiceAuthFilter 注入 OPERATOR），
 * username 由扩展从受信的 JUPYTERHUB_USER 显式传入，不依赖 SecurityContext。
 */
@RestController
@RequestMapping("/api/v1/git-bindings")
@RequiredArgsConstructor
@Tag(name = "Notebook Git 仓库绑定", description = "notebook ↔ 私有 Git 仓库绑定（供 notebook 服务端扩展调用）")
public class GitRepoBindingController {

    private final GitRepoBindingService service;

    @GetMapping
    @Operation(summary = "查绑定（不含 token）")
    public Result<GitRepoBinding> get(@RequestParam String username,
                                      @RequestParam String notebookPath) {
        return Result.success(service.getBinding(resolveUsername(username), notebookPath));
    }

    @PutMapping
    @Operation(summary = "创建/更新绑定（token 加密落库）")
    public Result<GitRepoBinding> upsert(@RequestBody Map<String, String> body) {
        return Result.success(service.upsert(
                resolveUsername(body.get("username")),
                body.get("notebookPath"),
                body.get("repoUrl"),
                body.get("branch"),
                body.get("token")));
    }

    @GetMapping("/{id}/credential")
    @Operation(summary = "解密返回 token（内部接口）")
    public Result<Map<String, String>> credential(@PathVariable String id,
                                                  @RequestParam String username) {
        String token = service.getCredential(id, resolveUsername(username));
        return Result.success(Map.of("token", token == null ? "" : token));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除绑定")
    public Result<Void> delete(@PathVariable String id, @RequestParam String username) {
        service.delete(id, resolveUsername(username));
        return Result.success();
    }

    /**
     * 解析有效 username：
     * - 内部直连（InternalServiceAuthFilter 注入 OPERATOR，principal 为 "internal-service"）→ 信任传入的 username；
     * - 真实登录用户（带 JWT）→ 强制使用其自身用户名，防止越权取他人 token。
     */
    private String resolveUsername(String passedUsername) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && "internal-service".equals(auth.getName())) {
            return passedUsername;
        }
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())
                ? auth.getName()
                : "anonymous";
    }
}
