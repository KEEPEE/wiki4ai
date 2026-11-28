package com.wiki4ai.delivery;

import java.util.Optional;

/**
 * WIKI4AI-225 (MR 1): the seam between wiki4ai and one way of reaching an
 * agent — the card's "adaptéry ako samostatné moduly s jednotným rozhraním".
 * Swapping an actor from webhook to CLI to DSH is a configuration change
 * because everything that is NOT the how lives above this interface (policy,
 * coalescing, the log) and everything that is the how lives behind it.
 *
 * <h2>Relation to the existing wake seam (kept, not renamed — D-85)</h2>
 * {@code com.wiki4ai.service.wake.DeliveryAdapter} is WIKI4AI-218's narrower
 * seam: it knows a wake config and returns a bare outcome string. This
 * interface is the 225 generalization of the same idea — an explicit
 * deliverability question, a queryable attempt status, an idempotency key and
 * the log's own status vocabulary. MR 2 makes the wake flow speak through
 * this contract (a bridge over the 218 adapter); nothing existing is renamed
 * or removed.
 *
 * <h2>What this MR deliberately is not</h2>
 * No implementation here reaches a network: no HTTP client, no webhook
 * address, no credential. The only implementation is the deterministic
 * in-memory adapter in the test sources, whose domains sit on the reserved
 * {@code .invalid} TLD. Contract and tests first — reviewable before any
 * secret or transport enters the change request, exactly the WIKI4AI-231
 * split that paid off there.
 *
 * <h2>Failure contract</h2>
 * An undeliverable recipient is an explicit negative
 * ({@link Deliverability#no} / a {@code FAILED} outcome naming the
 * recipient), never a silent skip. An unrecognized harness status stays a
 * readable {@link DeliveryStatus} with its raw word kept. Expected harness
 * refusals return rather than throw; a throw is reserved for a request the
 * adapter cannot even attempt (unknown channel, malformed config).
 */
public interface AgentDeliveryAdapter {

    /** The value stored in {@code actor_wake_configs.adapter_type} for this module. */
    String channel();

    /**
     * Could this recipient receive at all? Asked before any attempt so a
     * dead address is a named answer, not a delivery that goes nowhere.
     */
    Deliverability checkDeliverability(DeliveryRequest request);

    /**
     * Deliver one message. Idempotent by {@code request.idempotencyKey()}:
     * two calls with the same key produce ONE effect; the second returns the
     * first's outcome with {@code duplicate=true} and the same log row.
     */
    DeliveryOutcome deliver(DeliveryRequest request);

    /**
     * What became of the attempt behind {@code idempotencyKey} — the read
     * that lets a retry loop, or an operator, see the recorded result
     * without re-delivering anything. Empty only when no attempt was ever
     * made under that key.
     */
    Optional<DeliveryOutcome> statusOf(String idempotencyKey);
}
