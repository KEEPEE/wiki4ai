package com.wiki4ai.config;

import com.wiki4ai.service.VaultScopes;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Refuses the vault to an API token that was not granted one (WIKI4AI-264).
 *
 * <p><b>The hole.</b> Every vault endpoint checked ownership by username
 * ({@code getCurrentUserId()} from {@code auth.getName()}), and every agent token is
 * bound to the same user as its owner's browser session. So a {@code w4a_} token — the
 * credential an agent holds — passed that check for <i>every</i> entry of the owner's
 * vault: host SSH/sudo passwords, the GitLab PAT, other credentials, and the tokens of
 * other actors. On 2026-11-24 exactly that happened: actor 5 read the entry holding the
 * host's sudo password and logged in over SSH. D-67 said agents must not do this; the
 * code asked a different question, so the rule was decoration.
 *
 * <p><b>Why a second {@code AuthorizationManager} on a vault matcher, and not a branch
 * inside {@link ApiTokenScopeAuthorizationManager}.</b> The two rules answer different
 * questions. The scope manager asks "does this credential carry the verb's scope?" — a
 * uniform read/write ladder over the whole API. This one asks "was this credential
 * <i>named</i> in the vault at all?" — a default-deny carve-out for one resource family,
 * with its own error code and its own grant grammar. Folding them would make the vault
 * carve-out invisible to anyone reading the general rule, and the general rule is the
 * one that must stay simple enough to audit. Spring evaluates request matchers in order
 * and the first match wins, so {@code SecurityConfig} registers this manager on
 * {@code /api/v1/vault/**} <b>before</b> the scope manager on {@code anyRequest()}: the
 * vault paths are decided here and never reach the ladder. The same "one manager, not
 * per-endpoint annotations" argument from WIKI4AI-197 applies unchanged — an endpoint
 * someone forgets to annotate is a hole that looks covered, and the vault grew a v2
 * controller nobody thought about.
 *
 * <p><b>The rule.</b> A request whose authentication carries no
 * {@link JwtAuthenticationFilter.ApiTokenAuthenticationDetails} is a human session and
 * passes untouched (AC: the human's JWT behaves exactly as before — the vault is the
 * human's own store). A {@code w4a_} token passes this gate only for a safe method
 * (GET/HEAD) <b>and</b> only when it carries at least one vault grant
 * ({@code vault:read:<ids>} or {@code vault:group:<path>}, see {@link VaultScopes}).
 * Everything else — every mutating method, every token without a grant — is refused with
 * 403 and the code {@code VAULT_SCOPE_REQUIRED}. Which entry a grant actually covers is
 * decided in {@code VaultController}, because only there the entry (and its
 * {@code group_path}) is loaded; this gate decides only whether the token may knock.
 *
 * <p><b>Writes need the {@code vault:write} scope.</b> The first version of this card made
 * every write human-only; the owner reversed that on 2026-11-26 (agents must be able to
 * file the credentials they produce). The permission is an ordinary named scope the human
 * ticks on the token ({@link com.wiki4ai.service.ApiTokenService#SCOPE_VAULT_WRITE}). It
 * opens exactly {@code POST /api/v1/vault/entries} and {@code PUT /api/v1/vault/entries/{id}};
 * this gate lets those requests knock, {@code VaultController} limits an update to entries
 * the token's read grants cover. Delete, master password, KDBX import and the v2 key
 * endpoints stay human-only.
 *
 * <p><b>Denials carry a reason and a code.</b> Same mechanism as WIKI4AI-197: the reason
 * goes on the request under {@link ApiTokenScopeAuthorizationManager#DENIAL_REASON_ATTRIBUTE}
 * and the access-denied handler in {@code SecurityConfig} puts it in the body. This
 * manager additionally sets {@link #DENIAL_CODE_ATTRIBUTE} so the body carries a
 * machine-readable {@code code} an MCP client or CLI can match on instead of parsing
 * prose.
 */
public class VaultScopeAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    /** Request attribute holding the machine-readable code of the last vault denial. */
    public static final String DENIAL_CODE_ATTRIBUTE = "wiki4ai.vaultDenialCode";

    /**
     * Same safe-method direction as the scope manager: anything not listed demands more
     * than a read, and an unfamiliar verb gets refused rather than getting in for free.
     * OPTIONS never reaches here — CORS preflight is permitted earlier in the chain.
     */
    private static boolean isSafeMethod(HttpMethod method) {
        return method == HttpMethod.GET || method == HttpMethod.HEAD;
    }

    /** The only two write endpoints the {@code vault:write} scope opens. */
    private static final Pattern ENTRY_WRITE_PATH = Pattern.compile("^/api/v1/vault/entries(/[0-9]+)?/?$");

    private static boolean isEntryWrite(HttpMethod method, HttpServletRequest request) {
        String path = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && path.startsWith(ctx)) {
            path = path.substring(ctx.length());
        }
        var m = ENTRY_WRITE_PATH.matcher(path);
        if (!m.matches()) {
            return false;
        }
        boolean hasId = m.group(1) != null;
        return (method == HttpMethod.POST && !hasId) || (method == HttpMethod.PUT && hasId);
    }

    @Override
    public AuthorizationDecision check(Supplier<Authentication> authenticationSupplier,
                                       RequestAuthorizationContext context) {
        Authentication authentication = authenticationSupplier.get();

        // Replicates what anyRequest().authenticated() meant, so adding this matcher
        // ahead of the scope manager does not quietly admit an unauthenticated caller.
        // Anonymous is rejected explicitly because Spring marks its anonymous token
        // authenticated.
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return new AuthorizationDecision(false);
        }

        var details = JwtAuthenticationFilter.ApiTokenAuthenticationDetails.from(authentication);
        if (details.isEmpty()) {
            // A human session: the vault is their own store, nothing changes for them.
            return new AuthorizationDecision(true);
        }

        List<String> scopes = details.get().scopes() != null ? details.get().scopes() : List.of();
        VaultScopes grants = VaultScopes.from(scopes);
        HttpMethod method = HttpMethod.valueOf(context.getRequest().getMethod());

        if (isSafeMethod(method) && grants.hasAnyGrant()) {
            // The token may knock. Which entries the grant covers is enforced where the
            // entry is loaded — VaultController filters lists and checks detail ids.
            return new AuthorizationDecision(true);
        }

        if (scopes.contains(com.wiki4ai.service.ApiTokenService.SCOPE_VAULT_WRITE)
                && isEntryWrite(method, context.getRequest())) {
            // Create or update of an entry with the vault:write scope. An update is limited
            // to entries the read grants cover in VaultController, where the entry is loaded.
            return new AuthorizationDecision(true);
        }

        return deny(context.getRequest(), method, grants, scopes);
    }

    /**
     * Record why this request is refused and refuse it. The message names the code, the
     * grant grammar and what the token does carry, because the only remedy for an agent
     * is to be issued a different token — and it can know that only if the answer says so.
     */
    private AuthorizationDecision deny(HttpServletRequest request,
                                       HttpMethod method,
                                       VaultScopes grants,
                                       List<String> heldScopes) {
        // Two refusals wear the same code but say different things, and the agent can
        // only act on the one it is actually hearing: a token that already has a vault
        // grant is told which scope it lacks for a write, a token with none is told how
        // to get read access first.
        String what = grants.hasAnyGrant()
                ? "this API token carries a vault grant, but not the right to do this. Creating and updating "
                        + "entries needs the '" + com.wiki4ai.service.ApiTokenService.SCOPE_VAULT_WRITE
                        + "' scope on the token (tick it in the profile); deleting, the master password, "
                        + "import and the v2 key endpoints are human-only. "
                : "this API token has no vault access. Vault endpoints require an explicit "
                        + "grant issued by a human — '" + VaultScopes.VAULT_READ_PREFIX
                        + "<entryId[,entryId…]>' for named entries or '"
                        + VaultScopes.VAULT_GROUP_PREFIX + "<groupPath>' for a folder — "
                        + "and creating or updating entries needs the '"
                        + com.wiki4ai.service.ApiTokenService.SCOPE_VAULT_WRITE + "' scope. ";
        String reason = VaultScopes.VAULT_SCOPE_REQUIRED + ": " + what
                + "The token carries "
                + (heldScopes.isEmpty() ? "no scopes" : heldScopes) + ".";
        request.setAttribute(ApiTokenScopeAuthorizationManager.DENIAL_REASON_ATTRIBUTE, reason);
        request.setAttribute(DENIAL_CODE_ATTRIBUTE, VaultScopes.VAULT_SCOPE_REQUIRED);
        return new AuthorizationDecision(false);
    }
}
