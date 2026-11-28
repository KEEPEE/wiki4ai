package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.util.Times;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * One row of the wake delivery log (WIKI4AI-218). Rows with outcome {@code coalesced}
 * are the visible proof that the window folded several happenings into one prompt —
 * the question an operator asks first, and the reason the log records decisions not
 * to send as well as sends.
 */
@Getter
@Setter
@NoArgsConstructor
public class WakeDeliveryDTO {

    private Long id;
    private Long actorId;
    private String adapterType;
    private String outcome;
    private int entryCount;
    private String streams;
    private String detail;
    private LocalDateTime createdAt;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    public static WakeDeliveryDTO from(WakeDelivery delivery) {
        WakeDeliveryDTO dto = new WakeDeliveryDTO();
        dto.setId(delivery.getId());
        dto.setActorId(delivery.getActorId());
        dto.setAdapterType(delivery.getAdapterType());
        dto.setOutcome(delivery.getOutcome());
        dto.setEntryCount(delivery.getEntryCount());
        dto.setStreams(delivery.getStreams());
        dto.setDetail(delivery.getDetail());
        dto.setCreatedAt(delivery.getCreatedAt());
        return dto;
    }
}
