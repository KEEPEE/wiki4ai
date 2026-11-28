package com.wiki4ai.dto;

import lombok.Builder;
import lombok.Data;

/**
 * Výsledok {@code notify} (WIKI4AI-233): {@code created} = riadok v outboxu,
 * {@code suppressed} = tá istá epizóda už nahlásená bola (jeden kanál, nie dva —
 * akceptácia karty). Adresa a typ kanála sa vracajú zámerne: volajúci si overí,
 * že politika smeruje tam, kam má; tajomstvo v odpovedi nie je.
 */
@Data
@Builder
public class NotifyResultDTO {
    private String status;
    private Long notificationId;
    private String role;
    private String channelType;
    private String target;
}
