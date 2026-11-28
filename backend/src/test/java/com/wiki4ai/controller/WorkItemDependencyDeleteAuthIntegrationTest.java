package com.wiki4ai.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-268: an unauthenticated caller of the dependency DELETE is answered by the
 * filter chain with 401, before any service gate speaks.
 *
 * <p>The delete tests of the card live in
 * {@code WorkItemDependencyDeleteIntegrationTest} with {@code addFilters = false} —
 * that is how the 236 family authenticates, and it is why the 401 row cannot be
 * tested there: with the chain bypassed, an anonymous caller reaches the service and
 * its AccessDenied answers 403. This class runs the real chain
 * ({@code security.enabled=true}) so the entry point answers first — the same split
 * WIKI4AI-148 used for {@code /api/v1/vault-read-audit}.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class WorkItemDependencyDeleteAuthIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("unauthenticated DELETE …/dependencies/{id}: 401 before any gate speaks")
    void unauthenticatedIs401() throws Exception {
        mockMvc.perform(delete("/api/v1/work-items/1/dependencies/2"))
                .andExpect(status().isUnauthorized());
    }
}
