package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * The answer of {@code GET /projects/{id}/actors/me/next} (WIKI4AI-244): the first
 * queue entry the actor may take, and the entries the scan passed over with the
 * reason each was skipped.
 * <p>
 * The skipped list is not decoration. "First claimable" is only auditable if the
 * caller can see what came before it and why it lost — without it, a queue whose
 * head is a claimed item looks like a queue whose head is the second item, and the
 * director cannot tell a working queue from a stuck one.
 * <p>
 * When the scan finds nothing, there is no DTO: the endpoint answers 204 and the
 * director is notified through the inbox (see {@code WorkItemQueueService}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Ďalšia položka fronty pre volajúceho actora")
public class WorkItemNextDTO {

    @Schema(description = "ID projektu")
    private Long projectId;

    @Schema(description = "ID actora, ktorého fronta sa čítala")
    private Long actorId;

    @Schema(description = "Poradie vrátené položky vo fronte")
    private int position;

    @Schema(description = "Dĺžka fronty vrátane preskočených položiek")
    private int queueSize;

    @Schema(description = "Položky pred vrátenou položkou, ktoré scan preskočil, s dôvodom")
    private List<WorkItemQueueEntryDTO> skipped;

    @Schema(description = "Work item, ktorý si má actor vziať")
    private WorkItemDTO item;

    /**
     * WIKI4AI-251 MR2: okno, ktoré sa zatvára v dobe, kedy táto odpoveď pozýva claimnúť.
     *
     * <p>Položka sa vráti aj s varovaním — 200 ostáva 200. Zameniť "fronta je plná
     * work itemov, len sa zatvára okno" za 204 by znamenalo poslať riaditeľovi udalosť
     * "fronta prázdna" a nechať ho rozhodovať o work itemoch, ktoré nikoho nebolia.
     * Pole je aditívne: starý klient ho prehliadne a správa sa presne ako predtým.
     */
    @Schema(description = "Varovanie, že claim tejto položky by bol odmietnutý "
            + "409 WINDOW_CLOSING — okno aktéra alebo zdroja, ktorý položka drží, "
            + "sa zatvára v prahu. Null, ak sa nič nezatvára.")
    private WindowClosingWarningDTO windowClosing;
}
