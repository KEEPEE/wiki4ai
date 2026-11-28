package com.wiki4ai.util;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-221: karta žiada, aby test dokázal, že parse v Pythone dá aware čas.
 * Tu je druhá polovica tej istej istoty — že reťazec, ktorý vygenerujeme, je
 * parovateľný tými tromi spôsobmi, ktoré konzumenti v skutočnosti používajú.
 */
class TimesTests {

    @Test
    void naivny_čas_sa_popíše_s_Z_bez_tohto_aby_sa_posunul_okamih() {
        LocalDateTime t = LocalDateTime.parse("2026-11-18T15:23:52.290343");

        String utc = Times.utc(t);

        assertThat(utc).isEqualTo("2026-11-18T15:23:52.290343Z");
        // Posun o hodinu by prešiel na formáte a chytil by ho až tento riadok.
        assertThat(Instant.parse(utc)).isEqualTo(t.toInstant(ZoneOffset.UTC));
    }

    @Test
    void null_ostáva_null_aby_NonNull_pole_v_odpovedi_vynechal() {
        // DTO používajú @JsonInclude(NON_NULL). Vrátiť prázdny reťazec by znamenalo
        // pole "createdAtUtc": "" a parse na ňom by spadol — presne tá chyba,
        // ktorú táto karta rieši.
        assertThat(Times.utc(null)).isNull();
    }

    @Test
    void reťazec_parujú_všetky_tri_spôsoby_ktoré_konzumenti_používajú() {
        String utc = Times.utc(LocalDateTime.parse("2026-11-21T10:00:00"));

        assertThat(Instant.parse(utc)).isNotNull();
        assertThat(OffsetDateTime.parse(utc)).isEqualTo(OffsetDateTime.of(2026, 11, 21, 10, 0, 0, 0, ZoneOffset.UTC));
        // Python datetime.fromisoformat(… ) (3.11+) akceptuje 'Z'. Celé sekundy
        // sa píšu bez zlomkovej časti — oba tvary musia ísť cez ten istý parse.
        assertThat(utc).isEqualTo("2026-11-21T10:00:00Z");
    }

    @Test
    void celá_nula_sa_píše_ako_Z_a_nie_ako_plus_nula() {
        // Offset +00:00 by síce bol platný ISO, ale konzument, ktorý kontroluje
        // endsWith("Z"), by na ňom zlyhal. Instant.toString() píše 'Z' — držíme sa
        // toho, lebo to je to, čo agent očakáva.
        assertThat(Times.utc(LocalDateTime.of(1970, 1, 1, 0, 0, 0))).isEqualTo("1970-01-01T00:00:00Z");
    }
}
