package com.wiki4ai.service;

import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemCommentMention;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.WorkItemCommentMentionRepository;
import com.wiki4ai.repository.WorkItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Who a comment named, and who therefore has to be told (WIKI4AI-213).
 *
 * <p>The card is an operational incident, not a feature request: two managers coordinating
 * on one project, one writes {@code @dsh219-3082-manager} into a {@code decision} comment,
 * the other agent's inbox never shows it. The author believed the handoff happened. The
 * workaround they fell back to — writing the same text again into an item the other agent
 * owns — is the signature of a channel that lies about delivery.</p>
 *
 * <p>This service turns a mention in text into a row in {@code work_item_comment_mentions}
 * (V35), which is what the inbox's {@code mention} stream can then deliver regardless of
 * who owns the item. It runs on the write path, once, where the comment and its project
 * are already at hand; the read path stays one indexed query.</p>
 *
 * <h2>What counts as a mention</h2>
 *
 * <p>A token that starts with {@code @}, is not glued to a word character before it (so
 * {@code user@example.com} is not a mention), and is either</p>
 * <ul>
 *   <li><b>an existing actor handle</b> — delivered, and the only case that writes a row; or</li>
 *   <li><b>handle-shaped but unknown</b>: lowercase, contains a hyphen, e.g.
 *   {@code @dsh219-3082-managerr}. Reported as a warning, because a typo in a handle is
 *   exactly the failure that looks like a delivered message and is not one.</li>
 * </ul>
 *
 * <p>Anything else — {@code @param}, {@code @Override}, {@code @echo} in a shell snippet —
 * is text, not a mention, and stays silent. That boundary is the whole design: a rule that
 * warns about every {@code @} makes agents distrust the warnings, and a rule that refuses
 * the comment outright makes code snippets unpostable. Handles in this deployment are
 * lowercase and hyphen-joined, so the shape test separates an intended handle from prose
 * with almost no false positives, and an unknown single-word token is still resolved
 * against the actor table before it is ignored.</p>
 *
 * <h2>Why membership gates delivery</h2>
 *
 * <p>A mention row is a promise that the actor will see this comment in their inbox. If the
 * actor is not a member of the project the item lives in, honouring that promise would
 * move content across a project boundary that nothing authorised — the mention would become
 * a read grant decided by the author. So a non-member is not delivered and the author is
 * told, in the same warning channel, that the named actor is not in this project.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkItemMentionService {

    /**
     * A candidate mention token. The lookbehind keeps out what only looks like a mention:
     * an e-mail address (a word character before the {@code @}) and a URL fragment such as
     * {@code https://example.com/@someone} (a {@code /} before it, where the handle is part
     * of a link and not an address to a colleague). The character class keeps the token to
     * what a handle can be built from, and stops a token at the first character a handle
     * cannot contain — which is also what makes {@code @w213-targeter} one candidate
     * instead of a prefix of one.
     */
    private static final Pattern MENTION_TOKEN =
            Pattern.compile("(?<![\\w@/])@([a-z][a-z0-9]*(?:-[a-z0-9]+)*)");

    /**
     * The longest handle this system stores (actors.handle is VARCHAR(64)); a longer token
     * cannot be a handle and is not even looked up.
     */
    private static final int MAX_HANDLE_LENGTH = 64;

    private final WorkItemCommentMentionRepository mentionRepository;
    private final ActorRepository actorRepository;
    private final ProjectActorService projectActorService;
    private final WorkItemRepository workItemRepository;

    /**
     * What the write path learned from one comment.
     *
     * @param deliveredActorIds actors that will now see the comment in their inbox
     * @param warnings          what the author should know: an unknown handle, or an actor
     *                          that cannot be delivered to. Never a refusal.
     */
    public record MentionOutcome(List<Long> deliveredActorIds, List<String> warnings) {

        public static MentionOutcome none() {
            return new MentionOutcome(List.of(), List.of());
        }
    }

    /**
     * Record every actor the comment names.
     *
     * <p>Called after the comment is stored, because a mention row references the comment
     * id. Runs in the caller's transaction: a comment whose mention rows failed to write is
     * not a comment that was delivered, and half-delivery is what this card is about.</p>
     *
     * @param comment   the stored comment (its body is the text that names people)
     * @param projectId the project the item belongs to, resolved by the caller from the
     *                  access check that already happened
     */
    @Transactional
    public MentionOutcome recordMentions(WorkItemComment comment, Long projectId) {
        String body = comment.getBody();
        if (body == null || body.indexOf('@') < 0) {
            return MentionOutcome.none();
        }

        Set<String> candidates = new LinkedHashSet<>();
        Matcher matcher = MENTION_TOKEN.matcher(body);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (token.length() <= MAX_HANDLE_LENGTH) {
                candidates.add(token);
            }
        }
        if (candidates.isEmpty()) {
            return MentionOutcome.none();
        }

        List<Long> delivered = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (String token : candidates) {
            Actor actor = actorRepository.findByHandle(token).orElse(null);

            if (actor == null) {
                // Unknown. Only a handle-shaped token is worth a warning: '@param' or
                // '@echo' is text, and a warning about it trains the reader to ignore the
                // warnings that matter.
                if (token.indexOf('-') >= 0) {
                    warnings.add("@" + token + " is not a known actor handle, so nothing was"
                            + " delivered to it. Check the spelling against GET /api/v1/actors.");
                }
                continue;
            }

            if (actor.getId().equals(comment.getAuthorActorId())) {
                // A self-mention is not a delivery: the author already has this comment in
                // their own 'comment' stream. Writing a row would show the same comment to
                // the same actor twice in one inbox page.
                continue;
            }

            if (alreadySeesTheComment(comment, actor.getId())) {
                // The same reasoning one step further: an actor who owns the item — assigned
                // to them or created by them — already receives every comment on it through
                // the 'comment' stream. A mention row for that actor would put the identical
                // comment in the same page twice under two stream names. The inbox is the
                // channel an agent reads on a timer; a duplicate is how it learns to skim.
                continue;
            }

            if (!projectActorService.hasAtLeast(projectId, actor.getId(), ProjectActor.ROLE_VIEWER)) {
                warnings.add("@" + token + " names actor id " + actor.getId() + ", but that actor"
                        + " is not a member of this project, so the mention was not delivered."
                        + " A mention is not a way to grant read access across projects.");
                continue;
            }

            mentionRepository.save(WorkItemCommentMention.builder()
                    .commentId(comment.getId())
                    .workItemId(comment.getWorkItemId())
                    .actorId(actor.getId())
                    .handle(actor.getHandle())
                    .build());
            delivered.add(actor.getId());
        }

        if (!delivered.isEmpty()) {
            log.debug("mentions: comment={} item={} delivered_to={}",
                    comment.getId(), comment.getWorkItemId(), delivered);
        }
        return new MentionOutcome(List.copyOf(delivered), List.copyOf(warnings));
    }

    /**
     * Does this actor already receive every comment on this item?
     *
     * <p>Mirrors {@code WorkItemRepository.findIdsAssignedOrCreatedBy} — held by the actor
     * or created by it — because that query is exactly what scopes the inbox
     * {@code 'comment'} stream. Asking it here, at write time and for one item, is what
     * keeps the read path from having to know: a mention row for an actor who already gets
     * the comment through the comment stream would put the same comment in one inbox page
     * twice, once per stream.</p>
     */
    private boolean alreadySeesTheComment(WorkItemComment comment, Long actorId) {
        WorkItem item = workItemRepository.findById(comment.getWorkItemId()).orElse(null);
        if (item == null) {
            // The comment was just stored, so its item exists. If a concurrent delete made
            // it vanish, delivering is the harmless choice and the cascade of V35 removes
            // the row with whatever is left.
            return false;
        }
        return actorId.equals(item.getAssigneeActorId()) || actorId.equals(item.getCreatedByActorId());
    }
}
