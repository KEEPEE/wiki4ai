package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.external.live.ExternalAdapterProperties;
import com.wiki4ai.external.live.ExternalAdapterRegistry;
import com.wiki4ai.external.live.FakeExternalHttpTransport;
import com.wiki4ai.model.ProjectExternalStatusMapping;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.service.ExternalSyncService.ExternalSyncOutcome;
import com.wiki4ai.service.ExternalSyncService.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WIKI4AI-231 MR3: the sync engine over the fake transport — the card's
 * acceptance in one row: a work item in {@code done} moves the tracker issue
 * to the mapped status and carries the result comment exactly once. The
 * idempotency proof is the two-run test: after run one the canned tracker
 * state is re-seeded to what the writes actually produced (the recorded POST
 * body becomes the comment list the tracker now reports), and run two must
 * write nothing. Fixtures are smoke-/demo- on .invalid hosts; the fake
 * transport refuses any URL a test did not seed, so no socket opens.
 */
@DisplayName("WIKI4AI-231 MR3: sync engine — done → Hotovo s komentárom, dvakrát bez duplikácie")
class ExternalSyncServiceTest {

    private static final String JIRA_BASE = "https://smoke.tracker.invalid";
    private static final String GH_BASE = "https://smoke.github.invalid";
    private static final String JIRA_TOKEN = "smoke-jira-token-7731";
    private static final String GH_TOKEN = "smoke-gh-token-8814";
    private static final String ISSUE = JIRA_BASE + "/rest/api/3/issue/SMOKE-1";

    private final WorkItemRepository workItems = mock(WorkItemRepository.class);
    private final WorkItemCommentRepository comments = mock(WorkItemCommentRepository.class);
    private final ProjectExternalStatusMappingRepository mappingRepo =
            mock(ProjectExternalStatusMappingRepository.class);
    private final FakeExternalHttpTransport transport = new FakeExternalHttpTransport();
    private ExternalSyncService service;

    @BeforeEach
    void wire() {
        ExternalAdapterProperties props = new ExternalAdapterProperties(
                JIRA_BASE, JIRA_TOKEN, "", GH_BASE, GH_TOKEN);
        service = new ExternalSyncService(workItems, comments,
                new ExternalAdapterRegistry(transport, props, mappingRepo));
        when(mappingRepo.findByProjectIdAndSourceOrderByWikiStatusAsc(eq(7L), eq("jira")))
                .thenReturn(List.of(ProjectExternalStatusMapping.builder()
                        .projectId(7L).source("jira").wikiStatus("done")
                        .externalStatus("Hotovo").build()));
        when(mappingRepo.findByProjectIdAndSourceOrderByWikiStatusAsc(eq(7L), eq("github")))
                .thenReturn(List.of(ProjectExternalStatusMapping.builder()
                        .projectId(7L).source("github").wikiStatus("done")
                        .externalStatus("closed").build()));
    }

    private static WorkItem doneItem(String ref) {
        return WorkItem.builder().id(42L).projectId(7L).status("done")
                .title("demo item").externalRef(ref).build();
    }

    private static WorkItemComment resultComment() {
        return WorkItemComment.builder().id(9L).workItemId(42L)
                .kind(WorkItemComment.KIND_RESULT)
                .body("demo result body")
                .payload("{\"where\":\"main\",\"next\":\"none\",\"artifacts\":[\"MR !111\"]}")
                .build();
    }

    private void seedJiraTracker(String statusName) {
        transport.respond(ISSUE,
                "{\"fields\":{\"status\":{\"name\":\"" + statusName + "\"},\"summary\":\"demo\"}}");
        transport.respond(ISSUE + "/transitions",
                "{\"transitions\":[{\"id\":\"11\",\"to\":{\"name\":\"To Do\"}},"
                        + "{\"id\":\"41\",\"to\":{\"name\":\"Hotovo\"}}]}");
        transport.respond(ISSUE + "/comment", "{\"values\":[]}");
    }

    @Test
    @DisplayName("done + väzba: úloha sa prepne na mapovaný stav a komentár padne práve raz")
    void doneMovesTrackerAndCarriesResultOnce() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        seedJiraTracker("To Do");

        List<ExternalSyncOutcome> outcomes = service.syncDoneItems();

