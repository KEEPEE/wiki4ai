package com.wiki4ai.repository;

import com.wiki4ai.model.ActorAvailability;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * Repository interface for the {@link ActorAvailability} entity (WIKI4AI-251 MR2).
 * <p>
 * Mirror of {@code ResourceAvailabilityRepository}, and deliberately so: the same
 * question ("when is this available") asked of a second kind of subject gets the same
 * data access, because it is answered by the same calculator.
 * <p>
 * There is no atomic statement because there is no counter to protect. The uniqueness of
 * {@code actor_id} is what keeps "one schedule per actor" true, and it is a UNIQUE
 * constraint in V45 rather than a check-then-insert in the service.
 */
@Repository
public interface ActorAvailabilityRepository extends JpaRepository<ActorAvailability, Long> {

    /** The schedule of one actor, if they have one. Absent means "no schedule configured". */
    Optional<ActorAvailability> findByActorId(Long actorId);
}
