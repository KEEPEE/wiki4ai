package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;

/**
 * JPA entity of one actor's wake configuration (WIKI4AI-218 within WIKI4AI-225, migration V33).
 *
 * <h2>One row per actor, and why it is not a column on {@code actors}</h2>
 * The actor already has a {@code webhook_url} column that belongs to another story;
 * re-pointing its meaning would be a silent change of existing behaviour. Wake needs
 * more than a URL anyway — an adapter type, a policy window and a cursor — and a
 * cursor that moves on every scheduler tick does not belong on a row that humans
 * edit. {@code actor_id} is UNIQUE, so configuring an actor twice is impossible and
 * the config is addressed by the actor, not by an id the caller must remember.
 *
 * <h2>What {@code lastCursor} is</h2>
 * The inbox cursor of the last tick, in the inbox's own keyed format
 * ({@code item:…,comment:…,mention:…,released:…,events:…}). It is stored here rather
 * than reusing the actor's seen-marker on purpose: the seen-marker belongs to the
 * agent and moves when the agent marks its inbox read. A wake that consumed the
 * agent's marker would silently make items disappear from an inbox the agent has not
 * read. Two cursors, two owners.
 *
 * <h2>{@code adapterType} is not a CHECK constraint</h2>
 * WIKI4AI-225 defines adapters as modules: generic webhook, CLI, DSH, Claude Code. A
 * CHECK would turn the next harness into a migration. The vocabulary is validated in
 * the service, where an unknown type is a readable error naming the types that exist.
 */
@Entity
@Table(name = "actor_wake_configs",
        uniqueConstraints = @UniqueConstraint(name = "uq_actor_wake_actor", columnNames = "actor_id"))
@Check(name = "chk_actor_wake_window", constraints = "window_minutes BETWEEN 1 AND 1440")
@Builder
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ActorWakeConfig {

    /** A wake is worth sending at most this often per actor, in minutes. */
    public static final int DEFAULT_WINDOW_MINUTES = 10;
    public static final int MIN_WINDOW_MINUTES = 1;
    public static final int MAX_WINDOW_MINUTES = 1440;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Set once by the service; the row is addressed by actor, so it never moves. */
    @Column(name = "actor_id", nullable = false, unique = true)
    private Long actorId;

    /** Which module delivers: {@code webhook}, {@code dsh}. Not a CHECK — see the class doc. */
    @Column(name = "adapter_type", nullable = false, length = 32)
    private String adapterType;

    /**
     * Where to deliver. Free-form because each adapter interprets it: the generic
     * webhook takes a URL, the DSH adapter takes a template with {@code {sessionId}}.
     */
    @Column(name = "url_template", nullable = false, length = 512)
    private String urlTemplate;

    /** Optional HMAC secret for adapters that sign. Never returned by the API. */
    @Column(name = "secret", length = 255)
    private String secret;

    /**
     * WI 104 (follow-up WIKI4AI-218): the same secret encrypted at rest
     * (AES-256-GCM envelope, base64 — see {@code WakeSecretCrypto}). When this
     * column holds a value, {@code secret} is NULL: the plaintext column exists
     * only for rows written before encryption, until the startup backfill moves
     * them. Never returned by the API, like its plaintext twin.
     */
    @Column(name = "secret_ciphertext", length = 1024)
    private String secretCiphertext;

    /**
     * Adapter-specific parameters as JSON text — for the DSH adapter
     * {@code {"sessionId": "..."}}. Never holds a secret: the secret has its own
     * write-only column, because a parameter blob is shown in the UI.
     */
    @Column(name = "params", length = 255)
    private String params;

    @Column(name = "window_minutes", nullable = false)
    private int windowMinutes;

    /**
     * Which inbox happenings are worth a wake, comma-separated. Empty means the
     * default of WIKI4AI-218: {@code mention, decision, blocker, handoff, lease_reaped}.
     * Kept as text rather than a CHECK because WIKI4AI-225 will grow the vocabulary
     * and a CHECK would make every new kind a migration.
     */
    @Column(name = "policy_kinds", length = 255)
    private String policyKinds;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "last_cursor", length = 255)
    private String lastCursor;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
        if (windowMinutes <= 0) {
            windowMinutes = DEFAULT_WINDOW_MINUTES;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
