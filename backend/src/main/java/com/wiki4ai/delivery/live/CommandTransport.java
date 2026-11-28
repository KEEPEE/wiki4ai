package com.wiki4ai.delivery.live;

import java.util.List;

/**
 * WIKI4AI-225 MR2: the single injectable transport of the command-line live
 * adapters (CLI, Claude Code). Production wires the process implementation;
 * tests a fake — no test spawns a real harness, exactly the WIKI4AI-231 split
 * where {@code ExternalHttpTransport} plays the same role for HTTP.
 *
 * <p>The message rides on STDIN, never in argv: the card says
 * "stdin = správa", and a command line is visible to every other process on
 * the host while a stdin pipe is not.</p>
 */
public interface CommandTransport {

    /** Exit code plus the merged output tail — enough to name a failure, never a wall. */
    record CommandResult(int exitCode, String output) {
    }

    /**
     * Run {@code argv} with {@code stdin} fed to it and return its result.
     * A failure to start the process is a {@code CommandResult} with a non-zero
     * code and a naming output, not a swallowed exception.
     */
    CommandResult run(List<String> argv, String stdin);
}
