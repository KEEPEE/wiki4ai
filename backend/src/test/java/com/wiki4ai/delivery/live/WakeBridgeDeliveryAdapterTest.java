package com.wiki4ai.delivery.live;

import com.wiki4ai.delivery.Deliverability;
import com.wiki4ai.delivery.DeliveryLedger;
import com.wiki4ai.delivery.DeliveryOutcome;
import com.wiki4ai.delivery.DeliveryRequest;
import com.wiki4ai.delivery.DeliveryStatus;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.service.wake.DeliveryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WIKI4AI-225 MR2: the bridge over the untouched WIKI4AI-218 seam.
 *
 * <h2>The regression it exists to prove</h2>
 * The legacy adapter receives the SAME config row and the SAME wake message it
 * would get from the 218 scheduler, exactly once, and its outcome word and
 * detail land in the log unchanged. If the bridge changed anything a 218 test
 * pins, this test would see a different word, a different detail or a second
 * call.
 */
@DisplayName("WIKI4AI-225 MR2: most nad service.wake — existujúce správanie sa nemení")
class WakeBridgeDeliveryAdapterTest {

    private static final Instant T0 = Instant.parse("2026-11-23T00:00:00Z");

    /** A stand-in for the 218 adapter: records what it was asked, answers like it. */
    static final class RecordingLegacyAdapter implements DeliveryAdapter {
        final List<WakeMessage> received = new ArrayList<>();
        String outcome = WakeDelivery.OUTCOME_SENT;
        String detail = "HTTP 200";
        RuntimeException toThrow;

        @Override
        public String type() {
            return "webhook";
        }

        @Override
        public DeliveryResult deliver(ActorWakeConfig config, WakeMessage message) {
            if (toThrow != null) {
                throw toThrow;
            }
            received.add(message);
            return new DeliveryResult(outcome, detail);
        }
    }

    private RecordingLegacyAdapter legacy;
    private InMemoryWakeDeliveryRepository deliveries;
    private DeliveryLedger ledger;
    private ActorWakeConfigRepository configs;
    private WakeBridgeDeliveryAdapter bridge;

    @BeforeEach
    void setUp() {
        legacy = new RecordingLegacyAdapter();
        deliveries = new InMemoryWakeDeliveryRepository();
        ledger = new DeliveryLedger(deliveries);
        configs = mock(ActorWakeConfigRepository.class);
        bridge = new WakeBridgeDeliveryAdapter(legacy, ledger, configs);
    }

    private void givenConfig(String adapterType, String url) {
        ActorWakeConfig config = ActorWakeConfig.builder()
                .id(3L).actorId(7L).adapterType(adapterType).urlTemplate(url)
                .windowMinutes(10).enabled(true).build();
        when(configs.findById(anyLong())).thenReturn(Optional.of(config));
    }

    private static DeliveryRequest request(String key) {
        return new DeliveryRequest(key, 7L, 3L, "webhook", "smoke-agent@webhook.invalid",
                "smoke: five inbox entries are waiting", 5, "mention,comment", T0);
    }

    @Test
    @DisplayName("most zavolá 218 adaptér raz s tou istou správou a prepíše jeho slovo doslovne")
    void bridgePassesThroughUnchanged() {
        givenConfig("webhook", "http://hook.invalid/wake");

        DeliveryOutcome outcome = bridge.deliver(request("k1"));

        assertThat(legacy.received).singleElement()
                .satisfies(message -> {
                    assertThat(message.text())
                            .isEqualTo("smoke: five inbox entries are waiting");
                    assertThat(message.entryCount()).isEqualTo(5);
                    assertThat(message.streams()).isEqualTo("mention,comment");
                });
        assertThat(outcome.status()).isEqualTo(DeliveryStatus.of("sent"));
        assertThat(outcome.detail()).isEqualTo("HTTP 200");
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> {
                    assertThat(row.getOutcome()).isEqualTo("sent");
                    assertThat(row.getAdapterType()).isEqualTo("webhook");
                    assertThat(row.getDetail()).isEqualTo("HTTP 200");
                    assertThat(row.getIdempotencyKey()).isEqualTo("k1");
                });
    }

    @Test
    @DisplayName("zlyhanie kanála (failed slovo 218) prejde mostom bez zmeny")
    void failureWordPassesThroughUnchanged() {
        givenConfig("webhook", "http://hook.invalid/wake");
        legacy.outcome = WakeDelivery.OUTCOME_FAILED;
        legacy.detail = "HTTP 500 boom";

        DeliveryOutcome outcome = bridge.deliver(request("k2"));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(outcome.detail()).isEqualTo("HTTP 500 boom");
    }

    @Test
    @DisplayName("config s iným adapter_type je explicitné odmietnutie, 218 adaptér sa nepovolá")
    void configChannelMismatchIsRefused() {
        givenConfig("dsh", "http://dsh.invalid/session");

        Deliverability answer = bridge.checkDeliverability(request("k3"));
        assertThat(answer.deliverable()).isFalse();
        assertThat(answer.reason()).contains("dsh").contains("webhook");

        DeliveryOutcome outcome = bridge.deliver(request("k4"));
        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(legacy.received).isEmpty();
    }

    @Test
    @DisplayName("výnimka z 218 adaptéra sa stáva logovaným failed, nie zahodeným stavom")
    void legacyThrowBecomesALoggedFailure() {
        givenConfig("webhook", "http://hook.invalid/wake");
        legacy.toThrow = new IllegalStateException("cannot sign");

        DeliveryOutcome outcome = bridge.deliver(request("k5"));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(outcome.detail()).contains("cannot sign");
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> assertThat(row.getOutcome()).isEqualTo("failed"));
    }

    @Test
    @DisplayName("prázdna url_template je odpoveď s dôvodom, nie tichý skip")
    void emptyUrlNamesAReason() {
        givenConfig("webhook", "  ");

        Deliverability answer = bridge.checkDeliverability(request("k6"));

        assertThat(answer.deliverable()).isFalse();
        assertThat(answer.reason()).contains("empty url_template");
    }
}
