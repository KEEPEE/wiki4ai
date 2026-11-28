package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Document;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.DocumentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * WIKI4AI-227: the opening package an agent gets at the start of a session.
 *
 * <p>Every new agent relácia is started today with a hand-written prompt carrying the
 * owner's rules, the hard prohibitions, the plan, who does what and which decisions are
 * binding. That prompt is written by whoever remembers it, and it goes stale the moment a
 * rule changes — the rule may be corrected in a wiki document and the next relácia still
 * runs on the old sentence. This endpoint composes the same package from the sources that
 * are already authoritative, so a rule change is visible in the next call without anyone
 * editing a prompt.
 *
 * <h2>Why there is no migration here</h2>
 * The obvious implementation stores the rules/plan/decisions document slugs on the project.
 * That needs a column, therefore a Flyway migration, therefore a reserved number (D-104)
 * and a second manager's OK — for data that already exists as documents. The brief instead
 * resolves documents by an explicit parameter, falling back to a title convention, and
 * when it cannot resolve one it says so in the output and lists the candidates. The
 * acceptance criterion is that changing a rule shows up in the next call; a live document
 * satisfies that exactly as a column would, and a wrong guess is visible in the output
 * rather than silently empty.
 *
 * <h2>Why the decisions section is capped</h2>
 * The decision registry grows downward and never shrinks. Dumping all of it into a brief
 * would spend the context an agent needs for the work the decisions describe, so the brief
 * quotes the newest entries and points at the document for the rest.
 */
@Service
@RequiredArgsConstructor
public class AgentBriefService {

    /** How many newest decisions the brief quotes in full. */
    static final int DECISIONS_SHOWN = 12;

    /** How many candidate documents are listed when a section cannot be resolved. */
    static final int CANDIDATES_SHOWN = 10;

    /**
     * Title fragments that identify the rules / plan / decisions documents when the
     * caller does not name them. A convention, not a setting: it is checked case and
     * accent-insensitively against the document title, newest document first.
     */
    private static final List<String> RULES_HINTS = List.of("pravidla", "regularne zakazy", "rules");
    private static final List<String> PLAN_HINTS = List.of("plan", "plán");
    private static final List<String> DECISIONS_HINTS = List.of("rozhodnutia", "adr", "decisions");

    private final ProjectService projectService;
    private final DocumentRepository documents;
    private final WorkItemRepository workItems;
    private final ProjectActorService projectActors;
    private final ActorRepository actors;

    /**
     * Compose the brief. Read access follows the project: a project the caller cannot see
     * is 404 through {@link ProjectService#getProjectBySlug(String, String)}, so the brief
     * cannot be used to probe for private projects.
     *
     * @param actorHandle    whose work items and lease the brief lists; optional, without
     *                       it the brief simply omits that section instead of guessing
     * @param rulesSlug      explicit document slug for the hard rules; optional
     * @param planSlug       explicit document slug for the plan; optional
     * @param decisionsSlug  explicit document slug for the decision registry; optional
     */
    @Transactional(readOnly = true)
    public String brief(String projectSlug, String actorHandle, String rulesSlug, String planSlug,
                        String decisionsSlug, String username) {
        ProjectDTO project = projectService.getProjectBySlug(projectSlug, username);
        Long projectId = project.getId();

        StringBuilder out = new StringBuilder();
        out.append("# Agent brief — ").append(project.getName()).append('\n');
        out.append("\nVygenerované ")
                .append(com.wiki4ai.util.Times.utc(java.time.LocalDateTime.now()))
                .append(" pre projekt `").append(project.getSlug()).append('`');
        if (actorHandle != null && !actorHandle.isBlank()) {
            out.append(" (actor `").append(actorHandle.trim()).append("`)");
        }
        out.append(".\n\n");
        out.append("Toto je podklad, nie zdroj pravdy. Zdroj pravdy sú dokumenty, work items ")
                .append("a register rozhodnutí; brief ich len skladá do jedného čítania.\n");

        appendDocumentSection(out, "1. Tvrdé pravidlá a zákazy", projectId, rulesSlug, RULES_HINTS);
        appendDocumentSection(out, "2. Aktuálny plán", projectId, planSlug, PLAN_HINTS);
        appendMyWorkItems(out, projectId, actorHandle);
        appendDecisions(out, projectId, decisionsSlug);
        appendPeople(out, projectId, username);

        return out.toString();
    }

