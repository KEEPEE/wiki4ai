package com.wiki4ai.delivery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * WIKI4AI-225 (MR 1): the deterministic stand-in for a real harness module.
 *
 * <p>No transport, no clock of its own, no randomness: recipients are a
 * registry, the harness's own status word is a map, and the delivery log is
 * an append-only list whose ids imitate the {@code BIGSERIAL} of
 * {@code wake_deliveries} — the same identity the production log will use,
 * not a second one. Every recipient this fake knows sits on the reserved
 * {@code .invalid} TLD (RFC 2606), so even a mistaken address could never
 * point at a live host.
 */
final class InMemoryAgentDeliveryAdapter implements AgentDeliveryAdapter {

    private final String channel;
    private final Set<String> registeredRecipients;
    /** recipient -> the raw word this pretend harness reports back (may be outside the vocabulary). */
    private final Map<String, String> harnessVocabulary;
    private final Map<String, DeliveryOutcome> byIdempotencyKey = new LinkedHashMap<>();
    /** Append-only, one row per EFFECT — mirrors wake_deliveries, including failed decisions. */
    private final List<DeliveryOutcome> log = new ArrayList<>();

    InMemoryAgentDeliveryAdapter(String channel,
                                 Set<String> registeredRecipients,
                                 Map<String, String> harnessVocabulary) {
        this.channel = channel;
        this.registeredRecipients = Set.copyOf(registeredRecipients);
        this.harnessVocabulary = Map.copyOf(harnessVocabulary);
    }

    @Override
    public String channel() {
        return channel;
    }

    @Override
    public Deliverability checkDeliverability(DeliveryRequest request) {
        if (registeredRecipients.contains(request.recipient())) {
            return Deliverability.yes(request.recipient());
        }
        return Deliverability.no(request.recipient(),
                "recipient " + request.recipient() + " is not registered with harness " + channel);
    }

    @Override
    public DeliveryOutcome deliver(DeliveryRequest request) {
        DeliveryOutcome recorded = byIdempotencyKey.get(request.idempotencyKey());
        if (recorded != null) {
            return new DeliveryOutcome(recorded.status(), recorded.detail(),
                    recorded.attemptedAtUtc(), true, recorded.deliveryLogId());
        }
        DeliveryStatus status;
        String detail;
        if (!registeredRecipients.contains(request.recipient())) {
            status = DeliveryStatus.of(DeliveryStatus.Kind.FAILED);
            detail = "recipient " + request.recipient()
                    + " is not registered with harness " + channel;
        } else if (harnessVocabulary.containsKey(request.recipient())) {
            // The harness answered with its own word — kept verbatim, even if unknown.
            String raw = harnessVocabulary.get(request.recipient());
            status = DeliveryStatus.of(raw);
            detail = "harness reported '" + raw + "' for " + request.recipient();
        } else {
            status = DeliveryStatus.of(DeliveryStatus.Kind.SENT);
            detail = "delivered to " + request.recipient();
        }
        long logId = log.size() + 1L;
        DeliveryOutcome outcome = new DeliveryOutcome(
                status, detail, request.requestedAtUtc(), false, logId);
        log.add(outcome);
        byIdempotencyKey.put(request.idempotencyKey(), outcome);
        return outcome;
    }

    @Override
    public Optional<DeliveryOutcome> statusOf(String idempotencyKey) {
        return Optional.ofNullable(byIdempotencyKey.get(idempotencyKey));
    }

    /** Rows in the pretend wake_deliveries — every decision, including refusals. */
    int logSize() {
        return log.size();
    }

    /** Rows that actually reached an agent. */
    long deliveredCount() {
        return log.stream()
                .filter(o -> o.status().kind() == DeliveryStatus.Kind.SENT)
                .count();
    }
}
