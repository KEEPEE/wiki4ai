package com.wiki4ai.dto;

import lombok.Data;

/** Vstup pre Upsert politiky (WIKI4AI-233): eventType + role. */
@Data
public class NotificationPolicyRequestDTO {
    private String eventType;
    private String role;
}
