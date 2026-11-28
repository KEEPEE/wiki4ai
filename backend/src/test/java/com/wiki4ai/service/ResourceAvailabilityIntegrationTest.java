package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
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
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-251 MR1 over the real HTTP stack: the four endpoints, the real
 * {@link ResourceAvailabilityService}, the real {@link ResourceController} and the real
 * {@link RequestActorResolver}, against H2.
 *
 * <p>MockMvc runs with {@code addFilters = false}, so the authentication under test is the
 * one this class installs — the same shape {@code JwtAuthenticationFilter} produces for a
 * {@code w4a_} token. The arithmetic itself is pinned in
 * {@link ResourceScheduleCalculatorTest}; what is pinned here is the contract around it:
 * statuses, the access rule, the loud 400s, and that the JSON carries the UTC twins.
 *
 * <p>Not {@code @DirtiesContext} (SPEC rule 5b): the schema of the whole suite lives in one
 * shared in-memory database, so isolation is by rows, in {@code cleanState()}, before and
 * after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 MR1: availability, overrides and the computed schedule")
class ResourceAvailabilityIntegrationTest {

    private static final String ADMIN = "avail251_admin";
    private static final String USER = "avail251_user";

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");

    /**
     * Monday 2026-11-23, 10:00 in Europe/Bratislava (09:00 UTC).
     *
     * <p>Every schedule assertion in this class is made at this instant, through the
     * {@code Clock} bean the service reads, because the hour the suite happens to run at
     * is not a fact about the API. The suite has already been bitten by that: a fixture
     * that opened a window "for the rest of today" and closed it an hour later went red
     * when the runner started at 23:01 — the override then began after the window had shut,
     * so the effective state never changed. A Monday morning is also a day with no DST
     * changeover in this zone, so the arithmetic below has one answer.
     */
    private static final Instant FIXED_NOW = Instant.parse("2026-11-23T09:00:00Z");

    /** The clock the service is given; the fixtures use the same instant, so both agree. */
    @MockBean
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ResourceRepository resourceRepository;

    // Field names matter here: SharedTableStateScanner maps a repository field name to a
    // table name, which is what makes `DELETE FROM resource_availability` in cleanState()
    // count as the clear that justifies asserting a table total. A shorter name such as
    // `availabilityRepository` would map to `availability`, match nothing, and the guard
    // would call these assertions order-dependent. Renaming to match the table is the
    // fix; deleting the assertions is not.
    @Autowired
    private ResourceAvailabilityRepository resourceAvailabilityRepository;

    @Autowired
    private ResourceOverrideRepository resourceOverrideRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    // ── fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        // One stubbed bean replaces the clock the whole service reads. Nothing in this
        // class calls Instant.now() or ZonedDateTime.now(): the fixtures and the service
        // are pinned to the same instant, so an assertion about "now" means the same
        // thing at 03:00 and at 23:01.
        given(clock.instant()).willReturn(FIXED_NOW);
        given(clock.getZone()).willReturn(BRATISLAVA);
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(ADMIN, Role.ADMIN);
        saveUser(USER, Role.USER);
        saveActor("avail251-admin-agent", ADMIN);
        saveActor("avail251-user-agent", USER);
        // Default caller: an ADMIN user with an ordinary token — allowed to write.
        // WIKI4AI-141: writing no longer rides the account's ADMIN role; the caller
        // carries the family's own rung, 'admin:resources'.
        authenticate(ADMIN, actorId("avail251-admin-agent"),
                List.of("read", "write", "admin:resources"));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents: overrides and availability rows, then resources, then actors, then users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM resource_overrides");
        jdbcTemplate.execute("DELETE FROM resource_availability");
        jdbcTemplate.execute("DELETE FROM reservations");
        jdbcTemplate.execute("DELETE FROM resources");
        actorRepository.deleteAll();
        for (String username : List.of(ADMIN, USER)) {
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

    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(userIdOf(ownerUsername));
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

    private String createResource(String key) throws Exception {
        mockMvc.perform(post("/api/v1/resources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                .key(key)
                                .name("Resource " + key)
                                .capacity(2)
                                .build())))
                .andExpect(status().isCreated());
        return key;
    }

