package com.wiki4ai.exception;

import java.util.List;

/**
 * WIKI4AI-234: a write was refused because its text carries a secret.
 *
 * <p>The message and the finding list name only the KIND and the POSITION of every
 * hit — never the value, not even a prefix of it. A rejection message that quoted the
 * matched token would move the secret from the request body into the error channel,
 * the logs, and every client that displays errors, which is the opposite of what this
 * story is for.
 *
 * <p>Mapped to 422 by {@code GlobalExceptionHandler}: the request was parsed and
 * understood, its content just breaks the no-secrets rule — the same reasoning as
 * {@link CommentContractException}.
 */
public class SecretsRejectedException extends RuntimeException {

    /** One finding: what kind of secret and where. Never the value. */
    public record Finding(String kind, String location) {
    }

    private final List<Finding> findings;

    public SecretsRejectedException(List<Finding> findings) {
        super(render(findings));
        this.findings = List.copyOf(findings);
    }

    public List<Finding> getFindings() {
        return findings;
    }

    /**
     * The whole message is kind + position. There is deliberately no overload that
     * takes the matched text.
     */
    private static String render(List<Finding> findings) {
        StringBuilder sb = new StringBuilder("Text obsahuje tajné hodnoty — zápis bol zamietnutý. Nález: ");
        for (Finding f : findings) {
            sb.append("[druh=").append(f.kind())
              .append(", umiestnenie=").append(f.location()).append("] ");
        }
        sb.append("— nepoužívajte hodnoty tajomstiev v textoch; odkážte na vault ID a hodnotu si ")
          .append("čitateľ nechaj získať z vaultu. Ak ide o falošný poplach (diskusia o formáte ")
          .append("tokena), opakujte request s allowSecretFindings=true — neplatí pre hodnoty z vaultu.");
        return sb.toString();
    }
}
