package com.wiki4ai.service;

import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ProjectActorAssignDTO;
import com.wiki4ai.dto.ProjectActorUpdateAliasDTO;
import com.wiki4ai.dto.ProjectEscalationPolicyDTO;
import com.wiki4ai.dto.ProjectEscalationPolicyUpdateDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The escalation policy as project data (WIKI4AI-228, D-97).
 * <p>
 * Two claims carry this story and both are tested here rather than asserted in
 * a description:
 * <ol>
 *   <li>the policy is editable through the API (categories and mandate), which is
 *       what makes it data instead of agent code;</li>
 *   <li>the director is <b>not</b> editable through it — the alias names the
 *       director, and where the alias and the policy's mirror disagree the alias
 *       wins.</li>
 * </ol>
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("ProjectEscalationPolicyService (WIKI4AI-228)")
class ProjectEscalationPolicyServiceTest {

    private static final String ALICE = "pol_alice";
    private static final String OUTSIDER = "pol_outsider";

    @Autowired private ProjectEscalationPolicyService policyService;
    @Autowired private ProjectActorService projectActorService;
    @Autowired private ActorService actorService;
    @Autowired private ProjectEscalationPolicyRepository policyRepository;
    @Autowired private ProjectPermissionRepository permissionRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;

    private User alice;
    private User outsider;

    @BeforeEach
    void setUp() {
        policyRepository.deleteAll();
        projectActorRepository.deleteAll();
        // project_permissions visí na projects FK-čkou bez ON DELETE CASCADE: Hibernate ho
        // pri deleteAll() nezmazne, lebo ide o samostatnú entitu s Long stĺpcom. Bez tohto
        // riadku trieda prežije sama, ale v poradí full-suite narazí na zvyšné riadky
        // iných tried a padne na referenčnej integrite — teda nie je flaky, je neúplná.
        permissionRepository.deleteAll();
        projectRepository.deleteAll();
        actorRepository.deleteAll();
        for (String name : List.of(ALICE, OUTSIDER)) {
            userRepository.findByUsername(name).ifPresent(userRepository::delete);
        }
        alice = saveUser(ALICE, Role.USER);
        outsider = saveUser(OUTSIDER, Role.USER);
    }

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private Project publicProject() {
        Project project = new Project();
        project.setName("Policy project " + System.nanoTime());
        project.setVisibility(Project.VISIBILITY_PUBLIC);
        project.setOwner(alice);
        return projectRepository.save(project);
    }

    private Project privateProjectOwnedByOutsider() {
        Project project = new Project();
        project.setName("Private policy " + System.nanoTime());
        project.setVisibility(Project.VISIBILITY_PRIVATE);
        project.setOwner(outsider);
        return projectRepository.save(project);
    }

    private ActorDTO createActor() {
        return actorService.createActor(
                ActorCreateDTO.builder().handle("pol-agent-" + System.nanoTime()).build(), ALICE);
    }

    private void assignViewer(Project project, ActorDTO actor) {
        projectActorService.assignActor(project.getId(),
                ProjectActorAssignDTO.builder().actorId(actor.getId())
                        .role(ProjectActor.ROLE_VIEWER).build(), ALICE);
    }

    private void assignAlias(Project project, Long actorId, String alias) {
        projectActorService.assignRoleAlias(project.getId(), actorId,
                ProjectActorUpdateAliasDTO.builder().roleAlias(alias).build(), ALICE);
    }

    @Nested
    @DisplayName("čítanie")
    class Reading {

        @Test
        @DisplayName("projekt bez riadka číta výchozie hodnoty a GET nič nevytvorí")
        void readWithoutRowReturnsDefaultsAndWritesNothing() {
            Project project = publicProject();

            ProjectEscalationPolicyDTO policy = policyService.getPolicy(project.getId(), ALICE);

            assertThat(policy.getProjectId()).isEqualTo(project.getId());
            assertThat(policy.getReservedCategories()).isEmpty();
            assertThat(policy.getMandate()).isNull();
            assertThat(policy.getDirectorActorId()).isNull();
            assertThat(policyRepository.findById(project.getId()))
                    .as("a GET must not create a row — otherwise reading a project "
                            + "silently changes what a later deploy has to migrate")
                    .isEmpty();
        }

        @Test
        @DisplayName("cudzí súkromný projekt je 404, nie 403")
        void someoneElsesPrivateProjectIs404() {
            Project hidden = privateProjectOwnedByOutsider();

            assertThatThrownBy(() -> policyService.getPolicy(hidden.getId(), ALICE))
                    .isInstanceOf(jakarta.persistence.EntityNotFoundException.class);
        }
    }

    @Nested
    @DisplayName("zápis — politika je dáta, nie kód")
    class Writing {

        @Test
        @DisplayName("kategórie aj mandát sa prenesú cez API a čítajú sa späť")
        void categoriesAndMandateRoundTrip() {
            Project project = publicProject();

            ProjectEscalationPolicyDTO updated = policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money", "dedicated-machine-install"))
                            .mandate("Rozhoduje za ownera do 500 EUR.")
                            .build(), ALICE);

            assertThat(updated.getReservedCategories())
                    .containsExactly("money", "dedicated-machine-install");
            assertThat(updated.getMandate()).isEqualTo("Rozhoduje za ownera do 500 EUR.");
            assertThat(updated.getUpdatedAt())
                    .as("@PrePersist/@PreUpdate stamp the row; the API has to report it")
                    .isNotNull();

            assertThat(policyService.getPolicy(project.getId(), ALICE).getReservedCategories())
                    .containsExactly("money", "dedicated-machine-install");
        }

