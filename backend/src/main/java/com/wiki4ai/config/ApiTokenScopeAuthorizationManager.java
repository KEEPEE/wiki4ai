package com.wiki4ai.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.function.Supplier;

/**
 * Enforces the scopes of a hashed API token on the request it authenticates
 * (WIKI4AI-197, REV-2 P0 #5).
 *
 * <p><b>The hole.</b> A {@code w4a_} token row carries a {@code scopes} column, the
 * filter turns each scope into a {@code SCOPE_*} authority, and the API lets a caller
 * choose those scopes when creating a token — so a token could be created with
 * {@code ["read"]} and the operator had every reason to believe it was a read-only
 * credential. But only two methods in the whole application read the
 * {@code SCOPE_*} authorities, both in {@code ResourceService}. Everything else asked
 * only "is the caller authenticated?", which every scope answers the same way. A
 * read-only token could therefore {@code DELETE} a document, and the scope that was
 * supposed to prevent it was decoration.
 *
 * <p><b>Why an {@code AuthorizationManager} and not per-endpoint annotations.</b> The
 * rule is uniform — verb against scope — and it must hold for endpoints that exist today
 * and for endpoints added next week. Annotations are opt-in, and an endpoint someone
 * forgets to annotate is a hole that looks like it is covered. One manager on
 * {@code anyRequest()} cannot be forgotten.
 *
 * <p><b>Web sessions are deliberately untouched.</b> A signed-in user's JWT carries no
 * scopes at all: the session <i>is</i> the identity, and the frontend would break if a
 * browser session suddenly needed a {@code write} scope to save a page. So the manager
 * only constrains requests whose authentication carries
 * {@link JwtAuthenticationFilter.ApiTokenAuthenticationDetails}, and allows everything
 * else through. That asymmetry is the whole design: scopes are a property of the
 * credential, and only the credential that declares them is bound by them.
 *
 * <p><b>The rule.</b> {@code read} answers GET and HEAD. {@code write} is required for
 * every mutating method. {@code admin} satisfies both, because it is the top of the
 * ladder and a token granted only {@code admin} would otherwise be unable to act at all.
 * A token with no scopes can read nothing and change nothing — an empty scope list is
 * read as "nothing granted", never as "everything".
 *
 * <p><b>The narrowed rung (WIKI4AI-140).</b> {@code admin:resources} is a reduction of
 * {@code admin} over one family, not a fourth verb. On the resource-management paths —
 * the ledger's create/update/delete and a resource's availability, override and actions,
 * the endpoints whose service-level rule is "ADMIN user or admin-scope token" — it
 * satisfies the mutation gate the way {@code write} does, and no further: it opens no
 * GET (reads still ask {@code read}; the grant is about managing, and an operator who
 * wants reads issues {@code read} too), it opens no other mutating path, and it does not
 * reach the reservation rules ({@code reserve} needs an actor and {@code write},
 * {@code release} keeps holder-or-ADMIN-or-full-admin). The ladder stays ladder-aware:
 * full {@code admin} short-circuits everything as before, so the new scope narrows
 * nothing that already worked. Passing this gate is not the whole answer on those paths:
 * the service behind them re-decides with the same scope pair, so a {@code write}-only
 * token still gets its 403 from {@code requireResourceAdmin} — the gate only stops
 * refusing a token that was explicitly granted the family.
 *
 * <p><b>Why the path test lives here and not in annotations.</b> Same argument as the
 * manager itself: one rule, visible in one place, that cannot be forgotten on the next
 * endpoint. The path set is spelled out segment by segment below and mirrors exactly
 * the endpoints {@code ResourceService}, {@code ResourceAvailabilityService} and
 * {@code ResourceActionService} gate with {@code requireResourceAdmin}; anything deeper
 * or unlisted ({@code /reserve}, {@code /action-results}, {@code /schedule/next}) keeps
 * the plain verb rule.
 *
 * <p><b>Denials carry a reason.</b> {@link AuthorizationDecision} has no field for one,
 * and a bare 403 tells an agent nothing about which scope to ask for, so the manager
 * leaves the reason on the request under {@link #DENIAL_REASON_ATTRIBUTE} and the access
 * denied handler configured in {@code SecurityConfig} puts it in the JSON body.
 */
