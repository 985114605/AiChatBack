package com.aichat.controller;

import com.aichat.dto.AuthDtos;
import com.aichat.entity.User;
import com.aichat.service.EmailVerificationService;
import com.aichat.service.UserService;
import com.aichat.util.RequestUtil;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

@RestController
@RequestMapping("/auth")
@CrossOrigin(origins = "*")
public class AuthController {

    private static final Logger logger = LoggerFactory.getLogger(AuthController.class);

    @Autowired
    private UserService userService;

    @Autowired
    private EmailVerificationService emailVerificationService;

    @Autowired
    private RequestUtil requestUtil;

    private final Random random = new Random();

    /**
     * 生成4位验证码（字母或数字）
     */
    @GetMapping("/captcha")
    public AuthDtos.AuthResponse generateCaptcha() {
        try {
            String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            StringBuilder code = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                code.append(chars.charAt(random.nextInt(chars.length())));
            }
            String captcha = code.toString();
            String key = String.valueOf(System.currentTimeMillis());

            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "验证码生成成功");
            response.setCaptcha(captcha);
            response.setKey(key);
            logger.info("【图形验证码生成】成功生成验证码，key: {}", key);
            return response;
        } catch (Exception e) {
            logger.error("【图形验证码生成】失败: {}", e.getMessage());
            return new AuthDtos.AuthResponse(1, "生成验证码失败: " + e.getMessage());
        }
    }

    /**
     * 发送邮箱验证码
     */
    @PostMapping("/sendEmailCode")
    public AuthDtos.AuthResponse sendEmailCode(@RequestBody Map<String, String> request) {
        try {
            String email = request.get("email");
            String scene = request.get("scene"); // register, login, reset_password, change_email

            if (StringUtils.isBlank(email) || StringUtils.isBlank(scene)) {
                return new AuthDtos.AuthResponse(1, "邮箱和场景不能为空");
            }

            // 验证邮箱格式
            if (!email.matches("^[A-Za-z0-9+_.-]+@(.+)$")) {
                return new AuthDtos.AuthResponse(1, "邮箱格式不正确");
            }

            // 除了注册场景，其他场景都需要先检查邮箱是否存在
            if (!EmailVerificationService.SCENE_REGISTER.equals(scene)) {
                if (!userService.existsByEmail(email)) {
                    logger.warn("【发送邮箱验证码】邮箱未注册 - 场景: {}, 邮箱: {}", scene, email);
                    return new AuthDtos.AuthResponse(1, "该邮箱未注册！");
                }
            }

            emailVerificationService.sendVerificationCode(email, scene);
            String sceneText = getSceneText(scene);
            logger.info("【发送邮箱验证码】成功 - 场景: {} ({}), 邮箱: {}", scene, sceneText, email);
            return new AuthDtos.AuthResponse(0, "验证码已发送，请查收邮箱");
        } catch (Exception e) {
            String errorMsg = e.getMessage();
            String email = request.get("email");
            String scene = request.get("scene");
            logger.error("【发送邮箱验证码】失败 - 场景: {}, 邮箱: {}, 错误: {}", scene, email, errorMsg);
            if (errorMsg != null && errorMsg.contains("Redis")) {
                return new AuthDtos.AuthResponse(1, "发送验证码失败: Unable to connect to Redis");
            }
            return new AuthDtos.AuthResponse(1, "发送验证码失败: " + errorMsg);
        }
    }

    private String getSceneText(String scene) {
        if (EmailVerificationService.SCENE_REGISTER.equals(scene)) {
            return "账号注册";
        } else if (EmailVerificationService.SCENE_LOGIN.equals(scene)) {
            return "邮箱登录";
        } else if (EmailVerificationService.SCENE_RESET_PASSWORD.equals(scene)) {
            return "找回密码";
        } else if (EmailVerificationService.SCENE_CHANGE_EMAIL.equals(scene)) {
            return "修改邮箱";
        }
        return "未知场景";
    }

    /**
     * 检查字段唯一性（账号或邮箱）
     */
    @PostMapping("/checkUnique")
    public AuthDtos.CheckUniqueResponse checkUnique(@RequestBody AuthDtos.CheckUniqueRequest request) {
        String fieldType = request.getFieldType();
        String fieldValue = request.getFieldValue();

        if (StringUtils.isBlank(fieldType) || StringUtils.isBlank(fieldValue)) {
            return new AuthDtos.CheckUniqueResponse(1, "参数不能为空", null);
        }

        boolean duplicate = false;
        String message = "";

        if ("username".equals(fieldType)) {
            duplicate = userService.existsByUsername(fieldValue);
            message = duplicate ? "该账号已被使用" : "";
        } else if ("email".equals(fieldType)) {
            duplicate = userService.existsByEmail(fieldValue);
            message = duplicate ? "该邮箱已被使用" : "";
        } else {
            return new AuthDtos.CheckUniqueResponse(1, "不支持的字段类型", null);
        }

        return new AuthDtos.CheckUniqueResponse(0, message, duplicate);
    }

    /**
     * 用户注册
     */
    @PostMapping("/register")
    public AuthDtos.AuthResponse register(@RequestBody AuthDtos.RegisterRequest request) {
        try {
            // 验证必填字段
            if (StringUtils.isBlank(request.getUsername())) {
                return new AuthDtos.AuthResponse(1, "账号不能为空");
            }
            if (StringUtils.isBlank(request.getName())) {
                return new AuthDtos.AuthResponse(1, "用户名不能为空");
            }
            if (StringUtils.isBlank(request.getPassword())) {
                return new AuthDtos.AuthResponse(1, "密码不能为空");
            }
            if (StringUtils.isBlank(request.getConfirmPassword())) {
                return new AuthDtos.AuthResponse(1, "确认密码不能为空");
            }
            if (StringUtils.isBlank(request.getEmail())) {
                return new AuthDtos.AuthResponse(1, "邮箱不能为空");
            }
            if (StringUtils.isBlank(request.getEmailCode())) {
                return new AuthDtos.AuthResponse(1, "邮箱验证码不能为空");
            }

            // 验证密码一致性
            if (!request.getPassword().equals(request.getConfirmPassword())) {
                return new AuthDtos.AuthResponse(1, "两次输入的密码不一致");
            }

            // 验证密码长度
            if (request.getPassword().length() < 8) {
                return new AuthDtos.AuthResponse(1, "密码长度至少为8个字符");
            }

            // 注册用户
            User user = userService.register(
                request.getUsername(),
                request.getName(),
                request.getPassword(),
                request.getEmail(),
                request.getEmailCode()
            );

            // 生成 JWT token
            String token = userService.loginByPassword(user.getUsername(), request.getPassword());

            logger.info("【用户注册】成功 - 用户ID: {}, 账号: {}, 用户名: {}, 邮箱: {}", 
                    user.getId(), user.getUsername(), user.getName(), user.getEmail());

            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "注册成功");
            response.setToken(token);
            response.setUserId(user.getId());
            response.setUsername(user.getUsername());
            response.setName(user.getName());
            response.setData(user.getImg()); // 返回头像URL
            return response;
        } catch (Exception e) {
            logger.error("【用户注册】失败 - 账号: {}, 邮箱: {}, 错误: {}", 
                    request.getUsername(), request.getEmail(), e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 密码登录
     */
    @PostMapping("/login")
    public AuthDtos.AuthResponse login(@RequestBody AuthDtos.LoginRequest request) {
        try {
            if (StringUtils.isBlank(request.getUsername())) {
                return new AuthDtos.AuthResponse(1, "账号不能为空");
            }
            if (StringUtils.isBlank(request.getPassword())) {
                return new AuthDtos.AuthResponse(1, "密码不能为空");
            }
            // 图形验证码已改为前端校验，这里不再强制校验验证码

            // 登录
            String token = userService.loginByPassword(request.getUsername(), request.getPassword());
            User user = userService.findByUsername(request.getUsername()).orElse(null);

            if (user == null) {
                logger.warn("【密码登录】失败 - 账号不存在: {}", request.getUsername());
                return new AuthDtos.AuthResponse(1, "账号或密码不正确");
            }

            logger.info("【密码登录】成功 - 用户ID: {}, 账号: {}, 用户名: {}", 
                    user.getId(), user.getUsername(), user.getName());

            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "登录成功");
            response.setToken(token);
            response.setUserId(user.getId());
            response.setUsername(user.getUsername());
            response.setName(user.getName());
            response.setData(user.getImg()); // 返回头像URL
            return response;
        } catch (Exception e) {
            logger.error("【密码登录】失败 - 账号: {}, 错误: {}", request.getUsername(), e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 邮箱登录
     */
    @PostMapping("/emailLogin")
    public AuthDtos.AuthResponse emailLogin(@RequestBody AuthDtos.LoginRequest request) {
        try {
            if (StringUtils.isBlank(request.getEmail())) {
                return new AuthDtos.AuthResponse(1, "邮箱不能为空");
            }
            if (StringUtils.isBlank(request.getEmailCode())) {
                return new AuthDtos.AuthResponse(1, "邮箱验证码不能为空");
            }

            // 登录
            String token = userService.loginByEmail(request.getEmail(), request.getEmailCode());
            User user = userService.findByEmail(request.getEmail()).orElse(null);

            if (user == null) {
                logger.warn("【邮箱登录】失败 - 邮箱未绑定账号: {}", request.getEmail());
                return new AuthDtos.AuthResponse(1, "该邮箱未绑定任何账号");
            }

            logger.info("【邮箱登录】成功 - 用户ID: {}, 账号: {}, 用户名: {}, 邮箱: {}", 
                    user.getId(), user.getUsername(), user.getName(), user.getEmail());

            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "登录成功");
            response.setToken(token);
            response.setUserId(user.getId());
            response.setUsername(user.getUsername());
            response.setName(user.getName());
            response.setData(user.getImg()); // 返回头像URL
            return response;
        } catch (Exception e) {
            logger.error("【邮箱登录】失败 - 邮箱: {}, 错误: {}", request.getEmail(), e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 发送找回密码邮箱验证码
     */
    @PostMapping("/forgot/sendEmailCode")
    public AuthDtos.AuthResponse sendForgotEmailCode(@RequestBody Map<String, String> request) {
        String email = request.get("email");

        if (StringUtils.isBlank(email)) {
            return new AuthDtos.AuthResponse(1, "邮箱不能为空");
        }

        // 检查邮箱是否存在
        if (!userService.existsByEmail(email)) {
            logger.warn("【发送找回密码验证码】邮箱未注册: {}", email);
            return new AuthDtos.AuthResponse(1, "该邮箱未注册！");
        }

        try {
            emailVerificationService.sendVerificationCode(email, EmailVerificationService.SCENE_RESET_PASSWORD);
            logger.info("【发送找回密码验证码】成功 - 邮箱: {}", email);
            return new AuthDtos.AuthResponse(0, "验证码已发送，请查收邮箱");
        } catch (Exception e) {
            logger.error("【发送找回密码验证码】失败 - 邮箱: {}, 错误: {}", email, e.getMessage());
            return new AuthDtos.AuthResponse(1, "发送验证码失败: " + e.getMessage());
        }
    }

    /**
     * 找回密码
     */
    @PostMapping("/forgot/resetPassword")
    public AuthDtos.AuthResponse resetPassword(@RequestBody AuthDtos.ForgotPasswordRequest request) {
        try {
            if (StringUtils.isBlank(request.getEmail())) {
                return new AuthDtos.AuthResponse(1, "邮箱不能为空");
            }
            if (StringUtils.isBlank(request.getEmailCode())) {
                return new AuthDtos.AuthResponse(1, "邮箱验证码不能为空");
            }
            if (StringUtils.isBlank(request.getNewPassword())) {
                return new AuthDtos.AuthResponse(1, "新密码不能为空");
            }
            if (StringUtils.isBlank(request.getConfirmPassword())) {
                return new AuthDtos.AuthResponse(1, "确认密码不能为空");
            }

            // 验证密码一致性
            if (!request.getNewPassword().equals(request.getConfirmPassword())) {
                return new AuthDtos.AuthResponse(1, "两次输入的密码不一致");
            }

            // 验证密码长度
            if (request.getNewPassword().length() < 8) {
                return new AuthDtos.AuthResponse(1, "密码长度至少为8个字符");
            }

            // 重置密码
            userService.resetPassword(request.getEmail(), request.getEmailCode(), request.getNewPassword());
            
            User user = userService.findByEmail(request.getEmail()).orElse(null);
            if (user != null) {
                logger.info("【找回密码】成功 - 用户ID: {}, 账号: {}, 邮箱: {}", 
                        user.getId(), user.getUsername(), user.getEmail());
            }

            return new AuthDtos.AuthResponse(0, "密码修改成功");
        } catch (Exception e) {
            logger.error("【找回密码】失败 - 邮箱: {}, 错误: {}", request.getEmail(), e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 获取当前用户信息
     */
    @GetMapping("/user/info")
    public AuthDtos.AuthResponse getUserInfo(jakarta.servlet.http.HttpServletRequest request) {
        try {
            Long userId = requestUtil.getUserIdFromRequest(request);
            if (userId == null) {
                return new AuthDtos.AuthResponse(1, "未登录或token无效");
            }
            User user = userService.findById(userId);
            if (user == null) {
                return new AuthDtos.AuthResponse(1, "用户不存在");
            }
            Map<String, Object> userData = new HashMap<>();
            userData.put("id", user.getId());
            userData.put("username", user.getUsername());
            userData.put("name", user.getName());
            userData.put("email", user.getEmail());
            userData.put("img", user.getImg());
            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "获取成功");
            response.setData(userData);
            return response;
        } catch (Exception e) {
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 更新用户信息
     */
    @PutMapping("/user/info")
    public AuthDtos.AuthResponse updateUserInfo(@RequestBody Map<String, String> request,
                                                jakarta.servlet.http.HttpServletRequest httpRequest) {
        try {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            if (userId == null) {
                return new AuthDtos.AuthResponse(1, "未登录或token无效");
            }
            User user = userService.findById(userId);
            String oldName = user != null ? user.getName() : null;
            String oldUsername = user != null ? user.getUsername() : null;
            
            userService.updateUserInfo(userId, request.get("name"), request.get("username"), request.get("img"));
            
            User updatedUser = userService.findById(userId);
            logger.info("【更新用户信息】成功 - 用户ID: {}, 用户名: {} -> {}, 账号: {} -> {}", 
                    userId, oldName, updatedUser.getName(), oldUsername, updatedUser.getUsername());
            
            return new AuthDtos.AuthResponse(0, "更新成功");
        } catch (Exception e) {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            logger.error("【更新用户信息】失败 - 用户ID: {}, 错误: {}", userId, e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 上传头像
     */
    @PostMapping("/user/avatar")
    public AuthDtos.AuthResponse uploadAvatar(@RequestPart("file") org.springframework.web.multipart.MultipartFile file,
                                               jakarta.servlet.http.HttpServletRequest httpRequest) {
        try {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            if (userId == null) {
                return new AuthDtos.AuthResponse(1, "未登录或token无效");
            }
            if (file == null || file.isEmpty()) {
                return new AuthDtos.AuthResponse(1, "请选择图片文件");
            }
            String url = userService.uploadAvatar(userId, file);
            User user = userService.findById(userId);
            logger.info("【上传头像】成功 - 用户ID: {}, 账号: {}, 头像URL: {}", 
                    userId, user != null ? user.getUsername() : "未知", url);
            
            Map<String, Object> data = new HashMap<>();
            data.put("url", url);
            AuthDtos.AuthResponse response = new AuthDtos.AuthResponse(0, "上传成功");
            response.setData(data);
            return response;
        } catch (Exception e) {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            logger.error("【上传头像】失败 - 用户ID: {}, 文件名: {}, 错误: {}", 
                    userId, file != null ? file.getOriginalFilename() : "未知", e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 修改密码
     */
    @PostMapping("/user/changePassword")
    public AuthDtos.AuthResponse changePassword(@RequestBody Map<String, String> request,
                                                  jakarta.servlet.http.HttpServletRequest httpRequest) {
        try {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            if (userId == null) {
                return new AuthDtos.AuthResponse(1, "未登录或token无效");
            }
            String oldPassword = request.get("oldPassword");
            String newPassword = request.get("newPassword");
            String confirmPassword = request.get("confirmPassword");
            if (StringUtils.isBlank(oldPassword)) {
                return new AuthDtos.AuthResponse(1, "旧密码不能为空");
            }
            if (StringUtils.isBlank(newPassword)) {
                return new AuthDtos.AuthResponse(1, "新密码不能为空");
            }
            if (newPassword.length() < 8) {
                return new AuthDtos.AuthResponse(1, "新密码长度至少为8个字符");
            }
            if (!newPassword.equals(confirmPassword)) {
                return new AuthDtos.AuthResponse(1, "两次输入的密码不一致");
            }
            User user = userService.findById(userId);
            userService.changePassword(userId, oldPassword, newPassword);
            logger.info("【修改密码】成功 - 用户ID: {}, 账号: {}", 
                    userId, user != null ? user.getUsername() : "未知");
            return new AuthDtos.AuthResponse(0, "密码修改成功");
        } catch (Exception e) {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            logger.error("【修改密码】失败 - 用户ID: {}, 错误: {}", userId, e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }

    /**
     * 修改邮箱
     */
    @PostMapping("/user/changeEmail")
    public AuthDtos.AuthResponse changeEmail(@RequestBody Map<String, String> request,
                                              jakarta.servlet.http.HttpServletRequest httpRequest) {
        try {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            if (userId == null) {
                return new AuthDtos.AuthResponse(1, "未登录或token无效");
            }
            String email = request.get("email");
            String code = request.get("code");
            String newEmail = request.get("newEmail");
            String newEmailCode = request.get("newEmailCode");
            
            // 如果有新邮箱和新邮箱验证码，说明是第二步：验证新邮箱并修改
            if (StringUtils.isNotBlank(newEmail) && StringUtils.isNotBlank(newEmailCode)) {
                if (!newEmail.matches("^[A-Za-z0-9+_.-]+@(.+)$")) {
                    return new AuthDtos.AuthResponse(1, "新邮箱格式不正确");
                }
                if (userService.existsByEmail(newEmail)) {
                    return new AuthDtos.AuthResponse(1, "该邮箱已被使用");
                }
                // 验证新邮箱的验证码
                boolean newEmailValid = emailVerificationService.validateCode(newEmail, EmailVerificationService.SCENE_CHANGE_EMAIL, newEmailCode, true);
                if (!newEmailValid) {
                    return new AuthDtos.AuthResponse(1, "新邮箱验证码错误或已过期");
                }
                // 更新邮箱
                User user = userService.findById(userId);
                String oldEmail = user != null ? user.getEmail() : null;
                userService.updateEmail(userId, newEmail);
                logger.info("【修改邮箱】成功 - 用户ID: {}, 账号: {}, 旧邮箱: {}, 新邮箱: {}", 
                        userId, user != null ? user.getUsername() : "未知", oldEmail, newEmail);
                return new AuthDtos.AuthResponse(0, "邮箱修改成功");
            }
            
            // 否则是第一步：验证当前邮箱
            if (StringUtils.isBlank(email)) {
                return new AuthDtos.AuthResponse(1, "当前邮箱不能为空");
            }
            if (StringUtils.isBlank(code)) {
                return new AuthDtos.AuthResponse(1, "验证码不能为空");
            }
            // 验证当前邮箱的验证码
            // 注意：这里使用 "change_email" 字符串，因为前端传递的是这个值
            boolean valid = emailVerificationService.validateCode(email, "change_email", code, false); // 不删除，因为可能还需要用
            if (!valid) {
                logger.warn("【修改邮箱-验证当前邮箱】验证码错误 - 用户ID: {}, 邮箱: {}", userId, email);
                return new AuthDtos.AuthResponse(1, "验证码错误或已过期");
            }
            logger.info("【修改邮箱-验证当前邮箱】成功 - 用户ID: {}, 邮箱: {}", userId, email);
            return new AuthDtos.AuthResponse(0, "验证成功");
        } catch (Exception e) {
            Long userId = requestUtil.getUserIdFromRequest(httpRequest);
            logger.error("【修改邮箱】失败 - 用户ID: {}, 错误: {}", userId, e.getMessage());
            return new AuthDtos.AuthResponse(1, e.getMessage());
        }
    }
}

