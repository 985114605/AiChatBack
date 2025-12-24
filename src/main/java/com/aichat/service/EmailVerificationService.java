package com.aichat.service;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import jakarta.mail.internet.MimeMessage;
import java.util.Random;
import java.util.concurrent.TimeUnit;

@Service
public class EmailVerificationService {

    public static final String SCENE_REGISTER = "register";
    public static final String SCENE_LOGIN = "login";
    public static final String SCENE_RESET_PASSWORD = "reset_password";
    public static final String SCENE_CHANGE_EMAIL = "change_email";

    private static final String KEY_PREFIX = "email:code:";
    private static final long EXPIRE_MINUTES = 5;

    private static final Logger logger = LoggerFactory.getLogger(EmailVerificationService.class);

    @Value("${spring.mail.username}")
    private String fromEmail;

    @Autowired
    private JavaMailSender mailSender;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;
    
    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    private final Random random = new Random();

    public void sendVerificationCode(String email, String scene) {
        String code = generateCode();
        storeCode(email, scene, code);
        sendEmail(email, code, scene);
        String sceneText = getSceneText(scene);
        logger.info("【发送邮箱验证码】成功 - 场景: {} ({}), 邮箱: {}, 验证码: {}", scene, sceneText, email, code);
    }

    private String getSceneText(String scene) {
        if (SCENE_REGISTER.equals(scene)) {
            return "账号注册";
        } else if (SCENE_LOGIN.equals(scene)) {
            return "邮箱登录";
        } else if (SCENE_RESET_PASSWORD.equals(scene)) {
            return "找回密码";
        } else if (SCENE_CHANGE_EMAIL.equals(scene)) {
            return "修改邮箱";
        }
        return "未知场景";
    }

    public boolean validateCode(String email, String scene, String code, boolean removeOnSuccess) {
        if (StringUtils.isBlank(email) || StringUtils.isBlank(scene) || StringUtils.isBlank(code)) {
            logger.warn("【验证邮箱验证码】失败 - 参数为空 - 场景: {}, 邮箱: {}", scene, email);
            return false;
        }
        String key = buildKey(email, scene);
        try {
            String cachedCode = getStoredCode(key);
            if (cachedCode == null) {
                logger.warn("【验证邮箱验证码】失败 - 验证码不存在或已过期 - 场景: {}, 邮箱: {}", scene, email);
                return false;
            }
            // 去除空格
            cachedCode = cachedCode.trim();
            code = code.trim();
            boolean match = StringUtils.equalsIgnoreCase(cachedCode, code);
            if (match && removeOnSuccess) {
                if (stringRedisTemplate != null) {
                    stringRedisTemplate.delete(key);
                } else {
                    redisTemplate.delete(key);
                }
                String sceneText = getSceneText(scene);
                logger.info("【验证邮箱验证码】成功 - 场景: {} ({}), 邮箱: {}", scene, sceneText, email);
            } else if (!match) {
                logger.warn("【验证邮箱验证码】失败 - 验证码不匹配 - 场景: {}, 邮箱: {}", scene, email);
            }
            return match;
        } catch (Exception e) {
            logger.error("【验证邮箱验证码】异常 - 场景: {}, 邮箱: {}, 错误: {}", scene, email, e.getMessage());
            return false;
        }
    }

    private void storeCode(String email, String scene, String code) {
        try {
            String key = buildKey(email, scene);
            // 优先使用StringRedisTemplate，避免序列化问题
            if (stringRedisTemplate != null) {
                stringRedisTemplate.opsForValue().set(key, code, EXPIRE_MINUTES, TimeUnit.MINUTES);
            } else {
                // 如果没有StringRedisTemplate，使用RedisTemplate
                redisTemplate.opsForValue().set(key, code, EXPIRE_MINUTES, TimeUnit.MINUTES);
            }
        } catch (Exception e) {
            logger.error("存储邮箱验证码到Redis失败: {}", e.getMessage(), e);
            throw new RuntimeException("Unable to connect to Redis", e);
        }
    }
    
