package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /campaigns/{id}/dependencies} (WIKI4AI-236):
 * this campaign waits for {@code dependsOnCampaignId} ("wiki4ai až po myhood").
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Závislosť kampane na inej kampani")
public class CampaignDependencyRequestDTO {

    @Schema(description = "ID kampane, ktorá musí byť done skôr.",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private Long dependsOnCampaignId;
}
