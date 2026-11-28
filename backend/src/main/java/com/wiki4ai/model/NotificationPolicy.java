package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Ktorá rola dostáva ktorý typ udalosti (WIKI4AI-233).
 * <p>
 * {@code UNIQUE (project_id, event_type)} z V42 nie je kozmetika: je to determinizmus,
 * ktorý vyžaduje akceptácia karty — „otázka sa nikdy nedostane k ownerovi, ak ju
 * politika smeruje directorovi“. Jedna politika na typ udalosti znamená, že pre
 * {@code question} neexistuje druhý riadok, ktorý by ju poslal ownerovi.
 * <p>
 * {@code event_type} je voľný token (milestone, incident, question, blocker, review…),
 * nie enum: karta chce sadu typov editovateľnú bez zmeny kódu agenta.
 */
@Entity
@Table(name = "notification_policies")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class NotificationPolicy {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "role", nullable = false, length = 16)
    private String role;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }

    @Override
    public String toString() {
        return "NotificationPolicy{id=" + id + ", projectId=" + projectId
                + ", eventType='" + eventType + "', role='" + role + "'}";
    }
}
