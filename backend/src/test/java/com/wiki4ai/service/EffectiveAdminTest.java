package com.wiki4ai.service;

import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * WIKI4AI-141: the unit half of the central rule. The integration class
 * {@code AdminRoleAgentTokenGuardIntegrationTest} proves the gates refuse a real
 * token end to end; this class pins the helper every gate now calls, so the
 * distinction — human session vs API token, and inside the token the {@code admin}
 * scope — is tested where it is defined, not only where it is used.
 */
class EffectiveAdminTest {

    private final EffectiveAdmin effectiveAdmin = new EffectiveAdmin(mock(UserRepository.class));

    @BeforeEach
    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static User user(Role role) {
        User user = new User();
        user.setId(1L);
        user.setUsername("someone");
        user.setRole(role);
        return user;
    }

    /** Stand in for the filter: an authenticated principal carrying token details. */
    private static void authenticateWithToken(List<String> scopes) {
        UsernamePasswordAuthenticationToken auth =
                new UsernamePasswordAuthenticationToken("someone", null, List.of());
        auth.setDetails(new ApiTokenAuthenticationDetails(7L, 1L, 9L, scopes));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    /** A human session: an authenticated principal with no token details. */
    private static void authenticateAsSession() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("someone", null, List.of()));
    }

    @Test
    @DisplayName("no authentication at all is not an API token — the helper reads it as a session")
    void noAuthenticationIsNotAToken() {
        assertThat(effectiveAdmin.isHumanSession()).isTrue();
        assertThat(effectiveAdmin.credentialMayCarryAdmin()).isTrue();
        // Unit callers without a SecurityContext keep the pre-141 behavior; only real
        // token-bearing requests are tightened.
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isTrue();
    }

    @Test
    @DisplayName("a human session may carry the ADMIN role — the session is the identity")
    void humanSessionMayActAsAdmin() {
        authenticateAsSession();

        assertThat(effectiveAdmin.isHumanSession()).isTrue();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isTrue();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.USER))).isFalse();
    }

    @Test
    @DisplayName("the hole this card closes: an ADMIN-role owner does not travel into a read+write token")
    void readWriteTokenOfAdminOwnerMayNotActAsAdmin() {
        authenticateWithToken(List.of("read", "write"));

        assertThat(effectiveAdmin.isHumanSession()).isFalse();
        assertThat(effectiveAdmin.credentialMayCarryAdmin()).isFalse();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isFalse();
    }

    @Test
    @DisplayName("a token explicitly granted the admin scope may act as admin — the ladder is untouched")
    void adminScopeTokenMayActAsAdmin() {
        authenticateWithToken(List.of("read", "write", "admin"));

        assertThat(effectiveAdmin.isHumanSession()).isFalse();
        assertThat(effectiveAdmin.credentialMayCarryAdmin()).isTrue();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isTrue();
    }

    @Test
    @DisplayName("admin:resources is the resource family's rung, not the role's credential — no admin here")
    void adminResourcesIsNotAdminScope() {
        authenticateWithToken(List.of("read", "write", "admin:resources"));

        assertThat(effectiveAdmin.credentialMayCarryAdmin()).isFalse();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isFalse();
    }

    @Test
    @DisplayName("a token with no scopes declared carries nothing")
    void emptyScopesCarryNothing() {
        authenticateWithToken(List.of());

        assertThat(effectiveAdmin.credentialMayCarryAdmin()).isFalse();
        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.ADMIN))).isFalse();
    }

    @Test
    @DisplayName("the role half still gates: an admin-scoped token of a USER-role account is not admin")
    void scopeWithoutRoleIsNotEnough() {
        authenticateWithToken(List.of("admin"));

        assertThat(effectiveAdmin.mayActAsAdmin(user(Role.USER))).isFalse();
        assertThat(effectiveAdmin.mayActAsAdmin(null)).isFalse();
    }
}
