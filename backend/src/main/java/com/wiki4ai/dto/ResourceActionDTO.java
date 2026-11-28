package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Response view of one declared action on one edge of a resource's window
 * (WIKI4AI-251 MR2).
 *
 * <h2>Declared, never executed</h2>
 * This DTO is a <b>declaration addressed to an adapter</b>. Wiki stores it and publishes
 * it through {@code GET /api/v1/resources/due-actions}; it does not dial a MAC address,
 * open a shell or post a webhook. Nothing in this response claims that anything happened
 * to a host — there is no "last run", no "exit code", no "ok", because wiki has no
 * evidence for any of them.
 *
 * <h2>{@code kind} decides what {@code payload} must contain</h2>
 * The service validates the payload against its kind before storing it and answers a
 * mismatch with a 400 that names the missing key. The three kinds and their required
 * keys are the whole vocabulary:
 * <ul>
 *   <li>{@code wol} → {@code {"mac": "AA:BB:CC:DD:EE:FF"}}</li>
 *   <li>{@code command} → {@code {"host": "mac-mini.local", "cmd": "pmset sleepnow"}}</li>
 *   <li>{@code webhook} → {@code {"url": "https://adapter.example/hooks/wake"}}</li>
 * </ul>
 * The payload is returned as an object, not as a string, so a caller can read
 * {@code payload.mac} without parsing. It is stored as canonical JSON text.
 *
 * <h2>No instant of its own</h2>
 * There is deliberately no "when does this fire" field here. WHEN is computed from the
 * resource's schedule by {@code ResourceScheduleCalculator} and appears on
 * {@code ResourceDueActionDTO.at}; a copy of the boundary on this row would go stale the
 * moment the schedule or an override changed.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionDTO {

    private Long id;

    private Long resourceId;

    /** The key the caller addressed — echoed so a batch response is self-describing. */
    private String resourceKey;

    /** Which edge of the window this action belongs to: {@code start} or {@code stop}. */
    private String direction;

    /** {@code wol}, {@code command} or {@code webhook}. */
    private String kind;

    /** The kind's own fields, as declared. Never null for a stored action. */
    private Map<String, Object> payload;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** WIKI4AI-221: the same instant as {@code createdAt}, with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    /** WIKI4AI-221: the same instant as {@code updatedAt}, with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }
}
