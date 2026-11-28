package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * OpenAPI assertions for the 228 surface (D-97, WIKI4AI-221).
 * <p>
 * Same reasoning as {@code OpenApiTimeFormatTests}: the test looks at the
 * <b>generated document</b>, not at the annotations. The document is the only
 * thing an agent reads when it opens {@code /v3/api-docs}, and annotations can
 * be rewritten while the document stays wrong — or the other way round.
 * <p>
 * What is asserted here is the shape D-97 promised: {@code role} stays and
 * {@code roleAlias} is added beside it, and the escalation policy cannot be
 * used to designate a director.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("OpenAPI: 228 povrch (D-97)")
class ProjectRoleAliasOpenApiTests {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode document() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body);
    }

    @Test
    @DisplayName("cesty existujú: alias na priradení, politika na projekte")
    void pathsAreDocumented() throws Exception {
        JsonNode paths = document().path("paths");

        assertThat(paths.has("/api/v1/projects/{projectId}/actors/{actorId}/alias"))
                .as("bez tejto cesty sa alias nedá nastaviť žiadnym generovaným klientom")
                .isTrue();
        assertThat(paths.path("/api/v1/projects/{projectId}/actors/{actorId}/alias").has("put"))
                .isTrue();

        JsonNode policy = paths.path("/api/v1/projects/{projectId}/escalation-policy");
        assertThat(policy.has("get")).isTrue();
        assertThat(policy.has("put")).isTrue();
    }

    @Test
    @DisplayName("D-97: ProjectActorDTO má 'role' AJ 'roleAlias' — aditívne, nie premenovanie")
    void actorSchemaKeepsRoleAndAddsAlias() throws Exception {
        JsonNode props = document().path("components").path("schemas")
                .path("ProjectActorDTO").path("properties");

        assertThat(props.has("role")).as("D-97: API vracia pôvodnú rolu").isTrue();
        assertThat(props.path("role").path("type").asText()).isEqualTo("string");
        assertThat(props.has("roleAlias")).as("D-97: alias sa len pridáva do nového poľa").isTrue();
        assertThat(props.path("roleAlias").path("type").asText()).isEqualTo("string");
    }

    @Test
    @DisplayName("politika: UTC dvojník s formátom a zoznam kategórií; riaditeľ nie je zapisovateľný")
    void policySchemaMatchesTheContract() throws Exception {
        JsonNode schemas = document().path("components").path("schemas");

        JsonNode read = schemas.path("ProjectEscalationPolicyDTO").path("properties");
        assertThat(read.path("updatedAtUtc").path("type").asText()).isEqualTo("string");
        // Formát je to, čomu verí generovaný klient — bez neho je dvojník len reťazec.
        assertThat(read.path("updatedAtUtc").path("format").asText()).isEqualTo("date-time");
        assertThat(read.path("reservedCategories").path("type").asText()).isEqualTo("array");

        JsonNode write = schemas.path("ProjectEscalationPolicyUpdateDTO").path("properties");
        assertThat(write.has("reservedCategories")).isTrue();
        assertThat(write.has("mandate")).isTrue();
        assertThat(write.has("directorActorId"))
                .as("D-97: riaditeľa určuje alias 'director' na priradení actora; "
                        + "politika je zrkadlo a dokument nesmie ponúkať cestu, ktorá ho obíde")
                .isFalse();
    }
}
