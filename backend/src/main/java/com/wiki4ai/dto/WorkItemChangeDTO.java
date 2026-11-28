package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.model.WorkItemChange;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Odpoveď {@code …/work-items/{id}/changes} (WIKI4AI-230).
 *
 * <p>{@code naturalKey} ({@code provider:projectRef!iid}) nie je pomôcka pre
 * čitateľa: je to ten istý kľúč, podľa ktorého poller hľadá riadok, ktorý práve
 * číta. Kto číta odpoveď, má tým identifikátor, aký by použil na ďalší
 * {@code mirror} — bez ručného skladania a možnosti pomýliť sa v ňom.
 *
 * <p>Dvojníky času (WIKI4AI-221): {@code createdAt} a {@code updatedAt} sú naivné
 * {@code LocalDateTime}, lebo schema ich uchováva naivne (TIMESTAMP, nie
 * TIMESTAMPTZ — pravidlo 11b špecifikácie). Na drôt preto idú aj
 * {@code createdAtUtc} a {@code updatedAtUtc} ako odvodzované gettere cez
 * {@link Times#utc(LocalDateTime)}. Nie sú to ďalšie stĺpce, takže sa nemôžu
 * rozísť s databázou, a sú {@code READ_ONLY}, aby ich klient nemohol poslať späť
 * a podviesť zápis. Null znamená „zmena ešte nebola zrkadlená", nie čas nula.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemChangeDTO {

    private Long id;
    private Long workItemId;
    private String provider;
    private String projectRef;
    private Long iid;
    private String url;
    private String branch;
    private String targetBranch;
    private String state;
    private String ciStatus;
    private Boolean hasConflicts;
    private Integer behindMain;
    private Long dependsOnChangeId;
    private String naturalKey;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** Zmeny, ktoré čakajú na túto (spätná hrana stacku); prázdne pole, ak nikto. */
    private Long[] blocksChangeIds;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }

    /**
     * Mapovanie bez skrytých prekvapení: {@code blocksChangeIds} nikdy nie je
     * null, lebo „nikto nečaká" je iná odpoveď ako „neviem".
     */
    public static WorkItemChangeDTO from(WorkItemChange change, Long[] blocks) {
        return WorkItemChangeDTO.builder()
                .id(change.getId())
                .workItemId(change.getWorkItemId())
                .provider(change.getProvider())
                .projectRef(change.getProjectRef())
                .iid(change.getIid())
                .url(change.getUrl())
                .branch(change.getBranch())
                .targetBranch(change.getTargetBranch())
                .state(change.getState())
                .ciStatus(change.getCiStatus())
                .hasConflicts(change.isHasConflicts())
                .behindMain(change.getBehindMain())
                .dependsOnChangeId(change.getDependsOnChangeId())
                .naturalKey(change.naturalKey())
                .createdAt(change.getCreatedAt())
                .updatedAt(change.getUpdatedAt())
                .blocksChangeIds(blocks == null ? new Long[0] : blocks)
                .build();
    }
}
