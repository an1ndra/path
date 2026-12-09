package com.anindra.path.gateway;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Random-hyperplane LSH over stored prompt embeddings.
 *
 * <p>Cosine similarity survives normalisation, and the sign of a vector's projection on a
 * random hyperplane is a one-bit locality-sensitive hash: similar vectors agree on a bit
 * with probability {@code 1 - angle/pi}. {@link #TABLES} independent tables of
 * {@link #BITS} bits each make a shared bucket likely for near-duplicates and rare for
 * unrelated prompts.
 *
 * <p>A lookup gathers those buckets and the caller re-ranks the candidates exactly, so a
 * returned similarity is the true cosine. Only the candidate set is approximate: the index
 * can miss a match, never invent one or misreport its score. For a cache that is the right
 * tradeoff, because a miss costs an upstream call, not correctness.
 *
 * <p>The index is a per-process accelerator. The database remains the source of truth and
 * the index is rebuilt from it periodically, so a replica that has not seen a new entry
 * simply misses until the next refresh.
 */
final class SemanticIndex {

    /** Tables trade memory and hash cost for recall; 4x8 gives ~90% recall at cosine 0.95. */
    private static final int TABLES = 4;
    private static final int BITS = 8;

    record Entry(long id, double[] vector, Instant expiresAt) {
    }

    private final double[][][] planes;
    private final List<Map<Integer, List<Long>>> buckets;
    private final Map<Long, Entry> entries = new HashMap<>();

    SemanticIndex(int dimensions, long seed) {
        SplittableRandom random = new SplittableRandom(seed);
        planes = new double[TABLES][BITS][dimensions];
        for (double[][] table : planes) {
            for (double[] plane : table) {
                for (int dimension = 0; dimension < dimensions; dimension++) {
                    plane[dimension] = random.nextGaussian();
                }
            }
        }
        buckets = new ArrayList<>(TABLES);
        for (int table = 0; table < TABLES; table++) {
            buckets.add(new HashMap<>());
        }
    }

    void put(long id, double[] vector, Instant expiresAt) {
        if (vector == null || vector.length != dimensions()) {
            return;
        }
        double[] normalized = normalize(vector);
        Entry entry = new Entry(id, normalized, expiresAt);
        Entry previous = entries.put(id, entry);
        if (previous != null) {
            removeFromBuckets(previous);
        }
        for (int table = 0; table < TABLES; table++) {
            buckets.get(table)
                    .computeIfAbsent(bucket(planes[table], normalized), key -> new ArrayList<>())
                    .add(id);
        }
    }

    /**
     * @return the entries sharing at least one hash bucket with the query, expired ones
     *         excluded, capped at {@code limit}
     */
    List<Entry> candidates(double[] query, int limit) {
        if (query == null || query.length != dimensions() || limit <= 0) {
            return List.of();
        }
        double[] normalized = normalize(query);
        Instant now = Instant.now();
        Map<Long, Entry> found = new LinkedHashMap<>();
        for (int table = 0; table < TABLES && found.size() < limit; table++) {
            List<Long> ids = buckets.get(table).get(bucket(planes[table], normalized));
            if (ids == null) {
                continue;
            }
            for (Long id : ids) {
                Entry entry = entries.get(id);
                if (entry == null || entry.expiresAt().isBefore(now)) {
                    continue;
                }
                found.putIfAbsent(id, entry);
                if (found.size() >= limit) {
                    break;
                }
            }
        }
        return new ArrayList<>(found.values());
    }

    int size() {
        return entries.size();
    }

    int dimensions() {
        return planes[0][0].length;
    }

    private static int bucket(double[][] table, double[] vector) {
        int key = 0;
        for (int bit = 0; bit < table.length; bit++) {
            double projection = 0;
            for (int dimension = 0; dimension < vector.length; dimension++) {
                projection += table[bit][dimension] * vector[dimension];
            }
            if (projection >= 0) {
                key |= 1 << bit;
            }
        }
        return key;
    }

    private void removeFromBuckets(Entry entry) {
        for (int table = 0; table < TABLES; table++) {
            List<Long> ids = buckets.get(table).get(bucket(planes[table], entry.vector()));
            if (ids != null) {
                ids.remove(entry.id());
            }
        }
    }

    static double[] normalize(double[] vector) {
        double norm = 0;
        for (double value : vector) {
            norm += value * value;
        }
        if (norm == 0) {
            return vector.clone();
        }
        double length = Math.sqrt(norm);
        double[] out = new double[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = vector[i] / length;
        }
        return out;
    }
}
