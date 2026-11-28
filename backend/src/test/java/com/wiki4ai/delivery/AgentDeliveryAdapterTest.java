package com.wiki4ai.delivery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-225 MR 1: the contract proven deterministically, with no network.
 * The three properties the card's model must hold from day one: delivery is
 * idempotent, an undeliverable recipient is an explicit result and never a
 * silent skip, and an unknown delivery status stays readable.
 */
@DisplayName("WIKI4AI-225 MR1: model doručenia a zmluva adaptéra — deterministicky, bez siete")
class AgentDeliveryAdapterTest {

    private static final Instant T0 = Instant.parse("2026-11-23T00:00:00Z");

    private static DeliveryRequest request(String key, String recipient) {
        return new DeliveryRequest(key, 7L, 3L, "dsh", recipient,
                "smoke: five inbox entries are waiting", 5, "mention,comment", T0);
    }

    private static InMemoryAgentDeliveryAdapter adapter() {
        return new InMemoryAgentDeliveryAdapter(
                "dsh",
                Set.of("smoke-agent@dsh.invalid", "demo-agent@dsh.invalid"),
                Map.of("demo-agent@dsh.invalid", "queued"));
    }

    @Nested
    @DisplayName("idempotencia: dva pokusy, jeden efekt")
    class Idempotency {

