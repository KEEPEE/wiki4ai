package com.wiki4ai.dto;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-221: strážca, aby naivné časové pole nemohlo pribudnúť bez dvojníka.
 *
 * <p>Karta hovorí „žiadne pole typu čas bez zóny v odpovediach". Jednorazová
 * oprava 17 DTO by to nesplnila — zajtra niekto pridá do DTO ďalšie
 * {@code LocalDateTime} a akceptácia karty platí znova len o 17 súboroch menej.
 * Tento test preto chodí po celom balíku DTO a vyžaduje dvojníka pri každom
 * naivnom poli, ktoré ide na drôt.
 *
 * <h2>Prečo sú request DTO oslobodené</h2>
 * Vstupné DTO ({@code TokenCreateRequestDTO}, {@code TokenGenerationRequestDTO})
 * majú {@code expiresAt}, ktoré <em>klient posiela</em>. Karta rieši odpovede, nie
 * vstupy, a meniť vstup by bola zmena kontraktu pre klientov. Oslobodenie je
 * menom triedy, nie zoznamom výnimiek — preto drží aj zajtra.
 *
 * <h2>Prečo sú tam spodné medze</h2>
 * Sken classpathu dokáže zlyhať ticho (trieda nie je na ceste, filter sedia na
 * nula položiek) a test by bol zelený bez jediného tvrdenia. Medze sú jediné, čo
 * odlišuje „všetko sedí" od „nič som nepozeral".
 */
class DtoTimeZoneGuardTests {

    @Test
    void každé_naivné_časové_pole_response_DTO_má_Utc_dvojníka() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter((MetadataReader reader, MetadataReaderFactory factory) ->
                !reader.getClassMetadata().isInterface()
                        && !reader.getClassMetadata().isAbstract()
                        && !reader.getClassMetadata().isAnnotation());

        int classes = 0;
        int fields = 0;
        for (var candidate : scanner.findCandidateComponents("com.wiki4ai.dto")) {
            Class<?> clazz = Class.forName(candidate.getBeanClassName());
            if (clazz.getSimpleName().contains("Request")) {
                continue;
            }
            // Lombok @Builder generuje vnorenú triedu XxxDTOBuilder, ktorá má tie isté
            // LocalDateTime polia ako DTO. Na drôt sa ale nikdy nedostane — je to
            // stavebný objekt, nie odpoveď — a vyžadovať v nej Utc getter by znamenalo,
            // že strážca hlási chybu na mieste, kde žiadna nemôže byť. (Práve takto ho
            // prvý beh našiel: ActorDTO$ActorDTOBuilder.lastSeenAt.)
            if (clazz.isMemberClass()) {
                continue;
            }
            boolean touched = false;
            for (Field field : clazz.getDeclaredFields()) {
                if (field.getType() != LocalDateTime.class) {
                    continue;
                }
                touched = true;
                fields++;
                String getter = "get" + Character.toUpperCase(field.getName().charAt(0))
                        + field.getName().substring(1) + "Utc";
                Method method;
                try {
                    method = clazz.getMethod(getter);
                } catch (NoSuchMethodException e) {
                    throw new AssertionError(
                            clazz.getSimpleName() + "." + field.getName()
                                    + " je čas bez zóny a nemá dvojníka " + getter
                                    + " — WIKI4AI-221 nie je splnený pre nové pole.", e);
                }
                assertThat(method.getReturnType())
                        .as("%s.%s vracia reťazec s zónou, nie ďalší naivný typ",
                                clazz.getSimpleName(), getter)
                        .isEqualTo(String.class);
            }
            if (touched) {
                classes++;
            }
        }

        // Skutočný stav k dátumu opravy: 17 tried, 31 polí. Medze sú nižšie, ale
        // dosť vysoko na to, aby prázdny sken neprešiel.
        assertThat(classes).as("počet DTO s časovým polom").isGreaterThanOrEqualTo(15);
        assertThat(fields).as("počet naivných časových polí").isGreaterThanOrEqualTo(25);
    }
}
