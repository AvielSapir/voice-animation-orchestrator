package com.team5.voiceorchestrator.orchestration;

import com.team5.voiceorchestrator.ai.AiClient;
import com.team5.voiceorchestrator.config.OrchestratorProperties;
import com.team5.voiceorchestrator.contracts.AiTurnRequest;
import com.team5.voiceorchestrator.contracts.AiTurnResponse;
import com.team5.voiceorchestrator.contracts.UnityResponsePacket;
import com.team5.voiceorchestrator.voice.SttClient;
import com.team5.voiceorchestrator.voice.TtsClient;
import com.team5.voiceorchestrator.voice.VadDetector;
import com.team5.voiceorchestrator.voice.VadDetector.VadResult;
import com.team5.voiceorchestrator.voice.VadDetector.VadState;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationOrchestratorTest {

    @Test
    void returnsEmptyWhenCoreClientsAreMissing() {
        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                new OrchestratorProperties(),
                providerOf(null),
                providerOf(null),
                providerOf((req) -> CompletableFuture.completedFuture(new AiTurnResponse("hi", Map.of(), "talk_warm"))),
                providerOf((s, t, d) -> CompletableFuture.completedFuture(new byte[]{1, 2})),
                providerOf(null)
        );

        Optional<UnityResponsePacket> result = orchestrator.handleAudioChunk("s1", new byte[]{1, 2, 3}).join();
        assertThat(result).isEmpty();
    }

    @Test
    void phase1FallbackWithoutVadRunsPipelineAndPublishesEvents() {
        OrchestratorProperties props = new OrchestratorProperties();
        props.getAudio().setSampleRateHz(24000);

        List<UnityResponsePacket> unityPackets = new ArrayList<>();
        List<AiTurnRequest> aiRequests = new ArrayList<>();

        SttClient stt = (sessionId, audio) -> CompletableFuture.completedFuture("שלום");
        AiClient ai = req -> {
            aiRequests.add(req);
            return CompletableFuture.completedFuture(
                    new AiTurnResponse("היי חבר!", Map.of("emotion", "warm"), "wave_hello"));
        };
        TtsClient tts = (sessionId, text, directives) -> CompletableFuture.completedFuture(new byte[]{9, 8, 7});

        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                props,
                providerOf(null),
                providerOf(stt),
                providerOf(ai),
                providerOf(tts),
                providerOf(unityPackets::add)
        );

        assertThat(orchestrator.handleAudioChunk("s1", new byte[0]).join()).isEmpty();
        assertThat(orchestrator.handleAudioChunk("s1", new byte[]{0, 0}).join()).isEmpty();

        assertThat(orchestrator.handleAudioChunk("s1", new byte[]{1, 2, 3}).join()).isEmpty();
        Optional<UnityResponsePacket> result = orchestrator.handleAudioChunk("s1", new byte[]{0, 0}).join();

        assertThat(result).isPresent();
        UnityResponsePacket finalPacket = result.get();
        assertThat(finalPacket.sessionId()).isEqualTo("s1");
        assertThat(finalPacket.turnId()).isNotBlank();
        assertThat(finalPacket.sampleRateHz()).isEqualTo(24000);
        assertThat(finalPacket.animationTriggerId()).isEqualTo("wave_hello");
        assertThat(finalPacket.isFinal()).isTrue();

        assertThat(unityPackets).hasSize(2);
        assertThat(unityPackets.get(0).chunkIndex()).isEqualTo(0);
        assertThat(unityPackets.get(0).isFinal()).isFalse();
        assertThat(unityPackets.get(0).audioBase64()).isEqualTo(Base64.getEncoder().encodeToString(new byte[]{9, 8, 7}));
        assertThat(unityPackets.get(1)).isEqualTo(finalPacket);
        assertThat(aiRequests).containsExactly(new AiTurnRequest("s1", "שלום"));

        // Second turn
        assertThat(orchestrator.handleAudioChunk("s1", new byte[]{4, 5}).join()).isEmpty();
        orchestrator.handleAudioChunk("s1", new byte[]{0, 0}).join();
        assertThat(aiRequests).hasSize(2);
    }

    @Test
    void usesVadWhenPresentAndCleansUpOnSessionClosed() {
        AtomicReference<String> resetSessionId = new AtomicReference<>();
        AtomicReference<byte[]> sttReceivedAudio = new AtomicReference<>();
        List<AiTurnRequest> aiRequests = new ArrayList<>();

        VadDetector vad = new VadDetector() {
            @Override
            public VadResult processChunk(String sessionId, byte[] pcmChunk) {
                if (pcmChunk.length == 1) {
                    return new VadResult(VadState.SPEECH_ACTIVE, null);
                }
                return new VadResult(VadState.SPEECH_END, new byte[]{10, 20, 30});
            }

            @Override
            public void resetSession(String sessionId) {
                resetSessionId.set(sessionId);
            }
        };

        SttClient stt = (sessionId, audio) -> {
            sttReceivedAudio.set(audio);
            return CompletableFuture.completedFuture("מה נשמע");
        };
        AiClient ai = req -> {
            aiRequests.add(req);
            return CompletableFuture.completedFuture(new AiTurnResponse("הכל טוב", Map.of(), "talk_warm"));
        };
        TtsClient tts = (sessionId, text, directives) -> CompletableFuture.completedFuture(new byte[]{1});

        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                new OrchestratorProperties(),
                providerOf(vad),
                providerOf(stt),
                providerOf(ai),
                providerOf(tts),
                providerOf(null)
        );

        assertThat(orchestrator.handleAudioChunk("s2", new byte[]{1}).join()).isEmpty();

        orchestrator.onSessionClosed("s2");
        assertThat(resetSessionId.get()).isEqualTo("s2");

        orchestrator.onSessionStarted("s2");
        Optional<UnityResponsePacket> result = orchestrator.handleAudioChunk("s2", new byte[]{1, 2}).join();
        assertThat(result).isPresent();
        assertThat(sttReceivedAudio.get()).containsExactly(10, 20, 30);
        assertThat(aiRequests).containsExactly(new AiTurnRequest("s2", "מה נשמע"));
    }

    @Test
    void handleAudioChunkSerializesTurnsPerSession() {
        OrchestratorProperties properties = new OrchestratorProperties();
        java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger maxConcurrent = new java.util.concurrent.atomic.AtomicInteger(0);
        List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();

        VadDetector vad = new VadDetector() {
            @Override
            public VadResult processChunk(String sessionId, byte[] audioChunk) {
                return new VadResult(VadDetector.VadState.SPEECH_END, audioChunk);
            }

            @Override
            public void resetSession(String sessionId) {
            }
        };
        SttClient stt = (sessionId, audioBytes) ->
                CompletableFuture.completedFuture(audioBytes[0] == 1 ? "ראשון" : "שני");
        AiClient ai = request -> CompletableFuture.supplyAsync(() -> {
            int current = inFlight.incrementAndGet();
            maxConcurrent.updateAndGet(prev -> Math.max(prev, current));
            try {
                Thread.sleep(60);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            order.add(request.transcript());
            inFlight.decrementAndGet();
            return new AiTurnResponse("תשובה: " + request.transcript(), Map.of("emotion", "warm"), "talk_warm");
        });
        TtsClient tts = (sessionId, text, directives) -> CompletableFuture.completedFuture(new byte[]{1, 2});

        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                properties, providerOf(vad), providerOf(stt), providerOf(ai), providerOf(tts),
                providerOf(null)
        );

        CompletableFuture<Optional<UnityResponsePacket>> f1 = orchestrator.handleAudioChunk("seq-s1", new byte[]{1});
        CompletableFuture<Optional<UnityResponsePacket>> f2 = orchestrator.handleAudioChunk("seq-s1", new byte[]{2});

        assertThat(f1.join()).isPresent();
        assertThat(f2.join()).isPresent();
        assertThat(maxConcurrent.get()).isEqualTo(1);
        assertThat(order).containsExactly("ראשון", "שני");
    }

    @Test
    void aiSessionClosed410StopsSubsequentTurns() {
        OrchestratorProperties properties = new OrchestratorProperties();
        java.util.concurrent.atomic.AtomicInteger aiCalls = new java.util.concurrent.atomic.AtomicInteger(0);

        VadDetector vad = new VadDetector() {
            @Override
            public VadResult processChunk(String sessionId, byte[] audioChunk) {
                return new VadResult(VadDetector.VadState.SPEECH_END, audioChunk);
            }

            @Override
            public void resetSession(String sessionId) {
            }
        };
        SttClient stt = (sessionId, audioBytes) -> CompletableFuture.completedFuture("שלום");
        AiClient ai = request -> {
            aiCalls.incrementAndGet();
            return CompletableFuture.failedFuture(new com.team5.voiceorchestrator.ai.AiSessionClosedException(request.sessionId()));
        };
        TtsClient tts = (sessionId, text, directives) -> CompletableFuture.completedFuture(new byte[]{1, 2});

        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                properties, providerOf(vad), providerOf(stt), providerOf(ai), providerOf(tts),
                providerOf(null)
        );

        assertThat(orchestrator.handleAudioChunk("closed-s1", new byte[]{1}).join()).isEmpty();
        assertThat(orchestrator.handleAudioChunk("closed-s1", new byte[]{2}).join()).isEmpty();
        assertThat(aiCalls.get()).isEqualTo(1);
    }

    @Test
    void bargeInCancelsInFlightTurnAndAnimationMapperFallsBackSafely() {
        OrchestratorProperties properties = new OrchestratorProperties();
        TurnManager turnManager = new TurnManager();
        AnimationMapper animationMapper = new AnimationMapper();
        LatencyTracker latencyTracker = new LatencyTracker();

        List<UnityResponsePacket> unityPackets = new java.util.concurrent.CopyOnWriteArrayList<>();

        java.util.concurrent.CountDownLatch aiStarted = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowAiFinish = new java.util.concurrent.CountDownLatch(1);

        VadDetector vad = new VadDetector() {
            @Override
            public VadResult processChunk(String sessionId, byte[] audioChunk) {
                if (audioChunk.length == 1 && audioChunk[0] == 99) {
                    return new VadResult(VadState.SPEECH_START, null);
                }
                return new VadResult(VadState.SPEECH_END, audioChunk);
            }

            @Override
            public void resetSession(String sessionId) {
            }
        };

        SttClient stt = (sessionId, audioBytes) -> CompletableFuture.completedFuture("טקסט ילד");
        AiClient ai = request -> CompletableFuture.supplyAsync(() -> {
            aiStarted.countDown();
            try {
                allowAiFinish.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return new AiTurnResponse("תשובה מהדמות", Map.of("emotion", "warm"), "invalid_trigger");
        });
        TtsClient tts = (sessionId, text, directives) -> CompletableFuture.completedFuture(new byte[]{1, 2, 3, 4});

        ConversationOrchestrator orchestrator = new ConversationOrchestrator(
                properties,
                providerOf(vad),
                providerOf(stt),
                providerOf(ai),
                providerOf(tts),
                providerOf(unityPackets::add),
                providerOf(turnManager),
                providerOf(animationMapper),
                providerOf(latencyTracker)
        );

        // Start turn 1 and trigger VAD SPEECH_START barge-in while AI is in flight
        CompletableFuture<Optional<UnityResponsePacket>> cancelledFuture =
                orchestrator.handleAudioChunk("barge-s1", new byte[]{1, 2});
        try {
            assertThat(aiStarted.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Child starts speaking -> VadState.SPEECH_START triggers barge-in
        assertThat(orchestrator.handleAudioChunk("barge-s1", new byte[]{99}).join()).isEmpty();
        allowAiFinish.countDown();

        assertThat(cancelledFuture.join()).isEmpty();
        assertThat(unityPackets).isEmpty();

        // Next turn completes normally and AnimationMapper falls back "invalid_trigger" -> "talk_warm"
        Optional<UnityResponsePacket> secondResult = orchestrator.handleAudioChunk("barge-s1", new byte[]{3, 4}).join();
        assertThat(secondResult).isPresent();
        assertThat(secondResult.get().animationTriggerId()).isEqualTo(AnimationMapper.DEFAULT_SPEAKING_TRIGGER);
        assertThat(unityPackets).hasSize(2);
        assertThat(unityPackets.get(0).isFinal()).isFalse();
        assertThat(unityPackets.get(1).isFinal()).isTrue();

        orchestrator.onSessionClosed("barge-s1");
        assertThat(turnManager.getActiveTurnId("barge-s1")).isEmpty();
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) throws BeansException {
                return instance;
            }

            @Override
            public T getIfAvailable() throws BeansException {
                return instance;
            }

            @Override
            public T getIfUnique() throws BeansException {
                return instance;
            }

            @Override
            public T getObject() throws BeansException {
                return instance;
            }
        };
    }
}
