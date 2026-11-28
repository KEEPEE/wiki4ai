package com.wiki4ai.compat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * D-87/1 (<code>api_compat</code>): dumps the OpenAPI surface of <b>this build</b> so
 * the compatibility gate can diff it against <code>ci/compat/openapi.json</code>.
 *
 * <p>This is not an assertion test and it deliberately asserts almost nothing. The
 * assertion that matters lives in <code>ci/compat/check_compat.py</code>, because a
 * removed endpoint is only visible when the whole surface is compared against a
 * snapshot — a per-endpoint test can never notice an endpoint that is gone, which is
 * exactly the failure mode D-85/3 is about.
 *
 * <p>It runs through MockMvc rather than a live server, so it needs no port, no
 * database beyond the test profile's H2, and produces the same document the running
 * app serves. springdoc is already a compile dependency (pom.xml:92-96) and
 * {@code OpenApiConfig} already configures it, so nothing new is added to the
 * production surface by this test.
 *
 * <p>Output path comes from <code>-Dcompat.out=...</code> so CI can place the file
 * where the artifact spec expects it.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class OpenApiSurfaceTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void dumpOpenApiSurface() throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .as("springdoc must serve /v3/api-docs, otherwise the gate compares an empty surface")
                .contains("\"openapi\"")
                .contains("\"paths\"");

        Path out = Path.of(System.getProperty("compat.out", "target/openapi.json")).toAbsolutePath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, body);
        System.out.println("api_compat: openapi.json -> " + out + " (" + body.length() + " B)");
    }
}
