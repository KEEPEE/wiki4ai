package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.model.ActorAlert;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One alert the platform raised for an agent (WIKI4AI-232). This is what the watchdog
 * and, in WIKI4AI-233, the notification channels read — the card's acceptance is that
 * a failed compaction produces a readable record <em>before</em> the session dies, so
 * the sentence telling the reader what to do travels with the row.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorAlertDTO {

    private Long id;
    private Long actorId;

    /** Which rule fired: {@code context_high} or {@code compaction_repeated}. */
    private String ruleKey;

    /** What happened and what to do about it — written once, by the rule. */
    private String detail;

    /** False while nobody has dealt with it. */
    private boolean resolved;

    private LocalDateTime createdAt;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    public static ActorAlertDTO from(ActorAlert alert) {
        return ActorAlertDTO.builder()
                .id(alert.getId())
                .actorId(alert.getActorId())
                .ruleKey(alert.getRuleKey())
                .detail(alert.getDetail())
                .resolved(alert.isResolved())
                .createdAt(alert.getCreatedAt())
                .build();
    }
}
