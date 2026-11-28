package com.wiki4ai.util;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * WIKI4AI-221: časové pečiatky, ktoré si nevyžadujú dohad.
 *
 * <p>Entity aj DTO držia {@code LocalDateTime}, lebo stĺpce v DB sú
 * {@code TIMESTAMP WITHOUT TIME ZONE} a všetok čas, ktorý do nich vstupuje, je UTC.
 * Na drôte sa to ale prečítať nedá: odpoveď
 * <pre>"createdAt": "2026-11-18T15:23:52.290343"</pre>
 * nemá {@code Z} ani offset, takže klient nevie, či ide o UTC alebo o miestny čas
 * servera. Karta to dokumentuje na {@code createdAt} komentárov a na
 * {@code leaseExpiresAt} — agent si čas musel domýšľať a strážny pes ho hádal.
 *
 * <h2>Prečo existujúce polia ostávajú naivné</h2>
 * Na tomto API beží celá koordinácia agentov (MCP nástroje, REST helpery,
 * {@code director_watch.py}, DSH watchdog). Siahnuť na formát existujúceho poľa je
 * zmena kontraktu, a D-85 ju zakazuje: <em>existujúce polia, nástroje a endpointy sa
 * nemenia ani neodstraňujú, iba pribúdajú.</em> Preto vedľa každého naivného poľa
 * pribúda pole {@code <name>Utc} s ISO 8601 a {@code Z}. Ich odstránenie je
 * samostatné rozhodnutie na čas, keď budú konzumenti presunutí — nie súčasť tejto
 * opravy.
 *
 * <h2>Prečo reťazec, nie {@code OffsetDateTime}</h2>
 * Typ poľa v DTO by sa zmenil, a s ním aj konštruktor a builder, ktorý používajú
 * mappery. Reťazec je jediný spôsob, ako pridať zónu bez toho, aby sa akákoľvek
 * existujúca deklarácia zmenila.
 *
 * <h2>Kde sa rozhoduje, že {@code LocalDateTime} je UTC</h2>
 * Nikde inde. Táto trieda je jediné miesto, ktoré tvrdí, že naívna hodnota je UTC;
 * keby sa niekde uložil miestny čas, bolo by to vidno práve tu, nie v dvadsiatich
 * DTO.
 */
public final class Times {

    private Times() {
    }

    /**
     * Okamih {@code t}, ktorého interpretácia je UTC, ako ISO 8601 s {@code Z}.
     * {@code null} ostáva {@code null}, aby pole v odpovedi jednoducho nebolo
     * (DTO používajú {@code @JsonInclude(NON_NULL)}) namiesto hodnoty {@code null}.
     */
    public static String utc(LocalDateTime t) {
        return t == null ? null : t.toInstant(ZoneOffset.UTC).toString();
    }
}
