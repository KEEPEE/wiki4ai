package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object representing an actor assigned to a project
 * (WIKI4AI-132). Used in the responses of
 * {@code /api/v1/projects/{projectId}/actors}. Mirrors the columns of the V16
 * {@code project_actors} table.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectActorDTO {

    private Long id;

    /** Id of the project the actor is assigned to. */
    private Long projectId;

    /** Id of the assigned actor. */
    private Long actorId;

    /** 'viewer' | 'worker' | 'planner' | 'admin'. */
    private String role;

    /**
     * WIKI4AI-228 (D-97): 'owner' | 'director' | 'manager' | 'worker' | 'reviewer' |
     * 'observer', or null when the actor carries no alias. Pribúda **vedľa** poľa
     * {@code role}, nie namiesto neho — D-85 zakazuje meniť existujúce pole a D-97
     * znie: „API vracia pôvodnú rolu a alias len pridáva do nového poľa.“ Alias
     * nemení schopnosti: {@code role} je stále jediné, čo kontroly oprávnení čítajú.
     */
    private String roleAlias;

    private LocalDateTime createdAt;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

}
