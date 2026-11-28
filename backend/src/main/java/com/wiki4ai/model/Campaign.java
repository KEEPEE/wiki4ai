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

import java.time.LocalDateTime;

/**
 * A campaign (WIKI4AI-236, migration V34): a named group of work items that may
 * span projects ("wiki4ai až po myhood"). A campaign has no status column — its
 * state is computed from its items: done when every member item is {@code done}
 * or {@code cancelled}. A campaign with no items is vacuously done; that is the
 * natural reading of "computed from items" and it is documented on the service.
 * <p>
 * Time columns are {@link LocalDateTime} (SPEC rule 11b).
 */
@Entity
@Table(name = "campaigns")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class Campaign {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Globally unique name — the key agents reference ("myhood", "wiki4ai"). */
    @Column(name = "name", nullable = false, unique = true)
    private String name;

    @Column(name = "created_by_user_id")
    private Long createdByUserId;

    @Column(name = "created_by_actor_id")
    private Long createdByActorId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
