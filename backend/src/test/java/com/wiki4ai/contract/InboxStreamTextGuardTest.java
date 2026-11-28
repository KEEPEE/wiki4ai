package com.wiki4ai.contract;

import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.service.ActorInboxService;
import io.swagger.v3.oas.annotations.media.Schema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A text that enumerates the inbox streams must enumerate exactly the streams
 * {@link InboxItemDTO} declares — never fewer, never more.
 *
 * <h2>The failure this guards</h2>
 * The inbox grew three streams in a row and every hand-copied list stayed behind:
 * WIKI4AI-230 added {@code events}, WIKI4AI-246 added {@code escalation}, WIKI4AI-251 MR2
 * added {@code window_closing}. The OpenAPI text of {@code InboxItemDTO.stream} was kept
 * current by hand, but the MCP tool documentation of {@code inbox_poll} went on promising
 * <i>six</i> streams and listing six values. Nothing compared them, and both directions of
 * that drift cost something real:
 * <ul>
 *   <li>a text naming a stream that does not exist sends a reader after something the API
 *       never returns, and the author hunts the bug in the wrong place because „veď to bolo
 *       v dokumentácii“;</li>
 *   <li>a text that <b>forgot</b> {@code window_closing} is worse, because it is silent: an
 *       agent that trusts it never reads that stream, so it never learns that the machine it
 *       works on is about to go dark mid-task — which is the one thing that stream exists to
 *       say.</li>
 * </ul>
 *
 * <h2>What the source of truth is</h2>
 * The {@code STREAM_*} constants of {@link InboxItemDTO}: the service builds its streams
 * from them and the cursor names them as positions. The texts are generated from
 * {@link InboxItemDTO#STREAM_LIST_DESCRIPTION}, which is built from those same constants.
 * This test compares <b>sets</b>, not strings, so rewording, reordering or reformatting a
 * description cannot break it, while adding a constant without a text — or a text without a
 * constant — always does.
 *
 * <p>The cursor is guarded too, because a stream with no cursor position is a stream whose
 * reader re-reads it from the start on every page: late delivery, or the same derived entry
 * announced on every poll. {@code ActorInboxService.CURSOR_PATTERN} must carry exactly one
 * position per stream.
 *
 * <p>The generated documents ({@code docs/openapi/coordination-api.json},
 * {@code ci/compat/openapi.json}) are covered transitively: they are byte-equal to the
 * springdoc rendering of these annotations, which {@code CoordinationContractSnapshotTest}
 * enforces. The MCP tool text is guarded on the Python side by
 * {@code mcp-server/tests/test_inbox_tools.py}, which reads that same generated
 * description out of the snapshot — so the Java vocabulary and the Python documentation
 * cannot drift apart again without a test failing. That Python guard used to carry its own
 * truth (six hardcoded names and the literal {@code "Six streams"}), which is how the
 * seventh stream slipped through: a guard that asserts the stale word cannot catch growth.
 */
class InboxStreamTextGuardTest {

    /**
     * A run of lowercase tokens separated by {@code |}. A run is a <b>stream</b> list when
     * it names {@code item} — no other enumerated vocabulary in these texts does
     * ({@code open | answered | all} and the statuses are different vocabularies and are
     * deliberately not compared here).
     */
    private static final Pattern TOKEN_RUN = Pattern.compile("[a-z_]+(?:\\s*\\|\\s*[a-z_]+)+");

    /** One cursor position: {@code <stream>:(0|...)}. */
    private static final Pattern CURSOR_POSITION = Pattern.compile("([a-z_]+):\\(0\\|");

    @Test
    @DisplayName("the STREAM_* constants are a usable source of truth")
    void constantsThemselvesAreSane() {
        Set<String> declared = declaredValues();
        assertThat(constants()).as("a guard with an empty truth set guards nothing").isNotEmpty();
        // A STREAM_* constant whose value is neither a single lowercase token nor the
        // generated list is not silently dropped from the truth set — it is a typo, and it
        // fails here instead of quietly becoming an unguarded stream.
        assertThat(declared)
                .as("every STREAM_* String constant holds either one lowercase token or the "
                        + "generated STREAM_LIST_DESCRIPTION text")
                .allSatisfy(value -> assertThat(value).satisfiesAnyOf(
                        token -> assertThat(token).matches("[a-z][a-z_]*"),
                        text -> assertThat(text).isEqualTo(InboxItemDTO.STREAM_LIST_DESCRIPTION)));
    }

    @Test
    @DisplayName("the generated text lists exactly the STREAM_* constants")
    void generatedTextMatchesConstants() {
        assertThat(streamsListedIn(InboxItemDTO.STREAM_LIST_DESCRIPTION))
                .as("InboxItemDTO.STREAM_LIST_DESCRIPTION must be built from the constants")
                .isEqualTo(constants());
    }

    @Test
    @DisplayName("the @Schema of InboxItemDTO.stream is the generated text, not a hand copy")
    void schemaTextIsGeneratedNotCopied() throws Exception {
        Field stream = InboxItemDTO.class.getDeclaredField("stream");
        String description = stream.getAnnotation(Schema.class).description();

        assertThat(streamsListedIn(description))
                .as("the @Schema of InboxItemDTO.stream must equal the constants")
                .isEqualTo(constants());
        assertThat(description)
                .as("and it must be the generated constant, so the next stream cannot be "
                        + "forgotten here the way window_closing was forgotten in the MCP text")
                .isEqualTo(InboxItemDTO.STREAM_LIST_DESCRIPTION);
    }

    @Test
    @DisplayName("the cursor of ActorInboxService carries exactly one position per stream")
    void cursorPositionsMatchTheStreams() throws Exception {
        Field cursor = ActorInboxService.class.getDeclaredField("CURSOR_PATTERN");
        cursor.setAccessible(true);
        String regex = ((Pattern) cursor.get(null)).pattern();

        Set<String> positions = new LinkedHashSet<>();
        Matcher matcher = CURSOR_POSITION.matcher(regex);
        while (matcher.find()) {
            positions.add(matcher.group(1));
        }

        assertThat(positions)
                .as("every stream needs a cursor position of its own, and a position with no "
                        + "stream behind it would be a bug waiting for its first reader")
                .isEqualTo(constants());
    }

    // ── the two halves the comparison is made of ──────────────────────────────────────

    /**
     * The truth: every {@code STREAM_*} String constant that holds a single lowercase
     * token. {@code STREAM_LIST_DESCRIPTION} is a {@code STREAM_*} String constant too, but
     * it is the generated <b>text</b>, not a stream — the token shape tells them apart, and
     * {@link #constantsThemselvesAreSane()} makes sure a malformed stream value cannot hide
     * behind that rule.
     */
    private static Set<String> constants() {
        Set<String> streams = new LinkedHashSet<>();
        for (String value : declaredValues()) {
            if (value.matches("[a-z][a-z_]*")) {
                streams.add(value);
            }
        }
        return streams;
    }

    /** Every {@code STREAM_*} String constant, whatever its value looks like. */
    private static Set<String> declaredValues() {
        Set<String> values = new LinkedHashSet<>();
        for (Field field : InboxItemDTO.class.getDeclaredFields()) {
            if (!field.getName().startsWith("STREAM_")
                    || !Modifier.isStatic(field.getModifiers())
                    || field.getType() != String.class) {
                continue;
            }
            try {
                values.add((String) field.get(null));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("cannot read " + field.getName(), e);
            }
        }
        return values;
    }

    /** The streams a text enumerates, as a set — so wording and order cannot matter. */
    private static Set<String> streamsListedIn(String text) {
        Set<String> truth = constants();
        Set<String> listed = new LinkedHashSet<>();
        Matcher matcher = TOKEN_RUN.matcher(text);
        while (matcher.find()) {
            Set<String> run = new LinkedHashSet<>();
            for (String token : matcher.group().split("\\s*\\|\\s*")) {
                run.add(token);
            }
            // Only runs that speak about streams are stream lists.
            if (run.contains(InboxItemDTO.STREAM_ITEM)) {
                listed.addAll(run);
            }
        }
        return listed;
    }
}
