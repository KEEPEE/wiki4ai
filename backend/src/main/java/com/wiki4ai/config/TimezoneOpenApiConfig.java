package com.wiki4ai.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * WIKI4AI-221: OpenAPI nesmie tvrdiť, že naivný reťazec je `date-time` so zónou.
 *
 * <p>Karta znie „žiadne pole typu čas bez zóny v OpenAPI/MCP odpovediach". Kým
 * MCP odpovede rieši pridanie poľa, dokument je druhá polovica tej istej pravdy:
 * agent, ktorý si otvorí `/v3/api-docs`, vidí pri `createdAt` typ `string`,
 * formát `date-time` — a ten sľubuje to, čo hodnota nedrží. Reťazec
 * `2026-11-18T15:23:52.290343` ani `Z`, ani offset neobsahuje.
 *
 * <h2>Prečo customizer a nie anotácia na každom poli</h2>
 * Tridsaťpäť polí v 21 DTO je tridsaťpäť miest, kde sa na to o rok zabudne.
 * Customizer pracuje s hotovým dokumentom a pravidlo je odvodené zo štruktúry:
 * <em>pole, ktoré má vedľa seba dvojníka `<name>Utc`, je naivné.</em> Nové DTO
 * preto nemusí nič anotovať — stačí, že pridá dvojníka, a to strážca
 * `DtoTimeZoneGuardTests` vynúti.
 *
 * <h2>Prečo sa mení iba popis, nie typ</h2>
 * Typ naivného poľa v dokumente je to, čo si klienti už stiahli a na čo sa
 * napojili. Siahnuť na ne by bola zmena kontraktu (D-85). Popis je jediné
 * miesto, kde sa dá agentovi povedať pravda bez toho, aby sa čokoľvek zlomilo.
 */
@Configuration
public class TimezoneOpenApiConfig {

    /**
     * Veta, ktorú si agent prečíta pri naivnom poli. Pomenováva dvojníka, aby
     * z nej bol návod a nie len varovanie.
     */
    static final String NAIVE_NOTE =
            "Naivné pole: hodnota je UTC, ale reťazec neobsahuje 'Z' ani offset "
                    + "(historický formát, ktorý sa nemení kvôli spätnej kompatibilite). "
                    + "Noví konzumenti čítajú \"%sUtc\" (WIKI4AI-221).";

    @Bean
    @SuppressWarnings("rawtypes")
    public OpenApiCustomizer timezoneAwareTimesCustomizer() {
        return openApi -> {
            Components components = openApi.getComponents();
            if (components == null || components.getSchemas() == null) {
                return;
            }
            for (Schema<?> schema : components.getSchemas().values()) {
                Map<String, Schema> properties = schema.getProperties();
                if (properties == null) {
                    continue;
                }
                for (Map.Entry<String, Schema> entry : properties.entrySet()) {
                    String name = entry.getKey();
                    Schema property = entry.getValue();

                    if (name.endsWith("Utc")) {
                        // Dvojník je reťazec s 'Z' — to je presne formát date-time,
                        // ktorý naivné pole len tvrdilo, že je.
                        property.setType("string");
                        property.setFormat("date-time");
                        if (property.getDescription() == null) {
                            property.setDescription(
                                    "Okamih v UTC, ISO 8601 s 'Z' (WIKI4AI-221).");
                        }
                        continue;
                    }

                    if (properties.containsKey(name + "Utc")) {
                        String note = String.format(NAIVE_NOTE, name);
                        String existing = property.getDescription();
                        property.setDescription(
                                existing == null || existing.isBlank() ? note : existing + " " + note);
                    }
                }
            }
        };
    }
}
