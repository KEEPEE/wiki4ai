package com.wiki4ai.exception;

/**
 * WIKI4AI-236 vrstva 2: a work item cannot enter {@code done} because its project
 * defines a definition of done and the item does not meet it.
 *
 * <p>Mapped to <b>422 Unprocessable Entity</b> by {@code GlobalExceptionHandler} —
 * the card's own word for this refusal. 422 and not 409: 409 is WIKI4AI-150's
 * answer to "there is no result comment at all" (a state conflict), and it stays
 * exactly that for every project without a definition. 422 is the answer to a
 * request that was fully understood and whose item simply does not carry what the
 * project's definition demands — the same reasoning WIKI4AI-149 drew for comment
 * payloads. The two statuses need different fixes, so they keep different codes.
 *
 * <p>Like {@link CommentContractException}, this extends {@link RuntimeException}
 * directly, so no exception that used to reach an existing handler can now reach
 * this one — the mapping is an addition, not a re-wiring.
 */
public class DefinitionOfDoneException extends RuntimeException {

    public DefinitionOfDoneException(String message) {
        super(message);
    }
}
