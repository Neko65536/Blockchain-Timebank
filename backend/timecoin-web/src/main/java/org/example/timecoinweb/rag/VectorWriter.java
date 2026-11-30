package org.example.timecoinweb.rag;

import java.util.List;

/**
 * 向量库写契约：入库/删除。与只读的 {@link VectorIndex} 分离，
 * 使「内存实现」（从 DB 重建，无需写）与「Milvus 实现」（需双写）可各自装配。
 */
public interface VectorWriter {
    /** 覆盖式写入某文档的全部 chunk（先删旧再插入）。 */
    void upsert(String embeddingKey, String documentId, String title, int audience, List<Chunk> chunks);
    /** 删除某文档的全部 chunk。 */
    void deleteDocument(String embeddingKey, String documentId);

    record Chunk(String chunkId, String text, int ordinal, double[] vector) {}
}
