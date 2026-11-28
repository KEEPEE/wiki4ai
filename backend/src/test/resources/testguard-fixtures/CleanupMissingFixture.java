// NOT COMPILED — fixture for CleanupCoverageGuardTest. Deliberate violation: writes
// four shared tables, cleans none. Must be flagged on exactly: work_item_changes,
// work_item_comments, work_item_comment_mentions, work_item_events.
package com.wiki4ai.fixture;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@ActiveProfiles("test")
class CleanupMissingFixture {

    private JdbcTemplate jdbc;
    private Long itemId;

    void writesEverywhereCleansNothing() throws Exception {
        // POST /changes → work_item_changes
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/changes")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"gitlab\",\"projectRef\":\"x\",\"iid\":1}"));

        // POST /comments → work_item_comments, and the @handle in the body →
        // work_item_comment_mentions (the only production write path there).
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"note\",\"body\":\"@fixture-target-agent prosím\"}"));

        // Direct SQL → work_item_events.
        jdbc.update("INSERT INTO work_item_events (work_item_id, event, created_at)"
                + " VALUES (1, 'created', CURRENT_TIMESTAMP)");
    }
}
