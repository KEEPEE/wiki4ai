package com.wiki4ai.service;

import com.wiki4ai.exception.SecretsRejectedException;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * WIKI4AI-234: unit tests of {@link SecretGuardService}.
 *
 * <p>All secrets in these tests are FAKE demo strings ({@code glpat-DEMO-...},
 * {@code w4a_DEMO-...}, {@code FakeHeslo123}). Never a real token from
 * {@code ~/.git-credentials} or from the vault — a test fixture that contains a live
 * secret would itself be the incident this story exists to prevent.
 *
 * <p>The vault comparison uses the REAL {@link VaultMasterPasswordService}: the point
 * of the v1 path is that the guard reproduces the exact stored chain
 * (PBKDF2 over hex-SHA-256), and a mocked verifier would test nothing about that.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SecretGuardService: tajomstvá sa pred uložením odmietajú (WIKI4AI-234)")
class SecretGuardServiceTest {

    /** Fake GitLab-PAT-shaped demo value. NOT a token. */
    private static final String FAKE_PAT = "glpat-DEMO-HODNOTA-NIE-TAJOMSTVO";
    /** The part of the fake token that must never surface in an error message. */
    private static final String FAKE_PAT_BODY = "DEMO-HODNOTA-NIE-TAJOMSTVO";
    /** Fake w4a_-shaped demo value. NOT a token. */
    private static final String FAKE_W4A = "w4a_DEMO-TOKEN-NIE-TAJOMSTVO-1234";
    /** Fake vault master password. NOT anybody's password. */
    private static final String FAKE_VAULT_PASSWORD = "FakeHeslo123";

    @Mock
    private UserRepository userRepository;

    private SecretGuardService guard;

    @BeforeEach
    void setUp() {
        // The real verifier service: the v1 comparison must reproduce the stored chain.
        guard = new SecretGuardService(userRepository, new VaultMasterPasswordService());
    }

    private static List<SecretGuardService.Segment> comment(String text) {
        return List.of(new SecretGuardService.Segment("komentár", text));
    }

    private static List<SecretGuardService.Segment> document(String title, String content) {
        return List.of(new SecretGuardService.Segment("titulok", title),
                new SecretGuardService.Segment("obsah", content));
    }

    // ── known formats ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("známe formáty tokenov")
    class Formats {

        @Test
        @DisplayName("komentár s GitLab PAT formátom sa odmietne; hláška obsahuje druh a pozíciu, nikdy hodnotu")
        void commentWithPatFormatIsRejectedWithoutEchoingValue() {
            when(userRepository.findByUsername(anyString())).thenReturn(Optional.empty());

            String text = "Nasadenie prebehlo, token " + FAKE_PAT + " platí.";

            assertThatThrownBy(() -> guard.guard("komentár", comment(text), "tester", false))
                    .isInstanceOf(SecretsRejectedException.class)
                    .satisfies(error -> {
                        SecretsRejectedException rejected = (SecretsRejectedException) error;
                        // druh + pozícia áno…
                        assertThat(rejected.getMessage()).contains("druh=gitlab-pat");
                        assertThat(rejected.getMessage()).contains("komentár znak");
                        assertThat(rejected.getFindings())
                                .anySatisfy(f -> {
                                    assertThat(f.kind()).isEqualTo("gitlab-pat");
                                    assertThat(f.location()).contains("komentár znak");
                                });
                        // …hodnota NIE (aktívna kontrola: ani kúsok ukážkovej hodnoty
                        // sa nesmie objaviť v správe ani v nálezoch)
                        assertThat(rejected.getMessage()).doesNotContain(FAKE_PAT_BODY);
                        assertThat(rejected.getFindings())
                                .noneSatisfy(f -> assertThat(f.location()).contains(FAKE_PAT_BODY));
                    });
        }

        @Test
        @DisplayName("dokument s w4a_ formátom sa odmietne; nález ukazuje na obsah, nie na titulok")
        void documentWithW4aFormatIsRejected() {
            when(userRepository.findByUsername(anyString())).thenReturn(Optional.empty());

            String content = "Testovací zápis obsahuje " + FAKE_W4A + " pre ukážku.";

            assertThatThrownBy(() -> guard.guard("dokument", document("Príručka", content), "tester", false))
                    .isInstanceOf(SecretsRejectedException.class)
                    .satisfies(error -> {
                        SecretsRejectedException rejected = (SecretsRejectedException) error;
                        assertThat(rejected.getMessage()).contains("druh=w4a-agent-token");
                        assertThat(rejected.getMessage()).contains("obsah znak");
                        assertThat(rejected.getMessage()).doesNotContain("TOKEN-NIE-TAJOMSTVO");
                    });
        }

