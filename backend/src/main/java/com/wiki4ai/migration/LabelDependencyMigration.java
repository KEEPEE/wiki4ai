package com.wiki4ai.migration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * WIKI4AI-236 (Flyway V40): the label convention of WIKI4AI-244 translated into
 * the native data of 236 — an idempotent script with a dry-run listing.
 *
 * <p>The card: „pri nasadení sa existujúce štítky automaticky prevedú na natívne
 * údaje: {@code after:<externalRef>} → {@code dependsOn}, {@code after:campaign:<c>}
 * → závislosť kampane, {@code campaign:<c>} → členstvo v kampani, {@code bug} →
 * druh úlohy. Je to idempotentný skript s dry-run výpisom. Štítky po migrácii
 * ostanú len pre spätnú kompatibilitu.“
 * <ul>
 *   <li>{@code after:<ref>} → a row in {@code work_item_dependencies}; {@code <ref>}
 *       resolves like the 244 scan does (numeric id, else unique external_ref). An
 *       unresolvable ref gets no edge — inventing a target would gate on nothing.</li>
 *   <li>{@code after:campaign:<c>} → a row in {@code campaign_dependencies}: the
 *       item's own campaign waits for campaign {@code c}. An item with no campaign
 *       membership has no native shape for the wish; its label stays and the scan
 *       keeps honouring it.</li>
 *   <li>{@code campaign:<c>} → a row in {@code campaign_items}; the campaign is
 *       created when missing — membership labels are its authoritative list.</li>
 *   <li>{@code bug} → deliberately NOT rewritten: no native task-type column exists
 *       (the native bug marker of 237 is the {@code kind:bug} label), and rewriting
 *       labels would change what {@code queue_next} selects, which the card's
 *       acceptance forbids. Bare {@code bug} labels are only reported in the listing;
 *       the clause is escalated to the director in the MR.</li>
 * </ul>
 *
 * <p>Why Java/JDBC and not SQL: the translation must parse a TEXT label list,
 * resolve a ref, refuse an edge that would close a cycle, and be re-runnable —
 * in SQL that is recursive CTEs whose portability V34 itself refused, and D-106
 * runs migrations on real Postgres while tests build the schema from entities on
 * H2. These plain INSERT/SELECT statements run identically on both, and the cycle
 * guard is the same BFS {@code WorkItemDependencyService} uses, so the migration
 * cannot create an edge the service would refuse.
 *
 * <p>Idempotency and D-85: every insert is guarded by an existence check, so a
 * second run adds nothing; no label is read back rewritten or removed, so
 * {@code GET /work-items/{id}} answers byte-identically after this migration.
 * A label cycle is not mechanically converted — the closing edge is skipped and
 * named in the report, the native graph stays acyclic (startup can never be
 * blocked by a created cycle), the labels remain so the scan still refuses the
 * pair, and the service's 409 {@code DEPENDENCY_CYCLE} guard is untouched.
 * A translated edge blocks ready/claim exactly when the target is neither done
 * nor cancelled — the satisfaction vocabulary of V34 — so {@code DEPENDENCY_BLOCKED}
 * agrees with what the label showed.
 */
public final class LabelDependencyMigration {

    /** Dependency label of 244 — {@code after:<itemId or externalRef>}. */
    public static final String AFTER_PREFIX = "after:";
    /** Campaign-dependency label — {@code after:campaign:<name>}. */
    public static final String AFTER_CAMPAIGN_PREFIX = "after:campaign:";
    /** Campaign-membership label — {@code campaign:<name>}. */
    public static final String CAMPAIGN_PREFIX = "campaign:";
    /** Bare bug label of the director's convention (reported, never rewritten). */
    public static final String BUG_LABEL = "bug";

    /**
     * What the run did — in dry-run mode what it would do. Every {@code plan}
     * line is one human-readable decision; that list IS the dry-run listing the
     * card asks for, and the Flyway migration logs it at INFO. Counters mean
     * "created, or in dry-run would be created".
     */
    public record Report(List<String> plan, int itemEdgesCreated, int membershipsCreated,
                         int campaignEdgesCreated, int campaignsCreated, int skippedExisting,
                         int skippedCycle, int skippedUnresolved, int skippedSelf,
                         int skippedNoMembership, int bareBugLabelsSeen) {
    }

    /** One work item as far as this migration cares: identity and labels. */
    private record Item(long id, List<String> labels, String externalRef) {
    }

