package com.anindra.path.gateway;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;

class SemanticIndexTest {

    private static final int DIMENSIONS = 64;

    private static double[] random(SplittableRandom random) {
        double[] vector = new double[DIMENSIONS];
        for (int i = 0; i < DIMENSIONS; i++) {
            vector[i] = random.nextGaussian();
        }
        return vector;
    }

    @Test
    void anIndexedVectorIsAlwaysItsOwnCandidate() {
        SplittableRandom random = new SplittableRandom(42);
        SemanticIndex index = new SemanticIndex(DIMENSIONS, 7);
        for (long id = 0; id < 200; id++) {
            double[] vector = random(random);
            index.put(id, vector, Instant.now().plusSeconds(60));
            long indexed = id;
            assertThat(index.candidates(vector, 200))
                    .anySatisfy(candidate -> assertThat(candidate.id()).isEqualTo(indexed));
        }
        assertThat(index.size()).isEqualTo(200);
    }

    @Test
    void nearDuplicatesAreUsuallyFoundWhileUnrelatedVectorsArePruned() {
        SplittableRandom random = new SplittableRandom(7);
        SemanticIndex index = new SemanticIndex(DIMENSIONS, 11);
        double[][] bases = new double[100][];
        for (long id = 0; id < 100; id++) {
            bases[(int) id] = random(random);
            index.put(id, bases[(int) id], Instant.now().plusSeconds(60));
        }

        int found = 0;
        for (int id = 0; id < 100; id++) {
            // Cosine ~0.95: the same prompt with a little noise.
            double[] query = new double[DIMENSIONS];
            for (int d = 0; d < DIMENSIONS; d++) {
                query[d] = bases[id][d] + 0.32 * random.nextGaussian();
            }
            List<SemanticIndex.Entry> candidates = index.candidates(query, 200);
            assertThat(candidates.size()).isLessThan(50); // pruned, not a full scan
            int expected = id;
            if (candidates.stream().anyMatch(candidate -> candidate.id() == expected)) {
                found++;
            }
        }
        assertThat(found).isGreaterThan(75);
    }

    @Test
    void expiredEntriesAreNotReturned() {
        SemanticIndex index = new SemanticIndex(DIMENSIONS, 3);
        double[] vector = random(new SplittableRandom(1));
        index.put(1L, vector, Instant.now().minusSeconds(1));
        index.put(2L, vector, Instant.now().plusSeconds(60));

        assertThat(index.candidates(vector, 10))
                .extracting(SemanticIndex.Entry::id)
                .containsExactly(2L);
    }
}
