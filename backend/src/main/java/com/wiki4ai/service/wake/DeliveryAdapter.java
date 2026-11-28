package com.wiki4ai.service.wake;

import com.wiki4ai.model.ActorWakeConfig;

/**
 * A way of reaching an idle agent (WIKI4AI-225: adapters are modules).
 *
 * <h2>Why an interface at all</h2>
 * The card's acceptance is "switching an actor from adapter A to B is a configuration
 * change and nothing else". That is only true if the decision of *whether* to wake
 * (policy, coalescing window, the log) lives in one place and the adapters only know
 * *how* to deliver. An adapter that also decided when to fire would make the switch a
 * rewrite, which is exactly the coupling WIKI4AI-218 was split out of WIKI4AI-225 to
 * avoid.
 *
 * <h2>What an adapter must never do</h2>
 * It must not consult the inbox, the actor's presence, or the clock. It gets a message
 * and a config, and it reports what happened.
 */
public interface DeliveryAdapter {

    /** The value stored in {@code actor_wake_configs.adapter_type}. */
    String type();

    /**
     * Deliver one wake. Implementations return rather than throw for expected
     * failures (unreachable endpoint, rejected by the harness) — the caller logs the
     * outcome and the next tick retries. A throw is reserved for a configuration that
     * cannot be attempted at all.
     */
    DeliveryResult deliver(ActorWakeConfig config, WakeMessage message);

    /** Outcome of one attempt. {@code detail} is operator-facing and must not contain secrets. */
    record DeliveryResult(String outcome, String detail) {
    }

    /**
     * One wake message. {@code text} is what the agent will read; {@code entryCount}
     * and {@code streams} say what it is waiting for, so a single prompt can cover
     * five comments without the agent having to guess how much arrived.
     */
    record WakeMessage(String text, int entryCount, String streams) {
    }
}
