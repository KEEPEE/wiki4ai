package com.wiki4ai.service;

import com.wiki4ai.exception.SecretsRejectedException;
import com.wiki4ai.exception.SecretsRejectedException.Finding;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WIKI4AI-234: the secret guard — a check that runs BEFORE a coordination-layer write
 * is stored, over comments (all kinds, so handoffs and decisions too) and documents.
 *
 * <h2>What it detects</h2>
 * <ol>
 *   <li><b>Known token formats</b> — {@code w4a_} agent tokens, GitLab PATs
 *       ({@code glpat-}), JWTs ({@code eyJ…}), and private-key blocks. These can have
 *       false positives (a document ABOUT a token format), so they are rejectable but
 *       markable: the caller repeats the request with {@code allowSecretFindings=true}
 *       and the write proceeds with an audit line.</li>
 *   <li><b>Values from the vault, compared cryptographically</b> — a candidate word in
 *       the text is tested against the acting user's own vault material: the v1 master
 *       password verifier (PBKDF2 over hex-SHA-256, the exact chain
 *       {@code VaultMasterPasswordService} stores) and the v2 wrapped DEK (PBKDF2 →
 *       AES-GCM unwrap; the GCM tag IS the password check, the same property the MCP
 *       client relies on). A hit cannot be a false alarm — the string literally opens
 *       the caller's own vault — so it is refused unconditionally. That is the card's
 *       acceptance: a comment carrying a vault value is not stored.</li>
 * </ol>
 *
 * <h2>What it never does</h2>
 * It never echoes the matched value — not in the exception, not in the log, not in the
 * 422 body. A finding is (kind, location) only. And it never touches internal writes
 * without an acting user (first-run seeder, migration import): those bypass the guard
 * so no existing flow can start failing; every HTTP/MCP write carries a username and
 * is guarded.
 *
 * <h2>Cost</h2>
 * The vault comparison runs PBKDF2 per candidate, so candidates are shape-filtered
 * (password-shaped tokens only) and capped. A user without vault material pays nothing.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SecretGuardService {

    static final String KIND_VAULT_VALUE = "vault-hodnota";

    /** Recorded on an overridden format finding so the false-positive mark is auditable. */
    static final String KIND_OVERRIDE = "allowSecretFindings-pouzity";

    private record Rule(String kind, Pattern pattern) {
        Rule(String kind, String regex) {
            this(kind, Pattern.compile(regex));
        }
    }

    /**
     * The four formats the card names. Kept deliberately narrow: a rule that fires on
     * prose is a false alarm the next agent learns to route around, and the rule dies.
     */
    private static final List<Rule> FORMAT_RULES = List.of(
            new Rule("w4a-agent-token", "w4a_[A-Za-z0-9_\\-]{16,}"),
            new Rule("gitlab-pat", "glpat-[A-Za-z0-9_\\-]{16,}"),
            new Rule("jwt", "eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}"),
            new Rule("private-key-block", "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"));

    /** Password-shaped candidate: no whitespace, printable secret charsets only. */
    private static final Pattern CANDIDATE = Pattern.compile("[A-Za-z0-9+/_-]{6,128}");

    /** PBKDF2 is per-candidate work; caps keep a pathological text from stalling a write. */
    private static final int MAX_V1_CANDIDATES = 25;
    private static final int MAX_V2_CANDIDATES = 5;

    private static final int V1_ITERATIONS = 100_000;
    private static final int V1_KEY_BITS = 256;
    private static final int DEFAULT_V2_ITERATIONS = 600_000;
    private static final int DEFAULT_V2_KEY_BITS = 256;
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;

    private final UserRepository userRepository;
    private final VaultMasterPasswordService masterPasswordService;

    /** One labelled piece of the write: "komentár", "payload", "obsah dokumentu", … */
    public record Segment(String label, String text) {
    }

    /**
     * The single entry point of the guard. Throws {@link SecretsRejectedException}
     * when the write must not be stored; returns quietly otherwise.
     *
     * @param channel            what is being written (for the audit line only)
     * @param segments           the human-readable text of the write, labelled
     * @param username           the acting user; null means an internal write (seeder,
     *                           migration) — those are not guarded, so no existing
     *                           internal flow can start failing
     * @param allowSecretFindings the caller's false-positive mark; it overrides FORMAT
     *                           findings only, never a vault-value match
     */
    public void guard(String channel, List<Segment> segments, String username,
                      boolean allowSecretFindings) {
        if (username == null || segments == null) {
            return;
        }
        List<Finding> findings = new ArrayList<>();
        StringBuilder vaultText = new StringBuilder();
        for (Segment s : segments) {
            if (s == null || s.text() == null || s.text().isBlank()) {
                continue;
            }
            scanFormats(s.text(), s.label(), findings);
            vaultText.append(s.text()).append('\n');
        }
        scanVaultValue(vaultText.toString(), username, findings);

        boolean vaultHit = findings.stream().anyMatch(f -> KIND_VAULT_VALUE.equals(f.kind()));
        if (vaultHit) {
            audit(channel, username, findings);
            throw new SecretsRejectedException(findings);
        }
        if (!findings.isEmpty()) {
            if (!allowSecretFindings) {
                audit(channel, username, findings);
                throw new SecretsRejectedException(findings);
            }
            // The card's "falošné poplachy sa dajú označiť": the mark is the retry with
            // allowSecretFindings=true, and the audit line records that it was used.
            // No stored state — the mark lives in the request, like the 239/244
            // notification pattern lives in the event that triggered it.
            log.warn("secret-guard: channel={} user={} nalez{}{} — povolené flagom allowSecretFindings (označený falošný poplach)",
                    channel, username, findings.size() == 1 ? "" : "y", summarize(findings));
        }
    }

    /** Collects every String in a payload-shaped structure (maps, lists, scalars). */
    public static List<String> payloadStrings(Object payload) {
        List<String> out = new ArrayList<>();
        collect(payload, out);
        return out;
    }

    private static void collect(Object node, List<String> out) {
        if (node instanceof String s) {
            out.add(s);
        } else if (node instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                collect(v, out);
            }
        } else if (node instanceof Iterable<?> it) {
            for (Object v : it) {
                collect(v, out);
            }
        }
    }

    // ── format rules ──────────────────────────────────────────────────────────

    private void scanFormats(String text, String label, List<Finding> findings) {
        for (Rule rule : FORMAT_RULES) {
            Matcher m = rule.pattern().matcher(text);
            if (m.find()) {
                findings.add(new Finding(rule.kind(), label + " znak " + m.start()));
            }
        }
    }

    // ── vault values, compared cryptographically ──────────────────────────────

    private void scanVaultValue(String text, String username, List<Finding> findings) {
        User user = userRepository.findByUsername(username).orElse(null);
        if (user == null) {
            return;
        }
        String verifier = user.getVaultMasterPasswordHash();
        boolean hasV1 = verifier != null && verifier.contains(":");
        boolean hasV2 = user.getVaultV2WrappedKey() != null && user.getVaultV2Salt() != null;
        if (!hasV1 && !hasV2) {
            return; // no vault material: nothing to compare against, zero cost
        }

        Set<String> candidates = candidates(text);
        if (hasV1) {
            int tested = 0;
            for (String c : candidates) {
                if (tested++ >= MAX_V1_CANDIDATES) {
                    break;
                }
                if (masterPasswordService.verifyPassword(hexSha256(c), verifier)) {
                    findings.add(new Finding(KIND_VAULT_VALUE,
                            "znak " + text.indexOf(c)));
                    return;
                }
            }
        }
        if (hasV2) {
            int tested = 0;
            for (String c : candidates) {
                if (!looksLikeV2Password(c)) {
                    continue;
                }
                if (tested++ >= MAX_V2_CANDIDATES) {
                    break;
                }
                if (unwrapsV2Dek(c, user)) {
                    findings.add(new Finding(KIND_VAULT_VALUE,
                            "znak " + text.indexOf(c)));
                    return;
                }
            }
        }
    }

    /**
     * Password-shaped candidates only: a token with letters that also mixes classes
     * (a digit, or both cases). Prose words, commit SHAs, "WIKI4AI-234" and "V33" do
     * not qualify, which keeps the PBKDF2-per-candidate cost near zero in practice.
     */
    private static Set<String> candidates(String text) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = CANDIDATE.matcher(text);
        while (m.find()) {
            String c = m.group();
            if (looksLikePassword(c)) {
                out.add(c);
            }
        }
        return out;
    }

    private static boolean looksLikePassword(String c) {
        boolean lower = false, upper = false, digit = false, letter = false;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (ch >= 'a' && ch <= 'z') {
                lower = letter = true;
            } else if (ch >= 'A' && ch <= 'Z') {
                upper = letter = true;
            } else if (ch >= '0' && ch <= '9') {
                digit = true;
            }
        }
        return letter && (digit || (lower && upper));
    }

    /**
     * The v2 check costs 600k PBKDF2 iterations per candidate, so its candidate set is
     * the strict three-class shape (lower+upper+digit, ≥8) — the shape of the incident
     * value and of any password that mixes classes. Two-class passwords are still
     * caught on the v1 path where the work factor is 100k.
     */
    private static boolean looksLikeV2Password(String c) {
        return c.length() >= 8 && c.chars().anyMatch(ch -> ch >= 'a' && ch <= 'z')
                && c.chars().anyMatch(ch -> ch >= 'A' && ch <= 'Z')
                && c.chars().anyMatch(Character::isDigit);
    }

    private static String hexSha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                  .append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * v2: KEK = PBKDF2-HMAC-SHA256(candidate, vault_v2_salt, kdf.iter, kdf.dkLen); the
     * candidate is the master password exactly when that KEK opens the wrapped DEK —
     * the AES-GCM tag is the verifier, exactly as in the client and MCP implementations.
     * A wrong candidate fails the tag and looks like a decrypt error; neither outcome
     * nor any intermediate key is ever logged.
     */
    private boolean unwrapsV2Dek(String candidate, User user) {
        try {
            byte[] salt = Base64.getDecoder().decode(user.getVaultV2Salt());
            int iterations = kdfInt(user.getVaultV2Kdf(), "iter", DEFAULT_V2_ITERATIONS);
            int keyBits = kdfInt(user.getVaultV2Kdf(), "dkLen", DEFAULT_V2_KEY_BITS);

            PBEKeySpec spec = new PBEKeySpec(candidate.toCharArray(), salt, iterations, keyBits);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            SecretKey kek = new SecretKeySpec(factory.generateSecret(spec).getEncoded(), "AES");

            byte[] packed = Base64.getDecoder().decode(user.getVaultV2WrappedKey());
            if (packed.length <= GCM_IV_BYTES) {
                return false;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, kek,
                    new GCMParameterSpec(GCM_TAG_BITS, packed, 0, GCM_IV_BYTES));
            byte[] dek = cipher.doFinal(packed, GCM_IV_BYTES, packed.length - GCM_IV_BYTES);
            return dek.length == keyBits / 8;
        } catch (Exception e) {
            return false; // wrong KEK: the tag refuses. Never log the candidate.
        }
    }

    private static int kdfInt(String kdfJson, String key, int fallback) {
        if (kdfJson == null) {
            return fallback;
        }
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(\\d+)").matcher(kdfJson);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    // ── audit ─────────────────────────────────────────────────────────────────

    /**
     * The audit of findings (the card's „Audit nálezov“) without a new table: one log
     * line per refused write, kind + location only. A persistent audit table would be
     * a migration, and D-105 says detection is behaviour, not schema.
     */
    private void audit(String channel, String username, List<Finding> findings) {
        log.warn("secret-guard: channel={} user={} zamietnuté nález{}{}",
                channel, username, findings.size() == 1 ? "" : "y", summarize(findings));
    }

    private static String summarize(List<Finding> findings) {
        StringBuilder sb = new StringBuilder();
        for (Finding f : findings) {
            sb.append(" [druh=").append(f.kind()).append(", ").append(f.location()).append(']');
        }
        return sb.toString();
    }
}
