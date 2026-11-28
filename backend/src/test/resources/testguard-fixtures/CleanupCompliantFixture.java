// NOT COMPILED — fixture for CleanupCoverageGuardTest. Same four writes as
// CleanupMissingFixture, each with a DELETE FROM here. Must be seen, not flagged.
package com.wiki4ai.fixture;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@ActiveProfiles("test")
class CleanupCompliantFixture {

    private JdbcTemplate jdbc;
    private Long itemId;

    void cleanState() {
        // children before parents: mentions → comments → changes → events
        jdbc.execute("DELETE FROM work_item_comment_mentions");
        jdbc.execute("DELETE FROM work_item_comments");
        jdbc.execute("DELETE FROM work_item_changes");
        jdbc.execute("DELETE FROM work_item_events");
    }

    void writesTheSameFourTables() throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/changes")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"provider\":\"gitlab\",\"projectRef\":\"x\",\"iid\":1}"));

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"note\",\"body\":\"@fixture-target-agent prosím\"}"));

        jdbc.update("INSERT INTO work_item_events (work_item_id, event, created_at)"
                + " VALUES (1, 'created', CURRENT_TIMESTAMP)");
    }
}
