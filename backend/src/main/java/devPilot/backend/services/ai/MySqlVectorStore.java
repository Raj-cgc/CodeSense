package devPilot.backend.services.ai;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import devPilot.backend.entity.CodeChunk;
import devPilot.backend.repository.CodeChunkRepository;
import lombok.RequiredArgsConstructor;

/**
 * MySQL-backed {@link VectorStore} storing embeddings as raw IEEE-754 float bytes in
 * {@code code_chunks} and computing exact cosine similarity in Java per repository.
 */
@Service
@ConditionalOnProperty(name = "spring.ai.vectorstore.type", havingValue = "mysql", matchIfMissing = true)
@RequiredArgsConstructor
public class MySqlVectorStore implements VectorStore {

    private final EmbeddingModel embeddingModel;
    private final CodeChunkRepository codeChunkRepository;
    private final JdbcTemplate jdbcTemplate;

    @Override
    public void add(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return;
        }

        List<String> texts = documents.stream()
                .map(doc -> doc.getText() != null ? doc.getText() : "")
                .toList();
        List<float[]> vectors = embeddingModel.embed(texts);

        List<CodeChunk> chunks = new ArrayList<>(documents.size());
        for (int i = 0; i < documents.size(); i++) {
            Document doc = documents.get(i);
            float[] vector = i < vectors.size() ? vectors.get(i) : new float[0];
            Map<String, Object> meta = doc.getMetadata();

            String id = doc.getId() != null && !doc.getId().isBlank()
                    ? doc.getId()
                    : UUID.randomUUID().toString();
            String repoId = stringMeta(meta, RagSettings.METADATA_REPO_ID, "");
            String filePath = truncate(stringMeta(meta, "filePath", ""), 1000);
            String language = truncate(stringMeta(meta, "language", null), 64);
            int chunkIndex = intMeta(meta, "chunkIndex", 0);
            String content = doc.getText() != null ? doc.getText() : "";

            chunks.add(CodeChunk.builder()
                    .id(id)
                    .repoId(repoId)
                    .filePath(filePath)
                    .language(language)
                    .chunkIndex(chunkIndex)
                    .content(content)
                    .embedding(encodeFloats(vector))
                    .build());
        }

