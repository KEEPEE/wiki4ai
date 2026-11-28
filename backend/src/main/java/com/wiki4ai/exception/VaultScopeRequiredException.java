package com.wiki4ai.exception;

/**
 * Raised when an API token reaches a vault entry its grants do not cover
 * (WIKI4AI-264). The fine-grained half of the vault rule:
 * {@code VaultScopeAuthorizationManager} refuses tokens that carry no vault grant at
 * all, and this exception refuses the token that carries one but asks for an entry the
 * grant does not name — the only place that can decide it, because only the controller
 * has the entry (and its {@code group_path}) loaded.
 *
 * <p>Carries the machine-readable code {@code VAULT_SCOPE_REQUIRED} in its own type so
 * {@code GlobalExceptionHandler} can put a {@code code} field in the 403 body — the same
 * field the filter-chain denial of the same rule carries — and an MCP client or CLI can
 * match on the code instead of parsing prose.
 */
public class VaultScopeRequiredException extends RuntimeException {

    public static final String CODE = "VAULT_SCOPE_REQUIRED";

    public VaultScopeRequiredException(String message) {
        super(message);
    }
}
