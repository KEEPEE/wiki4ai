package com.wiki4ai.service;

import com.wiki4ai.dto.VaultReadAuditDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultReadAudit;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultReadAuditRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/**
 * The admin read side of the vault read audit (WIKI4AI-148, table V50).
 *
 * <p><b>The question this answers.</b> WIKI4AI-264 made vault reads by {@code w4a_}
 * tokens write a row each; this service is the door that reads those rows back — "which
 * agent read which entry, when, and was it a probe or a delivery". Without it the audit
 * is a diary nobody can open.
 *
 * <h2>Who may read the log — and why a vault grant is not enough</h2>
 * The audit is <em>evidence about agents</em>. A caller who can read the evidence of
 * their own reads can police themselves out of existence, so the gate is
 * {@link EffectiveAdmin#mayActAsAdmin(User)} and nothing else: a signed-in ADMIN session,
 * or an API token that carries the full {@code admin} scope <b>and</b> belongs to an
 * administrator. Deliberately excluded:
 * <ul>
 *   <li>a {@code read}+{@code write} token belonging to an administrator — the WIKI4AI-141
 *       rule: a token acts within its own scopes, not its owner's role;</li>
 *   <li>a token carrying a {@code vault:read:} or {@code vault:group:} grant — that grant
 *       buys entry contents, not the log of who read them. The incident that produced
 *       V50 was an agent reading entries it should not have; letting the same class of
 *       credential read the forensic trail is the hole this card exists to keep shut.</li>
 * </ul>
 * This is also why the endpoint's path is NOT under {@code /api/v1/vault/**}:
 * {@code VaultScopeAuthorizationManager} admits vault-granted tokens there by design, and
 * first-match-wins would hand them this read before any service gate could speak. The
 * path lives outside that matcher, and this gate is the one authority.
 *
 * <h2>Filters and paging</h2>
 * {@code actorId} and {@code entryId} are the card's two forensic questions ("what did
 * this actor read", "who touched this entry") and map onto exactly the two composite
 * indexes V50 creates ({@code (actor_id, created_at)}, {@code (entry_id, created_at)});
 * {@code granted} and {@code operation} ride the same query for free. Paging follows the
 * comments read of WIKI4AI-151: {@code page} 0-indexed, {@code size} default 50 clamped
 * to 1..100, newest first with an id tie-break so a page boundary is deterministic under
 * identical timestamps.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class VaultReadAuditQueryService {

    /** Same ceiling as the comments read (WIKI4AI-151): no unbounded forensic dump. */
    public static final int MAX_PAGE_SIZE = 100;

    /** The closed vocabulary of V50 / the entity CHECK — a filter outside it is a typo, not a query. */
    private static final List<String> OPERATIONS = List.of(
            VaultReadAudit.OPERATION_DETAIL,
            VaultReadAudit.OPERATION_LIST,
            VaultReadAudit.OPERATION_SEARCH,
            VaultReadAudit.OPERATION_EXPORT);

    private final VaultReadAuditRepository repository;
    private final UserRepository userRepository;
    private final EffectiveAdmin effectiveAdmin;

    /**
     * One page of audit rows, newest first.
     *
     * @param actorId  optional filter: reads made while acting as this actor
     * @param entryId  optional filter: reads that served or probed this entry
     * @param granted  optional tri-state as text: {@code "true"} (contents served) or
     *                 {@code "false"} (refused probe); null or blank means no filter.
     *                 Any other value is 400 — the same shape the comments read uses for
     *                 its tri-state payload filter.
     * @param operation optional filter from the closed vocabulary
     *                  ({@code detail|list|search|export}); any other value is 400.
     * @param page     0-indexed page number
     * @param size     page size, clamped to 1..{@value #MAX_PAGE_SIZE}
     * @param username authenticated principal name
     * @throws AccessDeniedException when the caller is not an ADMIN acting through a
     *         human session or a full-{@code admin}-scope token
     */
    public Page<VaultReadAuditDTO> list(Long actorId, Long entryId, String granted,
                                        String operation, int page, int size,
                                        String username) {
        requireAdminViewer(username);

        Boolean grantedFilter = parseGranted(granted);
        String operationFilter = normalizeOperation(operation);

        int pageSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int pageNumber = Math.max(page, 0);
        // No Sort in the Pageable on purpose: the repository query already carries the
        // ordering (createdAt DESC, id DESC) — same arrangement as the comments read.
        Pageable pageable = PageRequest.of(pageNumber, pageSize);

        return repository.searchPage(actorId, entryId, grantedFilter, operationFilter, pageable)
                .map(VaultReadAuditQueryService::toDTO);
    }

    /**
     * The one gate: ADMIN role carried by a credential that may carry it
     * ({@link EffectiveAdmin#mayActAsAdmin(User)} — human session or full
     * {@code admin} scope). The message names the excluded credential classes so a
     * caller holding a vault grant learns why their grant is not the answer.
     */
    private void requireAdminViewer(String username) {
        User user = userRepository.findByUsername(username).orElse(null);
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        throw new AccessDeniedException("You can only read the vault read audit as an "
                + "ADMIN user through a signed-in session or a token that carries the '"
                + ApiTokenService.SCOPE_ADMIN + "' scope. A vault grant "
                + "(vault:read, vault:group) reads entries, not the log of who read them.");
    }

    /** Tri-state text filter, the {@code needsHuman} convention of the comments read. */
    private static Boolean parseGranted(String granted) {
        if (granted == null || granted.isBlank()) {
            return null;
        }
        String value = granted.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value)) {
            return Boolean.FALSE;
        }
        throw new BadRequestException("Parameter 'granted' must be 'true' or 'false', got: "
                + granted);
    }

    /** Closed-vocabulary filter: blank means no filter, anything outside the four is 400. */
    private static String normalizeOperation(String operation) {
        if (operation == null || operation.isBlank()) {
            return null;
        }
        String value = operation.trim().toLowerCase(Locale.ROOT);
        if (!OPERATIONS.contains(value)) {
            throw new BadRequestException("Parameter 'operation' must be one of "
                    + OPERATIONS + ", got: " + operation);
        }
        return value;
    }

    private static VaultReadAuditDTO toDTO(VaultReadAudit row) {
        return VaultReadAuditDTO.builder()
                .id(row.getId())
                .actorId(row.getActorId())
                .tokenId(row.getTokenId())
                .userId(row.getUserId())
                .entryId(row.getEntryId())
                .operation(row.getOperation())
                .granted(row.isGranted())
                .sensitive(row.getSensitive())
                .createdAt(row.getCreatedAt())
                .build();
    }
}
