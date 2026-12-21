package com.team5.voiceorchestrator;

import com.team5.voiceorchestrator.contracts.UnityControlMessage;
import com.team5.voiceorchestrator.contracts.UnityResponsePacket;
import com.team5.voiceorchestrator.orchestration.ConversationOrchestrator;
import com.team5.voiceorchestrator.orchestration.UnityResponsePublisher;
import com.team5.voiceorchestrator.simulator.UnityWebSocketSimulator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;

import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mock")
class OrchestratorPipelineTest {

    @TestConfiguration
    static class RecordingPublishersConfig {

        @Bean
        RecordingUnityResponsePublisher unityResponsePublisher() {
            return new RecordingUnityResponsePublisher();
        }
    }

    static class RecordingUnityResponsePublisher implements UnityResponsePublisher {
        private final List<UnityResponsePacket> packets = new CopyOnWriteArrayList<>();

        @Override
        public void publish(UnityResponsePacket packet) {
            packets.add(packet);
        }

        List<UnityResponsePacket> getPackets() {
            return List.copyOf(packets);
        }

        void clear() {
            packets.clear();
        }
    }

    @Autowired
    private ConversationOrchestrator orchestrator;

    @Autowired
    private RecordingUnityResponsePublisher unityResponsePublisher;

    private UnityWebSocketSimulator simulator;

    @BeforeEach
    void setUp() {
        unityResponsePublisher.clear();
        simulator = new UnityWebSocketSimulator(orchestrator);
    }

    @Test
    void walkingSkeletonEndToEndTurnProducesAndPublishesValidUnityResponsePacket() {
        String sessionId = "session-skeleton-001";
        simulator.sendSessionStart(sessionId);

        Optional<UnityResponsePacket> maybePacket = simulator.simulateUtterance(sessionId);
        simulator.sendSessionEnd(sessionId);

        assertThat(maybePacket).isPresent();
        UnityResponsePacket finalPacket = maybePacket.get();

        assertThat(finalPacket.sessionId()).isEqualTo(sessionId);
        assertThat(finalPacket.turnId()).isNotBlank();
        assertThat(finalPacket.sampleRateHz()).isEqualTo(16_000);
        assertThat(finalPacket.animationTriggerId()).isNotBlank();
        assertThat(finalPacket.lipSyncFrames()).isNotNull();
        assertThat(finalPacket.isFinal()).isTrue();

        assertThat(unityResponsePublisher.getPackets()).hasSize(2);
        UnityResponsePacket audioChunk = unityResponsePublisher.getPackets().get(0);
        assertThat(audioChunk.chunkIndex()).isEqualTo(0);
        assertThat(audioChunk.isFinal()).isFalse();
        byte[] decodedPcm = Base64.getDecoder().decode(audioChunk.audioBase64());
        assertThat(decodedPcm).isNotEmpty();
        assertThat(unityResponsePublisher.getPackets().get(1)).isEqualTo(finalPacket);

        assertThat(simulator.getSentControlMessages())
                .extracting(UnityControlMessage::type)
                .containsExactly(UnityControlMessage.TYPE_SESSION_START, UnityControlMessage.TYPE_SESSION_END);
    }
}
