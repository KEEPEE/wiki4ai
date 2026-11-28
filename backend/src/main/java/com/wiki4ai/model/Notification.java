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
 * Riadok outboxu: jedna udalosť, jeden kanál, jeden adresát (WIKI4AI-233).
 * <p>
 * Externý odosielateľ (jediný, kto drží tajomstvá SMTP/Telegramu — mimo wiki4ai)
 * si vyzdvihne {@code status='pending'} a po odoslaní označí {@code sent}.
 * wiki4ai sám neposiela: je zdroj pravdy o tom, čo kam ide, nie prepravca.
 * <p>
 * {@code channelType} a {@code target} sú <b>snapshot</b> kanála v čase vzniku —
 * výmena kanála neskôr neprepíše minulosť. {@code dedupKey} je pamäť epizódy
 * (vzor WIKI4AI-239): existujúci riadok s tou istou trojicou
 * (project, eventType, dedupKey) znamená, že epizóda už nahlásená bola, a druhá
 * nevznikne. {@code null} kľúč = tlmenie sa neuplatňuje (každá notifikácia je
 * samostatná, napr. míľnik).
 */
@Entity
@Table(name = "notifications")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class Notification {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_SENT = "sent";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "work_item_id")
    private Long workItemId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "role", nullable = false, length = 16)
    private String role;

    @Column(name = "channel_type", nullable = false, length = 32)
    private String channelType;

    @Column(name = "target", nullable = false, length = 255)
    private String target;

    @Column(name = "body", nullable = false, columnDefinition = "TEXT")
    private String body;

    @Column(name = "dedup_key", length = 128)
    private String dedupKey;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (status == null) {
            status = STATUS_PENDING;
        }
    }

    /** toString neukazuje text ani adresu — log riadku je audit, nie únik. */
    @Override
    public String toString() {
        return "Notification{id=" + id + ", projectId=" + projectId
                + ", eventType='" + eventType + "', role='" + role + '\''
                + ", channelType='" + channelType + "', status='" + status + '\''
                + ", body=" + (body == null ? 0 : body.length()) + " chars}";
    }
}
