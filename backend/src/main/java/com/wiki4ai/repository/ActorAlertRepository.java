package com.wiki4ai.repository;

import com.wiki4ai.model.ActorAlert;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

/**
 * Data access for raised alerts (WIKI4AI-232). Derived queries only, as in
 * {@code ActorEventRepository}.
 */
@Repository
public interface ActorAlertRepository extends JpaRepository<ActorAlert, Long> {

    /** What the director reads: the newest alerts of one actor. */
    Page<ActorAlert> findByActorIdOrderByIdDesc(Long actorId, Pageable pageable);

    /**
     * Is this rule already open for this actor. A rule re-fires on every event that
     * satisfies it, so without this the reader gets a new alert per report instead of
     * one per problem.
     */
    boolean existsByActorIdAndRuleKeyAndResolvedFalse(Long actorId, String ruleKey);
}
