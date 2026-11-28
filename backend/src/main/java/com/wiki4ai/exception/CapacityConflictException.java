package com.wiki4ai.exception;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * WIKI4AI-219: a reservation was refused because the resource is enabled but the free
 * slots do not fit what was asked for.
 *
 * <p>Mapped to 409 by {@code GlobalExceptionHandler}. The status is what it always was;
 * what this class adds is the part a caller could not act on before. "requested 2,
 * available 1" tells an agent that it lost, not what to do next — and the only useful
 * next step is to wait for a holding to end or to ask for fewer slots. Both need the
 * holdings, so the exception carries them: who holds the capacity, how much, and until
 * when.
 *
 * <p>The message is passed in rather than built here, and it is the exact sentence
 * {@code ResourceService.reserve} has always thrown. D-85: an existing response text is
 * not edited, only added to.
 *
 * <p>{@link #getUntil()} is the LATEST expiry among the live holdings, i.e. the moment
 * after which the whole resource is certainly free again. It is deliberately NOT "the
 * moment a slot will be free for you": somebody else can take what frees up first, and
 * a new holding can extend how long the resource stays busy.
 *
 * <p>It extends {@link IllegalArgumentException}, not {@link RuntimeException}, and that
 * is a compatibility fact rather than a taste: {@code ResourceService.reserve} threw an
 * {@code IllegalArgumentException} from this branch from the first day, and callers of
 * the service — {@code ReservationAtomicityIntegrationTest} above all, which counts a
 * lost race by catching exactly that type — already treat it as "this attempt got 409".
 * A sibling of {@code VaultV2ConflictException} here would have made those callers see a
 * new, unclassified exception. {@code GlobalExceptionHandler} still answers through its
 * dedicated {@code @ExceptionHandler(CapacityConflictException.class)}, because Spring
 * picks the most specific handler; the generic {@code IllegalArgumentException} one
 * stays as the fallback it was.
 */
public class CapacityConflictException extends IllegalArgumentException {

    /** One live holding of the contested resource. */
    public record Holder(Long actorId, String handle, int slots, LocalDateTime expiresAt) {
    }

    private final String resourceKey;
    private final int requestedSlots;
    private final int availableSlots;
    private final List<Holder> holders;

    public CapacityConflictException(String message, String resourceKey, int requestedSlots,
                                     int availableSlots, List<Holder> holders) {
        super(message);
        this.resourceKey = resourceKey;
        this.requestedSlots = requestedSlots;
        this.availableSlots = availableSlots;
        this.holders = List.copyOf(holders);
    }

    public String getResourceKey() {
        return resourceKey;
    }

    public int getRequestedSlots() {
        return requestedSlots;
    }

    public int getAvailableSlots() {
        return availableSlots;
    }

    /**
     * The holdings that are the reason there is no room. Empty only when the ledger is
     * inconsistent — a counter above the sum of the live reservations — which is a fact
     * worth seeing rather than hiding behind a fabricated name.
     */
    public List<Holder> getHolders() {
        return holders;
    }

    /**
     * The latest {@code expiresAt} of the live holdings, or null when none could be
     * named. After that instant every current holding has passed its TTL and the TTL
     * reaper has taken its slots back, so the resource is certainly free in full.
     */
    public LocalDateTime getUntil() {
        return holders.stream()
                .map(Holder::expiresAt)
                .filter(Objects::nonNull)
                .max(LocalDateTime::compareTo)
                .orElse(null);
    }
}
