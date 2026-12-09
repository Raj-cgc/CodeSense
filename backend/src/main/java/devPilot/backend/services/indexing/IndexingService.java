package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import devPilot.backend.config.QdrantIndexConfig;
import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {
    private static final int VECTOR_BATCH_SIZE = 20;
    private static final int MAX_VECTOR_RETRIES = 5;
    private static final int PROGRESS_EVERY_N_FILES = 5;

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;
    private final VectorStore vectorStore;

    private final ConcurrentHashMap<UUID, UUID> activeJobs = new ConcurrentHashMap<>();

    @Value("${app.indexing.max-file-bytes:102400}")
    private long maxFileBytes;

    @EventListener(ApplicationReadyEvent.class)
    public void cleanupStaleIndexingOnStartup() {
        try {
            int updated = repositoryRepository.updateStatusForOldStatus(
                    IndexStatus.INDEXING,
                    IndexStatus.FAILED,
                    "Indexing was interrupted by a server restart. Please retry.");
            if (updated > 0) {
                log.info("Reset {} stale indexing jobs to FAILED on startup", updated);
            }
        } catch (Exception ex) {
            log.warn("Could not clean up stale indexing jobs on startup: {}", ex.getMessage());
        }
    }

    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        activeJobs.put(repoId, UUID.randomUUID());

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
    }

    public Repository cancelIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        activeJobs.remove(repoId);

        repo.setIndexStatus(IndexStatus.FAILED);
        repo.setErrorMessage("Indexing cancelled by user");
        repo.setUpdatedAt(Instant.now());
        return repositoryRepository.save(repo);
    }

    @Async("indexingExecutor")
    public void indexAsync(UUID repoId, UUID userId) {
        UUID jobId = activeJobs.computeIfAbsent(repoId, ignored -> UUID.randomUUID());
        try {
            doIndex(repoId, userId, jobId);
        } catch (IndexingCancelledException ex) {
            log.info("Indexing job {} stopped for repo {} (cancelled or superseded)", jobId, repoId);
        } catch (Exception ex) {
            log.error("Indexing failed for repo {}", repoId, ex);
            if (isJobActive(repoId, jobId)) {
                markFailed(repoId, formatErrorMessage(ex));
            }
        } finally {
            activeJobs.remove(repoId, jobId);
        }
    }

    private void doIndex(UUID repoId, UUID userId, UUID jobId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));
        String token = userService.decryptAccessToken(userService.requiredById(userId));

        ensureJobActive(repoId, jobId);
        deleteExistingVectors(repoId.toString());

        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());
        List<String> filePaths = listIndexableFiles(tree);

        updateProgress(repoId, filePaths.size(), 0, 0, IndexStatus.INDEXING, null);

        List<Document> batch = new ArrayList<>();
        int processed = 0;
        int totalChunks = 0;
        int consecutiveFileErrors = 0;

        for (String path : filePaths) {
            ensureJobActive(repoId, jobId);
            try {
                String content = gitHubApiClient.getFileContent(
                        token, repo.getOwner(), repo.getName(), path);
                List<Document> chunks = codeChunker.chunkFile(repoId.toString(), path, content);
                if (!chunks.isEmpty()) {
                    batch.addAll(chunks);
                }
                consecutiveFileErrors = 0;
            } catch (Exception ex) {
                log.warn("Skipping file {} in {}: {}", path, repo.getFullName(), ex.getMessage());
                consecutiveFileErrors++;
                if (consecutiveFileErrors >= 15 && totalChunks == 0 && batch.isEmpty()) {
                    throw new RuntimeException(
                            "Indexing aborted: failed to fetch repository files. Last error: " + ex.getMessage(), ex);
                }
            }

            if (batch.size() >= VECTOR_BATCH_SIZE) {
                totalChunks += flushBatchWithRetry(batch, repoId, jobId);
                batch.clear();
                sleepQuietly(300L);
            }

            processed++;
            if (processed % PROGRESS_EVERY_N_FILES == 0 || processed == filePaths.size()) {
                ensureJobActive(repoId, jobId);
                updateProgress(repoId, filePaths.size(), processed, totalChunks, IndexStatus.INDEXING, null);
            }
            rateLimiter.pause();
        }

        if (!batch.isEmpty()) {
            ensureJobActive(repoId, jobId);
            totalChunks += flushBatchWithRetry(batch, repoId, jobId);
            batch.clear();
        }

        ensureJobActive(repoId, jobId);
        markReady(repoId, filePaths.size(), processed, totalChunks, repo.getFullName());
    }

    private int flushBatchWithRetry(List<Document> docs, UUID repoId, UUID jobId) {
        int flushed = 0;
        for (int i = 0; i < docs.size(); i += VECTOR_BATCH_SIZE) {
            ensureJobActive(repoId, jobId);
            int end = Math.min(i + VECTOR_BATCH_SIZE, docs.size());
            List<Document> subBatch = new ArrayList<>(docs.subList(i, end));
            addSubBatchWithRetry(subBatch, repoId, jobId);
            flushed += subBatch.size();
        }
        return flushed;
    }

    private void addSubBatchWithRetry(List<Document> subBatch, UUID repoId, UUID jobId) {
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= MAX_VECTOR_RETRIES; attempt++) {
            ensureJobActive(repoId, jobId);
            try {
                vectorStore.add(subBatch);
                return;
            } catch (RuntimeException ex) {
                lastError = ex;
                boolean retryable = QdrantIndexConfig.isTransientGrpcError(ex);
                if (!retryable || attempt == MAX_VECTOR_RETRIES) {
                    break;
                }
                long backoffMs = Math.min(1500L * (1L << (attempt - 1)), 20_000L);
                log.warn("Qdrant upsert failed for repo {} (batch size {}, attempt {}/{}): {}. Retrying in {} ms...",
                        repoId, subBatch.size(), attempt, MAX_VECTOR_RETRIES, rootCauseMessage(ex), backoffMs);
                sleepQuietly(backoffMs);
            }
        }

        // If a batch of > 1 still hit a transient gRPC/payload error, split in half and retry each half.
        if (lastError != null && QdrantIndexConfig.isTransientGrpcError(lastError) && subBatch.size() > 1) {
            int mid = subBatch.size() / 2;
            log.warn("Splitting failed batch of {} into {} and {} for repo {}",
                    subBatch.size(), mid, subBatch.size() - mid, repoId);
            addSubBatchWithRetry(new ArrayList<>(subBatch.subList(0, mid)), repoId, jobId);
            addSubBatchWithRetry(new ArrayList<>(subBatch.subList(mid, subBatch.size())), repoId, jobId);
            return;
        }

        throw lastError != null ? lastError
                : new RuntimeException("Failed to upsert vector batch for repo " + repoId);
    }

    private void deleteExistingVectors(String repoId) {
        var filter = new FilterExpressionBuilder().eq(RagSettings.METADATA_REPO_ID, repoId).build();
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                vectorStore.delete(filter);
                return;
            } catch (Exception ex) {
                if (attempt < 3 && QdrantIndexConfig.isTransientGrpcError(ex)) {
                    log.warn("Transient error deleting existing vectors for repo {} (attempt {}/3): {}",
                            repoId, attempt, rootCauseMessage(ex));
                    sleepQuietly(1000L * attempt);
                } else {
                    log.warn("Could not delete existing vectors for repo {}: {}", repoId, rootCauseMessage(ex));
                    return;
                }
            }
        }
    }

    private static String rootCauseMessage(Throwable ex) {
        Throwable curr = ex;
        Throwable lastNonNull = ex;
        while (curr != null) {
            if (curr.getMessage() != null && !curr.getMessage().isBlank()) {
                lastNonNull = curr;
            }
            curr = curr.getCause();
        }
        return lastNonNull.getClass().getSimpleName() + ": " + lastNonNull.getMessage();
    }

    private static String formatErrorMessage(Throwable ex) {
        String msg = ex.getMessage();
        Throwable root = ex;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        if (root != ex && root.getMessage() != null && (msg == null || !msg.contains(root.getMessage()))) {
            msg = (msg != null ? msg + " — " : "") + root.getMessage();
        }
        return msg != null ? msg : ex.getClass().getSimpleName();
    }

    private boolean isJobActive(UUID repoId, UUID jobId) {
        return jobId.equals(activeJobs.get(repoId));
    }

    private void ensureJobActive(UUID repoId, UUID jobId) {
        if (!isJobActive(repoId, jobId)) {
            throw new IndexingCancelledException();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IndexingCancelledException();
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }

        List<Map<String, Object>> entries = (List<Map<String, Object>>) tree.get("tree");
        return entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n ? n.longValue() : 0L;
                    return fileFilter.isEligible(path, size, maxFileBytes);
                })
                .map(entry -> String.valueOf(entry.get("path")))
                .toList();
    }

    @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

    @Transactional
    protected void markReady(UUID repoId, int totalFiles, int processedFiles, int totalChunks, String fullName) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
        log.info("Indexed {} files ({} chunks) for {}", processedFiles, totalChunks, fullName);
    }

    @Transactional
    protected void markFailed(UUID repoId, String message) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

    private static final class IndexingCancelledException extends RuntimeException {
    }
}
