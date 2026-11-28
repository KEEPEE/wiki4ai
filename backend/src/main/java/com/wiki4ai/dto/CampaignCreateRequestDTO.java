package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Request body of {@code POST /campaigns} (WIKI4AI-236): the unique campaign name. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Vytvorenie kampane")
public class CampaignCreateRequestDTO {

    @Schema(description = "Názov kampane, globálne unikátny (napr. 'myhood', 'wiki4ai').",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;
}
