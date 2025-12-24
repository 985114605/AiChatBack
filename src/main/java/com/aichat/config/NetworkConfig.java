package com.aichat.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;

import jakarta.annotation.PostConstruct;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * 网络配置：解决 Java 应用 DNS 解析问题
 */
@Configuration
public class NetworkConfig {

    private static final Logger logger = LoggerFactory.getLogger(NetworkConfig.class);

    @PostConstruct
    public void init() {
        // 预解析 DashScope 域名，确保 DNS 缓存
        String[] hosts = {
            "dashscope.aliyuncs.com",
            "dashscope-openapi.aliyuncs.com"
        };
        
        for (String host : hosts) {
            try {
                InetAddress address = InetAddress.getByName(host);
                logger.info("【网络配置】成功解析域名 {} -> {}", host, address.getHostAddress());
            } catch (UnknownHostException e) {
                logger.warn("【网络配置】无法解析域名 {}: {}", host, e.getMessage());
            }
        }
        
        // 设置 JVM DNS 缓存时间（默认是永久的，可能导致问题）
        java.security.Security.setProperty("networkaddress.cache.ttl", "30");
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "10");
        logger.info("【网络配置】DNS缓存TTL已设置为30秒");
    }
}

