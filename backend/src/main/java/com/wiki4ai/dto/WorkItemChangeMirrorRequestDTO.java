package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Vstup {@code POST …/work-items/{id}/changes/{changeId}/mirror} (WIKI4AI-230).
 *
 * <p>Prečo samostatný endpoint a nie PUT na zmene: zmena má dve polovice s rôznym
 * pôvodom — identitu píše človek pri registrácii, zrkadlo píše systém, ktorý sa
 * pozerá na VCS. Jeden PUT by umožnil prepísať identitu odpoveďou pollera a tým
 * rozbiť natural key, podľa ktorého sa poller sám nájde.
 *
 * <p>Všetky polia sú voliteľné: poller, ktorý pozná len {@code ciStatus}, pošle len
 * {@code ciStatus}. Prázdne teliesko nie je „vymaž všetko", ale „žiadna zmena" —
 * presne to, čo sa stane, keď VCS nepovedal nič nové.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemChangeMirrorRequestDTO {

    /** 'opened' | 'merged' | 'closed'; iná hodnota je 400. */
    private String state;

    /** 'unknown' | 'running' | 'success' | 'failed'; iná hodnota je 400. */
    private String ciStatus;

    /** Zlúčiteľnosť hlásená VCS. */
    private Boolean hasConflicts;

    /** O koľko commitov zaostáva zmena za cieľovou vetvou; záporná hodnota je 400. */
    private Integer behindMain;
}