    private String getStoredCode(String key) {
        if (stringRedisTemplate != null) {
            return stringRedisTemplate.opsForValue().get(key);
        } else {
            Object cached = redisTemplate.opsForValue().get(key);
            return cached != null ? String.valueOf(cached) : null;
        }
    }

    private void sendEmail(String email, String code, String scene) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, "UTF-8");
            helper.setFrom(fromEmail);
            helper.setTo(email);
            helper.setSubject("【智能AI助手】安全验证码");
            
            String sceneText = "";
            if (SCENE_REGISTER.equals(scene)) {
                sceneText = "账号注册";
            } else if (SCENE_LOGIN.equals(scene)) {
                sceneText = "邮箱登录";
            } else if (SCENE_RESET_PASSWORD.equals(scene)) {
                sceneText = "找回密码";
            }
            
            StringBuilder html = new StringBuilder();
            html.append("<!DOCTYPE html>");
            html.append("<html><head><meta charset='UTF-8'><meta name='viewport' content='width=device-width, initial-scale=1.0'>");
            html.append("<style>");
            html.append("*{margin:0;padding:0;box-sizing:border-box;}");
            html.append("body{margin:0;padding:20px;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,'Helvetica Neue',Arial,'Noto Sans',sans-serif;background:linear-gradient(135deg,#0f172a 0%,#1e293b 50%,#0f172a 100%);background-size:200% 200%;color:#e5e7eb;min-height:100vh;display:flex;align-items:center;justify-content:center;}");
            html.append("@keyframes gradientShift{0%{background-position:0% 50%;}50%{background-position:100% 50%;}100%{background-position:0% 50%;}}");
            html.append("body{animation:gradientShift 15s ease infinite;}");
            html.append(".email-container{max-width:600px;width:100%;margin:0 auto;position:relative;}");
            html.append(".glow-effect{position:absolute;top:-50px;left:50%;transform:translateX(-50%);width:300px;height:300px;background:radial-gradient(circle,rgba(56,189,248,0.3) 0%,transparent 70%);border-radius:50%;filter:blur(60px);z-index:0;animation:pulse 3s ease-in-out infinite;}");
            html.append("@keyframes pulse{0%,100%{opacity:0.5;transform:translateX(-50%) scale(1);}50%{opacity:0.8;transform:translateX(-50%) scale(1.1);}}");
            html.append(".wrapper{position:relative;z-index:1;background:rgba(15,23,42,0.95);backdrop-filter:blur(20px);border-radius:24px;border:1px solid rgba(56,189,248,0.2);box-shadow:0 20px 60px rgba(0,0,0,0.5),0 0 40px rgba(56,189,248,0.1),inset 0 1px 0 rgba(255,255,255,0.1);padding:40px 36px;overflow:hidden;}");
            html.append(".wrapper::before{content:'';position:absolute;top:0;left:0;right:0;height:3px;background:linear-gradient(90deg,transparent,#38bdf8 50%,transparent);animation:shimmer 3s linear infinite;}");
            html.append("@keyframes shimmer{0%{transform:translateX(-100%);}100%{transform:translateX(100%);}}");
            html.append(".header{text-align:center;margin-bottom:32px;position:relative;}");
            html.append(".logo-icon{width:64px;height:64px;margin:0 auto 16px;background:linear-gradient(135deg,#38bdf8,#4f46e5);border-radius:16px;display:flex;align-items:center;justify-content:center;box-shadow:0 8px 24px rgba(56,189,248,0.4),0 0 30px rgba(79,70,229,0.3);position:relative;overflow:hidden;}");
            html.append(".logo-icon::before{content:'';position:absolute;top:-50%;left:-50%;width:200%;height:200%;background:linear-gradient(45deg,transparent,rgba(255,255,255,0.1),transparent);animation:rotate 3s linear infinite;}");
            html.append("@keyframes rotate{0%{transform:rotate(0deg);}100%{transform:rotate(360deg);}}");
            html.append(".logo-icon svg{width:36px;height:36px;stroke:#fff;stroke-width:2;fill:none;position:relative;z-index:1;}");
            html.append(".title{font-size:28px;font-weight:700;background:linear-gradient(135deg,#38bdf8 0%,#4f46e5 50%,#7c3aed 100%);-webkit-background-clip:text;-webkit-text-fill-color:transparent;background-clip:text;margin-bottom:8px;letter-spacing:1px;}");
            html.append(".subtitle{font-size:14px;color:#9ca3af;font-weight:500;letter-spacing:0.5px;}");
            html.append(".content{margin:32px 0;}");
            html.append(".greeting{font-size:18px;font-weight:600;color:#e5e7eb;margin-bottom:16px;display:flex;align-items:center;gap:8px;}");
            html.append(".greeting::before{content:'✨';font-size:20px;}");
            html.append(".desc{font-size:15px;line-height:1.8;color:#cbd5e1;margin:12px 0;padding-left:4px;}");
            html.append(".code-container{margin:32px 0;position:relative;}");
            html.append(".code-box{background:linear-gradient(135deg,rgba(56,189,248,0.15) 0%,rgba(79,70,229,0.15) 100%);border:2px solid rgba(56,189,248,0.3);border-radius:20px;padding:32px 24px;text-align:center;position:relative;overflow:hidden;box-shadow:0 8px 32px rgba(56,189,248,0.2),inset 0 1px 0 rgba(255,255,255,0.1),0 0 40px rgba(56,189,248,0.1);backdrop-filter:blur(10px);}");
            html.append(".code-box::before{content:'';position:absolute;top:-50%;left:-50%;width:200%;height:200%;background:radial-gradient(circle,rgba(56,189,248,0.2) 0%,transparent 70%);animation:rotate 8s linear infinite;}");
            html.append(".code-label{font-size:12px;color:#60a5fa;letter-spacing:3px;text-transform:uppercase;margin-bottom:16px;font-weight:600;position:relative;z-index:1;}");
            html.append(".code-value{font-size:48px;font-weight:800;background:linear-gradient(135deg,#38bdf8 0%,#4f46e5 50%,#7c3aed 100%);-webkit-background-clip:text;-webkit-text-fill-color:transparent;background-clip:text;letter-spacing:12px;font-family:'Courier New',monospace;text-shadow:0 0 30px rgba(56,189,248,0.5);position:relative;z-index:1;display:inline-block;padding:8px 0;animation:glow 2s ease-in-out infinite alternate;}");
            html.append("@keyframes glow{from{filter:drop-shadow(0 0 5px rgba(56,189,248,0.5));}to{filter:drop-shadow(0 0 15px rgba(56,189,248,0.8));}}");
            html.append(".code-digits{display:flex;justify-content:center;gap:12px;margin-top:8px;}");
            html.append(".code-digit{width:56px;height:72px;background:rgba(15,23,42,0.8);border:2px solid rgba(56,189,248,0.4);border-radius:12px;display:flex;align-items:center;justify-content:center;font-size:36px;font-weight:700;color:#38bdf8;font-family:'Courier New',monospace;box-shadow:0 4px 16px rgba(56,189,248,0.2),inset 0 1px 0 rgba(255,255,255,0.1);position:relative;overflow:hidden;}");
            html.append(".code-digit::before{content:'';position:absolute;top:0;left:-100%;width:100%;height:100%;background:linear-gradient(90deg,transparent,rgba(56,189,248,0.3),transparent);animation:scan 2s ease-in-out infinite;}");
            html.append("@keyframes scan{0%{left:-100%;}100%{left:100%;}}");
            html.append(".info-box{margin:24px 0;padding:16px 20px;background:rgba(56,189,248,0.08);border-left:3px solid #38bdf8;border-radius:8px;}");
            html.append(".info-item{font-size:13px;color:#94a3b8;margin:6px 0;display:flex;align-items:center;gap:8px;}");
            html.append(".info-item::before{content:'⚡';font-size:14px;color:#38bdf8;}");
            html.append(".warning-box{margin:24px 0;padding:16px 20px;background:rgba(251,191,36,0.1);border:1px solid rgba(251,191,36,0.3);border-radius:12px;border-left:3px solid #fbbf24;}");
            html.append(".warning-text{font-size:13px;color:#fcd34d;line-height:1.6;display:flex;align-items:start;gap:8px;}");
            html.append(".warning-text::before{content:'⚠️';font-size:16px;flex-shrink:0;margin-top:2px;}");
            html.append(".footer{margin-top:40px;padding-top:24px;border-top:1px solid rgba(56,189,248,0.2);text-align:center;}");
            html.append(".footer-text{font-size:12px;color:#64748b;line-height:1.6;}");
            html.append(".footer-brand{font-size:14px;font-weight:600;background:linear-gradient(135deg,#38bdf8,#4f46e5);-webkit-background-clip:text;-webkit-text-fill-color:transparent;background-clip:text;margin-top:8px;letter-spacing:1px;}");
            html.append(".divider{height:1px;background:linear-gradient(90deg,transparent,rgba(56,189,248,0.3) 50%,transparent);margin:24px 0;}");
            html.append("@media only screen and (max-width:600px){.wrapper{padding:32px 24px;border-radius:20px;}.title{font-size:24px;}.code-value{font-size:36px;letter-spacing:8px;}.code-digit{width:48px;height:64px;font-size:32px;}}");
            html.append("</style></head><body>");
            html.append("<div class='email-container'>");
            html.append("<div class='glow-effect'></div>");
            html.append("<div class='wrapper'>");
            html.append("<div class='header'>");
            html.append("<div class='logo-icon'><svg viewBox='0 0 24 24'><path d='M12 2L2 7l10 5 10-5-10-5z'/><path d='M2 17l10 5 10-5'/><path d='M2 12l10 5 10-5'/></svg></div>");
            html.append("<div class='title'>智能AI助手</div>");
            html.append("<div class='subtitle'>安全验证中心</div>");
            html.append("</div>");
            html.append("<div class='content'>");
            html.append("<div class='greeting'>您好！</div>");
            html.append("<p class='desc'>您正在使用<strong style='color:#38bdf8;'>智能AI助手</strong>进行<strong style='color:#4f46e5;'>").append(sceneText).append("</strong>操作。</p>");
            html.append("<p class='desc'>请在页面中输入下面的验证码完成验证：</p>");
            html.append("<div class='code-container'>");
            html.append("<div class='code-box'>");
            html.append("<div class='code-label'>验证码</div>");
            html.append("<div class='code-digits'>");
            for (int i = 0; i < code.length(); i++) {
                html.append("<div class='code-digit'>").append(code.charAt(i)).append("</div>");
            }
            html.append("</div>");
            html.append("</div>");
            html.append("</div>");
            html.append("<div class='info-box'>");
            html.append("<div class='info-item'>验证码有效期：<strong style='color:#38bdf8;'>5 分钟</strong></div>");
            html.append("<div class='info-item'>请勿将验证码泄露给任何人</div>");
            html.append("</div>");
            html.append("<div class='warning-box'>");
            html.append("<div class='warning-text'>如果这不是您本人的操作，请立即忽略本邮件，您的账号是安全的。</div>");
            html.append("</div>");
            html.append("</div>");
            html.append("<div class='divider'></div>");
            html.append("<div class='footer'>");
            html.append("<div class='footer-text'>此邮件由系统自动发送，请勿回复。</div>");
            html.append("<div class='footer-brand'>智能AI助手 · 安全中心</div>");
            html.append("</div>");
            html.append("</div>");
            html.append("</div></body></html>");

            helper.setText(html.toString(), true);
            mailSender.send(mimeMessage);
            String sceneTextForLog = getSceneText(scene);
            logger.info("【发送邮件】成功 - 场景: {} ({}), 邮箱: {}, 验证码: {}", scene, sceneTextForLog, email, code);
        } catch (MailException e) {
            logger.error("【发送邮件】失败 - 场景: {}, 邮箱: {}, 错误: {}", scene, email, e.getMessage());
            throw e;
        } catch (Exception e) {
            logger.error("【构建邮件】失败 - 场景: {}, 邮箱: {}, 错误: {}", scene, email, e.getMessage());
            throw new MailException("构建邮箱验证码邮件失败") {};
        }
    }

    private String generateCode() {
        int value = 1000 + random.nextInt(9000);
        return String.valueOf(value);
    }

    private String buildKey(String email, String scene) {
        return KEY_PREFIX + scene + ":" + email;
    }
}

