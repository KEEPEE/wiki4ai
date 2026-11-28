package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalIssueSnapshot;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatusMapping;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * WIKI4AI-231 MR2: the GitHub adapter against the same fake transport. The
 * ref grammar is MR 1's; what is pinned here is the REST path built from
 * "owner/repo#N" and GitHub's two-state vocabulary read through the
 * project's mapping.
 */
@DisplayName("WIKI4AI-231 MR2: GitHub adaptér (fake transport, žiadna sieť)")
class GithubIssueAdapterTest {

    private static final String BASE = "https://smoke.tracker.invalid";
    private static final String FAKE_TOKEN = "smoke-gh-token-4402";

    private static GithubIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new GithubIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN,
                ExternalStatusMapping.of(Map.of("backlog", "open", "done", "closed")));
    }

    @Test
    @DisplayName("ref owner/repo#N sa skladá do REST cesty /repos/.../issues/N")
    void refBecomesRestPath() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/repos/smoke-owner/smoke-repo/issues/7",
                "{\"state\":\"open\",\"title\":\"demo title\"}");
        ExternalIssueSnapshot snapshot = adapter(transport).find(
                ExternalIssueRef.of(ExternalSource.GITHUB, "smoke-owner/smoke-repo#7"));
        assertThat(snapshot.summary()).isEqualTo("demo title");
        assertThat(snapshot.status().wikiStatus()).isEqualTo("backlog");
        assertThat(transport.calls()).singleElement()
                .satisfies(call -> assertThat(call.url())
                        .isEqualTo(BASE + "/repos/smoke-owner/smoke-repo/issues/7"));
    }

    @Test
    @DisplayName("open verzus done = DRIFT; neznámy stav = UNKNOWN s raw hodnotou")
    void driftAndUnknownState() {
        GithubIssueAdapter adapter = adapter(new FakeExternalHttpTransport());
        assertThat(adapter.compareStatus("done", adapter.parseStatus("open")).match())
                .isEqualTo(ExternalIssueAdapter.StatusMatch.DRIFT);
        var unknown = adapter.compareStatus("done", adapter.parseStatus("deleted"));
        assertThat(unknown.match())
                .isEqualTo(ExternalIssueAdapter.StatusMatch.UNKNOWN_EXTERNAL_STATUS);
        assertThat(unknown.externalRaw()).isEqualTo("deleted");
    }

    @Test
    @DisplayName("jira gramatika na github adapteri = explicitná chyba")
    void wrongGrammarFailsLoudly() {
        assertThatExceptionOfType(UnmappableExternalRefException.class)
                .isThrownBy(() -> adapter(new FakeExternalHttpTransport()).parseRef("SMOKE-1"))
                .withMessageContaining("github");
    }

    @Test
    @DisplayName("404 je ExternalIssueNotFoundException a správa neobsahuje tajomstvo")
    void missingIssueIsExplicitAndSecretFree() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(BASE + "/repos/smoke-owner/smoke-repo/issues/9", null);
        assertThatExceptionOfType(ExternalIssueNotFoundException.class)
                .isThrownBy(() -> adapter(transport).find(
                        ExternalIssueRef.of(ExternalSource.GITHUB, "smoke-owner/smoke-repo#9")))
                .withMessageNotContaining(FAKE_TOKEN);
    }
}
