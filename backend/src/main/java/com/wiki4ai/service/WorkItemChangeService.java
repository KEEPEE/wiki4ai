package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemChangeDTO;
import com.wiki4ai.dto.WorkItemChangeMirrorRequestDTO;
import com.wiki4ai.dto.WorkItemChangeRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemChange;
import com.wiki4ai.repository.WorkItemChangeRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.model.Project;
import com.wiki4ai.repository.ProjectRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Zmeny (change requesty) via work item, WIKI4AI-230.
 *
 * <p><b>Kde sa rozhoduje o hodnotách.</b> Toto je jediné miesto, kde platí, čo
 * znamenajú {@code provider}, {@code state} a {@code ciStatus}. Controller
 * nevaliduje, adapter nerozhoduje — adapter len prekladá odpoveď VCS. Pravidlo je
 * tu preto, lebo zajtra pribudne druhý zdroj tých istých hodnôt (GitHub adapter,
 * ručné zadanie) a nesmie sa začať líšiť podľa toho, ktorou cestou dáta prišli.
 *
 * <p><b>Registrácia je idempotentná, nie kolízia.</b> Natural key
 * {@code (provider, project_ref, iid)} je to, čo mení vonkajší svet. Druhé
 * nahlásenie toho istého MR nie je chyba klienta — je to normálny stav pollera
 * alebo dvoch systémov, ktoré vidia ten istý merge request. 409 by nútil
 * volajúceho robiť „najprv sa spýtaj, potom vlož", čo je nad cudzím systémom
 * beznádejne súťažné: medzi dotazom a vložením niekto vložiť môže.
 *
 * <p><b>Prečo {@code mirror} nenahradzuje registráciu.</b> {@code mirror} mení iba
 * zrkadlo a riadok si hľadá podľa {@code changeId}; nemá pole pre identitu, takže
 * poller nemôže prepísať to, podľa čoho sa sám nájde. Registrácia nemá pole pre
 * zrkadlo, takže človek nemôže náhodne tvrdiť, že CI prešiel.
 *
 * <p><b>Autorizácia</b> ide cez {@link WorkItemService#requireChangeAccess}:
 * cudzí private projekt → 404, cudzí public → 403. Je to zámerne prísnejšie ako
 * čítanie work itemu a je to tá istá voľba ako pri timeline a komentároch — zoznam
 * zmien je história priradená vetvám a menám, nie verejný titulok.
 */
@Service
@RequiredArgsConstructor
public class WorkItemChangeService {

    private static final Set<String> KNOWN_PROVIDERS = new LinkedHashSet<>(
            Arrays.asList(WorkItemChange.PROVIDER_GITLAB, WorkItemChange.PROVIDER_GITHUB));

    private static final Set<String> KNOWN_STATES = new LinkedHashSet<>(
            Arrays.asList(WorkItemChange.STATE_OPENED, WorkItemChange.STATE_MERGED,
                    WorkItemChange.STATE_CLOSED));

    private static final Set<String> KNOWN_CI = new LinkedHashSet<>(
            Arrays.asList(WorkItemChange.CI_UNKNOWN, WorkItemChange.CI_RUNNING,
                    WorkItemChange.CI_SUCCESS, WorkItemChange.CI_FAILED));

    private final WorkItemChangeRepository changes;
    private final WorkItemService workItemService;
    private final WorkItemRepository items;
    private final WorkItemEventService events;
    private final ProjectRepository projects;

    /**
     * Odpoveď + príznak, či riadok práve vznikol. {@code created} nie je dekorácia:
     * controller podľa neho volí 201 alebo 200, aby druhý POST nevyzeral ako
     * vytvorenie druhej zmeny. DTO stavia servisa, lebo spätnú hranu stacku
     * ({@code blocksChangeIds}) pozná len ona.
     */
    public record Registration(WorkItemChangeDTO dto, boolean created) {
    }

    /**
     * Zaregistruje zmenu pod work item. Druhé zavolanie s tou istou identitou
     * vráti ten istý riadok. Neznámy provider, chýbajúca identita a cudzia alebo
     * vlastná závislosť sú 400.
     */
    @Transactional
    public Registration register(Long workItemId, WorkItemChangeRequestDTO dto, String username) {
        workItemService.requireChangeAccess(workItemId, username, "register a change on");
        if (dto == null) {
            throw new BadRequestException("Request body is required");
        }

        String provider = requireValue(dto.getProvider(), KNOWN_PROVIDERS, "provider");
        String projectRef = requireProjectRef(dto.getProjectRef());
        Long iid = requireIid(dto.getIid());
        String targetBranch = blankTo(dto.getTargetBranch(), WorkItemChange.DEFAULT_TARGET_BRANCH);

        WorkItemChange existing =
                changes.findByProviderAndProjectRefAndIid(provider, projectRef, iid).orElse(null);
        if (existing != null) {
            requireSameWorkItem(existing, workItemId);
            return new Registration(
                    WorkItemChangeDTO.from(existing, blockingIds(existing.getId())), false);
        }

        WorkItemChange change = WorkItemChange.builder()
                .workItemId(workItemId)
                .provider(provider)
                .projectRef(projectRef)
                .iid(iid)
                .url(trimToNull(dto.getUrl()))
                .branch(trimToNull(dto.getBranch()))
                .targetBranch(targetBranch)
                .build();

        if (dto.getDependsOnChangeId() != null) {
            requireDependencyTarget(dto.getDependsOnChangeId(), workItemId);
            change.dependsOn(dto.getDependsOnChangeId());
        }

        // Nová zmena nikoho neblokuje — kým neexistovala, nemohla na ňu nič čakať.
        WorkItemChange saved = changes.saveAndFlush(change);

        // WIKI4AI-230: registrácia je moment, od ktorého sa na zmene čaká review. Píše sa
        // len pri VZNIKU — znovu registrovať ten istý natural key nie je znova žiadať
        // review, a opakovane žiadať by znamenalo inbox, ktorý sa plní samým sebou.
        events.record(workItemId, whoOwesAction(workItemId), WorkItemEvent.EVENT_REVIEW_REQUESTED,
                null, saved.getState(), changePayload(saved));

        return new Registration(WorkItemChangeDTO.from(saved, new Long[0]), true);
    }

    /**
     * Zmeny work itemu v poradí, v akom na seba nadväzujú — {@code id} vzostupne,
     * nie {@code iid}: {@code iid} je cudzie číslo a zoraďovať podľa neho by
     * znamenalo tváriť sa, že ho niekto vymyslel pre naše poradie.
     */
    @Transactional(readOnly = true)
    public List<WorkItemChangeDTO> list(Long workItemId, String username) {
        workItemService.requireChangeAccess(workItemId, username, "read the changes of");
        List<WorkItemChange> all = changes.findByWorkItemIdOrderByIdAsc(workItemId);

        // Spätná hrana sa počíta z jedného dotazu na celý zoznam, nie z jedného
        // dotazu na zmenu: N+1 by sa platilo pri každom zobrazení stacku.
        Map<Long, List<Long>> blocks = new HashMap<>();
        for (WorkItemChange c : all) {
            if (c.getDependsOnChangeId() != null) {
                blocks.computeIfAbsent(c.getDependsOnChangeId(), k -> new ArrayList<>())
                        .add(c.getId());
            }
        }

        List<WorkItemChangeDTO> out = new ArrayList<>(all.size());
        for (WorkItemChange c : all) {
            List<Long> b = blocks.get(c.getId());
            out.add(WorkItemChangeDTO.from(c, b == null ? new Long[0] : b.toArray(new Long[0])));
        }
        return out;
    }

    /**
     * Aktualizuje zrkadlo. Riadok sa hľadá vnorenne — {@code changeId} patrí do
     * {@code workItemId} — takže cudzie id z iného work itemu je 404, nie 403:
     * existenciu cudzej zmeny nezjavujeme. Poslané pole prepíš, nesené nechaj.
     */
    @Transactional
    public WorkItemChangeDTO mirror(Long workItemId, Long changeId,
                                    WorkItemChangeMirrorRequestDTO dto, String username) {
        workItemService.requireChangeAccess(workItemId, username, "mirror a change of");
        WorkItemChange change = requireOwnChange(workItemId, changeId);

        String state = dto == null || dto.getState() == null
                ? change.getState() : requireValue(dto.getState(), KNOWN_STATES, "state");
        String ci = dto == null || dto.getCiStatus() == null
                ? change.getCiStatus() : requireValue(dto.getCiStatus(), KNOWN_CI, "ciStatus");
        boolean conflicts = dto == null || dto.getHasConflicts() == null
                ? change.isHasConflicts() : dto.getHasConflicts();
        int behind = dto == null || dto.getBehindMain() == null
                ? change.getBehindMain() : dto.getBehindMain();
        if (behind < 0) {
            // Entita to odmietne tiež; táto veta je tu preto, lebo 500 z
            // IllegalArgumentException by nepovedal, ktoré pole klient myslí.
            throw new BadRequestException("behindMain nesmie byť záporné: " + behind);
        }

        // WIKI4AI-230: terminálny stav CI sa hlási len pri PRECHODE do neho. Zrkadlo,
        // ktoré opakuje 'success', nesmie pridať ďalší rovnaký event — prúd udalostí by
        // sa menil na zrkadlo volaní a agent by pri každom polli dostal to isté.
        String ciBefore = change.getCiStatus();
        change.mirrorState(state, ci, conflicts, behind);
        changes.saveAndFlush(change);

        if (!TERMINAL_CI.contains(ciBefore) && TERMINAL_CI.contains(ci)) {
            events.record(workItemId, whoOwesAction(workItemId), WorkItemEvent.EVENT_CI_FINISHED,
                    ciBefore, ci, changePayload(change));
        }

        return WorkItemChangeDTO.from(change, blockingIds(change.getId()));
    }

    // ── Udalosti prúdu 'events' (WIKI4AI-230) ─────────────────────────

    /** CI stavy, ktoré sú konce: ďalej sa z nich už nevyvíja. */
    private static final Set<String> TERMINAL_CI = new LinkedHashSet<>(
            Arrays.asList(WorkItemChange.CI_SUCCESS, WorkItemChange.CI_FAILED));

    /**
     * Komu sa udalosť patrí. Prádny je ten, kto item drží; bez assigneeho je to ten,
     * kto ho vytvoril — inak by event visel nad nikým a nikto by ho v inboxe nenašiel.
     * Žiadny z nich nie je povinný: row prežije s null, rovnako ako to V21 rieši pre
     * {@code work_item_events.actor_id}.
     */
    private Long whoOwesAction(Long workItemId) {
        WorkItem item = items.findById(workItemId).orElse(null);
        if (item == null) {
            return null;
        }
        return item.getAssigneeActorId() != null ? item.getAssigneeActorId() : item.getCreatedByActorId();
    }

    /** Čo v payloadu je: bez toho event povie len 'niečo sa stalo', nie čomu. */
    private Map<String, Object> changePayload(WorkItemChange change) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("changeId", change.getId());
        payload.put("provider", change.getProvider());
        payload.put("iid", change.getIid());
        payload.put("ciStatus", change.getCiStatus());
        return payload;
    }

    // ── Validácia ─────────────────────────────────────────────────────

    /** Provider, state, ciStatus: neznáma hodnota je 400 so zoznamom povolených. */
    private String requireValue(String value, Set<String> allowed, String field) {
        String normalized = value == null ? "" : value.trim().toLowerCase();
        if (!allowed.contains(normalized)) {
            throw new BadRequestException("Unknown " + field + " '" + value
                    + "'. Allowed values: " + new TreeSet<>(allowed));
        }
        return normalized;
    }

    private String requireProjectRef(String projectRef) {
        String value = projectRef == null ? "" : projectRef.trim();
        if (value.isEmpty()) {
            throw new BadRequestException(
                    "projectRef is required (path in the VCS, e.g. 'services/wiki4ai')");
        }
        if (value.length() > 128) {
            throw new BadRequestException("projectRef is too long (max 128): " + value.length());
        }
        return value;
    }

    private Long requireIid(Long iid) {
        if (iid == null) {
            throw new BadRequestException("iid is required (the change request number in the VCS)");
        }
        if (iid <= 0) {
            throw new BadRequestException("iid must be a positive number, got: " + iid);
        }
        return iid;
    }

    /** Závislosť musí existovať a musí to byť zmena toho istého work itemu. */
    private void requireDependencyTarget(Long dependsOnChangeId, Long workItemId) {
        WorkItemChange target = changes.findById(dependsOnChangeId).orElse(null);
        if (target == null) {
            throw new BadRequestException("dependsOnChangeId names no change: " + dependsOnChangeId
                    + ". Register that change first.");
        }
        if (!workItemId.equals(target.getWorkItemId())) {
            throw new BadRequestException("dependsOnChangeId " + dependsOnChangeId
                    + " belongs to work item " + target.getWorkItemId()
                    + ", not to " + workItemId + ". A stack is always inside one work item.");
        }
    }

    /**
     * Druhé nahlásenie tej istej identity pod iným work itemom je 400, nie tiché
     * presunutie: jedna zmena patrí jednému work itemu, inak by dva work itemy
     * ukazovali na ten istý merge request a poradie pri merge by stratilo zmysel.
     */
    private void requireSameWorkItem(WorkItemChange existing, Long workItemId) {
        if (!workItemId.equals(existing.getWorkItemId())) {
            throw new BadRequestException("change " + existing.naturalKey()
                    + " is already registered on work item " + existing.getWorkItemId()
                    + ", not on " + workItemId);
        }
    }

    private WorkItemChange requireOwnChange(Long workItemId, Long changeId) {
        if (changeId == null) {
            throw new EntityNotFoundException("Change not found with id: null");
        }
        WorkItemChange change = changes.findById(changeId).orElse(null);
        if (change == null || !workItemId.equals(change.getWorkItemId())) {
            throw new EntityNotFoundException(
                    "Change " + changeId + " is not a change of work item " + workItemId);
        }
        return change;
    }

    private Long[] blockingIds(Long changeId) {
        List<Long> ids = new ArrayList<>();
        for (WorkItemChange c : changes.findByDependsOnChangeId(changeId)) {
            ids.add(c.getId());
        }
        return ids.toArray(new Long[0]);
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * WIKI4AI-230 part 5b: whether {@code changeId} is one of this item's changes. The
     * comment service needs this to reject a verdict that names someone else's change;
     * it is a lookup, not a permission check, and the caller already passed the item's
     * own access check.
     */
    @Transactional(readOnly = true)
    public boolean isChangeOf(Long workItemId, Long changeId) {
        return changes.findById(changeId)
                .map(change -> workItemId.equals(change.getWorkItemId()))
                .orElse(false);
    }

    /**
     * WIKI4AI-230 part 5b: the merge gate of one change, from the mirrored columns and
     * the verdicts the caller supplies.
     *
     * <p>This is the first call site of {@link MergeOrderCalculator} in production code.
     * Until now the calculator had tests and no caller, which is another way of saying
     * the answer it computes was never read by anything. The verdicts come from review
     * comments and the changes live here, so the join happens where both can be seen —
     * the comment service supplies the verdicts because only it can read them.
     */
    @Transactional(readOnly = true)
    public MergeGate gateOf(Long workItemId, Map<Long, ReviewVerdict> verdicts, Long changeId) {
        List<WorkItemChange> all = changes.findByWorkItemIdOrderByIdAsc(workItemId);
        Long projectId = items.findById(workItemId).map(WorkItem::getProjectId).orElse(null);
        boolean requireUpToDateBase = projectId == null ? false
                : projects.findById(projectId).map(Project::isRequireUpToDateBase).orElse(false);
        return MergeOrderCalculator.plan(all, verdicts, requireUpToDateBase).gates().get(changeId);
    }

    /**
     * WIKI4AI-230 part 5b: record that this change may now merge. The caller decides
     * <em>when</em> — only on the flip from not-ready to ready — because an event that
     * repeats on every review is an inbox that fills itself.
     */
    @Transactional
    public void recordReadyToMerge(Long workItemId, Long changeId, Long actorId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("change_id", changeId);
        changes.findById(changeId).ifPresent(change -> {
            payload.put("provider", change.getProvider());
            payload.put("iid", change.getIid());
            payload.put("branch", change.getBranch());
        });
        events.record(workItemId, actorId, WorkItemEvent.EVENT_READY_TO_MERGE,
                null, null, payload);
    }

}
