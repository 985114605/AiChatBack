package com.aichat.util;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import com.aliyun.oss.OSSException;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.net.URL;

@Data
@AllArgsConstructor
public class AliOssUtil {

    private static final Logger logger = LoggerFactory.getLogger(AliOssUtil.class);

    private String endpoint;
    private String accessKeyId;
    private String accessKeySecret;
    private String bucketName;

    /**
     * 文件上传
     *
     * @param bytes      文件字节
     * @param objectName OSS 对象名（路径+文件名）
     * @return 可公网访问的完整 URL
     * @throws RuntimeException 如果上传失败
     */
    public String upload(byte[] bytes, String objectName) {
        // 创建OSSClient实例。
        OSS ossClient = new OSSClientBuilder().build(endpoint, accessKeyId, accessKeySecret);

        try {
            // 设置文件访问权限为公共读
            com.aliyun.oss.model.ObjectMetadata metadata = new com.aliyun.oss.model.ObjectMetadata();
            metadata.setObjectAcl(com.aliyun.oss.model.CannedAccessControlList.PublicRead);

            // 创建PutObject请求，带权限设置
            ossClient.putObject(bucketName, objectName, new ByteArrayInputStream(bytes), metadata);
            
            // 文件访问路径规则 `https://BucketName.Endpoint/ObjectName`
            StringBuilder stringBuilder = new StringBuilder("https://");

            // 确保endpoint不包含https://前缀
            String cleanEndpoint = endpoint;
            if (cleanEndpoint.startsWith("https://")) {
                cleanEndpoint = cleanEndpoint.substring(8);
            } else if (cleanEndpoint.startsWith("http://")) {
                cleanEndpoint = cleanEndpoint.substring(7);
            }

            stringBuilder
                    .append(bucketName)
                    .append(".")
                    .append(cleanEndpoint)
                    .append("/")
                    .append(objectName);

            String finalUrl = stringBuilder.toString();
            logger.info("【OSS上传】生成URL: {}", finalUrl);

            // 验证URL是否可访问，确保上传完成后图片可以正常访问
            verifyUrlAccessible(finalUrl);

            return finalUrl;
        } catch (OSSException oe) {
            String errorMsg = String.format("OSS上传失败 - Error Code: %s, Error Message: %s, Request ID: %s, Host ID: %s",
                    oe.getErrorCode(), oe.getErrorMessage(), oe.getRequestId(), oe.getHostId());
            logger.error("【OSS上传失败】{}", errorMsg);
            throw new RuntimeException("上传到OSS失败: " + oe.getErrorMessage(), oe);
        } catch (Exception e) {
            String errorMsg = "OSS上传失败 - " + e.getMessage();
            logger.error("【OSS上传失败】{}", errorMsg, e);
            throw new RuntimeException("上传到OSS失败: " + e.getMessage(), e);
        } finally {
            if (ossClient != null) {
                ossClient.shutdown();
            }
        }
    }

    /**
     * 验证URL是否可访问
     * 上传完成后，OSS可能需要一点时间同步，所以需要验证URL是否可访问
     * 如果不可访问，会等待并重试，最多重试5次，每次等待500ms
     *
     * @param url 要验证的URL
     * @throws RuntimeException 如果URL在重试后仍然不可访问
     */
    private void verifyUrlAccessible(String url) {
        int maxRetries = 5;
        long waitTimeMs = 500; // 每次等待500ms
        
        for (int i = 0; i < maxRetries; i++) {
            try {
                URL urlObj = new URL(url);
                HttpURLConnection connection = (HttpURLConnection) urlObj.openConnection();
                connection.setRequestMethod("HEAD");
                connection.setConnectTimeout(5000); // 5秒连接超时
                connection.setReadTimeout(5000); // 5秒读取超时
                connection.setInstanceFollowRedirects(false);
                
                int responseCode = connection.getResponseCode();
                connection.disconnect();
                
                // 200-299 表示成功，301-303 表示重定向（也是可访问的）
                if (responseCode >= 200 && responseCode < 400) {
                    logger.info("【URL验证成功】URL: {}, 响应码: {}", url, responseCode);
                    return; // URL可访问，验证成功
                }
                
                // 如果响应码不是成功，等待后重试
                if (i < maxRetries - 1) {
                    logger.warn("【URL验证失败，等待重试】URL: {}, 响应码: {}, 重试次数: {}/{}", url, responseCode, i + 1, maxRetries);
                    Thread.sleep(waitTimeMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.error("【URL验证被中断】URL: {}", url, e);
                throw new RuntimeException("URL验证被中断: " + url, e);
            } catch (Exception e) {
                // 如果连接失败，等待后重试
                if (i < maxRetries - 1) {
                    try {
                        logger.warn("【URL验证异常，等待重试】URL: {}, 错误: {}, 重试次数: {}/{}", url, e.getMessage(), i + 1, maxRetries);
                        Thread.sleep(waitTimeMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        logger.error("【URL验证被中断】URL: {}", url, ie);
                        throw new RuntimeException("URL验证被中断: " + url, ie);
                    }
                } else {
                    // 最后一次重试失败，抛出异常
                    logger.error("【URL验证失败】URL: {}, 错误: {}", url, e.getMessage(), e);
                    throw new RuntimeException("URL验证失败，无法访问: " + url + ", 错误: " + e.getMessage(), e);
                }
            }
        }
        
        // 所有重试都失败
        throw new RuntimeException("URL验证失败，经过" + maxRetries + "次重试后仍无法访问: " + url);
    }
}


