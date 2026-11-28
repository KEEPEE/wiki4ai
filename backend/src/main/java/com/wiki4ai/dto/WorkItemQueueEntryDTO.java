package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * One entry of an actor's work queue (WIKI4AI-244): a work item at a position,
 * plus whether {@code workitem_next} would hand it out right now and, when it
 * would not, why not.
 * <p>
 * {@code reason} is the answer to the question the queue exists to stop asking:
 * an entry skipped by the scan says so in one line ({@code status=claimed},
 * {@code after:WIKI4AI-9 is ready}) instead of leaving the manager to diff the
 * board by hand.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Položka fronty work itemov pre actora")
public class WorkItemQueueEntryDTO {

    @Schema(description = "Poradie vo fronte, 1-založené", example = "1")
    private int position;

    @Schema(description = "ID work itemu")
    private Long itemId;

    @Schema(description = "Titulok work itemu")
    private String title;

    @Schema(description = "Stav work itemu")
    private String status;

    @Schema(description = "True keď by next vrátil práve túto položku")
    private boolean claimable;

    @Schema(description = "Prečo next položku preskočil; null keď je claimable")
    private String reason;
}
