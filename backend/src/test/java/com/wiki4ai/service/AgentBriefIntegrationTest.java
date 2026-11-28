package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.dto.WorkItemRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Document;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.DocumentRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-227: the agent brief composes what already exists.
 *
 * <p>The card's acceptance criterion is not "the endpoint returns markdown" — it is that
 * <b>a rule change shows up in the next call without anyone editing a prompt</b>. That is
 * the whole reason the brief reads documents instead of a copy, and it is the first test
 * below: change the document, call again, the old sentence is gone. A brief that cached or
 * inlined the rules would pass every other test here and still fail the card.
 *
 * <p>The other tests guard the two ways this feature could quietly become useless: a
 * section that silently renders nothing (it must name itself and list candidates), and a
 * decisions registry that grows without bound (it must be capped, or the brief eats the
 * context the agent needs for work).
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("WIKI4AI-227: agent brief")
class AgentBriefIntegrationTest {

    private static final String OWNER = "brief-owner";
    private static final String STRANGER = "brief-stranger";
    private static final String WORKER_HANDLE = "brief-worker";

    @Autowired private AgentBriefService briefService;
    @Autowired private ProjectService projectService;
    @Autowired private WorkItemService workItemService;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private com.wiki4ai.repository.UserRepository userRepository;

    private Long publicProjectId;
    private Long workerActorId;

    @BeforeEach
    void setUp() {
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        workerActorId = saveActor(WORKER_HANDLE, OWNER).getId();
        publicProjectId = createProject("Brief Public", Project.VISIBILITY_PUBLIC, OWNER);
        addProjectActor(publicProjectId, workerActorId, ProjectActor.ROLE_WORKER);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        cleanState();
    }

    private void cleanState() {
        workItemRepository.deleteAll();
        documentRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, STRANGER)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userRepository.findByUsername(ownerUsername).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private Long createProject(String name, String visibility, String owner) {
        ProjectCreateDTO dto = new ProjectCreateDTO();
        dto.setName(name);
        dto.setVisibility(visibility);
        return projectService.createProject(dto, owner).getId();
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
    }

    private Document saveDocument(Long projectId, String title, String slug, String content) {
        Project project = projectRepository.findById(projectId).orElseThrow();
        User owner = userRepository.findByUsername(OWNER).orElseThrow();
        return documentRepository.save(Document.builder()
                .title(title)
                .slug(slug)
                .content(content)
                .project(project)
                .owner(owner)
                .visibility(Document.VISIBILITY_PUBLIC)
                .build());
    }

    private Long saveWorkItem(String title, String status, LocalDateTime leaseExpiresAt) {
        WorkItemRequestDTO dto = WorkItemRequestDTO.builder()
                .projectId(publicProjectId)
                .title(title)
                .build();
        Long id = workItemService.createWorkItem(dto, OWNER).getId();
        WorkItem item = workItemRepository.findById(id).orElseThrow();
        item.setStatus(status);
        item.setAssigneeActorId(workerActorId);
        item.setLeaseExpiresAt(leaseExpiresAt);
        workItemRepository.save(item);
        return id;
    }

    private String brief(String actor) {
        return briefService.brief("brief-public", actor, null, null, null, OWNER);
    }

    // ── the acceptance criterion ────────────────────────────────────────────────

    @Test
    @DisplayName("zmena pravidla v dokumente je vidieť v ďalšom volaní")
    void ruleChangeIsVisibleInTheNextCall() {
        saveDocument(publicProjectId, "Pravidlá projektu", "pravidla",
                "- na produkciu .4 nesiahaš\n- migrácie idú s review");

        String first = brief(WORKER_HANDLE);
        assertThat(first).contains("na produkciu .4 nesiahaš");

        Document rules = documentRepository.findBySlugAndProjectId("pravidla", publicProjectId)
                .orElseThrow();
        rules.setContent("- na produkciu .4 nesiahaš\n- migrácie idú s review od M2");
        documentRepository.save(rules);

        String second = brief(WORKER_HANDLE);
        assertThat(second).contains("review od M2");
        // Stará veta nie je len doplnená — brief neuchováva kópiu, takže neobsahuje ani
        // to, čo pravidlo hovorievalo skôr.
        assertThat(second).doesNotContain("migrácie idú s review\n");
    }

