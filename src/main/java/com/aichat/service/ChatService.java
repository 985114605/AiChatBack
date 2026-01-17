package com.aichat.service;

import com.aichat.dto.ChatDtos;
import com.aichat.entity.ChatMessage;
import com.aichat.entity.ChatSession;

import java.util.List;

public interface ChatService {

    ChatSession createSession(ChatDtos.CreateSessionRequest request, Long userId);

    List<ChatSession> listSessionsByType(String type, Long userId);

    List<ChatMessage> listMessages(Long sessionId, Long userId);

    ChatDtos.ChatResponse chat(ChatDtos.ChatRequest request, Long userId);

    /**
     * 游戏会话创建后，让AI先发第一条消息
     */
    ChatDtos.ChatResponse initGameFirstMessage(Long sessionId, Long userId);

    /**
     * 自定义人格会话创建后，让AI先发第一条消息（自我介绍）
     */
    ChatDtos.ChatResponse initPersonaFirstMessage(Long sessionId, Long userId);

    /**
     * 重命名会话标题
     */
    void renameSession(Long sessionId, Long userId, String newTitle);

    /**
     * 逻辑删除会话
     */
    void deleteSession(Long sessionId, Long userId);

    /**
     * 保存临时消息到Redis（用户发送消息但AI还未回复时）
     */
    void saveTempMessage(Long sessionId, Long userId, ChatMessage tempMessage);

    /**
     * 获取临时消息（用于切换会话后恢复显示）
     */
    List<ChatMessage> getTempMessages(Long sessionId, Long userId);

    /**
     * 删除临时消息（AI回复完成后调用）
     */
    void deleteTempMessages(Long sessionId, Long userId);
}