    private final Connection conn;
    private final boolean dryRun;

    private final List<String> plan = new ArrayList<>();
    private final Map<Long, Item> itemsById = new LinkedHashMap<>();
    private final Map<String, Long> itemsByExternalRef = new HashMap<>();
    /** name → id; in dry-run a missing campaign gets a negative virtual id. */
    private final Map<String, Long> campaignIdsByName = new LinkedHashMap<>();

    private final Set<String> itemEdgeKeys = new HashSet<>();
    private final Map<Long, Set<Long>> itemAdjacency = new HashMap<>();
    private final Set<String> campaignEdgeKeys = new HashSet<>();
    private final Map<Long, Set<Long>> campaignAdjacency = new HashMap<>();
    /** Sorted so a re-run plans in the same order as the first run did. */
    private final Map<Long, Set<Long>> membershipsByItem = new HashMap<>();

    private int itemEdgesCreated;
    private int membershipsCreated;
    private int campaignEdgesCreated;
    private int campaignsCreated;
    private int skippedExisting;
    private int skippedCycle;
    private int skippedUnresolved;
    private int skippedSelf;
    private int skippedNoMembership;
    private int bareBugLabelsSeen;
    private long virtualCampaignSeq;

    public LabelDependencyMigration(Connection conn, boolean dryRun) {
        this.conn = conn;
        this.dryRun = dryRun;
    }

    /**
     * Run the translation. Re-running over an already-migrated database yields
     * an empty action plan and zero counters — the idempotency contract. Items
     * are visited by id so the same database always yields the same plan.
     */
    public Report run() throws SQLException {
        loadItems();
        loadCampaigns();
        loadMemberships();
        loadItemEdges();
        loadCampaignEdges();

        // Memberships first: they define the campaigns pass 3 hangs its
        // dependencies on.
        translateMemberships();
        translateItemDependencies();
        translateCampaignDependencies();

        return new Report(List.copyOf(plan), itemEdgesCreated, membershipsCreated,
                campaignEdgesCreated, campaignsCreated, skippedExisting, skippedCycle,
                skippedUnresolved, skippedSelf, skippedNoMembership, bareBugLabelsSeen);
    }

    // ── Loading the current state (plain JDBC: identical on H2 and Postgres) ──

