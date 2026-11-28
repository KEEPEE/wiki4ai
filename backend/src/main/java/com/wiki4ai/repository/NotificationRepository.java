package com.wiki4ai.repository;

import com.wiki4ai.model.Notification;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * Dvere k outboxu WIKI4AI-233. Názvy derived queries zámerne neobsahujú
 * podreťaz „payload“ (stráž WIKI4AI-148).
 */
public interface NotificationRepository extends JpaRepository<Notification, Long> {

    List<Notification> findByProjectIdOrderByIdAsc(Long projectId);

    List<Notification> findByProjectIdAndStatusOrderByIdAsc(Long projectId, String status);

    /** Pamäť epizódy (vzor 239): existujúca notifikácia tej istej udalosti. */
    Optional<Notification> findFirstByProjectIdAndEventTypeAndDedupKeyOrderByIdAsc(
            Long projectId, String eventType, String dedupKey);
}

