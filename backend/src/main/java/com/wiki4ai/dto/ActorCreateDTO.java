package com.wiki4ai.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Data Transfer Object for creating a new actor (WIKI4AI-131).
 * Used exclusively for POST /api/v1/actors requests.
 * <p>
 * The owner is always the authenticated caller — {@code ownerUserId} is set by
 * the service, never accepted from the request body.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorCreateDTO {

    /**
     * Globally unique handle. Lowercase/uppercase letters, digits, dot, dash
     * and underscore. The service normalizes it to lowercase; a handle that is
     * already taken is rejected with 409 Conflict.
     */
    @NotBlank(message = "Actor handle is required")
    @Size(max = 64, message = "Actor handle must be at most 64 characters")
    @Pattern(regexp = "[A-Za-z0-9._-]+", message = "Actor handle may contain only letters, digits, dot, dash and underscore")
    private String handle;

    /** Optional human-friendly name. */
    @Size(max = 128, message = "Display name must be at most 128 characters")
    private String displayName;

    /** 'agent' (default) | 'human' | 'service'. */
    @Size(max = 16, message = "Kind must be at most 16 characters")
    private String kind;

    /** Optional label for built-in/system actors. */
    @Size(max = 128, message = "System label must be at most 128 characters")
    private String systemLabel;

    /** Free-form capabilities (comma-separated tags or JSON). */
    private String capabilities;

    /** Optional callback URL. */
    @Size(max = 512, message = "Webhook URL must be at most 512 characters")
    private String webhookUrl;

    /** 'active' (default) | 'paused' | 'archived'. */
    @Size(max = 16, message = "Status must be at most 16 characters")
    private String status;

    // ── Runtime profile (WIKI4AI-224) ─────────────────────────────────────────
    // All optional: an actor registered before V39 and a caller sending the old body
    // are both valid actors. `harnessType` has no pattern and no allowed-value list —
    // the vocabulary of harnesses is not closed.

    /** What hosts this agent. Free-form. */
    @Size(max = 64, message = "Harness type must be at most 64 characters")
    private String harnessType;

    /** Where this agent answers from. At most 512 characters. */
    @Size(max = 512, message = "Endpoint must be at most 512 characters")
    private String endpoint;

    /** Which model this agent drives. */
    @Size(max = 128, message = "Model must be at most 128 characters")
    private String model;

    /** Context window in tokens. Absent means "not stated" — it is not 0. */
    private Integer contextWindow;

    /** How much concurrent work it can hold. Absent means 1. */
    @Min(value = 1, message = "Capacity must be at least 1")
    private Integer capacity;

    /** Opaque reference to the live session of that environment. At most 128 characters. */
    @Size(max = 128, message = "Session reference must be at most 128 characters")
    private String sessionRef;
}
