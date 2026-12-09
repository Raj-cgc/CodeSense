package devPilot.backend.services.ai;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import devPilot.backend.config.QdrantIndexConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class CodeContextRetriever {
    private static final String NO_MATCHES = "(no matching code chunks found)";
    private static final int MAX_SEARCH_ATTEMPTS = 3;

    private final VectorStore vectorStore;
    private final CitationMapper citationMapper;

    public RetrievedContext retrieve(UUID repositoryId, String question) {
        var filter = new FilterExpressionBuilder()
                .eq(RagSettings.METADATA_REPO_ID, repositoryId.toString())
                .build();

        var search = SearchRequest.builder()
                .query(question)
                .topK(RagSettings.TOP_K_CHUNKS)
                .filterExpression(filter)
                .build();

        List<Document> documents = searchWithRetry(search);

        var citations = documents.stream()
                .map(citationMapper::fromDocument)
                .distinct()
                .toList();

        var contextText = documents.stream()
                .map(doc -> {
                    String path = String.valueOf(doc.getMetadata().getOrDefault("filePath", "file"));
                    return "--- File: " + path + " ---\n" + doc.getText();
                })
                .collect(Collectors.joining("\n\n"));

        if (contextText.isBlank()) {
            contextText = NO_MATCHES;
        }

        return new RetrievedContext(citations, contextText);
    }

    private List<Document> searchWithRetry(SearchRequest search) {
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= MAX_SEARCH_ATTEMPTS; attempt++) {
            try {
                return vectorStore.similaritySearch(search);
            } catch (RuntimeException ex) {
                lastError = ex;
                if (attempt == MAX_SEARCH_ATTEMPTS || !QdrantIndexConfig.isTransientGrpcError(ex)) {
                    throw ex;
                }
                log.warn("Qdrant similaritySearch transient failure (attempt {}/{}): {}",
                        attempt, MAX_SEARCH_ATTEMPTS, ex.getMessage());
                try {
                    Thread.sleep(600L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw lastError;
    }
}
