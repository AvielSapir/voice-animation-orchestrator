package com.team5.voiceorchestrator.orchestration;

/**
 * Optional diagnostic hook notified during {@link ConversationOrchestrator} turn execution
 * for live browser test UIs (child/character transcripts and per-stage timings).
 */
public interface TurnDiagnosticsListener {

    default void onStageChanged(String sessionId, String turnId, String stage) {
    }

    default void onChildTranscript(String sessionId, String turnId, String text) {
    }

    default void onCharacterTurnCompleted(
            String sessionId,
            String turnId,
            String replyText,
            String animationTriggerId,
            long sttMs,
            long aiMs,
            long ttsMs,
            long totalMs) {
    }
}
