package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalIssueSnapshot;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatus;
import com.wiki4ai.external.ExternalStatusMapping;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-231 MR2: the Jira adapter against a fake transport. Every fixture
 * is artificial (SMOKE-/DEMO-, host on the reserved .invalid TLD) and no test
 * here opens a socket. The card's acceptance half that MR 2 owns — "zmena
 * trackera = zmena adaptéra", drift visible, unknown status readable — is
 * pinned here for the real adapter, not just the MR 1 fake.
 */
@DisplayName("WIKI4AI-231 MR2: Jira adaptér (fake transport, žiadna sieť)")
class JiraIssueAdapterTest {

    /** .invalid is RFC 2606 reserved — it can never resolve to a real tracker. */
    private static final String BASE = "https://smoke.tracker.invalid";
    private static final String FAKE_TOKEN = "smoke-jira-token-7731";

    private static ExternalStatusMapping mapping() {
        return ExternalStatusMapping.of(Map.of(
                "backlog", "To Do",
                "running", "Rozpracované",
                "done", "Hotovo"));
    }

    private static JiraIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new JiraIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN, mapping());
    }

    @Test
    @DisplayName("find číta Jira úlohu: status sa mapuje, summary sedí, URL je REST cesta")
    void findReadsIssueThroughRestShape() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-1",
                "{\"fields\":{\"status\":{\"name\":\"Rozpracované\"},\"summary\":\"demo summary\"}}");
        ExternalIssueSnapshot snapshot = adapter(transport).find(
                ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-1"));
        assertThat(snapshot.status().recognized()).isTrue();
        assertThat(snapshot.status().wikiStatus()).isEqualTo("running");
        assertThat(snapshot.summary()).isEqualTo("demo summary");
        assertThat(transport.calls()).singleElement()
                .satisfies(call -> {
                    assertThat(call.url()).isEqualTo(BASE + "/rest/api/3/issue/SMOKE-1");
                    assertThat(call.headers()).containsKey("Authorization");
                });
    }

    @Test
    @DisplayName("drift sa ukáže ako DRIFT, nie ako tichá zhoda")
    void driftIsNamedNotSilent() {
        JiraIssueAdapter adapter = adapter(new FakeExternalHttpTransport());
        var comparison = adapter.compareStatus("done", adapter.parseStatus("To Do"));
        assertThat(comparison.match())
                .isEqualTo(ExternalIssueAdapter.StatusMatch.DRIFT);
        assertThat(comparison.externalRaw()).isEqualTo("To Do");
        assertThat(comparison.mappedExternalStatus()).isEqualTo("Hotovo");
    }

    @Test
    @DisplayName("neznámy jira stav: recognized=false a raw zostáva čitateľné")
    void unknownJiraStatusStaysReadable() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-2",
                "{\"fields\":{\"status\":{\"name\":\"In Smoke Testing\"},\"summary\":\"demo\"}}");
        ExternalIssueSnapshot snapshot = adapter(transport).find(
                ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-2"));
        assertThat(snapshot.status()).isEqualTo(ExternalStatus.unknown("In Smoke Testing"));
        var comparison = adapter(transport).compareStatus("done", snapshot.status());
        assertThat(comparison.match())
                .isEqualTo(ExternalIssueAdapter.StatusMatch.UNKNOWN_EXTERNAL_STATUS);
        assertThat(comparison.externalRaw()).isEqualTo("In Smoke Testing");
    }

    @Test
    @DisplayName("neadresovateľný ref je explicitná chyba")
    void unaddressableRefFailsLoudly() {
        JiraIssueAdapter adapter = adapter(new FakeExternalHttpTransport());
        assertThatExceptionOfType(UnmappableExternalRefException.class)
                .isThrownBy(() -> adapter.parseRef("smoke-owner/smoke-repo#7"))
                .withMessageContaining("jira");
    }

    @Test
    @DisplayName("404 od trackera je ExternalIssueNotFoundException, nie prázdny výsledok")
    void missingIssueIsExplicit() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-999", null);
        assertThatExceptionOfType(ExternalIssueNotFoundException.class)
                .isThrownBy(() -> adapter(transport).find(
                        ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-999")))
                .withMessageContaining("SMOKE-999");
    }

    @Test
    @DisplayName("chybové vety ani URL neobsahujú tajomstvo — len umelú smoke- hodnotu")
    void failuresAndUrlsCarryNoSecret() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.failWith(BASE + "/rest/api/3/issue/SMOKE-3", 401);
        StringBuilder rendered = new StringBuilder();
        try {
            adapter(transport).find(ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-3"));
        } catch (ExternalAdapterException e) {
            rendered.append(e.getMessage());
        }
        try {
            adapter(transport).parseRef("demo not a ref");
        } catch (ExternalAdapterException e) {
            rendered.append(e.getMessage());
        }
        String out = rendered.toString();
        assertThat(out).doesNotContain(FAKE_TOKEN);
        assertThat(out).contains("401");
        // The header legitimately carries the credential; the URL and messages never do.
        assertThat(transport.calls().get(0).url()).doesNotContain(FAKE_TOKEN);
        assertThat(transport.calls().get(0).headers().get("Authorization")).contains(FAKE_TOKEN);
    }

    @Test
    @DisplayName("prázdny status v odpovedi je chyba, nie snapshot s prázdnu stavom")
    void malformedResponseIsExplicit() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-4", "{\"fields\":{}}");
        assertThatThrownBy(() -> adapter(transport).find(
                ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-4")))
                .isInstanceOf(ExternalAdapterException.class)
                .hasMessageContaining("status name");
    }
}
