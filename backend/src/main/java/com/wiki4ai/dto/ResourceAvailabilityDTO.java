package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response view of a resource's availability schedule (WIKI4AI-251 MR1).
 *
 * <h2>{@code configured=false} is a fact, not a missing thing</h2>
 * A resource with no schedule answers 200 with {@code configured=false} and null
 * {@code days}/{@code from}/{@code to}/{@code tz}. It is not a 404: 404 on these
 * endpoints means one thing only — the resource key does not exist. "No schedule" is the
 * state every resource was in before this story existed, and it means the resource is
 * available around the clock (see {@code ResourceScheduleDTO}).
 *
 * <h2>{@code days}, {@code from}, {@code to} come back as written</h2>
 * The service normalises case and whitespace and stores the result; it does not
 * re-encode a range into a list of days. A caller who wrote {@code Mon-Fri} reads
 * {@code Mon-Fri} back. {@code from}/{@code to} are canonical {@code HH:mm} (seconds
 * appear only when non-zero), which is the form the parser accepts.
 *
 * <h2>Time fields</h2>
 * {@code createdAt}/{@code updatedAt} are {@link LocalDateTime} on a TIMESTAMP column
 * (SPEC rule 11b) with the WIKI4AI-221 {@code ...Utc} twin. {@code from}/{@code to} are
 * deliberately <em>not</em> instants and have no UTC twin: they are wall-clock times of
 * day in {@code tz}, and converting them to UTC would be a different instant every
 * summer. The zone they belong to is stated by {@code tz}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceAvailabilityDTO {

    private Long resourceId;

    /** The key the caller addressed — echoed so a batch response is self-describing. */
    private String resourceKey;

    /** False when the resource has no schedule; the schedule fields are then null. */
    private Boolean configured;

    private String days;

    /** Wall-clock open in {@code tz}, canonical {@code HH:mm}. */
    private String from;

    /** Wall-clock close in {@code tz}, exclusive. Before {@code from} means it crosses midnight. */
    private String to;

    /** IANA zone id the window is read in. */
    private String tz;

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
