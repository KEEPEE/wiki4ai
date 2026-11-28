package com.wiki4ai.controller;

import com.wiki4ai.dto.ActorWakeConfigDTO;
import com.wiki4ai.dto.WakeDeliveryDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.WakeService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The HTTP shape of WIKI4AI-218: what a UI or a script sees.
 *
 * <p>Sliced on purpose — the service rules are tested in
 * {@code WakeServiceIntegrationTest}; here only the mapping of a handle to a
 * configuration, the error codes, and the one rule that must hold at the wire level:
 * the secret never comes back.</p>
 */
@WebMvcTest(ActorWakeController.class)
@AutoConfigureMockMvc
@ImportAutoConfiguration(exclude = {SecurityAutoConfiguration.class})
@ActiveProfiles("test")
@DisplayName("WIKI4AI-218: wake endpoints")
class ActorWakeControllerTest {

    @Autowired private MockMvc mockMvc;

    @MockBean private WakeService wakeService;

    private ActorWakeConfigDTO config() {
        ActorWakeConfigDTO dto = new ActorWakeConfigDTO();
        dto.setActorId(7L);
        dto.setHandle("dsh207-manager");
        dto.setAdapterType("webhook");
        dto.setUrlTemplate("https://example.invalid/hook");
        dto.setWindowMinutes(10);
        dto.setEnabled(true);
        dto.setSecretSet(true);
        dto.setCreatedAt(LocalDateTime.of(2026, 11, 21, 22, 30, 0));
        dto.setUpdatedAt(LocalDateTime.of(2026, 11, 21, 22, 31, 0));
        return dto;
    }

    @Test
    @DisplayName("PUT stores the configuration and never echoes the secret")
    void putReturnsConfigWithoutSecret() throws Exception {
        when(wakeService.configure(eq("dsh207-manager"), any(), any())).thenReturn(config());

        mockMvc.perform(put("/api/v1/actors/dsh207-manager/wake")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adapterType\":\"webhook\","
                                + "\"urlTemplate\":\"https://example.invalid/hook\","
                                + "\"secret\":\"hodnota-kto-sa-nevracia\","
                                + "\"windowMinutes\":10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.adapterType").value("webhook"))
                .andExpect(jsonPath("$.secretSet").value(true))
                .andExpect(jsonPath("$.createdAtUtc").value("2026-11-21T22:30:00Z"))
                .andExpect(jsonPath("$.secret").doesNotExist());
    }

    @Test
    @DisplayName("the log is readable and says what was coalesced")
    void logIsReadable() throws Exception {
        WakeDeliveryDTO sent = new WakeDeliveryDTO();
        sent.setId(1L);
        sent.setActorId(7L);
        sent.setAdapterType("webhook");
        sent.setOutcome("sent");
        sent.setEntryCount(5);
        sent.setStreams("comment");
        sent.setCreatedAt(LocalDateTime.of(2026, 11, 21, 22, 30, 0));

        WakeDeliveryDTO coalesced = new WakeDeliveryDTO();
        coalesced.setId(2L);
        coalesced.setActorId(7L);
        coalesced.setAdapterType("webhook");
        coalesced.setOutcome("coalesced");
        coalesced.setEntryCount(4);

        when(wakeService.log(eq("dsh207-manager"), anyInt(), anyInt(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(coalesced, sent),
                        org.springframework.data.domain.PageRequest.of(0, 20), 2));

        mockMvc.perform(get("/api/v1/actors/dsh207-manager/wake/log"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].outcome").value("coalesced"))
                .andExpect(jsonPath("$[1].entryCount").value(5))
                .andExpect(jsonPath("$[1].createdAtUtc").value("2026-11-21T22:30:00Z"));
    }

    @Test
    @DisplayName("an unknown adapter type is a 400 that says what exists")
    void unknownAdapterIs400() throws Exception {
        when(wakeService.configure(any(), any(), any()))
                .thenThrow(new BadRequestException(
                        "Unknown adapter_type 'pigeon'. Adapters registered: dsh, webhook."));

        mockMvc.perform(put("/api/v1/actors/dsh207-manager/wake")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adapterType\":\"pigeon\",\"urlTemplate\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("webhook")));
    }

    @Test
    @DisplayName("an unknown handle is 404, somebody else's handle is 403")
    void handleErrors() throws Exception {
        when(wakeService.configure(eq("ghost"), any(), any()))
                .thenThrow(new EntityNotFoundException("Actor not found with handle: ghost"));
        when(wakeService.configure(eq("other-agent"), any(), any()))
                .thenThrow(new AccessDeniedException("You can only configure actors that you own"));

        mockMvc.perform(put("/api/v1/actors/ghost/wake")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adapterType\":\"webhook\",\"urlTemplate\":\"x\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/actors/other-agent/wake")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adapterType\":\"webhook\",\"urlTemplate\":\"x\"}"))
                .andExpect(status().isForbidden());
    }
}
