package com.wiki4ai.contract;

import com.wiki4ai.controller.WorkItemCommentController;
import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.service.WorkItemCommentContract;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestParam;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A text that enumerates the comment kinds must enumerate exactly the kinds the
 * contract knows — never fewer, never more.
 *
 * <h2>The failure this guards (noted at MR !9)</h2>
 * The OpenAPI texts described six kinds while the system had nine. A client that
 * picks its {@code kind} from the documentation picks a value the API refuses (400),
 * and the author hunts the bug in the wrong place because „veď to bolo v
 * dokumentácii“. The vocabulary grew twice (WIKI4AI-230 {@code review},
 * WIKI4AI-246 {@code question}, WIKI4AI-240 {@code approval_request}) and every
 * hand-copied list in an annotation stayed behind, because nothing compared them.
 *
 * <h2>What the source of truth is</h2>
 * {@link WorkItemCommentContract#kinds()} — the keys of the contract table decide
 * which kinds exist. The texts are generated from {@link
 * WorkItemCommentContract#KIND_LIST_DESCRIPTION}, which is built from the same
 * {@code KIND_*} constants the table is keyed by. This test compares <b>sets</b>,
 * not strings, so rewording, reordering or reformatting a description cannot break
 * it, and it fails in both directions: a text naming a kind that does not exist,
 * and a text that forgot a kind that does.
 *
 * <p>The generated documents ({@code docs/openapi/coordination-api.json},
 * {@code ci/compat/openapi.json}) are covered transitively: they are byte-equal to
 * the springdoc rendering of these annotations, which
 * {@code CoordinationContractSnapshotTest} enforces.
 */
class CommentKindTextGuardTest {

    /**
     * A run of lowercase tokens separated by {@code |}. A run is a kind list when it
     * names {@code handoff} — no other enumerated vocabulary in these texts does
     * ({@code approve | deny}, {@code pending | approved | denied} and the verdicts
     * are different vocabularies and are deliberately not compared here).
     */
    private static final Pattern TOKEN_RUN = Pattern.compile("[a-z_]+(?:\\s*\\|\\s*[a-z_]+)+");

    @Test
    @DisplayName("the constant that feeds every text lists exactly the contract kinds")
    void constantMatchesTheContract() {
        assertThat(kindsListedIn(WorkItemCommentContract.KIND_LIST_DESCRIPTION, "KIND_LIST_DESCRIPTION"))
                .isEqualTo(WorkItemCommentContract.kinds());
    }

    @Test
    @DisplayName("every annotated text enumerates exactly the contract kinds (both directions)")
    void annotatedTextsMatchTheContract() throws Exception {
        Set<String> truth = WorkItemCommentContract.kinds();

        for (Site site : annotatedSites()) {
            assertThat(kindsListedIn(site.description(), site.label()))
                    .as("kind list in %s must equal WorkItemCommentContract.kinds()", site.label())
                    .isEqualTo(truth);
        }
    }

    private record Site(String label, String description) {
    }

    private List<Site> annotatedSites() throws Exception {
        List<Site> sites = new ArrayList<>();

        Field requestKind = WorkItemCommentRequestDTO.class.getDeclaredField("kind");
        sites.add(new Site("WorkItemCommentRequestDTO.kind @Schema",
                requestKind.getAnnotation(Schema.class).description()));

        Field responseKind = WorkItemCommentDTO.class.getDeclaredField("kind");
        sites.add(new Site("WorkItemCommentDTO.kind @Schema",
                responseKind.getAnnotation(Schema.class).description()));

        Method post = WorkItemCommentController.class
                .getMethod("addComment", Long.class, WorkItemCommentRequestDTO.class);
        sites.add(new Site("POST /work-items/{id}/comments @Operation",
                post.getAnnotation(Operation.class).description()));

        Method get = WorkItemCommentController.class
                .getMethod("listComments", Long.class, int.class, int.class, String.class, String.class);
        sites.add(new Site("GET /work-items/{id}/comments @Operation",
                get.getAnnotation(Operation.class).description()));

        // The kind filter parameter: the String parameter carrying @RequestParam with no
        // explicit name (needs_human names itself) and a @Parameter description.
        Parameter kindParameter = null;
        for (java.lang.reflect.Parameter p : get.getParameters()) {
            RequestParam requestParam = p.getAnnotation(RequestParam.class);
            if (requestParam != null && requestParam.name().isEmpty()
                    && p.getType() == String.class && p.getAnnotation(Parameter.class) != null) {
                kindParameter = p.getAnnotation(Parameter.class);
            }
        }
        assertThat(kindParameter)
                .as("GET comments must still carry a kind filter parameter with a @Parameter description")
                .isNotNull();
        sites.add(new Site("GET /work-items/{id}/comments kind @Parameter",
                kindParameter.description()));

        return sites;
    }

    /**
     * The set of kinds the text enumerates. Fails when the text carries no kind list
     * at all (a site that dropped the list must not pass silently), and when two
     * kind lists in one text disagree.
     */
    private Set<String> kindsListedIn(String text, String label) {
        Set<String> found = null;
        Matcher matcher = TOKEN_RUN.matcher(text);
        while (matcher.find()) {
            Set<String> run = new LinkedHashSet<>();
            for (String token : matcher.group().split("\\|")) {
                run.add(token.trim());
            }
            if (!run.contains("handoff")) {
                continue;
            }
            if (found != null) {
                assertThat(run)
                        .as("two kind lists in %s disagree", label)
                        .isEqualTo(found);
            }
            found = run;
        }
        assertThat(found)
                .as("%s names no kind list — the kinds belong to the text, or the text "
                        + "must point at the schema field that carries them", label)
                .isNotNull();
        return found;
    }

    @Test
    @DisplayName("the extraction is not vacuous: a neighbouring vocabulary is not a kind list")
    void otherVocabulariesAreNotMistakenForKindLists() {
        // 'approve | deny' and 'pending | approved | denied' appear in neighbouring DTOs;
        // the guard compares only runs that name 'handoff', so those never trip it —
        // and a text carrying no kind list at all is a failure, not an empty pass.
        assertThatThrownBy(() -> kindsListedIn("approve | deny", "synthetic"))
                .isInstanceOf(AssertionError.class);
        assertThat(kindsListedIn("handoff | note", "synthetic"))
                .containsExactlyInAnyOrder("handoff", "note");
    }
}
