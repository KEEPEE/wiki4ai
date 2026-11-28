package com.wiki4ai.repository;

import com.wiki4ai.model.NotificationChannel;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** Dvere k kanálom (WIKI4AI-233). */
public interface NotificationChannelRepository extends JpaRepository<NotificationChannel, Long> {

    List<NotificationChannel> findByProjectIdOrderByRoleAsc(Long projectId);

    Optional<NotificationChannel> findByProjectIdAndRole(Long projectId, String role);
}
