package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * Data Transfer Object of {@code GET /api/v1/actors/{id}/checkpoint-resume} (WIKI4AI-226).
 * <p>
 * Manual conversion — this project does not use MapStruct (SPEC rule 13).
 *
 * <h2>Why the answer carries both the object and the text</h2>
 * The card's acceptance is that a new session in <b>any</b> harness continues from this
 * output with no manual work. A harness that can parse JSON takes {@code checkpoint} —
 * the structured state exactly as it was saved, so nothing ("čo zostáva" above all) is
 * lost in rendering. A harness that only pastes a prompt takes {@code resumeText} — the
 * same state rendered as an opening prompt. One read, both doors, no caller-side assembly.
 *
 * <h2>Versions</h2>
 * A checkpoint is an append-only {@code handoff} comment, so its versions are the
 * comment ids of its history: every save is a new immutable row, {@code commentId} names
 * the newest one, and {@code GET /work-items/{id}/comments} still lists every earlier
 * version. There is no version column because there is nothing to update — the history
 * is the comments table itself (D-105: no migration, detection is behaviour).
 *
 * <h2>Time with a zone</h2>
 * {@code savedAtUtc} is a String with an explicit offset — the WIKI4AI-221 rule that no
 * naive timestamp crosses the wire.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Posledny checkpoint aktora a text pripraveny ako uvodny prompt "
        + "novej relacie (WIKI4AI-226)")
public class CheckpointResumeDTO {

    @Schema(description = "Handle aktora, ktoremu checkpoint patri (to_handle handoffu)")
    private String actorHandle;

    @Schema(description = "Work item, na ktorom bol checkpoint ulozeny")
    private Long workItemId;

    @Schema(description = "Id handoff-komentara s checkpointom. Verzie su id komentarov "
            + "v historii — kazde ulozenie je novy nemenny riadok.")
    private Long commentId;

    @Schema(description = "Cas ulozeneho checkpointu s explicitnou zonou (UTC ISO 8601)")
    private String savedAtUtc;

    @Schema(description = "Sama sekvencia: {goal, done, remaining, next} + volitelne "
            + "{in_progress, open_decisions, binding_rules, doc_links} — presne tak, "
            + "ako bola ulozena (round-trip bez straty)")
    private Map<String, Object> checkpoint;

    @Schema(description = "Text pripraveny ako uvodny prompt pre novu relaciu v "
            + "akomkolvek harnesse — vyrenderovany z checkpointu, ziaden volny text navyse")
    private String resumeText;
}