        @Test
        @DisplayName("prázdny zoznam kategórie zmaže, null pole sa nedotkne")
        void emptyListClearsAndNullLeavesAlone() {
            Project project = publicProject();
            policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money"))
                            .mandate("mandát")
                            .build(), ALICE);

            ProjectEscalationPolicyDTO after = policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of())
                            .build(), ALICE);

            assertThat(after.getReservedCategories()).isEmpty();
            assertThat(after.getMandate())
                    .as("PATCH: a field that was not sent must keep its value")
                    .isEqualTo("mandát");
        }

        @Test
        @DisplayName("medzera v mandáte ho zmaže, príliš dlhý mandát je 400 s medzou vo vete")
        void mandateIsBounded() {
            Project project = publicProject();
            policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder().mandate("mandát").build(), ALICE);

            assertThat(policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder().mandate("   ").build(), ALICE)
                    .getMandate()).isNull();

            String tooLong = IntStream.range(0, ProjectEscalationPolicyService.MANDATE_MAX_CHARS + 1)
                    .mapToObj(i -> "x").collect(Collectors.joining());
            assertThatThrownBy(() -> policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder().mandate(tooLong).build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining(String.valueOf(ProjectEscalationPolicyService.MANDATE_MAX_CHARS));
        }

        @Test
        @DisplayName("prázdna, duplicitná a príliš dlhá kategória sú 400 a nič nenechajú za sebou")
        void invalidCategoriesAre400() {
            Project project = publicProject();
            policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money")).build(), ALICE);

            assertThatThrownBy(() -> policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money", "  ")).build(), ALICE))
                    .isInstanceOf(BadRequestException.class);
            assertThatThrownBy(() -> policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money", "money")).build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Duplicate");
            assertThatThrownBy(() -> policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("x".repeat(65))).build(), ALICE))
                    .isInstanceOf(BadRequestException.class);

            assertThat(policyService.getPolicy(project.getId(), ALICE).getReservedCategories())
                    .as("odmietnutý zápis nesmie nič nechať za sebou")
                    .containsExactly("money");
        }

        @Test
        @DisplayName("volajúci bez adminskej roly politiku nemení")
        void nonAdminCannotUpdate() {
            Project project = publicProject();

            assertThatThrownBy(() -> policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money")).build(), OUTSIDER))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("zmena kategórií nesiahne na zrkadlo directora")
        void editingPolicyDoesNotMoveTheDirector() {
            Project project = publicProject();
            ActorDTO director = createActor();
            assignViewer(project, director);
            assignAlias(project, director.getId(), ProjectActor.ALIAS_DIRECTOR);

            policyService.updatePolicy(project.getId(),
                    ProjectEscalationPolicyUpdateDTO.builder()
                            .reservedCategories(List.of("money", "hard-rule-change")).build(), ALICE);

            assertThat(policyRepository.findById(project.getId()).orElseThrow().getDirectorActorId())
                    .isEqualTo(director.getId());
        }
    }

    @Nested
    @DisplayName("riaditeľa menuje alias, nie politika")
    class DirectorPrecedence {

        @Test
        @DisplayName("politika hlási držiteľa aliasu, ktorého jej volajúci nemôže nastaviť")
        void directorComesFromTheAlias() {
            Project project = publicProject();
            ActorDTO actor = createActor();
            assignViewer(project, actor);

            assertThat(policyService.resolveDirector(project.getId())).isNull();

            assignAlias(project, actor.getId(), ProjectActor.ALIAS_DIRECTOR);

            assertThat(policyService.resolveDirector(project.getId())).isEqualTo(actor.getId());
            assertThat(policyService.getPolicy(project.getId(), ALICE).getDirectorActorId())
                    .as("the API reports the same answer the router uses")
                    .isEqualTo(actor.getId());
        }

        @Test
        @DisplayName("keď sa alias a zrkadlo nezhodujú, odpovedá alias")
        void aliasWinsOverAStaleMirror() {
            Project project = publicProject();
            ActorDTO stale = createActor();
            ActorDTO current = createActor();
            assignViewer(project, stale);
            assignViewer(project, current);
            assignAlias(project, current.getId(), ProjectActor.ALIAS_DIRECTOR);

            // Rozpor vytvorím priamo v DB, lebo servisná dvere ho vytvoriť nedokážu —
            // presne preto, že alias je zdroj pravdy.
            ProjectEscalationPolicy policy = policyRepository.findById(project.getId()).orElseThrow();
            policy.setDirectorActorId(stale.getId());
            policyRepository.saveAndFlush(policy);

            assertThat(policyService.resolveDirector(project.getId()))
                    .as("a stale mirror can neither appoint nor unseat a director")
                    .isEqualTo(current.getId());
            assertThat(policyService.getPolicy(project.getId(), ALICE).getDirectorActorId())
                    .isEqualTo(current.getId());
        }

        @Test
        @DisplayName("bez aliasu odpovedá zrkadlo — nemenné pravidlo, nie náhoda")
        void mirrorAnswersWhenNoAliasHoldsIt() {
            Project project = publicProject();
            policyRepository.saveAndFlush(ProjectEscalationPolicy.builder()
                    .projectId(project.getId())
                    .directorActorId(4242L)
                    .build());

            assertThat(policyService.resolveDirector(project.getId()))
                    .as("the fallback is stated so that a reviewer can disagree with it")
                    .isEqualTo(4242L);
        }

        @Test
        @DisplayName("iný alias riaditeľa neurčí")
        void otherAliasNamesNoDirector() {
            Project project = publicProject();
            ActorDTO actor = createActor();
            assignViewer(project, actor);
            assignAlias(project, actor.getId(), ProjectActor.ALIAS_MANAGER);

            assertThat(policyService.resolveDirector(project.getId())).isNull();
        }
    }
}
