package com.team5.voiceorchestrator.orchestration;

import com.team5.voiceorchestrator.ai.AiClient;
import com.team5.voiceorchestrator.ai.RemoteAiClient;
import com.team5.voiceorchestrator.voice.SttClient;
import com.team5.voiceorchestrator.voice.TtsClient;
import com.team5.voiceorchestrator.voice.providers.RealSttClient;
import com.team5.voiceorchestrator.voice.providers.RealTtsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;

/**
 * Asynchronously warms up external provider connections (Cartesia WS, Deepgram/Groq TLS,
 * and Team 3 AI HTTP/TLS) as soon as the Spring Boot application is ready, eliminating
 * first-turn cold-start latency.
 */
@Component
@Profile("!mock")
public class PipelineWarmupRunner {

    private static final Logger log = LoggerFactory.getLogger(PipelineWarmupRunner.class);

    private final ObjectProvider<SttClient> sttClientProvider;
    private final ObjectProvider<AiClient> aiClientProvider;
    private final ObjectProvider<TtsClient> ttsClientProvider;

    public PipelineWarmupRunner(
            ObjectProvider<SttClient> sttClientProvider,
            ObjectProvider<AiClient> aiClientProvider,
            ObjectProvider<TtsClient> ttsClientProvider) {
        this.sttClientProvider = sttClientProvider;
        this.aiClientProvider = aiClientProvider;
        this.ttsClientProvider = ttsClientProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmupOnStartup() {
        CompletableFuture.runAsync(() -> {
            log.info("Starting asynchronous pipeline warmup (STT, AI, TTS)...");
            if (ttsClientProvider.getIfAvailable() instanceof RealTtsClient realTts) {
                realTts.warmup();
            }
            if (sttClientProvider.getIfAvailable() instanceof RealSttClient realStt) {
                realStt.warmup();
            }
            if (aiClientProvider.getIfAvailable() instanceof RemoteAiClient remoteAi) {
                remoteAi.warmup();
            }
        });
    }
}