public class ApiTokenScopeAuthorizationManager
        implements AuthorizationManager<RequestAuthorizationContext> {

    /** Request attribute holding the human-readable reason for the last scope denial. */
    public static final String DENIAL_REASON_ATTRIBUTE = "wiki4ai.scopeDenialReason";

    /**
     * Methods that change nothing. Everything not listed here is treated as mutating,
     * which is the safe direction for a list someone may not update: an unfamiliar verb
     * demands {@code write} rather than getting in for free.
     * <p>
     * {@code OPTIONS} never reaches here — CORS preflight is permitted earlier in the
     * chain, before any authentication exists.
     */
    private static boolean isSafeMethod(HttpMethod method) {
        return method == HttpMethod.GET || method == HttpMethod.HEAD;
    }

    @Override
    public AuthorizationDecision check(Supplier<Authentication> authenticationSupplier,
                                       RequestAuthorizationContext context) {
        Authentication authentication = authenticationSupplier.get();

        // Replicates what anyRequest().authenticated() meant, so replacing that rule with
        // this one does not quietly admit an unauthenticated caller. Anonymous is
        // rejected explicitly because Spring marks its anonymous token authenticated.
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return new AuthorizationDecision(false);
        }

        var details = JwtAuthenticationFilter.ApiTokenAuthenticationDetails.from(authentication);
        if (details.isEmpty()) {
            // A web session: no scopes declared, nothing to enforce.
            return new AuthorizationDecision(true);
        }

        List<String> scopes = details.get().scopes() != null
                ? details.get().scopes()
                : List.of();
        HttpMethod method = HttpMethod.valueOf(context.getRequest().getMethod());

        if (scopes.contains(com.wiki4ai.service.ApiTokenService.SCOPE_ADMIN)) {
            return new AuthorizationDecision(true);
        }

        if (isSafeMethod(method)) {
            if (scopes.contains(com.wiki4ai.service.ApiTokenService.SCOPE_READ)) {
                return new AuthorizationDecision(true);
            }
            return deny(context.getRequest(), method,
                    com.wiki4ai.service.ApiTokenService.SCOPE_READ, scopes);
        }

        if (scopes.contains(com.wiki4ai.service.ApiTokenService.SCOPE_WRITE)) {
            return new AuthorizationDecision(true);
        }

        // WIKI4AI-140: on the resource-management paths the narrowed grant
        // admin:resources satisfies the verb gate too. The service behind the path
        // re-decides with the same pair (admin or admin:resources), so this cannot
        // admit anything the service would not itself admit; it only stops the gate
        // from refusing, with a "write" message, a token that was granted the family.
        boolean resourceManagement = isResourceManagementPath(context.getRequest());
        if (resourceManagement
                && scopes.contains(com.wiki4ai.service.ApiTokenService.SCOPE_ADMIN_RESOURCES)) {
            return new AuthorizationDecision(true);
        }

        // On those paths the honest remedy is the family grant, not "write": a
        // write-only token passes the gate but is refused by the service, so telling
        // a caller without it to ask for "write" would send them in circles.
        String requiredScope = resourceManagement
                ? com.wiki4ai.service.ApiTokenService.SCOPE_ADMIN_RESOURCES
                : com.wiki4ai.service.ApiTokenService.SCOPE_WRITE;
        return deny(context.getRequest(), method, requiredScope, scopes);
    }

    /**
     * Whether this request addresses one of the resource-management endpoints of
     * WIKI4AI-140 — the endpoints whose service rule is "ADMIN user or admin-scope
     * token": {@code POST /api/v1/resources}, {@code PUT|DELETE /api/v1/resources/{key}},
     * {@code PUT …/{key}/availability}, {@code POST …/{key}/override},
     * {@code PUT …/{key}/actions}.
     *
     * <p>Segment-by-segment, and deliberately narrow: {@code /reserve},
     * {@code /action-results}, {@code /reservations}, {@code /schedule/next} and
     * {@code /due-actions} are not here — reservations and adapter reports keep their
     * own rules, and the safe methods never consult this test. The single-segment
     * {@code {key}} mirrors Spring's own path-variable matching: a key containing a
     * slash is not addressable under these mappings either, so a deeper path is simply
     * not a resource-management endpoint.
     */
    static boolean isResourceManagementPath(HttpServletRequest request) {
        String path = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.equals("/api/v1/resources")) {
            return true;
        }
        if (!path.startsWith("/api/v1/resources/")) {
            return false;
        }
        String rest = path.substring("/api/v1/resources/".length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            return true; // /api/v1/resources/{key}
        }
        String sub = rest.substring(slash + 1);
        if (sub.indexOf('/') >= 0) {
            return false;
        }
        return sub.equals("availability") || sub.equals("override") || sub.equals("actions");
    }

    /**
     * Record why this request is being refused and refuse it.
     * <p>
     * The message names the scope that is missing and lists the scopes the token does
     * have, because the actionable next step for an agent is to be issued a token with a
     * different scope — and the only way it can know that is if the answer says so.
     */
    private AuthorizationDecision deny(HttpServletRequest request,
                                       HttpMethod method,
                                       String requiredScope,
                                       List<String> heldScopes) {
        request.setAttribute(DENIAL_REASON_ATTRIBUTE,
                "This API token lacks the '" + requiredScope + "' scope required for " + method
                        + ". The token carries " + (heldScopes.isEmpty() ? "no scopes" : heldScopes)
                        + "; create a token that includes '" + requiredScope + "'.");
        return new AuthorizationDecision(false);
    }
}
