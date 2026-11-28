package com.wiki4ai.controller;

import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultEntry;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultEntryRepository;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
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

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The {@code vault:write} scope: an agent token the human gave this scope may create and
 * update vault entries (owner's order of 2026-11-26), on top of WIKI4AI-264's read grants.
 *
 * <p>Pinned end to end with real hashed tokens: the scope opens create and update only;
 * an update is limited to entries the token's read grants cover (in the folder the entry
 * is in and the folder it is moved to); delete, the master password and every token
 * without the scope stay refused; a human session is untouched. Same annotation set as
 * {@code VaultAgentScopeIntegrationTest}, so the Spring context is shared; names unique to
 * this class; fake ciphertext only.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class VaultWriteScopeIntegrationTest {

    private static final String OWNER = "vaultw_owner";
    private static final String AGENT_HANDLE = "vaultw-agent";
    private static final String BODY_PASSWORD = "\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQIDBAUG\"}";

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

    @Autowired
    private VaultEntryRepository vaultEntryRepository;

    @Autowired
    private ActorRepository actorRepository;

    private Long ownerId;
    private Long agentActorId;

    @BeforeEach
    void setUp() {
        cleanState();

        User owner = new User();
        owner.setUsername(OWNER);
        owner.setEmail(OWNER + "@test.local");
        owner.setPassword(authService.encodePassword("a-real-password-123"));
        owner.setRole(Role.USER);
        ownerId = userRepository.save(owner).getId();

        Actor agent = Actor.builder()
                .handle(AGENT_HANDLE)
                .displayName("vault:write test agent")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(ownerId)
                .capacity(1)
                .build();
        agentActorId = actorRepository.save(agent).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM vault_read_audit");
        vaultEntryRepository.deleteAll();
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    private long saveEntry(String title, String groupPath) {
        VaultEntry entry = VaultEntry.builder()
                .userId(ownerId)
                .title(title)
                .passwordEncrypted("fake-ciphertext-bytes".getBytes(StandardCharsets.UTF_8))
                .iv(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
                .groupPath(groupPath)
                .sensitive(false)
                .build();
        return vaultEntryRepository.save(entry).getId();
    }

    private String issueAgentToken(String name, List<String> scopes) {
        TokenCreateRequestDTO dto = TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(agentActorId)
                .build();
        return apiTokenService.createToken(dto, OWNER).getToken();
    }

    private String humanJwt() {
        return jwtUtil.generateToken(OWNER);
    }

    private static String entryBody(String title, String groupPath) {
        String folder = groupPath == null ? "" : ",\"groupPath\":\"" + groupPath + "\"";
        return "{\"title\":\"" + title + "\"," + BODY_PASSWORD + folder + "}";
    }

    @Test
    @DisplayName("vault:write: the token can create an entry; without the scope it cannot")
    void createNeedsTheScope() throws Exception {
        String writer = issueAgentToken("writer", List.of("read", "write", "vault:write"));
        mockMvc.perform(post("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + writer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("agent entry", "/agents")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("agent entry"));
        assertTrue(vaultEntryRepository.findAll().stream().anyMatch(e -> "agent entry".equals(e.getTitle())));

        // A token with read grants but without the scope still cannot write.
        String reader = issueAgentToken("reader", List.of("read", "write", "vault:group:/"));
        mockMvc.perform(post("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + reader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("nope", "/agents")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.message").value(containsString("vault:write")));
        assertEquals(1, vaultEntryRepository.count());
    }

    @Test
    @DisplayName("vault:write: an update is limited to entries the read grants cover, in both folders")
    void updateIsLimitedToReadableEntries() throws Exception {
        long mine = saveEntry("mine", "/agents/a");
        long foreign = saveEntry("host password", "/hosts");
        String token = issueAgentToken("writer", List.of("read", "write", "vault:write", "vault:group:/agents"));

        mockMvc.perform(put("/api/v1/vault/entries/" + mine)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("mine renamed", "/agents/a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("mine renamed"));

        // An entry the token may not read cannot be overwritten.
        mockMvc.perform(put("/api/v1/vault/entries/" + foreign)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("hijacked", "/agents/a")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
        assertEquals("host password", vaultEntryRepository.findById(foreign).orElseThrow().getTitle());

        // An entry it may read cannot be carried out of the granted folders.
        mockMvc.perform(put("/api/v1/vault/entries/" + mine)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("mine moved", "/hosts")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
        assertEquals("/agents/a", vaultEntryRepository.findById(mine).orElseThrow().getGroupPath());
    }

    @Test
    @DisplayName("vault:write without a read grant cannot update anything")
    void writeScopeAloneCannotUpdate() throws Exception {
        long mine = saveEntry("mine", "/agents/a");
        String token = issueAgentToken("writer", List.of("read", "write", "vault:write"));

        mockMvc.perform(put("/api/v1/vault/entries/" + mine)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("renamed", "/agents/a")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
        assertEquals("mine", vaultEntryRepository.findById(mine).orElseThrow().getTitle());
    }

    @Test
    @DisplayName("vault:write never opens delete or the master password")
    void scopeOpensNothingElse() throws Exception {
        long mine = saveEntry("mine", "/agents/a");
        String token = issueAgentToken("writer", List.of("read", "write", "vault:write", "vault:group:/"));

        mockMvc.perform(delete("/api/v1/vault/entries/" + mine)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
        assertTrue(vaultEntryRepository.findById(mine).isPresent());

        mockMvc.perform(post("/api/v1/vault/master-password/set")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"masterPasswordHash\":\"x\",\"salt\":\"AAAA\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
    }

    @Test
    @DisplayName("a human session writes exactly as before")
    void humanSessionIsUnchanged() throws Exception {
        mockMvc.perform(post("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(entryBody("human entry", null)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("vault:write is an accepted scope at issue time and is stored on the token")
    void scopeIsAcceptedAtIssueTime() throws Exception {
        mockMvc.perform(post("/api/v1/tokens")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"w-ok\",\"scopes\":[\"read\",\"write\",\"vault:write\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty());
        assertTrue(apiTokenRepository.findAll().stream()
                .anyMatch(t -> t.getScopes() != null && t.getScopes().contains("vault:write")));

        mockMvc.perform(post("/api/v1/tokens")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"w-bad\",\"scopes\":[\"read\",\"vault:writes\"]}"))
                .andExpect(status().isBadRequest());
    }
}
