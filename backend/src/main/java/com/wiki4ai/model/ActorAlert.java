package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * JPA entity of one alert the platform raised for an agent (WIKI4AI-232, migration V41).
 *
 * <h2>What an alert is, and what it is not</h2>
 * It is a record that a rule fired, written at the moment the event that triggered it
 * was stored. It is not a work item and not a task: nobody claims it, nothing moves it
 * through states. {@code resolved} is a flag an operator or the agent can set, not a
 * workflow — which is why the column is a BOOLEAN with a default instead of a status
 * with a CHECK listing states.
 *
 * <h2>Why the recommendation lives in {@code detail}</h2>
 * The card asks that a repeated compaction failure suggest "checkpoint + new session".
 * A suggestion the caller has to look up in another table, or reconstruct from a
 * {@code ruleKey}, is a suggestion that gets skipped. The sentence is written once,
 * here, and every reader — API, inbox, WIKI4AI-233's channels — carries it verbatim.
 *
 * <h2>No CHECK on {@code rule_key}</h2>
 * The rules are configuration (thresholds in {@code application.yml}) and the set of
 * rules is expected to grow with the next card. A CHECK would make every new rule a
 * migration; the vocabulary is the service's, exactly as V33 decided for
 * {@code adapter_type}.
 */
@Entity
@Table(name = "actor_alerts")
@Builder
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ActorAlert {

    /** Context usage above the configured threshold. */
    public static final String RULE_CONTEXT_HIGH = "context_high";

    /** Compaction failed often enough within the configured window. */
    public static final String RULE_COMPACTION_REPEATED = "compaction_repeated";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    /** Which rule fired. Stable token, safe to key a deduplication window on. */
    @Column(name = "rule_key", nullable = false, length = 64)
    private String ruleKey;

    /**
     * Human-readable what happened and what to do about it, written by the rule that
     * fired. NOT NULL on purpose: an alert without a sentence is a code the reader
     * has to decode.
     */
    @Column(name = "detail", nullable = false, length = 512)
    private String detail;

    /** Acknowledgement flag. False = nobody has dealt with it yet. */
    @Column(name = "resolved", nullable = false)
    private boolean resolved;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
