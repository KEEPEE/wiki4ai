package com.wiki4ai.delivery;

import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.User;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WakeDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-225 MR2: the policy above the adapters, proven against the real
 * {@code wake_deliveries} table (H2 schema from the entities, as everywhere in
 * this test profile). The stub adapter is a test-only channel — the live
 * channels are never invoked here, and no address is contacted.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(DeliveryGatewayIntegrationTest.StubAgentAdapter.class)
@DisplayName("WIKI4AI-225 MR2: idempotencia, zlučovanie a explicitné zlyhanie nad logom wake_deliveries")
class DeliveryGatewayIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-11-23T00:00:00Z");
    private static final String MESSAGE = "smoke: five inbox entries are waiting";

    @Autowired private DeliveryGateway gateway;
    @Autowired private DeliveryLedger ledger;
    @Autowired private WakeDeliveryRepository deliveries;
    @Autowired private ActorWakeConfigRepository configs;
    @Autowired private ActorRepository actors;
    @Autowired private UserRepository users;
    @Autowired private StubAgentAdapter stub;
    @Autowired private AgentDeliveryAdapter smokeStubAdapter;

    @TestConfiguration
    static class StubAgentAdapter {

        final AtomicInteger effects = new AtomicInteger();
        volatile String rawAnswer = "sent";
        volatile boolean deliverable = true;

        @Bean
        AgentDeliveryAdapter smokeStubAdapter(DeliveryLedger ledger) {
            return new AgentDeliveryAdapter() {
                @Override
                public String channel() {
                    return "smoke-stub";
                }

                @Override
                public Deliverability checkDeliverability(DeliveryRequest request) {
                    return deliverable
                            ? Deliverability.yes(request.recipient())
                            : Deliverability.no(request.recipient(),
                                    "no smoke session exists for " + request.recipient());
                }

                @Override
                public DeliveryOutcome deliver(DeliveryRequest request) {
                    effects.incrementAndGet();
                    return ledger.log(request, rawAnswer, "smoke stub answered");
                }

                @Override
                public Optional<DeliveryOutcome> statusOf(String idempotencyKey) {
                    return ledger.findByKey(idempotencyKey);
                }
            };
        }
    }

    private Long actorId;
    private Long configId;

    @BeforeEach
    void setUp() {
        deliveries.deleteAll();
        configs.deleteAll();
        actors.deleteAll();
        users.findByUsername("mr2-owner").ifPresent(users::delete);

        User owner = new User();
        owner.setUsername("mr2-owner");
        owner.setEmail("mr2-owner@test.local");
        owner.setPassword("not-a-real-hash");
        owner.setRole(Role.USER);
        users.save(owner);

        Actor actor = new Actor();
        actor.setHandle("smoke-mr2-agent");
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(owner.getId());
        actorId = actors.save(actor).getId();

        configId = configs.save(ActorWakeConfig.builder()
                .actorId(actorId)
                .adapterType("smoke-stub")
                .urlTemplate("http://stub.invalid/wake")
                .windowMinutes(10)
                .enabled(true)
                .build()).getId();

        stub.effects.set(0);
        stub.rawAnswer = "sent";
        stub.deliverable = true;
    }

    private static DeliveryRequest request(String key, long actor, long config) {
        return new DeliveryRequest(key, actor, config, "smoke-stub",
                "smoke-agent@stub.invalid", MESSAGE, 5, "mention,comment", T0);
    }

    @Test
    @DisplayName("dva behy (druhý gateway) s rovnakým kľúčom: jeden efekt, jeden riadok, duplicate=true")
    void twoRunsOneEffect() {
        DeliveryRequest first = request("smoke-key-1", actorId, configId);
        DeliveryOutcome one = gateway.deliver(first);
        assertThat(one.duplicate()).isFalse();
        assertThat(one.deliveryLogId()).isNotNull();

        // A second gateway instance = a second run: nothing in-process may hold
        // the answer, the table must.
        DeliveryGateway secondRun =
                new DeliveryGateway(List.of(smokeStubAdapter), ledger, configs);
        DeliveryOutcome two = secondRun.deliver(request("smoke-key-1", actorId, configId));

        assertThat(two.duplicate()).isTrue();
        assertThat(two.deliveryLogId()).isEqualTo(one.deliveryLogId());
        assertThat(stub.effects).as("the channel was touched exactly once").hasValue(1);
        assertThat(deliveries.findByIdempotencyKey("smoke-key-1")).isPresent();
        assertThat(deliveries.findAll()).hasSize(1);
    }

    @Test
    @DisplayName("dva blízke kľúče tej istej správy: jedno doručenie, druhý riadok je coalesced")
    void sameMessageInsideWindowCoalesces() {
        DeliveryOutcome one = gateway.deliver(request("smoke-key-a", actorId, configId));
        DeliveryOutcome two = gateway.deliver(request("smoke-key-b", actorId, configId));

        assertThat(one.status().kind()).isEqualTo(DeliveryStatus.Kind.SENT);
        assertThat(two.status().kind()).isEqualTo(DeliveryStatus.Kind.COALESCED);
        assertThat(two.status().recognized()).isTrue();
        assertThat(stub.effects).as("the channel ran once for two requests").hasValue(1);

        List<String> outcomes = java.util.stream.StreamSupport
                .stream(deliveries.findAll().spliterator(), false)
                .map(WakeDelivery::getOutcome).toList();
        assertThat(outcomes).containsExactlyInAnyOrder("sent", "coalesced");
        assertThat(two.deliveryLogId()).isNotNull();
    }

    @Test
    @DisplayName("vypnutá konfigurácia: žiadny pokus o doručenie, skipped riadok s dôvodom (MR3 prepínač)")
    void disabledConfigIsVisiblyOff() {
        ActorWakeConfig config = configs.findById(configId).orElseThrow();
        config.setEnabled(false);
        configs.save(config);

        DeliveryOutcome outcome = gateway.deliver(request("smoke-key-off", actorId, configId));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.SKIPPED);
        assertThat(outcome.status().recognized()).isTrue();
        assertThat(outcome.detail()).contains("disabled");
        assertThat(stub.effects).as("a disabled configuration never touches the channel")
                .hasValue(0);
        assertThat(deliveries.findByIdempotencyKey("smoke-key-off"))
                .get()
                .satisfies(row -> {
                    assertThat(row.getOutcome()).isEqualTo("skipped");
                    assertThat(row.getDetail()).contains("switched off");
                });
    }

    @Test
    @DisplayName("nedoručiteľný adresát: explicitný FAILED s dôvodom a riadkom v append-only logu")
    void undeliverableIsExplicitFailure() {
        stub.deliverable = false;

        DeliveryOutcome outcome = gateway.deliver(request("smoke-key-x", actorId, configId));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(outcome.detail()).contains("smoke-agent@stub.invalid");
        assertThat(stub.effects).as("a refused recipient never reaches the channel").hasValue(0);
        assertThat(deliveries.findAll()).singleElement()
                .satisfies(row -> {
                    assertThat(row.getOutcome()).isEqualTo("failed");
                    assertThat(row.getIdempotencyKey()).isEqualTo("smoke-key-x");
                });
    }

    @Test
    @DisplayName("neznámy raw status prežije doslovne: raw v outcome aj v detaili, stĺpec ostáva v slovníku")
    void unknownRawWordSurvives() {
        stub.rawAnswer = "queued";

        DeliveryOutcome outcome = gateway.deliver(request("smoke-key-u", actorId, configId));

        assertThat(outcome.status().recognized()).isFalse();
        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.UNKNOWN);
        assertThat(outcome.status().raw()).isEqualTo("queued");
        assertThat(deliveries.findByIdempotencyKey("smoke-key-u"))
                .get()
                .satisfies(row -> {
                    assertThat(row.getOutcome()).isEqualTo("failed");
                    assertThat(row.getDetail()).contains("queued");
                });
    }

    @Test
    @DisplayName("zlyhanie kanála sa prejaví v outcome aj v logu, nie je prehltené")
    void channelFailureSurfaces() {
        stub.rawAnswer = "failed";

        DeliveryOutcome outcome = gateway.deliver(request("smoke-key-f", actorId, configId));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(outcome.detail()).contains("smoke stub answered");
        assertThat(deliveries.findByIdempotencyKey("smoke-key-f"))
                .get().satisfies(row -> assertThat(row.getOutcome()).isEqualTo("failed"));
    }

    @Test
    @DisplayName("statusOf je čítanie: žiadne doručenie navyše, žiadny riadok navyše")
    void statusOfIsARead() {
        gateway.deliver(request("smoke-key-r", actorId, configId));

        assertThat(gateway.statusOf("smoke-key-r"))
                .get().satisfies(found -> {
                    assertThat(found.status().kind()).isEqualTo(DeliveryStatus.Kind.SENT);
                    assertThat(found.duplicate()).isFalse();
                });
        assertThat(gateway.statusOf("never-attempted")).isEmpty();
        assertThat(stub.effects).hasValue(1);
        assertThat(deliveries.findAll()).hasSize(1);
    }
}
