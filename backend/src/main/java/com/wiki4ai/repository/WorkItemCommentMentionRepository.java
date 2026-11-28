package com.wiki4ai.repository;

import com.wiki4ai.model.WorkItemCommentMention;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

/**
 * Repository for {@link WorkItemCommentMention} (WIKI4AI-213).
 *
 * <p>The one query that matters is {@link #findMentionsAfter}: the inbox poll of the
 * mentioned actor. It has the same keyset shape as every other inbox stream — a
 * greater-than on the stream's own key, oldest first, a page limit — except that its key
 * is the <b>comment</b> id rather than the row id. That is deliberate and it is what
 * keeps the cursor compatible: the inbox cursor already stores {@code mention:<commentId>}
 * for the handoff stream, and a second stream over the same key cannot be introduced
 * without the two of them disagreeing about where the actor has already read to.</p>
 */
@Repository
public interface WorkItemCommentMentionRepository extends JpaRepository<WorkItemCommentMention, Long> {

    /**
     * Mentions of one actor, oldest comment first, strictly after a comment id.
     *
     * @param actorId        the actor whose inbox is being assembled
     * @param afterCommentId the cursor: comment ids at or below it were already read
     * @param pageable       the page limit of the inbox read
     */
    @Query("SELECT m FROM WorkItemCommentMention m"
            + " WHERE m.actorId = :actorId AND m.commentId > :afterCommentId"
            + " ORDER BY m.commentId ASC")
    List<WorkItemCommentMention> findMentionsAfter(@Param("actorId") Long actorId,
                                                   @Param("afterCommentId") Long afterCommentId,
                                                   Pageable pageable);

    /** Every actor a single comment named — the write path's deduplication and an audit. */
    List<WorkItemCommentMention> findByCommentId(Long commentId);

    /**
     * Which of a set of comments named one actor (WIKI4AI-269, the question_answered
     * deduplication).
     *
     * <p>The {@code question_answered} stream suppresses its item when the same decision
     * comment is already delivered to the reader through the {@code mention} stream — the
     * decision text {@code @mention}ed the question's author, so a row exists here and the
     * mention item carries the full comment. The lookup is keyed by the comment ids of the
     * page and the reader, not by a cursor position: whether the mention stream
     * <b>would</b> deliver the comment must not depend on where the reader's mention cursor
     * happens to be, or a reader whose mention cursor already passed the comment would get
     * the same fact a second time through this stream. Whole-value lookups on the
     * {@code (comment_id, actor_id)} pair of V35 — no pattern, no payload.</p>
     */
    List<WorkItemCommentMention> findByCommentIdInAndActorId(Collection<Long> commentIds, Long actorId);
}
