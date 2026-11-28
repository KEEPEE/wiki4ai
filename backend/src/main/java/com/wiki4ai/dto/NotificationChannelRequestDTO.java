package com.wiki4ai.dto;

import lombok.Data;

/** Vstup pre Upsert kanála (WIKI4AI-233): role + typ + cieľ; {@code enabled} voliteľné. */
@Data
public class NotificationChannelRequestDTO {
    private String role;
    private String channelType;
    private String target;
    private Boolean enabled;
}
