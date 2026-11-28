package com.wiki4ai.repository;

import com.wiki4ai.model.ActorWakeConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** Data access for per-actor wake configuration (WIKI4AI-218). */
@Repository
public interface ActorWakeConfigRepository extends JpaRepository<ActorWakeConfig, Long> {

    /** The config of one actor. At most one row exists — {@code actor_id} is UNIQUE in V33. */
    Optional<ActorWakeConfig> findByActorId(Long actorId);

    /**
     * The scheduler's tick reads exactly this. The index in V33
     * ({@code enabled, id}) is what keeps the tick cheap as actors accumulate configs.
     */
    List<ActorWakeConfig> findByEnabledTrueOrderByIdAsc();

    /**
     * WI 104: rows still holding a plaintext secret and no ciphertext — the
     * candidates of the startup backfill. A row stops being a candidate by the
     * very write that processes it, which is what makes the backfill idempotent.
     */
    List<ActorWakeConfig> findBySecretIsNotNullAndSecretCiphertextIsNull();

    boolean existsByActorId(Long actorId);
}
