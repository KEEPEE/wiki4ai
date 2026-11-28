package com.wiki4ai.repository;

import com.wiki4ai.model.Campaign;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Repository for campaigns (WIKI4AI-236). */
@Repository
public interface CampaignRepository extends JpaRepository<Campaign, Long> {

    Optional<Campaign> findByName(String name);

    List<Campaign> findAllByOrderByIdAsc();
}
