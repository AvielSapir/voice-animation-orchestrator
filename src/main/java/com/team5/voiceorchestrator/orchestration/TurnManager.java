package com.team5.voiceorchestrator.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active conversational turns per session and coordinates barge-in cancellation
 * so stale in-flight AI/TTS responses do not publish outdated audio or transcripts.
 */
@Service
public class TurnManager {

    private static final Logger log = LoggerFactory.getLogger(TurnManager.class);

    private final ConcurrentHashMap<String, String> activeTurns = new ConcurrentHashMap<>();

    /**
     * Registers {@code turnId} as the currently active turn for {@code sessionId},
     * superseding any previous turn for that session.
     *
     * @param sessionId active child session identifier
     * @param turnId    newly started turn identifier
     */
    public void startTurn(String sessionId, String turnId) {
        if (sessionId == null || sessionId.isBlank() || turnId == null || turnId.isBlank()) {
            return;
        }
        String previous = activeTurns.put(sessionId, turnId);
        if (previous != null && !previous.equals(turnId)) {
            log.debug("Turn '{}' superseded by '{}' for session '{}'.", previous, turnId, sessionId);
        }
    }

    /**
     * Returns {@code true} if {@code turnId} is still the active (non-cancelled, non-superseded)
     * turn for {@code sessionId}.
     */
    public boolean isTurnActive(String sessionId, String turnId) {
        if (sessionId == null || turnId == null) {
            return false;
        }
        return turnId.equals(activeTurns.get(sessionId));
    }

    /**
     * Marks {@code turnId} as completed if it is still the active turn for {@code sessionId}.
     */
    public void completeTurn(String sessionId, String turnId) {
        if (sessionId == null || turnId == null) {
            return;
        }
        activeTurns.remove(sessionId, turnId);
    }

    /**
     * Cancels any currently active turn for {@code sessionId} due to child barge-in.
     *
     * @param sessionId active child session identifier
     * @return the cancelled {@code turnId}, if an active turn existed
     */
    public Optional<String> handleBargeIn(String sessionId) {
        return cancelActiveTurn(sessionId);
    }

    /**
     * Cancels any currently active turn for {@code sessionId}.
     *
     * @param sessionId active child session identifier
     * @return the cancelled {@code turnId}, if an active turn existed
     */
    public Optional<String> cancelActiveTurn(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String cancelled = activeTurns.remove(sessionId);
        if (cancelled != null) {
            log.debug("Cancelled active turn '{}' for session '{}' (barge-in).", cancelled, sessionId);
        }
        return Optional.ofNullable(cancelled);
    }

    /**
     * Returns the currently active {@code turnId} for {@code sessionId}, if any.
     */
    public Optional<String> getActiveTurnId(String sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(activeTurns.get(sessionId));
    }

    /**
     * Clears any turn state for {@code sessionId}.
     */
    public void resetSession(String sessionId) {
        if (sessionId != null) {
            activeTurns.remove(sessionId);
        }
    }

    /**
     * Cleans up per-session turn state when a session closes.
     */
    public void onSessionClosed(String sessionId) {
        resetSession(sessionId);
    }
}
