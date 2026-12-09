package devPilot.backend.services.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.AbstractEmbeddingModel;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

import devPilot.backend.entity.CodeChunk;
import devPilot.backend.repository.CodeChunkRepository;

class MySqlVectorStoreTest {

    @Test
    void addEncodesEmbeddingsAndDeleteExtractsRepoId() {
        List<CodeChunk> savedChunks = new ArrayList<>();
        List<String> deletedRepoIds = new ArrayList<>();

        CodeChunkRepository repo = (CodeChunkRepository) Proxy.newProxyInstance(
                CodeChunkRepository.class.getClassLoader(),
                new Class<?>[] { CodeChunkRepository.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "saveAll" -> {
                        @SuppressWarnings("unchecked")
                        Iterable<CodeChunk> items = (Iterable<CodeChunk>) args[0];
                        items.forEach(savedChunks::add);
                        yield savedChunks;
                    }
                    case "deleteByRepoId" -> {
                        deletedRepoIds.add((String) args[0]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        EmbeddingModel embeddingModel = new AbstractEmbeddingModel() {
            @Override
            public float[] embed(Document document) {
                return new float[] { 1.0f, 0.0f, 0.0f };
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                return texts.stream().map(t -> new float[] { 1.0f, 2.0f, 3.0f }).toList();
            }

            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                List<Embedding> embeddings = List.of(new Embedding(new float[] { 1.0f, 2.0f, 3.0f }, 0));
                return new EmbeddingResponse(embeddings, new EmbeddingResponseMetadata());
            }
        };

        MySqlVectorStore store = new MySqlVectorStore(embeddingModel, repo, new JdbcTemplate());

        Document doc = new Document(
                "console.log('hi');",
                Map.of(
                        RagSettings.METADATA_REPO_ID, "repo-123",
                        "filePath", "src/app.js",
                        "language", "js",
                        "chunkIndex", 0));
        store.add(List.of(doc));

        assertEquals(1, savedChunks.size());
        CodeChunk chunk = savedChunks.get(0);
        assertEquals("repo-123", chunk.getRepoId());
        assertEquals("src/app.js", chunk.getFilePath());
        assertEquals("js", chunk.getLanguage());
        assertEquals(0, chunk.getChunkIndex());
        assertEquals(3 * Float.BYTES, chunk.getEmbedding().length);

        var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, "repo-123").build();
        assertEquals("repo-123", MySqlVectorStore.extractRepoId(filter));

        store.delete(filter);
        assertEquals(List.of("repo-123"), deletedRepoIds);
    }

    @Test
    void cosineSimilarityRanksMatchingVectorsHighest() {
        byte[] identical = MySqlVectorStore.encodeFloats(new float[] { 1.0f, 0.0f, 0.0f });
        byte[] partial = MySqlVectorStore.encodeFloats(new float[] { 1.0f, 1.0f, 0.0f });
        byte[] orthogonal = MySqlVectorStore.encodeFloats(new float[] { 0.0f, 1.0f, 0.0f });

        float[] query = new float[] { 1.0f, 0.0f, 0.0f };
        double scoreIdentical = MySqlVectorStore.cosineSimilarity(query, 1.0, identical);
        double scorePartial = MySqlVectorStore.cosineSimilarity(query, 1.0, partial);
        double scoreOrthogonal = MySqlVectorStore.cosineSimilarity(query, 1.0, orthogonal);

        assertEquals(1.0, scoreIdentical, 1e-6);
        assertTrue(scorePartial > 0.70 && scorePartial < 0.72);
        assertEquals(0.0, scoreOrthogonal, 1e-6);
    }
}
