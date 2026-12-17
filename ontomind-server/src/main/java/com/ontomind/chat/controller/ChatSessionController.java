package com.ontomind.chat.controller;

import com.ontomind.chat.model.ChatMessage;
import com.ontomind.chat.model.ChatSession;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.common.exception.BusinessException;
import com.ontomind.common.response.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/v1/chat-sessions")
@RequiredArgsConstructor
@Tag(name = "聊天会话管理", description = "聊天会话的持久化存储")
public class ChatSessionController {

    private final ChatSessionService chatSessionService;

    @GetMapping
    @Operation(summary = "列出会话", description = "获取当前用户指定类型的会话列表")
    public Result<List<Map<String, Object>>> listSessions(@RequestParam("chatType") String chatType) {
        String username = getCurrentUsername();
        ChatSession.ChatType type = ChatSession.ChatType.valueOf(chatType);
        List<ChatSession> sessions = chatSessionService.listSessions(username, type);
        List<Map<String, Object>> result = sessions.stream()
                .map(this::toSessionMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    @PostMapping
    @Operation(summary = "创建会话", description = "创建新的聊天会话")
    public Result<Map<String, Object>> createSession(@RequestBody Map<String, Object> body) {
        String username = getCurrentUsername();
        ChatSession.ChatType chatType = ChatSession.ChatType.valueOf((String) body.get("chatType"));
        String title = (String) body.get("title");
        String configJson = (String) body.get("configJson");
        ChatSession session = chatSessionService.createSession(username, chatType, title, configJson);
        return Result.success(toSessionMap(session));
    }

    @GetMapping("/{id}")
    @Operation(summary = "获取会话详情", description = "获取会话及其所有消息")
    public Result<Map<String, Object>> getSession(@PathVariable String id) {
        ChatSession session = chatSessionService.getSessionWithMessages(getCurrentUsername(), id);
        Map<String, Object> result = toSessionMap(session);
        // Load messages separately to keep session response clean
        return Result.success(result);
    }

    @PutMapping("/{id}")
    @Operation(summary = "更新会话", description = "更新会话标题或配置")
    public Result<Map<String, Object>> updateSession(@PathVariable String id, @RequestBody Map<String, String> body) {
        ChatSession session = chatSessionService.updateSession(getCurrentUsername(), id, body.get("title"), body.get("configJson"));
        return Result.success(toSessionMap(session));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除会话", description = "删除会话及其所有消息")
    public Result<Void> deleteSession(@PathVariable String id) {
        chatSessionService.deleteSession(getCurrentUsername(), id);
        return Result.success();
    }

    @PostMapping("/batch-delete")
    @Operation(summary = "批量删除会话", description = "批量删除当前用户的会话及其所有消息（按用户名隔离）")
    public Result<Void> batchDeleteSessions(@RequestBody Map<String, List<String>> body) {
        String username = getCurrentUsername();
        List<String> ids = body != null ? body.get("ids") : null;
        chatSessionService.deleteSessions(username, ids);
        return Result.success();
    }

    @PutMapping("/{id}/messages")
    @Operation(summary = "保存消息", description = "替换会话的全部消息（批量保存）")
    public Result<List<Map<String, Object>>> saveMessages(@PathVariable String id, @RequestBody List<Map<String, Object>> messages) {
        List<ChatMessage> saved = chatSessionService.saveMessages(getCurrentUsername(), id, messages);
        List<Map<String, Object>> result = saved.stream()
                .map(this::toMessageMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    @PostMapping("/{id}/messages/append")
    @Operation(summary = "追加消息", description = "按 clientId 幂等追加消息；主值守会话消息数超阈值时自动归档历史")
    public Result<List<Map<String, Object>>> appendMessages(@PathVariable String id, @RequestBody List<Map<String, Object>> messages) {
        List<ChatMessage> saved = chatSessionService.appendMessages(getCurrentUsername(), id, messages);
        List<Map<String, Object>> result = saved.stream()
                .map(this::toMessageMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    @PostMapping("/{id}/messages/sync")
    @Operation(summary = "同步消息（内部）", description = "Agent 侧回合结束后回写消息；仅内部服务直连可用，会话不存在或归属不符时静默跳过")
    public Result<Map<String, Object>> syncMessages(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !"internal-service".equals(auth.getName())) {
            throw BusinessException.forbidden("仅内部服务可调用");
        }

        String username = null;
        Object rawUsername = body != null ? body.get("username") : null;
        if (rawUsername instanceof String s && !s.isBlank()) {
            username = s;
        }

        List<Map<String, Object>> messages = new ArrayList<>();
        Object rawMessages = body != null ? body.get("messages") : null;
        if (rawMessages instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> msg = new LinkedHashMap<>();
                    map.forEach((k, v) -> msg.put(String.valueOf(k), v));
                    messages.add(msg);
                }
            }
        }

        List<ChatMessage> saved = chatSessionService.syncMessages(username, id, messages);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("synced", !saved.isEmpty());
        result.put("count", saved.size());
        return Result.success(result);
    }

    @GetMapping("/{id}/messages")
    @Operation(summary = "获取会话消息", description = "获取会话的消息；limit 非空时只返回最近 N 条（升序）；beforeId 非空时返回早于该消息的 N 条（升序）")
    public Result<List<Map<String, Object>>> getMessages(@PathVariable String id,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String beforeId) {
        List<ChatMessage> messages = chatSessionService.getMessages(getCurrentUsername(), id, limit, beforeId);
        List<Map<String, Object>> result = messages.stream()
                .map(this::toMessageMap)
                .collect(Collectors.toList());
        return Result.success(result);
    }

    private String getCurrentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    private Map<String, Object> toSessionMap(ChatSession s) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", s.getId());
        map.put("username", s.getUsername());
        map.put("title", s.getTitle());
        map.put("chatType", s.getChatType().name());
        map.put("configJson", s.getConfigJson());
        map.put("createdAt", s.getCreatedAt() != null ? s.getCreatedAt().toString() : null);
        map.put("updatedAt", s.getUpdatedAt() != null ? s.getUpdatedAt().toString() : null);
        return map;
    }

    private Map<String, Object> toMessageMap(ChatMessage m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", m.getId());
        map.put("sessionId", m.getSessionId());
        map.put("role", m.getRole());
        map.put("content", m.getContent());
        map.put("metadataJson", m.getMetadataJson());
        map.put("createdAt", m.getCreatedAt() != null ? m.getCreatedAt().toString() : null);
        return map;
    }
}
