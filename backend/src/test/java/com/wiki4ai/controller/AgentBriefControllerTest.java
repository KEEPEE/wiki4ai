package com.wiki4ai.controller;

import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.AgentBriefService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-227: the endpoint's own contract, sliced.
 *
 * <p>Two things are worth pinning at the HTTP layer, and neither is visible from the
 * service tests. The response is <b>Markdown, not JSON</b> — the brief is meant to be
 * pasted into an agent, and a JSON-wrapped document forces every consumer to unwrap it.
 * And the errors keep the shapes the API already uses: a wrong document slug is a 400
 * with a message, a project the caller cannot see is a 404, never a 200 with an empty
 * body. An endpoint that returns 200 with nothing is how a misconfigured brief becomes
 * an agent that silently runs without the rules.
 *
 * <p>The controller is its own bean on purpose, so this slice needs one mock and no
 * existing test slice had to change.
 */
@WebMvcTest(AgentBriefController.class)
@AutoConfigureMockMvc
@ImportAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
@ActiveProfiles("test")
@DisplayName("WIKI4AI-227: HTTP vrstva agent-brief")
class AgentBriefControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AgentBriefService agentBriefService;

    @Test
    @DisplayName("brief je text/markdown, nie JSON")
    void briefIsMarkdown() throws Exception {
        when(agentBriefService.brief(eq("my-project"), any(), any(), any(), any(), any()))
                .thenReturn("# Agent brief\n\n- nič nemaž\n");

        mockMvc.perform(get("/api/v1/projects/my-project/agent-brief"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/markdown"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("nič nemaž")));
    }

    @Test
    @DisplayName("parametre sa prenesú na službu tak, ako ich poslal volajúci")
    void parametersArePassedThrough() throws Exception {
        when(agentBriefService.brief(eq("my-project"), eq("dsh207-manager"), eq("pravidla"),
                eq("plan"), eq("adr"), any())).thenReturn("# ok\n");

        mockMvc.perform(get("/api/v1/projects/my-project/agent-brief")
                        .param("actor", "dsh207-manager")
                        .param("rules", "pravidla")
                        .param("plan", "plan")
                        .param("decisions", "adr"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("zlý slug dokumentu je 400 s hláškou")
    void badDocumentSlugIs400() throws Exception {
        when(agentBriefService.brief(any(), any(), any(), any(), any(), any()))
                .thenThrow(new BadRequestException("Document 'x' is not a document of this project."));

        mockMvc.perform(get("/api/v1/projects/my-project/agent-brief"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("not a document")));
    }

    @Test
    @DisplayName("neviditeľný projekt je 404, nie prázdny brief")
    void invisibleProjectIs404() throws Exception {
        when(agentBriefService.brief(any(), any(), any(), any(), any(), any()))
                .thenThrow(new EntityNotFoundException("Project not found with slug: secret"));

        mockMvc.perform(get("/api/v1/projects/secret/agent-brief"))
                .andExpect(status().isNotFound());
    }
}
