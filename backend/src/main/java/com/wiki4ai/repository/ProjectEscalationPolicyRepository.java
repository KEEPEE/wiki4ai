package com.wiki4ai.repository;

import com.wiki4ai.model.ProjectEscalationPolicy;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Spring Data repository for {@link ProjectEscalationPolicy} (WIKI4AI-228).
 * <p>
 * The primary key is the project id, so {@code findById(projectId)} is already the
 * natural lookup; {@link #existsByProjectId} exists because the service distinguishes
 * “no policy row yet” (create it) from “policy exists” (update it) without loading
 * the row twice.
 */
@Repository
public interface ProjectEscalationPolicyRepository
        extends JpaRepository<ProjectEscalationPolicy, Long> {

    boolean existsByProjectId(Long projectId);

    /**
     * The projects that escalate <em>to</em> this actor (WIKI4AI-246).
     * <p>
     * {@code resolveDirector(projectId)} answers the question a writer asks — who decides
     * for this project. The inbox asks the opposite one, and it has to be answerable
     * without scanning every project: an actor polls its own inbox, and what it is owed is
     * the expired questions of the projects whose policy names it. One indexed lookup on
     * {@code director_actor_id} instead of one read per project.
     */
    List<ProjectEscalationPolicy> findByDirectorActorId(Long directorActorId);
}