    private MvcResult putAvailability(String key, ResourceAvailabilityRequestDTO body)
            throws Exception {
        return mockMvc.perform(put("/api/v1/resources/" + key + "/availability")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult postOverride(String key, ResourceOverrideRequestDTO body) throws Exception {
        return mockMvc.perform(post("/api/v1/resources/" + key + "/override")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult getSchedule(String key, String query) throws Exception {
        String path = "/api/v1/resources/" + key + "/schedule/next"
                + (query == null || query.isBlank() ? "" : "?" + query);
        return mockMvc.perform(get(path)).andReturn();
    }

    /**
     * A schedule that is open at the pinned instant: every day, from midnight to one
     * second before the next. A whole 24 hours cannot be written ({@code from == to} is
     * refused, and {@code to < from} means a window that crosses midnight), so the fixture
     * leaves a one-second hole and says so rather than pretending the window is the day.
     */
    private void alwaysOpen(String key) throws Exception {
        putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                .days("Mon-Sun").from("00:00").to("23:59:59").tz("UTC").build())
                .getResponse();
    }

    /**
     * A schedule that is closed at the pinned instant: the window belongs to the day
     * before the pinned Monday, so Monday has no window at all — and the one-minute span
     * it does have cannot contain an instant that is Monday.
     *
     * <p>It reads the pinned clock rather than a literal {@code "Sun"} on purpose: the
     * fixture says "the day before the day under test", which stays true if the pinned
     * instant is ever moved, whereas a hardcoded weekday would quietly stop being
     * yesterday and the test would start asserting the opposite of what it claims.
     */
    private void closedNow(String key) throws Exception {
        java.time.LocalDate yesterday =
                ZonedDateTime.ofInstant(FIXED_NOW, BRATISLAVA).toLocalDate().minusDays(1);
        putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                .days(yesterday.getDayOfWeek().toString())
                .from("00:00").to("00:01").tz("Europe/Bratislava").build())
                .getResponse();
    }

    /** The pinned now, rendered in {@code zone} — the only "now" this class uses. */
    private ZonedDateTime now(ZoneId zone) {
        return ZonedDateTime.ofInstant(FIXED_NOW, zone);
    }

    /**
     * The response body as the server wrote it. Explicit UTF-8, because the JVM default
     * here is the POSIX charset and a Slovak note read through it comes back as "?dr?ba"
     * — a test failure about an encoding, not about the API.
     */
    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // ── GET availability ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("GET /api/v1/resources/{key}/availability")
    class GetAvailability {

        @Test
        void noScheduleIsAStateAndNotAMissingResource() throws Exception {
            String key = createResource("avail-none");
            mockMvc.perform(get("/api/v1/resources/" + key + "/availability"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(false))
                    .andExpect(jsonPath("$.resourceKey").value(key))
                    .andExpect(jsonPath("$.days").doesNotExist())
                    .andExpect(jsonPath("$.tz").doesNotExist());
        }

        @Test
        void unknownKeyIs404ForAvailabilityAndForSchedule() throws Exception {
            mockMvc.perform(get("/api/v1/resources/avail-missing/availability"))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/api/v1/resources/avail-missing/schedule/next"))
                    .andExpect(status().isNotFound());
        }

        @Test
        void aConfiguredScheduleComesBackWithItsUtcTwins() throws Exception {
            String key = createResource("avail-read");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30")
                    .tz("Europe/Bratislava").build())
                    .getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/availability"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.days").value("Mon-Fri"))
                    .andExpect(jsonPath("$.from").value("07:00"))
                    .andExpect(jsonPath("$.to").value("21:30"))
                    .andExpect(jsonPath("$.tz").value("Europe/Bratislava"))
                    // WIKI4AI-221: every TIMESTAMP field is rendered with its UTC twin.
                    .andExpect(jsonPath("$.createdAtUtc").exists())
                    .andExpect(jsonPath("$.updatedAtUtc").exists());
        }
    }

