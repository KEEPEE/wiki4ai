package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.WorkItemChangeDTO;
import com.wiki4ai.dto.WorkItemChangeMirrorRequestDTO;
import com.wiki4ai.dto.WorkItemChangeRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.WorkItemChange;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemChangeRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-230 diel 3: servisa zmien — registrácia, stack, zrkadlo, prístup.
 *
 * <h2>Prečo servisa a nie MockMvc</h2>
 * Controller tohto dielu nič nerozhoduje: len preberá teliesko a menuje servisu.
 * Rozhodnutia (404/403, povolené hodnoty, idempotencia, poradie) sú v servise a
 * tá berie {@code username} ako parameter — takže pravidlá prístupu sa dajú
 * testovať bez security vrstvy a bez filterov, a test neskôr nesklame, keď sa
 * autentizácia obmení. HTTP rez pridáva testy, ktoré kontrolujú len to, že
 * Spring existuje.
 *
 * <h2>Upratovanie: vlastné riadky, poriadne od detí k rodičom</h2>
 * Testy zdieľajú jednu menovanú H2 ({@code testdb}), takže čo test vytvorí, musí
 * sám zmazať. Mazať projekt skôr, než jeho povolenia, je presne tá chyba, ktorá
 * v #810 robí flaky zlyhanie — preto natívne {@code DELETE} v poradí
 * changes → work_items → project_actors → project_permissions → projects → users
 * a žiadne {@code deleteAll()} cez celú tabuľu.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("WIKI4AI-230 diel 3: servisa zmien")
class WorkItemChangeServiceTests {

    private static final String OWNER = "w230-owner";
    private static final String STRANGER = "w230-stranger";

    private static final List<Long> CREATED_USERS = Collections.synchronizedList(new ArrayList<>());
    private static final List<Long> CREATED_PROJECTS = Collections.synchronizedList(new ArrayList<>());
    private static final List<Long> CREATED_ITEMS = Collections.synchronizedList(new ArrayList<>());

    @Autowired WorkItemChangeService service;
    @Autowired WorkItemChangeRepository changes;
    @Autowired WorkItemRepository workItems;
    @Autowired ProjectService projectService;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;

    private Long publicProject;
    private Long privateProject;
    private Long itemPublic;
    private Long itemOther;

    @BeforeEach
    void setUp() {
        cleanOwnRows();
        saveUser(OWNER);
        saveUser(STRANGER);
        publicProject = createProject("230 public", "public", OWNER);
        privateProject = createProject("230 private", "private", STRANGER);
        itemPublic = saveItem("230 item public", publicProject);
        itemOther = saveItem("230 item other", privateProject);
    }

    @AfterEach
    void tearDown() {
        cleanOwnRows();
    }

    private void cleanOwnRows() {
        if (!CREATED_ITEMS.isEmpty()) {
            jdbc.update("DELETE FROM work_item_changes WHERE work_item_id IN ("
                    + placeholders(CREATED_ITEMS.size()) + ")", CREATED_ITEMS.toArray());
            // WIKI4AI-230 diel 5: servisa teraz píše work_item_events. work_item_events
            // nemá v testovacej schéme žiadnu reláciu, po ktorej by Hibernate zriadil
            // cascade — mazať work_items bez nich je presne tá FK, ktorú #810 hlási.
            jdbc.update("DELETE FROM work_item_events WHERE work_item_id IN ("
                    + placeholders(CREATED_ITEMS.size()) + ")", CREATED_ITEMS.toArray());
            jdbc.update("DELETE FROM work_items WHERE id IN ("
                    + placeholders(CREATED_ITEMS.size()) + ")", CREATED_ITEMS.toArray());
        }
        if (!CREATED_PROJECTS.isEmpty()) {
            jdbc.update("DELETE FROM project_actors WHERE project_id IN ("
                    + placeholders(CREATED_PROJECTS.size()) + ")", CREATED_PROJECTS.toArray());
            // project_permissions má element-collection project_permission_values
            // s FK na permission_id. Mazať povolenia bez ich hodnôt je presne tá
            // chyba, ktorá robí flaky zlyhanie v #810 — preto najprv hodnoty.
            String in = placeholders(CREATED_PROJECTS.size());
            jdbc.update("DELETE FROM project_permission_values WHERE permission_id IN "
                    + "(SELECT id FROM project_permissions WHERE project_id IN (" + in + "))",
                    CREATED_PROJECTS.toArray());
            jdbc.update("DELETE FROM project_permissions WHERE project_id IN ("
                    + in + ")", CREATED_PROJECTS.toArray());
            jdbc.update("DELETE FROM projects WHERE id IN ("
                    + placeholders(CREATED_PROJECTS.size()) + ")", CREATED_PROJECTS.toArray());
        }
        if (!CREATED_USERS.isEmpty()) {
            jdbc.update("DELETE FROM users WHERE id IN ("
                    + placeholders(CREATED_USERS.size()) + ")", CREATED_USERS.toArray());
        }
        CREATED_ITEMS.clear();
        CREATED_PROJECTS.clear();
        CREATED_USERS.clear();
    }

