package com.wiki4ai.external.live;

import com.wiki4ai.external.ExternalSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * WIKI4AI-231 MR2: adapter configuration from the environment
 * (WIKI4AI_JIRA_TOKEN, WIKI4AI_GITHUB_TOKEN, base URLs likewise). Empty
 * defaults: unconfigured means no adapter — an explicit error, never a blank
 * credential. LiveAdapterSecretGuardTest fails the build if that changes.
 */
@Component
public class ExternalAdapterProperties {

    private final String jiraBaseUrl;
    private final String jiraToken;
    private final String jiraEmail;
    private final String githubBaseUrl;
    private final String githubToken;

    public ExternalAdapterProperties(
            @Value("${wiki4ai.external.jira.base-url:}") String jiraBaseUrl,
            @Value("${wiki4ai.external.jira.token:}") String jiraToken,
            @Value("${wiki4ai.external.jira.email:}") String jiraEmail,
            @Value("${wiki4ai.external.github.base-url:}") String githubBaseUrl,
            @Value("${wiki4ai.external.github.token:}") String githubToken) {
        this.jiraBaseUrl = jiraBaseUrl;
        this.jiraToken = jiraToken;
        this.jiraEmail = jiraEmail;
        this.githubBaseUrl = githubBaseUrl;
        this.githubToken = githubToken;
    }

    public String jiraBaseUrl() {
        return jiraBaseUrl;
    }

    public String jiraToken() {
        return jiraToken;
    }

    public String jiraEmail() {
        return jiraEmail;
    }

    public String githubBaseUrl() {
        return githubBaseUrl;
    }

    public String githubToken() {
        return githubToken;
    }

    /** A tracker is configured when its base URL and token are both present. */
    public boolean isConfigured(ExternalSource source) {
        return switch (source) {
            case JIRA -> present(jiraBaseUrl) && present(jiraToken);
            case GITHUB -> present(githubBaseUrl) && present(githubToken);
        };
    }

    public String baseUrl(ExternalSource source) {
        return source == ExternalSource.JIRA ? jiraBaseUrl : githubBaseUrl;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
