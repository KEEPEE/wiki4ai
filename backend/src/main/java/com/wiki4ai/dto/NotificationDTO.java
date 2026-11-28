package com.wiki4ai.dto;

import lombok.Builder;
import lombok.Data;

/** Riadok outboxu (WIKI4AI-233) — to, čo si vyzdvihne externý odosielateľ. */
@Data
@Builder
public class NotificationDTO {
    private Long id;
    private Long projectId;
    private Long workItemId;
    private String eventType;
    private String role;
    private String channelType;
    private String target;
    private String body;
    private String dedupKey;
    private String status;
    private String createdAtUtc;
    private String sentAtUtc;

    /** Mapper cez Times, aby naivný čas nevychádzal na drôt bez dvojníka. */
    public static NotificationDTO from(com.wiki4ai.model.Notification n) {
        return NotificationDTO.builder()
                .id(n.getId())
                .projectId(n.getProjectId())
                .workItemId(n.getWorkItemId())
                .eventType(n.getEventType())
                .role(n.getRole())
                .channelType(n.getChannelType())
                .target(n.getTarget())
                .body(n.getBody())
                .dedupKey(n.getDedupKey())
                .status(n.getStatus())
                .createdAtUtc(com.wiki4ai.util.Times.utc(n.getCreatedAt()))
                .sentAtUtc(com.wiki4ai.util.Times.utc(n.getSentAt()))
                .build();
    }
}
