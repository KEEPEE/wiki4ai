package com.wiki4ai.repository;

import com.wiki4ai.model.CampaignItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Repository for campaign membership (WIKI4AI-236). {@link #findByWorkItemId}
 * is the gate read: every ready/claim asks which campaigns the item belongs to.
 */
@Repository
public interface CampaignItemRepository extends JpaRepository<CampaignItem, Long> {

    List<CampaignItem> findByCampaignId(Long campaignId);

    List<CampaignItem> findByWorkItemId(Long workItemId);

    Optional<CampaignItem> findByCampaignIdAndWorkItemId(Long campaignId, Long workItemId);
}
