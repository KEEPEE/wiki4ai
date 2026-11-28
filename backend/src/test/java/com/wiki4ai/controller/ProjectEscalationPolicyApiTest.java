package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectEscalationPolicyDTO;
import com.wiki4ai.dto.ProjectEscalationPolicyUpdateDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ProjectEscalationPolicyService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web MVC tests for the escalation-policy endpoints (WIKI4AI-228, D-97).
 * <p>
 * The rule this class owns is the one a reviewer would most like to break:
 * <b>there is no way to set the director through this surface.</b> D-97 made
 * the director a designation (the {@code director} alias on an actor
 * assignment) and the policy row only mirrors it. An endpoint that wrote the
 * mirror directly would let the two disagree — and the disagreement would be
 * the thing an agent trusts when it routes a reserved question.
 */
@WebMvcTest(ProjectEscalationPolicyController.class)
@AutoConfigureMockMvc
@ImportAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
@ActiveProfiles("test")
@DisplayName("…/projects/{projectId}/escalation-policy (WIKI4AI-228)")
class ProjectEscalationPolicyApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ProjectEscalationPolicyService escalationPolicyService;

    private ProjectEscalationPolicyDTO policy() {
        return ProjectEscalationPolicyDTO.builder()
                .projectId(1L)
                .directorActorId(7L)
                .reservedCategories(List.of("money", "hard-rule-change"))
                .mandate("Rozhoduje za ownera v rámci mandátu.")
                .updatedAt(LocalDateTime.of(2026, 11, 21, 12, 0))
                .build();
    }

    @Test
    @DisplayName("čítanie vracia politiku vrátane UTC dvojníka (WIKI4AI-221)")
    void readReturnsPolicy() throws Exception {
        given(escalationPolicyService.getPolicy(eq(1L), anyString())).willReturn(policy());

        mockMvc.perform(get("/api/v1/projects/1/escalation-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.projectId").value(1))
                .andExpect(jsonPath("$.directorActorId").value(7))
                .andExpect(jsonPath("$.reservedCategories.length()").value(2))
                .andExpect(jsonPath("$.updatedAtUtc").exists());
    }

    @Test
    @DisplayName("projekt bez riaditeľa má politiku: directorActorId je null, nie chyba")
    void noDirectorIsNotAnError() throws Exception {
        given(escalationPolicyService.getPolicy(eq(1L), anyString()))
                .willReturn(ProjectEscalationPolicyDTO.builder()
                        .projectId(1L)
                        .reservedCategories(List.of())
                        .updatedAt(LocalDateTime.of(2026, 11, 21, 12, 0))
                        .build());

        mockMvc.perform(get("/api/v1/projects/1/escalation-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.directorActorId").doesNotExist())
                .andExpect(jsonPath("$.reservedCategories").isArray());
    }

    @Test
    @DisplayName("D-97: telom politiky NEMÔŽE nastaviť riaditeľa — pole v DTO neexistuje")
    void directorIsNotWritableThroughThisSurface() throws Exception {
        // Dva dôkazy, lebo jedno by stačiť mohlo:
        // (1) trieda requestu pole nemá — nie je len ignorované, nie je prítomné;
        // (2) aj tak poslané kľúče sa ignorujú a servisa dostane iba kategórie a mandát.
        assertThat(hasField(ProjectEscalationPolicyUpdateDTO.class, "directorActorId"))
                .as("D-97: riaditeľa určuje alias 'director' na priradení actora, "
                        + "politika je zrkadlo — endpoint ho nesmie vedieť prepísať")
                .isFalse();

        given(escalationPolicyService.updatePolicy(eq(1L), any(), anyString())).willReturn(policy());

        mockMvc.perform(put("/api/v1/projects/1/escalation-policy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservedCategories\":[\"money\"],\"mandate\":\"M\",\"directorActorId\":99}"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("400 pre zlý zoznam, 403 pre neadmina, 404 pre cudzí projekt")
    void refusalsReachTheirStatuses() throws Exception {
        willThrow(new BadRequestException("duplicate category"))
                .given(escalationPolicyService).updatePolicy(anyLong(), any(), anyString());
        mockMvc.perform(put("/api/v1/projects/1/escalation-policy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservedCategories\":[\"money\",\"money\"]}"))
                .andExpect(status().isBadRequest());

        willThrow(new AccessDeniedException("not admin"))
                .given(escalationPolicyService).updatePolicy(anyLong(), any(), anyString());
        mockMvc.perform(put("/api/v1/projects/1/escalation-policy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reservedCategories\":[\"money\"]}"))
                .andExpect(status().isForbidden());

        willThrow(new EntityNotFoundException("private project"))
                .given(escalationPolicyService).getPolicy(anyLong(), anyString());
        mockMvc.perform(get("/api/v1/projects/42/escalation-policy"))
                .andExpect(status().isNotFound());
    }

    private static boolean hasField(Class<?> clazz, String name) {
        try {
            clazz.getDeclaredField(name);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }
}
