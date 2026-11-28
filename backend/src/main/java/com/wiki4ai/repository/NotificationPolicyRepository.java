package com.wiki4ai.repository;

import com.wiki4ai.model.NotificationPolicy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** Dvere k politikám (WIKI4AI-233). */
public interface NotificationPolicyRepository extends JpaRepository<NotificationPolicy, Long> {

    List<NotificationPolicy> findByProjectIdOrderByEventTypeAsc(Long projectId);

    Optional<NotificationPolicy> findByProjectIdAndEventType(Long projectId, String eventType);
}
