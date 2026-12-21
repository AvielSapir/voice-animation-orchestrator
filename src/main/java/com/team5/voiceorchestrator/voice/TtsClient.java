package com.team5.voiceorchestrator.voice;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Text-to-Speech (TTS) client abstraction.
 * <p>
 * Implemented by Dev B in {@code voice/mock/} (for the {@code mock} profile)
 * and {@code voice/providers/} (for the selected production TTS provider).
 */
public interface TtsClient {

    /**
     * Synthesizes spoken audio from text and tone directives asynchronously.
     *
     * @param sessionId     active child session identifier
     * @param text          reply text to synthesize
     * @param ttsDirectives tone/style directives from Team 3's AI response
     * @return future resolving to synthesized audio bytes in the agreed Unity format
     */
    CompletableFuture<byte[]> synthesize(String sessionId, String text, Map<String, String> ttsDirectives);

    /**
     * Synthesizes spoken audio and streams each raw PCM chunk to {@code onAudioChunk} as soon as
     * it is produced by the TTS provider, returning the full concatenated audio upon completion.
     *
     * @param sessionId     active child session identifier
     * @param text          reply text to synthesize
     * @param ttsDirectives tone/style directives from Team 3's AI response
     * @param onAudioChunk  callback invoked sequentially as each non-empty PCM chunk arrives
     * @return future resolving to the complete synthesized audio bytes
     */
    default CompletableFuture<byte[]> synthesizeStreaming(
            String sessionId,
            String text,
            Map<String, String> ttsDirectives,
            Consumer<byte[]> onAudioChunk) {
        return synthesize(sessionId, text, ttsDirectives)
                .thenApply(bytes -> {
                    if (bytes != null && bytes.length > 0 && onAudioChunk != null) {
                        onAudioChunk.accept(bytes);
                    }
                    return bytes;
                });
    }
}
