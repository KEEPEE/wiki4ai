package com.wiki4ai.migration;

import com.wiki4ai.model.Actor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V17 + WIKI4AI-224: the presence an actor can be STORED with is a fact with two
 * sources — the CHECK constraint {@code ck_actors_presence_status} in SQL and
 * {@code Actor.PRESENCE_WRITABLE} in Java.
 * <p>
 * The tests run on H2 with Flyway disabled, so the CHECK never exists locally and a
 * heartbeat storing a word Postgres rejects would be green here and a 500 there. A
 * test that reads the migration file is what keeps the two from drifting — the same
 * shape of guard {@code ProjectRoleAliasMigrationTest} applies to V31's role aliases.
 * <p>
 * The second test records the half of WIKI4AI-224 that is <b>not</b> implemented:
 * {@code error} and {@code offline} are in the vocabulary the API names, but storing
 * them means widening that CHECK, which is a migration on the reserved ladder. So
 * they are read-side only, and the writable set stays exactly what V17 allows.
 */
@DisplayName("V17: slovník presence a čo schema skutočne púšťa (WIKI4AI-224)")
class ActorPresenceVocabularyTest {

    private static final String V17 = "db/migration/V17__actor_presence.sql";

    private static String read(String resource) {
        try (InputStream stream = ActorPresenceVocabularyTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    /** The file with comments removed, so a word in prose cannot satisfy an assertion. */
    private static String executableSql(String sql) {
        return sql.replaceAll("(?m)--[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    @Test
    @DisplayName("uložiteľné hodnoty v SQL CHECK sú presne množina v Jave")
    void sqlCheckMatchesJavaWritableSet() {
        String sql = executableSql(read(V17)).replaceAll("\\s+", " ");
        Matcher matcher = Pattern.compile(
                "ck_actors_presence_status CHECK \\(presence_status IN \\(([^)]*)\\)\\)")
                .matcher(sql);
        assertThat(matcher.find())
                .as("V17 must keep ck_actors_presence_status, or this guard is vacuous")
                .isTrue();

        Set<String> fromSql = new LinkedHashSet<>();
        for (String raw : matcher.group(1).split(",")) {
            fromSql.add(raw.trim().replace("'", ""));
        }

        assertThat(fromSql).containsExactlyInAnyOrderElementsOf(Actor.PRESENCE_WRITABLE);
    }

    @Test
    @DisplayName("'error' a 'offline' sú v slovníku, ale schema ich neuloží")
    void vocabularyIsWiderThanWhatTheSchemaStores() {
        assertThat(Actor.PRESENCE_VOCABULARY)
                .contains(Actor.PRESENCE_IDLE, Actor.PRESENCE_WORKING, Actor.PRESENCE_BUSY,
                        Actor.PRESENCE_ERROR, Actor.PRESENCE_OFFLINE)
                .containsAll(Actor.PRESENCE_WRITABLE);
        assertThat(Actor.PRESENCE_WRITABLE)
                .doesNotContain(Actor.PRESENCE_ERROR, Actor.PRESENCE_OFFLINE);
    }

    @Test
    @DisplayName("alias 'running' sa skladá do kanonickej množiny, nie vedľa nej")
    void aliasesFoldIntoTheCanonicalSet() {
        assertThat(Actor.PRESENCE_ALIASES).containsEntry("running", Actor.PRESENCE_WORKING);
        // An alias that named a canonical word would make two spellings of one state
        // mean different things — the opposite of what an alias is for.
        assertThat(Actor.PRESENCE_ALIASES.keySet())
                .doesNotContainAnyElementsOf(Actor.PRESENCE_VOCABULARY);
        assertThat(Actor.PRESENCE_ALIASES.values())
                .allMatch(Actor.PRESENCE_WRITABLE::contains);
    }
}
