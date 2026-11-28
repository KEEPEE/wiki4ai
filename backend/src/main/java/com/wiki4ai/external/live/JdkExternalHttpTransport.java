package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * WIKI4AI-231 MR2: the only JDK HTTP client of the slice. No host, scheme or
 * credential here — the URL arrives from configuration; failure messages name
 * the status code, never a header, so no token reaches a log or an error body.
 */
@Component
public class JdkExternalHttpTransport implements ExternalHttpTransport {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public String get(String url, Map<String, String> headers) {
        return execute(url, headers, HttpRequest.Builder::GET);
    }

    @Override
    public String post(String url, Map<String, String> headers, String jsonBody) {
        return execute(url, headers,
                builder -> builder.POST(HttpRequest.BodyPublishers.ofString(
                        jsonBody == null ? "" : jsonBody)));
    }

    @Override
    public String put(String url, Map<String, String> headers, String jsonBody) {
        return execute(url, headers,
                builder -> builder.PUT(HttpRequest.BodyPublishers.ofString(
                        jsonBody == null ? "" : jsonBody)));
    }

    /** One send path for every verb: same timeouts, same 404/2xx/other contract. */
    private String execute(String url, Map<String, String> headers,
                           java.util.function.UnaryOperator<HttpRequest.Builder> verb) {
        HttpRequest.Builder builder = verb.apply(HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT));
        headers.forEach(builder::header);
        try {
            HttpResponse<String> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() / 100 != 2) {
                throw new ExternalAdapterException(
                        "the tracker answered HTTP " + response.statusCode());
            }
            return response.body();
        } catch (IOException e) {
            throw new ExternalAdapterException(
                    "the tracker could not be reached: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExternalAdapterException("the tracker request was interrupted");
        }
    }
}