    /**
     * One document-backed section: explicit slug wins, then the title convention, then an
     * honest gap with the candidates the caller could have meant.
     */
    private void appendDocumentSection(StringBuilder out, String heading, Long projectId,
                                       String explicitSlug, List<String> titleHints) {
        out.append("\n---\n\n## ").append(heading).append("\n\n");

        if (explicitSlug != null && !explicitSlug.isBlank()) {
            String slug = explicitSlug.trim();
            Document doc = documents.findBySlugAndProjectId(slug, projectId)
                    .orElseThrow(() -> new BadRequestException(
                            "Document '" + slug + "' is not a document of this project. "
                                    + "Pass its slug, not its title."));
            out.append(doc.getContent() == null ? "" : doc.getContent().trim()).append('\n');
            out.append("\n_(").append(doc.getTitle()).append(", `").append(slug)
                    .append("`, aktualizované ")
                    .append(com.wiki4ai.util.Times.utc(doc.getUpdatedAt())).append(")_\n");
            return;
        }

        List<Document> candidates = documents.findByProjectIdOrderByUpdatedAtDesc(projectId);
        for (Document doc : candidates) {
            if (titleMatches(doc.getTitle(), titleHints)) {
                out.append(doc.getContent() == null ? "" : doc.getContent().trim()).append('\n');
                out.append("\n_(").append(doc.getTitle()).append(", `").append(doc.getSlug())
                        .append("`, aktualizované ")
                        .append(com.wiki4ai.util.Times.utc(doc.getUpdatedAt()))
                        .append(" — nájdené podľa názvu; pomenuj dokument parametrom, ")
                        .append("ak chceš istotu)_\n");
                return;
            }
        }

        out.append("_Chýba. Pomenuj dokument parametrom (`rules=<slug>`, `plan=<slug>`, ")
                .append("`decisions=<slug>`). Kandidáti v tomto projekte:_\n\n");
        int shown = 0;
        for (Document doc : candidates) {
            if (shown++ >= CANDIDATES_SHOWN) {
                out.append("- … a ďalšie, pozri `GET /api/v1/projects/").append(projectId)
                        .append("/documents`\n");
                break;
            }
            out.append("- `").append(doc.getSlug()).append("` — ").append(doc.getTitle()).append('\n');
        }
        if (candidates.isEmpty()) {
            out.append("- (projekt zatiaľ nemá žiadny dokument)\n");
        }
    }

    private boolean titleMatches(String title, List<String> hints) {
        if (title == null) {
            return false;
        }
        String normalized = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
        return hints.stream().anyMatch(normalized::contains);
    }