        assertThat(outcomes).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.SYNCED);
            assertThat(row.detail()).contains("moved to 'Hotovo'").contains("comment carried");
        });
        assertThat(transport.writeCalls()).hasSize(2);
        FakeExternalHttpTransport.Call transition = transport.writeCalls().get(0);
        assertThat(transition.method()).isEqualTo("POST");
        assertThat(transition.url()).isEqualTo(ISSUE + "/transitions");
        FakeExternalHttpTransport.Call comment = transport.writeCalls().get(1);
        assertThat(comment.url()).isEqualTo(ISSUE + "/comment");
        assertThat(comment.body())
                .contains("demo result body").contains("where: main")
                .contains("artifacts: MR !111")
                .contains("[wiki4ai-result work-item-42]");
    }

    @Test
    @DisplayName("dva behy → jeden prechod a jeden komentár: druhý beh nenapíše nič")
    void twoRunsWriteOneTransitionAndOneComment() throws Exception {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        seedJiraTracker("To Do");

        assertThat(service.syncDoneItems().get(0).outcome()).isEqualTo(Outcome.SYNCED);
        int writesAfterRunOne = transport.writeCalls().size();

        // The tracker now reports exactly what run one wrote: status Hotovo,
        // and the comment list holds the posted ADF body — the fake serves the
        // recorded POST body back, the way a real tracker would.
        transport.respond(ISSUE,
                "{\"fields\":{\"status\":{\"name\":\"Hotovo\"},\"summary\":\"demo\"}}");
        String posted = transport.writeCalls().stream()
                .filter(call -> call.url().endsWith("/comment"))
                .findFirst().orElseThrow().body();
        String adf = new ObjectMapper().readTree(posted).path("body").toString();
        transport.respond(ISSUE + "/comment", "{\"values\":[{\"body\":" + adf + "}]}");

        List<ExternalSyncOutcome> second = service.syncDoneItems();
        assertThat(second).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.IN_SYNC);
            assertThat(row.detail()).contains("no write needed");
        });
        assertThat(transport.writeCalls()).hasSize(writesAfterRunOne);
    }

    @Test
    @DisplayName("neadresovateľný ref: explicitný výsledok, žiadne volanie na tracker")
    void unaddressableRefIsExplicitAndWritesNothing() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("this is not a ref")));

        assertThat(service.syncDoneItems()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.UNMAPPABLE_REF);
            assertThat(row.detail()).contains("this is not a ref");
        });
        assertThat(transport.calls()).isEmpty();
    }

    @Test
    @DisplayName("bez väzby: žiadny pokus o write, žiadny tichý chod")
    void unboundItemIsNotTouched() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem(null)));
        assertThat(service.syncDoneItems()).isEmpty();
        assertThat(transport.calls()).isEmpty();
    }

    @Test
    @DisplayName("neznámy externý stav: prechod prebehne, raw hodnota zostáva v reporti čitateľná")
    void unknownExternalStatusStaysReadableInReport() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        seedJiraTracker("In Smoke Testing");

        assertThat(service.syncDoneItems()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.SYNCED);
            assertThat(row.detail())
                    .contains("moved to 'Hotovo'")
                    .contains("In Smoke Testing");
        });
    }

    @Test
    @DisplayName("zlyhanie trackera pri prechode sa prejaví ako TRACKER_ERROR, komentár sa neposkladá")
    void trackerFailureSurfacesNotSwallowed() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        seedJiraTracker("To Do");
        transport.failWith("POST", ISSUE + "/transitions", 500);

        assertThat(service.syncDoneItems()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.TRACKER_ERROR);
            assertThat(row.detail()).contains("transition to 'Hotovo' failed");
        });
        assertThat(transport.writeCalls()).allSatisfy(call ->
                assertThat(call.url()).doesNotEndWith("/comment"));
    }

    @Test
    @DisplayName("nenastavený tracker = TRACKER_UNCONFIGURED menujúci vlastnosť, nie ticho")
    void unconfiguredTrackerIsNamed() {
        ExternalAdapterProperties unconfigured =
                new ExternalAdapterProperties("", "", "", "", "");
        ExternalSyncService bare = new ExternalSyncService(workItems, comments,
                new ExternalAdapterRegistry(transport, unconfigured, mappingRepo));
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));

        assertThat(bare.syncDoneItems()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.TRACKER_UNCONFIGURED);
            assertThat(row.detail()).contains("wiki4ai.external.jira.base-url");
        });
        assertThat(transport.calls()).isEmpty();
    }

    @Test
    @DisplayName("done bez result komentára: RESULT_COMMENT_MISSING, prechod stavu prebehne")
    void missingResultCommentIsNamedNotInvented() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of());
        seedJiraTracker("To Do");

        assertThat(service.syncDoneItems()).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo(Outcome.RESULT_COMMENT_MISSING);
            assertThat(row.detail()).contains("no 'result' comment");
        });
        assertThat(transport.writeCalls()).singleElement()
                .satisfies(call -> assertThat(call.url()).isEqualTo(ISSUE + "/transitions"));
    }

    @Test
    @DisplayName("github väzba sa routuje podľa gramatiky ref: PUT state + komentár")
    void githubRefRoutesToGithubAdapter() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("smoke-owner/smoke-repo#7")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        String issue = GH_BASE + "/repos/smoke-owner/smoke-repo/issues/7";
        transport.respond(issue, "{\"state\":\"open\",\"title\":\"demo\"}");
        transport.respond(issue + "/comments", "[]");

        assertThat(service.syncDoneItems()).singleElement()
                .satisfies(row -> assertThat(row.outcome()).isEqualTo(Outcome.SYNCED));
        assertThat(transport.writeCalls()).hasSize(2);
        assertThat(transport.writeCalls().get(0).method()).isEqualTo("PUT");
        assertThat(transport.writeCalls().get(0).body()).isEqualTo("{\"state\":\"closed\"}");
    }

    @Test
    @DisplayName("tajomstvo nesedí v URL, v tele ani v reporti — len umelé smoke- hodnoty")
    void noSecretRidesInUrlsBodiesOrReport() {
        when(workItems.findByStatusOrderByCreatedAtDesc("done"))
                .thenReturn(List.of(doneItem("SMOKE-1")));
        when(comments.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(eq(42L), eq("result")))
                .thenReturn(List.of(resultComment()));
        seedJiraTracker("To Do");
        List<ExternalSyncOutcome> outcomes = service.syncDoneItems();

        for (FakeExternalHttpTransport.Call call : transport.calls()) {
            assertThat(call.url()).doesNotContain(JIRA_TOKEN).doesNotContain(GH_TOKEN);
            assertThat(call.body() == null ? "" : call.body())
                    .doesNotContain(JIRA_TOKEN).doesNotContain(GH_TOKEN);
        }
        for (ExternalSyncOutcome row : outcomes) {
            assertThat(String.valueOf(row.detail()))
                    .doesNotContain(JIRA_TOKEN).doesNotContain(GH_TOKEN);
        }
    }
}
