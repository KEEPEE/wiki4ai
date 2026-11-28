package com.wiki4ai.service;

import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ProjectActorAssignDTO;
import com.wiki4ai.dto.ProjectActorDTO;
import com.wiki4ai.dto.ProjectActorUpdateAliasDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Assigning role aliases (WIKI4AI-228, D-97) through the service door.
 * <p>
 * The test that matters most here is {@code aliasNeverChangesCapabilities}: an
 * alias is a name, and the whole point of D-97's wording ("additive aliases onto
 * the existing ceiling") is that naming somebody director does not make them able
 * to write. If a later refactor makes {@code hasAtLeast} consult the alias, that
 * test goes red and the reviewer learns about it from the test name.
 * <p>
 * The 409 for a duplicate alias is enforced in Java, not only by the partial
 * unique index of V31: the H2 schema is generated from entities, so the index
 * does not exist in a test run and the service is the only thing standing between
 * two directors in one project.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
@DisplayName("ProjectActorService — aliasy rolí (WIKI4AI-228)")
class ProjectActorAliasServiceTest {

    private static final String ADMIN = "alias_admin";
    private static final String ALICE = "alias_alice";
    private static final String OUTSIDER = "alias_outsider";

    @Autowired private ProjectActorService projectActorService;
    @Autowired private ActorService actorService;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectEscalationPolicyRepository escalationPolicyRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;

    private User adminUser;
    private User alice;
    private User outsider;

    @BeforeEach
    void setUp() {
        // The H2 "testdb" is shared across contexts, so state from other tests
        // (and from earlier tests here) has to go. The policy row references the
        // project, so it is cleared before the projects.
        escalationPolicyRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectRepository.deleteAll();
        actorRepository.deleteAll();
        for (String name : List.of(ADMIN, ALICE, OUTSIDER)) {
            userRepository.findByUsername(name).ifPresent(userRepository::delete);
        }
        adminUser = saveUser(ADMIN, Role.ADMIN);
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

    private Project publicProjectOwnedByAlice() {
        Project project = new Project();
        project.setName("Alias project " + System.nanoTime());
        project.setVisibility(Project.VISIBILITY_PUBLIC);
        project.setOwner(alice);
        return projectRepository.save(project);
    }

    private ActorDTO createActor(String username) {
        return actorService.createActor(
                ActorCreateDTO.builder().handle("alias-agent-" + System.nanoTime()).build(),
                username);
    }

    /** Assign an actor to the project with a role, as the project owner. */
    private ProjectActorDTO assign(Project project, ActorDTO actor, String role) {
        return projectActorService.assignActor(project.getId(),
                ProjectActorAssignDTO.builder().actorId(actor.getId()).role(role).build(), ALICE);
    }

    private ProjectActorDTO assignAlias(Project project, Long actorId, String alias) {
        return projectActorService.assignRoleAlias(project.getId(), actorId,
                ProjectActorUpdateAliasDTO.builder().roleAlias(alias).build(), ALICE);
    }

    @Nested
    @DisplayName("priradenie aliasu")
    class Assign {

        @Test
        @DisplayName("alias sa priradí vedľa role, rola ostáva nedotknutá")
        void aliasSitsAlongsideTheRole() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            ProjectActorDTO withAlias = assignAlias(project, actor.getId(), "DIRECTOR ");

            assertThat(withAlias.getRoleAlias()).isEqualTo(ProjectActor.ALIAS_DIRECTOR);
            assertThat(withAlias.getRole())
                    .as("D-97: nothing is renamed or rewritten — the role stays as it was")
                    .isEqualTo(ProjectActor.ROLE_VIEWER);
            assertThat(projectActorRepository
                    .findByProjectIdAndActorId(project.getId(), actor.getId())
                    .orElseThrow().getRoleAlias()).isEqualTo(ProjectActor.ALIAS_DIRECTOR);
        }

        @Test
        @DisplayName("každý zo šiestich aliasov sa dá priradiť")
        void everyAliasIsAssignable() {
            Project project = publicProjectOwnedByAlice();
            for (String alias : ProjectActor.ALIASES) {
                ActorDTO actor = createActor(ALICE);
                assign(project, actor, ProjectActor.ROLE_VIEWER);
                assertThat(assignAlias(project, actor.getId(), alias).getRoleAlias())
                        .as("alias %s must be assignable", alias).isEqualTo(alias);
            }
        }

        @Test
        @DisplayName("null alias vymaže — presun aliasu sa bez toho nedá urobiť")
        void nullClearsAlias() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);
            assignAlias(project, actor.getId(), ProjectActor.ALIAS_REVIEWER);

