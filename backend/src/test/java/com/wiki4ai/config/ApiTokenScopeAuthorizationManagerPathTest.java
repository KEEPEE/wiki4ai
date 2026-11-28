package com.wiki4ai.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-140: the path set behind the {@code admin:resources} carve-out, pinned
 * directly. The integration test ({@code AdminResourcesScopeIntegrationTest}) proves
 * the behavior end to end; this class pins the boundary itself, because the dangerous
 * failure of a path test is not a wrong answer on a listed path — it is an unlisted
 * path quietly becoming one (or the reverse) when someone adds the next endpoint.
 *
 * <p>Everything here is a mutation path: the safe methods never consult the matcher,
 * so the test asks only what the ladder would ask.
 */
class ApiTokenScopeAuthorizationManagerPathTest {

    private static boolean matches(String path) {
        return ApiTokenScopeAuthorizationManager.isResourceManagementPath(
                new MockHttpServletRequest("PUT", path) {{
                    setRequestURI(path);
                }});
    }

    @Test
    @DisplayName("the five management shapes are in")
    void managementShapesMatch() {
        assertThat(matches("/api/v1/resources")).isTrue();                       // POST create
        assertThat(matches("/api/v1/resources/gpu-box")).isTrue();               // PUT/DELETE {key}
        assertThat(matches("/api/v1/resources/gpu-box/availability")).isTrue();  // PUT
        assertThat(matches("/api/v1/resources/gpu-box/override")).isTrue();      // POST
        assertThat(matches("/api/v1/resources/gpu-box/actions")).isTrue();       // PUT
        // The {key} shape is deliberately blind to what the segment says: a PUT or
        // DELETE on /api/v1/resources/due-actions hits the {key} ledger mapping (a
        // resource literally named "due-actions"), so it IS a management mutation.
        // The literal GET /due-actions never consults this test — safe methods do not.
        assertThat(matches("/api/v1/resources/due-actions")).isTrue();
    }

    @Test
    @DisplayName("the neighbours are out — reservations, reports, schedules, other families")
    void neighboursDoNotMatch() {
        assertThat(matches("/api/v1/resources/gpu-box/reserve")).isFalse();
        assertThat(matches("/api/v1/resources/gpu-box/action-results")).isFalse();
        assertThat(matches("/api/v1/resources/gpu-box/reservations")).isFalse();
        assertThat(matches("/api/v1/resources/gpu-box/schedule/next")).isFalse();
        assertThat(matches("/api/v1/reservations/7/release")).isFalse();
        // the actor family has the same shape and a different rule — it must stay out
        assertThat(matches("/api/v1/actors/5/availability")).isFalse();
        assertThat(matches("/api/v1/actors/5/override")).isFalse();
        assertThat(matches("/api/v1/vault/entries/1")).isFalse();
        assertThat(matches("/api/v1/tokens/3")).isFalse();
        // a deeper path is not one of the mappings either
        assertThat(matches("/api/v1/resources/gpu-box/availability/extra")).isFalse();
        assertThat(matches("/api/v1/resources/a/b/availability")).isFalse();
    }

    @Test
    @DisplayName("a trailing slash does not smuggle a management path past the test")
    void trailingSlashNormalizes() {
        assertThat(matches("/api/v1/resources/")).isTrue();
        assertThat(matches("/api/v1/resources/gpu-box/")).isTrue();
        assertThat(matches("/api/v1/resources/gpu-box/availability/")).isTrue();
    }
}
