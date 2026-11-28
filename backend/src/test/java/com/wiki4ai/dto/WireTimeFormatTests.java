package com.wiki4ai.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.wiki4ai.util.Times;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-221: drôtová dohoda o časoch, testovaná na serializovanom JSON — nie na
 * getteri. Dôvod, prečo sa testuje až na odpovedi: agent číta JSON, nie javu.
 *
 * <p>Dve veci sa tvrdia naraz a obe sú potrebné:
 * <ol>
 *   <li><b>Nové pole existuje a má zónu</b> — inak karta nie je splnená.</li>
 *   <li><b>Staré pole sa nezmenilo</b> — inak táto oprava rozbití koordináciu,
 *       ktorá na tomto API beží (MCP nástroje, REST helpery, director_watch.py,
 *       DSH watchdog). D-85: existujúce polia sa nemenia, iba pribúdajú.</li>
 * </ol>
 * Druhá časť je dôvod, prečo test obsahuje aj naivný reťazec. Bez neho by sa dal
 * prvý bod splniť vymazaním naivného poľa — a build by bol zelený.
 *
 * <h2>Prečo je mapper injektovaný zo Springa, nie zložený v teste</h2>
 * Prvý pokus mal {@code new ObjectMapper()} — ten spadol na
 * {@code InvalidDefinitionException: Java 8 date/time type LocalDateTime not
 * supported by default}. Druhý pokus mal
 * {@code Jackson2ObjectMapperBuilder.json().build()} — ten LocalDateTime síce
 * zvládol, ale vypísal ho ako pole
 * <pre>"createdAt":[2026,11,18,15,23,52,290343000]</pre>
 * lebo vypnutie {@code WRITE_DATES_AS_TIMESTAMPS} pridáva až Spring Boot
 * auto-konfigurácia. Obe zlyhania sú rovnakého druhu: test si namiešal vlastný
 * názor na formát. Aplikácia posielala ISO reťazce a bude ich posielať aj zajtra —
 * jediná poctivá odpoveď je pýtať sa ten istý mapper, ktorý používajú controllery.
 */
@SpringBootTest
@ActiveProfiles("test")
class WireTimeFormatTests {

    @Autowired
    private ObjectMapper mapper;

    @Test
    void komentár_vracia_naivné_pole_aj_Utc_dvojníka_a_ovláda_ten_istý_okamih() throws Exception {
        LocalDateTime created = LocalDateTime.parse("2026-11-18T15:23:52.290343");
        WorkItemCommentDTO dto = new WorkItemCommentDTO();
        dto.setCreatedAt(created);

        String json = mapper.writeValueAsString(dto);

        // Presne tento tvar videli agenti 18.11. a zónu si museli domýšľať.
        assertThat(json).contains("\"createdAt\":\"2026-11-18T15:23:52.290343\"");
        assertThat(json).contains("\"createdAtUtc\":\"2026-11-18T15:23:52.290343Z\"");
        // Obe polia musia opisovať ten istý okamih — inak je nové pole dekorácia.
        assertThat(Instant.parse(Times.utc(created)))
                .isEqualTo(LocalDateTime.parse("2026-11-18T15:23:52.290343").toInstant(ZoneOffset.UTC));
    }

    @Test
    void lease_work_itemu_má_Utc_dvojníka_lebo_práve_on_sa_mýli_najdrahšie() throws Exception {
        // leaseExpiresAt je pole, na ktorom sa UTC a SEČ molia najdrahšie: manažér
        // podľa neho obnovuje lease a omyl o hodinu znamená stratený lease uprostred
        // rezu (overené na vlastných leaseoch, 2026-11-21).
        WorkItemDTO dto = new WorkItemDTO();
        dto.setLeaseExpiresAt(LocalDateTime.parse("2026-11-21T10:54:59.334716"));

        String json = mapper.writeValueAsString(dto);

        assertThat(json).contains("\"leaseExpiresAt\":\"2026-11-21T10:54:59.334716\"");
        assertThat(json).contains("\"leaseExpiresAtUtc\":\"2026-11-21T10:54:59.334716Z\"");
    }

    @Test
    void odpoveď_sa_vráti_späť_do_DTO_aj_strictným_mapperom() throws Exception {
        /**
         * Strážca tejto opravy, nie ozoba. Odvodený getter je na drôte, ale setter
         * k nemu nie je. Jackson s `FAIL_ON_UNKNOWN_PROPERTIES` (default, a ten, čo
         * používa VaultEntryResponseDTOTest) na dvojníkovi spadol — presnú regresiu
         * chytila existujúca suite pri prvom behu celého `mvn test`. Dvojník je
         * preto označený `@JsonProperty(access = READ_ONLY)`.
         *
         * Test je zámerne na **strictnom** mapperi, nie na Springovom: Spring Boot
         * neznáme vlastnosti odpúšťa, takže by túto regresiu netestoval.
         */
        ObjectMapper strict = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();

        WorkItemCommentDTO dto = new WorkItemCommentDTO();
        dto.setCreatedAt(LocalDateTime.parse("2026-11-18T15:23:52.290343"));

        String json = strict.writeValueAsString(dto);
        assertThat(json).contains("\"createdAtUtc\":\"2026-11-18T15:23:52.290343Z\"");

        WorkItemCommentDTO back = strict.readValue(json, WorkItemCommentDTO.class);
        assertThat(back.getCreatedAt()).isEqualTo(dto.getCreatedAt());
    }

    @Test
    void nulový_čas_pridá_obe_pole_vynechá_a_nie_prázdny_reťazec() throws Exception {
        // WorkItemCommentDTO má @JsonInclude(NON_NULL) na **triede**, preto tu platí,
        // že dvojník dedí vynechanie. (ReservationDTO a WorkItemDTO majú NON_NULL len
        // na vybraných poliach, preto sa toto tvrdenie viaže na triedu, kde platí
        // globálne — inak by záviselo od toho, ktoré pole si autor označil.)
        WorkItemCommentDTO dto = new WorkItemCommentDTO();
        dto.setCreatedAt(null);

        String json = mapper.writeValueAsString(dto);

        assertThat(json).doesNotContain("\"createdAt\"");
        // Prázdny reťazec by bol horší ako nič: datetime.fromisoformat("") padá.
        assertThat(json).doesNotContain("Utc");
    }

    @Test
    void dokument_má_dvojníka_lebo_deklaruje_typ_s_úplným_menom() throws Exception {
        // DocumentDTO píše `private java.time.LocalDateTime createdAt;` — s úplným
        // menom typu. Prvá pása skript také pole prehliadol a strážca
        // (DtoTimeZoneGuardTests) to chytil. Test ostáva, lebo formát deklarácie
        // typu nie je dôvod, aby pole zrazu zónu nemalo.
        DocumentDTO dto = new DocumentDTO();
        dto.setCreatedAt(LocalDateTime.parse("2026-11-20T07:15:00"));

        String json = mapper.writeValueAsString(dto);

        assertThat(json).contains("\"createdAtUtc\":\"2026-11-20T07:15:00Z\"");
    }
}
