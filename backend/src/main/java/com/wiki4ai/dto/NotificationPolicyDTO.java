package com.wiki4ai.dto;

import lombok.Builder;
import lombok.Data;

/** Politika projektu (WIKI4AI-233): ktorý typ udalosti ide ktorej role. */
@Data
@Builder
public class NotificationPolicyDTO {
    private Long id;
    private Long projectId;
    private String eventType;
    private String role;
    private String createdAtUtc;
}