        @Test
        @DisplayName("označený falošný poplach (allowSecretFindings=true) prepúšťa formátový nález")
        void falseAlarmMarkLetsFormatFindingThrough() {
            when(userRepository.findByUsername(anyString())).thenReturn(Optional.empty());

            // Diskusia O formáte tokena je legitimný obsah — presne pre to flag je.
            assertThatCode(() -> guard.guard("komentár",
                    comment("Dokumentujeme, že reťazec " + FAKE_PAT + " je formát GitLab PAT."),
                    "tester", true))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("bežný komentár bez tajomstva prejde bez zmeny a bez nákladov (D-85)")
        void plainCommentPassesThrough() {
            when(userRepository.findByUsername(anyString())).thenReturn(Optional.empty());

            assertThatCode(() -> guard.guard("komentár",
                    comment("Nasadenie WIKI4AI-234 beží, review je na !42, migrácia netreba."),
                    "tester", false))
                    .doesNotThrowAnyException();
        }
    }

    // ── vault values ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("hodnoty z vaultu, porovnané kryptograficky")
    class VaultValues {

        @Test
        @DisplayName("komentár s hodnotou vault hesla sa odmietne (v1 verifier) a ani flag ho neprepustí")
        void vaultValueIsRejectedUnconditionally() {
            VaultMasterPasswordService realVerifier = new VaultMasterPasswordService();
            // The stored v1 verifier is PBKDF2 over hex-SHA-256 of the master password —
            // the exact chain VaultMasterPasswordService stores (WIKI4AI-197).
            String verifier = realVerifier.hashPassword(hexSha256(FAKE_VAULT_PASSWORD));
            User user = User.builder()
                    .username("tester")
                    .vaultMasterPasswordHash(verifier)
                    .build();
            when(userRepository.findByUsername("tester")).thenReturn(Optional.of(user));

            String text = "Master heslo do vaultu je " + FAKE_VAULT_PASSWORD + ", prihlasujem sa.";

            // Nález: druh=vault-hodnota, pozícia; hodnota nikde.
            assertThatThrownBy(() -> guard.guard("komentár", comment(text), "tester", false))
                    .isInstanceOf(SecretsRejectedException.class)
                    .satisfies(error -> {
                        SecretsRejectedException rejected = (SecretsRejectedException) error;
                        assertThat(rejected.getMessage()).contains("druh=vault-hodnota");
                        assertThat(rejected.getMessage()).contains("znak");
                        assertThat(rejected.getMessage()).doesNotContain(FAKE_VAULT_PASSWORD);
                    });

            // allowSecretFindings prepúšťa formát, NIKDY hodnotu z vaultu.
            assertThatThrownBy(() -> guard.guard("komentár", comment(text), "tester", true))
                    .isInstanceOf(SecretsRejectedException.class)
                    .hasMessageContaining("druh=vault-hodnota");
        }

        @Test
        @DisplayName("používateľ bez vault materiálu platí nulu — text sa neporovnáva s ničím")
        void userWithoutVaultMaterialPaysNothing() {
            User user = User.builder().username("tester").build();
            when(userRepository.findByUsername("tester")).thenReturn(Optional.of(user));

            // Even a password-shaped word passes: there is no vault to compare against.
            assertThatCode(() -> guard.guard("komentár",
                    comment("Heslo FakeHeslo123 som nikam nedal, nemám vault."),
                    "tester", false))
                    .doesNotThrowAnyException();
        }
    }

    // ── bypasses and helpers ──────────────────────────────────────────────────

    @Test
    @DisplayName("interný zápis bez používateľa (seeder, migrácia) sa neguardí — žiadna existujúca cesta nemôže začať zlyhávať")
    void internalWriteWithoutUserBypassesGuard() {
        assertThatCode(() -> guard.guard("dokument",
                document("Seeder", "obsah s " + FAKE_PAT), null, false))
                .doesNotThrowAnyException();
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("guard sa pri čistom texte vôbec nedotkne repository… (chránené vyššie) a payloadStrings zoberú reťazce z mapy aj zoznamu")
    void payloadStringsCollectNestedStrings() {
        List<String> strings = SecretGuardService.payloadStrings(Map.of(
                "context", "text v kontexte",
                "artifacts", List.of("WIKI4AI-234", FAKE_PAT)));

        assertThat(strings).containsExactlyInAnyOrder("text v kontexte", "WIKI4AI-234", FAKE_PAT);
        verify(userRepository, never()).findByUsername("tester");
    }

    private static String hexSha256(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                  .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
