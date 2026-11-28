package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Data Transfer Object of {@code GET /api/v1/actors/{id}/inbox} (WIKI4AI-152).
 *
 * <h2>Why there is one cursor and not four</h2>
 * The inbox reads four streams, and each stream is paginated on its own keyset
 * ({@code id > position}). A client therefore has to send four positions back. They are
 * packed into one opaque string — {@code nextCursor} — so the client has exactly one
 * value to remember and return, and cannot accidentally advance one stream while
 * rewinding another. The encoding and its reasoning are in {@link ActorInboxService}.
 *
 * <h2>{@code items} is chronological, {@code nextCursor} is per-stream</h2>
 * Those two orderings are different on purpose: what a reader wants to see is the order
 * things happened, what a poller needs is a position in each stream. Merging the streams
 * by {@code id} would order a work item against a comment by two numbers that count
 * unrelated things.
 * <p>
 * WIKI4AI-245 groups that chronological list before it is returned — directives first,
 * then questions, then the rest — and the grouping is a property of the list only. The
 * cursor is untouched by it: it is still one keyset position per stream, advanced over the
 * rows scanned. Reordering what a page shows cannot skip a row or rewind a stream.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Inbox aktora: styri prudy, jeden kurzor (WIKI4AI-152)")
public class InboxResponseDTO {

    @Schema(description = "Polozky, chronologicky podla created_at, s id ako tie-break")
    private List<InboxItemDTO> items;

    @Schema(description = "Nepriehladny kurzor pre dalsie volanie. Vrat ho presne tak, ako"
            + " prišiel. Null iba v pripade, ze inbox sa nedá kurzorovat (nestane sa).")
    private String nextCursor;

    @Schema(description = "Limit, ktory sa skutocne pouzil (default 50, strop 50)", example = "50")
    private int limit;

    @Schema(description = "Pocet poloziek v tejto odpovedi (sucet cez styri prudy)")
    private int totalElements;

    /**
     * WIKI4AI-245: koľko položiek stránka <b>neukázala</b>, lebo ich nahradila novšia
     * správa — buď ju menuje kľúč {@code supersedes} (245) alebo starší
     * {@code supersedes_comment_id} (243, ten istý koncept v jednoduchej forme), alebo je
     * staršia ako direktíva {@code resets_queue} toho istého autora. Oba kľúče sú jeden
     * koncept a padajú do jedného počítadla.
     *
     * <p>Pribúda <b>len keď je čo hlásiť</b>: {@code Integer} a {@code NON_NULL} znamenajú,
     * že stránka, ktorá nič nevynechala, má presne štyri kľúče ako pred touto kartou.
     * D-85 dovoľuje pridávať, ale existujúci test
     * ({@code WorkItemCommentRetractIntegrationTest#inboxResponseShapeIsUnchanged}) drží
     * presnú množinu kľúčov odpovede — a presne to je dôvod, prečo nulová hodnota nie je
     * {@code 0}, ale nepritomnosť poľa.
     */
    @Schema(description = "Pocet poloziek, ktore stranka vynechala ako nahradene"
            + " (supersedes / supersedes_comment_id / resets_queue). Nepritomne = nic nebolo"
            + " nahradene.", example = "3")
    private Integer supersededCount;

    /**
     * WIKI4AI-245: koľko položiek stránka neukázala, lebo ich {@code expires_at} už
     * uplynul. Rovnaké pravidlo prírastkovosti ako {@link #supersededCount}.
     */
    @Schema(description = "Pocet poloziek, ktore stranka vynechala ako expirovane"
            + " (expires_at v minulosti). Nepritomne = nic neexpirovalo.", example = "1")
    private Integer expiredCount;
}
