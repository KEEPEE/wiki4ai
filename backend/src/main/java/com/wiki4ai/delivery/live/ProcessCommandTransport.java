package com.wiki4ai.delivery.live;

import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * WIKI4AI-225 MR2: the only process launcher of the delivery slice. The command
 * itself arrives from configuration ({@code actor_wake_configs.url_template});
 * nothing here knows a harness name, a path or a credential.
 *
 * <p>Output is merged (stdout+stderr) and only its tail is kept: the detail
 * column is operator-facing and 512 characters wide, and a chatty harness must
 * not turn a log row into a dump.</p>
 */
@Component
public class ProcessCommandTransport implements CommandTransport {

    private static final long TIMEOUT_SECONDS = 30;
    private static final int MAX_OUTPUT = 400;

    @Override
    public CommandResult run(List<String> argv, String stdin) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(argv);
            builder.redirectErrorStream(true);
            process = builder.start();
            try (OutputStream out = process.getOutputStream()) {
                out.write((stdin == null ? "" : stdin).getBytes(StandardCharsets.UTF_8));
            }
            String output = readTail(process.getInputStream());
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new CommandResult(-1, "the command did not finish within "
                        + TIMEOUT_SECONDS + "s");
            }
            return new CommandResult(process.exitValue(), output);
        } catch (IOException e) {
            // A missing or unrunnable binary is a named failure, not a stack trace.
            return new CommandResult(-1, "could not start the command: "
                    + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "the command wait was interrupted");
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static String readTail(InputStream stream) throws IOException {
        // Read at most CAP bytes, keep the last MAX_OUTPUT of them: the tail is
        // what names a failure, and an unbounded read would let a chatty harness
        // grow the heap of the delivery thread.
        final int cap = 65536;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        while ((read = stream.read(chunk)) != -1 && buffer.size() < cap) {
            buffer.write(chunk, 0, Math.min(read, cap - buffer.size()));
        }
        while (stream.read(chunk) != -1) {
            // drain the rest without keeping it
        }
        String all = buffer.toString(StandardCharsets.UTF_8).trim();
        return all.length() <= MAX_OUTPUT ? all : all.substring(all.length() - MAX_OUTPUT);
    }
}
