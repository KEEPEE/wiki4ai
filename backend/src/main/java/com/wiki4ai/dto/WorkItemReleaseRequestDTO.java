package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Body of {@code POST /api/v1/work-items/{id}/release} (WIKI4AI-215).
 *
 * <p>{@code reason} is the whole point of the endpoint: the item is going back to a
 * shared pool, and the next holder needs to know why it is free. It is required, and
 * the service answers a blank or missing one with 400 rather than substituting a
 * default sentence — a generated "released" would be a statement nobody made.
 *
 * <p>There is no {@code actorId} and there never will be one: the holder is the actor
 * of the verified credential. A body field naming the actor would be a way to release
 * somebody else's item, which is stealing work dressed up as returning it.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
@Schema(description = "Uvolnenie work itemu drzitelom; reason je povinny a chyba 400, ak chba")
public class WorkItemReleaseRequestDTO {

    @Size(max = 2000, message = "Reason must be at most 2000 characters")
    @Schema(description = "Pre sa uloha vracia do poolu (povinny)",
            example = "Cakam na OK druheho manaizera k migracii, beriem inú kartu.")
    private String reason;
}
