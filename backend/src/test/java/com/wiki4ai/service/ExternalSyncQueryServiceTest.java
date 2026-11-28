package com.wiki4ai.service;

import com.wiki4ai.dto.ExternalDriftEntryDTO;
import com.wiki4ai.dto.ExternalMappingEntryDTO;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.live.ExternalAdapterProperties;
import com.wiki4ai.external.live.ExternalAdapterRegistry;
import com.wiki4ai.external.live.ExternalHttpTransport;
import com.wiki4ai.external.live.FakeExternalHttpTransport;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectExternalStatusMapping;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WIKI4AI-231 MR2: the read surface over a fake transport and stubbed
 * repositories. The assertion the card cares about most lives here: mapping
 * is PER PROJECT — two projects with different mappings for the same wiki
 * state answer differently and never contaminate each other.
 */
@DisplayName("WIKI4AI-231 MR2: mapovanie a drift per projekt (bez siete)")
class ExternalSyncQueryServiceTest {

    private static final String BASE = "https://smoke.tracker.invalid";
    private static final String FAKE_TOKEN = "smoke-jira-token-7731";

    private WorkItemRepository workItems;
    private ProjectExternalStatusMappingRepository mappings;
    private ProjectRepository projects;
    private UserRepository users;
    private FakeExternalHttpTransport transport;
    private ExternalSyncQueryService service;

    @BeforeEach
    void wire() {
        workItems = mock(WorkItemRepository.class);
        mappings = mock(ProjectExternalStatusMappingRepository.class);
        projects = mock(ProjectRepository.class);
        users = mock(UserRepository.class);
        transport = new FakeExternalHttpTransport();
        ExternalAdapterProperties props = new ExternalAdapterProperties(
                BASE, FAKE_TOKEN, "", BASE, "smoke-gh-token-4402");
        ExternalAdapterRegistry registry =
                new ExternalAdapterRegistry(transport, props, mappings);
        // WIKI4AI-141: the visibility gate now asks EffectiveAdmin whether the
        // credential may carry an ADMIN role. With no SecurityContext in a unit test the
        // real helper reports a human credential, which keeps these fixtures behaving
        // exactly as before.
        service = new ExternalSyncQueryService(workItems, mappings, registry, projects, users,
                new EffectiveAdmin(users));

        // Generic stub first, specific ones after — Mockito lets the later,
        // more specific stub win; the reverse order would shadow 7L.
        when(projects.findById(anyLong())).thenReturn(Optional.empty());
        when(projects.findById(7L)).thenReturn(
                Optional.of(Project.builder().id(7L).visibility(Project.VISIBILITY_PUBLIC).build()));
    }

    private static ProjectExternalStatusMapping row(Long projectId, String wiki, String external) {
        return ProjectExternalStatusMapping.builder()
                .projectId(projectId).source(ExternalSource.JIRA.key())
                .wikiStatus(wiki).externalStatus(external).build();
    }

    private static WorkItem item(Long id, String ref, String status) {
        return WorkItem.builder().id(id).projectId(7L).externalRef(ref).status(status).build();
    }

    @Test
    @DisplayName("dva projekty, dve mapovania: ten istý externý stav odpovie rôzne")
    void mappingIsPerProject() {
        when(mappings.findByProjectIdAndSourceOrderByWikiStatusAsc(7L, "jira"))
                .thenReturn(List.of(row(7L, "running", "Rozpracované")));
        when(mappings.findByProjectIdAndSourceOrderByWikiStatusAsc(8L, "jira"))
                .thenReturn(List.of(row(8L, "running", "In Progress")));
        Project project8 = Project.builder().id(8L).visibility(Project.VISIBILITY_PUBLIC).build();
        when(projects.findById(8L)).thenReturn(Optional.of(project8));
        when(workItems.findByProjectIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(List.of(item(1L, "SMOKE-1", "running")));
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-1",
                "{\"fields\":{\"status\":{\"name\":\"In Progress\"},\"summary\":\"demo\"}}");

        List<ExternalDriftEntryDTO> projectSeven = service.drift(7L, "jira", "anonymous");
        List<ExternalDriftEntryDTO> projectEight = service.drift(8L, "jira", "anonymous");

        assertThat(projectSeven).singleElement()
                .satisfies(e -> assertThat(e.outcome()).isEqualTo("UNKNOWN_EXTERNAL_STATUS"));
        assertThat(projectEight).singleElement()
                .satisfies(e -> assertThat(e.outcome()).isEqualTo("IN_SYNC"));
    }

