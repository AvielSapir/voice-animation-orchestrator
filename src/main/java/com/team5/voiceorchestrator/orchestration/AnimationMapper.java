package com.team5.voiceorchestrator.orchestration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Set;

/**
 * Validates and normalizes {@code animationTriggerId} values against the locked v1.0.0
 * 10-trigger catalog shared across Contract 3 (Unity) and Contract 4 (AI Engine).
 */
@Service
public class AnimationMapper {

    private static final Logger log = LoggerFactory.getLogger(AnimationMapper.class);

    public static final String DEFAULT_SPEAKING_TRIGGER = "talk_warm";
    public static final String IDLE_TRIGGER = "idle";

    private static final Set<String> LOCKED_CATALOG = Set.of(
            "idle",
            "listen",
            "think",
            "wave",
            "talk_warm",
            "talk_happy",
            "talk_curious",
            "talk_calm",
            "clap",
            "hug_gesture"
    );

    /**
     * Validates and normalizes {@code animationTriggerId}, falling back to
     * {@value #DEFAULT_SPEAKING_TRIGGER} if null, blank, or not in the locked catalog.
     */
    public String mapOrFallback(String animationTriggerId) {
        return mapWithFallback(animationTriggerId, DEFAULT_SPEAKING_TRIGGER);
    }

    /**
     * Validates and normalizes {@code animationTriggerId}, falling back to
     * {@value #IDLE_TRIGGER} if null, blank, or not in the locked catalog.
     */
    public String mapOrIdle(String animationTriggerId) {
        return mapWithFallback(animationTriggerId, IDLE_TRIGGER);
    }

    /**
     * Returns {@code true} if the trimmed, lowercased trigger belongs to the locked catalog.
     */
    public boolean isValidTrigger(String animationTriggerId) {
        if (animationTriggerId == null || animationTriggerId.isBlank()) {
            return false;
        }
        return LOCKED_CATALOG.contains(animationTriggerId.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Returns an immutable view of the locked 10-trigger animation catalog.
     */
    public Set<String> getLockedCatalog() {
        return LOCKED_CATALOG;
    }

    private String mapWithFallback(String animationTriggerId, String fallback) {
        if (animationTriggerId == null || animationTriggerId.isBlank()) {
            log.warn("Missing or blank animationTriggerId; falling back to '{}'.", fallback);
            return fallback;
        }
        String normalized = animationTriggerId.trim().toLowerCase(Locale.ROOT);
        if (LOCKED_CATALOG.contains(normalized)) {
            return normalized;
        }
        log.warn("Unknown animationTriggerId '{}'; falling back to '{}'.", animationTriggerId, fallback);
        return fallback;
    }
}
