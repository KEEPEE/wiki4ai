package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Request body of {@code POST /campaigns/{id}/items} (WIKI4AI-236). */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Pridanie work itemu do kampane")
public class CampaignItemRequestDTO {

    @Schema(description = "ID work itemu, ktorý sa stáva položkou kampane.",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private Long workItemId;
}
