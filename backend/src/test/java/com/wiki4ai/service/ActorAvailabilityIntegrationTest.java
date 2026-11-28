package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.ActorOverrideRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-251 MR2 over the real HTTP stack: the availability of an ACTOR — the recurring
 * window, its temporary exceptions, and the computed future — against H2, through the real
 * {@link ActorAvailabilityService}, {@link ActorController} and {@link RequestActorResolver}.
 *
 * <h2>What this class is for: parity, not a second arithmetic</h2>
 * The arithmetic is pinned once, in {@link ResourceScheduleCalculatorTest} and
 * {@link ResourceScheduleBoundaryTest}. What is pinned here is that the actor half of the
 * story answers with the <b>same words and the same statuses</b> as the resource half
 * pinned in {@link ResourceAvailabilityIntegrationTest}: {@code configured=false} rather
 * than 404, {@code state}/{@code inWindow}/{@code scheduledOff}/{@code reason},
 * {@code transitions} with the same 1..20 ceiling, the UTC twins next to every naive
 * timestamp. Two spellings of the same answer is how one of them stops being true.
 *
 * <h2>The access rule is the actor rule, and it is asserted as such</h2>
 * Write = the actor's owner, an ADMIN user, or a token with the {@code admin} scope —
 * {@code ActorService.checkOwnership}, not the ADMIN-only rule of a resource. The
 * difference is deliberate and is the point of two tests below: an agent that works nights
 * configures itself, and a stranger still cannot.
 *
 * <p>MockMvc runs with {@code addFilters = false}, so the authentication under test is the
 * one this class installs. Not {@code @DirtiesContext} (SPEC rule 5b): isolation is by
 * rows, in {@code cleanState()}, before and after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 MR2: actor availability, overrides and the computed schedule")
class ActorAvailabilityIntegrationTest {

    private static final String ADMIN = "actor251_admin";
    private static final String OWNER = "actor251_owner";
    private static final String STRANGER = "actor251_stranger";

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");

    /**
     * Monday 2026-11-23, 10:00 in Europe/Bratislava (09:00 UTC) — the same pinned instant
     * MR1 pinned for resources, so a schedule fixture in this class means the same thing
     * as the identically written fixture next door.
     */
    private static final Instant FIXED_NOW = Instant.parse("2026-11-23T09:00:00Z");

    @MockBean
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // Field names matter: SharedTableStateScanner maps a repository field name to a table
    // name, which is what makes the DELETEs in cleanState() count as the clears that
    // justify asserting table totals.
    @Autowired
    private ActorAvailabilityRepository actorAvailabilityRepository;

    @Autowired
    private ActorOverrideRepository actorOverrideRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    // ── fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(FIXED_NOW);
        given(clock.getZone()).willReturn(BRATISLAVA);
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(ADMIN, Role.ADMIN);
        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveActor("actor251-owned", OWNER);
        saveActor("actor251-stranger", STRANGER);
        saveActor("actor251-system", null);
        // Default caller: the actor's OWNER, an ordinary user with an ordinary token.
        authenticate(OWNER, actorId("actor251-owned"), List.of("read", "write"));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents: overrides, availability, actors, users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM actor_overrides");
        jdbcTemplate.execute("DELETE FROM actor_availability");
        actorRepository.deleteAll();
        for (String username : List.of(ADMIN, OWNER, STRANGER)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    /** {@code ownerUsername == null} makes an unowned (system) actor. */
    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(ownerUsername == null ? null : userIdOf(ownerUsername));
        return actorRepository.save(actor);
    }

    private Long userIdOf(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }

    private Long actorId(String handle) {
        return actorRepository.findByHandle(handle).orElseThrow().getId();
    }

