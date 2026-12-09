package devPilot.backend.config;

import java.io.EOFException;
import java.net.SocketException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Configures a resilient Qdrant gRPC client (idle-timeout + keepalive for cloud TLS proxies)
 * and ensures required Qdrant payload indexes exist on startup.
 */
@Configuration
@ConditionalOnProperty(name = "spring.ai.vectorstore.type", havingValue = "qdrant")
@Slf4j
public class QdrantIndexConfig {

    @Value("${spring.ai.vectorstore.qdrant.collection-name:codesense-code}")
    private String collectionName;

    @Value("${spring.ai.google.genai.embedding.text.dimensions:3072}")
    private int embeddingDimensions;

    @Bean(destroyMethod = "close")
    @Primary
    public QdrantClient qdrantClient(
            @Value("${spring.ai.vectorstore.qdrant.host:localhost}") String host,
            @Value("${spring.ai.vectorstore.qdrant.port:6334}") int port,
            @Value("${spring.ai.vectorstore.qdrant.api-key:}") String apiKey,
            @Value("${spring.ai.vectorstore.qdrant.use-tls:true}") boolean useTls,
            @Value("${spring.ai.vectorstore.qdrant.check-compatibility:false}") boolean checkCompatibility) {

        String cleanHost = sanitizeHost(host);
        ManagedChannelBuilder<?> channelBuilder = ManagedChannelBuilder.forAddress(cleanHost, port);
        if (useTls) {
            channelBuilder.useTransportSecurity();
        } else {
            channelBuilder.usePlaintext();
        }

        String clientVersion = QdrantGrpcClient.class.getPackage().getImplementationVersion();
        String userAgent = "java-client/" + (clientVersion != null ? clientVersion : "1.17.0")
                + " java/" + System.getProperty("java.version");

        // Close idle TLS connections after 20s so long Gemini rate-limit sleeps don't leave
        // half-open sockets that Qdrant Cloud's proxy resets with ECONNRESET (-104).
        ManagedChannel channel = channelBuilder
                .userAgent(userAgent)
                .idleTimeout(20, TimeUnit.SECONDS)
                .keepAliveTime(25, TimeUnit.SECONDS)
                .keepAliveTimeout(10, TimeUnit.SECONDS)
                .keepAliveWithoutCalls(false)
                .maxInboundMessageSize(32 * 1024 * 1024)
                .enableRetry()
                .maxRetryAttempts(4)
                .build();

        QdrantGrpcClient.Builder grpcBuilder = QdrantGrpcClient.newBuilder(channel, true, checkCompatibility)
                .withTimeout(Duration.ofSeconds(60));
        if (apiKey != null && !apiKey.isBlank() && !"your_qdrant_api_key".equals(apiKey)) {
            grpcBuilder.withApiKey(apiKey);
        }

        log.info("Configured QdrantClient for {}:{} (tls={}, collection={})", cleanHost, port, useTls, collectionName);
        return new QdrantClient(grpcBuilder.build());
    }

    public static String sanitizeHost(String host) {
        if (host == null || host.isBlank()) {
            return "localhost";
        }
        String cleaned = host.trim();
        if (cleaned.startsWith("https://")) {
            cleaned = cleaned.substring(8);
        } else if (cleaned.startsWith("http://")) {
            cleaned = cleaned.substring(7);
        }
        if (cleaned.contains(":")) {
            cleaned = cleaned.substring(0, cleaned.indexOf(':'));
        }
        if (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        return cleaned;
    }

    @Bean
    public ApplicationRunner createQdrantIndexes(QdrantClient qdrantClient) {
        return args -> {
            ensureCollectionExists(qdrantClient);
            ensureRepoIdIndex(qdrantClient);
        };
    }

    public void ensureCollectionExists(QdrantClient qdrantClient) {
        try {
            boolean exists = Boolean.TRUE.equals(qdrantClient.collectionExistsAsync(collectionName).get());
            if (!exists) {
                VectorParams vectorParams = VectorParams.newBuilder()
                        .setSize(embeddingDimensions)
                        .setDistance(Distance.Cosine)
                        .build();
                qdrantClient.createCollectionAsync(collectionName, vectorParams).get();
                log.info("Qdrant: created collection '{}' ({} dimensions, Cosine)", collectionName, embeddingDimensions);
            }
        } catch (Exception e) {
            log.warn("Qdrant: could not verify/create collection '{}': {}", collectionName, e.getMessage());
        }
    }

    public void ensureRepoIdIndex(QdrantClient qdrantClient) {
        try {
            qdrantClient.createPayloadIndexAsync(
                    collectionName,
                    "repoId",
                    PayloadSchemaType.Keyword,
                    null,
                    null,
                    null,
                    null
            ).get();
            log.info("Qdrant: ensured keyword index on 'repoId' in collection '{}'", collectionName);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("already exists") || msg.contains("ALREADY_EXISTS")) {
                log.info("Qdrant: 'repoId' index already exists in collection '{}'", collectionName);
            } else {
                log.warn("Qdrant: could not create 'repoId' index in '{}': {}", collectionName, msg);
            }
        }
    }

    public static boolean isTransientGrpcError(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof StatusRuntimeException sre) {
                Status.Code code = sre.getStatus().getCode();
                if (code == Status.Code.UNAVAILABLE
                        || code == Status.Code.DEADLINE_EXCEEDED
                        || code == Status.Code.RESOURCE_EXHAUSTED
                        || code == Status.Code.ABORTED
                        || code == Status.Code.INTERNAL
                        || code == Status.Code.UNKNOWN) {
                    return true;
                }
            }
            if (curr instanceof SocketException
                    || curr instanceof EOFException
                    || curr instanceof ClosedChannelException) {
                return true;
            }
            String msg = curr.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("unavailable")
                        || lower.contains("connection reset")
                        || lower.contains("broken pipe")
                        || lower.contains("io exception")
                        || lower.contains("deadline_exceeded")
                        || lower.contains("timed out")
                        || lower.contains("channel closed")
                        || lower.contains("goaway")) {
                    return true;
                }
            }
            curr = curr.getCause();
        }
        return false;
    }
}
