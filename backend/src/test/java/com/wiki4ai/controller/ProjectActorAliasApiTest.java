package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectActorDTO;
import com.wiki4ai.dto.ProjectActorUpdateAliasDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ProjectActorService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web MVC tests for the role-alias endpoint (WIKI4AI-228, D-97).
 * <p>
 * The service is mocked here on purpose: the alias rules themselves are tested
 * against a real database in {@code ProjectActorAliasServiceTest}. What this
 * class owns is the <b>surface</b> — that the endpoint exists, that it answers
 * with both fields, and that each failure the service raises reaches the HTTP
 * status an agent can act on.
 * <p>
 * The first test is the one that carries D-97: the response must keep
 * {@code role} and add {@code roleAlias} beside it. If a future change starts
 * returning the alias <em>as</em> the role, every capability check downstream
 * silently changes meaning.
 */
@WebMvcTest(ProjectActorController.class)
@AutoConfigureMockMvc
@ImportAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
@ActiveProfiles("test")
@DisplayName("PUT …/actors/{actorId}/alias (WIKI4AI-228)")
class ProjectActorAliasApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ProjectActorService projectActorService;

    private ProjectActorDTO assignment(String role, String alias) {
        return ProjectActorDTO.builder()
                .id(11L)
                .projectId(1L)
                .actorId(7L)
                .role(role)
                .roleAlias(alias)
                .createdAt(LocalDateTime.of(2026, 10, 9, 10, 0))
                .build();
    }

    @Test
    @DisplayName("D-97: odpoveď má pôvodnú rolu AJ alias, nie alias namiesto role")
    void roleAndAliasTravelSeparately() throws Exception {
        given(projectActorService.assignRoleAlias(eq(1L), eq(7L), any(), anyString()))
                .willReturn(assignment("worker", "reviewer"));

        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":\"reviewer\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("worker"))
                .andExpect(jsonPath("$.roleAlias").value("reviewer"));
    }

    @Test
    @DisplayName("null v tele je platná operácia: alias sa maže, nie 400")
    void nullClearsAlias() throws Exception {
        given(projectActorService.assignRoleAlias(eq(1L), eq(7L), any(), anyString()))
                .willReturn(assignment("worker", null));

        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roleAlias").doesNotExist());

        ArgumentCaptor<ProjectActorUpdateAliasDTO> sent =
                ArgumentCaptor.forClass(ProjectActorUpdateAliasDTO.class);
        org.mockito.Mockito.verify(projectActorService)
                .assignRoleAlias(eq(1L), eq(7L), sent.capture(), anyString());
        assertThat(sent.getValue().getRoleAlias()).isNull();
    }

    @Test
    @DisplayName("409 menuje súčasného držiteľa, aby sa dal odstrániť vedome")
    void duplicateAliasIs409NamingTheHolder() throws Exception {
        willThrow(new IllegalArgumentException(
                "Actor 9 already holds the alias 'director' in project 1 — one actor per project per alias."))
                .given(projectActorService).assignRoleAlias(anyLong(), anyLong(), any(), anyString());

        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":\"director\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Actor 9")));
    }

    @Test
    @DisplayName("slovvná zásoba mimo zoznamu je 400")
    void unknownAliasIs400() throws Exception {
        willThrow(new BadRequestException("Invalid role alias 'boss'. Allowed values: owner, director"))
                .given(projectActorService).assignRoleAlias(anyLong(), anyLong(), any(), anyString());

        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":\"boss\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("cudzinec 403, neexistujúce priradenie 404")
    void refusalsReachTheirStatuses() throws Exception {
        willThrow(new AccessDeniedException("not admin"))
                .given(projectActorService).assignRoleAlias(anyLong(), anyLong(), any(), anyString());
        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":\"worker\"}"))
                .andExpect(status().isForbidden());

        willThrow(new EntityNotFoundException("no assignment"))
                .given(projectActorService).assignRoleAlias(anyLong(), anyLong(), any(), anyString());
        mockMvc.perform(put("/api/v1/projects/1/actors/7/alias")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleAlias\":\"worker\"}"))
                .andExpect(status().isNotFound());
    }
}
