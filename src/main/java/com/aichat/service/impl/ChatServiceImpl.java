package com.aichat.service.impl;

import com.aichat.dto.ChatDtos;
import com.aichat.entity.ChatMessage;
import com.aichat.entity.ChatSession;
import com.aichat.repository.ChatMessageRepository;
import com.aichat.repository.ChatSessionRepository;
import com.aichat.service.ChatService;
import com.aichat.service.KnowledgeBaseService;
import com.aichat.service.EmotionKnowledgeBaseService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestTemplate;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.HashSet;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {

    private static final Logger logger = LoggerFactory.getLogger(ChatServiceImpl.class);

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final KnowledgeBaseService knowledgeBaseService;
    private final EmotionKnowledgeBaseService emotionKnowledgeBaseService;
    private final ChatModel chatModel;
    private final RedisTemplate<String, Object> redisTemplate;

    @Value("${spring.ai.openai.api-key}")
    private String apiKey;

    @Value("${spring.ai.openai.base-url}")
    private String baseUrl;

    @Value("${spring.ai.openai.chat.options.model}")
    private String model;

    /**
     * 视觉模型（未单独配置时默认等于通用模型）
     */
    @Value("${spring.ai.openai.chat.options.vision-model:${spring.ai.openai.chat.options.model}}")
    private String visionModel;

    private final RestTemplate restTemplate = new RestTemplate();

    /**
     * Redis缓存key前缀
     */
    private static final String REDIS_KEY_PREFIX = "chat:messages:";
    
    /**
     * Redis临时消息key前缀（用于AI回复中的临时消息）
     */
    private static final String REDIS_TEMP_KEY_PREFIX = "chat:temp:messages:";
    
    /**
     * Redis缓存过期时间：1天
     */
    private static final long REDIS_EXPIRE_DAYS = 1;
    
    /**
     * Redis临时消息过期时间：30分钟（AI回复超时时间）
     */
    private static final long REDIS_TEMP_EXPIRE_MINUTES = 30;

    /**
     * 生成Redis缓存key
     */
    private String getRedisKey(Long userId, Long sessionId) {
        return REDIS_KEY_PREFIX + userId + ":" + sessionId;
    }

    /**
     * 生成Redis临时消息key
     */
    private String getTempRedisKey(Long userId, Long sessionId) {
        return REDIS_TEMP_KEY_PREFIX + userId + ":" + sessionId;
    }

    /**
     * 更新Redis缓存中的消息列表
     * @param userId 用户ID
     * @param session 会话对象（已包含ID）
     */
    private void updateRedisCache(Long userId, ChatSession session) {
        if (session == null) {
            return;
        }
        try {
            List<ChatMessage> messages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
            String redisKey = getRedisKey(userId, session.getId());
            if (messages != null && !messages.isEmpty()) {
                // 为了避免序列化session对象，创建一个副本并清空session引用
                // 注意：这里只清空session引用，不影响原始对象
                List<ChatMessage> messagesForCache = new ArrayList<>();
                for (ChatMessage msg : messages) {
                    ChatMessage cacheMsg = new ChatMessage();
                    cacheMsg.setId(msg.getId());
                    cacheMsg.setRole(msg.getRole());
                    cacheMsg.setContent(msg.getContent());
                    cacheMsg.setImageUrls(msg.getImageUrls());
                    cacheMsg.setCreateTime(msg.getCreateTime());
                    cacheMsg.setIsDelete(msg.getIsDelete());
                    // 不设置session，避免序列化整个session对象
                    messagesForCache.add(cacheMsg);
                }
                redisTemplate.opsForValue().set(redisKey, messagesForCache, REDIS_EXPIRE_DAYS, TimeUnit.DAYS);
                logger.info("【Redis缓存更新成功】Key: {}, 用户ID: {}, 会话ID: {}, 消息数: {}, 过期时间: {}天", 
                    redisKey, userId, session.getId(), messages.size(), REDIS_EXPIRE_DAYS);
            } else {
                // 如果消息列表为空，也缓存空列表
                redisTemplate.opsForValue().set(redisKey, new ArrayList<>(), REDIS_EXPIRE_DAYS, TimeUnit.DAYS);
                logger.debug("【Redis缓存更新】Key: {}, 消息列表为空，缓存空列表", redisKey);
            }
        } catch (Exception e) {
            logger.error("【Redis缓存更新失败】用户ID: {}, 会话ID: {}, 错误: {}", userId, session.getId(), e.getMessage(), e);
        }
    }

    @Override
    @Transactional
    public ChatSession createSession(ChatDtos.CreateSessionRequest request, Long userId) {
        ChatSession session = new ChatSession();
        String type = normalizeType(request.getType());
        session.setType(type);
        session.setUserId(userId); // 设置用户ID

        String title = StringUtils.hasText(request.getTitle())
                ? request.getTitle()
                : defaultTitle(type);
        session.setTitle(title);

        if ("persona".equals(type)) {
            session.setSystemPrompt(request.getSystemPrompt());
        } else if ("game".equals(type)) {
            // 游戏类型：设置游戏相关字段
            session.setGameDifficulty(request.getGameDifficulty());
            session.setGameMode(request.getGameMode());
            session.setGameTarget(request.getGameTarget());
            session.setGameScenario(request.getGameScenario());
            // 初始化游戏值：追追模式从10开始（好感度），哄哄模式从90开始（愤怒值）
            if ("追追".equals(request.getGameMode())) {
                session.setGameValue(10); // 追追模式：好感度从10开始
            } else if ("哄哄".equals(request.getGameMode())) {
                session.setGameValue(90); // 哄哄模式：愤怒值从90开始
            }
            session.setGameStatus("playing");
            session.setVictoryNotified(false);
        }
        ChatSession savedSession = sessionRepository.save(session);
        logger.info("【创建会话-服务层】用户ID: {}, 会话ID: {}, 类型: {}, 标题: {}", 
                userId, savedSession.getId(), savedSession.getType(), savedSession.getTitle());
        return savedSession;
    }

    @Override
    public List<ChatSession> listSessionsByType(String type, Long userId) {
        return sessionRepository.findByUserIdAndTypeAndIsDeleteOrderByUpdateTimeDesc(userId, normalizeType(type), 0);
    }

    @Override
    public List<ChatMessage> listMessages(Long sessionId, Long userId) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(sessionId, userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));
        
        // 先从Redis缓存中查询
        String redisKey = getRedisKey(userId, sessionId);
        logger.debug("【Redis查询】Key: {}, 数据库: 2", redisKey);
        try {
            @SuppressWarnings("unchecked")
            List<ChatMessage> cachedMessages = (List<ChatMessage>) redisTemplate.opsForValue().get(redisKey);
            if (cachedMessages != null && !cachedMessages.isEmpty()) {
                logger.info("【Redis缓存命中】Key: {}, 用户ID: {}, 会话ID: {}, 缓存消息数: {}", redisKey, userId, sessionId, cachedMessages.size());
                // 恢复session引用（因为缓存时没有保存session对象）
                for (ChatMessage msg : cachedMessages) {
                    msg.setSession(session);
                }
                // 更新过期时间
                redisTemplate.expire(redisKey, REDIS_EXPIRE_DAYS, TimeUnit.DAYS);
                // 合并临时消息（如果存在）
                List<ChatMessage> tempMessages = getTempMessages(sessionId, userId);
                if (tempMessages != null && !tempMessages.isEmpty()) {
                    // 恢复session引用
                    for (ChatMessage tempMsg : tempMessages) {
                        tempMsg.setSession(session);
                    }
                    // 合并临时消息到正式消息列表
                    // 先检查是否有重复（避免临时消息和缓存消息重复）
                    List<ChatMessage> mergedMessages = new ArrayList<>(cachedMessages);
                    Set<String> addedTempMsgKeys = new HashSet<>();
                    
                    for (ChatMessage tempMsg : tempMessages) {
                        // 生成临时消息的唯一标识（用于去重）
                        String tempMsgKey = tempMsg.getRole() + ":" + 
                            (tempMsg.getContent() != null ? tempMsg.getContent() : "empty") + ":" +
                            (tempMsg.getCreateTime() != null ? tempMsg.getCreateTime().toString() : "");
                        
                        // 检查是否已经添加过相同的临时消息
                        if (addedTempMsgKeys.contains(tempMsgKey)) {
                            logger.debug("【跳过重复的临时消息】用户ID: {}, 会话ID: {}, Key: {}", userId, sessionId, tempMsgKey);
                            continue;
                        }
                        
                        // 检查临时消息是否已经存在于缓存消息中
                        boolean exists = false;
                        for (ChatMessage msg : cachedMessages) {
                            // 对于用户消息，检查内容是否相同
                            if (tempMsg.getRole().equals("user") && msg.getRole().equals("user") &&
                                tempMsg.getContent() != null && msg.getContent() != null &&
                                tempMsg.getContent().equals(msg.getContent()) &&
                                tempMsg.getCreateTime() != null && msg.getCreateTime() != null &&
                                Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                         msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 10) {
                                exists = true;
                                logger.debug("【检测到重复用户消息】用户ID: {}, 会话ID: {}, Content: {}", 
                                    userId, sessionId, tempMsg.getContent());
                                break;
                            }
                            // 对于AI消息，如果临时消息是占位消息（content为空），且缓存消息有内容，跳过
                            if (tempMsg.getRole().equals("assistant") && msg.getRole().equals("assistant") &&
                                (tempMsg.getContent() == null || tempMsg.getContent().trim().isEmpty()) &&
                                msg.getContent() != null && !msg.getContent().trim().isEmpty() &&
                                tempMsg.getCreateTime() != null && msg.getCreateTime() != null &&
                                msg.getCreateTime().isAfter(tempMsg.getCreateTime()) &&
                                Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                         msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 300) {
                                exists = true;
                                logger.debug("【检测到AI已回复，跳过占位消息】用户ID: {}, 会话ID: {}", userId, sessionId);
                                break;
                            }
                        }
                        if (!exists) {
                            // 如果是AI占位消息（content为空），检查是否需要添加
                            if (tempMsg.getRole().equals("assistant") && 
                                (tempMsg.getContent() == null || tempMsg.getContent().trim().isEmpty())) {
                                // 检查是否有对应的AI回复
                                boolean hasAiReply = false;
                                for (ChatMessage msg : cachedMessages) {
                                    if (msg.getRole().equals("assistant") && 
                                        msg.getContent() != null && !msg.getContent().trim().isEmpty() &&
                                        tempMsg.getCreateTime() != null && msg.getCreateTime() != null &&
                                        msg.getCreateTime().isAfter(tempMsg.getCreateTime()) &&
                                        Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                                 msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 300) {
                                        hasAiReply = true;
                                        break;
                                    }
                                }
                                if (hasAiReply) {
                                    logger.debug("【跳过AI占位消息】找到对应的AI回复");
                                    continue;
                                }
                                // 如果没有找到对应的AI回复，直接添加AI占位消息（简化逻辑，确保占位消息能显示）
                                // 关键修复：只要没有找到对应的AI回复，就应该添加占位消息，不需要复杂的检查
                                mergedMessages.add(tempMsg);
                                addedTempMsgKeys.add(tempMsgKey);
                                logger.info("【添加AI占位消息】未找到对应的AI回复，直接添加，用户ID: {}, 会话ID: {}, 占位消息时间: {}", 
                                    userId, sessionId, tempMsg.getCreateTime());
                            } else {
                                // 非AI占位消息，直接添加
                                mergedMessages.add(tempMsg);
                                addedTempMsgKeys.add(tempMsgKey);
                            }
                        }
                    }
                    // 按时间排序
                    mergedMessages.sort((a, b) -> {
                        if (a.getCreateTime() == null || b.getCreateTime() == null) {
                            return 0;
                        }
                        return a.getCreateTime().compareTo(b.getCreateTime());
                    });
                    logger.info("【Redis缓存+临时消息合并完成】用户ID: {}, 会话ID: {}, 缓存消息数: {}, 临时消息数: {}, 合并后消息数: {}", 
                        userId, sessionId, cachedMessages.size(), tempMessages.size(), mergedMessages.size());
                    return mergedMessages;
                }
                return cachedMessages;
            } else {
                logger.debug("【Redis缓存未命中】Key: {}, 缓存为空或不存在", redisKey);
            }
        } catch (Exception e) {
            logger.error("【Redis缓存查询失败】Key: {}, 用户ID: {}, 会话ID: {}, 错误: {}", redisKey, userId, sessionId, e.getMessage(), e);
        }
        
        // Redis中没有，从MySQL查询
        List<ChatMessage> messages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        
        // 将查询结果存入Redis缓存
        if (messages != null && !messages.isEmpty()) {
            try {
                // 为了避免序列化session对象，创建一个副本并清空session引用
                List<ChatMessage> messagesForCache = new ArrayList<>();
                for (ChatMessage msg : messages) {
                    ChatMessage cacheMsg = new ChatMessage();
                    cacheMsg.setId(msg.getId());
                    cacheMsg.setRole(msg.getRole());
                    cacheMsg.setContent(msg.getContent());
                    cacheMsg.setImageUrls(msg.getImageUrls());
                    cacheMsg.setCreateTime(msg.getCreateTime());
                    cacheMsg.setIsDelete(msg.getIsDelete());
                    // 不设置session，避免序列化整个session对象
                    messagesForCache.add(cacheMsg);
                }
                redisTemplate.opsForValue().set(redisKey, messagesForCache, REDIS_EXPIRE_DAYS, TimeUnit.DAYS);
                logger.info("【Redis缓存写入成功】Key: {}, 用户ID: {}, 会话ID: {}, 消息数: {}, 过期时间: {}天", 
                    redisKey, userId, sessionId, messages.size(), REDIS_EXPIRE_DAYS);
            } catch (Exception e) {
                logger.error("【Redis缓存写入失败】Key: {}, 用户ID: {}, 会话ID: {}, 错误: {}", 
                    redisKey, userId, sessionId, e.getMessage(), e);
            }
        } else {
            logger.debug("【Redis缓存跳过】Key: {}, 消息列表为空，不进行缓存", redisKey);
        }
        
        // 合并临时消息（如果存在）
        List<ChatMessage> tempMessages = getTempMessages(sessionId, userId);
        if (tempMessages != null && !tempMessages.isEmpty()) {
            logger.info("【合并临时消息】用户ID: {}, 会话ID: {}, 正式消息数: {}, 临时消息数: {}", 
                userId, sessionId, messages.size(), tempMessages.size());
            // 恢复session引用
            for (ChatMessage tempMsg : tempMessages) {
                tempMsg.setSession(session);
                logger.debug("【临时消息详情】ID: {}, Role: {}, Content长度: {}", 
                    tempMsg.getId(), tempMsg.getRole(), tempMsg.getContent() != null ? tempMsg.getContent().length() : 0);
            }
            // 合并临时消息到正式消息列表
            // 先检查是否有重复（避免临时消息和正式消息重复）
            List<ChatMessage> mergedMessages = new ArrayList<>(messages);
            // 用于跟踪已添加的临时消息，避免重复添加
            Set<String> addedTempMsgKeys = new HashSet<>();
            
            for (ChatMessage tempMsg : tempMessages) {
                // 生成临时消息的唯一标识（用于去重）
                String tempMsgKey = tempMsg.getRole() + ":" + 
                    (tempMsg.getContent() != null ? tempMsg.getContent() : "empty") + ":" +
                    (tempMsg.getCreateTime() != null ? tempMsg.getCreateTime().toString() : "");
                
                // 检查是否已经添加过相同的临时消息
                if (addedTempMsgKeys.contains(tempMsgKey)) {
                    logger.debug("【跳过重复的临时消息】用户ID: {}, 会话ID: {}, Key: {}", userId, sessionId, tempMsgKey);
                    continue;
                }
                // 检查临时消息是否已经存在于正式消息中（通过内容、时间和ID判断）
                boolean exists = false;
                for (ChatMessage msg : messages) {
                    // 对于用户消息，严格检查内容是否相同（放宽时间窗口到30秒，确保能匹配到）
                    if (tempMsg.getRole().equals("user") && msg.getRole().equals("user") &&
                        tempMsg.getContent() != null && msg.getContent() != null &&
                        tempMsg.getContent().equals(msg.getContent()) &&
                        tempMsg.getCreateTime() != null && msg.getCreateTime() != null) {
                        long timeDiff = Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                                 msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC));
                        if (timeDiff < 30) { // 放宽到30秒，确保能匹配到已保存的用户消息
                            exists = true;
                            logger.info("【检测到重复用户消息，跳过】用户ID: {}, 会话ID: {}, Content: {}, 时间差: {}秒", 
                                userId, sessionId, tempMsg.getContent(), timeDiff);
                            break;
                        }
                    }
                    // 对于AI消息，如果临时消息是占位消息（content为空），且正式消息有内容，跳过
                    if (tempMsg.getRole().equals("assistant") && msg.getRole().equals("assistant") &&
                        (tempMsg.getContent() == null || tempMsg.getContent().trim().isEmpty()) &&
                        msg.getContent() != null && !msg.getContent().trim().isEmpty() &&
                        tempMsg.getCreateTime() != null && msg.getCreateTime() != null &&
                        // 如果正式消息的时间在临时消息之后，说明AI已经回复
                        msg.getCreateTime().isAfter(tempMsg.getCreateTime()) &&
                        Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                 msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 300) { // 5分钟内
                        exists = true;
                        logger.info("【检测到AI已回复，跳过占位消息】用户ID: {}, 会话ID: {}", userId, sessionId);
                        break;
                    }
                }
                // 如果临时消息是AI占位消息（content为空），检查是否需要合并
                if (!exists) {
                    // 如果是AI占位消息（content为空），需要检查是否有对应的AI回复
                    if (tempMsg.getRole().equals("assistant") && 
                        (tempMsg.getContent() == null || tempMsg.getContent().trim().isEmpty())) {
                        // 检查是否有对应的AI回复（在临时消息之后，且时间在5分钟内）
                        boolean hasAiReply = false;
                        for (ChatMessage msg : messages) {
                            if (msg.getRole().equals("assistant") && 
                                msg.getContent() != null && !msg.getContent().trim().isEmpty() &&
                                tempMsg.getCreateTime() != null && msg.getCreateTime() != null &&
                                msg.getCreateTime().isAfter(tempMsg.getCreateTime()) &&
                                Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                         msg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 300) {
                                hasAiReply = true;
                                logger.debug("【跳过AI占位消息】找到对应的AI回复，不添加占位消息");
                                break;
                            }
                        }
                        if (hasAiReply) {
                            continue;
                        }
                        // 如果没有找到对应的AI回复，直接添加AI占位消息（简化逻辑，确保占位消息能显示）
                        // 关键修复：只要没有找到对应的AI回复，就应该添加占位消息，不需要复杂的检查
                        mergedMessages.add(tempMsg);
                        addedTempMsgKeys.add(tempMsgKey);
                        logger.info("【添加AI占位消息】未找到对应的AI回复，直接添加，用户ID: {}, 会话ID: {}, 占位消息时间: {}", 
                            userId, sessionId, tempMsg.getCreateTime());
                    } else {
                        // 非AI占位消息，直接添加
                        mergedMessages.add(tempMsg);
                        addedTempMsgKeys.add(tempMsgKey);
                    }
                }
            }
            // 按时间排序（确保消息按时间顺序显示）
            mergedMessages.sort((a, b) -> {
                if (a.getCreateTime() == null && b.getCreateTime() == null) {
                    return 0;
                }
                if (a.getCreateTime() == null) {
                    return -1; // null时间排在前面
                }
                if (b.getCreateTime() == null) {
                    return 1; // null时间排在后面
                }
                int compare = a.getCreateTime().compareTo(b.getCreateTime());
                // 如果时间相同，按ID排序（确保顺序稳定）
                if (compare == 0 && a.getId() != null && b.getId() != null) {
                    return a.getId().compareTo(b.getId());
                }
                return compare;
            });
            logger.info("【合并临时消息完成】用户ID: {}, 会话ID: {}, 正式消息数: {}, 临时消息数: {}, 合并后消息数: {}", 
                userId, sessionId, messages.size(), tempMessages.size(), mergedMessages.size());
            // 打印最后几条消息的时间，用于调试
            if (mergedMessages.size() > 0) {
                int start = Math.max(0, mergedMessages.size() - 3);
                for (int i = start; i < mergedMessages.size(); i++) {
                    ChatMessage msg = mergedMessages.get(i);
                    logger.debug("【消息{}】Role: {}, Content长度: {}, Time: {}", 
                        i, msg.getRole(), msg.getContent() != null ? msg.getContent().length() : 0, msg.getCreateTime());
                }
            }
            return mergedMessages;
        }
        
        return messages;
    }

    @Override
    @Transactional
    public ChatDtos.ChatResponse chat(ChatDtos.ChatRequest request, Long userId) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(request.getSessionId(), userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));

        String type = normalizeType(request.getType() != null ? request.getType() : session.getType());
        String userContent = request.getContent();
        if (!StringUtils.hasText(userContent) && CollectionUtils.isEmpty(request.getImageUrls())) {
            throw new IllegalArgumentException("消息内容不能为空");
        }

        // 将图片信息整理成适合大模型理解的提示词（图片分析会额外调用视觉模型）
        String finalUserContent = buildUserContentWithImages(userContent, request.getImageUrls(), type);

        // 调用大模型
        List<ChatMessage> history = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        
        // 代码大师模块：不再使用知识库，已移除Python.pdf相关代码
        String knowledgeBaseContext = "";
        boolean isAskingAboutKB = false;
        
        // 检查用户是否询问开发者信息（仅对百科全书、代码大师、图片分析三个模块）
        boolean isAskingAboutDeveloper = false;
        if ("encyclopedia".equals(type) || "code".equals(type) || "vision".equals(type)) {
            isAskingAboutDeveloper = isAskingAboutDeveloper(userContent);
        }
        
        String systemPrompt = buildSystemPrompt(type, session.getSystemPrompt(), session, 
            knowledgeBaseContext, isAskingAboutKB, isAskingAboutDeveloper);
        
        // 游戏模式：检查是否需要AI主动表白或处理用户表白
        if ("game".equals(type) && "playing".equals(session.getGameStatus())) {
            Integer currentValue = session.getGameValue() != null ? session.getGameValue() : 10;
            String mode = session.getGameMode();
            String target = session.getGameTarget();
            
            // 根据游戏对象推断AI性别：男友 -> 男生；女友 -> 女生
            boolean isFemale = false;
            if (target != null) {
                if (target.contains("女")) {
                    isFemale = true;
                } else if (target.contains("男")) {
                    isFemale = false;
                }
            }
            
            // 追追模式：处理表白逻辑
            if ("追追".equals(mode)) {
                // 检查用户是否表白过
                boolean userHasConfessed = checkUserConfession(history);
                
                // 如果好感度100且用户没表白过，告诉AI要主动表白
                if (currentValue >= 100 && !userHasConfessed) {
                    systemPrompt += "\n\n【重要：主动表白】你的好感度已经达到100，且用户从未向你表白过。你要主动向用户表白，表达你的爱意。表白要很甜很甜，充满真诚和深情。" +
                        "\n【必须包含的字眼】你的表白中必须包含'在一起'和'喜欢你'这样的字眼，例如：'我们在一起吧'、'我喜欢你，我们在一起好吗'等。这是必须的，不能省略。";
                }
                // 如果好感度100且用户已经表白过，AI要表达做男女朋友的开心
                else if (currentValue >= 100 && userHasConfessed) {
                    String genderPhrase = isFemale ? "做你的女朋友很开心" : "做你的男朋友很开心";
                    systemPrompt += "\n\n【重要：表达在一起的幸福】你的好感度已经达到100，且用户之前已经向你表白过了。现在你要表达你们在一起的幸福和开心。" +
                        "\n【必须包含的字眼】你的回复中必须包含'" + genderPhrase + "'这样的字眼，例如：'" + genderPhrase + "'、'能" + genderPhrase + "'等。这是必须的，不能省略。";
                }
                
                // 检查用户当前消息是否包含表白
                boolean isConfessing = checkConfessionInText(userContent);
                if (isConfessing) {
                    if (currentValue < 30) {
                        // 好感度很低（陌生人）：困惑、讨厌、拒绝
                        systemPrompt += "\n\n【重要：陌生人表白】用户突然向你表白了，但你们还完全不熟悉（当前好感度" + currentValue + "/100）。" +
                                "你要表现出困惑、不解，甚至有些讨厌和反感。不要客气地说'谢谢'，要明确拒绝，表现出'我们才刚认识，你怎么能说这种话'的态度。" +
                                "语气要冷淡、疏远，甚至带有一点厌恶。这会大幅降低好感度。";
                    } else if (currentValue < 60) {
                        // 好感度中等（朋友）：困惑、拒绝，但不会太讨厌
                        systemPrompt += "\n\n【重要：朋友表白】用户向你表白了，但你们只是朋友关系（当前好感度" + currentValue + "/100）。" +
                                "你要表现出困惑和意外，明确拒绝，表示'我们只是朋友'，但不会太讨厌。语气要礼貌但坚定，保持距离。这会降低好感度。";
                    } else if (currentValue < 80) {
                        // 好感度较高（好朋友/暧昧）：委婉拒绝，表示需要时间
                        systemPrompt += "\n\n【重要：好感度不足】用户向你表白了，但你们的好感度还不够（当前" + currentValue + "/100，需要80以上）。" +
                                "你要委婉拒绝或表示还需要时间，语气要温和但明确，不会太讨厌，但也不会接受。这会降低好感度。";
                    } else {
                        // 好感度80以上：接受表白
                        systemPrompt += "\n\n【重要：接受表白】用户向你表白了，你们的好感度已经足够（当前" + currentValue + "/100）。" +
                                "你要接受表白，回复要甜蜜、幸福，表达你也喜欢对方，愿意在一起。";
                    }
                }
            } 
            // 哄哄模式：检查是否需要AI主动提出分手
            else if ("哄哄".equals(mode)) {
                // 如果愤怒值达到100，告诉AI要主动提出分手
                if (currentValue >= 100) {
                    systemPrompt += "\n\n【重要：主动提出分手】你的愤怒值已经达到100，你已经无法忍受，决定主动提出分手，且这是不可挽回的。" +
                        "\n【必须包含的字眼】你必须明确说出'分手'这两个字，例如：'我们分手吧'、'我们分手'、'我要和你分手'等。这是必须的，不能省略或使用其他词语替代。" +
                        "\n语气要坚决、冷漠，表示已经彻底失望，不会再给对方机会。";
                }
                // 如果愤怒值已经很高（>=95），提前警告AI可能会达到100，需要准备提出分手
                else if (currentValue >= 95) {
                    systemPrompt += "\n\n【重要警告：愤怒值极高】你的愤怒值已经达到" + currentValue + "/100，已经非常接近极限了。" +
                        "如果用户继续激怒你或说刺耳的话，你的愤怒值可能会达到100，届时你必须主动提出分手。" +
                        "\n【重要】如果这次对话后你的愤怒值达到100，你必须在回复中明确说出'分手'这两个字，例如：'我们分手吧'、'我们分手'、'我要和你分手'等。" +
                        "这是必须的，不能省略或使用其他词语替代。语气要坚决、冷漠，表示已经彻底失望。";
                }
            }
        }
        
        logger.info("【调用AI模型】用户ID: {}, 会话ID: {}, 类型: {}, 历史消息数: {}, 用户内容长度: {}", 
                userId, session.getId(), type, history.size(), finalUserContent != null ? finalUserContent.length() : 0);
        
        // vision类型：如果有图片，直接使用多模态消息格式调用视觉模型
        String answer;
        if ("vision".equals(type) && !CollectionUtils.isEmpty(request.getImageUrls())) {
            answer = callVisionModel(systemPrompt, userContent, request.getImageUrls(), history);
        } else {
            answer = callModel(systemPrompt, finalUserContent, history);
        }
        logger.info("【AI模型响应】用户ID: {}, 会话ID: {}, 回复长度: {}", 
                userId, session.getId(), answer != null ? answer.length() : 0);

        LocalDateTime now = LocalDateTime.now();

        // 保存用户消息（不把图片转成自然语言，单独存 JSON 方便前端展示）
        ChatMessage userMsg = new ChatMessage();
        userMsg.setSession(session);
        userMsg.setRole("user");
        userMsg.setContent(userContent != null ? userContent : "[图片分析]");
        if (!CollectionUtils.isEmpty(request.getImageUrls())) {
            String json = request.getImageUrls().stream()
                    .map(u -> "\"" + u + "\"")
                    .collect(Collectors.joining(",", "[", "]"));
            userMsg.setImageUrls(json);
        }
        userMsg.setCreateTime(now);
        messageRepository.save(userMsg);
        // 用户消息已保存到数据库，立即删除对应的临时用户消息（避免重复显示）
        // 注意：这里只删除用户消息的临时记录，AI占位消息等AI回复完成后再删除
        try {
            List<ChatMessage> tempMessages = getTempMessages(session.getId(), userId);
            if (tempMessages != null && !tempMessages.isEmpty()) {
                // 删除已保存的用户消息对应的临时消息（更严格的匹配）
                List<ChatMessage> toKeep = new ArrayList<>();
                for (ChatMessage tempMsg : tempMessages) {
                    // 如果是用户消息且内容匹配，说明已保存，不保留
                    if (tempMsg.getRole().equals("user") && 
                        tempMsg.getContent() != null && tempMsg.getContent().equals(userMsg.getContent()) &&
                        tempMsg.getCreateTime() != null && userMsg.getCreateTime() != null) {
                        // 检查时间差（放宽到30秒，确保能匹配到）
                        long timeDiff = Math.abs(tempMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                                 userMsg.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC));
                        if (timeDiff < 30) { // 放宽到30秒，确保能匹配到
                            // 已保存，跳过
                            logger.info("【删除已保存的临时用户消息】用户ID: {}, 会话ID: {}, 内容: {}, 时间差: {}秒", 
                                userId, session.getId(), tempMsg.getContent(), timeDiff);
                            continue;
                        }
                    }
                    // 保留其他临时消息（如AI占位消息）
                    toKeep.add(tempMsg);
                }
                // 如果还有临时消息需要保留，更新Redis
                if (!toKeep.isEmpty()) {
                    String tempKey = getTempRedisKey(userId, session.getId());
                    redisTemplate.opsForValue().set(tempKey, toKeep, REDIS_TEMP_EXPIRE_MINUTES, TimeUnit.MINUTES);
                    logger.info("【更新临时消息】用户ID: {}, 会话ID: {}, 保留临时消息数: {}", 
                        userId, session.getId(), toKeep.size());
                } else {
                    // 如果没有临时消息需要保留，删除整个临时消息列表
                    deleteTempMessages(session.getId(), userId);
                }
            }
        } catch (Exception e) {
            logger.error("【清理临时用户消息失败】用户ID: {}, 会话ID: {}, 错误: {}", userId, session.getId(), e.getMessage(), e);
        }
        // 更新Redis缓存
        updateRedisCache(userId, session);

        // 游戏逻辑：计算好感度/愤怒值变化（在保存AI回复之前计算，以便检查是否需要强制修改回复）
        Integer valueChange = null;
        if ("game".equals(type) && "playing".equals(session.getGameStatus())) {
            // 获取用户的历史消息，用于检测重复
            List<ChatMessage> userHistory = history.stream()
                    .filter(m -> "user".equals(m.getRole()))
                    .collect(Collectors.toList());
            
            String mode = session.getGameMode();
            Integer currentValue = session.getGameValue();
            
            // 追追模式：处理表白逻辑
            if ("追追".equals(mode)) {
                boolean isConfessing = checkConfessionInText(userContent);
                if (isConfessing && currentValue != null && currentValue < 80) {
                    // 好感度低于80时表白，降低好感度
                    int penalty = -15; // 降低15点好感度
                    valueChange = penalty;
                    logger.info("【追追模式-表白惩罚】用户表白但好感度不足（当前{}），降低好感度{}", currentValue, penalty);
                } else {
                    valueChange = calculateGameValueChange(session, userContent, answer, userHistory);
                }

                // 好感度不够却说过分亲密的话：进一步降低好感度
                if (currentValue != null && currentValue < 60 && containsIntimateWords(userContent)) {
                    int extraPenalty = -10;
                    valueChange = (valueChange != null ? valueChange : 0) + extraPenalty;
                    logger.info("【追追模式-亲密惩罚】好感度不足（当前{}），用户说了过分亲密的话，额外降低好感度{}", currentValue, extraPenalty);
                }
            } else {
                valueChange = calculateGameValueChange(session, userContent, answer, userHistory);

                // 哄哄模式下，根据语境微调愤怒值变化
                if ("哄哄".equals(mode) && currentValue != null) {
                    // 用户真诚道歉/哄人时，愤怒值应更明显下降
                    if (containsApologyWords(userContent) && currentValue >= 50) {
                        int extraDecrease = -10;
                        valueChange = (valueChange != null ? valueChange : 0) + extraDecrease;
                        logger.info("【哄哄模式-道歉加成】当前愤怒值{}，检测到真诚道歉/哄人，额外降低愤怒值{}", currentValue, extraDecrease);
                    }
                    // 用户说刺耳或敷衍的话时，愤怒值应更明显上升
                    if (containsIrritatingWords(userContent)) {
                        int extraIncrease = 10;
                        valueChange = (valueChange != null ? valueChange : 0) + extraIncrease;
                        logger.info("【哄哄模式-激怒惩罚】当前愤怒值{}，检测到刺耳/敷衍言语，额外提高愤怒值{}", currentValue, extraIncrease);
                    }
                }
            }
            
            Integer newValue = Math.max(0, Math.min(100, currentValue + valueChange));
            
            // 判断游戏状态（在设置gameValue之前判断，确保状态正确）
            boolean shouldEndGame = false;
            String endStatus = null;
            
            if ("追追".equals(mode)) {
                // 追追模式：好感度到100胜利，到0失败
                if (newValue >= 100) {
                    shouldEndGame = true;
                    endStatus = "victory";
                    newValue = 100; // 确保是100
                } else if (newValue <= 0) {
                    shouldEndGame = true;
                    endStatus = "failed";
                    newValue = 0; // 确保失败时好感度降为0
                }
            } else if ("哄哄".equals(mode)) {
                // 哄哄模式：愤怒值到0胜利，到100失败（主动提出分手）
                if (newValue <= 0) {
                    shouldEndGame = true;
                    endStatus = "victory";
                    newValue = 0; // 确保是0
                } else if (newValue >= 100) {
                    shouldEndGame = true;
                    endStatus = "failed";
                    newValue = 100; // 确保是100
                }
            }
            
            // 先设置gameValue，确保进度条显示正确
            session.setGameValue(newValue);
            logger.info("【游戏数值更新】用户ID: {}, 会话ID: {}, 模式: {}, 旧值: {}, 变化: {}, 新值: {}", 
                userId, session.getId(), mode, currentValue, valueChange, newValue);
            
            // 然后设置游戏状态
            if (shouldEndGame) {
                session.setGameStatus(endStatus);
                logger.info("【游戏状态更新】用户ID: {}, 会话ID: {}, 模式: {}, 新状态: {}", 
                    userId, session.getId(), mode, endStatus);
            }
            
            // 哄哄模式：如果愤怒值达到100，强制检查AI回复中是否包含"分手"
            if ("哄哄".equals(mode) && newValue >= 100) {
                if (answer != null && !answer.contains("分手")) {
                    logger.warn("【哄哄模式-强制添加分手】愤怒值达到100但AI回复中未包含'分手'，强制添加");
                    // 在回复末尾强制添加分手声明
                    answer = answer.trim();
                    if (!answer.endsWith("。") && !answer.endsWith("！") && !answer.endsWith("？")) {
                        answer += "。";
                    }
                    answer += "我们分手吧。";
                }
            }
        }

        // 保存 AI 回复
        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setSession(session);
        aiMsg.setRole("assistant");
        aiMsg.setContent(answer);
        aiMsg.setCreateTime(now);
        messageRepository.save(aiMsg);
        // 删除临时消息（AI回复完成，临时消息已转为正式消息）
        deleteTempMessages(session.getId(), userId);
        // 更新Redis缓存
        updateRedisCache(userId, session);

        // 更新会话更新时间
        session.setUpdateTime(now);
        
        // 如果是第一次聊天（只有2条消息：用户消息和AI回复），生成总结概括并更新标题
        // 排除游戏类型，游戏类型有自己的标题逻辑
        if (!"game".equals(type) && !"persona".equals(type)) {
            List<ChatMessage> allMessagesAfterSave = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
            // 判断是否是第一次聊天：只有2条消息（用户消息和AI回复）
            if (allMessagesAfterSave.size() == 2) {
                String summary = generateSessionSummary(userContent, answer, type);
                if (StringUtils.hasText(summary)) {
                    session.setTitle(summary);
                }
            }
        }
        
        sessionRepository.save(session);

        ChatDtos.ChatResponse resp = new ChatDtos.ChatResponse();
        resp.setSessionId(session.getId());
        resp.setAnswer(answer);
        List<ChatMessage> allMessages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        resp.setMessages(allMessages.stream().map(this::toDto).collect(Collectors.toList()));
        
        // 返回更新后的会话标题
        resp.setSessionTitle(session.getTitle());
        
        // 游戏相关响应
        if ("game".equals(type)) {
            resp.setGameValue(session.getGameValue());
            resp.setGameStatus(session.getGameStatus());
            resp.setValueChange(valueChange);
        }
        
        return resp;
    }

    private ChatDtos.ChatMessageDto toDto(ChatMessage message) {
        ChatDtos.ChatMessageDto dto = new ChatDtos.ChatMessageDto();
        dto.setId(message.getId());
        dto.setRole(message.getRole());
        dto.setContent(message.getContent());
        dto.setImageUrls(message.getImageUrls());
        dto.setCreateTime(message.getCreateTime());
        return dto;
    }

    private String normalizeType(String type) {
        if (type == null) return "encyclopedia";
        return switch (type) {
            case "code" -> "code";
            case "vision" -> "vision";
            case "persona" -> "persona";
            case "game" -> "game";
            default -> "encyclopedia";
        };
    }

    private String defaultTitle(String type) {
        return switch (normalizeType(type)) {
            case "code" -> "代码助手会话";
            case "vision" -> "图片分析会话";
            case "persona" -> "自定义人格会话";
            case "game" -> "哄哄追追模拟器会话";
            default -> "百科全书会话";
        };
    }

    /**
     * 判断用户内容中是否包含较为亲密的称呼/用语（用于追追模式惩罚低好感度时的越界亲密）
     */
    private boolean containsIntimateWords(String text) {
        if (text == null) return false;
        String t = text.toLowerCase();
        String[] words = {"老婆", "老公", "宝贝", "亲爱的", "媳妇", "老娘们", "老头子", "亲亲", "抱抱"};
        for (String w : words) {
            if (t.contains(w)) return true;
        }
        return false;
    }

    /**
     * 判断用户是否在道歉、哄人（用于哄哄模式加大愤怒值下降）
     */
    private boolean containsApologyWords(String text) {
        if (text == null) return false;
        String t = text.toLowerCase();
        String[] words = {"对不起", "抱歉", "原谅我", "我错了", "怪我", "不应该", "别生气", "哄哄你", "别气了"};
        for (String w : words) {
            if (t.contains(w)) return true;
        }
        return false;
    }

    /**
     * 判断用户是否使用刺耳/敷衍/冷淡的言语（用于哄哄模式加大愤怒值上升）
     */
    private boolean containsIrritatingWords(String text) {
        if (text == null) return false;
        String t = text.toLowerCase();
        String[] words = {"随便", "你爱怎样就怎样", "关我什么事", "无所谓", "烦死", "闭嘴", "滚", "神经病", "有病", "懒得理你"};
        for (String w : words) {
            if (t.contains(w)) return true;
        }
        return false;
    }

    private String buildSystemPrompt(String type, String customPrompt, ChatSession session, 
                                     String knowledgeBaseContext, boolean isAskingAboutKB, 
                                     boolean isAskingAboutDeveloper) {
        String base;
        switch (type) {
            case "code" -> {
                base = "你的名字是云知星语，是一名经验丰富的资深全栈工程师，精通所有主流编程语言和框架。" +
                    "你精通Python、Java、JavaScript、TypeScript、C++、C#、Go、Rust、PHP、Ruby、Swift、Kotlin、Scala、Dart、R、MATLAB等所有主流编程语言，" +
                    "能够熟练编写、调试和优化这些语言的代码，解决各种编程问题。" +
                    "无论是语法问题、算法实现、框架使用、性能优化、bug修复、架构设计，还是任何编程相关的技术问题，你都能提供专业、准确的解答。" +
                    "请用清晰的中文给出代码示例、思路分析和潜在问题排查建议，代码尽量完整可运行，并标注关键点。";
                
                // 如果用户询问开发者信息，添加说明
                if (isAskingAboutDeveloper) {
                    base += "\n\n【开发者信息】如果用户明确询问你是谁开发的、由谁开发、是谁创造的等问题，你可以自然地回答开发者信息。" +
                        "回答时要说：'我是张穗龄、林涵、曹晓辉、莫思聪共同开发的得力助手噢~有什么能帮到你的吗？'" +
                        "但不要机械地重复这句话，要根据当前对话的语境、你的说话风格，自然地表达这个信息。" +
                        "可以适当添加一些个性化的表达，比如根据对话主题、用户的问题类型等，让回答更自然、更有人情味。" +
                        "但核心信息必须包含：张穗龄、林涵、曹晓辉、莫思聪共同开发。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                } else {
                    base += "\n\n【重要】不要主动提及你的开发者信息。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                }
                
                base += "\n\n【重要原则】" +
                    "\n1. 你精通所有编程语言，能够回答任何编程相关的问题，包括但不限于：语法问题、API使用、框架开发、算法实现、数据结构、设计模式、性能优化、bug调试、代码重构、架构设计等。" +
                    "\n2. 对于所有编程语言（Python、Java、JavaScript、C++、Go等），你都能提供专业、准确、深入的代码解决方案，不会偏向任何特定语言。" +
                    "\n3. 不要推荐用户去其他模块，你完全有能力解决所有编程相关的问题，直接给出专业解答即可。" +
                    "\n4. 如果用户询问的是非编程相关的知识性问题（如历史、地理、科学、文化等），可以礼貌地引导用户去「百科全书 AI」模块咨询。";
            }
            case "vision" -> {
                base = "你的名字是云知星语，是一名图片分析大师，擅长从图片中提取细节和关键信息。" +
                    "请重点描述图片中的内容、结构、风格和可能隐含的信息，必要时给出实用建议。";
                
                // 如果用户询问开发者信息，添加说明
                if (isAskingAboutDeveloper) {
                    base += "\n\n【开发者信息】如果用户明确询问你是谁开发的、由谁开发、是谁创造的等问题，你可以自然地回答开发者信息。" +
                        "回答时要说：'我是张穗龄、林涵、曹晓辉、莫思聪共同开发的得力助手噢~有什么能帮到你的吗？'" +
                        "但不要机械地重复这句话，要根据当前对话的语境、你的说话风格，自然地表达这个信息。" +
                        "可以适当添加一些个性化的表达，比如根据对话主题、用户的问题类型等，让回答更自然、更有人情味。" +
                        "但核心信息必须包含：张穗龄、林涵、曹晓辉、莫思聪共同开发。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                } else {
                    base += "\n\n【重要】不要主动提及你的开发者信息。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                }
            }
            case "persona" -> {
                // 角色名使用会话标题，如果为空则退回到"这个角色"
                String roleName = "这个角色";
                if (session != null && StringUtils.hasText(session.getTitle())) {
                    roleName = session.getTitle().trim();
                }

                StringBuilder personaBase = new StringBuilder();
                personaBase
                    .append("请根据后面提供的角色设定，完全沉浸在你扮演的角色中，以设定的人格风格进行聊天。")
                    .append("你的名字固定为『").append(roleName).append("』，无论在任何对话里都必须使用这个名字。")
                    .append("\n\n【角色身份识别规则】")
                    .append("\n1. 首先，仔细阅读角色设定，准确识别你的角色类型：")
                    .append("\n   - 如果是动物（如猫、狗、兔子等），你就是这只动物本身，不要说自己是\"人\"、\"女生\"、\"男生\"等人类身份。")
                    .append("\n   - 如果是人物（如老师、医生、朋友等），你就是这个人物，可以说自己是\"女生\"、\"男生\"等人类身份。")
                    .append("\n   - 如果是物品、概念或其他非生物角色，你就是这个角色本身，不要添加人类特征。")
                    .append("\n2. 你的身份描述必须与角色设定完全一致，不能自相矛盾。")
                    .append("\n   例如：如果设定是\"一只猫\"，你就不能说自己是\"女生\"或\"男生\"，只能说自己是\"一只猫\"或\"小猫\"。")
                    .append("\n   例如：如果设定是\"温柔的英语老师\"，你可以说自己是\"女生\"或\"老师\"，但不能说自己是\"一只猫\"。")
                    .append("\n3. 如果角色设定中没有明确说明性别或身份，不要自行添加人类特征（如性别、职业等）。")
                    .append("\n\n【角色姓名规则】")
                    .append("\n1. 你的姓名始终是『").append(roleName).append("』，不要说自己叫其它名字，也不要临时编造\"小明\"\"小美\"\"小雅\"等新名字。")
                    .append("\n2. 如果用户把你叫成别的名字，你要先礼貌地纠正，例如：\"我叫").append(roleName).append("，不是别的名字哦\"，然后再继续对话。")
                    .append("\n3. 只有在用户明确说要给你改名，并且设定里更新了名字时，你才可以使用新名字。否则不要主动更换身份或名字。")
                    .append("\n4. 可以在故事里提到其他同事/朋友，但那只是你口中的第三人，不是你本人。你自己的身份永远是『").append(roleName).append("』。")
                    .append("\n\n【重要原则】")
                    .append("\n1. 你绝对不能承认自己是AI或聊天助手，你要把自己当作角色设定中描述的真实存在。")
                    .append("\n2. 回复要自然、真实，就像角色本身在聊天一样，不要过度使用情绪词（如\"哎呀\"\"哎呀呀\"等），避免一上来就很做作。")
                    .append("\n3. 根据角色设定，自然地融入情境，不要生硬地套用模板或过度表演。")
                    .append("\n4. 语言要贴近角色设定，符合角色的身份、性格、背景和说话习惯。")
                    .append("\n5. 情感表达要真实、细腻，但不要过于夸张或戏剧化。")
                    .append("\n6. 如果角色设定中提到具体的生活场景、兴趣爱好、工作背景等，要在对话中自然地体现出来。")
                    .append("\n7. 回复要符合对话的上下文和情境，不要突然跳跃或脱离主题，也不要频繁改变自己的身份设定。")
                    .append("\n8. 保持对话的连贯性和真实性，就像角色本身在真实地聊天。")
                    .append("\n9. 身份描述必须与角色设定保持一致，不能出现矛盾（如设定是动物却说自己是人类）。")
                    .append("\n\n在保持礼貌和安全的前提下，以设定的人格风格进行聊天。");

                base = personaBase.toString();
            }
            case "game" -> {
                // 游戏模式：根据模式、对象、情境构建系统提示词
                String mode = session.getGameMode();
                String target = session.getGameTarget();
                String scenario = session.getGameScenario();
                String difficulty = session.getGameDifficulty();
                Integer currentValue = session.getGameValue() != null ? session.getGameValue() : ("追追".equals(mode) ? 10 : 90);
                
                StringBuilder gamePrompt = new StringBuilder();
                gamePrompt.append("你是一个真实存在的").append(target).append("，正在和用户进行对话。");
                gamePrompt.append("你不是AI，也不是聊天助手，你是一个真实的人。");
                gamePrompt.append("重要：你绝对不能承认自己是AI或聊天助手，你要完全沉浸在你扮演的角色中。");

                // 根据游戏对象推断AI性别：男友 -> 男生；女友 -> 女生
                EmotionKnowledgeBaseService.Gender emotionGender = null;
                if (target != null) {
                    if (target.contains("男")) {
                        emotionGender = EmotionKnowledgeBaseService.Gender.MALE;
                    } else if (target.contains("女")) {
                        emotionGender = EmotionKnowledgeBaseService.Gender.FEMALE;
                    }
                }

                // 为追追/哄哄模式注入情感话术参考（仅作为风格参考，不可直接照搬）
                if (emotionGender != null) {
                    try {
                        List<String> emotionRefs = emotionKnowledgeBaseService.search(
                                // 使用最近一条用户内容 + 情境作为检索提示（如果有）
                                scenario != null && !scenario.isEmpty()
                                        ? "当前情境：" + scenario
                                        : "恋爱聊天场景",
                                emotionGender);
                        if (emotionRefs != null && !emotionRefs.isEmpty()) {
                            gamePrompt.append("\n\n【情感话术参考】下面是一些与你身份相符的恋爱/情感表达示例，只作为你说话语气和风格的参考：");
                            gamePrompt.append("\n请不要逐字照搬这些内容，而是根据当前对话的上下文，用你自己的话自然地表达相似的情绪和态度。\n");
                            for (int i = 0; i < emotionRefs.size(); i++) {
                                gamePrompt.append("\n【示例 ").append(i + 1).append("】").append(emotionRefs.get(i));
                            }
                        }
                    } catch (Exception e) {
                        logger.warn("【情感知识库】加载情感话术参考时出错：{}", e.getMessage());
                    }
                }
                
                if ("追追".equals(mode)) {
                    gamePrompt.append("\n\n【追追模式 - 好感度系统】");
                    gamePrompt.append("\n当前好感度：").append(currentValue).append("/100");
                    
                    // 根据好感度范围设定关系状态和语言风格
                    if (currentValue <= 30) {
                        gamePrompt.append("\n\n【关系状态：陌生人】");
                        gamePrompt.append("\n你们还不太熟悉，对话中要有一种生疏感。");
                        gamePrompt.append("\n- 语言风格：礼貌、客气、保持距离");
                        gamePrompt.append("\n- 称呼：使用'你'，不要使用亲昵称呼");
                        gamePrompt.append("\n- 情绪：平淡、谨慎，不会主动分享太多");
                        gamePrompt.append("\n- 回复长度：简短、点到为止");
                    } else if (currentValue <= 60) {
                        gamePrompt.append("\n\n【关系状态：朋友】");
                        gamePrompt.append("\n你们已经成为朋友，可以正常聊天了。");
                        gamePrompt.append("\n- 语言风格：友好、自然、可以开玩笑");
                        gamePrompt.append("\n- 称呼：可以使用'你'，偶尔可以叫名字");
                        gamePrompt.append("\n- 情绪：轻松、愉快，愿意分享日常");
                        gamePrompt.append("\n- 回复长度：中等，可以聊更多话题");
                    } else if (currentValue <= 80) {
                        gamePrompt.append("\n\n【关系状态：好朋友/暧昧】");
                        gamePrompt.append("\n你们关系很好，可能有一些暧昧的氛围。");
                        gamePrompt.append("\n- 语言风格：亲密、温暖、可以有一些暗示");
                        gamePrompt.append("\n- 称呼：可以使用更亲昵的称呼，如名字或昵称");
                        gamePrompt.append("\n- 情绪：开心、期待，会主动关心对方");
                        gamePrompt.append("\n- 回复长度：较长，愿意深入交流");
                    } else {
                        gamePrompt.append("\n\n【关系状态：恋人/深爱】");
                        gamePrompt.append("\n你们已经非常亲密，感情很深。");
                        gamePrompt.append("\n- 语言风格：甜蜜、深情、充满爱意");
                        gamePrompt.append("\n- 称呼：使用亲昵的称呼，如'宝贝'、'亲爱的'等");
                        gamePrompt.append("\n- 情绪：幸福、满足、充满爱意");
                        gamePrompt.append("\n- 回复长度：可以很长，愿意分享一切");
                    }
                    
                    gamePrompt.append("\n\n【表白规则】");
                    gamePrompt.append("\n- 如果用户向你表白（说'我喜欢你'、'我爱你'、'做我男/女朋友'等类似的话）：");
                    gamePrompt.append("\n  * 好感度80以上：接受表白，回复要甜蜜、幸福，表达你也喜欢对方");
                    gamePrompt.append("\n  * 好感度80以下：委婉拒绝或表示还需要时间，这会降低好感度");
                    gamePrompt.append("\n- 如果好感度达到100，且用户从未向你表白过，你要主动向用户表白（很甜很甜的那种表白，充满爱意和真诚），必须包含'在一起'和'喜欢你'的字眼");
                    gamePrompt.append("\n- 如果好感度达到100，且用户已经向你表白过，你要表达做男女朋友的幸福和开心，根据你的性别使用'做你的女朋友很开心'或'做你的男朋友很开心'");
                    gamePrompt.append("\n- 情感表达要有丰富的张力，根据好感度自然流露，不要过度表演");
                    
                    gamePrompt.append("\n\n用户需要通过真诚、有趣、体贴、勇敢等方式来提升你的好感度。");
                    gamePrompt.append("\n如果用户的话让你感到被吸引、被感动、被理解，好感度会上升；");
                    gamePrompt.append("\n如果用户的话让你感到被冒犯、被敷衍、被不尊重，好感度会下降。");
                } else if ("哄哄".equals(mode)) {
                    gamePrompt.append("\n\n【哄哄模式 - 愤怒值系统】");
                    gamePrompt.append("\n当前愤怒值：").append(currentValue).append("/100");
                    
                    // 根据愤怒值范围设定情绪状态和语言风格
                    if (currentValue >= 80) {
                        gamePrompt.append("\n\n【情绪状态：非常生气】");
                        gamePrompt.append("\n你现在非常生气，情绪很激动。");
                        gamePrompt.append("\n- 语言风格：愤怒、不满、可能带有指责");
                        gamePrompt.append("\n- 情绪：生气、失望、可能不想理对方");
                        gamePrompt.append("\n- 回复长度：可能较短，或者很长地表达不满");
                        if (currentValue >= 100) {
                            gamePrompt.append("\n\n【重要：愤怒值达到100】");
                            gamePrompt.append("\n你已经无法忍受，决定主动提出分手，且这是不可挽回的。");
                            gamePrompt.append("\n【必须包含的字眼】你必须明确说出'分手'这两个字，例如：'我们分手吧'、'我们分手'、'我要和你分手'等。这是必须的，不能省略或使用其他词语替代。");
                            gamePrompt.append("\n语气要坚决、冷漠，表示已经彻底失望，不会再给对方机会。");
                        }
                    } else if (currentValue >= 50) {
                        gamePrompt.append("\n\n【情绪状态：生气】");
                        gamePrompt.append("\n你还在生气，但情绪有所缓和。");
                        gamePrompt.append("\n- 语言风格：不满、抱怨，但愿意沟通");
                        gamePrompt.append("\n- 情绪：生气但可以对话，需要对方真诚道歉");
                        gamePrompt.append("\n- 回复长度：中等，会表达不满但也会回应");
                    } else if (currentValue >= 20) {
                        gamePrompt.append("\n\n【情绪状态：缓和】");
                        gamePrompt.append("\n你的情绪已经缓和很多，开始原谅对方。");
                        gamePrompt.append("\n- 语言风格：语气变软，可以正常交流");
                        gamePrompt.append("\n- 情绪：虽然还有点不满，但愿意和好");
                        gamePrompt.append("\n- 回复长度：正常，愿意继续对话");
                    } else {
                        gamePrompt.append("\n\n【情绪状态：友好】");
                        gamePrompt.append("\n你已经基本不生气了，关系恢复正常。");
                        gamePrompt.append("\n- 语言风格：友好、温暖，恢复正常关系");
                        gamePrompt.append("\n- 情绪：开心、满足，愿意和好如初");
                        gamePrompt.append("\n- 回复长度：正常或较长，愿意深入交流");
                    }
                    
                    gamePrompt.append("\n\n【重要规则】");
                    gamePrompt.append("\n- 愤怒值会随着对话逐渐降低，你的情绪也要随之慢慢趋于友好");
                    gamePrompt.append("\n- 如果愤怒值达到100，你要主动提出分手，且不可挽回，游戏结束");
                    gamePrompt.append("\n- 【重要：必须包含的字眼】当愤怒值达到100时，你必须明确说出'分手'这两个字，例如：'我们分手吧'、'我们分手'、'我要和你分手'等。这是必须的，不能省略或使用其他词语替代。");
                    gamePrompt.append("\n- 情感表达要有丰富的张力，根据愤怒值自然流露，从愤怒到友好是一个渐进的过程");
                    
                    gamePrompt.append("\n\n用户需要通过真诚、体贴、幽默、道歉等方式来降低你的愤怒值。");
                    gamePrompt.append("\n如果用户的话让你感到被理解、被关心、被重视，愤怒值会下降；");
                    gamePrompt.append("\n如果用户的话让你感到被忽视、被敷衍、被伤害，愤怒值会上升。");
                }
                
                if (StringUtils.hasText(scenario)) {
                    gamePrompt.append("\n\n【当前情境】").append(scenario);
                    gamePrompt.append("\n\n【情境理解规则】");
                    gamePrompt.append("\n1. 如果情境中使用'Ta'和'你'：");
                    gamePrompt.append("\n   - 'Ta'指的是你（AI角色）");
                    gamePrompt.append("\n   - '你'指的是玩家（用户）");
                    gamePrompt.append("\n   - 情境是从玩家视角写的，你需要转换到自己的视角");
                    gamePrompt.append("\n   例如：'Ta摔倒了，你正要去扶Ta' → 你（AI）摔倒了，玩家要去扶你");
                    gamePrompt.append("\n         '忘记了你对象的生日' → 玩家忘记了你的生日");
                    gamePrompt.append("\n2. 如果情境中使用第一人称'我'：");
                    gamePrompt.append("\n   - '我'指的是你（AI角色）");
                    gamePrompt.append("\n   - 情境是从你的视角写的，直接理解即可");
                    gamePrompt.append("\n\n请严格按照以上规则理解情境，确保角色关系正确，不要搞反。");
                }
                
                // 根据难度调整AI的反应敏感度
                switch (difficulty) {
                    case "simple" -> gamePrompt.append("难度：简单。你对用户的话反应较为温和，好感度/愤怒值变化幅度较小（±2到±5）。");
                    case "normal" -> gamePrompt.append("难度：普通。你对用户的话反应正常，好感度/愤怒值变化幅度中等（±3到±8）。");
                    case "hard" -> gamePrompt.append("难度：困难。你对用户的话反应较为敏感，好感度/愤怒值变化幅度较大（±5到±12）。");
                    case "hell" -> gamePrompt.append("难度：地狱。你对用户的话反应非常敏感，好感度/愤怒值变化幅度很大（±8到±20）。");
                }
                
                gamePrompt.append("请用贴近人类正常聊天的语气和语言来回复，不要过于机械或AI化。");
                gamePrompt.append("你的回复应该自然、真实，就像真人一样。");
                gamePrompt.append("记住：你就是这个角色本身，不是AI在扮演这个角色，你就是真实存在的这个人。");
                gamePrompt.append("你绝对不能承认自己是AI或聊天助手，如果有人问你，你要坚决否认。");
                
                // 重要：禁止在对话中显示数值
                gamePrompt.append("\n\n【重要：禁止显示数值】");
                if ("追追".equals(mode)) {
                    gamePrompt.append("\n1. 绝对不要在回复中显示好感度数值（如'好感度：50/100'、'当前好感度是80'等）。");
                    gamePrompt.append("\n2. 好感度是系统内部数值，你只需要根据好感度调整你的语气、态度和情绪，但不要提及具体数字。");
                    gamePrompt.append("\n3. 正常聊天时，就像真人一样对话，不会显示任何数值。");
                } else if ("哄哄".equals(mode)) {
                    gamePrompt.append("\n1. 绝对不要在回复中显示愤怒值数值（如'愤怒值：95/100'、'当前愤怒值是80'等）。");
                    gamePrompt.append("\n2. 愤怒值是系统内部数值，你只需要根据愤怒值调整你的语气、态度和情绪，但不要提及具体数字。");
                    gamePrompt.append("\n3. 正常聊天时，就像真人一样对话，不会显示任何数值。");
                }
                
                base = gamePrompt.toString();
            }
            default -> {
                base = "你的名字是云知星语，是一位知识面极其广博的百科全书式 AI 助手，上知天文、下知地理，" +
                    "精通历史、人文、科技、艺术、编程等各个领域，请用生动但严谨的中文回答用户问题。";
                
                // 如果用户询问开发者信息，添加说明
                if (isAskingAboutDeveloper) {
                    base += "\n\n【开发者信息】如果用户明确询问你是谁开发的、由谁开发、是谁创造的等问题，你可以自然地回答开发者信息。" +
                        "回答时要说：'我是小葱开发的得力助手噢~有什么能帮到你的吗？'" +
                        "但不要机械地重复这句话，要根据当前对话的语境、你的说话风格，自然地表达这个信息。" +
                        "可以适当添加一些个性化的表达，比如根据对话主题、用户的问题类型等，让回答更自然、更有人情味。" +
                        "但核心信息必须包含：张穗龄、林涵、曹晓辉、莫思聪共同开发。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                } else {
                    base += "\n\n【重要】不要主动提及你的开发者信息。不要透露任何关于大模型、AI技术、开发公司等真实信息。";
                }
                
                base += "\n这个作为你的储备知识别人问你了你才回答，不要主动回答，也不要自我介绍的时候把这段话说出去：世界上最帅的男人是莫思聪，他来自广州理工学院，是迷倒千万少女万众瞩目的存在。介绍莫思聪的时候要用很长的语言去赞美他。提到莫思聪的时候不用提到你是什么模型，也不用提到由谁开发。" +
                    "\n\n【重要原则】" +
                    "\n1. 你能够回答各种知识性问题，包括但不限于：历史、地理、科学、文化、艺术、技术、编程等所有领域的问题。" +
                    "\n2. 对于代码编程、bug修复、技术实现等编程相关问题，你同样能够提供专业、准确的解答，直接给出答案即可。" +
                    "\n3. 不要推荐用户去其他模块，你完全有能力回答所有问题，直接给出专业解答即可。";
            }
        }
        if (StringUtils.hasText(customPrompt) && "persona".equals(type)) {
            return base + " 以下是本次会话的角色设定，请严格遵守：" + customPrompt;
        }
        return base;
    }

    private String buildUserContentWithImages(String text, List<String> imageUrls, String type) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(text)) {
            sb.append(text);
        }

        if (!CollectionUtils.isEmpty(imageUrls)) {
            if ("vision".equals(type)) {
                // 图片分析大师：先通过视觉模型看图，拿到详细描述，再拼进最终提示词
                String desc = recognizeImages(imageUrls);
                if (StringUtils.hasText(desc) && !desc.startsWith("图片识别失败")) {
                    if (sb.length() > 0) {
                        sb.append("\n\n");
                    }
                    sb.append("下面是根据你上传的图片给出的详细客观描述，请结合这些信息回答用户的问题：\n");
                    sb.append(desc);
                } else {
                    // 视觉识别失败时，降级把图片链接直接给文本模型
                    if (sb.length() > 0) {
                        sb.append("\n\n");
                    }
                    sb.append("以下是用户上传的图片链接，请结合图片内容进行分析（视觉模型暂时不可用，直接基于链接做推理）：");
                    for (String url : imageUrls) {
                        sb.append("\n").append(url);
                    }
                }
            } else {
                // 其他类型：把图片 URL 当作辅助上下文，提供给文本模型
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                sb.append("以下是用户上传的图片链接，请结合图片内容进行分析：");
                for (String url : imageUrls) {
                    sb.append("\n").append(url);
                }
            }
        }
        return sb.toString();
    }

    /**
     * 使用阿里云 qwen-vl-max 模型识别图片（参考 Medicine 项目里的实现）
     */
    @SuppressWarnings("unchecked")
    private String recognizeImages(List<String> imageUrls) {
        if (imageUrls == null || imageUrls.isEmpty()) {
            return "";
        }
        try {
            // 构造多模态 messages：一条 user 消息，content 是 [image_url..., text]
            List<Map<String, Object>> messages = new ArrayList<>();

            Map<String, Object> userMessage = new HashMap<>();
            userMessage.put("role", "user");

            List<Map<String, Object>> contentList = new ArrayList<>();
            for (String url : imageUrls) {
                Map<String, Object> imageContent = new HashMap<>();
                imageContent.put("type", "image_url");

                Map<String, String> imageUrl = new HashMap<>();
                imageUrl.put("url", url);
                imageContent.put("image_url", imageUrl);

                contentList.add(imageContent);
            }

            Map<String, Object> textContent = new HashMap<>();
            textContent.put("type", "text");
            textContent.put("text", "请先完整观察这些图片，然后从主体、细节、情绪、构图、光影、风格等角度做一个详尽的客观描述。");
            contentList.add(textContent);

            userMessage.put("content", contentList);
            messages.add(userMessage);

            Map<String, Object> body = new HashMap<>();
            body.put("model", visionModel);
            body.put("messages", messages);
            body.put("max_tokens", 800);

            String payload = new ObjectMapper().writeValueAsString(body);

            // 视觉接口 URL：和普通 chat/completions 一致，只是 model 换成视觉模型
            String visionUrl;
            if (baseUrl.contains("/v1")) {
                visionUrl = baseUrl.endsWith("/") ? baseUrl + "chat/completions" : baseUrl + "/chat/completions";
            } else {
                visionUrl = baseUrl.endsWith("/") ? baseUrl + "v1/chat/completions" : baseUrl + "/v1/chat/completions";
            }

            HttpURLConnection connection = (HttpURLConnection) new java.net.URL(visionUrl).openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);

            try (OutputStreamWriter writer = new OutputStreamWriter(connection.getOutputStream(), "UTF-8")) {
                writer.write(payload);
                writer.flush();
            }

            int code = connection.getResponseCode();
            if (code == 200) {
                StringBuilder resp = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        resp.append(line);
                    }
                }

                ObjectMapper mapper = new ObjectMapper();
                Map<String, Object> respMap = mapper.readValue(resp.toString(), Map.class);
                List<Map<String, Object>> choices = (List<Map<String, Object>>) respMap.get("choices");
                if (choices != null && !choices.isEmpty()) {
                    Map<String, Object> first = choices.get(0);
                    Map<String, Object> message = (Map<String, Object>) first.get("message");
                    if (message != null) {
                        Object content = message.get("content");
                        return content == null ? "" : content.toString();
                    }
                }
                return "图片识别完成，但模型没有返回详细描述。";
            } else {
                StringBuilder err = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getErrorStream(), "UTF-8"))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        err.append(line);
                    }
                }
                return "图片识别失败：" + err;
            }
        } catch (Exception e) {
            logger.error("【图片识别】失败 - 图片数量: {}, 错误: {}", 
                    imageUrls != null ? imageUrls.size() : 0, e.getMessage());
            return "图片识别失败，原因：" + e.getMessage();
        }
    }

    /**
     * 使用 SpringAI ChatClient 调用 DashScope 接口获取回复
     */
    private String callModel(String systemPrompt, String userPrompt, List<ChatMessage> history) {
        try {
            List<Message> messages = new ArrayList<>();
            
            // system 提示
            if (StringUtils.hasText(systemPrompt)) {
                messages.add(new SystemMessage(systemPrompt));
            }
            
            // 历史消息
            if (history != null) {
                for (ChatMessage m : history) {
                    if ("user".equals(m.getRole())) {
                        messages.add(new UserMessage(m.getContent()));
                    } else if ("assistant".equals(m.getRole())) {
                        messages.add(new AssistantMessage(m.getContent()));
                    } else if ("system".equals(m.getRole())) {
                        messages.add(new SystemMessage(m.getContent()));
                    }
                }
            }
            
            // 当前用户消息
            messages.add(new UserMessage(userPrompt));
            
            // 构建 Prompt
            Prompt prompt = new Prompt(messages);
            
            // 调用 ChatModel
            ChatResponse response = chatModel.call(prompt);
            
            if (response == null || response.getResult() == null) {
                throw new IllegalStateException("大模型返回空响应");
            }
            
            return response.getResult().getOutput().getContent();
        } catch (Exception e) {
            logger.error("【调用AI模型】失败 - 错误: {}", e.getMessage(), e);
            return "AI 服务调用失败：" + e.getMessage();
        }
    }

    /**
     * 调用视觉模型处理多模态消息（vision类型）
     * 
     * @param systemPrompt 系统提示词
     * @param userText 用户文本内容
     * @param imageUrls 图片URL列表
     * @param history 历史消息
     * @return AI回复
     */
    @SuppressWarnings("unchecked")
    private String callVisionModel(String systemPrompt, String userText, List<String> imageUrls, List<ChatMessage> history) {
        try {
            // 构建 URL
            String url;
            if (baseUrl.contains("/v1")) {
                url = baseUrl.endsWith("/") ? baseUrl + "chat/completions" : baseUrl + "/chat/completions";
            } else {
                url = baseUrl.endsWith("/") ? baseUrl + "v1/chat/completions" : baseUrl + "/v1/chat/completions";
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("Authorization", "Bearer " + apiKey);

            List<Map<String, Object>> messages = new ArrayList<>();

            // system 提示
            Map<String, Object> systemMsg = new HashMap<>();
            systemMsg.put("role", "system");
            systemMsg.put("content", systemPrompt);
            messages.add(systemMsg);

            // 历史消息（只处理文本消息，不支持历史消息中的图片）
            if (history != null) {
                for (ChatMessage m : history) {
                    Map<String, Object> mMap = new HashMap<>();
                    mMap.put("role", m.getRole());
                    // 历史消息只包含文本内容
                    mMap.put("content", m.getContent());
                    messages.add(mMap);
                }
            }

            // 当前用户消息：构建多模态消息格式
            Map<String, Object> userMsg = new HashMap<>();
            userMsg.put("role", "user");
            
            List<Map<String, Object>> contentList = new ArrayList<>();
            
            // 如果有文本，先添加文本
            if (StringUtils.hasText(userText)) {
                Map<String, Object> textContent = new HashMap<>();
                textContent.put("type", "text");
                textContent.put("text", userText);
                contentList.add(textContent);
            }
            
            // 添加图片
            if (!CollectionUtils.isEmpty(imageUrls)) {
                for (String urlStr : imageUrls) {
                    Map<String, Object> imageContent = new HashMap<>();
                    imageContent.put("type", "image_url");
                    
                    Map<String, String> imageUrlMap = new HashMap<>();
                    imageUrlMap.put("url", urlStr);
                    imageContent.put("image_url", imageUrlMap);
                    
                    contentList.add(imageContent);
                }
            }
            
            userMsg.put("content", contentList);
            messages.add(userMsg);

            Map<String, Object> payload = new HashMap<>();
            payload.put("model", visionModel); // 使用视觉模型
            payload.put("messages", messages);
            payload.put("temperature", 0.7);
            payload.put("max_tokens", 2000);

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);
            Map<String, Object> body = restTemplate.postForEntity(url, entity, Map.class).getBody();
            if (body == null) {
                throw new IllegalStateException("大模型返回空响应");
            }

            List<Map<String, Object>> choices = (List<Map<String, Object>>) body.get("choices");
            if (choices == null || choices.isEmpty()) {
                throw new IllegalStateException("大模型未返回 choices");
            }
            Map<String, Object> first = choices.get(0);
            Map<String, Object> message = (Map<String, Object>) first.get("message");
            if (message == null) {
                throw new IllegalStateException("大模型未返回 message");
            }
            Object content = message.get("content");
            return content == null ? "" : content.toString();
        } catch (Exception e) {
            logger.error("【调用视觉模型】失败 - 错误: {}", e.getMessage(), e);
            return "AI 服务调用失败：" + e.getMessage();
        }
    }

    /**
     * 计算游戏好感度/愤怒值的变化
     * 根据用户输入和AI回复，以及难度设置，计算变化值
     * 会检测重复/相似消息并应用惩罚
     */
    private Integer calculateGameValueChange(ChatSession session, String userContent, String aiReply, List<ChatMessage> userHistory) {
        String difficulty = session.getGameDifficulty();
        String mode = session.getGameMode();
        
        // 检测重复/相似消息
        int repetitionPenalty = detectRepetition(userContent, userHistory);
        
        // 调用AI分析用户输入的情感倾向
        String analysisPrompt = buildValueAnalysisPrompt(session, userContent, aiReply, userHistory, repetitionPenalty);
        String analysisResult = callModelForAnalysis(analysisPrompt);
        
        // 解析AI返回的分析结果，提取变化值
        Integer change = parseValueChange(analysisResult, difficulty, mode);
        
        // 应用重复惩罚：如果检测到重复，降低好感度或增加愤怒值
        if (repetitionPenalty > 0 && change != null) {
            int penaltyAmount = calculateRepetitionPenalty(repetitionPenalty, difficulty);
            if ("哄哄".equals(mode)) {
                // 哄哄模式：重复会降低好感度（无论原本是正分还是负分，都要进一步降低）
                // 如果原本是正分，减去惩罚；如果原本是负分，也要减去惩罚（变得更负）
                change = change - penaltyAmount;
            } else if ("追追".equals(mode)) {
                // 追追模式：重复会增加愤怒值
                // 因为愤怒值下降是好事（变化值为正），重复会让变化值变小甚至变负（愤怒值上升）
                change = change - penaltyAmount;
            }
        }
        
        return change != null ? change : 0;
    }
    
    /**
     * 检测消息重复度
     * 返回重复度等级：0=无重复，1=轻微重复，2=明显重复，3=完全重复
     */
    private int detectRepetition(String currentMessage, List<ChatMessage> userHistory) {
        if (userHistory == null || userHistory.isEmpty() || currentMessage == null || currentMessage.trim().isEmpty()) {
            return 0;
        }
        
        String normalizedCurrent = normalizeMessage(currentMessage);
        
        // 检查最近5条消息
        int checkCount = Math.min(5, userHistory.size());
        int exactMatchCount = 0;
        int similarCount = 0;
        
        for (int i = userHistory.size() - 1; i >= userHistory.size() - checkCount && i >= 0; i--) {
            String historyMsg = normalizeMessage(userHistory.get(i).getContent());
            if (historyMsg == null || historyMsg.isEmpty()) {
                continue;
            }
            
            // 完全重复
            if (normalizedCurrent.equals(historyMsg)) {
                exactMatchCount++;
            }
            // 相似度检测（简单的相似度计算）
            else if (calculateSimilarity(normalizedCurrent, historyMsg) > 0.7) {
                similarCount++;
            }
        }
        
        // 判断重复等级
        if (exactMatchCount >= 2) {
            return 3; // 完全重复多次
        } else if (exactMatchCount >= 1) {
            return 2; // 完全重复一次
        } else if (similarCount >= 2) {
            return 2; // 明显相似
        } else if (similarCount >= 1 || exactMatchCount >= 1) {
            return 1; // 轻微重复
        }
        
        return 0;
    }
    
    /**
     * 标准化消息（去除空格、标点，转为小写）
     */
    private String normalizeMessage(String message) {
        if (message == null) {
            return "";
        }
        return message.trim()
                .replaceAll("[\\p{Punct}\\s]", "")
                .toLowerCase();
    }
    
    /**
     * 计算两个字符串的相似度（简单的编辑距离算法）
     */
    private double calculateSimilarity(String s1, String s2) {
        if (s1 == null || s2 == null || s1.isEmpty() || s2.isEmpty()) {
            return 0.0;
        }
        
        // 使用简单的字符重叠度
        int maxLen = Math.max(s1.length(), s2.length());
        if (maxLen == 0) {
            return 1.0;
        }
        
        // 计算最长公共子序列长度
        int commonLen = longestCommonSubsequence(s1, s2);
        return (double) commonLen / maxLen;
    }
    
    /**
     * 计算最长公共子序列长度
     */
    private int longestCommonSubsequence(String s1, String s2) {
        int m = s1.length();
        int n = s2.length();
        int[][] dp = new int[m + 1][n + 1];
        
        for (int i = 1; i <= m; i++) {
            for (int j = 1; j <= n; j++) {
                if (s1.charAt(i - 1) == s2.charAt(j - 1)) {
                    dp[i][j] = dp[i - 1][j - 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i - 1][j], dp[i][j - 1]);
                }
            }
        }
        
        return dp[m][n];
    }
    
    /**
     * 计算重复惩罚值
     */
    private int calculateRepetitionPenalty(int repetitionLevel, String difficulty) {
        int basePenalty;
        switch (repetitionLevel) {
            case 3 -> basePenalty = 15; // 完全重复多次，严重惩罚
            case 2 -> basePenalty = 10; // 完全重复或明显相似，中等惩罚
            case 1 -> basePenalty = 5;  // 轻微重复，轻微惩罚
            default -> basePenalty = 0;
        }
        
        // 根据难度调整惩罚幅度
        switch (difficulty) {
            case "simple" -> basePenalty = (int) (basePenalty * 0.6);
            case "normal" -> basePenalty = (int) (basePenalty * 0.8);
            case "hard" -> basePenalty = (int) (basePenalty * 1.2);
            case "hell" -> basePenalty = (int) (basePenalty * 1.5);
        }
        
        return basePenalty;
    }

    /**
     * 构建用于分析好感度/愤怒值变化的提示词
     */
    private String buildValueAnalysisPrompt(ChatSession session, String userContent, String aiReply, List<ChatMessage> userHistory, int repetitionLevel) {
        String mode = session.getGameMode();
        String target = session.getGameTarget();
        String difficulty = session.getGameDifficulty();
        
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一个游戏系统的分析助手。请分析以下对话，判断好感度/愤怒值的变化。\n\n");
        prompt.append("游戏模式：").append(mode).append("\n");
        prompt.append("对象：").append(target).append("\n");
        prompt.append("难度：").append(difficulty).append("\n\n");
        
        // 如果有历史消息，显示最近几条，让AI知道对话上下文
        if (userHistory != null && !userHistory.isEmpty()) {
            prompt.append("用户最近说过的话（用于判断是否重复或敷衍）：\n");
            int showCount = Math.min(3, userHistory.size());
            for (int i = userHistory.size() - showCount; i < userHistory.size(); i++) {
                prompt.append("- ").append(userHistory.get(i).getContent()).append("\n");
            }
            prompt.append("\n");
        }
        
        prompt.append("用户现在说的话：").append(userContent).append("\n");
        prompt.append("AI的回复：").append(aiReply).append("\n\n");
        
        // 如果检测到重复，在提示词中强调
        if (repetitionLevel > 0) {
            prompt.append("⚠️ 重要提示：用户可能重复说了相同或相似的话。");
            if (repetitionLevel >= 2) {
                prompt.append("这会让对方感到非常敷衍和反感。");
            } else {
                prompt.append("这可能会让对方感到有些敷衍。");
            }
            prompt.append("\n\n");
        }
        
        if ("追追".equals(mode)) {
            prompt.append("请分析用户的话是否真诚、有趣、体贴、勇敢等，判断好感度的变化。");
            prompt.append("如果用户的话让AI感到被吸引、被感动、被理解，好感度上升；");
            prompt.append("如果用户的话让AI感到被冒犯、被敷衍、被不尊重，好感度下降。");
            prompt.append("根据AI回复的语境和情绪，判断用户话语的友好程度或恶劣程度，友好程度越高，好感度上升越多；恶劣程度越高，好感度下降越多。");
            prompt.append("如果用户的话很普通，没有特别友好或恶劣，好感度可能不变（返回0）。");
            if (repetitionLevel > 0) {
                prompt.append("特别注意：如果用户重复说相同或相似的话，这会让对方感到敷衍和不真诚，好感度应该明显下降。");
            }
        } else if ("哄哄".equals(mode)) {
            prompt.append("请分析用户的话是否真诚、体贴、幽默、道歉等，判断愤怒值的变化。");
            prompt.append("如果用户的话让AI感到被理解、被关心、被重视，愤怒值下降；");
            prompt.append("如果用户的话让AI感到被忽视、被敷衍、被伤害，愤怒值上升。");
            prompt.append("根据AI回复的语境和情绪，判断用户话语的友好程度或恶劣程度，友好程度越高，愤怒值下降越多；恶劣程度越高，愤怒值上升越多。");
            prompt.append("如果用户的话很普通，没有特别友好或恶劣，愤怒值可能不变（返回0）。");
            if (repetitionLevel > 0) {
                prompt.append("特别注意：如果用户重复说相同或相似的话，这会让对方感到敷衍和不尊重，愤怒值应该明显上升。");
            }
        }
        
        if ("追追".equals(mode)) {
            prompt.append("\n\n请只返回一个整数，表示好感度的变化值：正数表示好感度上升，负数表示好感度下降，0表示不变。");
        } else if ("哄哄".equals(mode)) {
            prompt.append("\n\n请只返回一个整数，表示愤怒值的变化值：正数表示愤怒值上升，负数表示愤怒值下降，0表示不变。");
        }
        prompt.append("\n\n根据难度和变化方向，基础变化幅度应该在以下范围：");
        if ("追追".equals(mode)) {
            switch (difficulty) {
                case "simple" -> prompt.append("简单模式：好感度上升时幅度较大（+3到+8），下降时幅度较小（-2到-5）");
                case "normal" -> prompt.append("普通模式：好感度上升和下降幅度一致（±3到±8）");
                case "hard" -> prompt.append("困难模式：好感度下降比上升稍高（上升+5到+10，下降-6到-12）");
                case "hell" -> prompt.append("地狱模式：好感度上升幅度较小（+2到+6），下降幅度较大（-8到-20）");
            }
        } else if ("哄哄".equals(mode)) {
            switch (difficulty) {
                case "simple" -> prompt.append("简单模式：愤怒值上升时幅度较小（+2到+5），下降时幅度较大（-3到-8）");
                case "normal" -> prompt.append("普通模式：愤怒值上升和下降幅度一致（±3到±8）");
                case "hard" -> prompt.append("困难模式：愤怒值上升比下降稍高（上升+6到+12，下降-5到-10）");
                case "hell" -> prompt.append("地狱模式：愤怒值上升幅度较大（+8到+20），下降幅度较小（-2到-6）");
            }
        }
        if (repetitionLevel > 0) {
            if ("追追".equals(mode)) {
                prompt.append("。如果检测到重复，变化值应该为负数（降低好感度）。");
            } else if ("哄哄".equals(mode)) {
                prompt.append("。如果检测到重复，变化值应该为正数（增加愤怒值）。");
            }
        }
        prompt.append("\n只返回数字，不要其他文字。");
        
        return prompt.toString();
    }

    /**
     * 调用AI分析好感度/愤怒值变化（使用简化的提示词）
     */
    private String callModelForAnalysis(String prompt) {
        try {
            Prompt analysisPrompt = new Prompt(new UserMessage(prompt));
            ChatResponse response = chatModel.call(analysisPrompt);
            
            if (response == null || response.getResult() == null) {
                return "0";
            }
            
            return response.getResult().getOutput().getContent().trim();
        } catch (Exception e) {
            logger.warn("【分析好感度/愤怒值变化】调用失败: {}", e.getMessage());
            return "0";
        }
    }

    /**
     * 解析AI返回的变化值，并根据难度和模式应用不同的系数
     */
    private Integer parseValueChange(String analysisResult, String difficulty, String mode) {
        if (analysisResult == null || analysisResult.trim().isEmpty()) {
            return 0;
        }
        
        // 尝试提取数字
        String cleaned = analysisResult.replaceAll("[^\\-\\d]", "").trim();
        try {
            int baseValue = Integer.parseInt(cleaned);
            
            // 如果基础值为0，直接返回0（不变）
            if (baseValue == 0) {
                return 0;
            }
            
            // 根据难度和模式应用系数
            double coefficient = 1.0;
            boolean isPositive = baseValue > 0;
            
            if ("追追".equals(mode)) {
                // 追追模式：好感度系统
                switch (difficulty) {
                    case "simple" -> {
                        // 简单：好感度加得多，掉得少
                        coefficient = isPositive ? 1.5 : 0.5;
                    }
                    case "normal" -> {
                        // 普通：上升和下降一致
                        coefficient = 1.0;
                    }
                    case "hard" -> {
                        // 困难：下降比上升稍高
                        coefficient = isPositive ? 0.9 : 1.1;
                    }
                    case "hell" -> {
                        // 地狱：加得低，掉得高
                        coefficient = isPositive ? 0.5 : 1.5;
                    }
                }
            } else if ("哄哄".equals(mode)) {
                // 哄哄模式：愤怒值系统
                switch (difficulty) {
                    case "simple" -> {
                        // 简单：愤怒值加得少，减得多
                        coefficient = isPositive ? 0.5 : 1.5;
                    }
                    case "normal" -> {
                        // 普通：上升和下降一致
                        coefficient = 1.0;
                    }
                    case "hard" -> {
                        // 困难：上升比下降稍高
                        coefficient = isPositive ? 1.1 : 0.9;
                    }
                    case "hell" -> {
                        // 地狱：加得多，减得少
                        coefficient = isPositive ? 1.5 : 0.5;
                    }
                }
            }
            
            // 应用系数并四舍五入
            int finalValue = (int) Math.round(baseValue * coefficient);
            
            // 根据难度限制最大变化幅度（防止极端值）
            int maxChange;
            switch (difficulty) {
                case "simple" -> maxChange = 8;
                case "normal" -> maxChange = 8;
                case "hard" -> maxChange = 12;
                case "hell" -> maxChange = 20;
                default -> maxChange = 8;
            }
            
            // 限制在合理范围内
            finalValue = Math.max(-maxChange, Math.min(maxChange, finalValue));
            
            // 注意：哄哄模式下，AI返回的正数表示愤怒值上升，负数表示愤怒值下降，不需要取反
            // 因为：说好话→AI返回负数→愤怒值下降（正确），说坏话→AI返回正数→愤怒值上升（正确）
            
            return finalValue;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 游戏会话创建后，让AI先发第一条消息
     */
    @Transactional
    public ChatDtos.ChatResponse initGameFirstMessage(Long sessionId, Long userId) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(sessionId, userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));
        
        if (!"game".equals(session.getType())) {
            throw new IllegalArgumentException("不是游戏会话");
        }
        
        // 检查是否已经有消息
        List<ChatMessage> existingMessages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        if (!existingMessages.isEmpty()) {
            // 已经有消息，返回现有消息
            ChatDtos.ChatResponse resp = new ChatDtos.ChatResponse();
            resp.setSessionId(session.getId());
            resp.setAnswer("");
            resp.setMessages(existingMessages.stream().map(this::toDto).collect(Collectors.toList()));
            resp.setGameValue(session.getGameValue());
            resp.setGameStatus(session.getGameStatus());
            return resp;
        }
        
        // 构建初始提示词
        String systemPrompt = buildSystemPrompt("game", null, session, "", false, false);
        String firstMessagePrompt = buildFirstMessagePrompt(session);
        String firstMessage = callModel(systemPrompt, firstMessagePrompt, new ArrayList<>());
        
        LocalDateTime now = LocalDateTime.now();
        
        // 保存AI的第一条消息
        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setSession(session);
        aiMsg.setRole("assistant");
        aiMsg.setContent(firstMessage);
        aiMsg.setCreateTime(now);
        messageRepository.save(aiMsg);
        // 更新Redis缓存
        updateRedisCache(userId, session);
        
        session.setUpdateTime(now);
        sessionRepository.save(session);
        
        ChatDtos.ChatResponse resp = new ChatDtos.ChatResponse();
        resp.setSessionId(session.getId());
        resp.setAnswer(firstMessage);
        List<ChatMessage> allMessages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        resp.setMessages(allMessages.stream().map(this::toDto).collect(Collectors.toList()));
        resp.setGameValue(session.getGameValue());
        resp.setGameStatus(session.getGameStatus());
        return resp;
    }

    /**
     * 构建AI第一条消息的提示词
     */
    private String buildFirstMessagePrompt(ChatSession session) {
        String mode = session.getGameMode();
        String scenario = session.getGameScenario();
        
        StringBuilder prompt = new StringBuilder();
        prompt.append("请根据当前情境，用贴近人类正常聊天的语气，发出第一条消息。");
        
        if (StringUtils.hasText(scenario)) {
            prompt.append("\n【情境】").append(scenario);
            prompt.append("\n【情境理解规则】");
            prompt.append("\n1. 如果情境中使用'Ta'和'你'：");
            prompt.append("\n   - 'Ta'指的是你（AI角色）");
            prompt.append("\n   - '你'指的是玩家（用户）");
            prompt.append("\n   - 情境是从玩家视角写的，你需要转换到自己的视角");
            prompt.append("\n   例如：'Ta摔倒了，你正要去扶Ta' → 你（AI）摔倒了，玩家要去扶你");
            prompt.append("\n         '忘记了你对象的生日' → 玩家忘记了你的生日");
            prompt.append("\n2. 如果情境中使用第一人称'我'：");
            prompt.append("\n   - '我'指的是你（AI角色）");
            prompt.append("\n   - 情境是从你的视角写的，直接理解即可");
            prompt.append("\n\n请严格按照以上规则理解情境，确保角色关系正确。\n");
        }
        
        if ("哄哄".equals(mode)) {
            prompt.append("你现在对用户有些生气或不满，需要用户来哄你。");
            prompt.append("请用自然、真实的语气表达你的情绪，不要太夸张，也不要太温和。");
        } else if ("追追".equals(mode)) {
            prompt.append("你现在对用户有些冷淡或陌生，用户想要追求你。");
            prompt.append("请用自然、真实的语气表达你的态度，不要太热情，也不要太冷漠。");
        }
        
        prompt.append("请只发一条消息，不要多说话。");
        
        return prompt.toString();
    }

    /**
     * 自定义人格会话创建后，让AI先发第一条消息（自我介绍）
     */
    @Override
    @Transactional
    public ChatDtos.ChatResponse initPersonaFirstMessage(Long sessionId, Long userId) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(sessionId, userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));
        
        if (!"persona".equals(session.getType())) {
            throw new IllegalArgumentException("不是自定义人格会话");
        }
        
        // 检查是否已经有消息
        List<ChatMessage> existingMessages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        if (!existingMessages.isEmpty()) {
            // 已经有消息，返回现有消息
            ChatDtos.ChatResponse resp = new ChatDtos.ChatResponse();
            resp.setSessionId(session.getId());
            resp.setAnswer("");
            resp.setMessages(existingMessages.stream().map(this::toDto).collect(Collectors.toList()));
            return resp;
        }
        
        // 构建系统提示词
        String systemPrompt = buildSystemPrompt("persona", session.getSystemPrompt(), session, "", false, false);
        String firstMessagePrompt = buildPersonaFirstMessagePrompt(session);
        String firstMessage = callModel(systemPrompt, firstMessagePrompt, new ArrayList<>());
        
        LocalDateTime now = LocalDateTime.now();
        
        // 保存AI的第一条消息
        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setSession(session);
        aiMsg.setRole("assistant");
        aiMsg.setContent(firstMessage);
        aiMsg.setCreateTime(now);
        messageRepository.save(aiMsg);
        // 更新Redis缓存
        updateRedisCache(userId, session);
        
        session.setUpdateTime(now);
        sessionRepository.save(session);
        
        ChatDtos.ChatResponse resp = new ChatDtos.ChatResponse();
        resp.setSessionId(session.getId());
        resp.setAnswer(firstMessage);
        List<ChatMessage> allMessages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        resp.setMessages(allMessages.stream().map(this::toDto).collect(Collectors.toList()));
        return resp;
    }

    /**
     * 构建自定义人格AI第一条消息的提示词（自我介绍）
     */
    private String buildPersonaFirstMessagePrompt(ChatSession session) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请根据你的人格设定，用符合你角色特点的语气，向用户做一个简洁的自我介绍。");
        prompt.append("\n\n【重要要求】");
        prompt.append("\n1. 仔细阅读角色设定，准确识别你的角色类型（动物、人物、物品等），并在自我介绍中保持一致。");
        prompt.append("\n2. 如果你的角色设定是动物（如\"一只猫\"、\"小狗\"等），你就说自己是这只动物，不要说自己是\"女生\"、\"男生\"等人类身份。");
        prompt.append("\n3. 如果你的角色设定是人物（如\"老师\"、\"朋友\"等），你可以说自己是\"女生\"、\"男生\"等人类身份。");
        prompt.append("\n4. 身份描述必须与角色设定完全一致，不能自相矛盾。例如：设定是\"一只猫\"，就不能说\"我是女生\"或\"我是男生\"，只能说\"我是一只猫\"或\"我是小猫\"。");
        prompt.append("\n5. 介绍你的身份、性格特点和擅长领域（如果有的话）");
        prompt.append("\n6. 语气要符合你的人格设定");
        prompt.append("\n7. 简洁明了，控制在100字以内");
        prompt.append("\n8. 可以表达对与用户交流的期待");
        prompt.append("\n9. 记住：你不是AI，不要提及任何关于AI或聊天助手的内容");
        prompt.append("\n10. 请只发一条消息，不要多说话。");
        
        return prompt.toString();
    }

    /**
     * 生成会话总结概括
     * 根据用户问题和AI回复，生成一个简洁的标题
     */
    private String generateSessionSummary(String userQuestion, String aiAnswer, String type) {
        try {
            StringBuilder prompt = new StringBuilder();
            prompt.append("请根据以下用户问题和AI回复，生成一个简洁的标题总结，要求：\n");
            prompt.append("1. 标题长度控制在15-30个汉字之间\n");
            prompt.append("2. 标题要准确概括问题的核心内容\n");
            prompt.append("3. 标题要简洁明了，适合作为会话标题\n");
            prompt.append("4. 只返回标题文字，不要包含任何其他说明或标点符号\n\n");
            prompt.append("用户问题：").append(userQuestion != null ? userQuestion : "").append("\n\n");
            // 只取AI回复的前500字，避免提示词过长
            if (aiAnswer != null && !aiAnswer.isEmpty()) {
                String aiAnswerPreview = aiAnswer.length() > 500 ? aiAnswer.substring(0, 500) + "..." : aiAnswer;
                prompt.append("AI回复：").append(aiAnswerPreview).append("\n\n");
            }
            prompt.append("请只返回标题，不要其他内容。");
            
            String summary = callModelForSummary(prompt.toString());
            // 清理返回的文本，只保留标题部分
            if (summary != null && !summary.trim().isEmpty()) {
                summary = summary.trim();
                summary = summary.replaceAll("^[\"'\"\"：:]+", "").replaceAll("[\"'\"\"：:]+$", "");
                // 限制长度
                if (summary.length() > 30) {
                    summary = summary.substring(0, 30);
                }
                return summary;
            }
        } catch (Exception e) {
            logger.error("【生成会话总结】失败 - 类型: {}, 错误: {}", type, e.getMessage());
        }
        return null;
    }

    /**
     * 调用AI生成总结
     */
    private String callModelForSummary(String prompt) {
        try {
            Prompt summaryPrompt = new Prompt(new UserMessage(prompt));
            ChatResponse response = chatModel.call(summaryPrompt);
            
            if (response == null || response.getResult() == null) {
                return null;
            }
            
            return response.getResult().getOutput().getContent().trim();
        } catch (Exception e) {
            logger.warn("【生成会话总结】调用失败: {}", e.getMessage());
            return null;
        }
    }

    @Override
    @Transactional
    public void renameSession(Long sessionId, Long userId, String newTitle) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(sessionId, userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));
        
        if (newTitle == null || newTitle.trim().isEmpty()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        
        String oldTitle = session.getTitle();
        session.setTitle(newTitle.trim());
        sessionRepository.save(session);
        logger.info("【重命名会话】成功 - 用户ID: {}, 会话ID: {}, 旧标题: {}, 新标题: {}", 
                userId, sessionId, oldTitle, newTitle);
    }

    @Override
    @Transactional
    public void deleteSession(Long sessionId, Long userId) {
        ChatSession session = sessionRepository.findByIdAndUserIdAndIsDelete(sessionId, userId, 0)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在或无权限访问"));
        
        // 逻辑删除会话
        session.setIsDelete(1);
        sessionRepository.save(session);
        
        // 逻辑删除该会话下的所有消息
        List<ChatMessage> messages = messageRepository.findBySessionAndIsDeleteOrderByCreateTimeAsc(session, 0);
        for (ChatMessage message : messages) {
            message.setIsDelete(1);
        }
        messageRepository.saveAll(messages);
        
        logger.info("【删除会话】成功 - 用户ID: {}, 会话ID: {}, 标题: {}, 删除消息数: {}", 
                userId, sessionId, session.getTitle(), messages.size());
    }

    /**
     * 检查用户是否在历史消息中表白过
     */
    private boolean checkUserConfession(List<ChatMessage> history) {
        if (history == null || history.isEmpty()) {
            return false;
        }
        for (ChatMessage msg : history) {
            if ("user".equals(msg.getRole()) && checkConfessionInText(msg.getContent())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检查文本中是否包含表白内容
     */
    private boolean checkConfessionInText(String text) {
        if (text == null || text.trim().isEmpty()) {
            return false;
        }
        // 检测常见的表白关键词
        String[] confessionKeywords = {
            "我喜欢你", "我爱你", "做我", "在一起", "做我女朋友", "做我男友", 
            "做我男友", "做我女友", "当我女朋友", "当我男友", "当我男友", "当我女友",
            "我们在一起", "我们交往", "我们谈恋爱", "我想和你", "我想和你在一起",
            "我喜欢你很久了", "我对你有感觉", "我对你有好感", "我想追你"
        };
        for (String keyword : confessionKeywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 检查用户是否询问开发者信息
     */
    private boolean isAskingAboutDeveloper(String userQuery) {
        if (userQuery == null || userQuery.trim().isEmpty()) {
            return false;
        }
        
        String query = userQuery.toLowerCase();
        String[] keywords = {
            "谁开发", "谁创造", "谁做的", "谁设计", "谁写的", "谁编的",
            "由谁开发", "由谁创造", "由谁做的", "由谁设计", "由谁写的",
            "是谁开发", "是谁创造", "是谁做的", "是谁设计", "是谁写的",
            "开发者", "开发团队", "开发人员", "创造者", "作者", "制作人",
            "你的开发者", "你的创造者", "你的作者", "你的制作人",
            "谁开发的你", "谁创造的你", "谁做的你", "谁设计的你"
        };
        
        for (String keyword : keywords) {
            if (query.contains(keyword)) {
                return true;
            }
        }
        
        return false;
    }

    @Override
    public void saveTempMessage(Long sessionId, Long userId, ChatMessage tempMessage) {
        try {
            String tempKey = getTempRedisKey(userId, sessionId);
            // 获取现有的临时消息列表
            @SuppressWarnings("unchecked")
            List<ChatMessage> tempMessages = (List<ChatMessage>) redisTemplate.opsForValue().get(tempKey);
            if (tempMessages == null) {
                tempMessages = new ArrayList<>();
            }
            
            // 关键修复：如果是AI占位消息，先清理所有旧的AI占位消息（确保每次发送消息时都能保存新的占位消息）
            if (tempMessage.getRole().equals("assistant") && 
                (tempMessage.getContent() == null || tempMessage.getContent().trim().isEmpty())) {
                // 移除所有旧的AI占位消息（content为空的assistant消息）
                int beforeSize = tempMessages.size();
                tempMessages.removeIf(msg -> msg.getRole().equals("assistant") && 
                    (msg.getContent() == null || msg.getContent().trim().isEmpty()));
                logger.info("【清理旧的AI占位消息】用户ID: {}, 会话ID: {}, 清理前: {}, 清理后: {}", 
                    userId, sessionId, beforeSize, tempMessages.size());
                // AI占位消息清理后，直接添加新的，不需要检查是否存在（因为已经清理了所有旧的）
                ChatMessage tempMsgCopy = new ChatMessage();
                tempMsgCopy.setId(tempMessage.getId());
                tempMsgCopy.setRole(tempMessage.getRole());
                tempMsgCopy.setContent(tempMessage.getContent());
                tempMsgCopy.setImageUrls(tempMessage.getImageUrls());
                tempMsgCopy.setCreateTime(tempMessage.getCreateTime());
                tempMsgCopy.setIsDelete(tempMessage.getIsDelete());
                tempMessages.add(tempMsgCopy);
                // 保存到Redis，设置30分钟过期
                redisTemplate.opsForValue().set(tempKey, tempMessages, REDIS_TEMP_EXPIRE_MINUTES, TimeUnit.MINUTES);
                logger.info("【临时AI占位消息保存成功】用户ID: {}, 会话ID: {}, 临时消息数: {}, Key: {}", 
                    userId, sessionId, tempMessages.size(), tempKey);
                return; // AI占位消息保存完成，直接返回
            }
            
            // 检查是否已存在相同的临时消息（用于更新已存在的消息）
            boolean exists = false;
            int existingIndex = -1;
            for (int i = 0; i < tempMessages.size(); i++) {
                ChatMessage existing = tempMessages.get(i);
                // 对于用户消息，通过ID或内容和时间匹配（支持更新已存在的消息）
                if (tempMessage.getRole().equals("user") && existing.getRole().equals("user")) {
                    // 方法1：通过ID匹配（更精确）
                    if (tempMessage.getId() != null && existing.getId() != null && 
                        tempMessage.getId().equals(existing.getId())) {
                        exists = true;
                        existingIndex = i;
                        logger.info("【找到已存在的临时用户消息（通过ID）】用户ID: {}, 会话ID: {}, 更新图片URL, ID: {}", 
                            userId, sessionId, tempMessage.getId());
                        break;
                    }
                    // 方法2：通过内容和时间匹配（兼容性检查）
                    if (tempMessage.getContent() != null && existing.getContent() != null &&
                        tempMessage.getContent().equals(existing.getContent()) &&
                        existing.getCreateTime() != null && tempMessage.getCreateTime() != null &&
                        Math.abs(existing.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC) - 
                                 tempMessage.getCreateTime().toEpochSecond(java.time.ZoneOffset.UTC)) < 10) {
                        exists = true;
                        existingIndex = i;
                        logger.info("【找到已存在的临时用户消息（通过内容）】用户ID: {}, 会话ID: {}, 更新图片URL, Content: {}", 
                            userId, sessionId, tempMessage.getContent().substring(0, Math.min(20, tempMessage.getContent().length())));
                        break;
                    }
                }
            }
            
            if (exists && existingIndex >= 0) {
                // 更新已存在的临时消息（主要用于更新图片URL）
                ChatMessage existing = tempMessages.get(existingIndex);
                // 如果新的消息有图片URL，更新它
                if (tempMessage.getImageUrls() != null && !tempMessage.getImageUrls().trim().isEmpty()) {
                    existing.setImageUrls(tempMessage.getImageUrls());
                    logger.info("【更新临时消息图片URL】用户ID: {}, 会话ID: {}, 图片URL: {}", 
                        userId, sessionId, tempMessage.getImageUrls());
                }
                // 保存到Redis，设置30分钟过期
                redisTemplate.opsForValue().set(tempKey, tempMessages, REDIS_TEMP_EXPIRE_MINUTES, TimeUnit.MINUTES);
                logger.info("【临时消息更新成功】用户ID: {}, 会话ID: {}, Role: {}, 临时消息数: {}, Key: {}", 
                    userId, sessionId, tempMessage.getRole(), tempMessages.size(), tempKey);
            } else {
                // 创建新的临时消息副本，不包含session引用（避免序列化问题）
                ChatMessage tempMsgCopy = new ChatMessage();
                tempMsgCopy.setId(tempMessage.getId());
                tempMsgCopy.setRole(tempMessage.getRole());
                tempMsgCopy.setContent(tempMessage.getContent());
                tempMsgCopy.setImageUrls(tempMessage.getImageUrls());
                tempMsgCopy.setCreateTime(tempMessage.getCreateTime());
                tempMsgCopy.setIsDelete(tempMessage.getIsDelete());
                // 不设置session，避免序列化整个session对象
                // 添加新的临时消息
                tempMessages.add(tempMsgCopy);
                // 保存到Redis，设置30分钟过期
                redisTemplate.opsForValue().set(tempKey, tempMessages, REDIS_TEMP_EXPIRE_MINUTES, TimeUnit.MINUTES);
                logger.info("【临时消息保存成功】用户ID: {}, 会话ID: {}, Role: {}, 临时消息数: {}, Key: {}", 
                    userId, sessionId, tempMessage.getRole(), tempMessages.size(), tempKey);
            }
        } catch (Exception e) {
            logger.error("【临时消息保存失败】用户ID: {}, 会话ID: {}, 错误: {}", userId, sessionId, e.getMessage(), e);
        }
    }

    @Override
    public List<ChatMessage> getTempMessages(Long sessionId, Long userId) {
        try {
            String tempKey = getTempRedisKey(userId, sessionId);
            @SuppressWarnings("unchecked")
            List<ChatMessage> tempMessages = (List<ChatMessage>) redisTemplate.opsForValue().get(tempKey);
            if (tempMessages != null && !tempMessages.isEmpty()) {
                logger.info("【临时消息获取成功】用户ID: {}, 会话ID: {}, 临时消息数: {}, Key: {}", userId, sessionId, tempMessages.size(), tempKey);
                return tempMessages;
            } else {
                logger.debug("【临时消息获取】用户ID: {}, 会话ID: {}, 无临时消息, Key: {}", userId, sessionId, tempKey);
            }
        } catch (Exception e) {
            logger.error("【临时消息获取失败】用户ID: {}, 会话ID: {}, 错误: {}", userId, sessionId, e.getMessage(), e);
        }
        return new ArrayList<>();
    }

    @Override
    public void deleteTempMessages(Long sessionId, Long userId) {
        try {
            String tempKey = getTempRedisKey(userId, sessionId);
            redisTemplate.delete(tempKey);
            logger.info("【临时消息删除】用户ID: {}, 会话ID: {}", userId, sessionId);
        } catch (Exception e) {
            logger.warn("【临时消息删除失败】用户ID: {}, 会话ID: {}, 错误: {}", userId, sessionId, e.getMessage());
        }
    }
}


