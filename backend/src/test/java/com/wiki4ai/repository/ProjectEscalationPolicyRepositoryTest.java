package com.wiki4ai.repository;

import com.wiki4ai.model.ProjectEscalationPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Round-trip tests for {@link ProjectEscalationPolicyRepository} (WIKI4AI-228).
 * <p>
 * The migration tests read V31 as text; this test is the only place where the
 * lifecycle callbacks and the column types are actually exercised, because the H2
 * schema is generated from the entity. Two things can only be caught here:
 * <ul>
 *   <li>{@code @PrePersist}/{@code @PreUpdate} — a policy row written without the
 *       defaults would store a null {@code reserved_categories}, and the column is
 *       NOT NULL in V31, so the insert would fail in production only;</li>
 *   <li>{@code columnDefinition = "TEXT"} — without it Hibernate emits
 *       varchar(255) on H2 and the postgres profile's {@code ddl-auto: validate}
 *       refuses to start against the TEXT column of V31.</li>
 * </ul>
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("ProjectEscalationPolicyRepository (WIKI4AI-228)")
class ProjectEscalationPolicyRepositoryTest {

    @Autowired
    private ProjectEscalationPolicyRepository repository;

    @Test
    @DisplayName("politika sa uloží a vráti presne tak, ako bola zadaná")
    void roundTrip() {
        ProjectEscalationPolicy policy = ProjectEscalationPolicy.builder()
                .projectId(42L)
                .directorActorId(5L)
                .reservedCategories("[\"money\",\"hard-rule-change\"]")
                .mandate("Rozhoduje za ownera v rámci mandátu.")
                .build();

        repository.saveAndFlush(policy);

        ProjectEscalationPolicy found = repository.findById(42L).orElseThrow();
        assertThat(found.getProjectId()).isEqualTo(42L);
        assertThat(found.getDirectorActorId()).isEqualTo(5L);
        assertThat(found.getReservedCategories()).isEqualTo("[\"money\",\"hard-rule-change\"]");
        assertThat(found.getMandate()).isEqualTo("Rozhoduje za ownera v rámci mandátu.");
    }

    @Test
    @DisplayName("bez explicitných kategórií sa nikdy neuloží null — stĺpec je NOT NULL")
    void defaultsAreAppliedBeforeInsert() {
        repository.saveAndFlush(ProjectEscalationPolicy.builder().projectId(43L).build());

        ProjectEscalationPolicy found = repository.findById(43L).orElseThrow();
        assertThat(found.getReservedCategories())
                .as("V31 declares reserved_categories NOT NULL, so a null would fail "
                        + "in production while the entity would happily build")
                .isEqualTo(ProjectEscalationPolicy.EMPTY_CATEGORIES);
        assertThat(found.getUpdatedAt())
                .as("@PrePersist must stamp the row")
                .isBetween(LocalDateTime.now().minusMinutes(1), LocalDateTime.now().plusMinutes(1));
    }

    @Test
    @DisplayName("aktualizácia prepíše kategórie aj diretora a označí čas")
    void updateRewritesFields() {
        repository.saveAndFlush(ProjectEscalationPolicy.builder()
                .projectId(44L)
                .directorActorId(5L)
                .reservedCategories("[\"money\"]")
                .build());

        ProjectEscalationPolicy stored = repository.findById(44L).orElseThrow();
        LocalDateTime firstTouch = stored.getUpdatedAt();

        stored.setDirectorActorId(9L);
        stored.setReservedCategories("[]");
        repository.saveAndFlush(stored);

        ProjectEscalationPolicy after = repository.findById(44L).orElseThrow();
        assertThat(after.getDirectorActorId()).isEqualTo(9L);
        assertThat(after.getReservedCategories()).isEqualTo("[]");
        assertThat(after.getUpdatedAt()).isAfterOrEqualTo(firstTouch);
    }

    @Test
    @DisplayName("TEXT, nie varchar: dlhé kategórie sa vrátia celé")
    void textColumnHoldsMoreThanVarchar255() {
        StringBuilder categories = new StringBuilder("[");
        for (int i = 0; i < 60; i++) {
            if (i > 0) {
                categories.append(',');
            }
            categories.append("\"category-").append(i).append("\"");
        }
        categories.append(']');
        String value = categories.toString();
        assertThat(value.length()).as("the fixture must exceed the varchar(255) trap").isGreaterThan(255);

        repository.saveAndFlush(ProjectEscalationPolicy.builder()
                .projectId(45L)
                .reservedCategories(value)
                .build());

        assertThat(repository.findById(45L).orElseThrow().getReservedCategories()).isEqualTo(value);
    }

    @Test
    @DisplayName("existsByProjectId rozlíši 'ešte žiadna politika' od 'politika existuje'")
    void existsReportsPresence() {
        assertThat(repository.existsByProjectId(46L)).isFalse();
        repository.saveAndFlush(ProjectEscalationPolicy.builder().projectId(46L).build());
        assertThat(repository.existsByProjectId(46L)).isTrue();
    }
}
