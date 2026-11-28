package com.wiki4ai.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * WIKI4AI-235, vrstva 1: snapshot kontraktu koordinačného API.
 *
 * <p>Súbor {@code docs/openapi/coordination-api.json} je zamrznutý tvar koordinačného
 * API (work items, inbox, heartbeat, events, changes/checkpoint, decisions, resources,
 * reservations, project actors). Test porovnáva vygenerovaný springdoc dokument
 * (presne tieto cesty + transitívne referencované schémy) so snapshotom.
 *
 * <p>Presná zhoda je zámer: D-85 hovorí, že sa iba pridáva — takže akýkoľvek rozdiel
 * (zmazaný endpoint, premenované pole, zmena schémy) je prienik do kontraktu a test
 * spadne. Pridanie novej operácie je aditívne a povolené, no snapshot sa musí
 * vedome aktualizovať:
 * {@code mvn -o test -Dtest=CoordinationContractSnapshotTest -Dcontract.update=true}.
 * Príkaz spusti z adresára {@code backend/}. Snapshot sa nemenie rukou.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoordinationContractSnapshotTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    /** Cesty, ktoré patria do koordinačnej sady (pozri kartu WIKI4AI-235). */
    private static final List<Pattern> COORDINATION_PATHS = List.of(
            Pattern.compile("^/api/v1/actors(/.*)?$"),
            Pattern.compile("^/api/v1/work-items(/.*)?$"),
            Pattern.compile("^/api/v1/resources(/.*)?$"),
            Pattern.compile("^/api/v1/reservations(/.*)?$"),
            // WIKI4AI-263: flat read komentára podľa globálneho id — agent drží
            // comment id z inboxu/supersededBy/decisionCommentId a nepozná work item;
            // parita REST = MCP (comment_get) = CLI (comment-get-by-id) = klient
            // (comment_get_by_id) je záväzná, preto cesta patrí do koordinačnej sady.
            Pattern.compile("^/api/v1/comments(/.*)?$"),
            // WIKI4AI-148: admin nahľad do auditu čítania trezora (tabela V50). Cesta je
            // zámerne MIMO /api/v1/vault/** — vault matcher (first-match-wins) púšťa
            // tokeny s vault-grantom a audit je dôkaz práve o tom, čo také tokeny čítali.
            // Parita REST = MCP (vault_read_audit) = CLI (vault-read-audit) = python
            // klient (vault_read_audit) = TS klient (vaultReadAudit) je záväzná (D-100),
            // preto flat rodina patrí do koordinačnej sady (vzor flat read z WIKI4AI-263).
            Pattern.compile("^/api/v1/vault-read-audit$"),
            Pattern.compile("^/api/v1/projects/\\{[^}]+}/(events|agent-brief|actors(/.*)?)$")
    );

    /** Jadro sady: snapshot nesmie byť nikdy prázdny ani polovičný. */
    private static final List<String> REQUIRED_OPERATIONS = List.of(
            "get /api/v1/actors/whoami",
            "post /api/v1/actors/{id}/heartbeat",
            "get /api/v1/actors/{id}/inbox",
            "post /api/v1/actors/{id}/inbox/mark-seen",
            "get /api/v1/work-items",
            "post /api/v1/work-items",
            "get /api/v1/work-items/{id}",
            "put /api/v1/work-items/{id}",
            "post /api/v1/work-items/{id}/claim",
            "post /api/v1/work-items/{id}/lease",
            "post /api/v1/work-items/{id}/release",
            "post /api/v1/work-items/{id}/comments",
            "get /api/v1/work-items/{id}/comments",
            // WIKI4AI-263: flat read — comment id je globálne, work item volajúci
            // nepozná; sada operácií tohto MR nesmie zmiznúť bez vedomého zásahu.
            "get /api/v1/comments/{id}",
            "post /api/v1/work-items/{id}/changes",
            "get /api/v1/work-items/{id}/changes",
            "get /api/v1/work-items/{id}/decisions",
            "get /api/v1/work-items/{id}/events",
            "get /api/v1/resources",
            "get /api/v1/resources/{key}",
            "post /api/v1/resources/{key}/reserve",
            "get /api/v1/resources/{key}/reservations",
            "post /api/v1/reservations/{id}/release"
    );

    private static Path snapshotPath() {
        // Surefire spúšťa testy z adresára modulu backend/ — koreň repozitára je o úroveň vyššie.
        Path repoRoot = Path.of("..");
        if (Files.isDirectory(repoRoot.resolve("docs"))) {
            return repoRoot.resolve("docs").resolve("openapi").resolve("coordination-api.json");
        }
        return Path.of("docs", "openapi", "coordination-api.json");
    }

    private JsonNode generatedDocument() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andReturn().getResponse().getContentAsString();
        JsonNode doc = mapper.readTree(body);

        ObjectNode out = mapper.createObjectNode();
        out.set("openapi", doc.path("openapi"));
        out.set("info", doc.path("info").path("version"));
        out.set("paths", filterPaths(doc.path("paths")));
        ObjectNode components = mapper.createObjectNode();
        components.set("schemas", referencedSchemas(doc, out.path("paths")));
        out.set("components", components);
        return canonical(out);
    }

    private ObjectNode filterPaths(JsonNode paths) {
        ObjectNode kept = mapper.createObjectNode();
        Iterator<String> names = paths.fieldNames();
        List<String> sorted = new ArrayList<>();
        while (names.hasNext()) {
            String p = names.next();
            if (COORDINATION_PATHS.stream().anyMatch(rx -> rx.matcher(p).matches())) {
                sorted.add(p);
            }
        }
        sorted.sort(String::compareTo);
        for (String p : sorted) {
            kept.set(p, canonical(paths.path(p)));
        }
        return kept;
    }

    /** Schémy, na ktoré sa odkazuje z filtrovaných ciest — transitívne uzatvorené. */
    private ObjectNode referencedSchemas(JsonNode doc, JsonNode filteredPaths) {
        JsonNode all = doc.path("components").path("schemas");
        Deque<String> queue = new ArrayDeque<>();
        List<String> refs = new ArrayList<>();
        collectRefs(filteredPaths, refs);
        for (String r : refs) {
            queue.add(r);
        }
        List<String> keptNames = new ArrayList<>();
        while (!queue.isEmpty()) {
            String name = queue.poll();
            if (keptNames.contains(name) || !all.has(name)) {
                continue;
            }
            keptNames.add(name);
            List<String> inner = new ArrayList<>();
            collectRefs(all.path(name), inner);
            for (String r : inner) {
                queue.add(r);
            }
        }
        keptNames.sort(String::compareTo);
        ObjectNode schemas = mapper.createObjectNode();
        for (String name : keptNames) {
            schemas.set(name, canonical(all.path(name)));
        }
        return schemas;
    }

    private void collectRefs(JsonNode node, List<String> into) {
        if (node.isObject()) {
            node.fields().forEachRemaining(e -> {
                if ("$ref".equals(e.getKey())) {
                    String ref = e.getValue().asText();
                    int idx = ref.lastIndexOf('/');
                    if (ref.startsWith("#/components/schemas/") && idx >= 0) {
                        into.add(ref.substring(idx + 1));
                    }
                } else {
                    collectRefs(e.getValue(), into);
                }
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectRefs(child, into));
        }
    }

    /** Rekurzívne zoradenie kľúčov — porovnanie nezávisí od poradia, v akom springdoc píše mapy. */
    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(e -> sorted.put(e.getKey(), canonical(e.getValue())));
            ObjectNode out = mapper.createObjectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            node.forEach(child -> arr.add(canonical(child)));
            return arr;
        }
        return node;
    }

    private String serialize(JsonNode node) throws Exception {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(node);
    }

    @Test
    void snapshot_zamrzuje_koordinacne_api() throws Exception {
        JsonNode generated = generatedDocument();
        Path path = snapshotPath();

        if (Boolean.getBoolean("contract.update")) {
            Files.createDirectories(path.getParent());
            Files.writeString(path, serialize(generated) + System.lineSeparator(), StandardCharsets.UTF_8);
            return;
        }

        assertThat(Files.exists(path))
                .as("snapshot %s chýba — vygeneruj ho: mvn -o test "
                        + "-Dtest=CoordinationContractSnapshotTest -Dcontract.update=true", path)
                .isTrue();
        String expected = Files.readString(path, StandardCharsets.UTF_8).trim();
        // Presná zhoda: zmazať/premenovať = prienik do kontraktu (D-85).
        // Pridať = aditívne, no snapshot sa musí vedome prehenerovať.
        assertThat(serialize(generated).trim())
                .as("koordinačné API sa líši od snapshotu %s — ak je zmena aditívna, "
                        + "preheneruj snapshot (mvn -o test -Dtest=CoordinationContractSnapshotTest "
                        + "-Dcontract.update=true); ak nie, D-85 ju zakazuje", path)
                .isEqualTo(expected);
    }

    @Test
    void snapshot_obsahuje_jadro_koordinacnych_operacii() throws Exception {
        JsonNode paths = generatedDocument().path("paths");
        List<String> operations = new ArrayList<>();
        paths.fields().forEachRemaining(pathEntry ->
                pathEntry.getValue().fieldNames().forEachRemaining(method ->
                        operations.add(method + " " + pathEntry.getKey())));
        assertThat(operations).containsAll(REQUIRED_OPERATIONS);
    }
}
