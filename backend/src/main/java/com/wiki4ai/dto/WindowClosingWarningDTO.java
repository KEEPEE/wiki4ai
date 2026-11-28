package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A window that is closing, attached to an answer that is about to invite a claim
 * (WIKI4AI-251 MR2).
 *
 * <p>This is the same fact the claim gate refuses with — {@code 409 WINDOW_CLOSING} —
 * rendered before the attempt instead of after it. It is deliberately the same
 * computation and the same threshold as the gate
 * ({@link com.wiki4ai.service.WindowClosingService}): a warning computed by a second
 * implementation is a warning that can disagree with the door, and the disagreement is
 * only discovered by an agent that trusted the warning and got refused.
 *
 * <p>Every instant here is rendered through
 * {@link com.wiki4ai.util.Times#utc(java.time.LocalDateTime)} — ISO with seconds and a
 * trailing {@code Z}. There is no naive {@code LocalDateTime} field to pair with a
 * {@code *Utc} twin, because this object exists to be read by a machine that is
 * deciding what to do in the next minute; a second rendering of the same instant would
 * be a second thing to keep in sync and nothing to gain.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Okno, ktoré sa zatvára v dobe, kedy by sa claimoval work item")
public class WindowClosingWarningDTO {

    @Schema(description = "Čie okno sa zatvára: 'actor' | 'resource'",
            example = "actor")
    private String subject;

    @Schema(description = "ID subjektu — actorId alebo resourceId")
    private Long subjectId;

    @Schema(description = "Handle aktéra alebo kľúč zdroja, aby sa dal pomenovať")
    private String name;

    @Schema(description = "Kedy sa okno zatvára, ISO UTC so sekundami a 'Z'",
            example = "2026-11-23T09:10:00Z")
    private String closesAtUtc;

    @Schema(description = "Koľko minút na to ešte je (zaokrúhlené nadol)")
    private long minutesLeft;

    @Schema(description = "Prah, od ktorého sa claim odmieta; "
            + "wiki4ai.availability.window-closing-minutes")
    private int thresholdMinutes;

    @Schema(description = "ID rezervácie, ak ide o zdroj — čo sa má uvoľniť alebo "
            + "predĺžiť; null pri okne aktéra")
    private Long reservationId;

    @Schema(description = "Čo sa stane, ak sa napriek tomu claimne: "
            + "409 WINDOW_CLOSING, a kde sa okno predĺži")
    private String consequence;
}
