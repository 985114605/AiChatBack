package com.aichat.controller;

import com.aichat.dto.ChatDtos;
import com.aichat.entity.ChatMessage;
import com.aichat.entity.ChatSession;
import com.aichat.service.ChatService;
import com.aichat.util.AliOssUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import java.awt.Image;
import java.awt.image.BufferedImage;

@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger logger = LoggerFactory.getLogger(ChatController.class);

    private final ChatService chatService;
    private final AliOssUtil aliOssUtil;
    private final com.aichat.util.RequestUtil requestUtil;

    @Autowired
    public ChatController(ChatService chatService,
                          @Value("${sky.alioss.endpoint}") String endpoint,
                          @Value("${sky.alioss.access-key-id}") String accessKeyId,
                          @Value("${sky.alioss.access-key-secret}") String accessKeySecret,
                          @Value("${sky.alioss.bucket-name}") String bucketName,
                          com.aichat.util.RequestUtil requestUtil) {
        this.chatService = chatService;
        this.aliOssUtil = new AliOssUtil(endpoint, accessKeyId, accessKeySecret, bucketName);
        this.requestUtil = requestUtil;
    }

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 创建新会话（支持四种类型）
     */
    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody @Valid ChatDtos.CreateSessionRequest request,
                                             jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        ChatSession session = chatService.createSession(request, userId);
        logger.info("【创建会话】成功 - 用户ID: {}, 会话ID: {}, 类型: {}, 标题: {}", 
                userId, session.getId(), session.getType(), session.getTitle());
        Map<String, Object> result = new HashMap<>();
        result.put("id", session.getId());
        result.put("type", session.getType());
        result.put("title", session.getTitle());
        result.put("systemPrompt", session.getSystemPrompt());
        // 游戏相关字段
        result.put("gameDifficulty", session.getGameDifficulty());
        result.put("gameMode", session.getGameMode());
        result.put("gameTarget", session.getGameTarget());
        result.put("gameScenario", session.getGameScenario());
        result.put("gameValue", session.getGameValue());
        result.put("gameStatus", session.getGameStatus());
        result.put("victoryNotified", session.getVictoryNotified());
        result.put("createTime", session.getCreateTime());
        result.put("updateTime", session.getUpdateTime());
        return result;
    }

    /**
     * 根据类型获取会话列表
     */
    @GetMapping("/sessions")
    public List<ChatDtos.SessionSummary> listSessions(@RequestParam String type,
                                                       jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        List<ChatSession> sessions = chatService.listSessionsByType(type, userId);
        return sessions.stream().map(session -> {
            ChatDtos.SessionSummary dto = new ChatDtos.SessionSummary();
            dto.setId(session.getId());
            dto.setType(session.getType());
            dto.setTitle(session.getTitle());
            dto.setSystemPrompt(session.getSystemPrompt());
            // 游戏相关字段
            dto.setGameDifficulty(session.getGameDifficulty());
            dto.setGameMode(session.getGameMode());
            dto.setGameTarget(session.getGameTarget());
            dto.setGameScenario(session.getGameScenario());
            dto.setGameValue(session.getGameValue());
            dto.setGameStatus(session.getGameStatus());
            dto.setVictoryNotified(session.getVictoryNotified());
            dto.setCreateTime(session.getCreateTime());
            dto.setUpdateTime(session.getUpdateTime());
            return dto;
        }).collect(Collectors.toList());
    }

    /**
     * 获取某个会话的历史消息
     */
    @GetMapping("/sessions/{sessionId}/messages")
    public List<ChatDtos.ChatMessageDto> listMessages(@PathVariable Long sessionId,
                                                       jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        List<ChatMessage> messages = chatService.listMessages(sessionId, userId);
        return messages.stream().map(m -> {
            ChatDtos.ChatMessageDto dto = new ChatDtos.ChatMessageDto();
            dto.setId(m.getId());
            dto.setRole(m.getRole());
            dto.setContent(m.getContent());
            dto.setImageUrls(m.getImageUrls());
            dto.setCreateTime(m.getCreateTime());
            return dto;
        }).collect(Collectors.toList());
    }

    /**
     * 保存临时消息（用户发送消息但AI还未回复时）
     */
    @PostMapping("/sessions/{sessionId}/temp-messages")
    public Map<String, Object> saveTempMessage(@PathVariable Long sessionId,
                                                @RequestBody ChatDtos.ChatMessageDto messageDto,
                                                jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        ChatMessage tempMessage = new ChatMessage();
        // 生成临时ID（使用负数，避免与数据库ID冲突）
        Long tempId = null;
        if (messageDto.getId() != null) {
            tempId = messageDto.getId();
            // 如果ID是正数且很大（可能是时间戳），转换为负数
            if (tempId > 0 && tempId > 1000000000000L) {
                tempId = -tempId;
            }
        } else {
            tempId = -System.currentTimeMillis(); // 使用负数时间戳作为临时ID
        }
        tempMessage.setId(tempId);
        tempMessage.setRole(messageDto.getRole());
        tempMessage.setContent(messageDto.getContent());
        tempMessage.setImageUrls(messageDto.getImageUrls());
        // 使用服务器当前时间，而不是前端发送的时间，确保时间准确
        tempMessage.setCreateTime(java.time.LocalDateTime.now());
        chatService.saveTempMessage(sessionId, userId, tempMessage);
        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        return result;
    }

    /**
     * 发送消息并获取 AI 回复
     */
    @PostMapping("/chat")
    public ChatDtos.ChatResponse chat(@RequestBody @Valid ChatDtos.ChatRequest request,
                                       jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        String contentPreview = request.getContent() != null && request.getContent().length() > 50 
                ? request.getContent().substring(0, 50) + "..." 
                : request.getContent();
        logger.info("【用户发送消息】用户ID: {}, 会话ID: {}, 类型: {}, 内容预览: {}, 图片数量: {}", 
                userId, request.getSessionId(), request.getType(), contentPreview, 
                request.getImageUrls() != null ? request.getImageUrls().size() : 0);
        ChatDtos.ChatResponse response = chatService.chat(request, userId);
        String answerPreview = response.getAnswer() != null && response.getAnswer().length() > 100 
                ? response.getAnswer().substring(0, 100) + "..." 
                : response.getAnswer();
        logger.info("【AI回复消息】用户ID: {}, 会话ID: {}, 回复预览: {}", 
                userId, request.getSessionId(), answerPreview);
        return response;
    }

    /**
     * 图片上传接口，用于第三个图片识别 AI
     */
    @PostMapping(path = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(@RequestPart("files") List<MultipartFile> files) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("请上传图片文件");
        }
        if (files.size() > 5) {
            throw new IllegalArgumentException("一次最多上传 5 张图片");
        }

        // 检查文件大小（限制单个文件20MB，与Spring配置一致）
        long maxFileSize = 20 * 1024 * 1024; // 20MB
        // vision类型：视觉模型对图片大小有更严格限制，建议不超过5MB
        long maxVisionFileSize = 5 * 1024 * 1024; // 5MB（视觉模型推荐大小）
        
        for (MultipartFile file : files) {
            if (file.getSize() > maxFileSize) {
                throw new IllegalArgumentException("图片大小不能超过20MB，当前文件: " + 
                    (file.getOriginalFilename() != null ? file.getOriginalFilename() : "未知") + 
                    "，大小: " + (file.getSize() / 1024 / 1024) + "MB");
            }
        }

        logger.info("【上传图片】开始上传 - 图片数量: {}", files.size());

        List<String> urls = new ArrayList<>();
        for (MultipartFile file : files) {
            try {
                String original = file.getOriginalFilename();
                String ext = "";
                if (original != null && original.contains(".")) {
                    ext = original.substring(original.lastIndexOf("."));
                }
                
                byte[] imageBytes = file.getBytes();
                long originalSize = imageBytes.length;
                
                // 如果图片超过5MB，自动压缩
                if (originalSize > maxVisionFileSize) {
                    logger.info("【图片压缩】图片过大（{}KB），开始压缩 - 文件名: {}", 
                        originalSize / 1024, original);
                    imageBytes = compressImage(imageBytes, maxVisionFileSize);
                    logger.info("【图片压缩】压缩完成 - 原始大小: {}KB, 压缩后大小: {}KB", 
                        originalSize / 1024, imageBytes.length / 1024);
                }
                
                String objectName = "aichat/vision/" + UUID.randomUUID() + ext;
                String url = aliOssUtil.upload(imageBytes, objectName);
                urls.add(url);
                logger.info("【上传图片】单张上传成功 - 文件名: {}, 大小: {}KB, URL: {}", 
                    original, imageBytes.length / 1024, url);
            } catch (Exception e) {
                logger.error("【上传图片】单张上传失败 - 文件名: {}, 错误: {}", 
                    file.getOriginalFilename(), e.getMessage());
                throw new RuntimeException("上传到 OSS 失败: " + e.getMessage(), e);
            }
        }

        logger.info("【上传图片】全部上传成功 - 上传数量: {}, 返回URL数量: {}", files.size(), urls.size());

        Map<String, Object> result = new HashMap<>();
        result.put("urls", urls);
        return result;
    }

    /**
     * 游戏会话：让AI先发第一条消息
     */
    @PostMapping("/sessions/{sessionId}/game/init")
    public ChatDtos.ChatResponse initGameFirstMessage(@PathVariable Long sessionId,
                                                       jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        logger.info("【初始化游戏会话】用户ID: {}, 会话ID: {}", userId, sessionId);
        return chatService.initGameFirstMessage(sessionId, userId);
    }

    /**
     * 自定义人格会话：让AI先发第一条消息（自我介绍）
     */
    @PostMapping("/sessions/{sessionId}/persona/init")
    public ChatDtos.ChatResponse initPersonaFirstMessage(@PathVariable Long sessionId,
                                                          jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        logger.info("【初始化自定义人格会话】用户ID: {}, 会话ID: {}", userId, sessionId);
        return chatService.initPersonaFirstMessage(sessionId, userId);
    }

    /**
     * 重命名会话标题
     */
    @PutMapping("/sessions/{sessionId}/title")
    public Map<String, Object> renameSession(@PathVariable Long sessionId,
                                               @RequestBody Map<String, String> request,
                                               jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        String newTitle = request.get("title");
        if (newTitle == null || newTitle.trim().isEmpty()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        chatService.renameSession(sessionId, userId, newTitle);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("msg", "重命名成功");
        return result;
    }

    /**
     * 逻辑删除会话
     */
    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, Object> deleteSession(@PathVariable Long sessionId,
                                               jakarta.servlet.http.HttpServletRequest httpRequest) {
        Long userId = requestUtil.getUserIdFromRequest(httpRequest);
        if (userId == null) {
            throw new IllegalArgumentException("未登录或token无效");
        }
        chatService.deleteSession(sessionId, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("msg", "删除成功");
        return result;
    }

    /**
     * 压缩图片，使其大小不超过目标大小（5MB）
     * 
     * @param imageBytes 原始图片字节数组
     * @param targetSizeBytes 目标大小（字节）
     * @return 压缩后的图片字节数组
     */
    private byte[] compressImage(byte[] imageBytes, long targetSizeBytes) {
        try {
            // 读取原始图片
            BufferedImage originalImage = ImageIO.read(new java.io.ByteArrayInputStream(imageBytes));
            if (originalImage == null) {
                logger.warn("【图片压缩】无法读取图片，返回原始数据");
                return imageBytes;
            }
            
            int originalWidth = originalImage.getWidth();
            int originalHeight = originalImage.getHeight();
            
            // 先尝试只降低质量，不改变尺寸
            float quality = 0.8f;
            byte[] compressedBytes = null;
            
            // 第一步：尝试只降低质量（最多尝试5次）
            for (int i = 0; i < 5; i++) {
                compressedBytes = compressWithQuality(originalImage, quality);
                if (compressedBytes != null && compressedBytes.length <= targetSizeBytes) {
                    logger.info("【图片压缩】通过质量压缩成功 - 质量: {}, 大小: {}KB", 
                        quality, compressedBytes.length / 1024);
                    return compressedBytes;
                }
                quality -= 0.15f;
                if (quality < 0.3f) break;
            }
            
            // 第二步：如果质量压缩不够，尝试缩小尺寸
            double scale = 0.8; // 从80%开始
            for (int i = 0; i < 5; i++) {
                int newWidth = (int) (originalWidth * scale);
                int newHeight = (int) (originalHeight * scale);
                
                // 确保最小尺寸
                if (newWidth < 200) newWidth = 200;
                if (newHeight < 200) newHeight = 200;
                
                BufferedImage resizedImage = resizeImage(originalImage, newWidth, newHeight);
                compressedBytes = compressWithQuality(resizedImage, 0.7f); // 使用中等质量
                
                if (compressedBytes != null && compressedBytes.length <= targetSizeBytes) {
                    logger.info("【图片压缩】通过尺寸+质量压缩成功 - 尺寸: {}x{}, 大小: {}KB", 
                        newWidth, newHeight, compressedBytes.length / 1024);
                    return compressedBytes;
                }
                
                scale -= 0.15;
                if (scale < 0.3) break;
            }
            
            // 如果还是太大，返回最后一次压缩的结果
            if (compressedBytes != null) {
                logger.warn("【图片压缩】无法压缩到目标大小（{}KB），返回最佳压缩结果（{}KB）", 
                    targetSizeBytes / 1024, compressedBytes.length / 1024);
                return compressedBytes;
            }
            
            logger.warn("【图片压缩】压缩失败，返回原始数据");
            return imageBytes;
            
        } catch (Exception e) {
            logger.error("【图片压缩】压缩过程出错: {}", e.getMessage(), e);
            return imageBytes;
        }
    }
    
    /**
     * 使用指定质量压缩图片
     */
    private byte[] compressWithQuality(BufferedImage image, float quality) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            javax.imageio.ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
            javax.imageio.stream.ImageOutputStream ios = ImageIO.createImageOutputStream(baos);
            writer.setOutput(ios);
            
            javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
            }
            
            writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
            writer.dispose();
            ios.close();
            
            return baos.toByteArray();
        } catch (Exception e) {
            logger.error("【图片压缩】质量压缩失败: {}", e.getMessage());
            return null;
        }
    }
    
    /**
     * 缩放图片
     */
    private BufferedImage resizeImage(BufferedImage originalImage, int targetWidth, int targetHeight) {
        Image scaledImage = originalImage.getScaledInstance(targetWidth, targetHeight, Image.SCALE_SMOOTH);
        BufferedImage bufferedImage = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        bufferedImage.getGraphics().drawImage(scaledImage, 0, 0, null);
        return bufferedImage;
    }

    /**
     * 简单健康检查，方便前端判断后端是否启动
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> map = new HashMap<>();
        map.put("status", "UP");
        map.put("time", TIME_FORMATTER.format(java.time.LocalDateTime.now()));
        map.put("app", "AiChat Backend");
        return map;
    }
}


