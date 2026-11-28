package com.wiki4ai.delivery.live;

import com.wiki4ai.delivery.AgentDeliveryAdapter;
import com.wiki4ai.delivery.DeliveryLedger;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.service.wake.DshDeliveryAdapter;
import com.wiki4ai.service.wake.WebhookDeliveryAdapter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * WIKI4AI-225 MR2: the four live channels the card names, as
 * {@link AgentDeliveryAdapter} beans — webhook and DSH through the bridge over
 * the untouched WIKI4AI-218 adapters, CLI and Claude Code through the
 * injectable {@link CommandTransport}.
 *
 * <p>Switching an actor from one channel to another stays a change of
 * {@code actor_wake_configs.adapter_type} — the acceptance sentence of the
 * card — because all four land in the same gateway with the same policy.</p>
 */
@Configuration
public class LiveDeliveryConfiguration {

    @Bean
    public AgentDeliveryAdapter webhookWakeBridge(WebhookDeliveryAdapter webhook,
                                                  DeliveryLedger ledger,
                                                  ActorWakeConfigRepository configs) {
        // The bridge wraps the EXISTING @Component, not a second instance: the
        // HMAC path stays the one the 218 tests pin.
        return new WakeBridgeDeliveryAdapter(webhook, ledger, configs);
    }

    @Bean
    public AgentDeliveryAdapter dshWakeBridge(DshDeliveryAdapter dsh,
                                              DeliveryLedger ledger,
                                              ActorWakeConfigRepository configs) {
        return new WakeBridgeDeliveryAdapter(dsh, ledger, configs);
    }

    @Bean
    public AgentDeliveryAdapter cliDeliveryAdapter(CommandTransport transport,
                                                   DeliveryLedger ledger,
                                                   ActorWakeConfigRepository configs) {
        return new CommandDeliveryAdapter("cli", transport, ledger, configs);
    }

    @Bean
    public AgentDeliveryAdapter claudeCodeDeliveryAdapter(CommandTransport transport,
                                                          DeliveryLedger ledger,
                                                          ActorWakeConfigRepository configs) {
        return new CommandDeliveryAdapter("claude-code", transport, ledger, configs);
    }
}
