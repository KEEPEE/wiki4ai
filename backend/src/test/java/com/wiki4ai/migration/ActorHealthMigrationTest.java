package com.wiki4ai.migration;

import com.wiki4ai.model.ActorEvent;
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
 * V41: the health vocabulary has two sources — the CHECK {@code ck_actor_events_type}
 * in SQL and {@code ActorEvent.TYPES} in Java — and a test that reads the migration is
 * what keeps them from drifting. The suite runs on H2 with Flyway disabled, so the
 * CHECK never exists in a test run: an event type Postgres would reject is green here
 * and a 500 on dev. Same guard shape as {@code ActorPresenceVocabularyTest} (V17).
 */
@DisplayName("V41: slovník hlásení zdravia a čo schema skutočne púšťa (WIKI4AI-232)")
class ActorHealthMigrationTest {

    @Test
    @DisplayName("povolené event_type v SQL CHECK sú presne množina v Jave")
    void sqlCheckMatchesJavaTypeSet() throws IOException {
        String path = "db/migration/V41__create_actor_events_and_alerts.sql";
        try (InputStream stream = ActorHealthMigrationTest.class.getClassLoader()
                .getResourceAsStream(path)) {
            assertThat(stream).as("%s must be on the classpath", path).isNotNull();
            String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            // Comments removed first, so a word in prose cannot satisfy an assertion.
            sql = sql.replaceAll("(?m)--[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "")
                    .replaceAll("\\s+", " ");

            Matcher matcher = Pattern.compile(
                    "ck_actor_events_type CHECK \\(\\s*event_type IN \\(([^)]*)\\)\\s*\\)")
                            .matcher(sql);
            assertThat(matcher.find())
                    .as("V41 must keep ck_actor_events_type, or this guard is vacuous")
                    .isTrue();

            Set<String> fromSql = new LinkedHashSet<>();
            for (String raw : matcher.group(1).split(",")) {
                fromSql.add(raw.trim().replace("'", ""));
            }
            assertThat(fromSql).containsExactlyInAnyOrderElementsOf(ActorEvent.TYPES);
            // NOT NULL by default would turn "never measured" into 0, and a rule that
            // alerts above 85 would read an unmeasured session as an empty one.
            assertThat(sql).doesNotContain("context_pct INT NOT NULL");
            assertThat(sql).doesNotContain("TIMESTAMPTZ");
        }
    }
}
