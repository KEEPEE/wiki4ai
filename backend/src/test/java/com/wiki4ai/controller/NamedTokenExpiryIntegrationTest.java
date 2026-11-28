package com.wiki4ai.controller;

import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-254: {@code POST /auth/token/named} no longer mints a JWT without an
 * {@code exp} claim.
 *
 * <p><b>The hole.</b> {@code AuthService.generateNamedApiToken} called
 * {@code JwtUtil.generateInfiniteToken} whenever the request carried no
 * {@code expiresAt}, producing a credential with no expiry at all. WIKI4AI-197
 * refused such tokens at the auth filter ("a credential that cannot expire cannot
 * be retired"); WIKI4AI-253 re-admitted them, but only while a live
 * {@code api_tokens} row backs them — revocable, yet still permanent. As long as
 * this endpoint kept minting without {@code exp}, new permanent credentials kept
 * being created. The minting now always carries an expiry: explicit
 * {@code expiresAt} wins, else {@code ttlMinutes} (validated 1..525600), else the
 * 30-day default.
 *
 * <p><b>What is NOT changed.</b> Rows that already exist are untouched — the two
 * legacy no-{@code exp} tokens keep authenticating through the WIKI4AI-253 gate
 * (covered by {@code JwtAuthenticationFilterTest} and
 * {@code ApiTokenMintingRestrictionIntegrationTest}). The endpoint, its existing
 * fields and its response shape stay (D-85): only the optional
 * {@code ttlMinutes} is added, and {@code expiresAt} simply stops being null.
 *
 * <p>Runs on the shared {@code security.enabled=true} context (same annotations
 * as {@code ApiTokenMintingRestrictionIntegrationTest}) so it does not add a new
 * Spring context to the LRU cache.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class NamedTokenExpiryIntegrationTest {

    private static final String SMOKE_USER = "named_expiry_smoke";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ApiTokenService apiTokenService;

    @Autowired
    private AuthService authService;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        cleanState();
        saveUser(SMOKE_USER, Role.USER);
    }

    @AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        for (String name : List.of(SMOKE_USER)) {
            userRepository.findByUsername(name).ifPresent(userRepository::delete);
        }
        apiTokenService.clearValidationCache();
    }

    private void saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword(authService.encodePassword("a-real-password-123"));
        user.setRole(role);
        userRepository.save(user);
    }

    /** A real session JWT — the only caller kind the endpoint accepts since 197. */
    private String sessionToken() {
        return jwtUtil.generateToken(SMOKE_USER);
    }

    private MvcResult mint(String jsonBody) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/token/named")
                        .header("Authorization", "Bearer " + sessionToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isCreated())
                .andReturn();
    }

    private String accessTokenOf(MvcResult result) throws Exception {
        return com.fasterxml.jackson.databind.json.JsonMapper.builder().build()
                .readTree(result.getResponse().getContentAsString())
                .get("accessToken").asText();
    }

    // ── criterion 1: no expiresAt, no ttlMinutes → exp with the 30-day default ──

    @Test
    @DisplayName("named without expiresAt mints a token WITH exp (30-day default), row gets expires_at")
    void defaultMintCarriesExpiry() throws Exception {
        Instant before = Instant.now();
        MvcResult result = mint("{\"name\":\"smoke-default\"}");
        String token = accessTokenOf(result);

        // The JWT itself must carry exp ~30 days out. parseAccessToken is the
        // strict 197 parse: it is EMPTY for a token without exp, so a present
        // result already proves the claim exists.
        Optional<Claims> claims = jwtUtil.parseAccessToken(token);
        assertTrue(claims.isPresent(),
                "a named token minted without exp would not parse as a strict access token");
        Instant exp = claims.get().getExpiration().toInstant();
        Duration ttl = Duration.between(before, exp);
        assertTrue(ttl.compareTo(Duration.ofDays(30).minusMinutes(5)) > 0
                        && ttl.compareTo(Duration.ofDays(30).plusMinutes(5)) < 0,
                "exp should be ~30 days out, was " + ttl);

        // The response and the row both report the expiry — the field exists today,
        // it only stops being null.
        mockMvc.perform(get("/api/v1/auth/tokens")
                        .header("Authorization", "Bearer " + sessionToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].expiresAt").isNotEmpty());

        Long rowsWithExpiry = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM api_tokens WHERE expires_at IS NOT NULL", Long.class);
        assertNotNull(rowsWithExpiry);
        assertTrue(rowsWithExpiry >= 1, "the minted row must carry expires_at");
    }

    // ── criterion 2: ttlMinutes sets the lifetime; out of range → 400, no row ──

    @Test
    @DisplayName("ttlMinutes sets the lifetime of the minted exp")
    void ttlMinutesSetsExpiry() throws Exception {
        Instant before = Instant.now();
        MvcResult result = mint("{\"name\":\"smoke-ttl\",\"ttlMinutes\":120}");
        String token = accessTokenOf(result);

        Optional<Claims> claims = jwtUtil.parseAccessToken(token);
        assertTrue(claims.isPresent());
        Duration ttl = Duration.between(before, claims.get().getExpiration().toInstant());
        assertTrue(ttl.compareTo(Duration.ofMinutes(115)) > 0
                        && ttl.compareTo(Duration.ofMinutes(125)) < 0,
                "exp should be ~120 minutes out, was " + ttl);
    }

    @Test
    @DisplayName("ttlMinutes outside 1..525600 is a 400 and leaves no row behind")
    void ttlMinutesOutOfRangeIsRejected() throws Exception {
        long before = apiTokenRepository.count();

        for (String body : List.of(
                "{\"name\":\"smoke-zero\",\"ttlMinutes\":0}",
                "{\"name\":\"smoke-negative\",\"ttlMinutes\":-5}",
                "{\"name\":\"smoke-huge\",\"ttlMinutes\":525601}")) {
            mockMvc.perform(post("/api/v1/auth/token/named")
                            .header("Authorization", "Bearer " + sessionToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value(
                            org.hamcrest.Matchers.containsString("ttlMinutes")));
        }

        assertTrue(apiTokenRepository.count() == before,
                "a refused request must not leave a row behind");
    }

    @Test
    @DisplayName("ttlMinutes at the bounds (1 and 525600) is accepted")
    void ttlMinutesBoundsAccepted() throws Exception {
        mint("{\"name\":\"smoke-min\",\"ttlMinutes\":1}");
        mint("{\"name\":\"smoke-max\",\"ttlMinutes\":525600}");
    }

    // ── criterion 3: explicit expiresAt behaves exactly as before ──────────────

    @Test
    @DisplayName("explicit expiresAt still decides the exp, unchanged")
    void explicitExpiresAtUnchanged() throws Exception {
        MvcResult result = mint("{\"name\":\"smoke-explicit\",\"expiresAt\":\"2027-12-31T23:59:00\"}");
        String token = accessTokenOf(result);

        Optional<Claims> claims = jwtUtil.parseAccessToken(token);
        assertTrue(claims.isPresent());
        Instant exp = claims.get().getExpiration().toInstant();
        assertTrue(exp.isAfter(Instant.parse("2027-12-31T23:58:00Z"))
                        && exp.isBefore(Instant.parse("2028-01-01T00:00:00Z")),
                "exp must match the explicit expiresAt, was " + exp);
    }

    // ── the minted token is a normal, working access token ─────────────────────

    @Test
    @DisplayName("the minted token authenticates a request like any other access token")
    void mintedTokenAuthenticates() throws Exception {
        MvcResult result = mint("{\"name\":\"smoke-usable\",\"ttlMinutes\":60}");
        String token = accessTokenOf(result);

        mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(SMOKE_USER));
    }
}
