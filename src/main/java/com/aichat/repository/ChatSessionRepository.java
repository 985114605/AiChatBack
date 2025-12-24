package com.aichat.repository;

import com.aichat.entity.ChatSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChatSessionRepository extends JpaRepository<ChatSession, Long> {

    List<ChatSession> findByTypeAndIsDeleteOrderByUpdateTimeDesc(String type, Integer isDelete);

    List<ChatSession> findByUserIdAndTypeAndIsDeleteOrderByUpdateTimeDesc(Long userId, String type, Integer isDelete);

    java.util.Optional<ChatSession> findByIdAndUserIdAndIsDelete(Long id, Long userId, Integer isDelete);
}


