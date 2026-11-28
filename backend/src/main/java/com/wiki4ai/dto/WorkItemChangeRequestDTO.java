package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Vstup {@code POST /api/v1/work-items/{id}/changes} (WIKI4AI-230).
 *
 * <p>Natural key je na vstupe zámerne: {@code provider} + {@code projectRef} +
 * {@code iid} je to, čo mení vonkajší svet — rovnaké MR má vždy ten istý kľúč.
 * {@code id} pridelujeme my, takže ho klient nemôže poznať skôr, než riadok
 * existuje.
 *
 * <p>Stav MR ({@code state}, {@code ciStatus}, {@code hasConflicts},
 * {@code behindMain}) tu nie je: to nie je úmysel človeka, ale zrkadlo cudzieho
 * systému, a mení ho iba {@code …/changes/{changeId}/mirror}. Registrácia preto
 * nemôže prepísať to, čo práve zistil poller.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemChangeRequestDTO {

    /** 'gitlab' | 'github'; iná hodnota je 400, nie tichý predvolený provider. */
    private String provider;

    /** Cesta projektu vo VCS, napr. {@code services/wiki4ai}. */
    private String projectRef;

    /** Číslo change requestu v projekte (GitLab {@code iid}, GitHub {@code number}). */
    private Long iid;

    /** Voliteľná odkazovateľná URL. */
    private String url;

    /** Vetva zdroja; informatívne, rozhoduje natural key. */
    private String branch;

    /** Cieľová vetva; predvolene {@code main}, rovnako ako migrácia V30. */
    private String targetBranch;

    /** Zmena, na ktorej táto zmena závisí (stack). Vlastná zmena je 400. */
    private Long dependsOnChangeId;
}
