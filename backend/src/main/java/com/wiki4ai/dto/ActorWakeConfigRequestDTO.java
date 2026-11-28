package com.wiki4ai.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Request body of {@code PUT /api/v1/actors/{handle}/wake} (WIKI4AI-218).
 *
 * <p>{@code secret} is write-only by construction: the response DTO never echoes it,
 * it only reports {@code secretSet}. A blank value therefore means "leave the stored
 * secret alone" rather than "erase it", because a client that reads the configuration
 * cannot know what to write back.</p>
 */
@Getter
@Setter
@NoArgsConstructor
public class ActorWakeConfigRequestDTO {

    private String adapterType;
    private String urlTemplate;
    private String secret;
    private Integer windowMinutes;
    private Boolean enabled;
    private String policyKinds;
    /** Adapter parameters as JSON text, e.g. {"sessionId":"..."}. */
    private String params;
}
