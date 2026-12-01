package org.example.timecoinweb.rag;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.milvus.v2.service.index.request.ListIndexesReq;
import io.milvus.v2.service.collection.request.GetLoadStateReq;
import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.ConsistencyLevel;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.index.request.CreateIndexReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.UpsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Milvus 向量后端：collection 按 embedding 配置隔离（换模型即换 collection），
 * 角色过滤走标量字段 audience，余弦走 COSINE + HNSW。懒加载 + 幂等建库建索引。
 * 仅在 {@code rag.index=milvus} 时装配；Milvus 不可用时抛异常（不静默降级，与 EmbeddingService 一致）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.index", havingValue = "milvus")
public class MilvusVectorIndex implements VectorIndex, VectorWriter {
    private static final Gson GSON = new Gson();
    private final String uri;
    private final String token;
    private final int dimensions;
    private final MilvusClientV2 client;
    private final ConcurrentHashMap<String, Boolean> ready = new ConcurrentHashMap<>();

    public MilvusVectorIndex(@Value("${rag.milvus-uri:http://localhost:19530}") String uri,
                             @Value("${rag.milvus-token:}") String token,
                             @Value("${ai.rag.embedding-dimensions:512}") int dimensions) {
        this.uri = uri;
        this.token = token;
        this.dimensions = dimensions;
        var builder = ConnectConfig.builder().uri(uri);
        if (token != null && !token.isBlank()) builder.token(token);
        this.client = new MilvusClientV2(builder.build());
        log.info("Milvus RAG 后端已启用: uri={}, dim={}", uri, dimensions);
    }

    /** collection 名：rag_ + embeddingKey 前 12 位（换 embedding 配置即换集合，避免语义不兼容的向量混存）。 */
    private String collection(String embeddingKey) {
        return "rag_" + embeddingKey.substring(0, 12);
    }

    @Override
    public List<Hit> search(long version, String embeddingKey, int role, double[] query, int topK, double minimumScore) {
        String name = collection(embeddingKey);
        ensureCollection(name);
        // 角色过滤：audience 0=全员可见；管理员(3)不过滤，老人/志愿者按 audience in [0, role]
        String filter = role == 3 ? null : "audience in [0, " + role + "]";
        var req = SearchReq.builder()
                .collectionName(name)
                .data(List.of(new FloatVec(toFloat(query))))
                .annsField("vector")
                .metricType(IndexParam.MetricType.COSINE)
                .topK(topK)
                .outputFields(List.of("id", "document_id", "title", "text", "ordinal", "audience"))
                .consistencyLevel(ConsistencyLevel.STRONG);
        if (filter != null) req.filter(filter);
        SearchResp resp = client.search(req.build());
        List<Hit> hits = new ArrayList<>();
        List<SearchResp.SearchResult> rows = resp.getSearchResults().get(0);
        for (SearchResp.SearchResult row : rows) {
            if (row.getScore() < minimumScore) continue;
            Map<String, Object> e = row.getEntity();
            hits.add(new Hit((String) e.get("id"), (String) e.get("document_id"), (String) e.get("title"),
                    (String) e.get("text"), ((Number) e.get("ordinal")).intValue(), row.getScore()));
        }
        return hits;
    }

    @Override
    public void upsert(String embeddingKey, String documentId, String title, int audience, List<Chunk> chunks) {
        String name = collection(embeddingKey);
        ensureCollection(name);

        if (chunks.isEmpty()) return;
        List<JsonObject> rows = new ArrayList<>(chunks.size());
        for (Chunk c : chunks) {
            JsonObject row = new JsonObject();
            row.addProperty("id", c.chunkId());
            row.addProperty("document_id", documentId);
            row.addProperty("title", title);
            row.addProperty("text", c.text());
            row.addProperty("ordinal", c.ordinal());
            row.addProperty("audience", audience);
            row.add("vector", GSON.toJsonTree(toFloat(c.vector())));
            rows.add(row);
        }
        client.upsert(UpsertReq.builder().collectionName(name).data(rows).build());
    }

    @Override
    public void deleteDocument(String embeddingKey, String documentId) {
        String name = collection(embeddingKey);
        ensureCollection(name);
        client.delete(DeleteReq.builder().collectionName(name)
                .filter("document_id == \"" + documentId + "\"").build());
    }

    /** 幂等建库：已存在则复用；并发首次访问由 ready 表 + synchronized 保证只建一次。 */
    private synchronized void ensureCollection(String name) {
        if (Boolean.TRUE.equals(ready.get(name))) return;
        if (!client.hasCollection(HasCollectionReq.builder().collectionName(name).build())) {
            CreateCollectionReq.CollectionSchema schema = MilvusClientV2.CreateSchema();
            schema.addField(AddFieldReq.builder().fieldName("id").dataType(DataType.VarChar).maxLength(64).isPrimaryKey(true).build());
            schema.addField(AddFieldReq.builder().fieldName("document_id").dataType(DataType.VarChar).maxLength(64).build());
            schema.addField(AddFieldReq.builder().fieldName("title").dataType(DataType.VarChar).maxLength(512).build());
            schema.addField(AddFieldReq.builder().fieldName("text").dataType(DataType.VarChar).maxLength(16384).build());
            schema.addField(AddFieldReq.builder().fieldName("ordinal").dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName("audience").dataType(DataType.Int64).build());
            schema.addField(AddFieldReq.builder().fieldName("vector").dataType(DataType.FloatVector).dimension(dimensions).build());
            client.createCollection(CreateCollectionReq.builder().collectionName(name).collectionSchema(schema).build());
        }
        if (client.listIndexes(ListIndexesReq.builder().collectionName(name).fieldName("vector").build()).isEmpty()) {
            client.createIndex(CreateIndexReq.builder().collectionName(name)
                    .indexParams(List.of(IndexParam.builder().fieldName("vector")
                            .indexType(IndexParam.IndexType.HNSW).metricType(IndexParam.MetricType.COSINE).build()))
                    .build());
        }
        if (!client.getLoadState(GetLoadStateReq.builder().collectionName(name).build())) {
            client.loadCollection(LoadCollectionReq.builder().collectionName(name).build());
        }
        ready.put(name, Boolean.TRUE);
        log.info("Milvus collection 已创建并加载: {}", name);
    }

    private static float[] toFloat(double[] vector) {
        float[] f = new float[vector.length];
        for (int i = 0; i < vector.length; i++) f[i] = (float) vector[i];
        return f;
    }

    @PreDestroy
    public void close() {
        try { client.close(); } catch (Exception ignored) { }
    }
}
