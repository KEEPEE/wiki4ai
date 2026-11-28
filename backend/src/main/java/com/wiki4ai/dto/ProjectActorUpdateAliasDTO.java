package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body for assigning a role alias to an actor in a project
 * (WIKI4AI-228, D-97).
 * <p>
 * {@code roleAlias} is the alias to set. A {@code null} or blank value **clears**
 * the alias — clearing is a first-class operation because moving an alias to
 * another actor requires clearing it from the previous one first (one actor per
 * project per alias).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectActorUpdateAliasDTO {

    /** 'owner' | 'director' | 'manager' | 'worker' | 'reviewer' | 'observer', or null to clear. */
    private String roleAlias;
}
