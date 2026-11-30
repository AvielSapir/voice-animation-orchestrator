package com.team5.voiceorchestrator.orchestration;

import com.team5.voiceorchestrator.orchestration.LatencyTracker.Stage;
import com.team5.voiceorchestrator.orchestration.LatencyTracker.TurnLatencySummary;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class LatencyTrackerTest {

    @Test
    void recordsStageTimingsAndComputesEndToEndLatency() throws InterruptedException {
        LatencyTracker tracker = new LatencyTracker();
        String sessionId = "s-lat-1";
        String turnId = "turn-lat-1";

        tracker.startTurn(sessionId, turnId);
        tracker.recordStage(sessionId, turnId, Stage.VAD, 12L);
        tracker.startStage(sessionId, turnId, Stage.STT);
        Thread.sleep(15);
        long sttMs = tracker.endStage(sessionId, turnId, Stage.STT);
        tracker.recordStage(sessionId, turnId, Stage.AI, 145L);
        tracker.recordStage(sessionId, turnId, Stage.TTS, 88L);

        Optional<TurnLatencySummary> summaryOpt = tracker.completeTurn(sessionId, turnId);
        assertThat(summaryOpt).isPresent();

        TurnLatencySummary summary = summaryOpt.get();
        assertThat(summary.sessionId()).isEqualTo(sessionId);
        assertThat(summary.turnId()).isEqualTo(turnId);
        assertThat(summary.vadMs()).isEqualTo(12L);
        assertThat(summary.sttMs()).isEqualTo(sttMs);
        assertThat(summary.sttMs()).isGreaterThanOrEqualTo(10L);
        assertThat(summary.aiMs()).isEqualTo(145L);
        assertThat(summary.ttsMs()).isEqualTo(88L);
        assertThat(summary.e2eMs()).isGreaterThanOrEqualTo(10L);

        // Second completeTurn returns empty because turn state was cleaned up
        assertThat(tracker.completeTurn(sessionId, turnId)).isEmpty();
    }

    @Test
    void onSessionClosedCleansUpActiveTurnTimers() {
        LatencyTracker tracker = new LatencyTracker();
        tracker.startTurn("s1", "t1");
        tracker.startTurn("s2", "t2");

        tracker.onSessionClosed("s1");

        assertThat(tracker.completeTurn("s1", "t1")).isEmpty();
        assertThat(tracker.completeTurn("s2", "t2")).isPresent();
    }
}
