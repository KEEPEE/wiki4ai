package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request payload of {@code POST /api/v1/queue/reorder} (WIKI4AI-237).
 * <p>
 * {@code itemIds} is the desired relative order of the named items inside one
 * project. Items not named keep their relative order and land after the named
 * ones. The order is not a new storage: it is laid down as the {@code queue:}
 * label positions of WIKI4AI-244 through the existing queue-set write, which is
 * exactly the card's rule that moving in the stack goes through the 244 labels
 * and endpoints — no new ordering column, no new ordering field in any body.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QueueReorderRequestDTO {

    private Long projectId;

    private List<Long> itemIds;
}
