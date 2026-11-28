package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.util.AutoApprovalPolicyGrammar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The automatic decision policy of WIKI4AI-238: "politiky automatickeho rozhodnutia
 * … vysledok sa zapise ako auto-resolved s dovodom". The card's acceptance names one
 * policy — "povolenia sandboxu vzdy povolit" — and this service is the whole of it:
 * when an {@code approval_request} comment is created in a project whose escalation
 * policy carries an {@code auto_approval_policy} (V49), the request is matched
 * against the rules and, on a match, decided on the spot.
 *
 * <h2>Who the decision belongs to</h2>
 * The decision comment is authored by the project's <b>director</b> — the actor the
 * escalation policy already names as the one who watches this project (WIKI4AI-228).
 * The policy is written by a project admin, so the director is executing a decision
 * the project's owner delegated to it; the audit says so explicitly: the payload
 * carries {@code auto_resolved: true} and {@code policy_rule} quoting the rule that
 * fired. The WIKI4AI-240 human-decider door is untouched — this is not that door
 * approving an agent's own request; it is a pre-authorized standing decision, and
 * the reason field names the policy rather than a person's judgement.
 *
 * <h2>When the policy stays inert</h2>
 * No policy row, a blank policy, no director to execute it, or no matching rule all
 * leave the request pending for a human — the pre-V49 behaviour, byte for byte (D-85).
 * A policy without a director is logged once per evaluation: configuring a policy
 * the project cannot execute is a configuration gap the board will show (the request
 * still escalates through the !88 stream), not something to fail a comment creation
 * over.
 *
 * <h2>One rule, one writer</h2>
 * The grammar lives in {@link AutoApprovalPolicyGrammar}; the payload keys are the
 * WIKI4AI-240 approval keys ({@code approval_request_comment_id},
 * {@code approval_outcome}), so every existing read model — the per-item derived
 * status, the project approvals register, the decision register, the inbox comment
 * stream — sees an auto-resolved decision exactly like a human one, plus the two
 * audit keys.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AutoApprovalPolicyService {

    /** Payload key marking a decision as policy-made rather than human-made. */
    public static final String AUTO_RESOLVED_FIELD = "auto_resolved";
    /** Payload key quoting the rule that fired, as it was written in the policy. */
    public static final String POLICY_RULE_FIELD = "policy_rule";

    private final ProjectEscalationPolicyRepository policyRepository;
    private final ProjectEscalationPolicyService escalationPolicyService;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final ObjectMapper objectMapper;

    /** What an auto-resolution wrote, enough for the caller to annotate its response. */
    public record AutoResolution(Long decisionCommentId, String outcome, String reason,
                                 Long deciderActorId, String policyRule,
                                 java.time.LocalDateTime decidedAt) {
    }

    /**
     * Evaluate the project's policy against a freshly stored approval request and,
     * on a match, append the decision comment. Never throws at the caller: a policy
     * that cannot be evaluated (no director, unparsable hand-written row) leaves the
     * request pending, because refusing the agent's request because the project's
     * own configuration is broken would be the wrong failure direction.
     */
    @Transactional
    public Optional<AutoResolution> tryAutoResolve(WorkItemComment request, Long projectId) {
        if (request == null || projectId == null
                || !WorkItemComment.KIND_APPROVAL_REQUEST.equals(request.getKind())) {
            return Optional.empty();
        }
        ProjectEscalationPolicy policy = policyRepository.findById(projectId).orElse(null);
        if (policy == null || policy.getAutoApprovalPolicy() == null
                || policy.getAutoApprovalPolicy().isBlank()) {
            return Optional.empty();
        }

        List<AutoApprovalPolicyGrammar.Rule> rules;
        try {
            rules = AutoApprovalPolicyGrammar.parse(policy.getAutoApprovalPolicy());
        } catch (IllegalArgumentException e) {
            // Only reachable from a hand-written row: the write door validates.
            log.warn("auto_approval_policy: project={} has an unparsable policy ({})",
                    projectId, e.getMessage());
            return Optional.empty();
        }
        if (rules.isEmpty()) {
            return Optional.empty();
        }

        String command = commandOf(request);
        var match = AutoApprovalPolicyGrammar.firstMatch(rules, command);
        if (match.isEmpty()) {
            return Optional.empty();
        }
        AutoApprovalPolicyGrammar.Rule rule = match.get();

        Long director = escalationPolicyService.resolveDirector(projectId);
        if (director == null) {
            log.info("auto_approval_policy: project={} policy '{}' matched '{}' but the "
                            + "project has no director actor to execute it — the request "
                            + "stays pending for a human",
                    projectId, rule.text(), command);
            return Optional.empty();
        }

        String outcome = AutoApprovalPolicyGrammar.outcomeOf(rule);
        String reason = "auto-resolved by project policy '" + rule.text()
                + "' (WIKI4AI-238) — matched command '" + command + "'";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("what", "approval_request #" + request.getId() + " auto-" + outcome);
        payload.put("why", reason);
        payload.put("applies_to", "work item " + request.getWorkItemId()
                + ", approval request comment " + request.getId());
        payload.put(WorkItemCommentContract.APPROVAL_REQUEST_FIELD, request.getId());
        payload.put(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD, outcome);
        payload.put(AUTO_RESOLVED_FIELD, true);
        payload.put(POLICY_RULE_FIELD, rule.text());

        WorkItemComment decision = workItemCommentRepository.save(WorkItemComment.builder()
                .workItemId(request.getWorkItemId())
                .authorActorId(director)
                .kind(WorkItemComment.KIND_DECISION)
                .body("Approval request #" + request.getId() + " auto-" + outcome
                        + " by policy '" + rule.text() + "'.")
                .payload(toJson(payload))
                .build());

        log.debug("auto_approval_policy: request={} item={} decided={} by director={} rule={}",
                request.getId(), request.getWorkItemId(), outcome, director, rule.text());
        return Optional.of(new AutoResolution(decision.getId(), outcome, reason, director,
                rule.text(), decision.getCreatedAt()));
    }

    /** The command an approval request names; null when the payload has none. */
    private String commandOf(WorkItemComment request) {
        if (request.getPayload() == null) {
            return null;
        }
        try {
            Map<String, Object> payload = objectMapper.readValue(request.getPayload(),
                    objectMapper.getTypeFactory().constructMapType(LinkedHashMap.class,
                            String.class, Object.class));
            Object command = payload.get("command");
            return command instanceof String s ? s : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize an auto-approval decision payload", e);
        }
    }
}
