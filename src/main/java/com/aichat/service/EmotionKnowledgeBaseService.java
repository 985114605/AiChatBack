package com.aichat.service;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 情感知识库服务：
 * - 加载 boy.pdf / gril.pdf
 * - 仅用于「追追哄哄模拟器」游戏模式，作为情感话术/语气的参考素材
 * - 绝不向用户透露具体来自哪份文档
 */
@Service
public class EmotionKnowledgeBaseService {

    private static final Logger logger = LoggerFactory.getLogger(EmotionKnowledgeBaseService.class);

    public enum Gender {
        MALE, FEMALE
    }

    @Value("${spring.ai.openai.api-key}")
    private String apiKey;

    @Value("${spring.ai.openai.base-url}")
    private String baseUrl;

    private final RestTemplate restTemplate = new RestTemplate();

    // Embedding API 的最大输入长度
    private static final int MAX_EMBEDDING_LENGTH = 2048;

    // 文本分块的理想长度（情感话术片段大小）
    private static final int CHUNK_SIZE = 500;

    // 检索阈值（情感话术，适当放宽）
    private static final double SIMILARITY_THRESHOLD = 0.18;

    // 每次检索返回的片段数量
    private static final int TOP_K = 5;

    /**
     * 情感片段
     */
    public static class EmotionChunk {
        private final String text;
        private final List<Double> embedding;

        public EmotionChunk(String text, List<Double> embedding) {
            this.text = text;
            this.embedding = embedding;
        }

        public String getText() {
            return text;
        }

        public List<Double> getEmbedding() {
            return embedding;
        }
    }

    // 统一的情感知识库（合并 boy.pdf 和 gril.pdf）
    private final List<EmotionChunk> emotionChunks = new ArrayList<>();

    private volatile boolean loaded = false;

    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void init() {
        logger.info("【情感知识库初始化】开始异步加载 boy/gril 情感知识库（合并使用）...");
        try {
            loadEmotionKnowledgeBase();
            logger.info("【情感知识库初始化】加载完成：共 {} 个情感片段（boy.pdf + gril.pdf）", emotionChunks.size());
        } catch (Exception e) {
            logger.error("【情感知识库初始化】加载失败: {}", e.getMessage(), e);
        }
    }

    private void loadEmotionKnowledgeBase() throws IOException {
        if (loaded) {
            return;
        }

        // 加载 boy.pdf
        List<String> boyTexts = loadPdfAsChunks("Text/boy.pdf");
        logger.info("【情感知识库初始化】boy.pdf 解析完成，共 {} 个片段", boyTexts.size());

        // 加载 gril.pdf
        List<String> girlTexts = loadPdfAsChunks("Text/gril.pdf");
        logger.info("【情感知识库初始化】gril.pdf 解析完成，共 {} 个片段", girlTexts.size());

        // 合并所有文本片段
        List<String> allTexts = new ArrayList<>();
        allTexts.addAll(boyTexts);
        allTexts.addAll(girlTexts);
        logger.info("【情感知识库初始化】合并后共 {} 个片段（boy: {}, gril: {}）", 
            allTexts.size(), boyTexts.size(), girlTexts.size());

        // 向量化合并后的所有片段
        vectorizeChunks(allTexts, emotionChunks, "boy+gril");

        loaded = true;
        logger.info("【情感知识库初始化】向量化完成：共 {} 个情感片段", emotionChunks.size());
    }

    /**
     * 将某个性别的文本列表向量化
     */
    private void vectorizeChunks(List<String> texts, List<EmotionChunk> targetList, String label) {
        if (texts == null || texts.isEmpty()) {
            return;
        }

        logger.info("【情感知识库初始化】开始向量化 {} 情感片段，数量: {}", label, texts.size());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicInteger success = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        List<Future<EmotionChunk>> futures = new ArrayList<>();

        for (String text : texts) {
            Future<EmotionChunk> future = executor.submit(() -> {
                try {
                    List<Double> embedding = getEmbeddingWithRetry(text, 2);
                    if (embedding != null && !embedding.isEmpty()) {
                        success.incrementAndGet();
                        return new EmotionChunk(text, embedding);
                    } else {
                        fail.incrementAndGet();
                        return null;
                    }
                } catch (Exception e) {
                    fail.incrementAndGet();
                    logger.error("【情感知识库初始化】{} 片段向量化异常: {}", label, e.getMessage());
                    return null;
                }
            });
            futures.add(future);
        }

        executor.shutdown();
        try {
            for (Future<EmotionChunk> f : futures) {
                try {
                    EmotionChunk chunk = f.get();
                    if (chunk != null) {
                        targetList.add(chunk);
                    }
                } catch (Exception e) {
                    logger.error("【情感知识库初始化】{} 片段结果获取异常: {}", label, e.getMessage());
                }
            }
        } finally {
            logger.info("【情感知识库初始化】{} 向量化完成，成功: {}，失败: {}", label, success.get(), fail.get());
        }
    }

