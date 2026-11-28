package com.wiki4ai.delivery.live;

import com.wiki4ai.delivery.Deliverability;
import com.wiki4ai.delivery.DeliveryLedger;
import com.wiki4ai.delivery.DeliveryOutcome;
import com.wiki4ai.delivery.DeliveryRequest;
import com.wiki4ai.delivery.DeliveryStatus;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.repository.ActorWakeConfigRepository;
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
 * WIKI4AI-225 MR2: the CLI and Claude Code channels, proven with a fake
 * transport — no test spawns a harness, and no command line or log line ever
 * carries the configured secret.
 */
@DisplayName("WIKI4AI-225 MR2: CLI a Claude Code nad injektovateľným transportom")
class CommandDeliveryAdapterTest {

    private static final Instant T0 = Instant.parse("2026-11-23T00:00:00Z");

    /** Records every argv+stdin pair; answers from canned results only. */
    static final class FakeCommandTransport implements CommandTransport {
        final List<List<String>> argvs = new ArrayList<>();
        final List<String> stdins = new ArrayList<>();
        int exitCode = 0;
        String output = "ok";

        @Override
        public CommandResult run(List<String> argv, String stdin) {
            argvs.add(argv);
            stdins.add(stdin);
            return new CommandResult(exitCode, output);
        }
    }

    private FakeCommandTransport transport;
    private InMemoryWakeDeliveryRepository deliveries;
    private DeliveryLedger ledger;
    private ActorWakeConfigRepository configs;
    private CommandDeliveryAdapter cli;
    private CommandDeliveryAdapter claudeCode;

    @BeforeEach
    void setUp() {
        transport = new FakeCommandTransport();
        deliveries = new InMemoryWakeDeliveryRepository();
        ledger = new DeliveryLedger(deliveries);
        configs = mock(ActorWakeConfigRepository.class);
        cli = new CommandDeliveryAdapter("cli", transport, ledger, configs);
        claudeCode = new CommandDeliveryAdapter("claude-code", transport, ledger, configs);
    }

    private void givenConfig(Long id, String command, String secret) {
        ActorWakeConfig config = ActorWakeConfig.builder()
                .id(id).actorId(7L).adapterType("cli").urlTemplate(command)
                .secret(secret).windowMinutes(10).enabled(true).build();
        when(configs.findById(anyLong())).thenReturn(Optional.of(config));
    }

    private static DeliveryRequest request(String key) {
        return new DeliveryRequest(key, 7L, 3L, "cli", "smoke-agent@cli.invalid",
                "smoke: five inbox entries are waiting", 5, "mention,comment", T0);
    }

    @Test
    @DisplayName("správa ide na stdin, nie do argv; exit 0 je sent a jeden riadok logu")
    void messageRidesStdin() {
        givenConfig(3L, "smoke-wake.sh", null);

        DeliveryOutcome outcome = cli.deliver(request("k1"));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.SENT);
        assertThat(transport.argvs).containsExactly(List.of("smoke-wake.sh"));
        assertThat(transport.stdins)
                .as("the card: stdin = správa")
                .containsExactly("smoke: five inbox entries are waiting");
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> assertThat(row.getOutcome()).isEqualTo("sent"));
    }

    @Test
    @DisplayName("claude-code je ten istý modul s iným kanálom; log píše vlastný adapter_type")
    void claudeCodeChannel() {
        givenConfig(3L, "claude -p", null);
        DeliveryRequest req = new DeliveryRequest("k2", 7L, 3L, "claude-code",
                "smoke-agent@claude.invalid", "smoke: ping", 1, "mention", T0);

        DeliveryOutcome outcome = claudeCode.deliver(req);

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.SENT);
        assertThat(transport.argvs).containsExactly(List.of("claude", "-p"));
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> assertThat(row.getAdapterType()).isEqualTo("claude-code"));
    }

    @Test
    @DisplayName("nenulový exit sa prejaví ako FAILED s návratovým kódom, nie tichý úspech")
    void nonZeroExitSurfacesAsFailure() {
        givenConfig(3L, "smoke-wake.sh", null);
        transport.exitCode = 3;
        transport.output = "harness said no";

        DeliveryOutcome outcome = cli.deliver(request("k3"));

        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(outcome.detail()).contains("exit 3").contains("harness said no");
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> assertThat(row.getOutcome()).isEqualTo("failed"));
    }

    @Test
    @DisplayName("prázdny príkaz je explicitné odmietnutie s dôvodom, nie tichá prevádzka")
    void emptyCommandIsAnExplicitRefusal() {
        givenConfig(3L, "   ", null);

        Deliverability answer = cli.checkDeliverability(request("k4"));
        assertThat(answer.deliverable()).isFalse();
        assertThat(answer.reason()).contains("names no command");

        DeliveryOutcome outcome = cli.deliver(request("k5"));
        assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
        assertThat(transport.argvs).as("nothing was run").isEmpty();
    }

    @Test
    @DisplayName("tajomstvo z konfigurácie nesmie skončiť v argv, stdin ani v logu")
    void secretNeverRidesCommandLogOrStdin() {
        givenConfig(3L, "smoke-wake.sh", "smoke-secret-do-not-leak");
        transport.exitCode = 1;
        transport.output = "boom";

        cli.deliver(request("k6"));

        String everything = transport.argvs + " " + transport.stdins + " "
                + deliveries.all();
        assertThat(everything).doesNotContain("smoke-secret-do-not-leak");
    }

    @Test
    @DisplayName("neznámy raw odpoveď prežije doslovne aj cez príkazový adaptér")
    void unknownRawSurvivesTheCommandAdapter() {
        givenConfig(3L, "smoke-wake.sh", null);
        // The ledger is the arbiter of the vocabulary: an unknown word lands as
        // failed in the column but keeps its raw form in the returned status.
        DeliveryOutcome outcome = ledger.log(request("k7"), "queued", "harness word");

        assertThat(outcome.status()).isEqualTo(DeliveryStatus.of("queued"));
        assertThat(outcome.status().raw()).isEqualTo("queued");
        assertThat(deliveries.all()).singleElement()
                .satisfies(row -> assertThat(row.getOutcome()).isEqualTo("failed"));
    }
}