    // ── PUT availability ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("PUT /api/v1/resources/{key}/availability")
    class PutAvailability {

        @Test
        void anAdminSetsTheWindow() throws Exception {
            String key = createResource("avail-set");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30")
                    .tz("Europe/Bratislava").build())
                    .getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/availability"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.days").value("Mon-Fri"))
                    .andExpect(jsonPath("$.tz").value("Europe/Bratislava"));
            assertThat(resourceAvailabilityRepository.findByResourceId(
                            resourceRepository.findByKey(key).orElseThrow().getId()))
                    .get()
                    .satisfies(row -> {
                        assertThat(row.getFromTime()).isEqualTo(LocalTime.of(7, 0));
                        assertThat(row.getToTime()).isEqualTo(LocalTime.of(21, 30));
                    });
        }

        @Test
        void aSecondPutReplacesTheWindowInsteadOfAddingASecondOne() throws Exception {
            String key = createResource("avail-replace");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build()).getResponse();
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Sat,Sun").from("09:00").to("12:00").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/availability"))
                    .andExpect(jsonPath("$.days").value("Sat,Sun"))
                    .andExpect(jsonPath("$.from").value("09:00"));
            assertThat(resourceOverrideRepository.count()).isZero();
            assertThat(resourceAvailabilityRepository.count()).isEqualTo(1);
        }

        @Test
        void aWindowCrossingMidnightIsAcceptedAsWritten() throws Exception {
            String key = createResource("avail-night");
            mockMvc.perform(put("/api/v1/resources/" + key + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceAvailabilityRequestDTO.builder()
                                            .days("Mon-Fri").from("22:00").to("06:00")
                                            .build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.from").value("22:00"))
                    .andExpect(jsonPath("$.to").value("06:00"));
        }

        @Test
        void aPlainUserCannotWriteTheSchedule() throws Exception {
            String key = createResource("avail-forbidden");
            authenticate(USER, actorId("avail251-user-agent"), List.of("read", "write"));
            assertThat(putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build())
                    .getResponse().getStatus()).isEqualTo(403);
            assertThat(resourceAvailabilityRepository.count()).isZero();
        }

        @Test
        void anAdminScopeTokenCanWriteTheScheduleWithoutBeingAnAdminUser() throws Exception {
            String key = createResource("avail-token");
            authenticate(USER, actorId("avail251-user-agent"), List.of("read", "write", "admin"));
            assertThat(putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build())
                    .getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void theSameCallerGets403FromTheLedgerAndFromTheSchedule() throws Exception {
            // The access rule is stated in two services; it has to answer the same way in
            // both, or the rule has quietly become two rules.
            String key = createResource("avail-parity");
            authenticate(USER, actorId("avail251-user-agent"), List.of("read"));
            int ledger = mockMvc.perform(put("/api/v1/resources/" + key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(key).name("x").capacity(9).build())))
                    .andReturn().getResponse().getStatus();
            int schedule = putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build())
                    .getResponse().getStatus();
            assertThat(ledger).isEqualTo(403);
            assertThat(schedule).isEqualTo(403);
        }

        @Test
        void anUnknownDayIsA400ThatNamesTheTokenAndTheField() throws Exception {
            String key = createResource("avail-badday");
            MvcResult result = putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Xyz").from("07:00").to("21:30").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("'Xyz' is not a day name");
            mockMvc.perform(put("/api/v1/resources/" + key + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceAvailabilityRequestDTO.builder()
                                            .days("Mon-Xyz").from("07:00").to("21:30").build())))
                    .andExpect(jsonPath("$.fieldErrors[?(@.field == 'days')]").exists());
        }

        @Test
        void aMalformedTimeIsA400AboutThatTime() throws Exception {
            String key = createResource("avail-badtime");
            MvcResult result = putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("7am").to("21:30").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("from '7am' is not a time of day");
        }

        @Test
        void anUnknownZoneIsA400AndNeverSilentlyBecomesTheServerZone() throws Exception {
            String key = createResource("avail-badtz");
            MvcResult result = putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").tz("Mars/Phobos").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("Mars/Phobos").contains("not a valid time zone id");
            assertThat(resourceAvailabilityRepository.count()).isZero();
        }

        @Test
        void fromEqualToToIsRefused() throws Exception {
            String key = createResource("avail-equal");
            MvcResult result = putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("07:00").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("from and to must differ");
        }

        @Test
        void writingTheScheduleOfAnUnknownResourceIs404() throws Exception {
            assertThat(putAvailability("avail-nope", ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build())
                    .getResponse().getStatus()).isEqualTo(404);
        }
    }

    // ── POST override ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("POST /api/v1/resources/{key}/override")
    class PostOverride {

        @Test
        void anOnOverrideIsCreatedWithItsWindowAndNote() throws Exception {
            String key = createResource("ovr-on");
            MvcResult created = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from("2099-01-05T09:00:00Z").to("2099-01-05T14:00:00Z")
                    .mode("on").note("dnes do 23:00").build());
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk());
            assertThat(body(created)).contains("2099-01-05T09:00:00").contains("dnes do 23:00");
            assertThat(resourceOverrideRepository.count()).isEqualTo(1);
        }

        @Test
        void untilIsTheSameFieldAsTo() throws Exception {
            String key = createResource("ovr-until");
            assertThat(postOverride(key, ResourceOverrideRequestDTO.builder()
                    .until("2099-01-05T14:00:00Z").mode("on").build())
                    .getResponse().getStatus()).isEqualTo(201);
        }

        @Test
        void toAndUntilWithDifferentValuesIsA400RatherThanAPrecedence() throws Exception {
            String key = createResource("ovr-both");
            MvcResult result = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").until("2099-01-05T18:00:00Z")
                    .mode("on").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("to and until are the same field");
            assertThat(resourceOverrideRepository.count()).isZero();
        }

        @Test
        void anOverrideWithoutAnEndIsRefused() throws Exception {
            String key = createResource("ovr-noend");
            MvcResult result = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from("2099-01-05T09:00:00Z").mode("on").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("needs an end");
        }

        @Test
        void anOverrideEndingBeforeItStartsIsRefused() throws Exception {
            String key = createResource("ovr-backwards");
            MvcResult result = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from("2099-01-05T14:00:00Z").to("2099-01-05T09:00:00Z")
                    .mode("on").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("to must be later than from");
        }

        // ── mode: the direction of the exception, and it has to be said ───────

        @Test
        void anOffOverrideIsTheMaintenanceSpelling() throws Exception {
            String key = createResource("ovr-off");
            MvcResult created = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from("2099-01-05T09:00:00Z").to("2099-01-05T14:00:00Z")
                    .mode("off").note("údržba").build());
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            // mode is the direction; status is the row's activity. Two fields, because
            // they are two facts — and MR1 has no operation that closes a row, so a new
            // exception is born 'open' whichever direction it states.
            assertThat(body(created)).contains("\"mode\":\"off\"")
                    .contains("\"status\":\"open\"");
        }

        @Test
        void aMissingModeIsA400ThatSaysThereIsNoDefault() throws Exception {
            // The one field with no default, precisely because guessing it is the wrong
            // answer in the direction that matters: an omitted mode read as 'on' turns a
            // forgotten maintenance window into an announcement that the resource is up.
            String key = createResource("ovr-nomode");
            MvcResult result = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("mode is required")
                    .contains("'on'").contains("'off'");
            assertThat(resourceOverrideRepository.count()).isZero();
        }

        @Test
        void anUnknownModeIsA400ThatListsTheTwoThatExist() throws Exception {
            String key = createResource("ovr-badmode");
            MvcResult result = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").mode("paused").build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("'paused' is not an override mode")
                    .contains("'on'").contains("'off'");
            assertThat(resourceOverrideRepository.count()).isZero();
        }

        @Test
        void theDirectionIsCaseInsensitiveAndStoredCanonical() throws Exception {
            String key = createResource("ovr-modecase");
            MvcResult created = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").mode("OFF").build());
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            assertThat(body(created)).contains("\"mode\":\"off\"");
        }

        @Test
        void aNaiveTimeIsReadInTheResourcesZoneAndStoredAsUtc() throws Exception {
            String key = createResource("ovr-naive");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30")
                    .tz("Europe/Bratislava").build()).getResponse();
            MvcResult created = postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from("2099-01-05T09:00:00").to("2099-01-05T14:00:00")
                    .mode("on").build());
            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            // 09:00 in Bratislava in January is CET, +01:00 → 08:00 UTC. The stored value
            // is the instant, and the caller can see which instant their wall clock meant.
            assertThat(body(created)).contains("2099-01-05T08:00:00").contains("2099-01-05T13:00:00");
        }

        @Test
        void aPlainUserCannotAddAnOverride() throws Exception {
            String key = createResource("ovr-forbidden");
            authenticate(USER, actorId("avail251-user-agent"), List.of("read", "write"));
            assertThat(postOverride(key, ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").mode("on").build())
                    .getResponse().getStatus()).isEqualTo(403);
            assertThat(resourceOverrideRepository.count()).isZero();
        }

        @Test
        void anOverrideForAnUnknownResourceIs404() throws Exception {
            assertThat(postOverride("ovr-nope", ResourceOverrideRequestDTO.builder()
                    .to("2099-01-05T14:00:00Z").mode("on").build())
                    .getResponse().getStatus()).isEqualTo(404);
        }
    }

    // ── GET schedule ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("GET /api/v1/resources/{key}/schedule/next")
    class Schedule {

        @Test
        void insideTheWindowTheAnswerIsAvailableAndNotScheduledOff() throws Exception {
            String key = createResource("sch-open");
            alwaysOpen(key);
            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("available"))
                    .andExpect(jsonPath("$.inWindow").value(true))
                    .andExpect(jsonPath("$.scheduledOff").value(false))
                    .andExpect(jsonPath("$.reason").value("schedule"))
                    .andExpect(jsonPath("$.atUtc").exists())
                    .andExpect(jsonPath("$.transitions").isArray());
        }

        @Test
        void theAnswerIsComputedAtThePinnedInstantNotAtTheRunnersClock() throws Exception {
            // The point of injecting a Clock: this assertion has one answer no matter when
            // the suite runs. It is the guard against the class going back to
            // Instant.now() — an endpoint whose `at` changes on every run cannot be tested
            // for anything about the future, which is all this endpoint reports.
            String key = createResource("sch-pinned");
            alwaysOpen(key);
            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.atUtc").value("2026-11-23T09:00:00Z"))
                    .andExpect(jsonPath("$.at").value("2026-11-23T09:00:00"));
        }

        @Test
        void outsideTheWindowTheAnswerIsScheduledOffAndNeverOffline() throws Exception {
            String key = createResource("sch-off");
            closedNow(key);
            MvcResult result = getSchedule(key, null);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            String json = body(result);
            assertThat(json).contains("\"state\":\"scheduled_off\"")
                    .contains("\"scheduledOff\":true")
                    .contains("\"reason\":\"schedule\"");
            // The word this API never uses. `offline` would claim a measurement; MR1
            // measures nothing, and MR2's adapter is what could ever make that claim.
            assertThat(json).doesNotContain("offline");
            // The old window vocabulary is gone, not merely shadowed: a consumer that
            // branches on `state` reads the card's four words and nothing else.
            assertThat(json).doesNotContain("in_window").doesNotContain("out_of_window");
        }

        @Test
        void aDisabledResourceStillReportsItsScheduleVerdict() throws Exception {
            // `enabled` is the admin's ledger switch and a third, unrelated fact. The
            // schedule verdict does not read it, and neither of the two is called offline.
            String key = createResource("sch-disabled");
            closedNow(key);
            Resource resource = resourceRepository.findByKey(key).orElseThrow();
            resource.setEnabled(false);
            resourceRepository.save(resource);

            String json = body(getSchedule(key, null));
            assertThat(json).contains("\"scheduledOff\":true");
            assertThat(json).doesNotContain("offline");
        }

        @Test
        void anOverrideThatExtendsTheWindowIsAppliedAndNamed() throws Exception {
            // The fixture used to open the window for the whole of today and close it an
            // hour later. That stopped being a flip as soon as the suite ran within an
            // hour of the window's end — the override then began after the window had
            // already shut, so the effective state never changed and the note never
            // reached the wire. Measured on the runner at 23:01 local: 2856 tests, this
            // one red. A fixture that depends on the hour is not a fixture.
            //
            // The hour is now pinned instead: the service reads the fixed Clock and this
            // fixture reads the same instant, so `closedNow` is shut at the pinned Monday
            // and stays shut for a day, and both flips of an on-override an hour from the
            // pinned now are the override's own.
            String key = createResource("sch-override-on-future");
            closedNow(key);
            ZonedDateTime now = now(BRATISLAVA);
            postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from(now.plusHours(1).toOffsetDateTime().toString())
                    .to(now.plusHours(2).toOffsetDateTime().toString())
                    .mode("on").note("predĺžené").build()).getResponse();

            String json = body(getSchedule(key, null));
            // Nothing covers `now`, so the shut window names the state and the override is
            // visible only as the pair of flips it will cause — with its note attached.
            assertThat(json).contains("\"state\":\"scheduled_off\"");
            assertThat(json).contains("predĺžené");
            assertThat(json).contains("\"source\":\"override\"");
        }

        @Test
        void anOffOverrideInsideAnOpenWindowIsTheActiveOneAndNamesTheState() throws Exception {
            String key = createResource("sch-active");
            alwaysOpen(key);
            ZonedDateTime now = now(ZoneId.of("UTC"));
            postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from(now.minusHours(1).toString())
                    .to(now.plusHours(3).toString())
                    .mode("off").note("úplnka").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    // The window is open and the override's mode is off: the override
                    // names the state, which is exactly why `inWindow` stayed a separate
                    // field — it reports the window, not what is in force.
                    .andExpect(jsonPath("$.state").value("override_off"))
                    .andExpect(jsonPath("$.inWindow").value(false))
                    .andExpect(jsonPath("$.scheduledOff").value(true))
                    .andExpect(jsonPath("$.reason").value("override"))
                    .andExpect(jsonPath("$.activeOverride.note").value("úplnka"))
                    // mode is the direction that decided this; status is the row's
                    // activity, and MR1 never closes a row.
                    .andExpect(jsonPath("$.activeOverride.mode").value("off"))
                    .andExpect(jsonPath("$.activeOverride.status").value("open"))
                    .andExpect(jsonPath("$.activeOverride.fromAtUtc").exists());
        }

        @Test
        void anOnOverrideOutsideTheWindowIsNamedOverrideOn() throws Exception {
            // The window is provably closed at the pinned instant and the override's mode
            // is on. `override_on` is the word that tells a caller the up-ness is borrowed
            // and expires with the override — `available` would claim the plan says so.
            String key = createResource("sch-override-on");
            closedNow(key);
            ZonedDateTime now = now(ZoneId.of("UTC"));
            postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from(now.minusHours(1).toString())
                    .to(now.plusHours(3).toString())
                    .mode("on").note("výpomoc").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("override_on"))
                    .andExpect(jsonPath("$.inWindow").value(true))
                    .andExpect(jsonPath("$.scheduledOff").value(false))
                    .andExpect(jsonPath("$.reason").value("override"))
                    .andExpect(jsonPath("$.activeOverride.mode").value("on"))
                    .andExpect(jsonPath("$.activeOverride.status").value("open"));
        }

        @Test
        void anOnOverrideInsideAClosedWindowIsStillOverrideOn() throws Exception {
            // The direction overrides the window in both directions, and this is the
            // direction that a schedule-only API could not express: the plan says down,
            // the exception says up, and the exception wins.
            String key = createResource("sch-override-on-in-off-window");
            closedNow(key);
            ZonedDateTime now = now(ZoneId.of("UTC"));
            postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from(now.minusHours(2).toString())
                    .to(now.plusHours(2).toString())
                    .mode("on").note("navykonanie").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("override_on"))
                    .andExpect(jsonPath("$.scheduledOff").value(false))
                    .andExpect(jsonPath("$.activeOverride.mode").value("on"));
        }

        @Test
        void anExpiredOverrideIsGoneFromTheAnswerWithoutAnyCleanupJob() throws Exception {
            String key = createResource("sch-expired");
            alwaysOpen(key);
            ZonedDateTime past = now(ZoneId.of("UTC")).minusHours(5);
            postOverride(key, ResourceOverrideRequestDTO.builder()
                    .from(past.toString()).to(past.plusHours(1).toString())
                    .mode("off").note("včera").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("available"))
                    .andExpect(jsonPath("$.reason").value("schedule"))
                    .andExpect(jsonPath("$.activeOverride").doesNotExist());
        }

        @Test
        void noScheduleMeansAlwaysAvailableAndNoTransitions() throws Exception {
            String key = createResource("sch-unconfigured");
            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(false))
                    .andExpect(jsonPath("$.state").value("available"))
                    .andExpect(jsonPath("$.inWindow").value(true))
                    .andExpect(jsonPath("$.scheduledOff").value(false))
                    .andExpect(jsonPath("$.reason").value("not_configured"))
                    .andExpect(jsonPath("$.transitions").isEmpty());
        }

        @Test
        void transitionsAreLocalAndUtcAndBoundedByTheParameter() throws Exception {
            String key = createResource("sch-week");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30")
                    .tz("Europe/Bratislava").build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next?transitions=3"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.transitions.length()").value(3))
                    .andExpect(jsonPath("$.transitions[0].atUtc").exists())
                    .andExpect(jsonPath("$.transitions[0].atLocal").exists())
                    .andExpect(jsonPath("$.transitions[0].kind")
                            .value(org.hamcrest.Matchers.anyOf(
                                    org.hamcrest.Matchers.is("open"),
                                    org.hamcrest.Matchers.is("close"))));
        }

        @Test
        void theDefaultNumberOfTransitionsIsSeven() throws Exception {
            String key = createResource("sch-default");
            putAvailability(key, ResourceAvailabilityRequestDTO.builder()
                    .days("Mon-Fri").from("07:00").to("21:30").build()).getResponse();
            mockMvc.perform(get("/api/v1/resources/" + key + "/schedule/next"))
                    .andExpect(jsonPath("$.transitions.length()").value(7));
        }

        @Test
        void aTransitionCountOutsideTheRangeIsA400ThatSaysTheRange() throws Exception {
            String key = createResource("sch-limit");
            alwaysOpen(key);
            MvcResult zero = getSchedule(key, "transitions=0");
            assertThat(zero.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(zero)).contains("transitions must be between 1 and 20");
            assertThat(getSchedule(key, "transitions=21").getResponse().getStatus()).isEqualTo(400);
        }

        @Test
        void aTransitionCountThatIsNotANumberIsSpringS400() throws Exception {
            String key = createResource("sch-notnumber");
            alwaysOpen(key);
            assertThat(getSchedule(key, "transitions=many").getResponse().getStatus())
                    .isEqualTo(400);
        }
    }
}
