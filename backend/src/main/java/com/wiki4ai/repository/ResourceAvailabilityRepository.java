package com.wiki4ai.repository;

import com.wiki4ai.model.ResourceAvailability;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * Repository interface for the {@link ResourceAvailability} entity (WIKI4AI-251 MR1).
 * <p>
 * There is no atomic statement here because there is no counter to protect: a schedule
 * is one row read whole and written whole. The uniqueness of {@code resource_id} is what
 * keeps "one schedule per resource" true, and it is a UNIQUE constraint in V43 rather
 * than a check-then-insert in the service — two concurrent PUTs must not both succeed.
 */
@Repository
public interface ResourceAvailabilityRepository extends JpaRepository<ResourceAvailability, Long> {

    /** The schedule of one resource, if it has one. Absent means "no schedule configured". */
    Optional<ResourceAvailability> findByResourceId(Long resourceId);
}
