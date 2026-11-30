package com.team5.voiceorchestrator.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TurnManagerTest {

    private TurnManager turnManager;

    @BeforeEach
    void setUp() {
        turnManager = new TurnManager();
    }

    @Test
    void tracksActiveTurnAndCompletesCleanly() {
        turnManager.startTurn("s1", "turn-1");

        assertThat(turnManager.isTurnActive("s1", "turn-1")).isTrue();
        assertThat(turnManager.getActiveTurnId("s1")).contains("turn-1");

        turnManager.completeTurn("s1", "turn-1");

        assertThat(turnManager.isTurnActive("s1", "turn-1")).isFalse();
        assertThat(turnManager.getActiveTurnId("s1")).isEmpty();
    }

    @Test
    void startingNewTurnSupersedesPreviousTurn() {
        turnManager.startTurn("s1", "turn-1");
        turnManager.startTurn("s1", "turn-2");

        assertThat(turnManager.isTurnActive("s1", "turn-1")).isFalse();
        assertThat(turnManager.isTurnActive("s1", "turn-2")).isTrue();

        // Completing stale turn-1 must not remove turn-2
        turnManager.completeTurn("s1", "turn-1");
        assertThat(turnManager.isTurnActive("s1", "turn-2")).isTrue();
    }

    @Test
    void bargeInInvalidatesActiveTurnAndReturnsCancelledId() {
        turnManager.startTurn("s1", "turn-1");

        assertThat(turnManager.handleBargeIn("s1")).contains("turn-1");
        assertThat(turnManager.isTurnActive("s1", "turn-1")).isFalse();
        assertThat(turnManager.handleBargeIn("s1")).isEmpty();
    }

    @Test
    void onSessionClosedCleansUpActiveTurn() {
        turnManager.startTurn("s1", "turn-1");
        turnManager.startTurn("s2", "turn-2");

        turnManager.onSessionClosed("s1");

        assertThat(turnManager.isTurnActive("s1", "turn-1")).isFalse();
        assertThat(turnManager.isTurnActive("s2", "turn-2")).isTrue();
    }
}
