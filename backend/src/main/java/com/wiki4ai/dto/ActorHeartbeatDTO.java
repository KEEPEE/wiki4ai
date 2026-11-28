package com.wiki4ai.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Data Transfer Object for an actor heartbeat (WIKI4AI-133).
 * Used exclusively for POST /api/v1/actors/{id}/heartbeat requests.
 * <p>
 * Both fields are optional — a heartbeat with an empty body (or no body at all)
 * is a valid "I am alive" ping. PATCH-like semantics apply when a write happens:
 * a null field leaves the current value unchanged. Inside the throttle window
 * nothing is written at all, so neither field has any effect.
 * <p>
 * <b>Presence vocabulary (WIKI4AI-224).</b> The canonical presence of an actor is
 * one of {@code idle | working | busy | error | offline}. {@code running} is
 * accepted as an alias of {@code working} and is STORED as {@code working}, so two
 * harnesses that name the same state with different words store and read back the
 * same value. {@code error} and {@code offline} are read-side only for now: the
 * CHECK constraint {@code ck_actors_presence_status} of migration V17 lists just
 * {@code idle | working | busy}, so storing either of them needs a migration and
 * the ladder is reserved — a heartbeat that sends one is still a 400, exactly as
 * before this story. {@code offline} is produced by the server instead, derived
 * from the age of {@code last_seen_at} when an actor is read.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorHeartbeatDTO {

    /**
     * Presence status: 'idle' | 'working' | 'busy', or 'running' as an alias of
     * 'working'; null = no change. Wins over {@link #state} when both are sent —
     * this is the field every existing caller uses and it behaves identically.
     */
    @Size(max = 16, message = "Presence status must be at most 16 characters")
    private String status;

    /** Optional free-text note; null = no change. Max 256 characters. */
    @Size(max = 256, message = "Presence note must be at most 256 characters")
    private String note;

    /**
     * WIKI4AI-224: second name for the presence value, for harnesses whose runtime
     * calls it "state". Same vocabulary, same alias folding, same validation as
     * {@link #status}; consulted only when {@code status} is absent or blank.
     */
    @Size(max = 16, message = "Presence state must be at most 16 characters")
    private String state;

    /**
     * WIKI4AI-224: reference of the harness session that sent the heartbeat.
     * <p>
     * <b>Accepted and validated, NOT stored by the heartbeat.</b> The {@code actors}
     * table has had {@code session_ref} since !95 (the runtime profile, V39), but that
     * column is written by create/update — the heartbeat endpoint does not write the
     * runtime profile, and teaching it to would be outside this split. The field is
     * here so the request contract is the one the harnesses already send.
     */
    @Size(max = 128, message = "Session reference must be at most 128 characters")
    private String sessionRef;

    /**
     * WIKI4AI-224: percent of the context window the harness is using, 0..100.
     * Accepted and validated, NOT stored — same reason as {@link #sessionRef}.
     */
    @Min(value = 0, message = "Context usage must be at least 0")
    @Max(value = 100, message = "Context usage must be at most 100")
    private Integer contextUsedPct;
}
