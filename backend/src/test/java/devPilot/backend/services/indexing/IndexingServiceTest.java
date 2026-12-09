package devPilot.backend.services.indexing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.test.util.ReflectionTestUtils;

import devPilot.backend.config.QdrantIndexConfig;
import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.entity.User;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

class IndexingServiceTest {

    private IndexingService createService(
            Repository repo,
            List<String> files,
            AtomicInteger addCalls,
            List<Document> storedDocs,
            RuntimeException nonTransientError) {

        RepositoryRepository repositoryRepository = (RepositoryRepository) Proxy.newProxyInstance(
                RepositoryRepository.class.getClassLoader(),
                new Class<?>[] { RepositoryRepository.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByIdAndUserId", "findById" -> Optional.of(repo);
                    case "save" -> args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });

        User user = new User();
        user.setId(repo.getUserId());

        UserService userService = new UserService(null, null) {
            @Override
            public User requiredById(UUID id) {
                return user;
            }

            @Override
            public String decryptAccessToken(User u) {
                return "gh-token";
            }
        };

        GithubApiClient gitHubApiClient = new GithubApiClient(null) {
            @Override
            public Map<String, Object> getRepoTree(String accessToken, String owner, String repoName, String branch) {
                List<Map<String, Object>> entries = files.stream()
                        .map(path -> Map.<String, Object>of("type", "blob", "path", path, "size", 100))
                        .toList();
                return Map.of("tree", entries);
            }

            @Override
            public String getFileContent(String accessToken, String owner, String repoName, String path) {
                return "export const file = '" + path + "';";
            }
        };

        VectorStore vectorStore = new VectorStore() {
            @Override
            public void add(List<Document> documents) {
                if (nonTransientError != null) {
                    throw nonTransientError;
                }
                if (addCalls.incrementAndGet() == 1) {
                    throw new RuntimeException(new ExecutionException(
                            new StatusRuntimeException(Status.UNAVAILABLE
                                    .withDescription("io exception")
                                    .withCause(new SocketException("Connection reset by peer")))));
                }
                storedDocs.addAll(documents);
            }

            @Override
            public void delete(List<String> idList) {
            }

            @Override
            public void delete(Filter.Expression filterExpression) {
            }

            @Override
            public List<Document> similaritySearch(SearchRequest request) {
                return List.of();
            }
        };

        CodeFileFilter fileFilter = new CodeFileFilter();
        IndexingService service = new IndexingService(
                repositoryRepository,
                userService,
                gitHubApiClient,
                fileFilter,
                new CodeChunker(800, fileFilter),
                new GitHubRateLimiter(0),
                vectorStore);
        ReflectionTestUtils.setField(service, "maxFileBytes", 102400L);
        return service;
    }

    @Test
    void indexAsyncRetriesTransientQdrantResetOnFinalBatchAndMarksReady() {
        UUID repoId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Repository repo = Repository.builder()
                .id(repoId)
                .userId(userId)
                .githubRepoId(123L)
                .owner("Raj-cgc")
                .name("MediBuddy")
                .fullName("Raj-cgc/MediBuddy")
                .defaultBranch("main")
                .indexStatus(IndexStatus.PENDING)
                .build();

        AtomicInteger addCalls = new AtomicInteger(0);
        List<Document> storedDocs = new ArrayList<>();
        IndexingService indexingService = createService(
                repo,
                List.of("src/index.js", "controllers/userController.js"),
                addCalls,
                storedDocs,
                null);

        indexingService.startIndexing(repoId, userId);
        indexingService.indexAsync(repoId, userId);

        assertEquals(IndexStatus.READY, repo.getIndexStatus());
        assertNull(repo.getErrorMessage());
        assertEquals(2, repo.getFilesTotal());
        assertEquals(2, repo.getFilesProcessed());
        assertEquals(2, repo.getChunkCount());
        assertEquals(2, storedDocs.size());
        assertEquals(2, addCalls.get());
    }

    @Test
    void indexAsyncMarksFailedWhenNonTransientErrorOccurs() {
        UUID repoId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Repository repo = Repository.builder()
                .id(repoId)
                .userId(userId)
                .githubRepoId(123L)
                .owner("Raj-cgc")
                .name("MediBuddy")
                .fullName("Raj-cgc/MediBuddy")
                .defaultBranch("main")
                .indexStatus(IndexStatus.PENDING)
                .build();

        IndexingService indexingService = createService(
                repo,
                List.of("src/app.js"),
                new AtomicInteger(),
                new ArrayList<>(),
                new IllegalArgumentException("Invalid vector dimensions: expected 3072, got 768"));

        indexingService.startIndexing(repoId, userId);
        indexingService.indexAsync(repoId, userId);

        assertEquals(IndexStatus.FAILED, repo.getIndexStatus());
        assertTrue(repo.getErrorMessage().contains("Invalid vector dimensions"));
    }

    @Test
    void transientGrpcErrorDetectionMatchesConnectionResetAndStatus() {
        Throwable grpcReset = new RuntimeException(new ExecutionException(
                new StatusRuntimeException(Status.UNAVAILABLE.withDescription("io exception"))));
        assertTrue(QdrantIndexConfig.isTransientGrpcError(grpcReset));
        assertTrue(QdrantIndexConfig.isTransientGrpcError(new SocketException("Connection reset by peer")));
        assertFalse(QdrantIndexConfig.isTransientGrpcError(new IllegalArgumentException("bad dimension")));
    }
}

