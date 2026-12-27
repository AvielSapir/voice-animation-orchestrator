package com.team5.voiceorchestrator.orchestration;

import com.team5.voiceorchestrator.ai.AiClient;
import com.team5.voiceorchestrator.ai.AiSessionClosedException;
import com.team5.voiceorchestrator.config.OrchestratorProperties;
import com.team5.voiceorchestrator.contracts.AiTurnRequest;
import com.team5.voiceorchestrator.contracts.UnityResponsePacket;
import com.team5.voiceorchestrator.orchestration.LatencyTracker.Stage;
import com.team5.voiceorchestrator.voice.SttClient;
import com.team5.voiceorchestrator.voice.StreamingSttClient;
import com.team5.voiceorchestrator.voice.TtsClient;
import com.team5.voiceorchestrator.voice.VadDetector;
import com.team5.voiceorchestrator.voice.VadDetector.VadResult;
import com.team5.voiceorchestrator.voice.VadDetector.VadState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Central end-to-end pipeline coordinator:
 * {@code Audio Chunks -> VAD -> STT -> AiClient -> TTS + Animation -> Unity}.
 * <p>
 * Owned by the Tech Lead. Uses {@link ObjectProvider} for downstream components so the
 * scaffold compiles and boots cleanly while individual developer modules are being built.
 */
