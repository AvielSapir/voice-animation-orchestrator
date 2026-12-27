package com.team5.voiceorchestrator.voice.providers;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.team5.voiceorchestrator.config.OrchestratorProperties;
import com.team5.voiceorchestrator.voice.AudioWavUtils;
import com.team5.voiceorchestrator.voice.StreamingSttClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Service;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Production {@link StreamingSttClient} supporting Deepgram ({@code nova-3}) live WebSocket
 * streaming with automatic REST fallback, plus Groq Whisper REST support.
 */
@Service
@Profile("!mock")
public class RealSttClient implements StreamingSttClient {

    private static final Logger log = LoggerFactory.getLogger(RealSttClient.class);
    private static final String GROQ_TRANSCRIPTIONS_URL = "https://api.groq.com/openai/v1/audio/transcriptions";

    private final OrchestratorProperties properties;
    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient wsHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private final ConcurrentHashMap<String, DeepgramLiveStream> activeStreams = new ConcurrentHashMap<>();

    public RealSttClient(OrchestratorProperties properties, WebClient.Builder webClientBuilder) {
        this.properties = properties;
        this.webClient = webClientBuilder.build();
    }

    /**
     * Pre-warms DNS, TLS, and HTTP/WebClient connection pools for the configured STT provider
     * so the first spoken turn does not pay cold-start handshake latency.
     */
    public void warmup() {
        String provider = properties.getStt().getProvider();
        String targetUrl = "deepgram".equalsIgnoreCase(provider)
                ? "https://api.deepgram.com/v1/listen"
                : "https://api.groq.com/openai/v1/models";
        webClient.head()
                .uri(targetUrl)
                .exchangeToMono(resp -> resp.releaseBody())
                .timeout(Duration.ofSeconds(4))
                .onErrorResume(err -> reactor.core.publisher.Mono.empty())
                .subscribe();
    }

