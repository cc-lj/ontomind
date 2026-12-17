package com.ontomind.chat.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontomind.chat.model.ChatMessage;
import com.ontomind.chat.model.ChatSession;
import com.ontomind.chat.repository.ChatMessageRepository;
import com.ontomind.chat.repository.ChatSessionRepository;
import com.ontomind.chat.service.ChatSessionService;
import com.ontomind.common.exception.NotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSessionServiceImpl implements ChatSessionService {

    /** 自动清理分批大小（每批删除的会话数，避免超长 IN 列表和单事务过大） */
    private static final int CLEANUP_BATCH_SIZE = 500;

    /** 主值守会话（ontomind_dots_watch）消息保留条数：主窗口始终展示最近这么多条 */
    private static final int WATCH_KEEP_LIMIT = 200;
    /** 每批归档的消息条数：每 200 条归档一次，带时间戳 */
    private static final int WATCH_ARCHIVE_CHUNK = 200;
    /** 归档触发阈值：攒满一批（保留 200 + 归档 200 = 400）再归档，避免每来一条就产生碎归档 */
    private static final int WATCH_ARCHIVE_THRESHOLD = WATCH_KEEP_LIMIT + WATCH_ARCHIVE_CHUNK;

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ObjectMapper objectMapper;

    @Override
    public List<ChatSession> listSessions(String username, ChatSession.ChatType chatType) {
        return sessionRepository.findByUsernameAndChatTypeOrderByUpdatedAtDesc(username, chatType);
    }

    @Override
    public ChatSession getSessionWithMessages(String username, String id) {
        return getOwnedSession(username, id);
    }

    @Override
    @Transactional
    public ChatSession createSession(String username, ChatSession.ChatType chatType, String title, String configJson) {
        ChatSession session = ChatSession.builder()
                .username(username)
                .chatType(chatType)
                .title(title != null ? title : "新对话")
                .configJson(configJson)
                .build();
        ChatSession saved = sessionRepository.save(session);
        log.info("会话创建成功: {} ({})", saved.getTitle(), saved.getId());
        return saved;
    }

    @Override
    @Transactional
    public ChatSession updateSession(String username, String id, String title, String configJson) {
        ChatSession existing = getOwnedSession(username, id);
        if (title != null) {
            existing.setTitle(title);
        }
        if (configJson != null) {
            existing.setConfigJson(configJson);
        }
        return sessionRepository.save(existing);
    }

    @Override
    @Transactional
    public void deleteSession(String username, String id) {
        ChatSession existing = getOwnedSession(username, id);
        messageRepository.deleteBySessionId(id);
        sessionRepository.delete(existing);
        log.info("会话删除成功: {} ({})", existing.getTitle(), id);
    }

    @Override
    @Transactional
    public void deleteSessionIfPresent(String username, String id) {
        ChatSession existing = sessionRepository.findById(id).orElse(null);
        if (existing == null || (username != null && !username.equals(existing.getUsername()))) {
            // 会话不存在或不属于该用户：静默跳过，避免 NotFound 毒化调用方事务
            return;
        }
        messageRepository.deleteBySessionId(id);
        sessionRepository.delete(existing);
        log.info("会话删除成功: {} ({})", existing.getTitle(), id);
    }

    @Override
    @Transactional
    public void deleteSessions(String username, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        // 只删除当前用户名下的会话，防止跨用户删除
        List<String> owned = sessionRepository.findAllById(ids).stream()
                .filter(s -> username != null && username.equals(s.getUsername()))
                .map(ChatSession::getId)
                .collect(Collectors.toList());
        if (owned.isEmpty()) {
            return;
        }
        messageRepository.deleteBySessionIdIn(owned);
        sessionRepository.deleteByIdIn(owned);
        log.info("批量删除会话 {} 个（用户 {}）", owned.size(), username);
    }

    @Override
    @Transactional
    public List<ChatMessage> saveMessages(String username, String sessionId, List<Map<String, Object>> messages) {
        // 校验会话归属当前用户，越权统一按未找到处理
        getOwnedSession(username, sessionId);
        // Replace all messages for this session (delete old, insert new)
        messageRepository.deleteBySessionId(sessionId);

        List<ChatMessage> saved = new ArrayList<>();
        for (Map<String, Object> msg : messages) {
            ChatMessage message = ChatMessage.builder()
                    .sessionId(sessionId)
                    .role((String) msg.getOrDefault("role", "user"))
                    .content((String) msg.get("content"))
                    .metadataJson(toJson(msg.get("metadata")))
                    .build();
            saved.add(messageRepository.save(message));
        }
        // Touch the session to update updatedAt for correct sorting
        sessionRepository.findById(sessionId).ifPresent(sessionRepository::save);

        log.info("会话 {} 消息保存完成: {} 条", sessionId, saved.size());
        return saved;
    }

    @Override
    @Transactional
    public List<ChatMessage> appendMessages(String username, String sessionId, List<Map<String, Object>> messages) {
        ChatSession session = getOwnedSession(username, sessionId);

        // 按 metadata.clientId 幂等 upsert：已存在则原地更新，不存在则新增。
        // 前端每次把「主窗口最近 N 条 + 新增」全量发来，clientId 保证同一条消息不会重复落库、也不会因刷新丢历史。
        List<ChatMessage> existing = messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        Map<String, ChatMessage> byClientId = new HashMap<>();
        for (ChatMessage m : existing) {
            String cid = extractClientId(m.getMetadataJson());
            byClientId.put(cid != null ? cid : m.getId(), m);
        }

        List<ChatMessage> saved = new ArrayList<>();
        for (Map<String, Object> msg : messages) {
            String role = (String) msg.getOrDefault("role", "user");
            String content = (String) msg.get("content");
            String metadataJson = toJson(msg.get("metadata"));
            String key = extractClientId(metadataJson);
            ChatMessage target = key != null ? byClientId.get(key) : null;
            if (target != null) {
                target.setRole(role);
                target.setContent(content);
                target.setMetadataJson(metadataJson);
                saved.add(messageRepository.save(target));
            } else {
                saved.add(messageRepository.save(ChatMessage.builder()
                        .sessionId(sessionId)
                        .role(role)
                        .content(content)
                        .metadataJson(metadataJson)
                        .build()));
            }
        }

        // 主值守会话超量自动归档（归档会话本身不再二次归档）
        if (session.getChatType() == ChatSession.ChatType.ontomind_dots_watch) {
            archiveOverflow(username, sessionId);
        }

        sessionRepository.findById(sessionId).ifPresent(sessionRepository::save);
        log.info("会话 {} 追加保存 {} 条", sessionId, saved.size());
        return saved;
    }

    @Override
    @Transactional
    public List<ChatMessage> syncMessages(String username, String sessionId, List<Map<String, Object>> messages) {
        // 内部回写：会话不存在或归属不符时静默跳过，避免 Agent 侧每轮都收到 404 噪音
        if (username == null || username.isBlank() || sessionId == null
                || messages == null || messages.isEmpty()) {
            return Collections.emptyList();
        }
        ChatSession session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null || !username.equals(session.getUsername())) {
            log.debug("内部回写跳过（会话不存在或归属不符）: session={}, user={}", sessionId, username);
            return Collections.emptyList();
        }
        return appendMessages(username, sessionId, messages);
    }

    /** 主值守会话消息数超过阈值时，把最旧的（超出最近 WATCH_KEEP_LIMIT 条的部分）按批拆成带时间戳的归档会话 */
    private void archiveOverflow(String username, String sessionId) {
        long total = messageRepository.countBySessionId(sessionId);
        if (total <= WATCH_ARCHIVE_THRESHOLD) {
            return;
        }
        List<ChatMessage> all = messageRepository.findAllBySessionIdAsc(sessionId);
        int overflow = all.size() - WATCH_KEEP_LIMIT;
        if (overflow <= 0) {
            return;
        }
        int batches = 0;
        for (int i = 0; i < overflow; i += WATCH_ARCHIVE_CHUNK) {
            List<ChatMessage> chunk = all.subList(i, Math.min(i + WATCH_ARCHIVE_CHUNK, overflow));
            ChatSession archive = ChatSession.builder()
                    .username(username)
                    .chatType(ChatSession.ChatType.ontomind_dots_watch_archive)
                    .title(buildArchiveTitle(chunk))
                    .configJson(buildArchiveConfig(chunk))
                    .build();
            ChatSession savedArchive = sessionRepository.save(archive);
            for (ChatMessage m : chunk) {
                messageRepository.save(ChatMessage.builder()
                        .sessionId(savedArchive.getId())
                        .role(m.getRole())
                        .content(m.getContent())
                        .metadataJson(m.getMetadataJson())
                        .build());
            }
            messageRepository.deleteByIdIn(chunk.stream().map(ChatMessage::getId).collect(Collectors.toList()));
            batches++;
        }
        log.info("会话 {} 归档 {} 条历史消息，拆成 {} 批", sessionId, overflow, batches);
    }

    private String buildArchiveTitle(List<ChatMessage> chunk) {
        DateTimeFormatter f = DateTimeFormatter.ofPattern("MM-dd HH:mm");
        LocalDateTime begin = chunk.get(0).getCreatedAt();
        LocalDateTime end = chunk.get(chunk.size() - 1).getCreatedAt();
        return "值守归档 " + (begin != null ? begin.format(f) : "?") + " ~ " + (end != null ? end.format(f) : "?");
    }

    private String buildArchiveConfig(List<ChatMessage> chunk) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("beginAt", chunk.get(0).getCreatedAt() != null ? chunk.get(0).getCreatedAt().toString() : null);
        cfg.put("endAt", chunk.get(chunk.size() - 1).getCreatedAt() != null ? chunk.get(chunk.size() - 1).getCreatedAt().toString() : null);
        cfg.put("count", chunk.size());
        return toJson(cfg);
    }

    private String extractClientId(String metadataJson) {
        if (metadataJson == null || metadataJson.isEmpty()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(metadataJson);
            JsonNode cid = node.get("clientId");
            return cid != null && !cid.isNull() ? cid.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public List<ChatMessage> getMessages(String username, String sessionId) {
        return getMessages(username, sessionId, null, null);
    }

    @Override
    public List<ChatMessage> getMessages(String username, String sessionId, Integer limit) {
        return getMessages(username, sessionId, limit, null);
    }

    @Override
    public List<ChatMessage> getMessages(String username, String sessionId, Integer limit, String beforeId) {
        getOwnedSession(username, sessionId);
        // 游标分页：beforeId 非空时取「早于该消息」的 N 条，供前端向上滚动渐进加载历史
        if (beforeId != null && !beforeId.isBlank()) {
            ChatMessage before = messageRepository.findById(beforeId).orElse(null);
            if (before != null && before.getCreatedAt() != null) {
                int n = (limit == null || limit <= 0) ? 50 : limit;
                List<ChatMessage> older = messageRepository.findOlderThan(
                        sessionId, before.getCreatedAt(), beforeId, PageRequest.of(0, n));
                Collections.reverse(older);
                return older;
            }
        }
        if (limit == null || limit <= 0) {
            return messageRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        }
        // 取最近 N 条（倒序查 N 条再翻回正序），避免把会话历史全量读出撑爆前端渲染
        List<ChatMessage> recent = messageRepository.findRecentBySessionId(sessionId, PageRequest.of(0, limit));
        Collections.reverse(recent);
        return recent;
    }

    private String toJson(Object obj) {
        if (obj == null) return null;
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            log.warn("序列化 metadata 失败: {}", e.getMessage());
            return null;
        }
    }

    @Override
    @Transactional
    public int cleanupExpiredSessions(LocalDateTime cutoff) {
        List<String> ids = sessionRepository.findIdsUpdatedBefore(cutoff);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (int i = 0; i < ids.size(); i += CLEANUP_BATCH_SIZE) {
            List<String> batch = ids.subList(i, Math.min(i + CLEANUP_BATCH_SIZE, ids.size()));
            messageRepository.deleteBySessionIdIn(batch);
            total += sessionRepository.deleteByIdIn(batch);
        }
        if (total > 0) {
            log.info("聊天会话自动清理完成: 删除 {} 个会话（cutoff={}）", total, cutoff);
        }
        return total;
    }

    @Override
    @Transactional
    public void clearMessages(String username, String sessionId) {
        getOwnedSession(username, sessionId);
        messageRepository.deleteBySessionId(sessionId);
        log.info("会话 {} 消息已清空（保留会话）", sessionId);
    }

    @Override
    @Transactional
    public void deleteMessage(String username, String sessionId, String messageId) {
        getOwnedSession(username, sessionId);
        ChatMessage message = messageRepository.findById(messageId)
                .orElseThrow(() -> new NotFoundException("消息", messageId));
        if (!sessionId.equals(message.getSessionId())) {
            throw new NotFoundException("消息", messageId);
        }
        messageRepository.delete(message);
        log.info("会话 {} 消息 {} 已删除", sessionId, messageId);
    }

    @Override
    @Transactional
    public void deleteMessages(String username, String sessionId, List<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return;
        }
        getOwnedSession(username, sessionId);
        // 只删除属于该会话的消息，防止跨会话删除
        List<String> ownedIds = messageRepository.findAllById(messageIds).stream()
                .filter(m -> sessionId.equals(m.getSessionId()))
                .map(ChatMessage::getId)
                .collect(Collectors.toList());
        if (ownedIds.isEmpty()) {
            return;
        }
        messageRepository.deleteByIdIn(ownedIds);
        log.info("会话 {} 批量删除 {} 条消息", sessionId, ownedIds.size());
    }

    @Override
    @Transactional
    public int cleanupExpiredMessages(ChatSession.ChatType chatType, LocalDateTime cutoff) {
        int deleted = messageRepository.deleteMessagesInSessionsOfTypeBefore(chatType, cutoff);
        if (deleted > 0) {
            log.info("聊天消息自动清理完成: 删除 {} 条（chatType={}, cutoff={}）", deleted, chatType, cutoff);
        }
        return deleted;
    }

    /** 校验会话归属当前用户；不存在或不属于当前用户时统一抛 NotFoundException（不泄露他人会话存在性） */
    private ChatSession getOwnedSession(String username, String id) {
        ChatSession session = sessionRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("会话", id));
        if (username == null || !username.equals(session.getUsername())) {
            throw new NotFoundException("会话", id);
        }
        return session;
    }
}
