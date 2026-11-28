package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.external.ExternalIssueDraft;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatusMapping;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * WIKI4AI-237 gap A: the GitHub adapter's CREATE side. {@code POST
 * /repos/{owner}/{repo}/issues} with plain title/body, and the returned
 * {@code number} renders the reference wiki4ai binds as {@code owner/repo#N}.
 */
@DisplayName("WIKI4AI-237 A: GitHub adaptér — create (fake transport, žiadna sieť)")
class GithubIssueAdapterCreateTest {

    private static final String BASE = "https://api.github.invalid";
    private static final String FAKE_TOKEN = "smoke-gh-token-8124";
    private static final String CREATE = BASE + "/repos/smoke/board/issues";

    private static GithubIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new GithubIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN,
                ExternalStatusMapping.of(Map.of("done", "closed")));
    }

    @Test
    @DisplayName("create POSTne title/body a vráti owner/repo#13")
    void createPostsTitleAndReturnsTheNumberedRef() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"number\":13}");
        var ref = adapter(transport).create(new ExternalIssueDraft(ExternalSource.GITHUB,
                "smoke/board", "Stack item title", "the item body", null));

        assertThat(ref.externalId()).isEqualTo("smoke/board#13");
        FakeExternalHttpTransport.Call post = transport.writeCalls().get(0);
        assertThat(post.method()).isEqualTo("POST");
        assertThat(post.url()).isEqualTo(CREATE);
        assertThat(post.body()).contains("\"title\":\"Stack item title\"")
                .contains("\"body\":\"the item body\"");
    }

    @Test
    @DisplayName("answer bez čísla = explicitná chyba; nič sa neváže")
    void answerWithoutNumberFailsExplicitly() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"id\":9}");
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.GITHUB, "smoke/board", "t", null, null)))
                .withMessageContaining("no issue number");
    }

    @Test
    @DisplayName("repo mimo gramatiky = chyba menujúca hodnotu, nie viazanie, čo sa nedá prečítať")
    void repositoryOutsideTheGrammarIsReported() {
        // The fake transport keys the URL literally, so the odd repository name
        // is seeded exactly as the adapter builds it.
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport()
                .respond(BASE + "/repos/not a repo/issues", "{\"number\":3}");
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.GITHUB, "not a repo", "t", null, null)))
                .withMessageContaining("not a github reference");
    }

    @Test
    @DisplayName("404 = repo neexistuje; správa to pomenuje, token nikde")
    void missingRepositoryNamesItAndKeepsTheTokenOut() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport()
                .respond(CREATE, null);
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.GITHUB, "smoke/board", "t", null, null)))
                .withMessageContaining("smoke/board")
                .withMessageNotContaining(FAKE_TOKEN);
    }
}