    @Override
    public void streamAudioChunk(String sessionId, byte[] audioChunk) {
        if (sessionId == null || sessionId.isBlank() || audioChunk == null || audioChunk.length == 0) {
            return;
        }
        if (!"deepgram".equalsIgnoreCase(properties.getStt().getProvider())) {
            return;
        }
        String apiKey = properties.getStt().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return;
        }
        DeepgramLiveStream stream = activeStreams.computeIfAbsent(
                sessionId, sid -> openDeepgramStream(sid, apiKey));
        if (stream.failed) {
            activeStreams.remove(sessionId, stream);
            return;
        }
        stream.sendAudio(audioChunk);
    }

    @Override
    public void resetStream(String sessionId) {
        if (sessionId == null) {
            return;
        }
        DeepgramLiveStream stream = activeStreams.remove(sessionId);
        if (stream != null) {
            stream.abort();
        }
    }

    @Override
    public CompletableFuture<String> transcribe(String sessionId, byte[] audioBytes) {
        String apiKey = properties.getStt().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("STT API key is not configured"));
        }
        if (audioBytes == null || audioBytes.length == 0) {
            resetStream(sessionId);
            return CompletableFuture.completedFuture("");
        }

        Duration timeout = Duration.ofMillis(Math.max(500L, properties.getStt().getTimeoutMs()));
        String provider = properties.getStt().getProvider();

        if ("deepgram".equalsIgnoreCase(provider)) {
            DeepgramLiveStream stream = activeStreams.remove(sessionId);
            if (stream != null && !stream.failed) {
                return stream.finishAndCollect(2500L)
                        .thenCompose(transcript -> {
                            if (transcript != null) {
                                log.info("Deepgram Live WS ({}) -> '{}' for session '{}'.",
                                        properties.getStt().getModel(), transcript, sessionId);
                                return CompletableFuture.completedFuture(transcript);
                            }
                            log.warn("Deepgram Live WS failed/timed out for session '{}'; falling back to REST.",
                                    sessionId);
                            return transcribeWithDeepgramRest(sessionId, audioBytes, apiKey, timeout);
                        });
            }
            return transcribeWithDeepgramRest(sessionId, audioBytes, apiKey, timeout);
        }

        return transcribeWithGroq(sessionId, audioBytes, apiKey, timeout);
    }

    private DeepgramLiveStream openDeepgramStream(String sessionId, String apiKey) {
        String model = properties.getStt().getModel();
        String language = properties.getStt().getLanguage();
        int sampleRate = properties.getAudio().getSampleRateHz();
        int channels = properties.getAudio().getChannels();

        String wsUrl = String.format(
                "wss://api.deepgram.com/v1/listen?model=%s&language=%s&encoding=linear16&sample_rate=%d&channels=%d&interim_results=false",
                model != null && !model.isBlank() ? model : "nova-3",
                language != null && !language.isBlank() ? language : "he",
                sampleRate,
                channels
        );

        DeepgramLiveStream stream = new DeepgramLiveStream(sessionId);
        wsHttpClient.newWebSocketBuilder()
                .header("Authorization", "Token " + apiKey)
                .buildAsync(URI.create(wsUrl), stream)
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        log.warn("Failed to open Deepgram Live WS for session '{}': {}", sessionId, err.getMessage());
                        stream.markFailed();
                    } else {
                        stream.attachSocket(ws);
                    }
                });
        return stream;
    }

    private CompletableFuture<String> transcribeWithDeepgramRest(
            String sessionId, byte[] audioBytes, String apiKey, Duration timeout) {
        OrchestratorProperties.Audio audio = properties.getAudio();
        byte[] wavBytes = AudioWavUtils.pcmToWav(
                audioBytes,
                audio.getSampleRateHz(),
                audio.getChannels(),
                audio.getBitsPerSample()
        );
        String model = properties.getStt().getModel();
        String language = properties.getStt().getLanguage();
        String url = String.format(
                "https://api.deepgram.com/v1/listen?model=%s&language=%s",
                model != null && !model.isBlank() ? model : "nova-3",
                language != null && !language.isBlank() ? language : "he"
        );

        return webClient.post()
                .uri(url)
                .header(HttpHeaders.AUTHORIZATION, "Token " + apiKey)
                .contentType(MediaType.parseMediaType("audio/wav"))
                .accept(MediaType.APPLICATION_JSON)
                .bodyValue(wavBytes)
                .retrieve()
                .bodyToMono(DeepgramResponse.class)
                .timeout(timeout)
                .map(resp -> {
                    if (resp == null || resp.results() == null || resp.results().channels() == null
                            || resp.results().channels().isEmpty()) {
                        return "";
                    }
                    var ch = resp.results().channels().get(0);
                    if (ch.alternatives() == null || ch.alternatives().isEmpty()) {
                        return "";
                    }
                    String t = ch.alternatives().get(0).transcript();
                    return t != null ? t.trim() : "";
                })
                .doOnSuccess(text -> log.info("Deepgram STT REST ({}) transcribed {} bytes -> '{}' for session '{}'.",
                        model, audioBytes.length, text, sessionId))
                .doOnError(err -> log.error("Deepgram STT failed for session '{}': {}", sessionId, err.getMessage()))
                .toFuture();
    }

    private CompletableFuture<String> transcribeWithGroq(
            String sessionId, byte[] audioBytes, String apiKey, Duration timeout) {
        OrchestratorProperties.Audio audio = properties.getAudio();
        byte[] wavBytes = AudioWavUtils.pcmToWav(
                audioBytes,
                audio.getSampleRateHz(),
                audio.getChannels(),
                audio.getBitsPerSample()
        );
        MultipartBodyBuilder bodyBuilder = new MultipartBodyBuilder();
        bodyBuilder.part("file", new ByteArrayResource(wavBytes) {
            @Override
            public String getFilename() {
                return "utterance.wav";
            }
        }).contentType(MediaType.parseMediaType("audio/wav"));
        bodyBuilder.part("model", properties.getStt().getModel());
        bodyBuilder.part("language", properties.getStt().getLanguage());
        bodyBuilder.part("temperature", "0");
        bodyBuilder.part("response_format", "verbose_json");

        MultiValueMap<String, HttpEntity<?>> multipartBody = bodyBuilder.build();

        return webClient.post()
                .uri(GROQ_TRANSCRIPTIONS_URL)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromMultipartData(multipartBody))
                .retrieve()
                .bodyToMono(GroqTranscriptionResponse.class)
                .timeout(timeout)
                .map(resp -> extractSpeechText(resp, sessionId))
                .doOnSuccess(text -> log.debug("Groq STT transcribed {} bytes for session '{}'.",
                        audioBytes.length, sessionId))
                .doOnError(err -> log.error("Groq STT failed for session '{}': {}", sessionId, err.getMessage()))
                .toFuture();
    }

    private String extractSpeechText(GroqTranscriptionResponse resp, String sessionId) {
        if (resp == null) {
            return "";
        }
        if (resp.segments() != null && !resp.segments().isEmpty()) {
            boolean allNoSpeech = resp.segments().stream()
                    .allMatch(seg -> seg.no_speech_prob() != null && seg.no_speech_prob() >= 0.6);
            if (allNoSpeech) {
                log.debug("Filtered likely Whisper silence hallucination for session '{}': '{}'",
                        sessionId, resp.text());
                return "";
            }
        }
        return resp.text() != null ? resp.text().trim() : "";
    }

    private final class DeepgramLiveStream implements WebSocket.Listener {
        private final String sessionId;
        private final ConcurrentLinkedQueue<byte[]> pending = new ConcurrentLinkedQueue<>();
        private final StringBuilder transcriptBuilder = new StringBuilder();
        private final StringBuilder textFrameBuf = new StringBuilder();
        private final CompletableFuture<String> completionFuture = new CompletableFuture<>();
        private volatile WebSocket socket;
        private volatile boolean failed = false;
        private volatile boolean closingRequested = false;

        DeepgramLiveStream(String sessionId) {
            this.sessionId = sessionId;
        }

        synchronized void attachSocket(WebSocket ws) {
            if (failed) {
                ws.abort();
                return;
            }
            this.socket = ws;
            drainPending(ws);
            if (closingRequested) {
                ws.sendText("{\"type\":\"CloseStream\"}", true);
            }
        }

        synchronized void sendAudio(byte[] chunk) {
            if (failed || closingRequested) {
                return;
            }
            if (socket == null) {
                pending.add(chunk);
            } else {
                drainPending(socket);
                socket.sendBinary(ByteBuffer.wrap(chunk), true);
            }
        }

        private void drainPending(WebSocket ws) {
            byte[] next;
            while ((next = pending.poll()) != null) {
                ws.sendBinary(ByteBuffer.wrap(next), true);
            }
        }

        synchronized CompletableFuture<String> finishAndCollect(long timeoutMs) {
            if (failed) {
                return CompletableFuture.completedFuture(null);
            }
            this.closingRequested = true;
            if (socket != null) {
                drainPending(socket);
                socket.sendText("{\"type\":\"CloseStream\"}", true);
            }
            return completionFuture
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> null);
        }

        void markFailed() {
            failed = true;
            completionFuture.complete(null);
        }

        void abort() {
            failed = true;
            WebSocket ws = this.socket;
            if (ws != null) {
                ws.abort();
            }
            completionFuture.complete(null);
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            textFrameBuf.append(data);
            if (last) {
                String json = textFrameBuf.toString();
                textFrameBuf.setLength(0);
                handleMessage(json);
            }
            webSocket.request(1);
            return null;
        }

        private void handleMessage(String json) {
            try {
                JsonNode root = objectMapper.readTree(json);
                String type = root.path("type").asText("");
                if ("Results".equals(type)) {
                    boolean isFinal = root.path("is_final").asBoolean(false);
                    if (isFinal) {
                        String text = root.path("channel").path("alternatives").path(0).path("transcript").asText("");
                        if (!text.isBlank()) {
                            synchronized (transcriptBuilder) {
                                if (!transcriptBuilder.isEmpty()) {
                                    transcriptBuilder.append(' ');
                                }
                                transcriptBuilder.append(text.trim());
                            }
                        }
                    }
                } else if ("Metadata".equals(type)) {
                    completeTranscript();
                }
            } catch (Exception ex) {
                log.debug("Failed to parse Deepgram WS frame for session '{}': {}", sessionId, ex.getMessage());
            }
        }

        private void completeTranscript() {
            String result;
            synchronized (transcriptBuilder) {
                result = transcriptBuilder.toString().trim();
            }
            completionFuture.complete(result);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            completeTranscript();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.debug("Deepgram WS error for session '{}': {}", sessionId, error.getMessage());
            markFailed();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GroqTranscriptionResponse(String text, List<Segment> segments) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Segment(String text, Double no_speech_prob) {
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DeepgramResponse(DeepgramResults results) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record DeepgramResults(List<DeepgramChannel> channels) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record DeepgramChannel(List<DeepgramAlternative> alternatives) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record DeepgramAlternative(String transcript) {
        }
    }
}
