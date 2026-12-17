package com.ontomind.chat.repository;

import com.ontomind.chat.model.ChatMessage;
import com.ontomind.chat.model.ChatSession;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface ChatMessageRepository extends JpaRepository<ChatMessage, String> {

    List<ChatMessage> findBySessionIdOrderByCreatedAtAsc(String sessionId);

    /** 某会话的消息总数（主值守会话归档阈值判断用） */
    long countBySessionId(String sessionId);

    /** 某会话全部消息，按创建时间 + id 升序（归档时确定「最旧的消息」边界） */
    @Query("SELECT m FROM ChatMessage m WHERE m.sessionId = :sessionId ORDER BY m.createdAt ASC, m.id ASC")
    List<ChatMessage> findAllBySessionIdAsc(@Param("sessionId") String sessionId);

    /** 按消息 id 批量删除（主值守会话归档时移除已归档的历史消息；flush 保证先落库再删，避免并发下 stale state） */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM ChatMessage m WHERE m.id IN :ids")
    int deleteByIdIn(@Param("ids") List<String> ids);

    /** 游标分页：取「早于 beforeAt/beforeId」的最近 N 条（倒序），供前端向上滚动渐进加载历史 */
    @Query("SELECT m FROM ChatMessage m WHERE m.sessionId = :sessionId "
            + "AND (m.createdAt < :beforeAt OR (m.createdAt = :beforeAt AND m.id < :beforeId)) "
            + "ORDER BY m.createdAt DESC, m.id DESC")
    List<ChatMessage> findOlderThan(@Param("sessionId") String sessionId,
            @Param("beforeAt") LocalDateTime beforeAt, @Param("beforeId") String beforeId, Pageable pageable);

    /** 按时间倒序取最近 N 条消息（配合 Pageable 限制条数，用于值守会话历史截断，避免全量拉取撑爆前端） */
    @Query("SELECT m FROM ChatMessage m WHERE m.sessionId = :sessionId ORDER BY m.createdAt DESC, m.id DESC")
    List<ChatMessage> findRecentBySessionId(@Param("sessionId") String sessionId, Pageable pageable);

    /**
     * 批量删除某会话的全部消息。用单条 DELETE 而非派生删除，避免「先加载实体再逐条删」
     * 在并发落库时抛 StaleObjectStateException / ObjectOptimisticLockingFailureException。
     */
    @Modifying
    @Query("DELETE FROM ChatMessage m WHERE m.sessionId = :sessionId")
    void deleteBySessionId(@Param("sessionId") String sessionId);

    /** 批量删除一组会话的消息（自动清理任务用） */
    @Modifying
    @Query("DELETE FROM ChatMessage m WHERE m.sessionId IN :sessionIds")
    int deleteBySessionIdIn(@Param("sessionIds") List<String> sessionIds);

    /** 删除指定 chat 类型会话中 createdAt 早于 cutoff 的消息（日程输出历史按消息级保留清理用） */
    @Modifying
    @Query("DELETE FROM ChatMessage m WHERE m.sessionId IN "
            + "(SELECT s.id FROM ChatSession s WHERE s.chatType = :chatType) "
            + "AND m.createdAt < :cutoff")
    int deleteMessagesInSessionsOfTypeBefore(@Param("chatType") ChatSession.ChatType chatType,
            @Param("cutoff") LocalDateTime cutoff);
}
