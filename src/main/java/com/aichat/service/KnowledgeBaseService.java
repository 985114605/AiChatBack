package com.aichat.service;

import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Async;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.ai.embedding.EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 知识库服务：负责PDF解析、向量化、检索
 */
@Service
public class KnowledgeBaseService {

    private static final Logger logger = LoggerFactory.getLogger(KnowledgeBaseService.class);

    private final EmbeddingModel embeddingModel;

    public KnowledgeBaseService(EmbeddingModel embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    // 知识库向量索引（内存存储）
    private List<DocumentChunk> knowledgeBase = new ArrayList<>();
    
    // 是否已加载
    private boolean loaded = false;

    // 检索阈值（降低到0.4，提高召回率）
    private static final double SIMILARITY_THRESHOLD = 0.4;
    
    // 每次检索返回的片段数量
    private static final int TOP_K = 5;
    
    // 每个片段的最大长度（字符数）
    private static final int CHUNK_SIZE = 1000;
    
    // Embedding API的最大输入长度
    private static final int MAX_EMBEDDING_LENGTH = 2048;

    /**
     * 文档片段
     */
    public static class DocumentChunk {
        private String text;
        private List<Double> embedding;
        private int chunkIndex;

        public DocumentChunk(String text, List<Double> embedding, int chunkIndex) {
            this.text = text;
            this.embedding = embedding;
            this.chunkIndex = chunkIndex;
        }

        public String getText() {
            return text;
        }

        public List<Double> getEmbedding() {
            return embedding;
        }

        public int getChunkIndex() {
            return chunkIndex;
        }
    }

    /**
     * 应用启动完成后异步加载知识库（不阻塞应用启动）
     */
    @EventListener(ApplicationReadyEvent.class)
    @Async
    public void init() {
        logger.info("【知识库初始化】开始异步加载知识库...");
        try {
            loadKnowledgeBase();
            logger.info("【知识库初始化】成功加载 {} 个文档片段", knowledgeBase.size());
        } catch (Exception e) {
            logger.error("【知识库初始化】失败: {}", e.getMessage(), e);
            // 即使失败也不影响应用运行，只是知识库功能不可用
            logger.warn("【知识库初始化】知识库功能暂时不可用，但应用可以正常运行");
        }
    }

    /**
     * 加载知识库：解析PDF并向量化
     */
    private void loadKnowledgeBase() throws IOException {
        if (loaded) {
            return;
        }

        // 获取PDF文件路径（优先从classpath加载）
        File pdfFile = null;
        
        // 方法1：尝试从classpath加载（推荐，适用于打包后的jar）
        try {
            java.io.InputStream inputStream = getClass().getClassLoader()
                .getResourceAsStream("Text/Python.pdf");
            if (inputStream != null) {
                // 临时保存到文件系统
                pdfFile = File.createTempFile("Python", ".pdf");
                Files.copy(inputStream, pdfFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                inputStream.close();
                logger.info("【知识库初始化】从classpath加载PDF文件成功（适用于jar包部署）");
                logger.info("【知识库初始化】PDF文件路径: {}", pdfFile.getAbsolutePath());
            } else {
                logger.warn("【知识库初始化】classpath中未找到 Text/Python.pdf，尝试从文件系统加载");
            }
        } catch (Exception e) {
            logger.warn("【知识库初始化】从classpath加载PDF失败: {}", e.getMessage());
        }
        
        // 方法2：如果classpath加载失败，尝试从文件系统加载（开发环境）
        if (pdfFile == null || !pdfFile.exists()) {
            String[] possiblePaths = {
                "src/main/resources/Text/Python.pdf",
                "Text/Python.pdf",
                "../Text/Python.pdf"
            };
            
            for (String path : possiblePaths) {
                File testFile = new File(path);
                if (testFile.exists() && testFile.isFile()) {
                    pdfFile = testFile;
                    logger.info("【知识库初始化】从文件系统加载PDF文件: {}", path);
                    break;
                }
            }
        }
        
        // 如果还是找不到文件，记录警告并返回
        if (pdfFile == null || !pdfFile.exists()) {
            logger.warn("【知识库初始化】PDF文件不存在，知识库功能将不可用");
            logger.warn("【知识库初始化】请确保Python.pdf文件位于: src/main/resources/Text/Python.pdf");
            return;
        }

        logger.info("【知识库初始化】开始解析PDF: {}", pdfFile.getAbsolutePath());

        // 解析PDF
        List<String> chunks = parsePDF(pdfFile);
        logger.info("【知识库初始化】PDF解析完成，共 {} 个片段", chunks.size());

        // 向量化所有片段（使用并发处理提升速度）
        logger.info("【知识库初始化】开始向量化 {} 个片段，使用并发处理加速...", chunks.size());
        
        // 先处理所有chunk，包括切分超长chunk
        List<String> allChunksToProcess = new ArrayList<>();
        for (String chunk : chunks) {
            if (chunk.trim().isEmpty()) {
                continue;
            }
            if (chunk.length() > MAX_EMBEDDING_LENGTH) {
                List<String> subChunks = splitChunk(chunk, MAX_EMBEDDING_LENGTH);
                for (String subChunk : subChunks) {
                    if (!subChunk.trim().isEmpty()) {
                        allChunksToProcess.add(subChunk);
                    }
                }
            } else {
                allChunksToProcess.add(chunk);
            }
        }
        
        logger.info("【知识库初始化】实际需要向量化的片段数: {}", allChunksToProcess.size());
        
        // 使用线程池并发处理（降低并发数为2，避免触发API限流）
        int threadPoolSize = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadPoolSize);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);
        AtomicInteger processedCount = new AtomicInteger(0);
        List<Future<DocumentChunk>> futures = new ArrayList<>();
        
        // 提交所有任务
        for (int i = 0; i < allChunksToProcess.size(); i++) {
            final int chunkIndex = i;
            final String chunkText = allChunksToProcess.get(i);
            
            Future<DocumentChunk> future = executor.submit(() -> {
                try {
                    // 添加小延迟，避免请求过快
                    Thread.sleep(50); // 每个请求间隔50ms
                    
                    List<Double> embedding = getEmbedding(chunkText);
                    if (embedding != null && !embedding.isEmpty()) {
                        successCount.incrementAndGet();
                        return new DocumentChunk(chunkText, embedding, chunkIndex);
                    } else {
                        failCount.incrementAndGet();
                        logger.warn("【知识库初始化】片段 {} 向量化失败", chunkIndex);
                        return null;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failCount.incrementAndGet();
                    logger.error("【知识库初始化】片段 {} 向量化被中断", chunkIndex);
                    return null;
                } catch (Exception e) {
                    failCount.incrementAndGet();
                    logger.error("【知识库初始化】片段 {} 向量化异常: {}", chunkIndex, e.getMessage());
                    return null;
                }
            });
            futures.add(future);
        }
        
        // 等待所有任务完成，并收集结果
        executor.shutdown();
        try {
            // 定期输出进度
            while (!executor.isTerminated()) {
                int completed = (int) futures.stream().filter(Future::isDone).count();
                if (completed > processedCount.get()) {
                    processedCount.set(completed);
                    if (completed % 20 == 0 || completed == allChunksToProcess.size()) {
                        logger.info("【知识库初始化】向量化进度: {}/{} (成功: {}, 失败: {})", 
                            completed, allChunksToProcess.size(), successCount.get(), failCount.get());
                    }
                }
                Thread.sleep(500); // 每500ms检查一次进度
            }
            
            // 收集所有成功的结果
            for (Future<DocumentChunk> future : futures) {
                try {
                    DocumentChunk chunk = future.get();
                    if (chunk != null) {
                        knowledgeBase.add(chunk);
                    }
                } catch (Exception e) {
                    logger.error("【知识库初始化】获取向量化结果异常: {}", e.getMessage());
                }
            }
            
            // 按chunkIndex排序，保持顺序
            knowledgeBase.sort(Comparator.comparingInt(DocumentChunk::getChunkIndex));
            
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("【知识库初始化】向量化过程被中断");
            executor.shutdownNow();
        }

        loaded = true;
        logger.info("【知识库初始化】向量化完成！成功: {} 个片段, 失败: {} 个片段, 总计: {} 个片段", 
            successCount.get(), failCount.get(), knowledgeBase.size());
    }

    /**
     * 将过长的chunk进一步切分
     */
    private List<String> splitChunk(String chunk, int maxLength) {
        List<String> subChunks = new ArrayList<>();
        if (chunk.length() <= maxLength) {
            subChunks.add(chunk);
            return subChunks;
        }
        
        // 按句号、换行等自然分割点切分
        int start = 0;
        while (start < chunk.length()) {
            int end = Math.min(start + maxLength, chunk.length());
            
            // 如果不是最后一段，尝试在句号、换行处截断
            if (end < chunk.length()) {
                int lastPeriod = chunk.lastIndexOf('。', end - 1);
                int lastNewline = Math.max(
                    chunk.lastIndexOf('\n', end - 1),
                    chunk.lastIndexOf('\r', end - 1)
                );
                int breakPoint = Math.max(lastPeriod, lastNewline);
                
                if (breakPoint > start) {
                    end = breakPoint + 1;
                }
            }
            
            String subChunk = chunk.substring(start, end).trim();
            if (!subChunk.isEmpty()) {
                subChunks.add(subChunk);
            }
            start = end;
        }
        
        return subChunks;
    }

    /**
     * 解析PDF文件，返回文本片段列表
     */
    private List<String> parsePDF(File pdfFile) throws IOException {
        List<String> chunks = new ArrayList<>();
        
        try (PDDocument document = Loader.loadPDF(pdfFile)) {
            PDFTextStripper stripper = new PDFTextStripper();
            String fullText = stripper.getText(document);
            
            // 清理文本
            fullText = fullText.replaceAll("\\s+", " ").trim();
            
            // 按段落分割（简单按句号、换行分割）
            String[] paragraphs = fullText.split("[。\\n\\r]+");
            
            // 将段落组合成固定大小的块
            StringBuilder currentChunk = new StringBuilder();
            for (String paragraph : paragraphs) {
                paragraph = paragraph.trim();
                if (paragraph.isEmpty()) {
                    continue;
                }
                
                if (currentChunk.length() + paragraph.length() + 1 > CHUNK_SIZE) {
                    if (currentChunk.length() > 0) {
                        chunks.add(currentChunk.toString().trim());
                        currentChunk = new StringBuilder();
                    }
                }
                
                if (currentChunk.length() > 0) {
                    currentChunk.append("。");
                }
                currentChunk.append(paragraph);
            }
            
            // 添加最后一个块
            if (currentChunk.length() > 0) {
                chunks.add(currentChunk.toString().trim());
            }
        }
        
        return chunks;
    }

    /**
     * 获取文本的向量表示（使用SpringAI EmbeddingModel）
     */
    private List<Double> getEmbedding(String text) {
        // 检查文本长度，确保不超过API限制
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        
        // 如果超过最大长度，截断并记录警告
        String finalText = text;
        if (text.length() > MAX_EMBEDDING_LENGTH) {
            logger.warn("【向量化警告】文本长度 {} 超过限制 {}，将被截断", text.length(), MAX_EMBEDDING_LENGTH);
            finalText = text.substring(0, MAX_EMBEDDING_LENGTH);
        }
        
        try {
            // 使用 embed 方法，传入单个字符串，返回 float[]
            float[] vector = embeddingModel.embed(finalText);
            
            if (vector == null || vector.length == 0) {
                return null;
            }
            
            // 将 float[] 转换为 List<Double>
            List<Double> embedding = new ArrayList<>();
            for (float f : vector) {
                embedding.add((double) f);
            }
            
            return embedding;
        } catch (Exception e) {
            logger.error("【向量化失败】文本: {}, 错误: {}", 
                    text.substring(0, Math.min(50, text.length())), e.getMessage());
            return null;
        }
    }

    /**
     * 检索知识库，返回最相关的文档片段
     * @param query 用户查询
     * @return 相关文档片段列表（按相似度排序）
     */
    public List<String> search(String query) {
        // 如果知识库正在加载中，但已经有部分数据，也可以使用
        if (!loaded && knowledgeBase.isEmpty()) {
            logger.warn("【知识库检索】知识库正在加载中或未加载，无法进行检索。查询: {}", query);
            logger.warn("【知识库检索】当前已加载片段数: {}", knowledgeBase.size());
            return new ArrayList<>();
        }
        
        if (knowledgeBase.isEmpty()) {
            logger.warn("【知识库检索】知识库为空，无法进行检索。查询: {}", query);
            return new ArrayList<>();
        }
        
        // 如果知识库正在加载中，但已有部分数据，给出提示
        if (!loaded) {
            logger.info("【知识库检索】知识库正在加载中，当前使用已加载的 {} 个片段进行检索", knowledgeBase.size());
        }

        try {
            logger.debug("【知识库检索】开始向量化查询: {}", query);
            // 将查询向量化
            List<Double> queryEmbedding = getEmbedding(query);
            if (queryEmbedding == null || queryEmbedding.isEmpty()) {
                logger.warn("【知识库检索】查询向量化失败，无法进行检索。查询: {}", query);
                return new ArrayList<>();
            }

            logger.debug("【知识库检索】查询向量化成功，开始计算相似度。知识库片段数: {}", knowledgeBase.size());
            // 计算相似度并排序
            List<ChunkWithScore> allScoredChunks = knowledgeBase.stream()
                .map(chunk -> {
                    double similarity = cosineSimilarity(queryEmbedding, chunk.getEmbedding());
                    return new ChunkWithScore(chunk, similarity);
                })
                .sorted((a, b) -> Double.compare(b.score, a.score))
                .collect(Collectors.toList());
            
            // 输出最高相似度（用于调试）
            if (!allScoredChunks.isEmpty()) {
                double maxSimilarity = allScoredChunks.get(0).score;
                logger.info("【知识库检索】最高相似度: {:.4f}, 阈值: {}", maxSimilarity, SIMILARITY_THRESHOLD);
                
                // 输出前5个相似度值（用于调试）
                if (allScoredChunks.size() >= 5) {
                    logger.debug("【知识库检索】前5个相似度值: {}", 
                        allScoredChunks.subList(0, 5).stream()
                            .map(item -> String.format("%.4f", item.score))
                            .collect(Collectors.joining(", ")));
                }
            }
            
            // 过滤阈值并限制数量
            List<ChunkWithScore> scoredChunks = allScoredChunks.stream()
                .filter(item -> item.score >= SIMILARITY_THRESHOLD)
                .limit(TOP_K)
                .collect(Collectors.toList());

            logger.debug("【知识库检索】相似度计算完成，找到 {} 个超过阈值({})的片段", scoredChunks.size(), SIMILARITY_THRESHOLD);
            
            // 返回文本片段
            return scoredChunks.stream()
                .map(item -> item.chunk.getText())
                .collect(Collectors.toList());

        } catch (Exception e) {
            logger.error("【知识库检索】检索过程中发生错误: {}", e.getMessage(), e);
            return new ArrayList<>();
        }
    }

    /**
     * 计算余弦相似度
     */
    private double cosineSimilarity(List<Double> vec1, List<Double> vec2) {
        if (vec1.size() != vec2.size()) {
            return 0.0;
        }

        double dotProduct = 0.0;
        double norm1 = 0.0;
        double norm2 = 0.0;

        for (int i = 0; i < vec1.size(); i++) {
            dotProduct += vec1.get(i) * vec2.get(i);
            norm1 += vec1.get(i) * vec1.get(i);
            norm2 += vec2.get(i) * vec2.get(i);
        }

        if (norm1 == 0.0 || norm2 == 0.0) {
            return 0.0;
        }

        return dotProduct / (Math.sqrt(norm1) * Math.sqrt(norm2));
    }

    /**
     * 检查用户是否询问了知识库相关的问题
     */
    public boolean isAskingAboutKnowledgeBase(String userQuery) {
        if (userQuery == null || userQuery.trim().isEmpty()) {
            return false;
        }
        
        String query = userQuery.toLowerCase();
        String[] keywords = {
            "知识库", "用了什么", "参考", "来源", "依据", "根据什么",
            "资料", "文档", "书籍", "参考书", "教材", "教程"
        };
        
        for (String keyword : keywords) {
            if (query.contains(keyword)) {
                return true;
            }
        }
        
        return false;
    }

    /**
     * 带分数的文档片段
     */
    private static class ChunkWithScore {
        DocumentChunk chunk;
        double score;

        ChunkWithScore(DocumentChunk chunk, double score) {
            this.chunk = chunk;
            this.score = score;
        }
    }
}

