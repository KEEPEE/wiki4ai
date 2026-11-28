package com.wiki4ai.dto;

import lombok.Data;

/**
 * Jediné, čo agent volá (WIKI4AI-233): {@code notify(kind, text)} — kam to ide,
 * rozhoduje politika projektu, nie agent. {@code workItemId} a {@code dedupKey}
 * sú voliteľné: kľúč je pamäť epizódy (vzor 239), bez neho sa netlmí.
 */
@Data
public class NotifyRequestDTO {
    private String kind;
    private String text;
    private Long workItemId;
    private String dedupKey;
}
