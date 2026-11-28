package com.wiki4ai.repository;

import com.wiki4ai.model.CampaignDependency;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Repository for campaign-to-campaign dependencies (WIKI4AI-236). */
@Repository
public interface CampaignDependencyRepository extends JpaRepository<CampaignDependency, Long> {

    List<CampaignDependency> findByCampaignId(Long campaignId);

    Optional<CampaignDependency> findByCampaignIdAndDependsOnCampaignId(Long campaignId, Long dependsOnCampaignId);
}