    /** Section 3: what this actor holds, with the lease — the part an agent acts on. */
    private void appendMyWorkItems(StringBuilder out, Long projectId, String actorHandle) {
        out.append("\n---\n\n## 3. Moje work items a lease\n\n");

        if (actorHandle == null || actorHandle.isBlank()) {
            out.append("_Uvedené nebolo, lebo brief nepozná her — pridaj `?actor=<handle>`._\n");
            return;
        }

        Actor actor = actors.findByHandle(actorHandle.trim())
                .orElseThrow(() -> new BadRequestException(
                        "No actor with handle '" + actorHandle.trim() + "'. "
                                + "See GET /api/v1/actors for the handles that exist."));

        List<WorkItem> mine = workItems.findByProjectIdAndAssigneeActorIdOrderByCreatedAtDesc(
                projectId, actor.getId());
        if (mine.isEmpty()) {
            out.append("_Nič priradené. Ak držíš lease bez priradenia, pozri ")
                    .append("`GET /api/v1/work-items?projectId=").append(projectId).append("`._\n");
            return;
        }

        Map<String, List<WorkItem>> byStatus = new LinkedHashMap<>();
        for (WorkItem item : mine) {
            byStatus.computeIfAbsent(item.getStatus(), k -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<WorkItem>> entry : byStatus.entrySet()) {
            out.append("### ").append(entry.getKey()).append(" (").append(entry.getValue().size())
                    .append(")\n\n");
            for (WorkItem item : entry.getValue()) {
                out.append("- **").append(item.getTitle()).append("** — id ").append(item.getId());
                if (item.getLeaseExpiresAt() != null) {
                    out.append(", lease končí ")
                            .append(com.wiki4ai.util.Times.utc(item.getLeaseExpiresAt()));
                }
                // labels sú v stĺpci TEXT joined čiarkou; brief ich ukáže ako tagy,
                // nie ako surový reťazec, aby ich agent neprepisoval do príkazu
                if (item.getLabels() != null && !item.getLabels().isBlank()) {
                    List<String> tags = new ArrayList<>();
                    for (String label : item.getLabels().split(",")) {
                        if (!label.isBlank()) {
                            tags.add("`" + label.trim() + "`");
                        }
                    }
                    out.append(", labels ").append(String.join(" ", tags));
                }
                out.append('\n');
            }
            out.append('\n');
        }
    }

    /** Section 4: the newest decisions, quoted, with the registry named for the rest. */
    private void appendDecisions(StringBuilder out, Long projectId, String decisionsSlug) {
        out.append("\n---\n\n## 4. Platné rozhodnutia\n\n");

        List<Document> candidates = documents.findByProjectIdOrderByUpdatedAtDesc(projectId);
        Document registry = null;
        if (decisionsSlug != null && !decisionsSlug.isBlank()) {
            registry = documents.findBySlugAndProjectId(decisionsSlug.trim(), projectId).orElse(null);
            if (registry == null) {
                throw new BadRequestException("Document '" + decisionsSlug.trim()
                        + "' is not a document of this project.");
            }
        } else {
            for (Document doc : candidates) {
                if (titleMatches(doc.getTitle(), DECISIONS_HINTS)) {
                    registry = doc;
                    break;
                }
            }
        }

        if (registry == null || registry.getContent() == null) {
            out.append("_Register rozhodnutí sa nepodarilo nájsť. Pomenuj ho parametrom ")
                    .append("`decisions=<slug>`._\n");
            return;
        }

        List<String> entries = decisionEntries(registry.getContent());
        if (entries.isEmpty()) {
            out.append("_Dokument `").append(registry.getSlug())
                    .append("` neobsahuje záznamy tvaru `### D-nn`._\n");
            return;
        }

        int from = Math.max(0, entries.size() - DECISIONS_SHOWN);
        for (int i = from; i < entries.size(); i++) {
            out.append(entries.get(i).trim()).append("\n\n");
        }
        if (from > 0) {
            out.append("_Uvedených je ").append(DECISIONS_SHOWN)
                    .append(" najmladších z ").append(entries.size())
                    .append(" záznamov. Staršie sú v dokumente `").append(registry.getSlug())
                    .append("` — brief nevytvára ich kópiu, lebo agent, ktorý dostane ")
                    .append("celý register, minie kontext na prácu, ktorú majú rozhodnutia ")
                    .append("usmerniť._\n");
        }
    }

    /**
     * Split a registry document into its `### D-nn` entries. The heading form is what the
     * registry itself uses; anything before the first heading (a preamble, links) is not a
     * decision and is left out.
     */
    private List<String> decisionEntries(String content) {
        List<String> entries = new ArrayList<>();
        StringBuilder current = null;
        for (String line : content.split("\n", -1)) {
            if (line.startsWith("### D-")) {
                if (current != null) {
                    entries.add(current.toString());
                }
                current = new StringBuilder();
            }
            if (current != null) {
                current.append(line).append('\n');
            }
        }
        if (current != null) {
            entries.add(current.toString());
        }
        return entries;
    }

    /** Section 5: who is who in this project, and where a question belongs. */
    private void appendPeople(StringBuilder out, Long projectId, String username) {
        out.append("\n---\n\n## 5. Ľudia a heri projektu, ako sa pýtať\n\n");

        List<com.wiki4ai.dto.ProjectActorDTO> assigned =
                projectActors.listProjectActors(projectId, null, username);
        if (assigned.isEmpty()) {
            out.append("_V projekte nie sú priradení heri._\n");
            return;
        }

        out.append("| her | úloha v projekte |\n|---|---|\n");
        for (com.wiki4ai.dto.ProjectActorDTO row : assigned) {
            String handle = actors.findById(row.getActorId())
                    .map(Actor::getHandle)
                    .orElse("actor-" + row.getActorId());
            out.append("| `").append(handle).append("` | ").append(row.getRole()).append(" |\n");
        }

        out.append("\nOtaz nepatrí do chatu ani do súkromnej správy — patrí na work item, ")
                .append("ktorého sa týka, ako komentár s `@handle` toho, na koho sa ")
                .append("ptáš. Inému agentovi sa ozveš `handoff` komentárom s jeho ")
                .append("`to_handle`; poznámka na merge requeste nikoho neupozorní, lebo ")
                .append("všetky MR tohto projektu píše ten istý token účet.\n");
    }
}
