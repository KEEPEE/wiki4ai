package com.wiki4ai.delivery.live;

import com.wiki4ai.delivery.AgentDeliveryAdapter;
import com.wiki4ai.delivery.Deliverability;
import com.wiki4ai.delivery.DeliveryLedger;
import com.wiki4ai.delivery.DeliveryOutcome;
import com.wiki4ai.delivery.DeliveryRequest;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorWakeConfigRepository;

import java.util.List;

/**
 * WIKI4AI-225 MR2: the command-line family of the card — "CLI príkaz
 * (stdin = správa)" and Claude Code. One class, two configured channels
 * ({@code cli}, {@code claude-code}): the modules differ in which binary the
 * operator names, not in code, and a new harness stays what the card promised
 * — a configuration change, not a new class.
 *
 * <h2>Where the command comes from, and what empty means</h2>
 * The command lives in {@code actor_wake_configs.url_template} — the column
 * that names where an adapter reaches, for any adapter. An empty command is an
 * explicit refusal naming the config row, never a silent default: a delivery
 * that quietly ran "the usual binary" would be unanswerable in the log.
 *
 * <h2>Secrets</h2>
 * Nothing here signs or authenticates: a local command is trusted by being
 * configured. The configured wake secret is deliberately never passed to the
 * process — the log and the command line stay secret-free.
 */
public class CommandDeliveryAdapter implements AgentDeliveryAdapter {

    private final String channel;
    private final CommandTransport transport;
    private final DeliveryLedger ledger;
    private final ActorWakeConfigRepository configs;

    public CommandDeliveryAdapter(String channel, CommandTransport transport,
                                  DeliveryLedger ledger, ActorWakeConfigRepository configs) {
        this.channel = channel;
        this.transport = transport;
        this.ledger = ledger;
        this.configs = configs;
    }

    @Override
    public String channel() {
        return channel;
    }

    @Override
    public Deliverability checkDeliverability(DeliveryRequest request) {
        ActorWakeConfig config = configs.findById(request.wakeConfigId()).orElse(null);
        if (config == null) {
            return Deliverability.no(request.recipient(), "no actor_wake_configs row "
                    + request.wakeConfigId() + " for recipient " + request.recipient());
        }
        if (command(config).isEmpty()) {
            return Deliverability.no(request.recipient(), "wake config " + config.getId()
                    + " names no command for channel '" + channel + "' — refusing to guess one");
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
        String command = command(config);
        if (command.isEmpty()) {
            return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                    "wake config " + config.getId() + " names no command for channel '"
                            + channel + "'");
        }
        List<String> argv = List.of(command.trim().split("\\s+"));
        CommandTransport.CommandResult result = transport.run(argv, request.message());
        if (result.exitCode() == 0) {
            return ledger.log(request, WakeDelivery.OUTCOME_SENT, "exit 0");
        }
        return ledger.log(request, WakeDelivery.OUTCOME_FAILED,
                "exit " + result.exitCode() + ": " + result.output());
    }

    @Override
    public java.util.Optional<DeliveryOutcome> statusOf(String idempotencyKey) {
        return ledger.findByKey(idempotencyKey);
    }

    private String command(ActorWakeConfig config) {
        String raw = config.getUrlTemplate();
        return raw == null ? "" : raw.trim();
    }
}
