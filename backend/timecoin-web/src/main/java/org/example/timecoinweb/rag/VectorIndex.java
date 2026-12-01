package org.example.timecoinweb.rag;

import lombok.Value;
import java.util.List;

/** 内存及Milvus共用的向量召回契约。 */
public interface VectorIndex {
    List<Hit> search(long version, String embeddingKey, int role, double[] query, int topK, double minimumScore);
    @Value
    class Hit {
        String chunkId;
        String documentId;
        String title;
        String text;
        int ordinal;
        double score;
    }
}
