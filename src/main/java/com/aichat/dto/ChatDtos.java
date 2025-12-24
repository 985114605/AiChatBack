package com.aichat.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

public class ChatDtos {

    @Data
    public static class CreateSessionRequest {
        /**
         * 会话类型：encyclopedia / code / vision / persona / game
         */
        private String type;
        /**
         * 自定义标题，可选；为空时后端会根据类型给一个默认标题
         */
        private String title;
        /**
         * 自定义人格提示词（仅 persona 使用）
         */
        private String systemPrompt;
        /**
         * 游戏难度：simple / normal / hard / hell（仅 game 使用）
         */
        private String gameDifficulty;
        /**
         * 游戏模式：哄哄模式（哄哄） / 追追模式（追追）（仅 game 使用）
         */
        private String gameMode;
        /**
         * 游戏对象：男友 / 女友（仅 game 使用）
         */
        private String gameTarget;
        /**
         * 游戏情境（仅 game 使用）
         */
        private String gameScenario;
    }

    @Data
    public static class SessionSummary {
        private Long id;
        private String type;
        private String title;
        /**
         * persona 会话的人格设定提示词（用于前端判断是否已配置人格）
         */
        private String systemPrompt;
        /**
         * 游戏相关字段（仅 game 类型使用）
         */
        private String gameDifficulty;
        private String gameMode;
        private String gameTarget;
        private String gameScenario;
        private Integer gameValue;
        private String gameStatus;
        private Boolean victoryNotified;
        private LocalDateTime createTime;
        private LocalDateTime updateTime;
    }

    @Data
    public static class ChatMessageDto {
        private Long id;
        private String role;
        private String content;
        private String imageUrls;
        private LocalDateTime createTime;
    }

    @Data
    public static class ChatRequest {
        private Long sessionId;
        private String type;
        private String content;
        private List<String> imageUrls;
        private String systemPrompt;
    }

    @Data
    public static class ChatResponse {
        private Long sessionId;
        private String answer;
        private List<ChatMessageDto> messages;
        /**
         * 更新后的会话标题（如果生成了总结概括）
         */
        private String sessionTitle;
        /**
         * 游戏相关响应（仅 game 类型使用）
         */
        private Integer gameValue;
        private String gameStatus;
        private Integer valueChange;
    }
}


