package com.ontomind.chat.service;

import com.ontomind.chat.model.ChatSession;
import com.ontomind.chat.model.ChatMessage;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public interface ChatSessionService {

    List<ChatSession> listSessions(String username, ChatSession.ChatType chatType);

    ChatSession getSessionWithMessages(String username, String id);

    ChatSession createSession(String username, ChatSession.ChatType chatType, String title, String configJson);

    ChatSession updateSession(String username, String id, String title, String configJson);

    void deleteSession(String username, String id);

    /**
     * 尽力删除会话：会话不存在或不属于该用户时静默跳过，不抛异常。
     * 供日程任务删除级联清理输出会话使用——会话可能已被清理调度器删除（sessionId 悬挂），
     * 此时 {@link #deleteSession} 抛 NotFoundException 会毒化外层删除事务（rollback-only），
     * 导致任务删除被静默回滚。
     */
    void deleteSessionIfPresent(String username, String id);

    /** 批量删除当前用户名下的会话及其全部消息（按用户名隔离，防止跨用户删除） */
    void deleteSessions(String username, List<String> ids);

    List<ChatMessage> saveMessages(String username, String sessionId, List<Map<String, Object>> messages);

    /** 追加/幂等保存消息（按 metadata.clientId upsert）；主值守会话（ontomind_dots_watch）消息超量时自动归档历史 */
    List<ChatMessage> appendMessages(String username, String sessionId, List<Map<String, Object>> messages);

    /**
     * Agent 侧回合结束后回写消息（内部服务专用）。
     * 会话不存在或不属于该用户时静默跳过（返回空列表），供对外 API 调用方按 chat-session id 聊天的场景落库。
     */
    List<ChatMessage> syncMessages(String username, String sessionId, List<Map<String, Object>> messages);

    /** 读取会话全部消息（先校验会话归属当前用户，防止跨用户读取） */
    List<ChatMessage> getMessages(String username, String sessionId);

    /** 读取会话最近 N 条消息（升序返回）；limit 为空时退化为读取全部。用于值守会话历史截断，避免全量拉取撑爆前端 */
    List<ChatMessage> getMessages(String username, String sessionId, Integer limit);

    /** 游标分页读取：beforeId 非空时取「早于该消息」的 N 条（升序返回），供前端向上滚动渐进加载历史 */
    List<ChatMessage> getMessages(String username, String sessionId, Integer limit, String beforeId);

    /** 自动清理：删除 updatedAt 早于 cutoff 的会话及其全部消息，返回删除的会话数 */
    int cleanupExpiredSessions(LocalDateTime cutoff);

    /** 清空会话全部消息但保留会话本身（日程输出窗口「清空历史」用） */
    void clearMessages(String username, String sessionId);

    /** 删除会话内指定消息（校验归属；日程输出窗口逐条删除用） */
    void deleteMessage(String username, String sessionId, String messageId);

    /** 批量删除会话内指定消息（校验归属；日程输出窗口多选删除用） */
    void deleteMessages(String username, String sessionId, List<String> messageIds);

    /** 清理指定 chat 类型会话中 createdAt 早于 cutoff 的消息，返回删除条数（日程输出历史按消息级保留） */
    int cleanupExpiredMessages(ChatSession.ChatType chatType, LocalDateTime cutoff);
}
