package com.wiki4ai.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * WIKI4AI-221: druhá polovica akceptácie karty — OpenAPI dokument.
 *
 * <p>Test sa pozerá na vygenerovaný dokument, nie na anotácie. Dôvod: anotácie
 * môže niekto prepísať a dokument zostane rovnaký, alebo naopak — dokument je
 * to jediné, čo agent číta, keď si otvoria `/v3/api-docs`.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiTimeFormatTests {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode schemas() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andReturn().getResponse().getContentAsString();
        return mapper.readTree(body).path("components").path("schemas");
    }

    @Test
    void dokument_obsahuje_UTC_dvojníka_s_formátom_date_time() throws Exception {
        JsonNode comment = schemas().path("WorkItemCommentDTO").path("properties");

        assertThat(comment.has("createdAtUtc")).isTrue();
        assertThat(comment.path("createdAtUtc").path("type").asText()).isEqualTo("string");
        // Formát je to, čomu verí generovaný klient. Bez neho by bol dvojník len
        // ďalší reťazec a akceptácia karty by platila len na odpovede.
        assertThat(comment.path("createdAtUtc").path("format").asText()).isEqualTo("date-time");
    }

    @Test
    void naivné_pole_má_v_popise_pomenovaného_dvojníka() throws Exception {
        JsonNode createdAt = schemas().path("WorkItemCommentDTO").path("properties").path("createdAt");

        String description = createdAt.path("description").asText();
        assertThat(description).contains("UTC");
        assertThat(description).contains("createdAtUtc");
        // Typ sa nemení — to by bola zmena kontraktu (D-85).
        assertThat(createdAt.path("type").asText()).isEqualTo("string");
    }

    @Test
    void žiadne_UTC_pole_v_dokumente_nie_bez_formátu() throws Exception {
        JsonNode all = schemas();
        int utcProperties = 0;
        for (JsonNode schema : all) {
            JsonNode props = schema.path("properties");
            props.fieldNames().forEachRemaining(name -> {
                if (name.endsWith("Utc")) {
                    assertThat(props.path(name).path("format").asText())
                            .as("vlastnosť %s v dokumente", name)
                            .isEqualTo("date-time");
                }
            });
            utcProperties += countUtc(props);
        }
        // Protichodná zelená: sken dokumentu môže zlyhať ticho. Medza zodpovedá
        // skutočnému počtu dvojníkov (31) a je nižšie, aby nepukla pri menšom
        // premenovaní, ale vyššie, než je nula.
        assertThat(utcProperties).as("počet UTC vlastností v dokumente").isGreaterThanOrEqualTo(25);
    }

    @Test
    void každé_naivné_pole_s_dvojníkom_povie_kam_sa_pozerať() throws Exception {
        for (JsonNode schema : schemas()) {
            JsonNode props = schema.path("properties");
            for (var it = props.fields(); it.hasNext(); ) {
                var entry = it.next();
                String name = entry.getKey();
                if (name.endsWith("Utc") || !props.has(name + "Utc")) {
                    continue;
                }
                assertThat(entry.getValue().path("description").asText())
                        .as("popis naivného poľa %s", name)
                        .contains(name + "Utc");
            }
        }
    }

    private int countUtc(JsonNode props) {
        int n = 0;
        for (var it = props.fieldNames(); it.hasNext(); ) {
            if (it.next().endsWith("Utc")) {
                n++;
            }
        }
        return n;
    }
}