            ProjectActorDTO cleared = assignAlias(project, actor.getId(), null);

            assertThat(cleared.getRoleAlias()).isNull();
            assertThat(projectActorRepository
                    .findByProjectIdAndActorId(project.getId(), actor.getId())
                    .orElseThrow().getRoleAlias()).isNull();
        }

        @Test
        @DisplayName("ten istý alias priradený známu actorovi druhýkrát nie je konflikt")
        void reassigningTheSameAliasIsIdempotent() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);
            assignAlias(project, actor.getId(), ProjectActor.ALIAS_MANAGER);

            assertThat(assignAlias(project, actor.getId(), ProjectActor.ALIAS_MANAGER)
                    .getRoleAlias()).isEqualTo(ProjectActor.ALIAS_MANAGER);
        }
    }

    @Nested
    @DisplayName("odmietnuté vstupy")
    class Refusals {

        @Test
        @DisplayName("neznámy alias je 400 a hláška vymenuje všetkých šesť")
        void unknownAliasIs400AndListsTheVocabulary() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            assertThatThrownBy(() -> assignAlias(project, actor.getId(), "ceo"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("ceo")
                    .satisfies(error -> {
                        for (String alias : ProjectActor.ALIASES) {
                            assertThat(error.getMessage())
                                    .as("the caller is an agent acting on this sentence, "
                                            + "so it must name every allowed alias")
                                    .contains(alias);
                        }
                    });

            assertThat(projectActorRepository
                    .findByProjectIdAndActorId(project.getId(), actor.getId())
                    .orElseThrow().getRoleAlias())
                    .as("a rejected write must leave nothing behind")
                    .isNull();
        }

        @Test
        @DisplayName("druhý actor s tým istým aliasom je 409 a hláška menuje držiteľa")
        void duplicateAliasInProjectIs409NamingTheHolder() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO first = createActor(ALICE);
            ActorDTO second = createActor(ALICE);
            assign(project, first, ProjectActor.ROLE_VIEWER);
            assign(project, second, ProjectActor.ROLE_VIEWER);
            assignAlias(project, first.getId(), ProjectActor.ALIAS_DIRECTOR);

            assertThatThrownBy(() -> assignAlias(project, second.getId(), ProjectActor.ALIAS_DIRECTOR))
                    .as("V31 enforces this with a partial unique index that H2 never sees, "
                            + "so the service is the only guard in a test run")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(String.valueOf(first.getId()))
                    .hasMessageContaining(ProjectActor.ALIAS_DIRECTOR);

            assertThat(projectActorRepository
                    .findByProjectIdAndRoleAlias(project.getId(), ProjectActor.ALIAS_DIRECTOR)
                    .orElseThrow().getActorId())
                    .as("the refused write must not steal the alias")
                    .isEqualTo(first.getId());
        }

        @Test
        @DisplayName("zdravujúci sa volajúci bez adminskej roly je 403")
        void nonAdminCannotAssignAlias() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            assertThatThrownBy(() -> projectActorService.assignRoleAlias(project.getId(),
                    actor.getId(),
                    ProjectActorUpdateAliasDTO.builder().roleAlias(ProjectActor.ALIAS_DIRECTOR).build(),
                    OUTSIDER))
                    .isInstanceOf(AccessDeniedException.class);
        }

        @Test
        @DisplayName("actor, ktorý v projekte nie je, je 404")
        void unassignedActorIs404() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO stranger = createActor(ALICE);

            assertThatThrownBy(() -> assignAlias(project, stranger.getId(), ProjectActor.ALIAS_WORKER))
                    .isInstanceOf(EntityNotFoundException.class);
        }
    }

    @Nested
    @DisplayName("alias nie je schopnosť")
    class Capabilities {

        @Test
        @DisplayName("pomenovať directora nemení, čo smie písať")
        void aliasNeverChangesCapabilities() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            boolean before = projectActorService.hasAtLeast(
                    project.getId(), actor.getId(), ProjectActor.ROLE_WORKER);

            assignAlias(project, actor.getId(), ProjectActor.ALIAS_DIRECTOR);

            assertThat(before).isFalse();
            assertThat(projectActorService.hasAtLeast(
                    project.getId(), actor.getId(), ProjectActor.ROLE_WORKER))
                    .as("naming somebody director must not grant write access; a capability "
                            + "changes only through an explicit role write")
                    .isFalse();
            assertThat(projectActorService.hasAtLeast(
                    project.getId(), actor.getId(), ProjectActor.ROLE_ADMIN))
                    .as("the alias must not reach the ceiling it is named after either")
                    .isFalse();
            assertThat(projectActorService.getRole(project.getId(), actor.getId()))
                    .isEqualTo(ProjectActor.ROLE_VIEWER);
        }
    }

    @Nested
    @DisplayName("zrkadlo v politike")
    class DirectorMirror {

        @Test
        @DisplayName("alias director zapíše zrkadlo a zrušenie aliasu ho zmaže")
        void mirrorFollowsTheAlias() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            assignAlias(project, actor.getId(), ProjectActor.ALIAS_DIRECTOR);

            assertThat(escalationPolicyRepository.findById(project.getId()))
                    .as("the policy row is created by the same call, in the same transaction")
                    .isPresent()
                    .get()
                    .satisfies(policy -> {
                        assertThat(policy.getDirectorActorId()).isEqualTo(actor.getId());
                        assertThat(policy.getReservedCategories())
                                .as("the mirror must not invent categories")
                                .isEqualTo(ProjectEscalationPolicy.EMPTY_CATEGORIES);
                    });

            assignAlias(project, actor.getId(), null);

            assertThat(escalationPolicyRepository.findById(project.getId()).orElseThrow()
                    .getDirectorActorId())
                    .as("an alias that is gone must not leave a director behind")
                    .isNull();
        }

        @Test
        @DisplayName("iný alias zrkadlo nedotvorí a neprepíše")
        void otherAliasLeavesMirrorAlone() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO actor = createActor(ALICE);
            assign(project, actor, ProjectActor.ROLE_VIEWER);

            assignAlias(project, actor.getId(), ProjectActor.ALIAS_OBSERVER);

            assertThat(escalationPolicyRepository.findById(project.getId()))
                    .as("only the director alias has a mirror")
                    .isEmpty();
        }

        @Test
        @DisplayName("zrkadlo neprezije, keď alias prevezme iný actor po vymazaní")
        void mirrorMovesWithTheAlias() {
            Project project = publicProjectOwnedByAlice();
            ActorDTO first = createActor(ALICE);
            ActorDTO second = createActor(ALICE);
            assign(project, first, ProjectActor.ROLE_VIEWER);
            assign(project, second, ProjectActor.ROLE_VIEWER);
            assignAlias(project, first.getId(), ProjectActor.ALIAS_DIRECTOR);
            assignAlias(project, first.getId(), null);

            assignAlias(project, second.getId(), ProjectActor.ALIAS_DIRECTOR);

            assertThat(escalationPolicyRepository.findById(project.getId()).orElseThrow()
                    .getDirectorActorId()).isEqualTo(second.getId());
            assertThat(projectActorRepository
                    .findByProjectIdAndRoleAlias(project.getId(), ProjectActor.ALIAS_DIRECTOR)
                    .orElseThrow().getActorId()).isEqualTo(second.getId());
        }
    }
}
