package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Response of the wake configuration endpoints (WIKI4AI-218).
 *
 * <p>The secret is never here. {@code secretSet} says whether one is configured,
 * which is all an operator needs to know and the only thing that can be safely shown
 * in a UI.</p>
 */
@Getter
@Setter
@NoArgsConstructor
public class ActorWakeConfigDTO {

    private Long actorId;
    private String handle;
    private String adapterType;
    private String urlTemplate;
    private int windowMinutes;
    private boolean enabled;
    private String policyKinds;
    private String params;
    private String lastCursor;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private boolean secretSet;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }
}
