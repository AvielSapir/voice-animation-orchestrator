package com.team5.voiceorchestrator.voice;

/**
 * Optional extension of {@link SttClient} for providers that support live streaming of
 * raw PCM audio chunks while the child is speaking, reducing end-of-turn STT latency.
 */
public interface StreamingSttClient extends SttClient {

    /**
     * Streams an active-speech PCM chunk for {@code sessionId} while the utterance is in progress.
     */
    void streamAudioChunk(String sessionId, byte[] audioChunk);

    /**
     * Closes and discards any open streaming state for {@code sessionId}.
     */
    void resetStream(String sessionId);
}
