package com.wiki4ai.dto;

import lombok.Builder;
import lombok.Data;

/**
 * Kanál projektu (WIKI4AI-233): kam chodia udalosti za rolu. Čas je len v ISO s {@code Z}
 * (WIKI4AI-221 — na novom DTO už naivné pole vôbec nie je).
 */
@Data
@Builder
public class NotificationChannelDTO {
    private Long id;
    private Long projectId;
    private String role;
    private String channelType;
    /** Adresa adresaťa — karta ju pripúšťa ako verejnú; tajomstvo tu byť nesmie. */
    private String target;
    private boolean enabled;
    private String createdAtUtc;
    private String updatedAtUtc;
}
