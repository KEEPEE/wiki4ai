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
 * WIKI4AI-237 gap A: the Jira adapter's CREATE side against the fake transport.
 * One POST to {@code /rest/api/3/issue} with the content under {@code fields}
 * (project by key, summary as a string, description as the same ADF document a
 * comment write uses), and the returned {@code key} is what the wiki binds —
 * re-checked against this adapter's own grammar. Fixtures stay artificial
 * (SMOKE-, .invalid host); no test here opens a socket.
 */
@DisplayName("WIKI4AI-237 A: Jira adaptér — create (fake transport, žiadna sieť)")
class JiraIssueAdapterCreateTest {

    private static final String BASE = "https://smoke.tracker.invalid";
    private static final String FAKE_TOKEN = "smoke-jira-token-7731";
    private static final String CREATE = BASE + "/rest/api/3/issue";

    private static JiraIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new JiraIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN,
                ExternalStatusMapping.of(Map.of("done", "Hotovo")));
    }

    @Test
    @DisplayName("create POSTne fields{project.key, summary, issuetype} a vráti SMOKE-42")
    void createPostsFieldsAndReturnsTheKey() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE,
                        "{\"id\":\"10001\",\"key\":\"SMOKE-42\",\"self\":\"" + CREATE + "/42\"}");
        var ref = adapter(transport).create(new ExternalIssueDraft(ExternalSource.JIRA,
                "SMOKE", "Stack item title", "the item body", null));

        assertThat(ref.externalId()).isEqualTo("SMOKE-42");
        assertThat(ref.source()).isEqualTo(ExternalSource.JIRA);
        FakeExternalHttpTransport.Call post = transport.writeCalls().get(0);
        assertThat(post.method()).isEqualTo("POST");
        assertThat(post.url()).isEqualTo(CREATE);
        assertThat(post.body())
                .contains("\"project\":{\"key\":\"SMOKE\"}")
                .contains("\"summary\":\"Stack item title\"")
                // The default type is named, not invented per tracker.
                .contains("\"issuetype\":{\"name\":\"Task\"}");
    }

    @Test
    @DisplayName("description ide ako ADF dokument, nie ako plain string")
    void descriptionIsAnAdfDocument() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"key\":\"SMOKE-7\"}");
        adapter(transport).create(new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE",
                "t", "line one\nline two", "Story"));

        String body = transport.writeCalls().get(0).body();
        assertThat(body).contains("\"issuetype\":{\"name\":\"Story\"}");
        // Key order inside a Map.of is not part of the contract, so the ADF
        // shape is asserted by its parts, exactly as the comment test does.
        assertThat(body).contains("\"description\"")
                .contains("\"type\":\"doc\"")
                .contains("\"text\":\"line one\"")
                .contains("\"text\":\"line two\"");
    }

    @Test
    @DisplayName("prázdny description sa v tele neobjaví — Jira nedostane prázdny dokument")
    void blankDescriptionIsOmitted() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"key\":\"SMOKE-8\"}");
        adapter(transport).create(new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE",
                "t", "   ", null));
        assertThat(transport.writeCalls().get(0).body()).doesNotContain("description");
    }

    @Test
    @DisplayName("answer bez kľúča = explicitná chyba; nič sa neváže")
    void answerWithoutKeyFailsExplicitly() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"id\":\"10002\"}");
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE", "t", null, null)))
                .withMessageContaining("no issue key");
    }

    @Test
    @DisplayName("kľúč mimo gramatiky = chyba menujúca surovú hodnotu, nie viazanie, čo sa nedá prečítať")
    void keyOutsideTheGrammarIsReportedWithItsRawValue() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().respond(CREATE, "{\"key\":\"smoke forty two\"}");
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE", "t", null, null)))
                .withMessageContaining("smoke forty two")
                .withMessageContaining("not a jira reference");
    }

    @Test
    @DisplayName("404 z create endpointu = chyba menujúca base URL, nie chýbajúca úloha")
    void missingEndpointNamesTheBaseUrl() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport()
                .respond(CREATE, null);
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE", "t", null, null)))
                .withMessageContaining(BASE)
                .withMessageContaining("404");
    }

    @Test
    @DisplayName("chyba nikdy neobsahuje token")
    void failureMessagesCarryNoCredential() {
        FakeExternalHttpTransport transport =
                new FakeExternalHttpTransport().failWith("POST", CREATE, 401);
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).create(
                        new ExternalIssueDraft(ExternalSource.JIRA, "SMOKE", "t", null, null)))
                .withMessageNotContaining(FAKE_TOKEN);
    }
}
