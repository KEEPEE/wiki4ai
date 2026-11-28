package com.wiki4ai.service;

import com.wiki4ai.dto.ActorWakeConfigDTO;
import com.wiki4ai.dto.ActorWakeConfigRequestDTO;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.dto.InboxResponseDTO;
import com.wiki4ai.dto.WakeDeliveryDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.repository.WakeDeliveryRepository;
import com.wiki4ai.service.wake.DeliveryAdapter;
import com.wiki4ai.service.wake.WakeSecretCrypto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * WIKI4AI-218 (within WIKI4AI-225): waking an idle agent when its inbox gets something
 * it cares about.
 *
 * <h2>The problem this solves</h2>
 * A manager agent finishes a turn and stops reading. A comment addressed to it — an
 * answer to a question, a handoff, a blocker — sits unread until a human starts the
 * session by hand. The inbox is correct and nobody looks at it.
 *
 * <h2>Why the wake is driven by the inbox and not by the write path</h2>
 * The obvious implementation fires a webhook where the comment is created. That would
 * re-implement, in the write path, the mapping "which happenings concern this actor"
 * that the inbox projection already owns as five streams — and a second copy of that
 * rule drifts the first time a stream changes. So the scheduler asks the inbox the same
 * question an agent asks: what is new for me since this cursor? If the answer contains
 * something the policy cares about, it wakes.
 *
 * <h2>Two cursors, two owners</h2>
 * The actor's seen-marker on the inbox belongs to the agent. The wake keeps its own
 * cursor in {@code actor_wake_configs.last_cursor}. If the wake consumed the agent's
 * marker, items would vanish from an inbox the agent never read.
 *
 * <h2>Coalescing is a property of the attempt, not of the message</h2>
 * The card's acceptance is "five comments in a minute → one prompt". The window is
 * therefore measured from the last <b>attempt</b> ({@code sent}, {@code failed} or
 * {@code busy}) — a failing endpoint must not be retried every tick either. Entries
 * that arrive inside the window are recorded as {@code coalesced} rows and the cursor
 * is deliberately <b>not</b> advanced, so nothing is lost: the next tick after the
 * window sees the same entries and delivers them once.
 *
 * <h2>One local model instance</h2>
 * The scheduler runs on a single thread (see {@link WakeScheduler}) and the DSH adapter
 * posts to a queue rather than interrupting. Both are deliberate: parallel wakes would
 * load a single-instance local model with concurrent prompts.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WakeService {

    /** The trigger set of WIKI4AI-218, used when the config names no policy. */
    public static final Set<String> DEFAULT_POLICY = Set.of(
            "mention", "decision", "blocker", "handoff", "lease_reaped");

    /** Outcomes that consume the window: something was actually attempted. */
    private static final List<String> ATTEMPT_OUTCOMES = List.of(
            WakeDelivery.OUTCOME_SENT, WakeDelivery.OUTCOME_FAILED, WakeDelivery.OUTCOME_BUSY);

    private final ActorWakeConfigRepository configs;
    private final WakeDeliveryRepository deliveries;
    private final ActorService actorService;
    private final ActorRepository actors;
    private final ActorInboxService inbox;
    private final List<DeliveryAdapter> adapters;
    private final WakeSecretCrypto secretCrypto;

    /**
     * WI 104: the largest plaintext secret the encrypted column can hold. The
     * envelope adds a 12-byte IV and a 16-byte tag and base64 inflates by 4/3, so
     * 700 UTF-8 bytes stay inside VARCHAR(1024) with room to spare. Before this
     * card the plaintext column capped secrets at 255 characters anyway; the new
     * cap is a property of the envelope, stated instead of discovered at insert.
     */
    static final int MAX_SECRET_BYTES = 700;

    // ── configuration ───────────────────────────────────────────────────────────

    @Transactional
    public ActorWakeConfigDTO configure(String handle, ActorWakeConfigRequestDTO dto, String username) {
        Actor actor = actorService.requireOwnedActorByHandle(handle, username, "configure");
        if (dto == null) {
            throw new BadRequestException("Request body is required");
        }

        String adapterType = requireText(dto.getAdapterType(), "adapter_type");
        if (adapterFor(adapterType) == null) {
            throw new BadRequestException("Unknown adapter_type '" + adapterType + "'. "
                    + "Adapters registered: " + adapterTypes() + ".");
        }
        String url = requireText(dto.getUrlTemplate(), "url_template");
        if (url.length() > 512) {
            throw new BadRequestException("url_template is too long (max 512 characters)");
        }
        int window = dto.getWindowMinutes() == null
                ? ActorWakeConfig.DEFAULT_WINDOW_MINUTES : dto.getWindowMinutes();
        if (window < ActorWakeConfig.MIN_WINDOW_MINUTES || window > ActorWakeConfig.MAX_WINDOW_MINUTES) {
            throw new BadRequestException("window_minutes must be between "
                    + ActorWakeConfig.MIN_WINDOW_MINUTES + " and "
                    + ActorWakeConfig.MAX_WINDOW_MINUTES);
        }

        // A configuration that is created without an explicit "enabled" is enabled:
        // the actor that asks to be woken asked to be woken. A builder default of
        // false would silently create a config that never fires.
        ActorWakeConfig config = configs.findByActorId(actor.getId())
                .orElseGet(() -> ActorWakeConfig.builder()
                        .actorId(actor.getId())
                        .enabled(true)
                        .windowMinutes(ActorWakeConfig.DEFAULT_WINDOW_MINUTES)
                        .build());
        config.setAdapterType(adapterType);
        config.setUrlTemplate(url);
        config.setWindowMinutes(window);
        if (dto.getEnabled() != null) {
            config.setEnabled(dto.getEnabled());
        }
        if (dto.getPolicyKinds() != null) {
            config.setPolicyKinds(normalisePolicy(dto.getPolicyKinds()));
        }
        if (dto.getParams() != null) {
            config.setParams(validateParams(dto.getParams()));
        }
        // A blank secret means "leave it", not "erase it": the API never returns the
        // secret, so a client that reads-then-writes cannot know it.
        if (dto.getSecret() != null && !dto.getSecret().isBlank()) {
            String trimmed = dto.getSecret().trim();
            if (trimmed.getBytes(StandardCharsets.UTF_8).length > MAX_SECRET_BYTES) {
                throw new BadRequestException("secret is too long (max " + MAX_SECRET_BYTES
                        + " bytes UTF-8); the encrypted column cannot hold a longer value");
            }
            // WI 104: with a key configured, the plaintext never reaches a column —
            // it is sealed into secret_ciphertext and the plaintext column is cleared.
            // Without a key the status quo ante (plaintext) is kept; the absence of
            // the key was warned about at startup, so this branch is never silent.
            if (secretCrypto.available()) {
                secretCrypto.apply(config, trimmed);
            } else {
                config.setSecret(trimmed);
            }
        }

        return toDTO(configs.save(config), actor.getHandle());
    }

    @Transactional(readOnly = true)
    public ActorWakeConfigDTO getConfig(String handle, String username) {
        Actor actor = actorService.requireOwnedActorByHandle(handle, username, "read");
        ActorWakeConfig config = configs.findByActorId(actor.getId())
                .orElseThrow(() -> new BadRequestException(
                        "Actor '" + actor.getHandle() + "' has no wake configuration. "
                                + "Set one with PUT /api/v1/actors/" + actor.getHandle() + "/wake."));
        return toDTO(config, actor.getHandle());
    }

    @Transactional(readOnly = true)
    public Page<WakeDeliveryDTO> log(String handle, int page, int size, String username) {
        Actor actor = actorService.requireOwnedActorByHandle(handle, username, "read");
        return deliveries.findByActorIdOrderByIdDesc(actor.getId(), PageRequest.of(page, size))
                .map(WakeDeliveryDTO::from);
    }

    // ── the tick ────────────────────────────────────────────────────────────────

    /**
     * One pass over every enabled configuration. Returns how many wakes were sent —
     * the number a test asserts and the number an operator sees in the log line.
     */
    public int tick() {
        int sent = 0;
        for (ActorWakeConfig config : configs.findByEnabledTrueOrderByIdAsc()) {
            try {
                if (wakeOne(config)) {
                    sent++;
                }
            } catch (RuntimeException e) {
                // One bad configuration must not end the pass for the other actors.
                log.warn("wake pass failed for actor {}: {}", config.getActorId(), e.toString());
            }
        }
        return sent;
    }

    /** True when a wake was delivered. Package-visible so a test can drive one actor. */
    boolean wakeOne(ActorWakeConfig config) {
        Actor actor = actors.findById(config.getActorId()).orElse(null);
        if (actor == null) {
            record(config, WakeDelivery.OUTCOME_SKIPPED, 0, null, "actor no longer exists");
            return false;
        }
        // The system reads the actor's inbox through the named internal entry point,
        // not by impersonating an ADMIN. See ActorInboxService#getInboxForWake.
        InboxResponseDTO response = inbox.getInboxForWake(
                config.getActorId(), config.getLastCursor(), ActorInboxService.DEFAULT_LIMIT);
        List<InboxItemDTO> items = response.getItems() == null ? List.of() : response.getItems();
        Set<String> policy = policyOf(config);

        List<InboxItemDTO> relevant = items.stream()
                .filter(item -> matchesPolicy(item, policy))
                .collect(Collectors.toList());
        if (relevant.isEmpty()) {
            // Nothing the policy cares about. The cursor still moves, otherwise every
            // tick would re-read the same irrelevant entries forever.
            if (!items.isEmpty() && response.getNextCursor() != null) {
                config.setLastCursor(response.getNextCursor());
                configs.save(config);
            }
            return false;
        }

        String streams = relevant.stream().map(InboxItemDTO::getStream)
                .distinct().sorted().collect(Collectors.joining(","));

        if (attemptInsideWindow(config.getActorId(), config.getWindowMinutes())) {
            record(config, WakeDelivery.OUTCOME_COALESCED, relevant.size(), streams,
                    "inside the " + config.getWindowMinutes() + " minute window; cursor left where it was");
            return false;
        }

        DeliveryAdapter adapter = adapterFor(config.getAdapterType());
        if (adapter == null) {
            record(config, WakeDelivery.OUTCOME_FAILED, relevant.size(), streams,
                    "no adapter registered for type '" + config.getAdapterType() + "'");
            return false;
        }

        DeliveryAdapter.DeliveryResult result = adapter.deliver(config,
                new DeliveryAdapter.WakeMessage(messageFor(relevant, streams), relevant.size(), streams));

        String outcome = result.outcome() == null ? WakeDelivery.OUTCOME_FAILED : result.outcome();
        record(config, outcome, relevant.size(), streams, result.detail());
        if (WakeDelivery.OUTCOME_SENT.equals(outcome) && response.getNextCursor() != null) {
            config.setLastCursor(response.getNextCursor());
            configs.save(config);
        }
        return WakeDelivery.OUTCOME_SENT.equals(outcome);
    }

    /** The card's sentence, with the counts that let one prompt cover five comments. */
    private String messageFor(List<InboxItemDTO> relevant, String streams) {
        return "máš " + relevant.size() + " novú udalosť vo wiki4ai (" + streams
                + ") — prečítaj inbox";
    }

    private boolean attemptInsideWindow(Long actorId, int windowMinutes) {
        List<WakeDelivery> last = deliveries.findTop1ByActorIdAndOutcomeInOrderByCreatedAtDesc(
                actorId, ATTEMPT_OUTCOMES);
        if (last.isEmpty()) {
            return false;
        }
        LocalDateTime newest = last.get(0).getCreatedAt();
        return newest != null && newest.isAfter(LocalDateTime.now().minusMinutes(windowMinutes));
    }

    private void record(ActorWakeConfig config, String outcome, int entryCount,
                        String streams, String detail) {
        deliveries.save(WakeDelivery.builder()
                .actorId(config.getActorId())
                .adapterType(config.getAdapterType())
                .outcome(outcome)
                .entryCount(entryCount)
                .streams(streams)
                .detail(detail == null ? null : (detail.length() > 500 ? detail.substring(0, 500) : detail))
                .build());
    }

    // ── policy ──────────────────────────────────────────────────────────────────

    private Set<String> policyOf(ActorWakeConfig config) {
        String raw = config.getPolicyKinds();
        if (raw == null || raw.isBlank()) {
            return DEFAULT_POLICY;
        }
        Set<String> parsed = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            if (!token.isBlank()) {
                parsed.add(token.trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return parsed.isEmpty() ? DEFAULT_POLICY : parsed;
    }

    /**
     * One entry, one decision. The stream is what the inbox already decided about
     * relevance; the policy only narrows it further, which is why an unknown stream
     * is never woken on a guess.
     */
    private boolean matchesPolicy(InboxItemDTO entry, Set<String> policy) {
        String stream = entry.getStream();
        if (stream == null) {
            return false;
        }
        switch (stream) {
            case InboxItemDTO.STREAM_MENTION:
                return policy.contains("mention") || policy.contains("handoff");
            case InboxItemDTO.STREAM_COMMENT:
                return entry.getKind() != null && policy.contains(
                        entry.getKind().toLowerCase(java.util.Locale.ROOT));
            case InboxItemDTO.STREAM_RELEASED:
                return policy.contains("lease_reaped");
            case InboxItemDTO.STREAM_EVENTS:
                return policy.contains("events");
            case InboxItemDTO.STREAM_ITEM:
                return policy.contains("item");
            default:
                return false;
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private DeliveryAdapter adapterFor(String type) {
        for (DeliveryAdapter adapter : adapters) {
            if (adapter.type().equalsIgnoreCase(type)) {
                return adapter;
            }
        }
        return null;
    }

    private String adapterTypes() {
        return adapters.stream().map(DeliveryAdapter::type).sorted().collect(Collectors.joining(", "));
    }

    /**
     * Parameters are stored as text but must be a JSON object: an adapter that cannot
     * read them should fail when they are written, not at three in the morning when a
     * wake is attempted.
     */
    private String validateParams(String raw) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            throw new BadRequestException("params must be a JSON object, e.g. {\"sessionId\": \"abc\"}");
        }
        if (trimmed.length() > 255) {
            throw new BadRequestException("params is too long (max 255 characters)");
        }
        return trimmed;
    }

    private String normalisePolicy(String raw) {
        return Arrays.stream(raw.split(","))
                .map(token -> token.trim().toLowerCase(java.util.Locale.ROOT))
                .filter(token -> !token.isEmpty())
                .distinct()
                .collect(Collectors.joining(","));
    }

    private String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException("'" + field + "' is required");
        }
        return value.trim();
    }

    private ActorWakeConfigDTO toDTO(ActorWakeConfig config, String handle) {
        ActorWakeConfigDTO dto = new ActorWakeConfigDTO();
        dto.setActorId(config.getActorId());
        dto.setHandle(handle);
        dto.setAdapterType(config.getAdapterType());
        dto.setUrlTemplate(config.getUrlTemplate());
        dto.setWindowMinutes(config.getWindowMinutes());
        dto.setEnabled(config.isEnabled());
        dto.setPolicyKinds(config.getPolicyKinds());
        dto.setParams(config.getParams());
        dto.setLastCursor(config.getLastCursor());
        dto.setCreatedAt(config.getCreatedAt());
        dto.setUpdatedAt(config.getUpdatedAt());
        dto.setSecretSet((config.getSecret() != null && !config.getSecret().isBlank())
                || (config.getSecretCiphertext() != null && !config.getSecretCiphertext().isBlank()));
        return dto;
    }

    /**
     * WI 104: move legacy plaintext secrets into the encrypted column.
     *
     * <p>Idempotent: a row is a candidate only while it holds plaintext and no
     * ciphertext, and the write removes exactly that condition — a second pass
     * finds nothing. It never invents a secret and never drops one: a row whose
     * encryption fails (a key rotated mid-life, say) keeps its plaintext and is
     * reported at ERROR, because a half-finished card is better than a lost
     * configuration. Runs at startup via {@code WakeSecretBackfillRunner} and is
     * callable by hand; with no key configured it does nothing, which is the
     * same decision the write path makes.</p>
     */
    @Transactional
    public int encryptLegacySecrets() {
        if (!secretCrypto.available()) {
            return 0;
        }
        List<ActorWakeConfig> legacy = configs.findBySecretIsNotNullAndSecretCiphertextIsNull();
        int moved = 0;
        for (ActorWakeConfig config : legacy) {
            try {
                secretCrypto.apply(config, config.getSecret());
                configs.save(config);
                moved++;
            } catch (RuntimeException e) {
                log.error("wake config {} could not be re-encrypted, plaintext left in place: {}",
                        config.getId(), e.getMessage());
            }
        }
        if (moved > 0) {
            log.info("wake secrets: re-encrypted {} legacy plaintext row(s) into secret_ciphertext",
                    moved);
        }
        return moved;
    }
}