        @Test
        @DisplayName("dva pokusy s rovnakou kľúčou doručia presne jeden efekt")
        void sameKeyDeliversOnce() {
            InMemoryAgentDeliveryAdapter adapter = adapter();

            DeliveryOutcome first = adapter.deliver(request("inbox-7-cursor-42", "smoke-agent@dsh.invalid"));
            DeliveryOutcome second = adapter.deliver(request("inbox-7-cursor-42", "smoke-agent@dsh.invalid"));

            assertThat(first.duplicate()).isFalse();
            assertThat(second.duplicate())
                    .as("the repeat must announce itself as a duplicate")
                    .isTrue();
            assertThat(second.status()).isEqualTo(first.status());
            assertThat(second.deliveryLogId())
                    .as("the repeat points at the SAME log row — one effect, one row")
                    .isEqualTo(first.deliveryLogId());
            assertThat(adapter.logSize()).isEqualTo(1);
            assertThat(adapter.deliveredCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("statusOf vráti zaznamenaný výsledok bez doručenia navyše")
        void statusOfReadsWithoutRedelivering() {
            InMemoryAgentDeliveryAdapter adapter = adapter();
            adapter.deliver(request("inbox-7-cursor-42", "smoke-agent@dsh.invalid"));

            assertThat(adapter.statusOf("inbox-7-cursor-42"))
                    .get()
                    .satisfies(recorded -> {
                        assertThat(recorded.status().kind()).isEqualTo(DeliveryStatus.Kind.SENT);
                        assertThat(recorded.deliveryLogId()).isNotNull();
                    });
            assertThat(adapter.statusOf("never-attempted")).isEmpty();
            assertThat(adapter.logSize())
                    .as("reading status must not add a delivery")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("odlišné kľúče sú odlišné doručenia")
        void differentKeysDeliverSeparately() {
            InMemoryAgentDeliveryAdapter adapter = adapter();
            adapter.deliver(request("inbox-7-cursor-42", "smoke-agent@dsh.invalid"));
            adapter.deliver(request("inbox-7-cursor-57", "smoke-agent@dsh.invalid"));

            assertThat(adapter.logSize()).isEqualTo(2);
            assertThat(adapter.deliveredCount()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("nedoručiteľný adresát: explicitný výsledok, nie tichý skip")
    class Undeliverable {

        @Test
        @DisplayName("overenie pred pokusom pomenie adresáta a dôvod")
        void checkNamesTheDeadAddress() {
            Deliverability answer = adapter()
                    .checkDeliverability(request("k1", "ghost@nowhere.invalid"));

            assertThat(answer.deliverable()).isFalse();
            assertThat(answer.reason()).contains("ghost@nowhere.invalid");
        }

        @Test
        @DisplayName("pokus o doručenie končí FAILED a zapíše sa do logu, nie tichým preskočením")
        void attemptEndsFailedAndIsLogged() {
            InMemoryAgentDeliveryAdapter adapter = adapter();

            DeliveryOutcome outcome = adapter.deliver(request("k1", "ghost@nowhere.invalid"));

            assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.FAILED);
            assertThat(outcome.status().recognized()).isTrue();
            assertThat(outcome.detail()).contains("ghost@nowhere.invalid");
            assertThat(outcome.deliveryLogId())
                    .as("a refusal is a decision — the append-only log keeps it, like wake_deliveries does")
                    .isNotNull();
            assertThat(adapter.deliveredCount()).isZero();
            assertThat(adapter.logSize()).isEqualTo(1);
        }

        @Test
        @DisplayName("zamietnutie bez dôvodu je zakázané — tichý skip nevznikne ani omylom")
        void negativeWithoutReasonIsRefused() {
            assertThatThrownBy(() -> new Deliverability(false, "ghost@nowhere.invalid", null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason");
        }
    }

    @Nested
    @DisplayName("neznámy stav doručenia zostáva čitateľný")
    class UnknownStatus {

        @Test
        @DisplayName("slovo mimo slovníka sa uchováva doslovne, recognized=false")
        void rawWordSurvives() {
            InMemoryAgentDeliveryAdapter adapter = adapter();

            DeliveryOutcome outcome = adapter.deliver(request("k1", "demo-agent@dsh.invalid"));

            assertThat(outcome.status().recognized()).isFalse();
            assertThat(outcome.status().kind()).isEqualTo(DeliveryStatus.Kind.UNKNOWN);
            assertThat(outcome.status().raw())
                    .as("the harness's own word must never be erased or coerced")
                    .isEqualTo("queued");
            assertThat(adapter.statusOf("k1"))
                    .get()
                    .satisfies(recorded -> assertThat(recorded.status().raw()).isEqualTo("queued"));
        }

        @Test
        @DisplayName("slovník logu (V33) sa parsí, ostatné zostáva unknown")
        void vocabularyParsesAndEverythingElseStaysReadable() {
            assertThat(DeliveryStatus.of("sent").kind()).isEqualTo(DeliveryStatus.Kind.SENT);
            assertThat(DeliveryStatus.of("COALESCED").recognized()).isTrue();
            assertThat(DeliveryStatus.of("busy").kind()).isEqualTo(DeliveryStatus.Kind.BUSY);
            assertThat(DeliveryStatus.of("queued").recognized()).isFalse();
            assertThat(DeliveryStatus.of("queued").raw()).isEqualTo("queued");
            assertThatThrownBy(() -> DeliveryStatus.of(" "))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("model odmieta neúplné zadania")
    class ModelInvariants {

        @Test
        @DisplayName("bez kľúča ani bez väzby na wake config sa request nedostaví")
        void requestNeedsKeyAndConfigLink() {
            assertThatThrownBy(() -> new DeliveryRequest(" ", 7L, 3L, "dsh",
                    "smoke-agent@dsh.invalid", "smoke", 1, "mention", T0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new DeliveryRequest("k1", 7L, null, "dsh",
                    "smoke-agent@dsh.invalid", "smoke", 1, "mention", T0))
                    .as("every delivery names the actor_wake_configs row that authorized it")
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("unknown status sa nedá vytvoriť bez raw hodnoty")
        void unknownNeedsRaw() {
            assertThatThrownBy(() -> DeliveryStatus.of(DeliveryStatus.Kind.UNKNOWN))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("hranica bez siete")
    class NoNetworkBoundary {

        /** Tokens that would mean a transport or a credential entered this slice. */
        private static final List<String> FORBIDDEN = List.of(
                "java.net", "HttpClient", "RestTemplate", "WebClient", "OkHttp",
                "HttpURLConnection", "Socket", "://", "Bearer", "PRIVATE-TOKEN",
                "apiKey", "password");

        private List<Path> sliceSources() throws IOException {
            Path production = Paths.get("src/main/java/com/wiki4ai/delivery");
            assertThat(production).as("delivery package must exist").isDirectory();
            List<Path> files;
            try (Stream<Path> stream = Files.list(production)) {
                files = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            }
            // Dolná medza: prázdny scan by bol zelený bez jediného tvrdenia.
            assertThat(files).as("the model+interface slice must be scanned")
                    .hasSizeGreaterThanOrEqualTo(5);
            files = Stream.concat(files.stream(),
                    Stream.of(Paths.get("src/test/java/com/wiki4ai/delivery/InMemoryAgentDeliveryAdapter.java")))
                    .toList();
            return files;
        }

        @Test
        @DisplayName("model, rozhranie ani fake neobsahujú HTTP klient, adresu ani tajomstvo")
        void sliceCarriesNoTransportOrSecret() throws IOException {
            for (Path file : sliceSources()) {
                assertThat(file).as("every slice file must exist").isRegularFile();
                String source = Files.readString(file);
                for (String token : FORBIDDEN) {
                    assertThat(source)
                            .as("%s must not depend on transport or secrets", file.getFileName())
                            .doesNotContain(token);
                }
            }
        }

        @Test
        @DisplayName("výstupy adaptéra obsahujú len umelé smoke-/demo- hodnoty, žiadne tajomstvo")
        void renderedOutcomesAreSecretFree() {
            InMemoryAgentDeliveryAdapter adapter = adapter();
            StringBuilder rendered = new StringBuilder();
            rendered.append(adapter.deliver(request("k1", "smoke-ghost@nowhere.invalid")).detail());
            rendered.append(adapter.deliver(request("k2", "demo-agent@dsh.invalid")).detail());
            adapter.statusOf("k1").ifPresent(o -> rendered.append(o.detail()));

            String text = rendered.toString();
            assertThat(text).contains("smoke-ghost").contains("demo-agent");
            for (String token : FORBIDDEN) {
                assertThat(text).as("rendered detail must not carry '%s'", token).doesNotContain(token);
            }
        }
    }
}
