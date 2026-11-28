package com.wiki4ai.service;

import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.dto.ApiTokenCreatedDTO;
import com.wiki4ai.dto.ApiTokenDTO;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.RateLimitExceededException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ApiToken;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import io.jsonwebtoken.Claims;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service layer for API tokens (WIKI4AI-135 / WIKI4AI-136).
 * <p>
 * A token created here is an opaque secret: {@code w4a_} + 32 base62 characters.
 * The plaintext is returned exactly once — in the creation response — and is never
 * stored, never listed and never logged. The database keeps only its SHA-256 hex
 * digest ({@code tokenHash}) and a short display prefix ({@code tokenPrefix}), so a
 * leaked table cannot hand out working credentials.
 * <p>
 * Because the plaintext is not stored, revocation is real: the auth filter looks the
 * token up by hash and refuses it when {@code revokedAt} is set or {@code expiresAt}
 * has passed. That is the whole point of the rework — the legacy clear-text JWT path
 * (verified by signature only) is left untouched and keeps working.
 * <p>
 * Ownership is enforced HERE, not in SecurityConfig: a token that belongs to someone
 * else is reported as not found (404), on read and on write alike, so the API never
 * confirms that someone else's token id exists.
 * <p>
 * <b>WIKI4AI-153 — the inventory is no longer flat for a token caller.</b> Ownership
 * answers <i>whose account</i> a row belongs to, and every {@code w4a_} token shares
 * its owner's account: a token bound to an agent actor could therefore read the whole
 * token inventory of the human behind it — the owner's own credentials, tokens bound
 * to other actors, an {@code admin}-scope token — id, scopes, prefix, lastUsed. That
 * was the leak found on WI 147 (result #1614): the inventory is a map of the account's
 * credentials, and an agent has no business reading it. Three rules now sit on top of
 * ownership, all keyed on the credential the request arrived with
 * ({@link EffectiveAdmin#currentApiToken()}, the same question {@code EffectiveAdmin}
 * answers for the ADMIN-role branch):
 * <ul>
 *   <li><b>A token bound to an actor</b> sees only rows bound to that same actor
 *       ({@code actor_id} equal to the calling token's actor). A row of another actor
 *       — or of the owner's own human use — is invisible on list and a 404 on per-id,
 *       the same non-confirming answer ownership already gives for another user.</li>
 *   <li><b>A token that carries the full {@code admin} scope</b> keeps the whole
 *       inventory of its owner account. That scope is the operator's explicit grant,
 *       and the agent guard ({@link #effectiveScopes}) makes it unreachable for a
 *       token bound to an agent actor, so this rung is never an agent's rung.
 *       {@code admin:resources} (WIKI4AI-140) deliberately does not open the token
 *       family — its own javadoc names tokens as outside its reach.</li>
 *   <li><b>An unbound token without {@code admin}</b> gets 403 on list and per-id: it
 *       has no actor to scope itself to, and inventing a partial visibility ("all
 *       unbound rows of the owner") would still hand out the account's credential map.
 *       The honest answer is that a credential does not enumerate credentials.</li>
 * </ul>
 * Revocation is token management, not token use: {@link #revokeToken} refuses every
 * token caller that lacks the full {@code admin} scope — including its own row — with
 * 403 before the id is even looked up, so the refusal cannot probe which ids exist.
 * Rotation of one's own id stays open (WIKI4AI-197 REV-2 P0 #6): it is secret hygiene
 * for the credential the caller is already carrying, it mints nothing new beyond that
 * row's replacement, and its own-id-only rule is pinned by its own tests. A human
 * session — any role — is untouched everywhere: the session is the identity, and an
 * account may always read and revoke its own credentials.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class ApiTokenService {

    // ── Scopes ────────────────────────────────────────────────────────────────

    /** Read-only access. */
    public static final String SCOPE_READ = "read";

    /** Read and write access. */
    public static final String SCOPE_WRITE = "write";

    /** Administrative access. Never granted to a token bound to an agent actor. */
    public static final String SCOPE_ADMIN = "admin";

    /**
     * A narrowed administrative grant for the resource family (WIKI4AI-140): the
     * resource-management mutations — create/update/delete of the ledger, availability,
     * overrides and actions of a resource — without the full {@code admin} scope. It is
     * a <b>reduction</b>, not a replacement: the full {@code admin} scope still satisfies
     * every resource mutation exactly as before, and a token without this scope behaves
     * exactly as it did before this scope existed.
     *
     * <p><b>What it does not grant.</b> Nothing outside the resource family: not the
     * vault (the vault grammar of WIKI4AI-264 is a separate grant), not tokens
     * ({@code /api/v1/tokens/**}), not users, not a project's escalation policy, and not
     * an <i>actor's</i> availability or override — that is a different family with a
     * different rule (owner-or-admin, {@code ActorAvailabilityService.requireWritableActor}),
     * and this scope deliberately does not reach it. It also does not grant holding or
     * releasing capacity: reservations keep their own rules (an actor for
     * {@code reserve}, holder-or-ADMIN-or-full-admin for {@code release}).
     *
     * <p><b>Agent-bound tokens.</b> Unlike the full {@code admin} scope, which the agent
     * guard refuses on a token bound to an agent actor, this scope is grantable to an
     * agent token — that is the point of the card: an agent that manages resource
     * schedules should not have to hold the whole of {@code admin}. The agent guard in
     * {@link #effectiveScopes} strips only {@code admin} and is untouched.
     */
    public static final String SCOPE_ADMIN_RESOURCES = "admin:resources";

    /**
     * Lets an API token <b>create and update vault entries</b> (owner's order of
     * 2026-11-26: agents must be able to file the credentials they produce). Like every
     * other scope it is ticked on the token in the profile UI, and it is a plain name,
     * not a grammar.
     *
     * <p>What it opens: {@code POST /api/v1/vault/entries} and {@code PUT
     * /api/v1/vault/entries/{id}}, nothing else — delete, the master password, KDBX import
     * and the v2 key endpoints stay human-only. What it does not change: reading is still
     * decided by the token's vault grants ({@code vault:read:<ids>} /
     * {@code vault:group:<path>}, WIKI4AI-264). An <i>update</i> is limited to entries
     * those grants let the token read, in the folder it is in and the folder it is moved
     * to; a <i>create</i> is open (it cannot overwrite anything).
     */
    public static final String SCOPE_VAULT_WRITE = "vault:write";

    /**
     * The scopes the API accepts. Kept here rather than in a DB CHECK constraint so
     * growing the set is a code change, not a migration. An unknown scope is a 400.
     * {@code admin:resources} is a fixed ladder token, not a prefix grammar like the
     * vault scopes of WIKI4AI-264 — there is no {@code admin:} family of sub-scopes, and
     * a near-miss ({@code admin:resource}, {@code admin:resources:}) is an unknown scope
     * and a 400, which is the same outcome the vault grammar produces for a malformed
     * grant.
     */
    public static final Set<String> ALLOWED_SCOPES =
            Set.of(SCOPE_READ, SCOPE_WRITE, SCOPE_ADMIN, SCOPE_ADMIN_RESOURCES, SCOPE_VAULT_WRITE);

    /** Scopes granted when the request does not ask for any. Never includes admin. */
    public static final List<String> DEFAULT_SCOPES = List.of(SCOPE_READ, SCOPE_WRITE);

    // ── Token format ──────────────────────────────────────────────────────────

    /** Length of the random part that follows the {@code w4a_} prefix. */
    public static final int TOKEN_BODY_LENGTH = 32;

    /** base62 alphabet: digits, lowercase, uppercase. */
    private static final String BASE62 =
            "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";

    /** Number of leading body characters stored for display ({@code tokenPrefix}). */
    private static final int PREFIX_LENGTH = 8;

    /** How many times a colliding hash is regenerated before giving up. */
    private static final int MAX_GENERATION_ATTEMPTS = 5;

    // ── Cache / throttling ────────────────────────────────────────────────────

    /**
     * How long a validated token may be served from the in-memory cache before the
     * database is consulted again (WIKI4AI-136). Revocation evicts the entry
     * immediately, so this TTL is only the worst-case propagation delay of a revoke
     * performed by another process.
     */
    public static final long CACHE_TTL_MILLIS = 60_000L;

    /**
     * Window in which {@code last_used_at} is not rewritten (same idea as the
     * WIKI4AI-133 heartbeat throttle), so authenticating a request does not add a
     * database write on every call.
     */
    public static final long LAST_USED_THROTTLE_SECONDS = 30L;

    private final ApiTokenRepository apiTokenRepository;
    private final ActorRepository actorRepository;
    private final UserRepository userRepository;

    /**
     * Used only by the legacy-token transition (WIKI4AI-253): the exchange endpoint
     * has to re-verify the credential the caller presented before it hands out a
     * replacement for it. Nothing else in this service parses a JWT.
     * <p>
     * An {@link ObjectProvider}, not the bean itself, because {@code JwtUtil} is
     * {@code @ConditionalOnProperty(security.enabled)}: with security switched off —
     * the test profile — there is no JWT to verify and no authenticated caller to
     * exchange anything for. A hard dependency would stop that context from starting;
     * a missing provider simply makes the exchange refuse, which is the honest answer.
     */
    private final ObjectProvider<JwtUtil> jwtUtilProvider;
    /**
     * Per-token sliding-window rate limiter (WIKI4AI-139). Consulted only for hashed
     * ({@code w4a_}) tokens and only after the token has already been proven valid,
     * so an invalid token still gets 401 and the legacy JWT path is untouched.
     */
    private final TokenRateLimiter tokenRateLimiter;

    /**
     * WIKI4AI-141: binding a token to an actor it does not belong to, and the kill
     * switch over somebody else's actor, are authorization decisions. Their ADMIN half
     * now requires a credential that may carry the role — a {@code write}-scope token
     * of an ADMIN owner can no longer re-bind tokens to foreign actors or kill them.
     */
    private final EffectiveAdmin effectiveAdmin;

    private final SecureRandom secureRandom = new SecureRandom();

    /**
     * In-memory validation cache keyed by token hash. Deliberately a plain
     * {@link ConcurrentHashMap} — no new dependency, no eviction daemon: entries are
     * small, bounded by the number of live tokens, and replaced on their TTL.
     */
    private final Map<String, CachedToken> validationCache = new ConcurrentHashMap<>();

    /**
     * What a validated hashed token resolves to. Immutable on purpose: it is handed
     * to the auth filter (and through it to the SecurityContext) outside the
     * persistence session, so it must not carry a managed entity.
     *
     * @param tokenId  id of the api_tokens row
     * @param userId   id of the owning user
     * @param username username of the owning user — becomes the SecurityContext principal
     * @param actorId  actor the token acts as, or null
     * @param scopes   effective scopes (admin already removed for agent-bound tokens)
     */
    public record ApiTokenPrincipal(Long tokenId, Long userId, String username, Long actorId, List<String> scopes) {}

    /** A cached validation result plus the moment it was written. */
    private record CachedToken(ApiTokenPrincipal principal, long writtenAtMillis) {}

    // ── Current-user resolution ───────────────────────────────────────────────

    /**
     * Resolve the requesting user from the authenticated username. Returns null for
     * anonymous callers (test mode with security disabled).
     */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    /**
     * Resolve the requesting user or reject the request (403) when no authenticated
     * user can be resolved. Token creation needs a concrete owner.
     */
    private User requireUser(String username) {
        User user = resolveUser(username);
        if (user == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return user;
    }

    // ── Create ────────────────────────────────────────────────────────────────

    /**
     * Create a hashed API token for the authenticated caller.
     * <p>
     * Validation (all 400 Bad Request): missing name, an expiry in the past, an
     * unknown scope, an actor that does not exist or that the caller may not use,
     * and asking for the {@code admin} scope on a token bound to an agent actor.
     *
     * @return the token metadata plus the plaintext — the only place the plaintext
     *         is ever returned
     */
    @Transactional
    public ApiTokenCreatedDTO createToken(TokenCreateRequestDTO dto, String username) {
        User user = requireUser(username);

        if (dto == null || dto.getName() == null || dto.getName().isBlank()) {
            throw new BadRequestException("Token name is required");
        }

        LocalDateTime expiresAt = dto.getExpiresAt();
        if (expiresAt != null && expiresAt.isBefore(LocalDateTime.now())) {
            throw new BadRequestException("Token expiration must not be in the past");
        }

        List<String> scopes = normalizeScopes(dto.getScopes());

        Long actorId = dto.getActorId();
        if (actorId != null) {
            Actor actor = requireUsableActor(actorId, user);
            // An agent may not be handed administrative power through its token.
            if (Actor.KIND_AGENT.equals(actor.getKind()) && scopes.contains(SCOPE_ADMIN)) {
                throw new BadRequestException(
                        "An agent token cannot be granted the '" + SCOPE_ADMIN + "' scope");
            }
        }

        String name = dto.getName().trim();

        GeneratedToken generated = generateAndSave(user, name, scopes, actorId, expiresAt);

        // The plaintext exists only here and in the response body below.
        return ApiTokenCreatedDTO.builder()
                .token(generated.plaintext())
                .metadata(convertToDTO(generated.token()))
                .build();
    }

    // ── Read ──────────────────────────────────────────────────────────────────

    /**
     * Whether the credential of the current request is a {@code w4a_} token that may
     * NOT see the whole inventory of its owner account (WIKI4AI-153).
     * <p>
     * Empty (a human session) means the caller is the account itself: full inventory.
     * A token carrying the full {@code admin} scope is the operator's explicit
     * administrative grant — and unreachable for an agent-bound token
     * ({@link #effectiveScopes} strips {@code admin} from an agent), so the rung never
     * belongs to an agent. Everything else — an agent-bound token, or an unbound
     * token on the ordinary ladder — is a credential, and a credential reads only
     * what its own actor scope covers.
     */
    private boolean callerIsScopeBoundToken() {
        Optional<ApiTokenAuthenticationDetails> token = effectiveAdmin.currentApiToken();
        if (token.isEmpty()) {
            return false;
        }
        List<String> scopes = token.get().scopes() != null ? token.get().scopes() : List.of();
        return !scopes.contains(SCOPE_ADMIN);
    }

    /**
     * The actor the calling token acts as, or null when the calling token is unbound.
     * Only meaningful when {@link #callerIsScopeBoundToken()} said true.
     */
    private Long callerTokenActorId() {
        return effectiveAdmin.currentApiToken()
                .map(ApiTokenAuthenticationDetails::actorId)
                .orElse(null);
    }

    /**
     * All tokens of the authenticated caller, newest first. Legacy rows are included
     * so the UI can show (and deprecate) them; no plaintext and no hash is exposed.
     * <p>
     * WIKI4AI-153: a token caller without the full {@code admin} scope does not get
     * the account's inventory. A token bound to an actor gets only the rows bound to
     * that same actor; an unbound token has no actor to scope to and is refused (403)
     * rather than shown a partial inventory that is still somebody else's credential
     * map. A human session sees everything it always saw.
     */
    public List<ApiTokenDTO> listTokens(String username) {
        User user = requireUser(username);
        List<ApiToken> rows = apiTokenRepository.findByUserIdOrderByCreatedAtDesc(user.getId());
        if (callerIsScopeBoundToken()) {
            Long actorId = callerTokenActorId();
            if (actorId == null) {
                throw new AccessDeniedException(
                        "An API token that is not bound to an actor cannot list API tokens: it has no actor"
                                + " to scope the inventory to, and the unscoped inventory belongs to the account"
                                + " that issued the credential, not to the credential. List tokens from a"
                                + " signed-in session, or use a token that carries the '" + SCOPE_ADMIN + "' scope.");
            }
            return rows.stream()
                    .filter(row -> actorId.equals(row.getActorId()))
                    .map(this::convertToDTO)
                    .toList();
        }
        return rows.stream().map(this::convertToDTO).toList();
    }

    /**
     * One token of the authenticated caller. Someone else's token is reported as
     * missing (404), the same pattern the rest of the project uses for private
     * resources.
     * <p>
     * WIKI4AI-153: for a token caller without the full {@code admin} scope, a row that
     * is not bound to the caller's own actor is the same 404 — the API already answers
     * "not yours" with "not found", and an agent must not learn that the owner's other
     * credentials exist. An unbound token caller is refused 403 (no actor to scope to),
     * matching the list rule.
     */
    public ApiTokenDTO getToken(Long id, String username) {
        User user = requireUser(username);
        ApiToken row = requireOwnedToken(id, user);
        if (callerIsScopeBoundToken()) {
            Long actorId = callerTokenActorId();
            if (actorId == null) {
                throw new AccessDeniedException(
                        "An API token that is not bound to an actor cannot read API-token records: it has no"
                                + " actor to scope the read to. Read token metadata from a signed-in session, or"
                                + " use a token that carries the '" + SCOPE_ADMIN + "' scope.");
            }
            if (!actorId.equals(row.getActorId())) {
                // Same answer as "does not exist" and as another user's row: the API
                // never confirms that this id belongs to the caller's own account.
                throw new EntityNotFoundException("API token not found");
            }
        }
        return convertToDTO(row);
    }

    // ── Revoke ────────────────────────────────────────────────────────────────

    /**
     * Soft-revoke a token: stamp {@code revokedAt} and evict its cache entry so the
     * next request carrying it is rejected immediately instead of after the TTL.
     * The row is kept for audit. Someone else's token is a 404.
     * <p>
     * WIKI4AI-153: revocation is token <i>management</i>, not token use, so it belongs
     * to a human session or to a token carrying the full {@code admin} scope. Every
     * other token caller is refused 403 — including on its own id — before the id is
     * looked up, so the answer cannot be used to probe which ids exist and a leaked
     * agent credential cannot tidy up after itself. (Rotating one's own id remains
     * open: WIKI4AI-197 REV-2 P0 #6 pinned it as secret hygiene for the credential the
     * caller is already carrying, and it is a different act from retiring a row.)
     *
     * @return true when this call changed the row, false when it was already revoked
     */
    @Transactional
    public boolean revokeToken(Long id, String username) {
        User user = requireUser(username);
        if (callerIsScopeBoundToken()) {
            throw new AccessDeniedException(
                    "An API token cannot revoke API tokens — not even its own row. Revocation is token"
                            + " management and belongs to the signed-in session that issued the credential, or"
                            + " to a token that carries the '" + SCOPE_ADMIN + "' scope. If the goal is a new"
                            + " secret for the credential you are carrying, rotate your own token id instead.");
        }
        ApiToken token = requireOwnedToken(id, user);

        boolean changed = token.revoke(LocalDateTime.now());
        // Evict unconditionally: even a no-op revoke must not leave a live entry
        // behind if some other path validated this token a moment ago.
        evict(token.getTokenHash());
        // WIKI4AI-253: a legacy row has no token_hash, so the hashed eviction alone
        // would leave its registration cached and the revoked token working.
        evictLegacyRow(token);
        return changed;
    }

    // ── Rotation (WIKI4AI-137) ────────────────────────────────────────────────

    /**
     * Rotate a hashed API token in ONE transaction: the old row is soft-revoked and
     * its replacement is created and flushed before the transaction commits, so no
     * observer can ever see "old still works, new not stored yet" or the reverse —
     * both rows change atomically when the transaction commits, and a failure of
     * either leaves the other unwritten.
     * <p>
     * The replacement inherits the old token's {@code name}, {@code scopes},
     * {@code actorId} and {@code expiresAt}: rotation is a secret swap, not a
     * re-issue with new policy. The plaintext of the new token is returned once, in
     * the same shape {@code createToken} returns.
     * <p>
     * Rejections: someone else's token → 404 (read and write alike); a legacy
     * clear-text JWT row → 400, because its plaintext is not reissuable (the row
     * stores the JWT itself, and the filter accepts it by signature, so there is no
     * secret to hand out a second time); an already revoked token → 409.
     *
     * @return the new token's plaintext plus its metadata
     */
    @Transactional
    public ApiTokenCreatedDTO rotateToken(Long id, String username) {
        User user = requireUser(username);
        ApiToken old = requireOwnedToken(id, user);

        if (!old.isHashed()) {
            throw new BadRequestException(
                    "Legacy API tokens cannot be rotated: their clear-text value is not reissuable. "
                            + "Create a new hashed token instead.");
        }

        if (old.isRevoked()) {
            throw new IllegalArgumentException(
                    "API token " + id + " is already revoked and cannot be rotated");
        }

        // Evict before the write: while this transaction is still open, a concurrent
        // request must not be able to re-populate the cache from the pre-revoke row.
        evict(old.getTokenHash());

        old.revoke(LocalDateTime.now());
        apiTokenRepository.saveAndFlush(old);

        GeneratedToken fresh = generateAndSave(user, old.getName(), storedScopes(old),
                old.getActorId(), old.getExpiresAt());

        // Evict again after the flush. The old row is revoked in the database now, so
        // an entry another thread wrote in the meantime is stale and must not live on
        // to the TTL: the next request carrying the old secret goes back to the row
        // and is refused with 401.
        evict(old.getTokenHash());

        return ApiTokenCreatedDTO.builder()
                .token(fresh.plaintext())
                .metadata(convertToDTO(fresh.token()))
                .build();
    }

    // ── Actor kill switch (WIKI4AI-137) ───────────────────────────────────────

    /**
     * Revoke every token bound to an actor at once, and evict the validation cache of
     * each of them — that last part is the point: a token that is sitting in the
     * cache right now must stop authenticating on its next request, not after the
     * TTL.
     * <p>
     * Ownership follows the rule {@code ApiTokenService} applies to {@code actorId}
     * when a token is created: the actor's owner, or an ADMIN for any actor. Anyone
     * else gets 404 — the API does not confirm that the actor exists.
     * <p>
     * Idempotent: a second call revokes nothing new and still succeeds. Already
     * revoked rows keep their original {@code revokedAt}.
     *
     * @return how many rows this call actually changed (0 on a repeat call)
     */
    @Transactional
    public int revokeActorTokens(Long actorId, String username) {
        User user = requireUser(username);
        requireOwnedActor(actorId, user);

        List<ApiToken> tokens = apiTokenRepository.findByActorId(actorId);
        LocalDateTime now = LocalDateTime.now();

        int changed = 0;
        for (ApiToken token : tokens) {
            if (token.revoke(now)) {
                changed++;
            }
            // Unconditional, per token — same rule as revokeToken(): a no-op revoke
            // must still drop a live cache entry.
            evict(token.getTokenHash());
            evictLegacyRow(token);
        }

        if (!tokens.isEmpty()) {
            apiTokenRepository.flush();
        }
        return changed;
    }

    /**
     * Drop every cached validation result. Exposed so a caller that changes tokens
     * outside this service (or a test) can force the next request back to the
     * database.
     */
    public void clearValidationCache() {
        validationCache.clear();
        legacyRegistrationCache.clear();
    }

    /**
     * Number of live cache entries — for tests and for observability.
     */
    public int validationCacheSize() {
        return validationCache.size();
    }

    // ── Validation (used by JwtAuthenticationFilter) ──────────────────────────

    /**
     * Resolve a {@code w4a_} token to its principal, or empty when it must not
     * authenticate (unknown hash, revoked, expired).
     * <p>
     * Read-write transaction on purpose: a successful validation may refresh
     * {@code last_used_at}. The refresh is throttled twice — the in-memory entry
     * skips the call entirely inside the window, and the UPDATE's WHERE clause
     * refuses the write again so two instances cannot fight over the row.
     */
    @Transactional
    public Optional<ApiTokenPrincipal> authenticate(String rawToken) {
        if (rawToken == null || !rawToken.startsWith(ApiToken.HASHED_TOKEN_PREFIX)) {
            return Optional.empty();
        }

        String hash = sha256Hex(rawToken);
        long nowMillis = System.currentTimeMillis();

        CachedToken cached = validationCache.get(hash);
        if (cached != null && nowMillis - cached.writtenAtMillis() < CACHE_TTL_MILLIS) {
            // Inside the throttle window: no database work at all for this request.
            // WIKI4AI-139: the rate limit is enforced on cached validations too. A
            // cache hit is still a request, and skipping it here would make the limit
            // unenforceable for exactly the tokens that are used the most.
            enforceRateLimit(hash);
            if (nowMillis - cached.writtenAtMillis() >= LAST_USED_THROTTLE_SECONDS * 1000L) {
                touchLastUsed(cached.principal().tokenId(), LocalDateTime.now());
                validationCache.put(hash, new CachedToken(cached.principal(), nowMillis));
            }
            return Optional.of(cached.principal());
        }

        Optional<ApiToken> found = apiTokenRepository.findByTokenHash(hash);
        if (found.isEmpty()) {
            // Unknown token: no negative caching, so a token created a moment later
            // is accepted at once.
            validationCache.remove(hash);
            return Optional.empty();
        }

        ApiToken token = found.get();
        if (token.isRevoked() || token.isExpired()) {
            validationCache.remove(hash);
            return Optional.empty();
        }

        User owner = token.getUser();
        if (owner == null || owner.getId() == null || owner.getUsername() == null) {
            validationCache.remove(hash);
            return Optional.empty();
        }

        // WIKI4AI-197 (REV-2 P0 #4): the same rule the JWT branch of the filter now
        // applies, on the other door. A w4a_ token carries no subject — the account
        // comes from the row it resolves to — so the reserved name has to be refused
        // here rather than in the parse. Without it, an account named 'anonymous' could
        // still authenticate with a hashed token and be read as an unauthenticated
        // caller by every controller that compares against that literal.
        if (ReservedUsernames.isReserved(owner.getUsername())) {
            validationCache.remove(hash);
            return Optional.empty();
        }

        // WIKI4AI-139: the limit is applied only to a token that has already passed
        // every validity check. An unknown, revoked or expired token is still a 401,
        // never a 429 — throttling must not become a way to probe token existence.
        enforceRateLimit(hash);

        ApiTokenPrincipal principal = new ApiTokenPrincipal(
                token.getId(),
                owner.getId(),
                owner.getUsername(),
                token.getActorId(),
                effectiveScopes(token));

        touchLastUsed(token.getId(), LocalDateTime.now());
        validationCache.put(hash, new CachedToken(principal, nowMillis));
        return Optional.of(principal);
    }

    // ── Legacy named tokens (WIKI4AI-253) ─────────────────────────────────────

    /**
     * What a legacy named token resolves to when it is registered and live.
     * <p>
     * It carries no credential material on purpose — no value, no hash, no signature.
     * The row id, the token's NAME and its owner are all the auth filter needs to log
     * a useful warning and all the exchange endpoint needs to mint a replacement.
     *
     * @param tokenId  id of the {@code api_tokens} row that vouches for the token
     * @param name     the token's name, as its owner labelled it
     * @param username the owning account (the token's {@code sub}, confirmed against
     *                 the row's owner — the two must agree)
     */
    public record LegacyTokenRegistration(Long tokenId, String name, String username) {}

    /** A cached legacy lookup plus the moment it was written. */
    private record CachedLegacyRegistration(LegacyTokenRegistration registration, long writtenAtMillis) {}

    /**
     * Cache of legacy-token registrations, keyed by the SHA-256 of the presented
     * token — never by the token itself. Same TTL and the same eviction discipline as
     * {@code validationCache}, so revoking a legacy row stops the token on its next
     * request rather than after the TTL.
     */
    private final Map<String, CachedLegacyRegistration> legacyRegistrationCache = new ConcurrentHashMap<>();

    /**
     * Resolve a legacy named token — the clear-text JWT that
     * {@code AuthService.generateNamedApiToken} stored in {@code token_value} — to its
     * live row, or empty when it must not authenticate.
     * <p>
     * This is the gate that makes WIKI4AI-253's exception safe. A JWT with no
     * {@code exp} claim is accepted by the auth filter ONLY when a row in
     * {@code api_tokens} vouches for this exact value and that row is neither revoked
     * nor expired. The credential therefore has the property WIKI4AI-197 demanded —
     * it can be retired — and a token with no row behind it (deleted, or minted by a
     * path that never stored one) still gets a 401.
     * <p>
     * Why the lookup is not {@code findByTokenValue(token)}: that would send the
     * credential itself to the database as a query parameter, where a slow-query log
     * or {@code pg_stat_activity} could echo it. The candidate set is the owner's own
     * rows — a handful — and the comparison is SHA-256 against SHA-256 in Java, so the
     * presented value never reaches SQL as a value.
     *
     * @param rawToken the token exactly as it was presented (no {@code Bearer } prefix)
     * @param username the subject the caller claims, already verified by the JWT parse;
     *                 the row must belong to this same account
     * @return the registration, or empty for unknown / revoked / expired / mismatched
     */
    @Transactional
    public Optional<LegacyTokenRegistration> findRegisteredLegacyToken(String rawToken, String username) {
        if (rawToken == null || rawToken.isBlank()
                || rawToken.startsWith(ApiToken.HASHED_TOKEN_PREFIX)) {
            return Optional.empty();
        }

        String hash = sha256Hex(rawToken);
        long nowMillis = System.currentTimeMillis();

        CachedLegacyRegistration cached = legacyRegistrationCache.get(hash);
        if (cached != null && nowMillis - cached.writtenAtMillis() < CACHE_TTL_MILLIS) {
            return Optional.of(cached.registration());
        }

        User owner = resolveUser(username);
        if (owner == null) {
            legacyRegistrationCache.remove(hash);
            return Optional.empty();
        }

        Optional<ApiToken> match = apiTokenRepository.findByUserId(owner.getId()).stream()
                .filter(row -> row.getTokenValue() != null)
                .filter(row -> sha256Hex(row.getTokenValue()).equals(hash))
                .findFirst();

        if (match.isEmpty() || match.get().isRevoked() || match.get().isExpired()) {
            // No negative caching, mirroring authenticate(): a row written a moment
            // later must be honoured at once, and a cached "no" would hide it.
            legacyRegistrationCache.remove(hash);
            return Optional.empty();
        }

        ApiToken row = match.get();
        LegacyTokenRegistration registration =
                new LegacyTokenRegistration(row.getId(), row.getName(), owner.getUsername());

        touchLastUsed(row.getId(), LocalDateTime.now());
        legacyRegistrationCache.put(hash, new CachedLegacyRegistration(registration, nowMillis));
        return Optional.of(registration);
    }

    /**
     * Exchange a legacy named token for a new hashed {@code w4a_} token
     * (WIKI4AI-253) — the migration path for holders the {@code exp} rule would
     * otherwise lock out.
     * <p>
     * The caller proves the old credential by presenting it; it is re-verified here
     * (signature, {@code type=ACCESS}, no expiry) and must resolve to a live row
     * through {@link #findRegisteredLegacyToken}. The replacement is created by
     * {@link #createToken}, so it inherits the same scope and actor policy as any
     * token created from a session: {@code name} and scopes come from the old row,
     * and the plaintext is returned exactly once, here.
     * <p>
     * <b>The old row is deliberately NOT revoked.</b> It stays valid until its owner
     * revokes it — and revoking it now genuinely works, which is the point of the
     * transition. Auto-revoking here would lock out a client that never received the
     * response: the new plaintext is returned once and is not recoverable afterwards,
     * so a lost response with an auto-revoked old token means a permanently dead
     * account with no way back. The owner revokes the legacy row once the client has
     * switched; {@link #revokeToken} evicts the legacy cache, so that revoke bites on
     * the next request.
     *
     * @param bearerValue the raw {@code Authorization} value, with or without the
     *                    {@code Bearer } prefix
     * @param username    the authenticated principal of this request
     * @return the created token (plaintext once), or empty when the presented
     *         credential is not a registered, live, expiry-less legacy token
     */
    @Transactional
    public Optional<ApiTokenCreatedDTO> exchangeLegacyToken(String bearerValue, String username) {
        if (bearerValue == null || bearerValue.isBlank()) {
            return Optional.empty();
        }

        String token = bearerValue.startsWith("Bearer ")
                ? bearerValue.substring("Bearer ".length()).trim()
                : bearerValue.trim();
        if (token.isEmpty() || isHashedTokenFormat(token)) {
            // A w4a_ token has no legacy row to exchange and must not mint tokens at
            // all; TokenController refuses that caller before it reaches this method.
            return Optional.empty();
        }

        Claims claims = jwtUtilProvider.getIfAvailable() == null ? null
                : jwtUtilProvider.getObject().parseAccessTokenAllowingMissingExpiry(token).orElse(null);
        if (claims == null || claims.getExpiration() != null) {
            // Only an expiry-less token needs this door. A token that carries an exp
            // already authenticates normally and can call POST /api/v1/tokens itself.
            return Optional.empty();
        }
        if (username == null || !username.equals(claims.getSubject())) {
            return Optional.empty();
        }

        LegacyTokenRegistration registration =
                findRegisteredLegacyToken(token, username).orElse(null);
        if (registration == null) {
            return Optional.empty();
        }

        ApiToken oldRow = apiTokenRepository.findById(registration.tokenId()).orElse(null);
        if (oldRow == null) {
            return Optional.empty();
        }

        TokenCreateRequestDTO request = new TokenCreateRequestDTO();
        request.setName(oldRow.getName());
        request.setScopes(storedScopes(oldRow));
        request.setActorId(oldRow.getActorId());
        request.setExpiresAt(null);   // hashed tokens are revocable; expiry is optional

        ApiTokenCreatedDTO created = createToken(request, username);

        // Names the tokens; never carries a value, a hash or a signature.
        log.info("Legacy API token '{}' (id {}) was exchanged for a new hashed token '{}' (id {}); "
                        + "the legacy row stays valid until its owner revokes it.",
                oldRow.getName(), oldRow.getId(), created.getMetadata().getName(),
                created.getMetadata().getId());
        return Optional.of(created);
    }

    /**
     * SHA-256 of a plaintext token as 64 lowercase hex characters — the form stored
     * in {@code token_hash} and used for the lookup.
     */
    public static String sha256Hex(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is required of every JVM; this cannot happen in practice.
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    /**
     * Generate {@code w4a_} + 32 base62 characters from a {@link SecureRandom}.
     * base64 is not used for the body: '+' and '/' would make the token ambiguous
     * when copied, and base62 keeps it a single shell- and URL-safe word.
     */
    private String generateTokenValue() {
        StringBuilder body = new StringBuilder(TOKEN_BODY_LENGTH);
        for (int i = 0; i < TOKEN_BODY_LENGTH; i++) {
            body.append(BASE62.charAt(secureRandom.nextInt(BASE62.length())));
        }
        return ApiToken.HASHED_TOKEN_PREFIX + body;
    }

    /**
     * A freshly generated hashed token: the plaintext (returned to the caller once)
     * and the row that was stored for it. Used by both create and rotate so the two
     * paths cannot drift apart.
     */
    private record GeneratedToken(String plaintext, ApiToken token) {}

    /**
     * Generate a unique secret and store its row. Shared by {@code createToken} and
     * {@code rotateToken}.
     * <p>
     * A hash collision between two freshly generated tokens is on the order of
     * 2^-128, but checking before saving keeps the transaction clean: a constraint
     * violation would mark it rollback-only and the retry below could not run. The
     * pre-check is the cheap way to make the retry real.
     */
    private GeneratedToken generateAndSave(User user, String name, List<String> scopes,
                                           Long actorId, LocalDateTime expiresAt) {
        for (int attempt = 0; attempt < MAX_GENERATION_ATTEMPTS; attempt++) {
            String plaintext = generateTokenValue();
            String hash = sha256Hex(plaintext);

            if (apiTokenRepository.findByTokenHash(hash).isPresent()) {
                log.warn("Generated API token hash collided, retrying (attempt {})", attempt + 1);
                continue;
            }

            ApiToken token = ApiToken.builder()
                    .user(user)
                    .name(name)
                    .tokenValue(null)          // hashed tokens never store the plaintext
                    .tokenHash(hash)
                    .tokenPrefix(plaintext.substring(ApiToken.HASHED_TOKEN_PREFIX.length(),
                            ApiToken.HASHED_TOKEN_PREFIX.length() + PREFIX_LENGTH))
                    .scopes(String.join(" ", scopes))
                    .actorId(actorId)
                    .expiresAt(expiresAt)
                    .build();

            return new GeneratedToken(plaintext, apiTokenRepository.saveAndFlush(token));
        }

        throw new IllegalStateException("Could not generate a unique API token");
    }

    /**
     * Validate and normalize the requested scopes. Null or empty means the defaults.
     * Unknown scope → 400. Duplicates are collapsed, order is preserved.
     * <p>
     * WIKI4AI-264: the grammar grew past the three ladder scopes — a token can also be
     * granted a named slice of the vault ({@code vault:read:<ids>} /
     * {@code vault:group:<path>}, see {@link VaultScopes}). The grammar is validated
     * here, at issue time, because a scope that is stored but never parses at request
     * time reads as granted and behaves as denied — the worst of both.
     */
    private List<String> normalizeScopes(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return new ArrayList<>(DEFAULT_SCOPES);
        }

        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) {
                throw new BadRequestException("Scope must not be blank");
            }
            String scope = raw.trim().toLowerCase(Locale.ROOT);
            if (scope.startsWith(VaultScopes.VAULT_READ_PREFIX) || scope.startsWith(VaultScopes.VAULT_GROUP_PREFIX)) {
                if (!VaultScopes.isWellFormed(scope)) {
                    throw new BadRequestException(
                            "Malformed vault scope: '" + raw.trim() + "'. Expected '"
                                    + VaultScopes.VAULT_READ_PREFIX + "<entryId[,entryId…]>' or '"
                                    + VaultScopes.VAULT_GROUP_PREFIX + "<groupPath>' (no spaces, no empty path).");
                }
                // WIKI4AI-145: a well-formed group grant written with a trailing slash
                // ("vault:group:/work/") names the same folder as the slash-free form;
                // it is accepted unchanged and STORED normalized, so the row carries the
                // canonical spelling. The grammar itself is untouched.
                normalized.add(VaultScopes.normalizeScope(scope));
                continue;
            }
            if (!ALLOWED_SCOPES.contains(scope)) {
                throw new BadRequestException("Unknown scope: " + raw);
            }
            normalized.add(scope);
        }
        return new ArrayList<>(normalized);
    }

    /**
     * Scopes stored on a token, as a list. A token with no stored scope list gets
     * the defaults, so a row written before the rework still means something.
     * <p>
     * WIKI4AI-264: the filter keeps well-formed vault scopes as well as the ladder
     * scopes. Dropping them here would silently strip the grant between the row and the
     * request — the token would carry no vault scope no matter what the human issued.
     */
    private List<String> storedScopes(ApiToken token) {
        if (token.getScopes() == null || token.getScopes().isBlank()) {
            return new ArrayList<>(DEFAULT_SCOPES);
        }
        List<String> scopes = new ArrayList<>();
        for (String part : token.getScopes().split("\\s+")) {
            String scope = part.trim().toLowerCase(Locale.ROOT);
            if (!scope.isEmpty()
                    && (ALLOWED_SCOPES.contains(scope) || VaultScopes.isWellFormed(scope))) {
                // WIKI4AI-145: a row issued before the normalization may still carry
                // "vault:group:/work/"; it is kept and read as the canonical slash-free
                // grant, and rotation of such a row stores the canonical form. No
                // re-issue is needed for the grant to work.
                scopes.add(VaultScopes.normalizeScope(scope));
            }
        }
        return scopes.isEmpty() ? new ArrayList<>(DEFAULT_SCOPES) : scopes;
    }

    /**
     * Scopes a token actually gets on a request. The creation-time check is not the
     * only line of defence: if a row somehow pairs an agent actor with the admin
     * scope, the admin scope is dropped here as well.
     * <p>
     * {@code admin:resources} is deliberately NOT stripped here (WIKI4AI-140): it is
     * the grant an agent token is allowed to carry for the resource family, and the
     * agent guard's rule is about the full {@code admin} scope, which reaches vault,
     * tokens, users and everything else.
     */
    private List<String> effectiveScopes(ApiToken token) {
        List<String> scopes = storedScopes(token);
        if (token.getActorId() != null && scopes.contains(SCOPE_ADMIN)) {
            Actor actor = actorRepository.findById(token.getActorId()).orElse(null);
            if (actor != null && Actor.KIND_AGENT.equals(actor.getKind())) {
                List<String> withoutAdmin = new ArrayList<>(scopes);
                withoutAdmin.remove(SCOPE_ADMIN);
                return withoutAdmin;
            }
        }
        return scopes;
    }

    /**
     * Throttled {@code last_used_at} write. The database decides whether the row is
     * old enough to be refreshed, so this is at most one write per throttle window.
     */
    private void touchLastUsed(Long tokenId, LocalDateTime now) {
        if (tokenId == null) {
            return;
        }
        apiTokenRepository.touchLastUsedThrottled(tokenId, now, now.minusSeconds(LAST_USED_THROTTLE_SECONDS));
    }

    /**
     * Load a token and reject it (404) when it belongs to another user.
     */
    private ApiToken requireOwnedToken(Long id, User user) {
        if (id == null) {
            throw new EntityNotFoundException("API token not found");
        }
        ApiToken token = apiTokenRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("API token not found"));
        if (token.getUser() == null || !user.getId().equals(token.getUser().getId())) {
            // Same answer as "does not exist": the API never confirms that another
            // user owns this id.
            throw new EntityNotFoundException("API token not found");
        }
        return token;
    }

    /**
     * Load an actor the caller wants to bind a token to. 400 when it does not exist
     * or when the caller may not act as it: only the actor's owner, or an ADMIN whose
     * credential may carry the role (WIKI4AI-141), for any actor including
     * system-owned ones.
     */
    private Actor requireUsableActor(Long actorId, User user) {
        Actor actor = actorRepository.findById(actorId)
                .orElseThrow(() -> new BadRequestException("Actor not found: " + actorId));

        boolean isAdmin = effectiveAdmin.mayActAsAdmin(user);
        boolean isOwner = actor.getOwnerUserId() != null && actor.getOwnerUserId().equals(user.getId());
        if (!isAdmin && !isOwner) {
            throw new BadRequestException("Actor " + actorId + " does not belong to you");
        }
        return actor;
    }

    /**
     * Load an actor the caller wants to act on as a whole (the kill switch). Same
     * ownership rule as {@link #requireUsableActor} — owner or ADMIN — but a
     * different answer: 404, not 400. A caller who may not touch an actor is told the
     * actor does not exist, so the endpoint never confirms that someone else owns it.
     */
    private Actor requireOwnedActor(Long actorId, User user) {
        if (actorId == null) {
            throw new EntityNotFoundException("Actor not found");
        }
        Actor actor = actorRepository.findById(actorId)
                .orElseThrow(() -> new EntityNotFoundException("Actor not found: " + actorId));

        boolean isAdmin = effectiveAdmin.mayActAsAdmin(user);
        boolean isOwner = actor.getOwnerUserId() != null && actor.getOwnerUserId().equals(user.getId());
        if (!isAdmin && !isOwner) {
            // Same answer as "does not exist".
            throw new EntityNotFoundException("Actor not found: " + actorId);
        }
        return actor;
    }

    /**
     * Per-token rate limit gate (WIKI4AI-139).
     * <p>
     * The key is the token's SHA-256 hash — the same identity the token row is looked
     * up by — so two tokens of the same user have two independent budgets and one
     * noisy token cannot freeze its owner's other credentials. The limiter itself is
     * in-memory and dependency-free; this method only decides when it is consulted:
     * for hashed tokens that are already known to be valid.
     *
     * @throws RateLimitExceededException when this token's window is full
     */
    private void enforceRateLimit(String tokenHash) {
        if (tokenRateLimiter == null || tokenHash == null) {
            return;
        }
        if (!tokenRateLimiter.tryAcquire(tokenHash)) {
            throw new RateLimitExceededException(
                    "API token request limit exceeded. Try again in "
                            + tokenRateLimiter.retryAfterSeconds() + " second(s).",
                    tokenRateLimiter.retryAfterSeconds());
        }
    }

    /**
     * Manual entity → DTO conversion (this project does not use MapStruct). Never
     * copies {@code tokenValue} or {@code tokenHash}.
     */
    private ApiTokenDTO convertToDTO(ApiToken token) {
        return ApiTokenDTO.builder()
                .id(token.getId())
                .name(token.getName())
                .prefix(token.getTokenPrefix())
                .scopes(token.isHashed() ? storedScopes(token) : null)
                .actorId(token.getActorId())
                .expiresAt(token.getExpiresAt())
                .revokedAt(token.getRevokedAt())
                .lastUsedAt(token.getLastUsedAt())
                .createdAt(token.getCreatedAt())
                .hashed(token.isHashed())
                .build();
    }

    /**
     * Evict one cached validation result. Null-safe.
     */
    private void evict(String tokenHash) {
        if (tokenHash != null) {
            validationCache.remove(tokenHash);
        }
    }

    /**
     * Evict the legacy-registration entry of a row (WIKI4AI-253). A legacy row has no
     * {@code token_hash} — its stored value IS the JWT — so its cache key is the
     * SHA-256 of that stored value, which is the same key the presented token produces.
     * Without this, a revoked legacy token would keep authenticating from the cache for
     * up to {@value #CACHE_TTL_MILLIS} ms, and "revocation is what makes the exception
     * safe" would be a sentence on paper only.
     */
    private void evictLegacyRow(ApiToken token) {
        if (token != null && token.getTokenValue() != null) {
            legacyRegistrationCache.remove(sha256Hex(token.getTokenValue()));
        }
    }

    /**
     * Whether a string is a well-formed hashed token (prefix + 32 base62 characters).
     */
    public static boolean isHashedTokenFormat(String value) {
        if (value == null || value.length() != ApiToken.HASHED_TOKEN_PREFIX.length() + TOKEN_BODY_LENGTH) {
            return false;
        }
        if (!value.startsWith(ApiToken.HASHED_TOKEN_PREFIX)) {
            return false;
        }
        for (int i = ApiToken.HASHED_TOKEN_PREFIX.length(); i < value.length(); i++) {
            if (BASE62.indexOf(value.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }
}
