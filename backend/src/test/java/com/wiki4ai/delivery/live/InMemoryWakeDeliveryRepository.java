package com.wiki4ai.delivery.live;

import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.WakeDeliveryRepository;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * WIKI4AI-225 MR2: an in-memory stand-in for {@code wake_deliveries} used by
 * the adapter unit tests, so the live adapters can be proven without a Spring
 * context. It keeps the two properties the real table enforces and the ledger
 * depends on: an id is assigned once, and the idempotency key is unique —
 * a second save under one key throws like the unique index (V45) does.
 */
final class InMemoryWakeDeliveryRepository implements WakeDeliveryRepository {

    private final Map<Long, WakeDelivery> rows = new LinkedHashMap<>();
    private long nextId = 1;

    @Override
    public WakeDelivery save(WakeDelivery entity) {
        if (entity.getIdempotencyKey() != null && findByIdempotencyKey(entity.getIdempotencyKey())
                .map(existing -> !existing.getId().equals(entity.getId())).orElse(false)) {
            throw new org.springframework.dao.DataIntegrityViolationException(
                    "duplicate key value violates unique constraint uq_wake_deliveries_idempotency_key");
        }
        Long id = entity.getId() == null ? nextId++ : entity.getId();
        LocalDateTime createdAt = entity.getCreatedAt() == null
                ? LocalDateTime.now() : entity.getCreatedAt();
        WakeDelivery stored = rebuild(entity, id, createdAt);
        rows.put(id, stored);
        return stored;
    }

    private static WakeDelivery rebuild(WakeDelivery row, Long id, LocalDateTime createdAt) {
        return WakeDelivery.builder()
                .id(id).actorId(row.getActorId()).adapterType(row.getAdapterType())
                .outcome(row.getOutcome()).entryCount(row.getEntryCount())
                .streams(row.getStreams()).detail(row.getDetail())
                .idempotencyKey(row.getIdempotencyKey()).messageSha256(row.getMessageSha256())
                .createdAt(createdAt).build();
    }

    @Override
    public Optional<WakeDelivery> findByIdempotencyKey(String idempotencyKey) {
        return rows.values().stream()
                .filter(row -> idempotencyKey.equals(row.getIdempotencyKey())).findFirst();
    }

    @Override
    public List<WakeDelivery> findTop1ByActorIdAndMessageSha256AndOutcomeInOrderByCreatedAtDesc(
            Long actorId, String messageSha256, List<String> outcomes) {
        return rows.values().stream()
                .filter(row -> row.getActorId().equals(actorId)
                        && messageSha256.equals(row.getMessageSha256())
                        && outcomes.contains(row.getOutcome()))
                .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                .limit(1).toList();
    }

    @Override
    public List<WakeDelivery> findTop1ByActorIdAndOutcomeInOrderByCreatedAtDesc(
            Long actorId, List<String> outcomes) {
        return List.of();
    }

    @Override
    public org.springframework.data.domain.Page<WakeDelivery> findByActorIdOrderByIdDesc(
            Long actorId, Pageable pageable) {
        throw new UnsupportedOperationException("not needed by these tests");
    }

    @Override
    public List<WakeDelivery> findByActorIdAndCreatedAtAfterOrderByIdAsc(
            Long actorId, LocalDateTime since) {
        return List.of();
    }

    List<WakeDelivery> all() {
        return new ArrayList<>(rows.values());
    }

    @Override
    public long count() {
        return rows.size();
    }

    @Override
    public void deleteById(Long id) {
        rows.remove(id);
    }

    @Override
    public void delete(WakeDelivery entity) {
        rows.remove(entity.getId());
    }

    @Override
    public void deleteAllById(Iterable<? extends Long> ids) {
        ids.forEach(rows::remove);
    }

    @Override
    public void deleteAll(Iterable<? extends WakeDelivery> entities) {
        entities.forEach(e -> rows.remove(e.getId()));
    }

    @Override
    public void deleteAll() {
        rows.clear();
    }

    @Override
    public List<WakeDelivery> findAll() {
        return new ArrayList<>(rows.values());
    }

    @Override
    public Optional<WakeDelivery> findById(Long id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public boolean existsById(Long id) {
        return rows.containsKey(id);
    }

    @Override
    public Iterable<WakeDelivery> findAllById(Iterable<Long> ids) {
        List<WakeDelivery> found = new ArrayList<>();
        ids.forEach(id -> findById(id).ifPresent(found::add));
        return found;
    }

    @Override
    public <S extends WakeDelivery> List<S> saveAll(Iterable<S> entities) {
        List<S> saved = new ArrayList<>();
        for (S entity : entities) {
            save(entity);
            saved.add(entity);
        }
        return saved;
    }
}
