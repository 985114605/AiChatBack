package com.aichat.repository;

import com.aichat.entity.ChatMessage;
import com.aichat.entity.ChatSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChatMessageRepository extends JpaRepository<ChatMessage, Long> {

    List<ChatMessage> findBySessionAndIsDeleteOrderByCreateTimeAsc(ChatSession session, Integer isDelete);

    List<ChatMessage> findBySessionIdAndSessionUserIdAndIsDeleteOrderByCreateTimeAsc(Long sessionId, Long userId, Integer isDelete);
}