    private static String placeholders(int n) {
        return String.join(",", Collections.nCopies(n, "?"));
    }

    private void saveUser(String username) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(Role.USER);
        CREATED_USERS.add(users.saveAndFlush(user).getId());
    }

    private Long createProject(String name, String visibility, String owner) {
        Long id = projectService.createProject(ProjectCreateDTO.builder()
                .name(name + " " + System.nanoTime())
                .visibility(visibility)
                .build(), owner).getId();
        CREATED_PROJECTS.add(id);
        return id;
    }

    private Long saveItem(String title, Long projectId) {
        WorkItem w = WorkItem.builder()
                .projectId(projectId)
                .title(title + " " + System.nanoTime())
                .status(WorkItem.STATUS_BACKLOG)
                .priority("medium")
                .build();
        Long id = workItems.saveAndFlush(w).getId();
        CREATED_ITEMS.add(id);
        return id;
    }

    private WorkItemChangeRequestDTO req(String provider, String projectRef, Long iid) {
        return WorkItemChangeRequestDTO.builder()
                .provider(provider).projectRef(projectRef).iid(iid).build();
    }

    // ── Registrácia ───────────────────────────────────────────────

    @Nested
    @DisplayName("registrácia")
    class Registration {

        @Test
        void zaregistrujeZmenuAReturnuje201HodnotyPodlaZmluvy() {
            WorkItemChangeService.Registration r = service.register(
                    itemPublic, req("gitlab", "services/wiki4ai", 4L), OWNER);

            assertThat(r.created()).isTrue();
            WorkItemChangeDTO dto = r.dto();
            assertThat(dto.getProvider()).isEqualTo("gitlab");
            assertThat(dto.getNaturalKey()).isEqualTo("gitlab:services/wiki4ai!4");
            // Cieľová vetva má predvolenú hodnotu, ktorú drží aj migrácia V30 —
            // klient ju nemusí posielať, ale na drôte musí byť vždy nejaka.
            assertThat(dto.getTargetBranch()).isEqualTo(WorkItemChange.DEFAULT_TARGET_BRANCH);
            assertThat(dto.getState()).isEqualTo("opened");
            assertThat(dto.getCiStatus()).isEqualTo("unknown");
            assertThat(dto.getBehindMain()).isZero();
            assertThat(dto.getBlocksChangeIds()).isEmpty();
            // WIKI4AI-221: naivný čas v schéme, UTC dvojník na drôte.
            assertThat(dto.getCreatedAtUtc()).endsWith("Z");
            assertThat(dto.getUpdatedAtUtc()).endsWith("Z");
        }

        @Test
        void druhePostoSIdentitouNieJeKoliziaVraciaTenIstyRiadok() {
            WorkItemChangeService.Registration first = service.register(
                    itemPublic, req("gitlab", "services/wiki4ai", 5L), OWNER);
            WorkItemChangeService.Registration second = service.register(
                    itemPublic, req("gitlab", "services/wiki4ai", 5L), OWNER);

            assertThat(second.created()).isFalse();
            assertThat(second.dto().getId()).isEqualTo(first.dto().getId());
            assertThat(changes.findByProviderAndProjectRefAndIid("gitlab", "services/wiki4ai", 5L))
                    .isPresent();
            assertThat(changes.findByWorkItemIdOrderByIdAsc(itemPublic))
                    .filteredOn(c -> Long.valueOf(5L).equals(c.getIid()))
                    .hasSize(1);
        }

        @Test
        void providerSaNormalizujeNaMalePismeno() {
            WorkItemChangeService.Registration r = service.register(
                    itemPublic, req("GitLab", "services/wiki4ai", 6L), OWNER);
            assertThat(r.dto().getProvider()).isEqualTo("gitlab");
        }

        @Test
        void neznamehoProvideraAMinuteIidOdmietnu400() {
            assertThatThrownBy(() -> service.register(
                    itemPublic, req("bitbucket", "services/wiki4ai", 7L), OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("bitbucket");
            assertThatThrownBy(() -> service.register(
                    itemPublic, req("gitlab", "services/wiki4ai", null), OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("iid");
            assertThatThrownBy(() -> service.register(
                    itemPublic, req("gitlab", "  ", 8L), OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("projectRef");
        }
    }

    // ── Stack ─────────────────────────────────────────────────────

    @Nested
    @DisplayName(" poradie stacku")
    class Stack {

        @Test
        void zavislostSaUloziAParentDostaneBlocksChangeIds() {
            Long head = service.register(itemPublic, req("gitlab", "services/wiki4ai", 10L), OWNER)
                    .dto().getId();
            WorkItemChangeDTO child = service.register(itemPublic,
                    WorkItemChangeRequestDTO.builder()
                            .provider("gitlab").projectRef("services/wiki4ai").iid(11L)
                            .dependsOnChangeId(head)
                            .build(),
                    OWNER).dto();

            assertThat(child.getDependsOnChangeId()).isEqualTo(head);

            List<WorkItemChangeDTO> list = service.list(itemPublic, OWNER);
            WorkItemChangeDTO parent = list.stream()
                    .filter(c -> c.getId().equals(head)).findFirst().orElseThrow();
            assertThat(parent.getBlocksChangeIds()).containsExactly(child.getId());
            // Poradie je podľa id, nie podľa iid: iid je cudzie číslo.
            assertThat(list).extracting(WorkItemChangeDTO::getId).isSorted();
        }

        @Test
        void zavislostNaZmeneInehoWorkItemuJe400() {
            Long foreign = service.register(itemOther, req("gitlab", "services/wiki4ai", 12L), STRANGER)
                    .dto().getId();

            assertThatThrownBy(() -> service.register(itemPublic,
                    WorkItemChangeRequestDTO.builder()
                            .provider("gitlab").projectRef("services/wiki4ai").iid(13L)
                            .dependsOnChangeId(foreign)
                            .build(),
                    OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("inside one work item");
        }

        @Test
        void taIstIdentitaPodInmWorkItemomJe400NiePresunutie() {
            service.register(itemPublic, req("gitlab", "services/wiki4ai", 14L), OWNER);

            assertThatThrownBy(() -> service.register(itemOther,
                    req("gitlab", "services/wiki4ai", 14L), STRANGER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("already registered on work item");
        }
    }

    // ── Udalosti prúdu 'events' (diel 5) ──────────────────────────

    @Nested
    @DisplayName("udalosti prúdu events")
    class Events {

        @Test
        void registráciaPrvýkrátŽiadaReview() {
            service.register(itemPublic, req("gitlab", "services/wiki4ai", 40L), OWNER);

            assertThat(eventKinds(itemPublic)).contains("review_requested");
        }

        @Test
        void druháRegistráciaTistejIdentityNeŽiadaReviewZnova() {
            service.register(itemPublic, req("gitlab", "services/wiki4ai", 41L), OWNER);
            service.register(itemPublic, req("gitlab", "services/wiki4ai", 41L), OWNER);

            // Prúd, ktorý sa plní sám sebou, nie je fronta práce. Re-register nie je
            // nová žiadosť o review, preto je event práve jeden.
            assertThat(eventCount(itemPublic, "review_requested")).isEqualTo(1);
        }

        @Test
        void ciFinishedLenPriPrechodeDoTerminálnehoStavu() {
            Long id = service.register(itemPublic, req("gitlab", "services/wiki4ai", 42L), OWNER)
                    .dto().getId();

            service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().ciStatus("running").build(), OWNER);
            assertThat(eventCount(itemPublic, "ci_finished")).isZero();

            service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().ciStatus("success").build(), OWNER);
            assertThat(eventCount(itemPublic, "ci_finished")).isEqualTo(1);

            // Opakované 'success' je to isté zistenie, nie nová udalosť.
            service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().ciStatus("success").build(), OWNER);
            assertThat(eventCount(itemPublic, "ci_finished")).isEqualTo(1);
        }

        @Test
        void eventMenujeTohoKtoItemDrží() {
            Long assignee = jdbc.queryForObject(
                    "SELECT assignee_actor_id FROM work_items WHERE id = ?",
                    Long.class, itemOther);
            jdbc.update("UPDATE work_items SET assignee_actor_id = ? WHERE id = ?", assignee, itemPublic);

            service.register(itemPublic, req("gitlab", "services/wiki4ai", 43L), OWNER);

            List<Long> named = jdbc.queryForList(
                    "SELECT actor_id FROM work_item_events WHERE work_item_id = ? AND event = ?",
                    Long.class, itemPublic, "review_requested");
            assertThat(named).containsExactly(assignee);
        }

        @Test
        void payloadUdalostiPovieČomuSaToStalo() {
            Long id = service.register(itemPublic, req("gitlab", "services/wiki4ai", 44L), OWNER)
                    .dto().getId();
            service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().ciStatus("failed").build(), OWNER);

            String payload = jdbc.queryForObject(
                    "SELECT payload FROM work_item_events WHERE work_item_id = ? AND event = ?",
                    String.class, itemPublic, "ci_finished");

            // Event bez payloadu povie len 'niečo sa stalo'. Agent potrebuje vedieť,
            // ktorej zmeny sa to týka, inak musí volať list — a prúd je práve preto,
            // aby to volanie nepotreboval.
            assertThat(payload).contains("\"changeId\":" + id)
                    .contains("\"iid\":44")
                    .contains("\"ciStatus\":\"failed\"");
        }
    }

    private List<String> eventKinds(Long itemId) {
        return jdbc.queryForList(
                "SELECT event FROM work_item_events WHERE work_item_id = ? ORDER BY id",
                String.class, itemId);
    }

    private int eventCount(Long itemId, String event) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM work_item_events WHERE work_item_id = ? AND event = ?",
                Integer.class, itemId, event);
        return n == null ? 0 : n;
    }

    // ── Zrkadlo ───────────────────────────────────────────────────

    @Nested
    @DisplayName("zrkadlo")
    class Mirror {

        @Test
        void poslanePolePrepisiNeslaneNechaju() {
            Long id = service.register(itemPublic, req("gitlab", "services/wiki4ai", 20L), OWNER)
                    .dto().getId();

            WorkItemChangeDTO merged = service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().state("merged").build(), OWNER);

            assertThat(merged.getState()).isEqualTo("merged");
            assertThat(merged.getCiStatus()).isEqualTo("unknown");
            assertThat(merged.getHasConflicts()).isFalse();
            assertThat(merged.getBehindMain()).isZero();
        }

        @Test
        void prazdneTelieskoNevymazeNič() {
            Long id = service.register(itemPublic, req("gitlab", "services/wiki4ai", 21L), OWNER)
                    .dto().getId();
            service.mirror(itemPublic, id, WorkItemChangeMirrorRequestDTO.builder()
                    .ciStatus("success").behindMain(3).build(), OWNER);

            WorkItemChangeDTO after = service.mirror(itemPublic, id, null, OWNER);
            assertThat(after.getCiStatus()).isEqualTo("success");
            assertThat(after.getBehindMain()).isEqualTo(3);
        }

        @Test
        void neznyStateAZaporneBehindMainS400() {
            Long id = service.register(itemPublic, req("gitlab", "services/wiki4ai", 22L), OWNER)
                    .dto().getId();

            assertThatThrownBy(() -> service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().state("shipped").build(), OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("shipped");
            assertThatThrownBy(() -> service.mirror(itemPublic, id,
                    WorkItemChangeMirrorRequestDTO.builder().behindMain(-1).build(), OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("behindMain");
        }

        @Test
        void zmenaInehoWorkItemuJe404Nie403() {
            Long foreign = service.register(itemOther, req("gitlab", "services/wiki4ai", 23L), STRANGER)
                    .dto().getId();

            // ADMIN by sa k cudzemu súkromnému itemu dostal, ale 404 na zmene
            // pod cudzím itemom platí aj pre vlastný item: existenciu cudzej
            // zmeny nezjavujeme.
            assertThatThrownBy(() -> service.mirror(itemPublic, foreign,
                    WorkItemChangeMirrorRequestDTO.builder().state("closed").build(), OWNER))
                    .isInstanceOf(EntityNotFoundException.class);
        }
    }

    // ── Prístup ───────────────────────────────────────────────────

    @Nested
    @DisplayName("prístup")
    class Access {

        @Test
        void cudziehoPublicItemuSaNedotkne403() {
            assertThatThrownBy(() -> service.register(itemPublic,
                    req("gitlab", "services/wiki4ai", 30L), STRANGER))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(changes.findByProviderAndProjectRefAndIid("gitlab", "services/wiki4ai", 30L))
                    .isEmpty();
        }

        @Test
        void cudziehoSukromnehoItemuSaNedotkne404() {
            assertThatThrownBy(() -> service.register(itemOther,
                    req("gitlab", "services/wiki4ai", 31L), OWNER))
                    .isInstanceOf(EntityNotFoundException.class);
        }

        @Test
        void cudzimuSukromnemuItemuNacitaZoznam404() {
            assertThatThrownBy(() -> service.list(itemOther, OWNER))
                    .isInstanceOf(EntityNotFoundException.class);
        }
    }
}
