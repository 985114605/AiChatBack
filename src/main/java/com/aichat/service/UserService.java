package com.aichat.service;

import com.aichat.entity.User;
import com.aichat.repository.UserRepository;
import com.aichat.util.AliOssUtil;
import com.aichat.util.JwtUtil;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.UUID;

@Service
public class UserService {

    private static final Logger logger = LoggerFactory.getLogger(UserService.class);

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private EmailVerificationService emailVerificationService;

    @Value("${sky.alioss.endpoint}")
    private String ossEndpoint;

    @Value("${sky.alioss.access-key-id}")
    private String ossAccessKeyId;

    @Value("${sky.alioss.access-key-secret}")
    private String ossAccessKeySecret;

    @Value("${sky.alioss.bucket-name}")
    private String ossBucketName;

    public Optional<User> findByUsername(String username) {
        return userRepository.findByUsername(username);
    }

    public Optional<User> findByEmail(String email) {
        return userRepository.findByEmail(email);
    }

    public boolean existsByUsername(String username) {
        return userRepository.existsByUsername(username);
    }

    public boolean existsByEmail(String email) {
        return userRepository.existsByEmail(email);
    }

    @Transactional
    public User register(String username, String name, String password, String email, String emailCode) {
        // 验证邮箱验证码
        if (!emailVerificationService.validateCode(email, EmailVerificationService.SCENE_REGISTER, emailCode, true)) {
            throw new RuntimeException("邮箱验证码错误或已过期");
        }

        // 检查账号和邮箱是否已存在
        if (userRepository.existsByUsername(username)) {
            throw new RuntimeException("该账号已被使用");
        }
        if (userRepository.existsByEmail(email)) {
            throw new RuntimeException("该邮箱已被使用");
        }

        // 创建用户
        User user = new User();
        user.setUsername(username);
        user.setName(name);
        // 使用 BCrypt 加密密码
        user.setPassword(passwordEncoder.encode(password));
        user.setEmail(email);

        User savedUser = userRepository.save(user);
        logger.info("【用户注册-服务层】成功创建用户 - 用户ID: {}, 账号: {}, 用户名: {}, 邮箱: {}", 
                savedUser.getId(), savedUser.getUsername(), savedUser.getName(), savedUser.getEmail());
        return savedUser;
    }

    public String loginByPassword(String username, String password) {
        Optional<User> userOpt = userRepository.findByUsername(username);
        if (userOpt.isEmpty()) {
            throw new RuntimeException("账号或密码不正确");
        }

        User user = userOpt.get();
        // 验证密码（使用 BCrypt）
        if (!passwordEncoder.matches(password, user.getPassword())) {
            throw new RuntimeException("账号或密码不正确");
        }

        // 生成 JWT token（12小时过期）
        return jwtUtil.generateToken(user.getId(), user.getUsername());
    }

    public String loginByEmail(String email, String emailCode) {
        // 验证邮箱验证码
        if (!emailVerificationService.validateCode(email, EmailVerificationService.SCENE_LOGIN, emailCode, true)) {
            throw new RuntimeException("邮箱验证码错误或已过期");
        }

        Optional<User> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            throw new RuntimeException("该邮箱未绑定任何账号");
        }

        User user = userOpt.get();
        // 生成 JWT token
        return jwtUtil.generateToken(user.getId(), user.getUsername());
    }

    @Transactional
    public void resetPassword(String email, String emailCode, String newPassword) {
        // 验证邮箱验证码
        if (!emailVerificationService.validateCode(email, EmailVerificationService.SCENE_RESET_PASSWORD, emailCode, true)) {
            throw new RuntimeException("邮箱验证码错误或已过期");
        }

        Optional<User> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty()) {
            throw new RuntimeException("该邮箱未绑定任何账号");
        }

        User user = userOpt.get();
        // 使用 BCrypt 加密新密码
        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);
    }

    public User findById(Long id) {
        return userRepository.findById(id).orElse(null);
    }

    @Transactional
    public void updateUserInfo(Long userId, String name, String username, String img) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("用户不存在"));
        
        if (StringUtils.isNotBlank(name)) {
            user.setName(name);
        }
        if (StringUtils.isNotBlank(username)) {
            // 检查账号是否已被其他用户使用
            Optional<User> existingUser = userRepository.findByUsername(username);
            if (existingUser.isPresent() && !existingUser.get().getId().equals(userId)) {
                throw new RuntimeException("该账号已被使用");
            }
            user.setUsername(username);
        }
        if (StringUtils.isNotBlank(img)) {
            user.setImg(img);
        }
        userRepository.save(user);
    }

    public String uploadAvatar(Long userId, MultipartFile file) {
        try {
            // 验证文件类型
            String originalFilename = file.getOriginalFilename();
            if (originalFilename == null || !originalFilename.matches(".*\\.(jpg|jpeg|png|gif|bmp)$")) {
                throw new RuntimeException("只支持jpg、jpeg、png、gif、bmp格式的图片");
            }
            
            // 验证文件大小（限制5MB）
            if (file.getSize() > 5 * 1024 * 1024) {
                throw new RuntimeException("图片大小不能超过5MB");
            }
            
            // 上传到OSS
            String extension = originalFilename.substring(originalFilename.lastIndexOf("."));
            String objectName = "aichat/avatar/" + UUID.randomUUID() + extension;
            AliOssUtil aliOssUtil = new AliOssUtil(ossEndpoint, ossAccessKeyId, ossAccessKeySecret, ossBucketName);
            String url = aliOssUtil.upload(file.getBytes(), objectName);
            
            // 更新用户头像
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new RuntimeException("用户不存在"));
            user.setImg(url);
            userRepository.save(user);
            
            return url;
        } catch (Exception e) {
            throw new RuntimeException("上传头像失败: " + e.getMessage());
        }
    }

    @Transactional
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("用户不存在"));
        
        // 验证旧密码
        if (!passwordEncoder.matches(oldPassword, user.getPassword())) {
            throw new RuntimeException("旧密码不正确");
        }
        
        // 更新密码
        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);
    }

    @Transactional
    public void updateEmail(Long userId, String newEmail) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("用户不存在"));
        
        // 检查邮箱是否已被其他用户使用
        Optional<User> existingUser = userRepository.findByEmail(newEmail);
        if (existingUser.isPresent() && !existingUser.get().getId().equals(userId)) {
            throw new RuntimeException("该邮箱已被使用");
        }
        
        user.setEmail(newEmail);
        userRepository.save(user);
    }
}