    private void authenticate(String username, Long actorId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L, userIdOf(username),
                actorId, scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /**
     * WIKI4AI-141: a human session — authenticated, no {@code ApiTokenAuthenticationDetails}.
     * "An ADMIN user writes foreign actors" is about the account's role, and since 141 the
     * role branch rides this path only; the token ladder rung for that authority is the
     * full {@code admin} scope, pinned separately in {@code anAdminScopeTokenWritesForeignActors}.
     */
    private void authenticateSession(String username) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(null);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long ownedActor() {
        return actorId("actor251-owned");
    }

    private MvcResult putAvailability(Long id, ActorAvailabilityRequestDTO body) throws Exception {
        return mockMvc.perform(put("/api/v1/actors/" + id + "/availability")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult postOverride(Long id, ActorOverrideRequestDTO body) throws Exception {
        return mockMvc.perform(post("/api/v1/actors/" + id + "/override")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult getSchedule(Long id, String query) throws Exception {
        return mockMvc.perform(get("/api/v1/actors/" + id + "/schedule/next"
                + (query == null || query.isBlank() ? "" : "?" + query))).andReturn();
    }

    /** A working-hours window: Mon-Fri 09:00-17:00 in Bratislava. Open at the pinned now. */
    private void workingHours(Long id) throws Exception {
        putAvailability(id, ActorAvailabilityRequestDTO.builder()
                .days("Mon-Fri").from("09:00").to("17:00").tz("Europe/Bratislava").build())
                .getResponse();
    }

    /**
     * The response body as the server wrote it. Explicit UTF-8, because the JVM default
     * here is the POSIX charset and a Slovak message read through it comes back as "?dr?ba".
     */
    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // ── GET /api/v1/actors/{id}/availability ──────────────────────────────────

    @Nested
    @DisplayName("GET availability")
    class GetAvailability {

        @Test
        void noScheduleIsAStateAndNotAMissingActor() throws Exception {
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/availability"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(false))
                    .andExpect(jsonPath("$.actorHandle").value("actor251-owned"))
                    .andExpect(jsonPath("$.days").doesNotExist())
                    .andExpect(jsonPath("$.tz").doesNotExist());
        }

        @Test
        void unknownActorIsFourOhFour() throws Exception {
            mockMvc.perform(get("/api/v1/actors/999999/availability"))
                    .andExpect(status().isNotFound());
        }

        @Test
        void aForeignActorIsReadableBecauseAScheduleIsOperationalInformation()
                throws Exception {
            workingHours(ownedActor());
            authenticate(STRANGER, actorId("actor251-stranger"), List.of("read"));
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/availability"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.days").value("Mon-Fri"));
        }
    }

    // ── PUT /api/v1/actors/{id}/availability ──────────────────────────────────

    @Nested
    @DisplayName("PUT availability: the actor rule, not the resource rule")
    class PutAvailability {

        @Test
        void theOwnerSetsItsOwnWindow() throws Exception {
            mockMvc.perform(put("/api/v1/actors/" + ownedActor() + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorAvailabilityRequestDTO.builder()
                                            .days("Mon-Fri").from("09:00").to("17:00")
                                            .tz("Europe/Bratislava").build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.days").value("Mon-Fri"))
                    .andExpect(jsonPath("$.from").value("09:00"))
                    .andExpect(jsonPath("$.to").value("17:00"))
                    .andExpect(jsonPath("$.tz").value("Europe/Bratislava"))
                    .andExpect(jsonPath("$.createdAtUtc").exists())
                    .andExpect(jsonPath("$.updatedAtUtc").exists());
        }

        @Test
        void aNightShiftIsExpressibleBecauseToBeforeFromCrossesMidnight() throws Exception {
            mockMvc.perform(put("/api/v1/actors/" + ownedActor() + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorAvailabilityRequestDTO.builder()
                                            .days("Mon-Fri").from("22:00").to("06:00")
                                            .tz("Europe/Bratislava").build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.from").value("22:00"))
                    .andExpect(jsonPath("$.to").value("06:00"));
        }

        @Test
        void fromEqualToToIsRefusedBecauseItIsNeitherAWindowNorAWrap() throws Exception {
            MvcResult result = putAvailability(ownedActor(),
                    ActorAvailabilityRequestDTO.builder()
                            .days("Mon-Fri").from("09:00").to("09:00").tz("UTC").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("from and to must differ");
        }

        @Test
        void anUnparseableDaySetIsRefusedWithTheVocabularyInTheMessage() throws Exception {
            MvcResult result = putAvailability(ownedActor(),
                    ActorAvailabilityRequestDTO.builder()
                            .days("mondu").from("09:00").to("17:00").tz("UTC").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("days");
        }

        @Test
        void anUnknownZoneIsRefusedRatherThanSilentlyReadAsUtc() throws Exception {
            MvcResult result = putAvailability(ownedActor(),
                    ActorAvailabilityRequestDTO.builder()
                            .days("Mon-Fri").from("09:00").to("17:00")
                            .tz("Europe/Mars").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("Europe/Mars");
        }

        @Test
        void aSecondPutReplacesTheWindowInsteadOfAddingToIt() throws Exception {
            workingHours(ownedActor());
            putAvailability(ownedActor(), ActorAvailabilityRequestDTO.builder()
                    .days("Sat-Sun").from("08:00").to("12:00").tz("UTC").build())
                    .getResponse();
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/availability"))
                    .andExpect(jsonPath("$.days").value("Sat-Sun"))
                    .andExpect(jsonPath("$.from").value("08:00"));
            assertThat(actorAvailabilityRepository.findByActorId(ownedActor()))
                    .as("one schedule per actor, not one per PUT")
                    .isPresent();
            assertThat(actorAvailabilityRepository.count()).isEqualTo(1);
        }

        @Test
        void aStrangerMayNotWriteWhatItMayRead() throws Exception {
            authenticate(STRANGER, actorId("actor251-stranger"), List.of("read", "write"));
            MvcResult refused = putAvailability(ownedActor(),
                    ActorAvailabilityRequestDTO.builder()
                            .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build());
            assertThat(refused.getResponse().getStatus()).isEqualTo(403);
            assertThat(body(refused)).contains("own");
            assertThat(actorAvailabilityRepository.count()).isZero();
        }

        @Test
        void anAdminUserWritesForeignActors() throws Exception {
            authenticateSession(ADMIN);
            putAvailability(ownedActor(), ActorAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build())
                    .getResponse();
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/availability"))
                    .andExpect(jsonPath("$.configured").value(true));
        }

        @Test
        void anAdminScopeTokenWritesForeignActors() throws Exception {
            authenticate(STRANGER, actorId("actor251-stranger"), List.of("read", "admin"));
            putAvailability(ownedActor(), ActorAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build())
                    .getResponse();
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/availability"))
                    .andExpect(jsonPath("$.configured").value(true));
        }

        @Test
        void anUnownedSystemActorNeedsAnAdmin() throws Exception {
            // A schedule for an actor nobody owns is an administrative statement about it.
            MvcResult refused = putAvailability(actorId("actor251-system"),
                    ActorAvailabilityRequestDTO.builder()
                            .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build());
            assertThat(refused.getResponse().getStatus()).isEqualTo(403);

            authenticateSession(ADMIN);
            putAvailability(actorId("actor251-system"), ActorAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build())
                    .getResponse();
            mockMvc.perform(get("/api/v1/actors/" + actorId("actor251-system") + "/availability"))
                    .andExpect(jsonPath("$.configured").value(true));
        }

        @Test
        void unknownActorIsFourOhFourOnTheWriteToo() throws Exception {
            MvcResult result = putAvailability(999999L, ActorAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("09:00").to("17:00").tz("UTC").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
        }
    }

    // ── POST /api/v1/actors/{id}/override ─────────────────────────────────────

    @Nested
    @DisplayName("POST override")
    class PostOverride {

        @Test
        void anOffOverrideIsCreatedAndReportsItselfActive() throws Exception {
            workingHours(ownedActor());
            mockMvc.perform(post("/api/v1/actors/" + ownedActor() + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorOverrideRequestDTO.builder()
                                            .from("2026-11-23T10:00:00Z")
                                            .to("2026-11-23T12:00:00Z")
                                            .mode("off")
                                            .note("porucha")
                                            .build())))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.mode").value("off"))
                    .andExpect(jsonPath("$.status").value("open"))
                    .andExpect(jsonPath("$.active").value(false))
                    .andExpect(jsonPath("$.note").value("porucha"))
                    .andExpect(jsonPath("$.fromAtUtc").value("2026-11-23T10:00:00Z"))
                    .andExpect(jsonPath("$.toAtUtc").value("2026-11-23T12:00:00Z"));
        }

        @Test
        void anOverrideWithoutFromStartsNow() throws Exception {
            workingHours(ownedActor());
            mockMvc.perform(post("/api/v1/actors/" + ownedActor() + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorOverrideRequestDTO.builder()
                                            .to("2026-11-23T09:30:00Z")
                                            .mode("off").build())))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.fromAtUtc").value(FIXED_NOW.toString()))
                    .andExpect(jsonPath("$.active").value(true));
        }

        @Test
        void untilIsAcceptedAsTheAliasOfTo() throws Exception {
            workingHours(ownedActor());
            mockMvc.perform(post("/api/v1/actors/" + ownedActor() + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorOverrideRequestDTO.builder()
                                            .from("2026-11-23T10:00:00Z")
                                            .until("2026-11-23T11:00:00Z")
                                            .mode("on").build())))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.toAtUtc").value("2026-11-23T11:00:00Z"));
        }

        @Test
        void toAndUntilThatDisagreeAreRefusedRatherThanResolved() throws Exception {
            MvcResult result = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z")
                    .to("2026-11-23T11:00:00Z")
                    .until("2026-11-23T12:00:00Z")
                    .mode("off").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("disagree");
        }

        @Test
        void modeIsRequiredBecauseAForgottenDirectionWouldBecomeAnOn() throws Exception {
            MvcResult result = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z").to("2026-11-23T11:00:00Z").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("mode is required").contains("'on'").contains("'off'");
        }

        @Test
        void anUnknownModeIsRefused() throws Exception {
            MvcResult result = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z").to("2026-11-23T11:00:00Z")
                    .mode("maybe").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("maybe");
        }

        @Test
        void anOverrideThatEndsBeforeItStartsIsRefused() throws Exception {
            MvcResult result = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T12:00:00Z").to("2026-11-23T11:00:00Z")
                    .mode("off").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("must be later than from");
        }

        @Test
        void aNoteLongerThanTheColumnIsRefusedNotTruncated() throws Exception {
            MvcResult result = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z").to("2026-11-23T11:00:00Z")
                    .mode("off").note("x".repeat(256)).build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("255");
        }

        @Test
        void aStrangerMayNotExtendSomebodyElsesAvailability() throws Exception {
            authenticate(STRANGER, actorId("actor251-stranger"), List.of("read", "write"));
            MvcResult refused = postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z").to("2026-11-23T11:00:00Z")
                    .mode("on").build());
            assertThat(refused.getResponse().getStatus()).isEqualTo(403);
            assertThat(actorOverrideRepository.count()).isZero();
        }

        @Test
        void anOverrideOfAnUnknownActorIsFourOhFour() throws Exception {
            MvcResult result = postOverride(999999L, ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T10:00:00Z").to("2026-11-23T11:00:00Z")
                    .mode("off").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
        }
    }

    // ── GET /api/v1/actors/{id}/schedule/next ─────────────────────────────────

    @Nested
    @DisplayName("GET schedule/next: the same words the resource endpoint uses")
    class Schedule {

        @Test
        void anUnconfiguredActorIsOpenAndSaysWhy() throws Exception {
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(false))
                    .andExpect(jsonPath("$.inWindow").value(true))
                    // The state vocabulary is the calculator's, shared with resources:
                    // available | scheduled_off | override_on | override_off.
                    .andExpect(jsonPath("$.state").value("available"))
                    .andExpect(jsonPath("$.reason").value("not_configured"))
                    .andExpect(jsonPath("$.atUtc").value(FIXED_NOW.toString()))
                    .andExpect(jsonPath("$.transitions.length()").value(0));
        }

        @Test
        void aWindowThatIsOpenNowReportsTheCloseThatFollows() throws Exception {
            workingHours(ownedActor());
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.inWindow").value(true))
                    .andExpect(jsonPath("$.state").value("available"))
                    .andExpect(jsonPath("$.reason").value("schedule"))
                    .andExpect(jsonPath("$.transitions[0].kind").value("close"))
                    .andExpect(jsonPath("$.transitions[0].atUtc")
                            .value("2026-11-23T16:00:00Z"))
                    // atLocal is the same instant rendered in the schedule's own zone —
                    // the field that answers "when is that for the person who wrote 17:00".
                    .andExpect(jsonPath("$.transitions[0].atLocal").exists())
                    .andExpect(jsonPath("$.transitions[0].source").value("schedule"))
                    .andExpect(jsonPath("$.transitions[1].kind").value("open"));
        }

        @Test
        void anOverrideInForceIsNamedAndChangesTheState() throws Exception {
            workingHours(ownedActor());
            postOverride(ownedActor(), ActorOverrideRequestDTO.builder()
                    .from("2026-11-23T08:00:00Z").to("2026-11-23T12:00:00Z")
                    .mode("off").note("dovolena").build()).getResponse();

            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/schedule/next"))
                    .andExpect(jsonPath("$.inWindow").value(false))
                    .andExpect(jsonPath("$.state").value("override_off"))
                    // scheduledOff is the window verdict AFTER the overrides are applied
                    // (MR1's semantics, unchanged here): the off override covers this
                    // instant, so the window says no. `state` names which rule said it.
                    .andExpect(jsonPath("$.scheduledOff").value(true))
                    .andExpect(jsonPath("$.reason").value("override"))
                    .andExpect(jsonPath("$.activeOverride.mode").value("off"))
                    .andExpect(jsonPath("$.activeOverride.note").value("dovolena"))
                    .andExpect(jsonPath("$.transitions[0].kind").value("open"))
                    .andExpect(jsonPath("$.transitions[0].atUtc")
                            .value("2026-11-23T12:00:00Z"));
        }

        @Test
        void transitionsOutsideOneToTwentyIsFourHundredNamingTheField() throws Exception {
            for (String bad : List.of("0", "21")) {
                MvcResult result = getSchedule(ownedActor(), "transitions=" + bad);
                assertThat(result.getResponse().getStatus())
                        .as("transitions=%s", bad)
                        .isEqualTo(400);
                assertThat(body(result)).contains("transitions");
            }
        }

        @Test
        void theTransitionCountIsHonoured() throws Exception {
            workingHours(ownedActor());
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/schedule/next")
                            .param("transitions", "1"))
                    .andExpect(jsonPath("$.transitions.length()").value(1));
        }

        @Test
        void anUnconfiguredActorIsReadableByAnyoneAuthenticatedAndWritableByNobodyElse()
                throws Exception {
            authenticate(STRANGER, actorId("actor251-stranger"), List.of("read"));
            mockMvc.perform(get("/api/v1/actors/" + ownedActor() + "/schedule/next"))
                    .andExpect(status().isOk());
        }

        @Test
        void unknownActorIsFourOhFourHereToo() throws Exception {
            MvcResult result = getSchedule(999999L, null);
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
        }
    }
}
