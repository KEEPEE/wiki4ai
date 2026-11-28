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

import java.time.LocalDateTime;

/**
 * Membership of a work item in a campaign (WIKI4AI-236, migration V34).
 * Membership is what activates the campaign gate: an item that belongs to a
 * campaign depending on an unfinished campaign cannot reach {@code ready} nor be
 * claimed. Time columns are {@link LocalDateTime} (SPEC rule 11b).
 */
@Entity
@Table(name = "campaign_items",
        uniqueConstraints = @UniqueConstraint(name = "uq_campaign_items",
                columnNames = {"campaign_id", "work_item_id"}))
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class CampaignItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "campaign_id", nullable = false)
    private Long campaignId;

    @Column(name = "work_item_id", nullable = false)
    private Long workItemId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
