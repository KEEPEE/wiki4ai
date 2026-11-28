package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response view of one temporary override (WIKI4AI-251 MR1).
 *
 * <p>{@code fromAt}/{@code toAt} are instants, so unlike the recurring window they are
 * stored and returned in UTC — the naive field plus its WIKI4AI-221 {@code ...Utc} twin,
 * the same pair every other timestamp on this API uses. A caller who sent a naive local
 * time reads back the UTC instant it became; that is the whole point of the twin.
 *
 * <p>{@code active} answers "is this override deciding anything right now" — true while
 * {@code fromAt <= now < toAt}. An override that has expired stays in the response as
 * history; it is not deleted, and it is not applied.
 *
 * <h2>{@code mode} and {@code status} are two different facts</h2>
 * {@code mode} is the direction the exception states: {@code on} (available for the
 * window) or {@code off} (not available). It is what the schedule computation applied,
 * and it is the field a caller branches on. {@code status} is the activity of the row:
 * {@code open} while it is a live exception, {@code closed} once somebody closes it out —
 * which MR1 has no operation to do, so every row reads {@code open}.
 *
 * <p>{@code status} is what the field called {@code state} used to be. That name carried
 * the direction, and the direction has now moved to {@code mode}; leaving the old name
 * behind would have kept one word meaning two things. The rename is deliberate and
 * happens before this MR merged, while the field has no consumers yet.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceOverrideDTO {

    private Long id;

    private Long resourceId;

    private String resourceKey;

    private LocalDateTime fromAt;

    private LocalDateTime toAt;

    /** {@code on} or {@code off} — the direction this window states. */
    private String mode;

    /** {@code open} or {@code closed} — activity of the row, never its direction. */
    private String status;

    private String note;

    /** Whether {@code now} falls inside this window. */
    private Boolean active;

    private LocalDateTime createdAt;

    /** WIKI4AI-221: {@code fromAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getFromAtUtc() {
        return Times.utc(this.fromAt);
    }

    /** WIKI4AI-221: {@code toAt} with an explicit zone — also its expiry. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getToAtUtc() {
        return Times.utc(this.toAt);
    }

    /** WIKI4AI-221: {@code createdAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
