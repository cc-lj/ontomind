package com.ontomind.chat.repository;

import com.ontomind.chat.model.ChatSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface ChatSessionRepository extends JpaRepository<ChatSession, String> {

    List<ChatSession> findByUsernameAndChatTypeOrderByUpdatedAtDesc(String username, ChatSession.ChatType chatType);

    /** 查询 updatedAt 早于 cutoff 的会话 id（供自动清理任务批量删除消息+会话用） */
    @Query("SELECT s.id FROM ChatSession s WHERE s.updatedAt < :cutoff")
    List<String> findIdsUpdatedBefore(@Param("cutoff") LocalDateTime cutoff);

    /** 批量删除指定 id 的会话（自动清理任务用） */
    @Modifying
    @Query("DELETE FROM ChatSession s WHERE s.id IN :ids")
    int deleteByIdIn(@Param("ids") List<String> ids);
}
