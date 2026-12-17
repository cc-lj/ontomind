package com.ontomind.gitconfig.controller;

import com.ontomind.common.response.Result;
import com.ontomind.gitconfig.model.NotebookGitInfo;
import com.ontomind.gitconfig.service.GitConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * notebook 工程 Git 信息接口
 * - PUT：notebook 服务端扩展 push 成功后回写（内部直连 → OPERATOR）
 * - GET /list：web 首页查询（真实 JWT 用户）
 */
@RestController
@RequestMapping("/api/v1/git-info")
@RequiredArgsConstructor
@Tag(name = "Notebook 工程 Git 信息", description = "notebook 工程 push 后的 commit 信息回写与查询")
public class GitInfoController {

    private final GitConfigService service;

    @PutMapping
    @Operation(summary = "回写 notebook 工程 git 信息（内部接口）")
    public Result<NotebookGitInfo> upsert(@RequestBody Map<String, String> body) {
        String username = resolveUsername(body.get("username"));
        LocalDateTime commitTime = parseTime(body.get("commitTime"));
        return Result.success(service.upsertGitInfo(
                username,
                body.get("notebookId"),
                body.get("projectFolder"),
                body.get("branch"),
                body.get("commitHash"),
                body.get("commitMessage"),
                commitTime));
    }

    @GetMapping("/list")
    @Operation(summary = "列出当前用户全部 notebook 工程的 git 信息")
    public Result<List<NotebookGitInfo>> list(@RequestParam(required = false) String username) {
        return Result.success(service.listGitInfo(resolveUsername(username)));
    }

    private LocalDateTime parseTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value);
        } catch (Exception e) {
            return null;
        }
    }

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