    /**
     * 从 classpath 加载 PDF 并切分为片段
     */
    private List<String> loadPdfAsChunks(String classpathLocation) throws IOException {
        List<String> chunks = new ArrayList<>();

        File pdfFile = null;
        try {
            java.io.InputStream inputStream = getClass().getClassLoader()
                .getResourceAsStream(classpathLocation);
            if (inputStream != null) {
                pdfFile = File.createTempFile("emotion_", ".pdf");
                Files.copy(inputStream, pdfFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                inputStream.close();
            } else {
                logger.warn("【情感知识库初始化】classpath 中未找到 {}", classpathLocation);
                return chunks;
            }

            try (PDDocument document = Loader.loadPDF(pdfFile)) {
                PDFTextStripper stripper = new PDFTextStripper();
                String fullText = stripper.getText(document);
                chunks = splitTextIntoChunks(fullText);
            }
        } finally {
            if (pdfFile != null && pdfFile.exists()) {
                if (!pdfFile.delete()) {
                    logger.debug("【情感知识库初始化】临时PDF文件删除失败: {}", pdfFile.getAbsolutePath());
                }
            }
        }

        return chunks;
    }

    /**
     * 将长文本分割成多个片段（按句号、问号、感叹号、换行等自然分割点）
     * 情感话术需要更细粒度的切分，每个片段尽量控制在300字左右
     */
    private List<String> splitTextIntoChunks(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) {
            return chunks;
        }

        // 先按句号、问号、感叹号、换行等分割成句子
        String[] sentences = text.split("[。！？\n\r]+");
        StringBuilder current = new StringBuilder();

        for (String sentence : sentences) {
            sentence = sentence.trim();
            if (sentence.isEmpty()) {
                continue;
            }

            // 如果当前块加上新句子会超过限制，先保存当前块
            if (current.length() > 0 && current.length() + sentence.length() + 1 > CHUNK_SIZE) {
                chunks.add(current.toString().trim());
                current = new StringBuilder();
            }

            // 如果单个句子就超过限制，需要进一步切分
            if (sentence.length() > CHUNK_SIZE) {
                // 先保存当前块（如果有）
                if (current.length() > 0) {
                    chunks.add(current.toString().trim());
                    current = new StringBuilder();
                }
                // 对超长句子按逗号、分号等进一步切分
                String[] subParts = sentence.split("[，,；;]+");
                for (String part : subParts) {
                    part = part.trim();
                    if (part.isEmpty()) {
                        continue;
                    }
                    if (current.length() + part.length() + 1 > CHUNK_SIZE) {
                        if (current.length() > 0) {
                            chunks.add(current.toString().trim());
                            current = new StringBuilder();
                        }
                    }
                    if (current.length() > 0) {
                        current.append("，");
                    }
                    current.append(part);
                }
            } else {
                // 正常长度的句子，直接添加
                if (current.length() > 0) {
                    current.append("。");
                }
                current.append(sentence);
            }
        }

        // 添加最后一个块
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    /**
     * 对外暴露的检索方法：从合并的 boy+gril 知识库中检索情感参考片段
     * 追追和哄哄模式共享同一个知识库
     */
    public List<String> search(String query, Gender gender) {
        if (!loaded) {
            logger.debug("【情感知识库检索】知识库尚未加载完成，跳过检索");
            return new ArrayList<>();
        }

        if (emotionChunks.isEmpty()) {
            logger.debug("【情感知识库检索】知识库为空，跳过检索");
            return new ArrayList<>();
        }

        try {
            List<Double> queryEmbedding = getEmbeddingWithRetry(query, 2);
            if (queryEmbedding == null || queryEmbedding.isEmpty()) {
                return new ArrayList<>();
            }

            // 计算相似度（从合并的知识库中检索）
            List<ChunkScore> scored = emotionChunks.stream()
                .map(c -> new ChunkScore(c, cosineSimilarity(queryEmbedding, c.getEmbedding())))
                .sorted((a, b) -> Double.compare(b.score, a.score))
                .collect(Collectors.toList());

            if (!scored.isEmpty()) {
                double maxSim = scored.get(0).score;
                logger.debug("【情感知识库检索】最高相似度: {}", maxSim);
            }

            // 过滤阈值并截取前 TOP_K
            List<ChunkScore> selected = scored.stream()
                .filter(s -> s.score >= SIMILARITY_THRESHOLD)
                .limit(TOP_K)
                .collect(Collectors.toList());

            // 将选中的片段内容输出到控制台，便于调试
            if (!selected.isEmpty()) {
                logger.info("【情感知识库检索】性别: {}, 查询: {}, 命中片段数: {} (boy+gril合并知识库)", 
                    gender, query, selected.size());
                for (int i = 0; i < selected.size(); i++) {
                    ChunkScore cs = selected.get(i);
                    String similarityStr = String.format("%.4f", cs.score);
                    logger.info("【情感片段 {} | 相似度 {}】\n{}", i + 1, similarityStr, cs.chunk.getText());
                }
            } else {
                logger.info("【情感知识库检索】性别: {}, 查询: {}，未找到超过阈值的情感片段", gender, query);
            }

            return selected.stream()
                .map(s -> s.chunk.getText())
                .collect(Collectors.toList());
        } catch (Exception e) {
            logger.error("【情感知识库检索】失败: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    private static class ChunkScore {
        final EmotionChunk chunk;
        final double score;

        ChunkScore(EmotionChunk chunk, double score) {
            this.chunk = chunk;
            this.score = score;
        }
    }

    /**
     * 带简单重试的向量化方法（与主知识库类似，但独立一份，避免互相影响）
     */
    private List<Double> getEmbeddingWithRetry(String text, int maxRetries) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }

        String finalText = text;
        if (text.length() > MAX_EMBEDDING_LENGTH) {
            finalText = text.substring(0, MAX_EMBEDDING_LENGTH);
        }

        int retry = 0;
        while (retry <= maxRetries) {
            try {
                String url;
                if (baseUrl.contains("/v1")) {
                    url = baseUrl.endsWith("/") ? baseUrl + "embeddings" : baseUrl + "/embeddings";
                } else {
                    url = baseUrl.endsWith("/") ? baseUrl + "v1/embeddings" : baseUrl + "/v1/embeddings";
                }

                HttpHeaders headers = new HttpHeaders();
                headers.setContentType(MediaType.APPLICATION_JSON);
                headers.set("Authorization", "Bearer " + apiKey);

                Map<String, Object> requestBody = new HashMap<>();
                requestBody.put("model", "text-embedding-v2");
                requestBody.put("input", finalText);

                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
                var response = restTemplate.postForEntity(url, entity, Map.class);

                @SuppressWarnings("unchecked")
                Map<String, Object> body = response.getBody();
                if (body == null) {
                    return null;
                }

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> data = (List<Map<String, Object>>) body.get("data");
                if (data == null || data.isEmpty()) {
                    return null;
                }

                @SuppressWarnings("unchecked")
                List<Double> embedding = (List<Double>) data.get(0).get("embedding");
                return embedding;
            } catch (org.springframework.web.client.HttpClientErrorException e) {
                if (e.getStatusCode() != null && e.getStatusCode().value() == 429) {
                    retry++;
                    if (retry <= maxRetries) {
                        long waitMs = (long) Math.pow(2, retry) * 1000L;
                        logger.warn("【情感知识库向量化】遇到限流，等待 {} ms 后重试（{}/{}）", waitMs, retry, maxRetries);
                        try {
                            Thread.sleep(waitMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return null;
                        }
                        continue;
                    }
                }
                logger.error("【情感知识库向量化】失败: {}", e.getMessage());
                return null;
            } catch (Exception e) {
                logger.error("【情感知识库向量化】失败: {}", e.getMessage());
                return null;
            }
        }
        return null;
    }

    /**
     * 计算余弦相似度
     */
    private double cosineSimilarity(List<Double> v1, List<Double> v2) {
        if (v1 == null || v2 == null || v1.size() != v2.size() || v1.isEmpty()) {
            return 0.0;
        }
        double dot = 0.0;
        double norm1 = 0.0;
        double norm2 = 0.0;
        for (int i = 0; i < v1.size(); i++) {
            dot += v1.get(i) * v2.get(i);
            norm1 += v1.get(i) * v1.get(i);
            norm2 += v2.get(i) * v2.get(i);
        }
        if (norm1 == 0.0 || norm2 == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(norm1) * Math.sqrt(norm2));
    }
}


