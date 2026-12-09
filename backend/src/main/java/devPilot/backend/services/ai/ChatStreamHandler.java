package devPilot.backend.services.ai;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import devPilot.backend.dto.ChatMessageResponse;
import devPilot.backend.dto.CitationDto;
import devPilot.backend.entity.ChatMessage;
import devPilot.backend.entity.MessageRole;
import devPilot.backend.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Generation step: retrieve RAG context and stream Gemini tokens over SSE with
 * automatic rate-limit retry, fallback models, and safe SSE error events.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ChatStreamHandler {

    private static final Pattern RETRY_DELAY_PATTERN = Pattern.compile(
            "retry(?:Delay\"?\\s*:\\s*\"?|\\s+in\\s+)(\\d+(?:\\.\\d+)?)\\s*s",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> FALLBACK_MODELS = List.of(
            "gemini-3.6-flash",
            "gemini-flash-latest",
            "gemini-3.5-flash-lite",
            "gemini-flash-lite-latest",
            "gemini-3.5-flash",
            "gemini-3.7-flash",
            "gemini-3.8-flash");

    private final ChatModel chatModel;
    private final ChatMessageRepository chatMessageRepository;
    private final CitationMapper citationMapper;
    private final CodeContextRetriever codeContextRetriever;
    private final ChatPromptBuilder chatPromptBuilder;

    @Value("${spring.ai.google.genai.chat.options.model:gemini-3.6-flash}")
    private String primaryModel;

    @Value("${spring.ai.google.genai.chat.options.temperature:0.2}")
    private Double temperature;

    public SseEmitter streamReply(
            UUID sessionId,
            UUID repositoryId,
            String repositoryFullName,
            ChatMessageResponse savedUserMessage,
            String userContent) {

        SseEmitter emitter = new SseEmitter(RagSettings.STREAM_TIMEOUT_MS);
        AtomicBoolean finished = new AtomicBoolean(false);
        emitter.onCompletion(() -> finished.set(true));
        emitter.onTimeout(() -> finished.set(true));
        emitter.onError(err -> finished.set(true));

        try {
            emitter.send(SseEmitter.event()
                    .name("user_message")
                    .data(savedUserMessage, MediaType.APPLICATION_JSON));
        } catch (Exception ex) {
            finished.set(true);
            emitter.complete();
            return emitter;
        }

        Thread.startVirtualThread(() -> runRagAndStream(
                emitter, finished, sessionId, repositoryId, repositoryFullName, userContent));

        return emitter;
    }

    private void runRagAndStream(
            SseEmitter emitter,
            AtomicBoolean finished,
            UUID sessionId,
            UUID repositoryId,
            String repositoryFullName,
            String userContent) {

        AtomicBoolean keepAliveActive = new AtomicBoolean(true);
        Thread keepAliveThread = Thread.startVirtualThread(() -> {
            while (keepAliveActive.get() && !finished.get()) {
                try {
                    Thread.sleep(4000);
                    if (keepAliveActive.get() && !finished.get()) {
                        emitter.send(SseEmitter.event().comment("keepalive"));
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception ignored) {
                    return;
                }
            }
        });

        try {
            RetrievedContext retrievedContext = codeContextRetriever.retrieve(repositoryId, userContent);
            if (finished.get()) {
                return;
            }

            String systemPrompt = chatPromptBuilder.systemPrompt(repositoryFullName);
            String userPrompt = chatPromptBuilder.userPrompt(retrievedContext.contextText(), userContent);

            keepAliveActive.set(false);
            keepAliveThread.interrupt();

            streamWithRetryAndFallback(
                    emitter,
                    finished,
                    sessionId,
                    retrievedContext.citations(),
                    systemPrompt,
                    userPrompt);
        } catch (Exception ex) {
            keepAliveActive.set(false);
            keepAliveThread.interrupt();
            log.error("Chat pipeline failed for session {}", sessionId, ex);
            sendErrorAndComplete(emitter, finished, toFriendlyErrorMessage(ex));
        }
    }

    private void streamWithRetryAndFallback(
            SseEmitter emitter,
            AtomicBoolean finished,
            UUID sessionId,
            List<CitationDto> citations,
            String systemPrompt,
            String userPrompt) {

        List<String> candidates = buildModelCandidates();
        List<String> retryableCandidates = new ArrayList<>();
        Exception lastError = null;
        Exception rateLimitError = null;

        // Pass 1: try primary model then fallback models (each model has its own quota bucket).
        for (String model : candidates) {
            if (finished.get()) {
                return;
            }
            AttemptResult result = attemptModelStream(emitter, finished, model, systemPrompt, userPrompt);
            if (result.reply() != null && !result.reply().isBlank()) {
                log.info("Streamed chat reply for session {} using model {}", model, sessionId);
                completeStream(emitter, finished, sessionId, result.reply(), citations);
                return;
            }
            if (result.error() != null) {
                lastError = result.error();
                if (result.emittedAnyToken()) {
                    log.warn("Chat stream interrupted mid-response on model {}: {}", model, result.error().getMessage());
                    sendErrorAndComplete(emitter, finished, toFriendlyErrorMessage(result.error()));
                    return;
                }
                if (!isRetryableOrFallbackError(result.error())) {
                    sendErrorAndComplete(emitter, finished, toFriendlyErrorMessage(result.error()));
                    return;
                }
                if (!isModelNotFoundError(result.error())) {
                    retryableCandidates.add(model);
                }
                if (isRateLimitError(result.error()) && rateLimitError == null) {
                    rateLimitError = result.error();
                }
                log.warn("Gemini chat model '{}' failed before streaming tokens ({}). Trying next fallback...",
                        model, summarizeError(result.error()));
            }
        }

        // Pass 2: if any live model hit rate limits or transient 503, wait briefly and retry only existing models.
        Exception retryCause = rateLimitError != null ? rateLimitError : lastError;
        if (!retryableCandidates.isEmpty() && retryCause != null && isRetryableOrFallbackError(retryCause) && !finished.get()) {
            long waitMs = isRateLimitError(retryCause) ? extractRetryDelayMs(retryCause) : 5_000L;
            log.warn("Gemini chat models hit transient/rate-limit error. Waiting {} ms before retrying {}...",
                    waitMs, retryableCandidates);
            if (sleepWithKeepAlive(emitter, finished, waitMs)) {
                for (String model : retryableCandidates) {
                    if (finished.get()) {
                        return;
                    }
                    AttemptResult result = attemptModelStream(emitter, finished, model, systemPrompt, userPrompt);
                    if (result.reply() != null && !result.reply().isBlank()) {
                        log.info("Streamed chat reply on retry for session {} using model {}", model, sessionId);
                        completeStream(emitter, finished, sessionId, result.reply(), citations);
                        return;
                    }
                    if (result.error() != null) {
                        lastError = result.error();
                        if (result.emittedAnyToken()) {
                            sendErrorAndComplete(emitter, finished, toFriendlyErrorMessage(result.error()));
                            return;
                        }
                    }
                }
            }
        }

        log.error("All Gemini chat attempts failed for session {}", sessionId, rateLimitError != null ? rateLimitError : lastError);
        sendErrorAndComplete(emitter, finished, toFriendlyErrorMessage(rateLimitError != null ? rateLimitError : lastError));
    }

    private AttemptResult attemptModelStream(
            SseEmitter emitter,
            AtomicBoolean finished,
            String model,
            String systemPrompt,
            String userPrompt) {

        StringBuilder fullReply = new StringBuilder();
        AtomicBoolean emittedAnyToken = new AtomicBoolean(false);
        GoogleGenAiChatOptions.Builder optionsBuilder = GoogleGenAiChatOptions.builder()
                .model(model)
                .temperature(temperature != null ? temperature : 0.2);

        try {
            ChatClient.builder(chatModel)
                    .build()
                    .prompt()
                    .options(optionsBuilder)
                    .system(systemPrompt)
                    .user(userPrompt)
                    .stream()
                    .content()
                    .doOnNext(token -> {
                        if (token != null && !token.isEmpty() && !finished.get()) {
                            emittedAnyToken.set(true);
                            fullReply.append(token);
                            appendToken(emitter, token);
                        }
                    })
                    .blockLast();

            if (fullReply.isEmpty() && !finished.get()) {
                // Fallback to synchronous call if stream completed with zero chunks.
                String syncReply = ChatClient.builder(chatModel)
                        .build()
                        .prompt()
                        .options(optionsBuilder)
                        .system(systemPrompt)
                        .user(userPrompt)
                        .call()
                        .content();
                if (syncReply != null && !syncReply.isBlank()) {
                    emittedAnyToken.set(true);
                    fullReply.append(syncReply);
                    appendToken(emitter, syncReply);
                }
            }
            return new AttemptResult(fullReply.toString(), emittedAnyToken.get(), null);
        } catch (Exception ex) {
            return new AttemptResult(null, emittedAnyToken.get(), ex);
        }
    }

    private List<String> buildModelCandidates() {
        Set<String> models = new LinkedHashSet<>();
        if (primaryModel != null && !primaryModel.isBlank()) {
            models.add(primaryModel.trim());
        } else {
            models.add("gemini-3.6-flash");
        }
        models.addAll(FALLBACK_MODELS);
        return new ArrayList<>(models);
    }

    private void appendToken(SseEmitter emitter, String token) {
        try {
            emitter.send(SseEmitter.event()
                    .name("token")
                    .data(token, MediaType.TEXT_PLAIN));
        } catch (Exception ex) {
            throw new IllegalStateException("SSE client disconnected while streaming tokens", ex);
        }
    }

    private void completeStream(
            SseEmitter emitter,
            AtomicBoolean finished,
            UUID sessionId,
            String replyText,
            List<CitationDto> citations) {
        if (finished.get()) {
            return;
        }
        try {
            ChatMessage assistant = chatMessageRepository.save(ChatMessage.builder()
                    .sessionId(sessionId)
                    .role(MessageRole.ASSISTANT)
                    .content(replyText)
                    .citations(citationMapper.toJson(citations))
                    .build());

            emitter.send(SseEmitter.event()
                    .name("assistant_message")
                    .data(toMessageResponse(assistant), MediaType.APPLICATION_JSON));
            emitter.send(SseEmitter.event().name("done").data("[DONE]", MediaType.TEXT_PLAIN));
            if (finished.compareAndSet(false, true)) {
                emitter.complete();
            }
        } catch (Exception ex) {
            log.warn("Failed while completing SSE stream for session {}: {}", sessionId, ex.getMessage());
            sendErrorAndComplete(emitter, finished, "Response generated but failed to send completely.");
        }
    }

    private void sendErrorAndComplete(SseEmitter emitter, AtomicBoolean finished, String message) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        try {
            emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of("message", message != null ? message : "Failed to generate response"),
                            MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception ex) {
            log.debug("Could not send SSE error event (client likely closed): {}", ex.getMessage());
            try {
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean sleepWithKeepAlive(SseEmitter emitter, AtomicBoolean finished, long totalWaitMs) {
        long remaining = Math.min(Math.max(totalWaitMs, 3000L), 25_000L);
        while (remaining > 0 && !finished.get()) {
            long step = Math.min(remaining, 4000L);
            try {
                Thread.sleep(step);
                remaining -= step;
                if (remaining > 0 && !finished.get()) {
                    emitter.send(SseEmitter.event().comment("waiting for Gemini rate limit"));
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception ex) {
                return false;
            }
        }
        return !finished.get();
    }

    private static boolean isRetryableOrFallbackError(Throwable ex) {
        if (isRateLimitError(ex) || isModelNotFoundError(ex)) {
            return true;
        }
        String msg = fullMessage(ex).toLowerCase(Locale.ROOT);
        return msg.contains("500")
                || msg.contains("502")
                || msg.contains("503")
                || msg.contains("504")
                || msg.contains("unavailable")
                || msg.contains("timed out")
                || msg.contains("connection reset");
    }

    private static boolean isModelNotFoundError(Throwable ex) {
        String msg = fullMessage(ex).toLowerCase(Locale.ROOT);
        return msg.contains("404")
                || msg.contains("not_found")
                || msg.contains("not found")
                || msg.contains("no longer available");
    }

    private static boolean isRateLimitError(Throwable ex) {
        String msg = fullMessage(ex).toLowerCase(Locale.ROOT);
        return msg.contains("429")
                || msg.contains("resource_exhausted")
                || msg.contains("resource exhausted")
                || msg.contains("quota")
                || msg.contains("rate limit")
                || msg.contains("too many requests");
    }

    private static long extractRetryDelayMs(Throwable ex) {
        Matcher matcher = RETRY_DELAY_PATTERN.matcher(fullMessage(ex));
        if (matcher.find()) {
            try {
                double seconds = Double.parseDouble(matcher.group(1));
                return Math.min(Math.max((long) (seconds * 1000) + 1000L, 4000L), 25_000L);
            } catch (NumberFormatException ignored) {
            }
        }
        return 10_000L;
    }

    private static String toFriendlyErrorMessage(Throwable ex) {
        if (ex == null) {
            return "Unable to generate a response right now. Please try again.";
        }
        if (isRateLimitError(ex)) {
            return "Gemini API rate limit reached. Please wait a few seconds and send your question again.";
        }
        String msg = ex.getMessage();
        return (msg != null && !msg.isBlank())
                ? msg
                : "Unable to generate a response right now. Please try again.";
    }

    private static String summarizeError(Throwable ex) {
        String msg = fullMessage(ex);
        return msg.length() > 220 ? msg.substring(0, 220) + "..." : msg;
    }

    private static String fullMessage(Throwable ex) {
        StringBuilder sb = new StringBuilder();
        Throwable curr = ex;
        int depth = 0;
        while (curr != null && depth < 8) {
            if (curr.getMessage() != null && !curr.getMessage().isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append(" | ");
                }
                sb.append(curr.getMessage());
            }
            curr = curr.getCause();
            depth++;
        }
        return sb.toString();
    }

    private ChatMessageResponse toMessageResponse(ChatMessage message) {
        return new ChatMessageResponse(
                message.getId(),
                message.getRole(),
                message.getContent(),
                citationMapper.fromJson(message.getCitations()),
                message.getCreatedAt());
    }

    private record AttemptResult(String reply, boolean emittedAnyToken, Exception error) {
    }
}
