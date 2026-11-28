package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Response view of both declared actions of one resource (WIKI4AI-251 MR2) — the body of
 * {@code GET /api/v1/resources/{key}/actions}.
 *
 * <h2>A resource with no actions answers 200 with two nulls</h2>
 * Not 404: 404 on this endpoint means one thing only, that the resource key does not
 * exist. Declaring no action is the state every resource was in before this story
 * existed, and it is a fact a caller has to be able to tell apart from a mistake.
 *
 * <h2>What is not here</h2>
 * No "last executed", no "next execution attempted", no success flag. Wiki never runs
 * these actions, so it has nothing honest to report about a run. The moment an adapter
 * starts reporting results, that is a new endpoint with its own contract — not a field
 * bolted onto this one.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionsDTO {

    private Long resourceId;

    /** The key the caller addressed — echoed so a batch response is self-describing. */
    private String resourceKey;

    /** The action of the window's open edge, or null when none is declared. */
    private ResourceActionDTO onStart;

    /** The action of the window's close edge, or null when none is declared. */
    private ResourceActionDTO onStop;
}
