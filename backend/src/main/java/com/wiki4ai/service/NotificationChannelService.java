package com.wiki4ai.service;

import com.wiki4ai.dto.NotificationChannelDTO;
import com.wiki4ai.dto.NotificationChannelRequestDTO;
import com.wiki4ai.dto.NotificationDTO;
import com.wiki4ai.dto.NotificationPolicyDTO;
import com.wiki4ai.dto.NotificationPolicyRequestDTO;
import com.wiki4ai.dto.NotifyRequestDTO;
import com.wiki4ai.dto.NotifyResultDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Notification;
import com.wiki4ai.model.NotificationChannel;
import com.wiki4ai.model.NotificationPolicy;
import com.wiki4ai.model.Project;
import com.wiki4ai.repository.NotificationChannelRepository;
import com.wiki4ai.repository.NotificationPolicyRepository;
import com.wiki4ai.repository.NotificationRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.util.Times;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Notifikačné kanály s politikou (WIKI4AI-233) — voľba (a): wiki4ai je zdroj pravdy
 * o tom, KAM ide rozhodnutie/otázka a KEDY sa neposiela; skutočné odoslanie robí
 * externý odosielateľ z outboxu {@code notifications}.
 *
 * <h2>Prečo nie adaptér, ktorý odosiela</h2>
 * Odosielanie by požadovalo tajomstvá SMTP/Telegramu a sieť — oboje je mimo hraníc
 * tohto backendu aj mimo jeho testov. Karta chce, aby agenti volali len
 * {@code notify(kind, text)} a umiestnenie kanála bol upgrade dát: výmena
 * Telegramu za e-mail je Upsert na kanáli tej istej role, agenti sa nemenia.
 *
 * <h2>Pravidlo „kedy sa neposielá“ — vzor WIKI4AI-239</h2>
 * Notifikácia sama je pamäť epizódy: existujúci riadok (project, eventType, dedupKey)
 * znamená, že epizóda už nahlásená bola, a druhý riadok nevznikne — dvojité
 * vyhodnotenie tej istej udalosti má jeden kanál, nie dva. Koniec epizódy je v kľúči
 * (nová epizóda = nový kľúč), nie v stave, ktorý by niekto musel upratovať.
 *
 * <h2>Neadresovateľný kanál nie je tiché preskočenie</h2>
 * Chýbajúca politika aj kanál bez adresy (alebo vypnutý kanál) sú explicitné chyby
 * (409, resp. 400 pri konfigurácii). Tichý preskok je presne tá porucha, ktorú karta
 * existuje — vlastník nevie, že mu rozhodnutie nikam nešlo.
 *
 * <h2>Tajomstvá</h2>
 * Text notifikácie aj cieľ kanála idú cez SecretGuardService (WIKI4AI-234): 422
 * nesie len druh a pozíciu nálezu, nikdy hodnotu. Adresa adresaťa sama tajomstvo
 * nie je (karta ju pripúšťa), token v nej áno.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationChannelService {

    public static final int TEXT_MAX_CHARS = 4000;
    public static final int TARGET_MAX_CHARS = 255;
    public static final int DEDUP_KEY_MAX_CHARS = 128;

    private static final Pattern EVENT_TOKEN = Pattern.compile("^[a-z][a-z0-9_-]{1,63}$");
    private static final Pattern CHANNEL_TYPE = Pattern.compile("^[a-z][a-z0-9_-]{1,31}$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Pattern TELEGRAM = Pattern.compile("^(@?[A-Za-z][A-Za-z0-9_]{3,31}|-?\\d{5,20})$");
    private static final Pattern WEBHOOK = Pattern.compile("^https?://\\S+$");

    private final NotificationChannelRepository channelRepository;
    private final NotificationPolicyRepository policyRepository;
    private final NotificationRepository notificationRepository;
    private final WorkItemRepository workItemRepository;
    private final ProjectActorService projectActorService;
    private final SecretGuardService secretGuardService;

    // ── Kanály ────────────────────────────────────────────────────────────────

    public List<NotificationChannelDTO> listChannels(Long projectId, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        return channelRepository.findByProjectIdOrderByRoleAsc(project.getId()).stream()
                .map(this::toChannelDTO).toList();
    }

    /**
     * Upsert kanála pre rolu. Admin projektu. Povolené role sú len owner a director
     * (karta menuje týchto dvoch adresátov); cieľ sa validuje podľa typu kanála —
     * neadresovateľný kanál odmietame už pri konfigurácii (400), nie ticho pri odosielaní.
     */
    @Transactional
    public NotificationChannelDTO setChannel(Long projectId, NotificationChannelRequestDTO dto,
                                             String username) {
        Project project = projectActorService.requireVisibleProjectForAdmin(
                projectId, username, "configure the notification channels of");
        if (dto == null || isBlank(dto.getRole()) || isBlank(dto.getChannelType())
                || isBlank(dto.getTarget())) {
            throw new BadRequestException(
                    "'role', 'channelType' and 'target' are required to set a notification channel");
        }
        String role = dto.getRole().trim().toLowerCase(Locale.ROOT);
        if (!NotificationChannel.ROLE_OWNER.equals(role)
                && !NotificationChannel.ROLE_DIRECTOR.equals(role)) {
            throw new BadRequestException("Notification channel role must be 'owner' or 'director' "
                    + "(got '" + role + "') — the card names exactly these two addressees");
        }
        String type = dto.getChannelType().trim().toLowerCase(Locale.ROOT);
        if (!CHANNEL_TYPE.matcher(type).matches()) {
            throw new BadRequestException("channelType must be a lowercase token of 2-32 "
                    + "characters [a-z0-9_-], got '" + type + "'");
        }
        String target = dto.getTarget().trim();
        validateTarget(type, target);

        secretGuardService.guard("notification-channel",
                List.of(new SecretGuardService.Segment("cieľ kanála", target)),
                username, false);

        NotificationChannel channel = channelRepository.findByProjectIdAndRole(project.getId(), role)
                .orElseGet(() -> NotificationChannel.builder()
                        .projectId(project.getId()).role(role).build());
        channel.setChannelType(type);
        channel.setTarget(target);
        channel.setEnabled(dto.getEnabled() == null || dto.getEnabled());
        return toChannelDTO(channelRepository.save(channel));
    }

    // ── Politiky ──────────────────────────────────────────────────────────────

    public List<NotificationPolicyDTO> listPolicies(Long projectId, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        return policyRepository.findByProjectIdOrderByEventTypeAsc(project.getId()).stream()
                .map(this::toPolicyDTO).toList();
    }

    /** Upsert politiky eventType → role. Admin projektu. Jedna politika na typ — determinizmus akceptácie. */
    @Transactional
    public NotificationPolicyDTO setPolicy(Long projectId, NotificationPolicyRequestDTO dto,
                                           String username) {
        Project project = projectActorService.requireVisibleProjectForAdmin(
                projectId, username, "configure the notification policies of");
        if (dto == null || isBlank(dto.getEventType()) || isBlank(dto.getRole())) {
            throw new BadRequestException("'eventType' and 'role' are required to set a notification policy");
        }
        String eventType = dto.getEventType().trim().toLowerCase(Locale.ROOT);
        if (!EVENT_TOKEN.matcher(eventType).matches()) {
            throw new BadRequestException("eventType must be a lowercase token of 2-64 characters "
                    + "[a-z0-9_-], got '" + eventType + "'");
        }
        String role = dto.getRole().trim().toLowerCase(Locale.ROOT);
        if (!NotificationChannel.ROLE_OWNER.equals(role)
                && !NotificationChannel.ROLE_DIRECTOR.equals(role)) {
            throw new BadRequestException("Notification policy role must be 'owner' or 'director' "
                    + "(got '" + role + "')");
        }
        NotificationPolicy policy = policyRepository
                .findByProjectIdAndEventType(project.getId(), eventType)
                .orElseGet(() -> NotificationPolicy.builder()
                        .projectId(project.getId()).eventType(eventType).build());
        policy.setRole(role);
        return toPolicyDTO(policyRepository.save(policy));
    }

    // ── notify: jediný dverový príkaz agenta ──────────────────────────────────

    /**
     * {@code notify(kind, text)} — agent nehovorí kam, len čo. Politika určí rolu,
     * kanál role určí adresu; oboje chýba → explicitná chyba (409), nie tiché
     * preskočenie. dedupKey tlmí duplikáty tej istej epizódy (vzor 239).
     */
    @Transactional
    public NotifyResultDTO notify(Long projectId, NotifyRequestDTO dto, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        if (dto == null || isBlank(dto.getKind()) || isBlank(dto.getText())) {
            throw new BadRequestException("'kind' and 'text' are required to notify");
        }
        String kind = dto.getKind().trim().toLowerCase(Locale.ROOT);
        if (!EVENT_TOKEN.matcher(kind).matches()) {
            throw new BadRequestException("kind must be a lowercase token of 2-64 characters "
                    + "[a-z0-9_-], got '" + kind + "'");
        }
        String text = dto.getText().trim();
        if (text.length() > TEXT_MAX_CHARS) {
            throw new BadRequestException("Notification text is " + text.length()
                    + " characters, the limit is " + TEXT_MAX_CHARS);
        }
        String dedupKey = isBlank(dto.getDedupKey()) ? null : dto.getDedupKey().trim();
        if (dedupKey != null && dedupKey.length() > DEDUP_KEY_MAX_CHARS) {
            throw new BadRequestException("dedupKey is " + dedupKey.length()
                    + " characters, the limit is " + DEDUP_KEY_MAX_CHARS);
        }
        if (dto.getWorkItemId() != null) {
            workItemRepository.findById(dto.getWorkItemId())
                    .filter(wi -> wi.getProjectId().equals(project.getId()))
                    .orElseThrow(() -> new BadRequestException(
                            "workItemId " + dto.getWorkItemId() + " is not an item of this project"));
        }

        NotificationPolicy policy = policyRepository
                .findByProjectIdAndEventType(project.getId(), kind)
                .orElseThrow(() -> new IllegalArgumentException(
                        "No notification policy routes event kind '" + kind + "' in project "
                                + project.getSlug() + " — nothing was sent. Configure it with "
                                + "POST /projects/" + project.getSlug() + "/notification-policies "
                                + "(an unaddressable event is an error, never a silent skip)."));
        NotificationChannel channel = channelRepository
                .findByProjectIdAndRole(project.getId(), policy.getRole())
                .filter(NotificationChannel::isEnabled)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Policy routes '" + kind + "' to role '" + policy.getRole()
                                + "' but the project has no enabled notification channel for that "
                                + "role — nothing was sent. Set it with POST /projects/"
                                + project.getSlug() + "/notification-channels."));

        if (dedupKey != null) {
            Optional<Notification> existing = notificationRepository
                    .findFirstByProjectIdAndEventTypeAndDedupKeyOrderByIdAsc(
                            project.getId(), kind, dedupKey);
            if (existing.isPresent()) {
                // Epizóda už nahlásená bola: jeden kanál, nie dva (akceptácia karty).
                return NotifyResultDTO.builder()
                        .status("suppressed")
                        .notificationId(existing.get().getId())
                        .role(existing.get().getRole())
                        .channelType(existing.get().getChannelType())
                        .target(existing.get().getTarget())
                        .build();
            }
        }

        secretGuardService.guard("notification",
                List.of(new SecretGuardService.Segment("text", text),
                        new SecretGuardService.Segment("cieľ kanála", channel.getTarget())),
                username, false);

        Notification saved = notificationRepository.save(Notification.builder()
                .projectId(project.getId())
                .workItemId(dto.getWorkItemId())
                .eventType(kind)
                .role(policy.getRole())
                .channelType(channel.getChannelType())
                .target(channel.getTarget())
                .body(text)
                .dedupKey(dedupKey)
                .status(Notification.STATUS_PENDING)
                .build());
        log.info("notification: project={} kind={} role={} channel={} status=pending",
                project.getId(), kind, policy.getRole(), channel.getChannelType());
        return NotifyResultDTO.builder()
                .status("created")
                .notificationId(saved.getId())
                .role(saved.getRole())
                .channelType(saved.getChannelType())
                .target(saved.getTarget())
                .build();
    }

    // ── Outbox pre externého odosielateľa ─────────────────────────────────────

    public List<NotificationDTO> listNotifications(Long projectId, String state, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        String wanted = isBlank(state) ? Notification.STATUS_PENDING
                : state.trim().toLowerCase(Locale.ROOT);
        if (!"pending".equals(wanted) && !"sent".equals(wanted) && !"all".equals(wanted)) {
            throw new BadRequestException("state must be one of: pending, sent, all "
                    + "(got '" + state + "')");
        }
        List<Notification> rows = "all".equals(wanted)
                ? notificationRepository.findByProjectIdOrderByIdAsc(project.getId())
                : notificationRepository.findByProjectIdAndStatusOrderByIdAsc(project.getId(), wanted);
        return rows.stream().map(NotificationDTO::from).toList();
    }

    /**
     * Externý odosielateľ potvrdí odoslanie. Idempotentné: opakované potvrdenie
     * nemení nič a neodpíše druhý raz. Admin projektu — mení cudzí audit stopu.
     */
    @Transactional
    public NotificationDTO markSent(Long projectId, Long notificationId, String username) {
        Project project = projectActorService.requireVisibleProjectForAdmin(
                projectId, username, "acknowledge notifications of");
        Notification n = notificationRepository.findById(notificationId)
                .filter(row -> row.getProjectId().equals(project.getId()))
                .orElseThrow(() -> new IllegalArgumentException(
                        "No notification " + notificationId + " in project " + project.getSlug()));
        if (!Notification.STATUS_SENT.equals(n.getStatus())) {
            n.setStatus(Notification.STATUS_SENT);
            n.setSentAt(java.time.LocalDateTime.now());
            notificationRepository.save(n);
        }
        return NotificationDTO.from(n);
    }

    // ── Validácia cieľa: neadresovateľný kanál = 400 pri konfigurácii ─────────

    private void validateTarget(String type, String target) {
        if (target.length() > TARGET_MAX_CHARS || target.chars().anyMatch(Character::isWhitespace)) {
            throw new BadRequestException("Channel target must be 1-" + TARGET_MAX_CHARS
                    + " characters without whitespace (got " + target.length() + ")");
        }
        if ("email".equals(type) && !EMAIL.matcher(target).matches()) {
            throw new BadRequestException("Channel type 'email' needs an address like "
                    + "name@example.com; '" + target + "' is not deliverable");
        }
        if ("telegram".equals(type) && !TELEGRAM.matcher(target).matches()) {
            throw new BadRequestException("Channel type 'telegram' needs @handle or a numeric "
                    + "chat id; '" + target + "' is not deliverable");
        }
        if ("webhook".equals(type) && !WEBHOOK.matcher(target).matches()) {
            throw new BadRequestException("Channel type 'webhook' needs an http(s) URL; "
                    + "'" + target + "' is not deliverable");
        }
    }

    private NotificationChannelDTO toChannelDTO(NotificationChannel c) {
        return NotificationChannelDTO.builder()
                .id(c.getId()).projectId(c.getProjectId()).role(c.getRole())
                .channelType(c.getChannelType()).target(c.getTarget())
                .enabled(c.isEnabled())
                .createdAtUtc(Times.utc(c.getCreatedAt()))
                .updatedAtUtc(Times.utc(c.getUpdatedAt()))
                .build();
    }

    private NotificationPolicyDTO toPolicyDTO(NotificationPolicy p) {
        return NotificationPolicyDTO.builder()
                .id(p.getId()).projectId(p.getProjectId())
                .eventType(p.getEventType()).role(p.getRole())
                .createdAtUtc(Times.utc(p.getCreatedAt()))
                .build();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