        codeChunkRepository.saveAll(chunks);
    }

    @Override
    public void delete(List<String> idList) {
        if (idList != null && !idList.isEmpty()) {
            codeChunkRepository.deleteAllByIdInBatch(idList);
        }
    }

    @Override
    public void delete(Filter.Expression filterExpression) {
        String repoId = extractRepoId(filterExpression);
        if (repoId != null && !repoId.isBlank()) {
            codeChunkRepository.deleteByRepoId(repoId);
        }
    }

    @Override
    public List<Document> similaritySearch(SearchRequest request) {
        if (request == null || request.getQuery() == null || request.getQuery().isBlank()) {
            return List.of();
        }

        float[] queryVec = embeddingModel.embed(request.getQuery());
        double queryNorm = vectorNorm(queryVec);
        if (queryNorm == 0.0) {
            return List.of();
        }

        String repoId = request.hasFilterExpression() ? extractRepoId(request.getFilterExpression()) : null;
        int topK = Math.max(1, request.getTopK());
        double threshold = request.getSimilarityThreshold();

        PriorityQueue<ScoredId> topHeap = new PriorityQueue<>(topK, Comparator.comparingDouble(ScoredId::score));

        String sql = repoId != null
                ? "SELECT id, embedding FROM code_chunks WHERE repo_id = ?"
                : "SELECT id, embedding FROM code_chunks";

        jdbcTemplate.query(
                con -> {
                    var ps = con.prepareStatement(sql);
                    if (repoId != null) {
                        ps.setString(1, repoId);
                    }
                    return ps;
                },
                rs -> {
                    String id = rs.getString(1);
                    byte[] rawEmbedding = rs.getBytes(2);
                    double score = cosineSimilarity(queryVec, queryNorm, rawEmbedding);
                    if (threshold > 0.0 && score < threshold) {
                        return;
                    }
                    if (topHeap.size() < topK) {
                        topHeap.offer(new ScoredId(id, score));
                    } else if (score > topHeap.peek().score()) {
                        topHeap.poll();
                        topHeap.offer(new ScoredId(id, score));
                    }
                });

        if (topHeap.isEmpty()) {
            return List.of();
        }

        Map<String, Double> scoresById = new HashMap<>(topHeap.size());
        for (ScoredId item : topHeap) {
            scoresById.put(item.id(), item.score());
        }

        List<CodeChunk> chunks = codeChunkRepository.findAllById(scoresById.keySet());
        return chunks.stream()
                .sorted((a, b) -> Double.compare(
                        scoresById.getOrDefault(b.getId(), 0.0),
                        scoresById.getOrDefault(a.getId(), 0.0)))
                .map(chunk -> toDocument(chunk, scoresById.getOrDefault(chunk.getId(), 0.0)))
                .toList();
    }

    private static Document toDocument(CodeChunk chunk, double score) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put(RagSettings.METADATA_REPO_ID, chunk.getRepoId());
        metadata.put("filePath", chunk.getFilePath());
        if (chunk.getLanguage() != null) {
            metadata.put("language", chunk.getLanguage());
        }
        metadata.put("chunkIndex", chunk.getChunkIndex());
        return Document.builder()
                .id(chunk.getId())
                .text(chunk.getContent())
                .metadata(metadata)
                .score(score)
                .build();
    }

    static byte[] encodeFloats(float[] vector) {
        if (vector == null || vector.length == 0) {
            return new byte[0];
        }
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vector) {
            buffer.putFloat(v);
        }
        return buffer.array();
    }

    static double cosineSimilarity(float[] queryVec, double queryNorm, byte[] rawEmbedding) {
        if (rawEmbedding == null || rawEmbedding.length == 0 || queryNorm == 0.0) {
            return 0.0;
        }
        int dims = Math.min(queryVec.length, rawEmbedding.length / Float.BYTES);
        if (dims == 0) {
            return 0.0;
        }
        ByteBuffer buffer = ByteBuffer.wrap(rawEmbedding).order(ByteOrder.LITTLE_ENDIAN);
        double dot = 0.0;
        double docNormSq = 0.0;
        for (int i = 0; i < dims; i++) {
            float v = buffer.getFloat();
            dot += queryVec[i] * (double) v;
            docNormSq += (double) v * v;
        }
        if (docNormSq == 0.0) {
            return 0.0;
        }
        return dot / (queryNorm * Math.sqrt(docNormSq));
    }

    private static double vectorNorm(float[] vec) {
        if (vec == null || vec.length == 0) {
            return 0.0;
        }
        double sum = 0.0;
        for (float v : vec) {
            sum += (double) v * v;
        }
        return Math.sqrt(sum);
    }

    static String extractRepoId(Filter.Expression expr) {
        if (expr == null) {
            return null;
        }
        if (expr.type() == Filter.ExpressionType.EQ
                && expr.left() instanceof Filter.Key key
                && RagSettings.METADATA_REPO_ID.equals(key.key())
                && expr.right() instanceof Filter.Value value) {
            return value.value() != null ? String.valueOf(value.value()) : null;
        }
        String fromLeft = extractFromOperand(expr.left());
        if (fromLeft != null) {
            return fromLeft;
        }
        return extractFromOperand(expr.right());
    }

    private static String extractFromOperand(Filter.Operand operand) {
        if (operand instanceof Filter.Expression nested) {
            return extractRepoId(nested);
        }
        if (operand instanceof Filter.Group group) {
            return extractRepoId(group.content());
        }
        return null;
    }

    private static String stringMeta(Map<String, Object> meta, String key, String fallback) {
        if (meta == null) {
            return fallback;
        }
        Object val = meta.get(key);
        return val != null ? String.valueOf(val) : fallback;
    }

    private static int intMeta(Map<String, Object> meta, String key, int fallback) {
        if (meta == null) {
            return fallback;
        }
        Object val = meta.get(key);
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val != null) {
            try {
                return Integer.parseInt(String.valueOf(val));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static String truncate(String val, int maxLen) {
        if (val == null || val.length() <= maxLen) {
            return val;
        }
        return val.substring(0, maxLen);
    }

    private record ScoredId(String id, double score) {
    }
}
