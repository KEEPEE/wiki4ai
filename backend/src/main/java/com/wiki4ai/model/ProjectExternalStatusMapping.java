package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * WIKI4AI-231 MR2: one row of a project's external status mapping (V44).
 * UNIQUE (project_id, source, wiki_status) is what makes the mapping
 * per-project; the SQL CHECK and the ExternalSource keys are two sources of
 * truth kept in step by ExternalStatusMappingMigrationTest (the V31 alias way).
 */
@Entity
@Table(name = "external_status_mappings")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class ProjectExternalStatusMapping {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** ExternalSource key — "jira" or "github". Never a display name. */
    @Column(name = "source", nullable = false, length = 16)
    private String source;

    /** Wiki work item state, e.g. "running". */
    @Column(name = "wiki_status", nullable = false, length = 32)
    private String wikiStatus;

    /** The tracker's own status string, e.g. "Rozpracované". */
    @Column(name = "external_status", nullable = false, length = 64)
    private String externalStatus;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
