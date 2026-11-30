package com.team5.voiceorchestrator.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Tracks per-turn stage latencies ({@code VAD}, {@code STT}, {@code AI}, {@code TTS}) and
 * total end-to-end ({@code E2E}) latency, logging a structured summary per completed turn.
 */
@Service
public class LatencyTracker {

    private static final Logger log = LoggerFactory.getLogger(LatencyTracker.class);

    public enum Stage {
        VAD,
        STT,
        AI,
        TTS
    }

    public record TurnLatencySummary(
            String sessionId,
            String turnId,
            long vadMs,
            long sttMs,
            long aiMs,
            long ttsMs,
            long e2eMs
    ) {
    }

    private final ConcurrentHashMap<String, TurnTiming> activeTurns = new ConcurrentHashMap<>();

    /**
     * Starts end-to-end timing for a turn.
     */
    public void startTurn(String sessionId, String turnId) {
        if (sessionId == null || turnId == null) {
            return;
        }
        activeTurns.put(turnId, new TurnTiming(sessionId, System.nanoTime()));
    }

    /**
     * Records an already-measured stage duration in milliseconds.
     */
    public void recordStage(String sessionId, String turnId, Stage stage, long durationMs) {
        if (sessionId == null || turnId == null || stage == null) {
            return;
        }
        TurnTiming timing = activeTurns.computeIfAbsent(
                turnId, ignored -> new TurnTiming(sessionId, System.nanoTime()));
        timing.setStageMs(stage, Math.max(0L, durationMs));
    }

    /**
     * Marks the start of a pipeline stage for {@code turnId}.
     */
    public void startStage(String sessionId, String turnId, Stage stage) {
        if (sessionId == null || turnId == null || stage == null) {
            return;
        }
        TurnTiming timing = activeTurns.computeIfAbsent(
                turnId, ignored -> new TurnTiming(sessionId, System.nanoTime()));
        timing.stageStartsNs.put(stage, System.nanoTime());
    }

    /**
     * Marks the end of a pipeline stage for {@code turnId} and returns the elapsed milliseconds.
     */
    public long endStage(String sessionId, String turnId, Stage stage) {
        if (sessionId == null || turnId == null || stage == null) {
            return 0L;
        }
        TurnTiming timing = activeTurns.get(turnId);
        if (timing == null) {
            return 0L;
        }
        Long startedNs = timing.stageStartsNs.remove(stage);
        if (startedNs == null) {
            return 0L;
        }
        long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs));
        timing.setStageMs(stage, elapsedMs);
        return elapsedMs;
    }

    /**
     * Completes timing for {@code turnId}, logs a structured summary line, and cleans up turn state.
     */
    public Optional<TurnLatencySummary> completeTurn(String sessionId, String turnId) {
        if (turnId == null) {
            return Optional.empty();
        }
        TurnTiming timing = activeTurns.remove(turnId);
        if (timing == null) {
            return Optional.empty();
        }
        long e2eMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - timing.turnStartNs));
        TurnLatencySummary summary = new TurnLatencySummary(
                timing.sessionId,
                turnId,
                timing.vadMs,
                timing.sttMs,
                timing.aiMs,
                timing.ttsMs,
                e2eMs
        );
        log.info("Turn latency session={} turn={} vadMs={} sttMs={} aiMs={} ttsMs={} e2eMs={}",
                summary.sessionId(), summary.turnId(),
                summary.vadMs(), summary.sttMs(), summary.aiMs(), summary.ttsMs(), summary.e2eMs());
        return Optional.of(summary);
    }

    /**
     * Discards any active turn timers associated with {@code sessionId}.
     */
    public void onSessionClosed(String sessionId) {
        if (sessionId == null) {
            return;
        }
        activeTurns.entrySet().removeIf(entry -> sessionId.equals(entry.getValue().sessionId));
    }

    private static final class TurnTiming {
        final String sessionId;
        final long turnStartNs;
        final ConcurrentHashMap<Stage, Long> stageStartsNs = new ConcurrentHashMap<>();
        volatile long vadMs;
        volatile long sttMs;
        volatile long aiMs;
        volatile long ttsMs;

        TurnTiming(String sessionId, long turnStartNs) {
            this.sessionId = sessionId;
            this.turnStartNs = turnStartNs;
        }

        void setStageMs(Stage stage, long durationMs) {
            switch (stage) {
                case VAD -> vadMs = durationMs;
                case STT -> sttMs = durationMs;
                case AI -> aiMs = durationMs;
                case TTS -> ttsMs = durationMs;
            }
        }
    }
}
