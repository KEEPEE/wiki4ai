package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatusMapping;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * WIKI4AI-231 MR3: the GitHub adapter's write side. A GitHub issue state is
 * open or closed — a mapping naming anything else is an explicit error naming
 * the target, never a silent guess. Fixtures stay smoke-/demo- on .invalid.
 */
@DisplayName("WIKI4AI-231 MR3: GitHub adaptér — write (fake transport, žiadna sieť)")
class GithubIssueAdapterWriteTest {

    private static final String BASE = "https://smoke.github.invalid";
    private static final String FAKE_TOKEN = "smoke-gh-token-8814";
    private static final String ISSUE = BASE + "/repos/smoke-owner/smoke-repo/issues/7";

    private static GithubIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new GithubIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN,
                ExternalStatusMapping.of(Map.of("done", "closed")));
    }

    private static ExternalIssueRef ref() {
        return ExternalIssueRef.of(ExternalSource.GITHUB, "smoke-owner/smoke-repo#7");
    }

    @Test
    @DisplayName("transitionTo mapovaný na closed píše state=closed na issue")
    void closedTransitionPutsIssueState() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE, "{}");
        adapter(transport).transitionTo(ref(), "closed");
        FakeExternalHttpTransport.Call put = transport.writeCalls().get(0);
        assertThat(put.method()).isEqualTo("PUT");
        assertThat(put.url()).isEqualTo(ISSUE);
        assertThat(put.body()).isEqualTo("{\"state\":\"closed\"}");
    }

    @Test
    @DisplayName("mapovanie na stav mimo open/closed je explicitná chyba menujúca cieľ")
    void stateOutsideVocabularyFailsExplicitly() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).transitionTo(ref(), "Done"))
                .withMessageContaining("Done")
                .withMessageContaining("open or closed");
        assertThat(transport.writeCalls()).isEmpty();
    }

    @Test
    @DisplayName("addComment POSTne text na comments, marker sa nájde v odpovedi")
    void commentRoundTripThroughCommentsEndpoint() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE + "/comments", "");
        adapter(transport).addComment(ref(), "demo result\n[wiki4ai-result work-item-42]");
        assertThat(transport.writeCalls().get(0).url()).isEqualTo(ISSUE + "/comments");
        assertThat(transport.writeCalls().get(0).body()).contains("demo result");

        transport.respond(ISSUE + "/comments",
                "[{\"body\":\"demo result\\n[wiki4ai-result work-item-42]\"}]");
        assertThat(adapter(transport).hasCommentWithMarker(ref(), "[wiki4ai-result work-item-42]"))
                .isTrue();
        assertThat(adapter(transport).hasCommentWithMarker(ref(), "[wiki4ai-result work-item-99]"))
                .isFalse();
    }

    @Test
    @DisplayName("write volania neobsahujú tajomstvo v URL ani v tele")
    void writesCarryNoSecret() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE, "{}");
        transport.respond(ISSUE + "/comments", "");
        adapter(transport).transitionTo(ref(), "closed");
        adapter(transport).addComment(ref(), "demo result");
        for (FakeExternalHttpTransport.Call call : transport.calls()) {
            assertThat(call.url()).doesNotContain(FAKE_TOKEN);
            assertThat(call.body() == null ? "" : call.body()).doesNotContain(FAKE_TOKEN);
        }
    }
}