    private void loadItems() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, labels, external_ref FROM work_items ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Item item = new Item(rs.getLong("id"),
                        decodeLabels(rs.getString("labels")),
                        rs.getString("external_ref"));
                itemsById.put(item.id(), item);
                if (item.externalRef() != null && !item.externalRef().isBlank()) {
                    itemsByExternalRef.putIfAbsent(item.externalRef(), item.id());
                }
            }
        }
    }

    private void loadCampaigns() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name FROM campaigns ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                campaignIdsByName.put(rs.getString("name"), rs.getLong("id"));
            }
        }
    }

    private void loadMemberships() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT campaign_id, work_item_id FROM campaign_items ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                membershipsByItem
                        .computeIfAbsent(rs.getLong("work_item_id"), k -> new java.util.TreeSet<>())
                        .add(rs.getLong("campaign_id"));
            }
        }
    }

    private void loadItemEdges() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT work_item_id, depends_on_item_id FROM work_item_dependencies ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rememberItemEdge(rs.getLong("work_item_id"), rs.getLong("depends_on_item_id"));
            }
        }
    }

    private void loadCampaignEdges() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT campaign_id, depends_on_campaign_id FROM campaign_dependencies ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rememberCampaignEdge(rs.getLong("campaign_id"), rs.getLong("depends_on_campaign_id"));
            }
        }
    }

    /** The same decoding WorkItemQueueService uses — one source of the split rule. */
    private static List<String> decodeLabels(String labels) {
        if (labels == null || labels.isBlank()) {
            return List.of();
        }
        return Arrays.stream(labels.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    // ── Pass 1: campaign:<c> → membership (campaign created when missing) ────

    private void translateMemberships() throws SQLException {
        for (Item item : itemsById.values()) {
            for (String label : item.labels()) {
                if (!label.startsWith(CAMPAIGN_PREFIX)) {
                    continue;
                }
                String name = label.substring(CAMPAIGN_PREFIX.length()).trim();
                if (name.isEmpty()) {
                    continue;
                }
                long campaignId = findOrCreateCampaign(name);
                if (membershipsByItem.getOrDefault(item.id(), Set.of()).contains(campaignId)) {
                    skippedExisting++;
                    continue;
                }
                insertMembership(campaignId, item.id());
                plan.add("membership: item " + item.id() + " joins campaign '" + name + "'");
                membershipsByItem.computeIfAbsent(item.id(), k -> new java.util.TreeSet<>())
                        .add(campaignId);
                membershipsCreated++;
            }
        }
    }

    // ── Pass 2: after:<ref> → work_item_dependencies ─────────────────────────

    private void translateItemDependencies() throws SQLException {
        for (Item item : itemsById.values()) {
            for (String label : item.labels()) {
                if (label.startsWith(AFTER_CAMPAIGN_PREFIX)) {
                    continue; // pass 3 handles the campaign shape
                }
                if (!label.startsWith(AFTER_PREFIX)) {
                    if (BUG_LABEL.equals(label)) {
                        bareBugLabelsSeen++;
                        plan.add("report: item " + item.id() + " carries a bare '" + BUG_LABEL
                                + "' label; no native task-type column exists — left to the"
                                + " director (see the class javadoc)");
                    }
                    continue;
                }
                String ref = label.substring(AFTER_PREFIX.length()).trim();
                if (ref.isEmpty()) {
                    continue; // the 244 scan skips an empty ref too — same reading
                }
                Long targetId = resolveRef(ref);
                if (targetId == null) {
                    skippedUnresolved++;
                    plan.add("skip: item " + item.id() + " after:" + ref
                            + " resolves to no item — no edge, the label stays the gate");
                    continue;
                }
                if (targetId == item.id()) {
                    skippedSelf++;
                    plan.add("skip: item " + item.id() + " after: itself — refused, as the"
                            + " service would refuse it");
                    continue;
                }
                if (itemEdgeKeys.contains(pairKey(item.id(), targetId))) {
                    skippedExisting++;
                    continue;
                }
                if (reaches(itemAdjacency, targetId, item.id())) {
                    skippedCycle++;
                    plan.add("cycle: item " + item.id() + " after:" + ref
                            + " would close a native cycle — edge NOT created;"
                            + " the label keeps refusing the pair exactly as before");
                    continue;
                }
                insertItemEdge(item.id(), targetId);
                plan.add("edge: item " + item.id() + " dependsOn " + targetId
                        + " (from after:" + ref + ")");
                rememberItemEdge(item.id(), targetId);
                itemEdgesCreated++;
            }
        }
    }

    // ── Pass 3: after:campaign:<c> → campaign_dependencies ───────────────────

    private void translateCampaignDependencies() throws SQLException {
        for (Item item : itemsById.values()) {
            for (String label : item.labels()) {
                if (!label.startsWith(AFTER_CAMPAIGN_PREFIX)) {
                    continue;
                }
                String name = label.substring(AFTER_CAMPAIGN_PREFIX.length()).trim();
                if (name.isEmpty()) {
                    continue;
                }
                Set<Long> ownCampaigns = membershipsByItem.getOrDefault(item.id(), Set.of());
                if (ownCampaigns.isEmpty()) {
                    skippedNoMembership++;
                    plan.add("skip: item " + item.id() + " after:campaign:" + name
                            + " but belongs to no campaign — no native shape for the wish;"
                            + " the label stays and the scan keeps honouring it");
                    continue;
                }
                long targetCampaignId = findOrCreateCampaign(name);
                for (long ownCampaignId : ownCampaigns) {
                    String ownName = campaignName(ownCampaignId);
                    if (ownCampaignId == targetCampaignId) {
                        skippedSelf++;
                        plan.add("skip: campaign '" + ownName + "' after:campaign:" + name
                                + " — a campaign cannot wait for itself");
                        continue;
                    }
                    if (campaignEdgeKeys.contains(pairKey(ownCampaignId, targetCampaignId))) {
                        skippedExisting++;
                        continue;
                    }
                    if (reaches(campaignAdjacency, targetCampaignId, ownCampaignId)) {
                        skippedCycle++;
                        plan.add("cycle: campaign '" + ownName + "' after:campaign:" + name
                                + " would close a campaign cycle — edge NOT created");
                        continue;
                    }
                    insertCampaignEdge(ownCampaignId, targetCampaignId);
                    plan.add("campaign edge: '" + ownName + "' dependsOn '" + name
                            + "' (from after:campaign: on item " + item.id() + ")");
                    rememberCampaignEdge(ownCampaignId, targetCampaignId);
                    campaignEdgesCreated++;
                }
            }
        }
    }

    /** Numeric ref is an item id, anything else the unique external_ref (the 244 rule). */
    private Long resolveRef(String ref) {
        try {
            Long id = Long.parseLong(ref);
            return itemsById.containsKey(id) ? id : null;
        } catch (NumberFormatException notAnId) {
            return itemsByExternalRef.get(ref);
        }
    }

    /** True when {@code from} already reaches {@code target} — the service's own BFS. */
    private static boolean reaches(Map<Long, Set<Long>> adjacency, Long from, Long target) {
        Set<Long> seen = new HashSet<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(from);
        while (!stack.isEmpty()) {
            Long node = stack.pop();
            if (node.equals(target)) {
                return true;
            }
            if (!seen.add(node)) {
                continue;
            }
            for (Long next : adjacency.getOrDefault(node, Set.of())) {
                stack.push(next);
            }
        }
        return false;
    }

    // ── Writes (portable INSERTs; created_at explicit: H2 has no DB default) ──

    private long findOrCreateCampaign(String name) throws SQLException {
        Long existing = campaignIdsByName.get(name);
        if (existing != null) {
            return existing;
        }
        if (dryRun) {
            long virtual = --virtualCampaignSeq;
            campaignIdsByName.put(name, virtual);
            plan.add("campaign: '" + name + "' does not exist — would be created");
            campaignsCreated++;
            return virtual;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO campaigns (name, created_at) VALUES (?, ?)")) {
            ps.setString(1, name);
            ps.setTimestamp(2, java.sql.Timestamp.valueOf(LocalDateTime.now()));
            ps.executeUpdate();
        }
        campaignsCreated++;
        plan.add("campaign: '" + name + "' created (from campaign:/after:campaign: labels)");
        return campaignIdOf(name);
    }

    private long campaignIdOf(String name) throws SQLException {
        // name is UNIQUE (V34 mirrors the entity constraint) — one row, no race.
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM campaigns WHERE name = ?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("campaign '" + name + "' vanished mid-migration");
                }
                long id = rs.getLong("id");
                campaignIdsByName.put(name, id);
                return id;
            }
        }
    }

    private void insertMembership(long campaignId, long itemId) throws SQLException {
        if (dryRun || campaignId < 0) {
            return; // virtual campaign: plan line only
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO campaign_items (campaign_id, work_item_id, created_at) VALUES (?, ?, ?)")) {
            ps.setLong(1, campaignId);
            ps.setLong(2, itemId);
            ps.setTimestamp(3, java.sql.Timestamp.valueOf(LocalDateTime.now()));
            ps.executeUpdate();
        }
    }

    private void insertItemEdge(long workItemId, long dependsOnItemId) throws SQLException {
        if (dryRun) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO work_item_dependencies (work_item_id, depends_on_item_id, created_at)"
                        + " VALUES (?, ?, ?)")) {
            ps.setLong(1, workItemId);
            ps.setLong(2, dependsOnItemId);
            ps.setTimestamp(3, java.sql.Timestamp.valueOf(LocalDateTime.now()));
            ps.executeUpdate();
        }
    }

    private void insertCampaignEdge(long campaignId, long dependsOnCampaignId) throws SQLException {
        if (dryRun || campaignId < 0 || dependsOnCampaignId < 0) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO campaign_dependencies (campaign_id, depends_on_campaign_id, created_at)"
                        + " VALUES (?, ?, ?)")) {
            ps.setLong(1, campaignId);
            ps.setLong(2, dependsOnCampaignId);
            ps.setTimestamp(3, java.sql.Timestamp.valueOf(LocalDateTime.now()));
            ps.executeUpdate();
        }
    }

    private String campaignName(long campaignId) {
        for (Map.Entry<String, Long> e : campaignIdsByName.entrySet()) {
            if (e.getValue() == campaignId) {
                return e.getKey();
            }
        }
        return "#" + campaignId;
    }

    private void rememberItemEdge(long from, long to) {
        itemEdgeKeys.add(pairKey(from, to));
        itemAdjacency.computeIfAbsent(from, k -> new HashSet<>()).add(to);
    }

    private void rememberCampaignEdge(long from, long to) {
        campaignEdgeKeys.add(pairKey(from, to));
        campaignAdjacency.computeIfAbsent(from, k -> new HashSet<>()).add(to);
    }

    /** Collision-free identity of an ordered pair — a string, never a packed long. */
    private static String pairKey(long a, long b) {
        return a + ":" + b;
    }
}
