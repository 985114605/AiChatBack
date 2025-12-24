package com.aichat.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "chat_session")
public class ChatSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * 会话类型：encyclopedia / code / vision / persona / game
     */
    @Column(nullable = false, length = 32)
    private String type;

    /**
     * 会话标题，用于左侧列表展示
     */
    @Column(nullable = false, length = 100)
    private String title;

    /**
     * 自定义人格 / 角色的系统提示词（仅 persona 类型会用到，其它类型可以为空）
     */
    @Lob
    @Column(name = "system_prompt", columnDefinition = "LONGTEXT")
    private String systemPrompt;

    /**
     * 游戏难度：simple / normal / hard / hell（仅 game 类型使用）
     */
    @Column(length = 16)
    private String gameDifficulty;

    /**
     * 游戏模式：哄哄模式（哄哄） / 追追模式（追追）（仅 game 类型使用）
     */
    @Column(length = 16)
    private String gameMode;

    /**
     * 游戏对象：男友 / 女友（仅 game 类型使用）
     */
    @Column(length = 16)
    private String gameTarget;

    /**
     * 游戏情境（仅 game 类型使用）
     */
    @Lob
    @Column(name = "game_scenario", columnDefinition = "LONGTEXT")
    private String gameScenario;

    /**
     * 好感度（哄哄模式）或愤怒值（追追模式），范围 0-100（仅 game 类型使用）
     */
    @Column(name = "game_value")
    private Integer gameValue;

    /**
     * 游戏状态：playing / victory / failed（仅 game 类型使用）
     */
    @Column(length = 16)
    private String gameStatus;

    /**
     * 是否已触发胜利提示（仅 game 类型使用）
     */
    @Column(name = "victory_notified")
    private Boolean victoryNotified;

    /**
     * 用户ID，用于数据隔离
     */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @CreationTimestamp
    @Column(name = "create_time", updatable = false)
    private LocalDateTime createTime;

    @UpdateTimestamp
    @Column(name = "update_time")
    private LocalDateTime updateTime;

    /**
     * 逻辑删除标记：0-未删除，1-已删除
     */
    @Column(name = "is_delete", nullable = false)
    private Integer isDelete = 0;
}


