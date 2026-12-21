package com.team5.voiceorchestrator.voice.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team5.voiceorchestrator.config.OrchestratorProperties;
import com.team5.voiceorchestrator.voice.TtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Production {@link TtsClient} backed by Cartesia's persistent WebSocket
 * ({@code wss://api.cartesia.ai/tts/websocket}) with automatic REST {@code /tts/bytes} fallback,
 * returning raw 16kHz 16-bit signed little-endian mono PCM ({@code pcm_s16le}).
 */
@Service
@Profile("!mock")
public class RealTtsClient implements TtsClient, WebSocket.Listener {

    private static final Logger log = LoggerFactory.getLogger(RealTtsClient.class);
    private static final String CARTESIA_TTS_BYTES_URL = "https://api.cartesia.ai/tts/bytes";
    private static final String CARTESIA_TTS_WS_URL = "wss://api.cartesia.ai/tts/websocket";
    private static final String CARTESIA_VERSION = "2025-04-16";

    private final OrchestratorProperties properties;
    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient wsHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private final ConcurrentHashMap<String, PendingContext> pendingContexts = new ConcurrentHashMap<>();
    private final StringBuilder textFrameBuf = new StringBuilder();
    private final Object wsLock = new Object();
    private volatile WebSocket persistentSocket;
    private volatile CompletableFuture<WebSocket> connectingFuture;

    public RealTtsClient(OrchestratorProperties properties, WebClient.Builder webClientBuilder) {
        this.properties = properties;
        this.webClient = webClientBuilder.build();
    }

    public void warmup() {
        String apiKey = properties.getTts().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            ensureWebSocket(apiKey);
        }
    }

    @Override
    public CompletableFuture<byte[]> synthesize(String sessionId, String text, Map<String, String> ttsDirectives) {
        return synthesizeStreaming(sessionId, text, ttsDirectives, null);
    }

    @Override
    public CompletableFuture<byte[]> synthesizeStreaming(
            String sessionId,
            String text,
            Map<String, String> ttsDirectives,
            Consumer<byte[]> onAudioChunk) {
        String apiKey = properties.getTts().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("CARTESIA_API_KEY / orchestrator.tts.api-key is not configured"));
        }
        String voiceId = properties.getTts().getVoiceId();
        if (voiceId == null || voiceId.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("TTS_VOICE_ID / orchestrator.tts.voice-id is not configured"));
        }
        if (text == null || text.isBlank()) {
            return CompletableFuture.completedFuture(new byte[0]);
        }

        String contextId = UUID.randomUUID().toString();
        Map<String, Object> payload = buildPayload(text, voiceId, ttsDirectives, contextId);
        long timeoutMs = Math.max(500L, properties.getTts().getTimeoutMs());

        PendingContext ctx = new PendingContext(onAudioChunk);
        return synthesizeViaWebSocket(sessionId, contextId, ctx, payload, apiKey, timeoutMs)
                .handle((bytes, err) -> {
                    if (err == null && bytes != null && bytes.length > 0) {
                        return CompletableFuture.completedFuture(bytes);
                    }
                    if (ctx.emittedAnyChunk) {
                        return CompletableFuture.completedFuture(ctx.buffer.toByteArray());
                    }
                    log.warn("Cartesia WS TTS fallback to REST for session '{}': {}",
                            sessionId, err != null ? err.getMessage() : "empty audio");
                    return synthesizeViaRest(sessionId, payload, apiKey, Duration.ofMillis(timeoutMs))
                            .thenApply(restBytes -> {
                                if (restBytes != null && restBytes.length > 0 && onAudioChunk != null) {
                                    onAudioChunk.accept(restBytes);
                                }
                                return restBytes;
                            });
                })
                .thenCompose(f -> f);
    }

    private CompletableFuture<byte[]> synthesizeViaWebSocket(
            String sessionId,
            String contextId,
            PendingContext ctx,
            Map<String, Object> payload,
            String apiKey,
            long timeoutMs) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            return CompletableFuture.failedFuture(ex);
        }

        pendingContexts.put(contextId, ctx);

        return ensureWebSocket(apiKey)
                .thenCompose(ws -> {
                    ws.sendText(json, true);
                    return ctx.future
                            .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                            .whenComplete((bytes, err) -> pendingContexts.remove(contextId));
                })
                .whenComplete((bytes, err) -> {
                    pendingContexts.remove(contextId);
                    if (err == null && bytes != null) {
                        log.info("Cartesia WS TTS synthesized {} PCM bytes for session '{}'.",
                                bytes.length, sessionId);
                    }
                });
    }

    private CompletableFuture<WebSocket> ensureWebSocket(String apiKey) {
        WebSocket existing = this.persistentSocket;
        if (existing != null && !existing.isOutputClosed() && !existing.isInputClosed()) {
            return CompletableFuture.completedFuture(existing);
        }
        synchronized (wsLock) {
            existing = this.persistentSocket;
            if (existing != null && !existing.isOutputClosed() && !existing.isInputClosed()) {
                return CompletableFuture.completedFuture(existing);
            }
            if (connectingFuture != null && !connectingFuture.isDone()) {
                return connectingFuture;
            }
            String url = CARTESIA_TTS_WS_URL
                    + "?api_key=" + URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
                    + "&cartesia_version=" + CARTESIA_VERSION;
            connectingFuture = wsHttpClient.newWebSocketBuilder()
                    .buildAsync(URI.create(url), this)
                    .whenComplete((ws, err) -> {
                        if (err == null && ws != null) {
                            this.persistentSocket = ws;
                        } else {
                            this.persistentSocket = null;
                        }
                    });
            return connectingFuture;
        }
    }

    private CompletableFuture<byte[]> synthesizeViaRest(
            String sessionId,
            Map<String, Object> payload,
            String apiKey,
            Duration timeout) {
        Map<String, Object> restPayload = new LinkedHashMap<>(payload);
        restPayload.remove("context_id");

        return webClient.post()
                .uri(CARTESIA_TTS_BYTES_URL)
                .header("X-API-Key", apiKey)
                .header("Cartesia-Version", CARTESIA_VERSION)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(restPayload)
                .retrieve()
                .bodyToMono(byte[].class)
                .timeout(timeout)
                .map(bytes -> bytes == null ? new byte[0] : bytes)
                .doOnSuccess(bytes -> log.info("Cartesia REST TTS synthesized {} PCM bytes for session '{}'.",
                        bytes.length, sessionId))
                .doOnError(err -> log.error("Cartesia TTS failed for session '{}': {}", sessionId, err.getMessage()))
                .toFuture();
    }

    private Map<String, Object> buildPayload(
            String text,
            String voiceId,
            Map<String, String> ttsDirectives,
            String contextId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("context_id", contextId);
        payload.put("model_id", properties.getTts().getModel());
        payload.put("transcript", text);
        payload.put("voice", Map.of(
                "mode", "id",
                "id", voiceId
        ));
        payload.put("language", properties.getTts().getLanguage());
        payload.put("output_format", Map.of(
                "container", "raw",
                "encoding", "pcm_s16le",
                "sample_rate", properties.getAudio().getSampleRateHz()
        ));
        payload.put("generation_config", Map.of("speed", resolveSpeed(ttsDirectives)));
        return payload;
    }

    private static double resolveSpeed(Map<String, String> ttsDirectives) {
        if (ttsDirectives != null) {
            String raw = ttsDirectives.get("speed");
            if (raw != null && !raw.isBlank()) {
                try {
                    double parsed = Double.parseDouble(raw.trim());
                    return Math.max(0.6, Math.min(1.5, parsed));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 1.0;
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        synchronized (textFrameBuf) {
            textFrameBuf.append(data);
            if (last) {
                String json = textFrameBuf.toString();
                textFrameBuf.setLength(0);
                handleWsFrame(json);
            }
        }
        webSocket.request(1);
        return null;
    }

    private void handleWsFrame(String json) {
        try {
            JsonNode root = objectMapper.readTree(json);
            String type = root.path("type").asText("");
            String contextId = root.path("context_id").asText("");
            PendingContext ctx = pendingContexts.get(contextId);
            if (ctx == null) {
                return;
            }
            if ("chunk".equals(type)) {
                String b64 = root.path("data").asText("");
                if (!b64.isEmpty()) {
                    byte[] pcm = Base64.getDecoder().decode(b64);
                    ctx.buffer.writeBytes(pcm);
                    if (ctx.onChunk != null && pcm.length > 0) {
                        ctx.emittedAnyChunk = true;
                        ctx.onChunk.accept(pcm);
                    }
                }
            } else if ("done".equals(type)) {
                pendingContexts.remove(contextId);
                ctx.future.complete(ctx.buffer.toByteArray());
            } else if ("error".equals(type)) {
                pendingContexts.remove(contextId);
                ctx.future.completeExceptionally(new IllegalStateException(
                        root.path("message").asText("Cartesia WebSocket error")));
            }
        } catch (Exception ex) {
            log.debug("Failed to parse Cartesia WS frame: {}", ex.getMessage());
        }
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        this.persistentSocket = null;
        failAllPending(new IllegalStateException("Cartesia WebSocket closed: " + statusCode));
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        this.persistentSocket = null;
        failAllPending(error);
    }

    private void failAllPending(Throwable error) {
        pendingContexts.forEach((id, ctx) -> ctx.future.completeExceptionally(error));
        pendingContexts.clear();
    }

    private static final class PendingContext {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        final CompletableFuture<byte[]> future = new CompletableFuture<>();
        final Consumer<byte[]> onChunk;
        volatile boolean emittedAnyChunk;

        PendingContext(Consumer<byte[]> onChunk) {
            this.onChunk = onChunk;
        }
    }
}
