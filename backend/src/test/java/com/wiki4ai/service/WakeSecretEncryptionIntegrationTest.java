package com.wiki4ai.service;

import com.wiki4ai.dto.ActorWakeConfigDTO;
import com.wiki4ai.dto.ActorWakeConfigRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.service.wake.WebhookDeliveryAdapter;
import com.wiki4ai.service.wake.WakeSecretCrypto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WI 104 (follow-up WIKI4AI-218): the wake secret is encrypted at rest.
 *
 * <p>The card's acceptance is a column that no longer holds plaintext, so the
 * assertions here read the RAW columns through JdbcTemplate — an entity-level
 * assertion could be satisfied by a converter that only pretends. The test
 * profile injects a fixed key via {@code @TestPropertySource}; the default test
 * context (no key) is exercised by the pre-existing wake tests, which keep
 * writing plaintext and must keep passing: the no-key path is the status quo
 * ante, not a regression.</p>
 *
 * <p>A separate context is deliberate: the key is a startup property, and a
 * context that shares the default one would share its keyless
 * {@link WakeSecretCrypto} too.</p>
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties =
        "wiki4ai.wake.secret-key=" + WakeSecretEncryptionIntegrationTest.TEST_KEY_B64)
@DisplayName("WI 104: wake secret encrypted at rest")
class WakeSecretEncryptionIntegrationTest {

    /**
     * base64 of the 32 bytes 0x00..0x1F — a fixed test key, never used outside
     * tests. A literal because {@code @TestPropertySource} needs a compile-time
     * constant; the bytes are irrelevant, only their length and stability matter.
     */
    static final String TEST_KEY_B64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

    private static final String OWNER = "encr-owner";
    private static final String HANDLE = "encr-agent";
    private static final String PLAINTEXT = "super-utajeny-webhook-secret";

    @Autowired private WakeService wakeService;
    @Autowired private WakeSecretCrypto crypto;
    @Autowired private ActorWakeConfigRepository configs;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;

    private Long actorId;

    @BeforeEach
    void setUp() {
        configs.deleteAll();
        actorRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);

        User user = new User();
        user.setUsername(OWNER);
        user.setEmail(OWNER + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(Role.USER);
        userRepository.save(user);

        Actor actor = new Actor();
        actor.setHandle(HANDLE);
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(user.getId());
        actorId = actorRepository.save(actor).getId();
    }

    private ActorWakeConfigDTO configure(String secret) {
        ActorWakeConfigRequestDTO dto = new ActorWakeConfigRequestDTO();
        dto.setAdapterType(WebhookDeliveryAdapter.TYPE);
        dto.setUrlTemplate("http://stub.invalid/hook");
        dto.setWindowMinutes(10);
        dto.setSecret(secret);
        return wakeService.configure(HANDLE, dto, OWNER);
    }

    @Test
    @DisplayName("a configured key means the plaintext never reaches a column")
    void writePathEncrypts() {
        ActorWakeConfigDTO dto = configure(PLAINTEXT);
        assertTrue(dto.isSecretSet(), "the DTO must still report that a secret is set");
        // The DTO has no secret field at all — the only field about the secret is
        // the boolean flag; a future field would have to be added deliberately.
        assertTrue(java.util.Arrays.stream(
                        ActorWakeConfigDTO.class.getDeclaredFields())
                .noneMatch(f -> f.getName().toLowerCase().contains("secret")
                        && !f.getName().equals("secretSet")),
                "no DTO field may carry the secret itself");

        String plain = jdbc.queryForObject(
                "SELECT secret FROM actor_wake_configs WHERE actor_id = ?",
                String.class, actorId);
        String sealed = jdbc.queryForObject(
                "SELECT secret_ciphertext FROM actor_wake_configs WHERE actor_id = ?",
                String.class, actorId);
        assertNull(plain, "the plaintext column must be NULL once a key is configured");
        assertNotNull(sealed);
        assertFalse(sealed.contains(PLAINTEXT), "the column must not contain the plaintext");

        ActorWakeConfig row = configs.findByActorId(actorId).orElseThrow();
        assertEquals(PLAINTEXT, crypto.plainSecret(row),
                "the server can still resolve the secret it needs to sign with");
    }

    @Test
    @DisplayName("a blank secret on re-configure leaves the sealed one alone")
    void blankMeansLeaveIt() {
        configure(PLAINTEXT);
        String sealedBefore = configs.findByActorId(actorId).orElseThrow().getSecretCiphertext();

        configure("   ");
        ActorWakeConfig row = configs.findByActorId(actorId).orElseThrow();
        assertEquals(sealedBefore, row.getSecretCiphertext());
        assertNull(row.getSecret());
        assertEquals(PLAINTEXT, crypto.plainSecret(row));
    }

    @Test
    @DisplayName("the backfill moves legacy plaintext rows and is idempotent")
    void backfillMovesLegacyRowsOnce() {
        // A row as V33 wrote it: plaintext in `secret`, no ciphertext.
        ActorWakeConfig legacy = ActorWakeConfig.builder()
                .actorId(actorId)
                .adapterType(WebhookDeliveryAdapter.TYPE)
                .urlTemplate("http://stub.invalid/hook")
                .windowMinutes(10)
                .enabled(true)
                .build();
        legacy.setSecret("legacy-plain-secret");
        configs.save(legacy);

        assertEquals(1, wakeService.encryptLegacySecrets());
        ActorWakeConfig row = configs.findByActorId(actorId).orElseThrow();
        assertNull(row.getSecret(), "the plaintext column is cleared by the move");
        assertEquals("legacy-plain-secret", crypto.plainSecret(row),
                "the secret survives the move, it is not replaced");

        // Second pass: the row is no longer a candidate — that is what idempotent means.
        assertEquals(0, wakeService.encryptLegacySecrets());
    }

    @Test
    @DisplayName("a secret the envelope cannot hold is refused with a stated limit")
    void oversizedSecretRefused() {
        // 255 characters used to die at the DB; now the limit is a property of the
        // envelope and the error says so before any insert.
        String tooLong = "x".repeat(WakeService.MAX_SECRET_BYTES + 1);
        BadRequestException e = assertThrows(BadRequestException.class, () -> configure(tooLong));
        assertTrue(e.getMessage().contains(String.valueOf(WakeService.MAX_SECRET_BYTES)),
                e.getMessage());
    }
}
