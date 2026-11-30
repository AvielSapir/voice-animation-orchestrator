package com.team5.voiceorchestrator.orchestration;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AnimationMapperTest {

    private final AnimationMapper mapper = new AnimationMapper();

    @Test
    void lockedCatalogTriggersPassThroughNormalized() {
        List<String> catalog = List.of(
                "idle", "listen", "think", "wave",
                "talk_warm", "talk_happy", "talk_curious", "talk_calm",
                "clap", "hug_gesture"
        );

        assertThat(mapper.getLockedCatalog()).containsExactlyInAnyOrderElementsOf(catalog);

        for (String trigger : catalog) {
            assertThat(mapper.isValidTrigger(trigger)).isTrue();
            assertThat(mapper.mapOrFallback(trigger)).isEqualTo(trigger);
            assertThat(mapper.mapOrFallback("  " + trigger.toUpperCase() + "  ")).isEqualTo(trigger);
        }
    }

    @Test
    void nullBlankAndUnknownTriggersFallBackSafely() {
        assertThat(mapper.isValidTrigger(null)).isFalse();
        assertThat(mapper.isValidTrigger("   ")).isFalse();
        assertThat(mapper.isValidTrigger("backflip_dance")).isFalse();

        assertThat(mapper.mapOrFallback(null)).isEqualTo(AnimationMapper.DEFAULT_SPEAKING_TRIGGER);
        assertThat(mapper.mapOrFallback("   ")).isEqualTo(AnimationMapper.DEFAULT_SPEAKING_TRIGGER);
        assertThat(mapper.mapOrFallback("wave_hello")).isEqualTo(AnimationMapper.DEFAULT_SPEAKING_TRIGGER);

        assertThat(mapper.mapOrIdle(null)).isEqualTo(AnimationMapper.IDLE_TRIGGER);
        assertThat(mapper.mapOrIdle("unknown_trigger")).isEqualTo(AnimationMapper.IDLE_TRIGGER);
        assertThat(mapper.mapOrIdle("listen")).isEqualTo("listen");
    }
}
