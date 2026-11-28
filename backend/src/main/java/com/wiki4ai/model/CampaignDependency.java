package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;

/**
 * A campaign waiting for another campaign (WIKI4AI-236, migration V34):
 * {@code campaignId} depends on {@code dependsOnCampaignId}; every member item of
 * {@code campaignId} is gated until {@code dependsOnCampaignId} is done. This is
 * the native form of the card's "kampaň B sa sama uvoľní po dokončení kampane A"
 * — no release write happens anywhere; the gate is computed, so finishing A's
 * last item opens B on the next read. Time columns are {@link LocalDateTime}
 * (SPEC rule 11b).
 */
@Entity
@Table(name = "campaign_dependencies",
        uniqueConstraints = @UniqueConstraint(name = "uq_campaign_dependencies",
                columnNames = {"campaign_id", "depends_on_campaign_id"}))
@Check(name = "chk_campaign_dependency_not_self",
        constraints = "campaign_id <> depends_on_campaign_id")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class CampaignDependency {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The campaign that waits. */
    @Column(name = "campaign_id", nullable = false)
    private Long campaignId;

    /** The campaign it waits for. */
    @Column(name = "depends_on_campaign_id", nullable = false)
    private Long dependsOnCampaignId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