@Service
public class ConversationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ConversationOrchestrator.class);

    private final OrchestratorProperties properties;
    private final ObjectProvider<VadDetector> vadDetectorProvider;
    private final ObjectProvider<SttClient> sttClientProvider;
    private final ObjectProvider<AiClient> aiClientProvider;
    private final ObjectProvider<TtsClient> ttsClientProvider;
    private final ObjectProvider<UnityResponsePublisher> unityResponsePublisherProvider;
    private final ObjectProvider<TurnManager> turnManagerProvider;
    private final ObjectProvider<AnimationMapper> animationMapperProvider;
    private final ObjectProvider<LatencyTracker> latencyTrackerProvider;
    private final ObjectProvider<TurnDiagnosticsListener> diagnosticsListenerProvider;
    private final ConcurrentHashMap<String, Double> sessionTtsSpeeds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ByteArrayOutputStream> fallbackAudioBuffers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> sessionTurnQueues = new ConcurrentHashMap<>();
    private final Set<String> permanentlyClosedSessions = ConcurrentHashMap.newKeySet();

    public ConversationOrchestrator(
            OrchestratorProperties properties,
            ObjectProvider<VadDetector> vadDetectorProvider,
            ObjectProvider<SttClient> sttClientProvider,
            ObjectProvider<AiClient> aiClientProvider,
            ObjectProvider<TtsClient> ttsClientProvider,
            ObjectProvider<UnityResponsePublisher> unityResponsePublisherProvider) {
        this(
                properties,
                vadDetectorProvider,
                sttClientProvider,
                aiClientProvider,
                ttsClientProvider,
                unityResponsePublisherProvider,
                emptyProvider(),
                emptyProvider(),
                emptyProvider()
        );
    }

    public ConversationOrchestrator(
            OrchestratorProperties properties,
            ObjectProvider<VadDetector> vadDetectorProvider,
            ObjectProvider<SttClient> sttClientProvider,
            ObjectProvider<AiClient> aiClientProvider,
            ObjectProvider<TtsClient> ttsClientProvider,
            ObjectProvider<UnityResponsePublisher> unityResponsePublisherProvider,
            ObjectProvider<TurnManager> turnManagerProvider,
            ObjectProvider<AnimationMapper> animationMapperProvider,
            ObjectProvider<LatencyTracker> latencyTrackerProvider) {
        this(
                properties,
                vadDetectorProvider,
                sttClientProvider,
                aiClientProvider,
                ttsClientProvider,
                unityResponsePublisherProvider,
                turnManagerProvider,
                animationMapperProvider,
                latencyTrackerProvider,
                emptyProvider()
        );
    }

    @Autowired
    public ConversationOrchestrator(
            OrchestratorProperties properties,
            ObjectProvider<VadDetector> vadDetectorProvider,
            ObjectProvider<SttClient> sttClientProvider,
            ObjectProvider<AiClient> aiClientProvider,
            ObjectProvider<TtsClient> ttsClientProvider,
            ObjectProvider<UnityResponsePublisher> unityResponsePublisherProvider,
            ObjectProvider<TurnManager> turnManagerProvider,
            ObjectProvider<AnimationMapper> animationMapperProvider,
            ObjectProvider<LatencyTracker> latencyTrackerProvider,
            ObjectProvider<TurnDiagnosticsListener> diagnosticsListenerProvider) {
        this.properties = properties;
        this.vadDetectorProvider = vadDetectorProvider;
        this.sttClientProvider = sttClientProvider;
        this.aiClientProvider = aiClientProvider;
        this.ttsClientProvider = ttsClientProvider;
        this.unityResponsePublisherProvider = unityResponsePublisherProvider;
        this.turnManagerProvider = turnManagerProvider;
        this.animationMapperProvider = animationMapperProvider;
        this.latencyTrackerProvider = latencyTrackerProvider;
        this.diagnosticsListenerProvider = diagnosticsListenerProvider;
    }

    public void onSessionStarted(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            permanentlyClosedSessions.remove(sessionId);
            TtsClient tts = ttsClientProvider.getIfAvailable();
            if (tts instanceof com.team5.voiceorchestrator.voice.providers.RealTtsClient realTts) {
                realTts.warmup();
            }
            SttClient stt = sttClientProvider.getIfAvailable();
            if (stt instanceof com.team5.voiceorchestrator.voice.providers.RealSttClient realStt) {
                realStt.warmup();
            }
            AiClient ai = aiClientProvider.getIfAvailable();
            if (ai instanceof com.team5.voiceorchestrator.ai.RemoteAiClient remoteAi) {
                remoteAi.warmup();
            }
        }
    }

    public void setSessionTtsSpeed(String sessionId, double speed) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        double clamped = Math.max(0.6, Math.min(1.5, speed));
        sessionTtsSpeeds.put(sessionId, clamped);
    }

    /**
     * Handles an explicit or VAD-triggered barge-in for {@code sessionId}, cancelling any
     * in-flight turn so stale audio/transcripts are not published.
     *
     * @param sessionId active child session identifier
     */
    public void handleBargeIn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        TurnManager turnManager = turnManagerProvider.getIfAvailable();
        if (turnManager != null) {
            turnManager.handleBargeIn(sessionId);
        }
    }

    /**
     * Processes an incoming audio chunk from Unity and, once a complete utterance is
     * available (via VAD or Phase 1 direct fallback), executes the asynchronous
     * STT -> AI -> TTS pipeline strictly sequentially per session and notifies any registered publishers.
     *
     * @param sessionId  active child session identifier
     * @param audioChunk incoming PCM audio chunk
     * @return future resolving to a {@link UnityResponsePacket} when an utterance completes,
     * or {@link Optional#empty()} while listening, if closed, or if pipeline dependencies are not yet wired
     */
    public CompletableFuture<Optional<UnityResponsePacket>> handleAudioChunk(String sessionId, byte[] audioChunk) {
        if (sessionId == null || sessionId.isBlank() || permanentlyClosedSessions.contains(sessionId)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        SttClient stt = sttClientProvider.getIfAvailable();
        AiClient ai = aiClientProvider.getIfAvailable();
        TtsClient tts = ttsClientProvider.getIfAvailable();

        if (stt == null || ai == null || tts == null) {
            log.debug("Pipeline components not fully wired yet for session '{}'.", sessionId);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        byte[] utteranceAudio;
        long vadStartNs = System.nanoTime();
        VadDetector vad = vadDetectorProvider.getIfAvailable();
        if (vad != null) {
            VadResult vadResult = vad.processChunk(sessionId, audioChunk);
            if (vadResult.state() == VadState.SPEECH_START) {
                handleBargeIn(sessionId);
                notifyStage(sessionId, null, "vad");
                if (stt instanceof StreamingSttClient streamingStt) {
                    streamingStt.streamAudioChunk(sessionId, audioChunk);
                }
                return CompletableFuture.completedFuture(Optional.empty());
            }
            if (vadResult.state() == VadState.SPEECH_ACTIVE) {
                if (stt instanceof StreamingSttClient streamingStt) {
                    streamingStt.streamAudioChunk(sessionId, audioChunk);
                }
                return CompletableFuture.completedFuture(Optional.empty());
            }
            if (vadResult.state() != VadState.SPEECH_END || vadResult.utteranceAudio() == null) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            utteranceAudio = vadResult.utteranceAudio();
        } else {
            if (audioChunk == null || audioChunk.length == 0) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            utteranceAudio = processFallbackChunk(sessionId, audioChunk);
            if (utteranceAudio == null) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
        }
        long vadMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - vadStartNs));

        return enqueueTurn(sessionId, () -> executeTurn(sessionId, utteranceAudio, vadMs, stt, ai, tts));
    }

    private CompletableFuture<Optional<UnityResponsePacket>> enqueueTurn(
            String sessionId,
            Supplier<CompletableFuture<Optional<UnityResponsePacket>>> turnSupplier) {
        CompletableFuture<Optional<UnityResponsePacket>> resultFuture = new CompletableFuture<>();
        CompletableFuture<Void> prev;
        CompletableFuture<Void> next = new CompletableFuture<>();

        synchronized (sessionTurnQueues) {
            prev = sessionTurnQueues.getOrDefault(sessionId, CompletableFuture.completedFuture(null));
            sessionTurnQueues.put(sessionId, next);
        }

        prev.handle((ignored, ex) -> null)
                .thenCompose(ignored -> {
                    if (permanentlyClosedSessions.contains(sessionId)) {
                        resultFuture.complete(Optional.empty());
                        return CompletableFuture.completedFuture((Void) null);
                    }
                    return turnSupplier.get()
                            .whenComplete((res, err) -> {
                                if (err != null) {
                                    resultFuture.completeExceptionally(err);
                                } else {
                                    resultFuture.complete(res);
                                }
                            })
                            .handle((res, err) -> (Void) null);
                })
                .whenComplete((ignored, ex) -> next.complete(null));

        return resultFuture;
    }

    private CompletableFuture<Optional<UnityResponsePacket>> executeTurn(
            String sessionId,
            byte[] utteranceAudio,
            long vadMs,
            SttClient stt,
            AiClient ai,
            TtsClient tts) {
        String turnId = UUID.randomUUID().toString();
        int sampleRateHz = properties.getAudio().getSampleRateHz();
        TurnManager turnManager = turnManagerProvider.getIfAvailable();
        AnimationMapper animationMapper = animationMapperProvider.getIfAvailable();
        LatencyTracker latencyTracker = latencyTrackerProvider.getIfAvailable();
        TurnDiagnosticsListener diagnostics = diagnosticsListenerProvider.getIfAvailable();
        long turnStartNs = System.nanoTime();

        if (turnManager != null) {
            turnManager.startTurn(sessionId, turnId);
        }
        if (latencyTracker != null) {
            latencyTracker.startTurn(sessionId, turnId);
            latencyTracker.recordStage(sessionId, turnId, Stage.VAD, vadMs);
            latencyTracker.startStage(sessionId, turnId, Stage.STT);
        }

        long sttStartNs = System.nanoTime();
        notifyStage(sessionId, turnId, "stt");
        return stt.transcribe(sessionId, utteranceAudio)
                .thenCompose(transcript -> {
                    long sttMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sttStartNs);
                    if (latencyTracker != null) {
                        latencyTracker.endStage(sessionId, turnId, Stage.STT);
                    }
                    if (isTurnCancelledOrClosed(turnManager, sessionId, turnId)) {
                        return CompletableFuture.completedFuture(Optional.<UnityResponsePacket>empty());
                    }
                    if (transcript == null || transcript.isBlank()) {
                        notifyStage(sessionId, turnId, "idle");
                        if (latencyTracker != null) {
                            latencyTracker.completeTurn(sessionId, turnId);
                        }
                        if (turnManager != null) {
                            turnManager.completeTurn(sessionId, turnId);
                        }
                        return CompletableFuture.completedFuture(Optional.<UnityResponsePacket>empty());
                    }
                    if (diagnostics != null) {
                        diagnostics.onChildTranscript(sessionId, turnId, transcript);
                    }
                    if (latencyTracker != null) {
                        latencyTracker.startStage(sessionId, turnId, Stage.AI);
                    }
                    notifyStage(sessionId, turnId, "ai");
                    long aiStartNs = System.nanoTime();
                    return ai.requestTurn(new AiTurnRequest(sessionId, transcript))
                            .thenCompose(aiResponse -> {
                                long aiMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - aiStartNs);
                                if (latencyTracker != null) {
                                    latencyTracker.endStage(sessionId, turnId, Stage.AI);
                                }
                                if (isTurnCancelledOrClosed(turnManager, sessionId, turnId)) {
                                    return CompletableFuture.completedFuture(Optional.<UnityResponsePacket>empty());
                                }
                                String animationTriggerId = animationMapper != null
                                        ? animationMapper.mapOrFallback(aiResponse.animationTriggerId())
                                        : aiResponse.animationTriggerId();
                                if (latencyTracker != null) {
                                    latencyTracker.startStage(sessionId, turnId, Stage.TTS);
                                }
                                notifyStage(sessionId, turnId, "tts");
                                long ttsStartNs = System.nanoTime();
                                java.util.Map<String, String> ttsDirectives = new java.util.HashMap<>(
                                        aiResponse.ttsDirectives() != null ? aiResponse.ttsDirectives() : java.util.Map.of()
                                );
                                Double customSpeed = sessionTtsSpeeds.get(sessionId);
                                if (customSpeed != null) {
                                    ttsDirectives.put("speed", String.valueOf(customSpeed));
                                }
                                AtomicInteger chunkCounter = new AtomicInteger(0);
                                return tts.synthesizeStreaming(
                                                sessionId,
                                                aiResponse.replyText(),
                                                ttsDirectives,
                                                pcmChunk -> {
                                                    if (pcmChunk == null || pcmChunk.length == 0
                                                            || isTurnCancelledOrClosed(turnManager, sessionId, turnId)) {
                                                        return;
                                                    }
                                                    int idx = chunkCounter.getAndIncrement();
                                                    publishUnityResponse(new UnityResponsePacket(
                                                            sessionId,
                                                            turnId,
                                                            Base64.getEncoder().encodeToString(pcmChunk),
                                                            sampleRateHz,
                                                            animationTriggerId,
                                                            List.of(),
                                                            idx,
                                                            false
                                                    ));
                                                })
                                        .thenApply(audioBytes -> {
                                            long ttsMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ttsStartNs);
                                            long totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - turnStartNs);
                                            if (latencyTracker != null) {
                                                latencyTracker.endStage(sessionId, turnId, Stage.TTS);
                                            }
                                            if (isTurnCancelledOrClosed(turnManager, sessionId, turnId)) {
                                                return Optional.<UnityResponsePacket>empty();
                                            }
                                            int streamedCount = chunkCounter.get();
                                            UnityResponsePacket packet;
                                            if (streamedCount == 0) {
                                                packet = new UnityResponsePacket(
                                                        sessionId,
                                                        turnId,
                                                        Base64.getEncoder().encodeToString(audioBytes),
                                                        sampleRateHz,
                                                        animationTriggerId,
                                                        List.of()
                                                );
                                            } else {
                                                packet = new UnityResponsePacket(
                                                        sessionId,
                                                        turnId,
                                                        "",
                                                        sampleRateHz,
                                                        animationTriggerId,
                                                        List.of(),
                                                        streamedCount,
                                                        true
                                                );
                                            }
                                            publishUnityResponse(packet);
                                            if (diagnostics != null) {
                                                diagnostics.onCharacterTurnCompleted(
                                                        sessionId, turnId, aiResponse.replyText(),
                                                        animationTriggerId, sttMs, aiMs, ttsMs, totalMs);
                                            }
                                            if (latencyTracker != null) {
                                                latencyTracker.completeTurn(sessionId, turnId);
                                            }
                                            if (turnManager != null) {
                                                turnManager.completeTurn(sessionId, turnId);
                                            }
                                            return Optional.of(packet);
                                        });
                            });
                })
                .exceptionally(ex -> {
                    if (latencyTracker != null) {
                        latencyTracker.completeTurn(sessionId, turnId);
                    }
                    if (turnManager != null) {
                        turnManager.completeTurn(sessionId, turnId);
                    }
                    Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
                    if (cause instanceof AiSessionClosedException) {
                        log.info("Team 3 reported session '{}' closed (HTTP 410); stopping turns and cleaning up.", sessionId);
                        permanentlyClosedSessions.add(sessionId);
                        onSessionClosed(sessionId);
                        return Optional.empty();
                    }
                    throw ex instanceof RuntimeException re ? re : new CompletionException(cause);
                });
    }

    /**
     * Cleans up per-session state when a Unity WebSocket connection closes or Team 3 reports HTTP 410 Gone.
     *
     * @param sessionId closed session identifier
     */
    public void onSessionClosed(String sessionId) {
        if (sessionId != null) {
                fallbackAudioBuffers.remove(sessionId);
            synchronized (sessionTurnQueues) {
                sessionTurnQueues.remove(sessionId);
            }
        }
        VadDetector vad = vadDetectorProvider.getIfAvailable();
        if (vad != null) {
            vad.resetSession(sessionId);
        }
        TurnManager turnManager = turnManagerProvider.getIfAvailable();
        if (turnManager != null) {
            turnManager.onSessionClosed(sessionId);
        }
        LatencyTracker latencyTracker = latencyTrackerProvider.getIfAvailable();
        if (latencyTracker != null) {
            latencyTracker.onSessionClosed(sessionId);
        }
        log.debug("Cleaned up orchestrator state for closed session '{}'.", sessionId);
    }

    private boolean isTurnCancelledOrClosed(TurnManager turnManager, String sessionId, String turnId) {
        if (permanentlyClosedSessions.contains(sessionId)) {
            return true;
        }
        return turnManager != null && !turnManager.isTurnActive(sessionId, turnId);
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) throws BeansException {
                return null;
            }

            @Override
            public T getIfAvailable() throws BeansException {
                return null;
            }

            @Override
            public T getIfUnique() throws BeansException {
                return null;
            }

            @Override
            public T getObject() throws BeansException {
                return null;
            }
        };
    }

    private byte[] processFallbackChunk(String sessionId, byte[] audioChunk) {
        ByteArrayOutputStream buffer = fallbackAudioBuffers.computeIfAbsent(sessionId, ignored -> new ByteArrayOutputStream());
        synchronized (buffer) {
            if (isSilentChunk(audioChunk)) {
                if (buffer.size() == 0) {
                    return null;
                }
                byte[] utterance = buffer.toByteArray();
                buffer.reset();
                return utterance;
            }
            buffer.writeBytes(audioChunk);
            return null;
        }
    }

    private static boolean isSilentChunk(byte[] chunk) {
        for (byte b : chunk) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private void publishUnityResponse(UnityResponsePacket packet) {
        UnityResponsePublisher publisher = unityResponsePublisherProvider.getIfAvailable();
        if (publisher != null) {
            publisher.publish(packet);
        }
    }

    private void notifyStage(String sessionId, String turnId, String stage) {
        TurnDiagnosticsListener diagnostics = diagnosticsListenerProvider.getIfAvailable();
        if (diagnostics != null) {
            diagnostics.onStageChanged(sessionId, turnId, stage);
        }
    }
}
