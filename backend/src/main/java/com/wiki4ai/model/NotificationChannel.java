package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Kam chodia rozhodnutia a eskalácie za jednu rolu projektu (WIKI4AI-233).
 * <p>
 * Karta menuje dve role adresátov — owner a director (eskalačný aktor z WIKI4AI-228) —
 * a tabuľka drží práve tie: {@code UNIQUE (project_id, role)} z V42 znamená, že
 * výmena Telegramu za e-mail je Upsert na tej istej rolí, nie pridanie druhého
 * kanála. Agenti sa pri tom nemenia: volajú len {@code notify(kind, text)} a to,
 * kam to ide, je riadok tu — dáta, nie konštanta v agentovi.
 * <p>
 * {@code target} je adresa (chat id, e-mail, URL). Nie je to tajomstvo: karta
 * výslovne pripúšťa adresu adresaťa; tokeny a kľúče do neho nesmú — to strážia
 * validácia v servise a SecretGuardService (WIKI4AI-234).
 * <p>
 * TIMESTAMP + LocalDateTime, rovnako ako zvyšok schémy (ddl-auto=validate).
 */
@Entity
@Table(name = "notification_channels")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class NotificationChannel {

    /** Role, ktoré karta pripúšťa ako adresátov. */
    public static final String ROLE_OWNER = "owner";
    public static final String ROLE_DIRECTOR = "director";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "role", nullable = false, length = 16)
    private String role;

    @Column(name = "channel_type", nullable = false, length = 32)
    private String channelType;

    @Column(name = "target", nullable = false, length = 255)
    private String target;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    /** Adresa je verejná; toString ju zámerne neukazuje celú — stačí typ a dĺžka. */
    @Override
    public String toString() {
        return "NotificationChannel{id=" + id + ", projectId=" + projectId
                + ", role='" + role + "', channelType='" + channelType + '\''
                + ", target=" + (target == null ? 0 : target.length()) + " chars"
                + ", enabled=" + enabled + '}';
    }
}
