package com.anindra.path.gateway;

import com.anindra.path.config.GatewayProperties;
import com.anindra.path.domain.ResponseCacheEntry;
import com.anindra.path.repo.ResponseCacheEntryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SemanticCacheServiceTest {

    private final ResponseCacheEntryRepository entries = mock(ResponseCacheEntryRepository.class);
    private final EmbeddingsService embeddings = mock(EmbeddingsService.class);
    private final SemanticCacheService service =
            new SemanticCacheService(entries, embeddings, new GatewayProperties(), new ObjectMapper());

    private ResponseCacheEntry row(long id, double[] embedding) {
        ResponseCacheEntry row = new ResponseCacheEntry();
        row.setId(id);
        row.setEmbedding(service.encode(embedding));
        row.setExpiresAt(Instant.now().plusSeconds(60));
        return row;
    }

    @Test
    void aNearDuplicateIsFoundThroughTheIndexAndTheSnapshotIsReused() {
        when(entries.findByClientKeyIdAndPublicModelIdAndEmbeddingIsNotNull(
                eq(7L), eq("m"), any(Pageable.class)))
                .thenReturn(List.of(row(1L, new double[]{1, 0, 0, 0})));

        double[] query = {0.98, 0.2, 0, 0};
        Optional<SemanticCacheService.Hit> hit = service.lookup(7L, "m", query, 0.9);

        assertThat(hit).isPresent();
        assertThat(hit.orElseThrow().entry().getId()).isEqualTo(1L);
        assertThat(hit.orElseThrow().similarity()).isGreaterThan(0.9);

        // Second lookup inside the index TTL answers from the snapshot, not the database.
        service.lookup(7L, "m", query, 0.9);
        verify(entries, times(1))
                .findByClientKeyIdAndPublicModelIdAndEmbeddingIsNotNull(any(), any(), any());
    }

    @Test
    void aDissimilarPromptMisses() {
        when(entries.findByClientKeyIdAndPublicModelIdAndEmbeddingIsNotNull(
                eq(8L), eq("m"), any(Pageable.class)))
                .thenReturn(List.of(row(1L, new double[]{1, 0, 0, 0})));

        assertThat(service.lookup(8L, "m", new double[]{0, 1, 0, 0}, 0.9)).isEmpty();
    }

    @Test
    void forgetRebuildsTheIndexSoAnEntryStoredAfterTheLookupIsVisible() {
        when(entries.findByClientKeyIdAndPublicModelIdAndEmbeddingIsNotNull(
                eq(9L), eq("m"), any(Pageable.class)))
                .thenReturn(List.of());
        double[] query = {0.98, 0.2, 0, 0};
        assertThat(service.lookup(9L, "m", query, 0.9)).isEmpty(); // caches an empty snapshot

        // The row lands while the snapshot is still inside its TTL.
        when(entries.findByClientKeyIdAndPublicModelIdAndEmbeddingIsNotNull(
                eq(9L), eq("m"), any(Pageable.class)))
                .thenReturn(List.of(row(2L, new double[]{1, 0, 0, 0})));
        assertThat(service.lookup(9L, "m", query, 0.9)).isEmpty();

        service.forget(9L, "m");
        assertThat(service.lookup(9L, "m", query, 0.9)).isPresent();
    }
}
