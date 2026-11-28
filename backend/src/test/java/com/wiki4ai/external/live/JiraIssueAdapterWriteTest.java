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
 * WIKI4AI-231 MR3: the Jira adapter's write side against the fake transport.
 * The transition is resolved through the workflow's own transition list — no
 * transition id is hardcoded — and the comment goes as an ADF document, the
 * shape Jira Cloud REST v3 takes. Fixtures stay artificial (SMOKE-/DEMO-,
 * .invalid host); no test here opens a socket.
 */
@DisplayName("WIKI4AI-231 MR3: Jira adaptér — write (fake transport, žiadna sieť)")
class JiraIssueAdapterWriteTest {

    private static final String BASE = "https://smoke.tracker.invalid";
    private static final String FAKE_TOKEN = "smoke-jira-token-7731";
    private static final String ISSUE = BASE + "/rest/api/3/issue/SMOKE-1";

    private static JiraIssueAdapter adapter(FakeExternalHttpTransport transport) {
        return new JiraIssueAdapter(transport, BASE, "Bearer " + FAKE_TOKEN,
                ExternalStatusMapping.of(Map.of("done", "Hotovo")));
    }

    private static ExternalIssueRef ref() {
        return ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-1");
    }

    @Test
    @DisplayName("transitionTo nájde prechod podľa cieľového stavu a POSTne jeho id")
    void transitionIsResolvedByTargetName() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        // One canned body serves both the transition-list GET and the
        // transition POST (whose response body the adapter ignores).
        transport.respond(ISSUE + "/transitions",
                "{\"transitions\":[{\"id\":\"11\",\"to\":{\"name\":\"To Do\"}},"
                        + "{\"id\":\"41\",\"to\":{\"name\":\"Hotovo\"}}]}");
        adapter(transport).transitionTo(ref(), "Hotovo");
        FakeExternalHttpTransport.Call post = transport.writeCalls().get(0);
        assertThat(post.method()).isEqualTo("POST");
        assertThat(post.url()).isEqualTo(ISSUE + "/transitions");
        assertThat(post.body()).contains("\"id\":\"41\"");
    }

    @Test
    @DisplayName("workflow bez prechodu na mapovaný stav = explicitná chyba menujúca cieľ")
    void unreachableTargetStatusFailsExplicitly() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE + "/transitions",
                "{\"transitions\":[{\"id\":\"11\",\"to\":{\"name\":\"To Do\"}}]}");
        assertThatExceptionOfType(ExternalAdapterException.class)
                .isThrownBy(() -> adapter(transport).transitionTo(ref(), "Hotovo"))
                .withMessageContaining("Hotovo")
                .withMessageContaining("SMOKE-1");
        assertThat(transport.writeCalls()).isEmpty();
    }

    @Test
    @DisplayName("addComment posiela ADF dokument (Cloud REST v3), text uniknutý mapperom")
    void commentGoesAsAdfDocument() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE + "/comment", "");
        adapter(transport).addComment(ref(), "demo result\n[wiki4ai-result work-item-42]");
        FakeExternalHttpTransport.Call post = transport.writeCalls().get(0);
        assertThat(post.url()).isEqualTo(ISSUE + "/comment");
        assertThat(post.body())
                .contains("\"type\":\"doc\"")
                .contains("demo result")
                .contains("[wiki4ai-result work-item-42]");
    }

    @Test
    @DisplayName("hasCommentWithMarker číta ADF texty v ľubovoľnej hĺbke")
    void markerIsFoundInNestedAdfText() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE + "/comment",
                "{\"values\":[{\"body\":{\"type\":\"doc\",\"content\":[{\"type\":\"paragraph\","
                        + "\"content\":[{\"type\":\"text\",\"text\":\"demo [wiki4ai-result work-item-42]\"}]}]}}]}");
        assertThat(adapter(transport).hasCommentWithMarker(ref(), "[wiki4ai-result work-item-42]"))
                .isTrue();
        assertThat(adapter(transport).hasCommentWithMarker(ref(), "[wiki4ai-result work-item-99]"))
                .isFalse();
    }

    @Test
    @DisplayName("write volania neobsahujú tajomstvo v URL ani v tele")
    void writesCarryNoSecret() {
        FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
        transport.respond(ISSUE + "/transitions",
                "{\"transitions\":[{\"id\":\"41\",\"to\":{\"name\":\"Hotovo\"}}]}");
        transport.respond(ISSUE + "/comment", "");
        adapter(transport).transitionTo(ref(), "Hotovo");
        adapter(transport).addComment(ref(), "demo result");
        for (FakeExternalHttpTransport.Call call : transport.calls()) {
            assertThat(call.url()).doesNotContain(FAKE_TOKEN);
            assertThat(call.body() == null ? "" : call.body()).doesNotContain(FAKE_TOKEN);
        }
    }
}
