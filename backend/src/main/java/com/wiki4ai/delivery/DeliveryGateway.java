package com.wiki4ai.delivery;

import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * WIKI4AI-225 MR2: the policy that sits ABOVE the adapters — when to send, when
 * not to, and what the log says either way. The adapters only know how.
 *
 * <h2>The order of decisions, and why it is this order</h2>
 * <ol>
 *   <li><b>Idempotency first.</b> A key already in the log is answered from the
 *       log, without touching any channel — that is what makes two runs produce
 *       one effect.</li>
 *   <li><b>The authorizing config.</b> Every delivery names its
 *       {@code actor_wake_configs} row; a missing row is a named failure, not a
 *       skip.</li>
 *   <li><b>Coalescing.</b> Two close deliveries of the SAME message (the digest,
 *       not the text) inside the config's window produce one delivery; the
 *       second is logged {@code coalesced} — the same "when not to send" shape
 *       WIKI4AI-239 proved once-per-episode, and the same window semantics the
 *       218 scheduler uses. A failed attempt consumes the window too: a dead
 *       channel must not be hammered per request either.</li>
 *   <li><b>Deliverability, then the attempt.</b> A negative answer is an
 *       explicit {@code failed} row naming the recipient and the reason.</li>
 * </ol>
 *
 * <h2>No second identity</h2>
 * Every decision here is one row of {@code wake_deliveries} (V33, plus the V45
 * key columns). The inbox and the 218 scheduler flow are untouched: this gateway
 * is the seam MR3 wires the UI and the scheduler onto.
 */
@Service
public class DeliveryGateway {

    private final Map<String, AgentDeliveryAdapter> adapters;
    private final DeliveryLedger ledger;
    private final ActorWakeConfigRepository configs;

    public DeliveryGateway(List<AgentDeliveryAdapter> adapters, DeliveryLedger ledger,
                           ActorWakeConfigRepository configs) {
        this.adapters = adapters.stream().collect(Collectors.toMap(
                AgentDeliveryAdapter::channel, Function.identity()));
        this.ledger = ledger;
        this.configs = configs;
    }

    /** Deliver one request under the policy above. Never throws for expected failures. */
    public DeliveryOutcome deliver(DeliveryRequest request) {
        Optional<DeliveryOutcome> already = ledger.findByKey(request.idempotencyKey());
        if (already.isPresent()) {
            return already.get();
        }

        ActorWakeConfig config = configs.findById(request.wakeConfigId()).orElse(null);
        if (config == null) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "no actor_wake_configs row " + request.wakeConfigId()
                            + " authorizes this delivery");
        }
        // WIKI4AI-225 MR3: the same `enabled` switch the WIKI4AI-218 scheduler
        // honors (its tick iterates `findByEnabledTrueOrderByIdAsc`) gates this
        // door too — one switch, both doors. A disabled configuration is never
        // a silent pass-through here: it is a logged `skipped` row naming the
        // configuration, so the log answers "why did nothing arrive" the same
        // way it answers "why did this arrive".
        if (!config.isEnabled()) {
            return ledger.log(request, WakeDelivery.OUTCOME_SKIPPED,
                    "wake configuration " + config.getId() + " is disabled — delivery is"
                            + " switched off for this actor, nothing was attempted");
        }

        String digest = DeliveryLedger.fingerprint(request.message());
        if (ledger.attemptInsideWindow(config.getActorId(), digest, config.getWindowMinutes())) {
            return ledger.log(request, WakeDelivery.OUTCOME_COALESCED,
                    "the same message was attempted inside the " + config.getWindowMinutes()
                            + " minute window; one delivery, this one coalesced");
        }

        AgentDeliveryAdapter adapter = adapters.get(request.channel());
        if (adapter == null) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "no adapter registered for channel '" + request.channel() + "'");
        }

        Deliverability answer = adapter.checkDeliverability(request);
        if (!answer.deliverable()) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED, answer.reason());
        }
        return adapter.deliver(request);
    }

    /** What became of the key — a read; it never delivers and never logs. */
    public Optional<DeliveryOutcome> statusOf(String idempotencyKey) {
        return ledger.findByKey(idempotencyKey).map(found -> new DeliveryOutcome(
                found.status(), found.detail(), found.attemptedAtUtc(), false, found.deliveryLogId()));
    }
}