    @Test
    @DisplayName("drift: kazdý viazaný item má riadok — UNMAPPABLE_REF, ISSUE_NOT_FOUND, TRACKER_ERROR explicitne")
    void everyBoundItemYieldsOneExplicitRow() {
        when(mappings.findByProjectIdAndSourceOrderByWikiStatusAsc(7L, "jira"))
                .thenReturn(List.of(row(7L, "backlog", "To Do"), row(7L, "done", "Hotovo")));
        when(workItems.findByProjectIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(
                item(1L, "not a ref", "done"),
                item(2L, "SMOKE-999", "done"),
                item(3L, "SMOKE-500", "done"),
                item(4L, "SMOKE-1", "done"),
                item(5L, null, "done")));
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-999", null);
        transport.failWith(BASE + "/rest/api/3/issue/SMOKE-500", 401);
        transport.respond(BASE + "/rest/api/3/issue/SMOKE-1",
                "{\"fields\":{\"status\":{\"name\":\"To Do\"},\"summary\":\"demo\"}}");

        List<ExternalDriftEntryDTO> entries = service.drift(7L, "jira", "anonymous");

        assertThat(entries).hasSize(4); // the unbound item has no tracker fact to report
        assertThat(entries).extracting(ExternalDriftEntryDTO::outcome)
                .containsExactly("UNMAPPABLE_REF", "ISSUE_NOT_FOUND", "TRACKER_ERROR", "DRIFT");
        assertThat(entries.get(0).detail()).contains("not a ref");
        assertThat(entries.get(3).externalRaw()).isEqualTo("To Do");
        assertThat(entries.toString()).doesNotContain(FAKE_TOKEN);
    }

    @Test
    @DisplayName("nezadaný adaptér = explicitná chyba, nie prázdny zoznam")
    void unconfiguredAdapterIsExplicit() {
        ExternalAdapterProperties empty =
                new ExternalAdapterProperties("", "", "", "", "");
        ExternalSyncQueryService unconfigured = new ExternalSyncQueryService(
                workItems, mappings,
                new ExternalAdapterRegistry((ExternalHttpTransport) (url, headers) -> null,
                        empty, mappings),
                projects, users, new EffectiveAdmin(users));
        assertThatThrownBy(() -> unconfigured.drift(7L, "jira", "anonymous"))
                .hasMessageContaining("adapter is configured")
                .hasMessageContaining("wiki4ai.external.jira");
    }

    @Test
    @DisplayName("mapovanie sa číta per projekt a voliteľný source")
    void mappingsReadPerProject() {
        when(mappings.findByProjectIdOrderBySourceAscWikiStatusAsc(7L))
                .thenReturn(List.of(row(7L, "done", "Hotovo")));
        assertThat(service.mappings(7L, null, "anonymous"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.source()).isEqualTo("jira");
                    assertThat(e.wikiStatus()).isEqualTo("done");
                    assertThat(e.externalStatus()).isEqualTo("Hotovo");
                });
    }

    @Test
    @DisplayName("súkromný projekt cudzieho volajúceho je 404, adaptér sa vôbec nevolá")
    void privateProjectIsFourOhFour() {
        Project privateProject = Project.builder().id(9L)
                .visibility(Project.VISIBILITY_PRIVATE).build();
        when(projects.findById(9L)).thenReturn(Optional.of(privateProject));
        assertThatThrownBy(() -> service.mappings(9L, null, "anonymous"))
                .isInstanceOf(EntityNotFoundException.class);
        assertThatThrownBy(() -> service.drift(9L, "jira", "anonymous"))
                .isInstanceOf(EntityNotFoundException.class);
    }

    @Test
    @DisplayName("neznámy source je explicitná chyba")
    void unknownSourceIsExplicit() {
        assertThatThrownBy(() -> service.drift(7L, "trello", "anonymous"))
                .hasMessageContaining("unknown external source 'trello'");
    }

    @Test
    @DisplayName("neexistujúci projekt je 404")
    void unknownProjectIsFourOhFour() {
        assertThatThrownBy(() -> service.mappings(424242L, "jira", "anonymous"))
                .isInstanceOf(EntityNotFoundException.class);
    }
}