    // ── sections ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("pravidlá aj plán sa nájdu podľa názvu dokumentu")
    void rulesAndPlanAreFoundByTitle() {
        saveDocument(publicProjectId, "Pravidlá projektu", "pravidla", "- nič nemaž");
        saveDocument(publicProjectId, "Plán kampane wiki4ai", "plan-kampane", "- 227 then 218");

        String out = brief(WORKER_HANDLE);

        assertThat(out).contains("## 1. Tvrdé pravidlá a zákazy");
        assertThat(out).contains("- nič nemaž");
        assertThat(out).contains("## 2. Aktuálny plán");
        assertThat(out).contains("- 227 then 218");
        // Nájdené konvenciou je potrebné povedať — inak si čitateľ myslí, že dokument
        // niekto nastavil, a pritom ho len tak nazval.
        assertThat(out).contains("nájdené podľa názvu");
    }

    @Test
    @DisplayName("moje work items majú status, lease v UTC a labely")
    void myWorkItemsShowStatusAndLease() {
        saveWorkItem("WIKI4AI-227 agent brief", WorkItem.STATUS_RUNNING,
                LocalDateTime.of(2026, 11, 21, 23, 5, 0));

        String out = brief(WORKER_HANDLE);

        assertThat(out).contains("## 3. Moje work items a lease");
        assertThat(out).contains("### running (1)");
        assertThat(out).contains("WIKI4AI-227 agent brief");
        // Lease sa uvoľňuje podľa času: bez časového pásma by agent meškal alebo meškal
        // dvakrát.
        assertThat(out).contains("2026-11-21T23:05:00Z");
    }

    @Test
    @DisplayName("bez heru sekcia nie je prázdna, povie čo chýba")
    void sectionThreeSaysWhatIsMissing() {
        String out = brief(null);
        assertThat(out).contains("brief nepozná her");
    }

    @Test
    @DisplayName("chýbajúca sekcia sa prizná a vypíše kandidátov")
    void missingSectionNamesItselfAndListsCandidates() {
        saveDocument(publicProjectId, "Poznámkový blok", "poznamky", "- len poznámky");

        String out = brief(WORKER_HANDLE);

        assertThat(out).contains("_Chýba.");
        assertThat(out).contains("`poznamky`");
        assertThat(out).contains("rules=<slug>");
    }

    @Test
    @DisplayName("register rozhodnutí sa zobrazí od najmladších a je obmedzený")
    void decisionsAreCappedAtTheNewest() {
        StringBuilder registry = new StringBuilder("# Rozhodnutia\n\n");
        for (int i = 1; i <= 14; i++) {
            registry.append("### D-").append(i).append(" · rozhodnutie ").append(i)
                    .append("\n\nzdroj: WI 6 #").append(i).append("\n\n---\n\n");
        }
        saveDocument(publicProjectId, "Rozhodnutia (ADR)", "adr", registry.toString());

        String out = brief(WORKER_HANDLE);

        assertThat(out).contains("### D-14 · rozhodnutie 14");
        assertThat(out).contains("### D-3 · rozhodnutie 3");
        assertThat(out).doesNotContain("### D-2 · rozhodnutie 2");
        assertThat(out).contains("12 najmladších z 14");
    }

    @Test
    @DisplayName("heria projektu sú uvedení s role a s pravidlom, kam patrí otázka")
    void peopleAndTheQuestionProtocol() {
        String out = brief(WORKER_HANDLE);

        assertThat(out).contains("`" + WORKER_HANDLE + "`");
        assertThat(out).contains(ProjectActor.ROLE_WORKER);
        // Kde sa pýtať je súčasť balíka, nie samostatná vedomosť: agent, kto sa naučí
        // napísať poznámku na MR, nikoho neupozorní.
        assertThat(out).contains("handoff");
        assertThat(out).contains("to_handle");
    }

    // ── wrong input is wrong input ──────────────────────────────────────────────

    @Test
    @DisplayName("pomenovaný dokument, kto nie je v projekte, je 400")
    void unknownRulesSlugIsRefused() {
        assertThatThrownBy(() -> briefService.brief("brief-public", WORKER_HANDLE,
                "neexistuje", null, null, OWNER))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("neexistuje");
    }

    @Test
    @DisplayName("neznámy handle heru je 400, nie prázdny výsledok")
    void unknownActorHandleIsRefused() {
        assertThatThrownBy(() -> briefService.brief("brief-public", "nikto-taký",
                null, null, null, OWNER))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("nikto-taký");
    }

    @Test
    @DisplayName("súkromný projekt cudzieho volateľa sa nedá ani načítať na brief")
    void privateProjectIsNotReachable() {
        Long privateId = createProject("Brief Private", Project.VISIBILITY_PRIVATE, STRANGER);
        Project project = projectRepository.findById(privateId).orElseThrow();

        assertThatThrownBy(() -> briefService.brief(project.getSlug(), WORKER_HANDLE,
                null, null, null, OWNER))
                .isInstanceOf(jakarta.persistence.EntityNotFoundException.class);
    }
}
