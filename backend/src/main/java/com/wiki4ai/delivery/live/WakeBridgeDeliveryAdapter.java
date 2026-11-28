package com.wiki4ai.delivery.live;

import com.wiki4ai.delivery.AgentDeliveryAdapter;
import com.wiki4ai.delivery.Deliverability;
import com.wiki4ai.delivery.DeliveryLedger;
import com.wiki4ai.delivery.DeliveryOutcome;
import com.wiki4ai.delivery.DeliveryRequest;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.service.wake.DeliveryAdapter;

import java.util.Optional;

/**
 * WIKI4AI-225 MR2: the bridge from the 218 seam to the 225 contract.
 *
 * <h2>Why a bridge and not a rewrite</h2>
 * {@code service.wake.DeliveryAdapter} (WIKI4AI-218) already reaches the live
 * webhook (HMAC-signed) and DSH, and its behaviour is pinned by its own tests.
 * D-85 forbids touching it; the card asks that the new contract speak to the
 * same live channels. So this class translates — it does not re-implement:
 * the legacy adapter still performs the delivery, still returns its own
 * outcome word, and the SAME {@code wake_deliveries} row shape records it.
 *
 * <h2>What the bridge adds around the legacy call</h2>
 * The 225 extras the legacy seam never had: the idempotency key and the
 * message digest on the log row (V45), the explicit deliverability question,
 * and a raw outcome word that survives as {@code DeliveryStatus} even if a
 * future legacy adapter starts answering with a word outside the vocabulary.
 *
 * <h2>What the bridge never changes</h2>
 * The scheduler flow (WakeService → legacy adapter) is untouched and keeps
 * writing its rows exactly as before; the bridge is a second door into the
 * same adapters for the new gateway, not a replacement of the first door.
 */
public class WakeBridgeDeliveryAdapter implements AgentDeliveryAdapter {

    private final DeliveryAdapter legacy;
    private final DeliveryLedger ledger;
    private final ActorWakeConfigRepository configs;

    public WakeBridgeDeliveryAdapter(DeliveryAdapter legacy, DeliveryLedger ledger,
                                     ActorWakeConfigRepository configs) {
        this.legacy = legacy;
        this.ledger = ledger;
        this.configs = configs;
    }

    @Override
    public String channel() {
        return legacy.type();
    }

    @Override
    public Deliverability checkDeliverability(DeliveryRequest request) {
        ActorWakeConfig config = configs.findById(request.wakeConfigId()).orElse(null);
        if (config == null) {
            return Deliverability.no(request.recipient(), "no actor_wake_configs row "
                    + request.wakeConfigId() + " for recipient " + request.recipient());
        }
        if (!channel().equals(config.getAdapterType())) {
            return Deliverability.no(request.recipient(), "wake config " + config.getId()
                    + " uses adapter '" + config.getAdapterType() + "', not '" + channel() + "'");
        }
        if (config.getUrlTemplate() == null || config.getUrlTemplate().isBlank()) {
            return Deliverability.no(request.recipient(), "wake config " + config.getId()
                    + " has an empty url_template — nothing to deliver to");
        }
        return Deliverability.yes(request.recipient());
    }

    @Override
    public DeliveryOutcome deliver(DeliveryRequest request) {
        ActorWakeConfig config = configs.findById(request.wakeConfigId()).orElse(null);
        if (config == null) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "no actor_wake_configs row " + request.wakeConfigId());
        }
        if (!channel().equals(config.getAdapterType())) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "wake config " + config.getId() + " uses adapter '"
                            + config.getAdapterType() + "', not '" + channel() + "'");
        }
        try {
            DeliveryAdapter.DeliveryResult result = legacy.deliver(config,
                    new DeliveryAdapter.WakeMessage(
                            request.message(), request.entryCount(), request.streams()));
            String raw = result.outcome() == null ? WakeDelivery.OUTCOME_FAILED : result.outcome();
            return ledger.log(request, raw, result.detail());
        } catch (RuntimeException e) {
            // The 218 contract reserves throws for configs that cannot be attempted
            // at all; under the 225 gateway even that becomes a logged failed row,
            // because a swallowed exception is the silent skip the card forbids.
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "the " + channel() + " adapter refused the attempt: "
                            + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    @Override
    public Optional<DeliveryOutcome> statusOf(String idempotencyKey) {
        return ledger.findByKey(idempotencyKey);
    }
}
