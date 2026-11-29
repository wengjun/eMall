package com.emall.search.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.emall.search.domain.SearchDocument;
import com.emall.search.domain.SearchPage;
import com.emall.search.domain.SearchQuery;
import com.emall.search.service.SearchIndexLifecycleService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.data.elasticsearch.DataElasticsearchTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.index.AliasAction;
import org.springframework.data.elasticsearch.core.index.AliasActionParameters;
import org.springframework.data.elasticsearch.core.index.AliasActions;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;

@DataElasticsearchTest(properties = {"emall.search.engine=elasticsearch",
        "emall.search.elasticsearch.index-prefix=scale-v", "emall.search.elasticsearch.read-alias=scale-read",
        "emall.search.elasticsearch.write-alias=scale-write", "emall.search.elasticsearch.pit-keep-alive=2m",
        "emall.search.elasticsearch.cursor-secret=archived-search-scale-test-cursor-secret",
        "spring.elasticsearch.socket-timeout=15m", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.enabled=false"})
@Import({ElasticsearchSearchRepository.class, ElasticsearchVersionedDocumentWriter.class, SearchCursorCodec.class,
        SearchIndexLifecycleService.class})
class ArchivedSearchScaleIT {
    private static final String BASE = "scale-vbase";
    private static final String NEXT = "scale-vnext";
    private static final String READ = "scale-read";
    private static final String WRITE = "scale-write";
    private static final String KEYWORD = "\u84dd\u7259";
    private static final String MATCH = KEYWORD + "\u8033\u673a";
    private static final String OTHER = "\u529e\u516c\u684c\u6905";
    private static final Instant TIME = Instant.parse("2026-07-15T08:00:00Z");
    private static final int HITS = 257;
    private static final int PAGE = 37;
    private static final long FIRST_ID = 900_000;

    @Autowired
    private ElasticsearchOperations operations;
    @Autowired
    private ElasticsearchClient client;
    @Autowired
    private ElasticsearchSearchRepository search;
    @Autowired
    private SearchIndexLifecycleService lifecycle;

    @Test
    void measuresSparseChineseRecallAndPreservesVersionsAcrossAliasChanges() throws Exception {
        var node = client.info();
        String cluster = System.getProperty("emall.search.drill.cluster", "");
        assertThat(cluster).matches("archived-search-[a-f0-9]{32}");
        assertThat(node.clusterName()).isEqualTo(cluster);
        assertThat(node.version().number()).isEqualTo("8.13.4");
        int count = Integer.getInteger("emall.search.it.document-count", 1_000_000);
        assertThat(count).isBetween(1_000, 10_000_000);
        assertThat(client.indices().analyze(a -> a.analyzer("ik_max_word").text(MATCH)).tokens())
                .anyMatch(t -> t.token().equals(KEYWORD));
        assertThat(client.indices().analyze(a -> a.analyzer("ik_smart").text(KEYWORD)).tokens())
                .extracting(t -> t.token()).containsExactly(KEYWORD);
        var baseline = operations.indexOps(IndexCoordinates.of(BASE));
        assertThat(lifecycle.prepare("base", 1, 0)).isOne();
        assertThat(baseline.alias(new AliasActions(new AliasAction.Add(
                AliasActionParameters.builder().withIndices(BASE).withAliases(READ).build()), new AliasAction.Add(
                        AliasActionParameters.builder().withIndices(BASE).withAliases(WRITE).withIsWriteIndex(true)
                                .build())))).isTrue();

        List<Long> expected = IntStream.range(0, HITS).mapToObj(i -> FIRST_ID + (long) i * (count - 1) / (HITS - 1))
                .toList();
        Set<Long> matches = Set.copyOf(expected);
        long hidden = FIRST_ID + count;
        long versioned = hidden + 1;
        for (int offset = 0; offset < count; offset += 2_000) {
            List<ElasticsearchSearchDocument> batch = new ArrayList<>();
            for (int i = offset; i < Math.min(offset + 2_000, count); i++) {
                long id = FIRST_ID + i;
                batch.add(ElasticsearchSearchDocument.from(document(id, matches.contains(id) ? MATCH : OTHER,
                        true, 1)));
            }
            operations.save(batch, IndexCoordinates.of(BASE));
        }
        assertThat(search.save(document(hidden, MATCH, false, 1)).saleable()).isFalse();
        SearchDocument current = document(versioned, OTHER, true, 20);
        SearchDocument stale = document(versioned, "obsolete", true, 10);
        assertDocument(search.save(current), current);
        assertDocument(search.save(stale), current);
        baseline.refresh();
        int total = count + 2;
        assertThat(lifecycle.verify("base", total)).isEqualTo(total);

        traverse(expected, new ArrayList<>(), () -> {
            search.save(document(hidden, MATCH, true, 2));
            baseline.refresh();
        });
        // A new PIT must see the change that the first traversal correctly excluded.
        List<Long> withHidden = new ArrayList<>(expected);
        withHidden.add(hidden);
        traverse(withHidden, new ArrayList<>(), () -> {});
        search.save(document(hidden, MATCH, false, 3));
        baseline.refresh();

        List<Long> timings = new ArrayList<>();
        for (int i = 0; i < 23; i++) {
            traverse(expected, i < 3 ? new ArrayList<>() : timings, () -> {});
        }
        Collections.sort(timings);
        System.out.printf(Locale.ROOT, "SEARCH_DRILL documents=%d recall=%d/%d pageSamples=%d p95Ms=%.3f p99Ms=%.3f%n",
                total, HITS, HITS, timings.size(), percentileMs(timings, .95), percentileMs(timings, .99));

        assertThat(lifecycle.prepare("next", 1, 0)).isOne();
        assertThat(lifecycle.reindex("next", 100_000)).isEqualTo(total);
        for (String version : List.of("next", "base")) {
            assertThat(lifecycle.activate(version, total)).isEqualTo(total);
            String index = version.equals("next") ? NEXT : BASE;
            assertThat(baseline.getAliases(READ)).containsOnlyKeys(index);
            assertThat(baseline.getAliases(WRITE)).containsOnlyKeys(index);
            assertDocument(search.save(stale), current);
            assertDocument(search.save(document(versioned, "duplicate", true, 20)), current);
            assertDocument(search.findBySkuId(versioned).orElseThrow(), current);
            traverse(expected, new ArrayList<>(), () -> {});
        }
        assertThat(baseline.alias(new AliasActions(new AliasAction.Remove(
                AliasActionParameters.builder().withIndices(BASE).withAliases(WRITE).build())))).isTrue();
        assertThatThrownBy(() -> search.save(document(versioned + 1, OTHER, true, 1)))
                .isInstanceOf(RuntimeException.class);
        assertThat(client.indices().exists(e -> e.index(WRITE)).value()).isFalse();
        assertThat(lifecycle.verify("base", total)).isEqualTo(total);
    }

    private void assertDocument(SearchDocument actual, SearchDocument expected) {
        assertThat(actual).usingRecursiveComparison().withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(expected);
    }

    private void traverse(List<Long> expected, List<Long> timings, Runnable afterFirstPage) {
        String cursor = null;
        List<Long> received = new ArrayList<>();
        do {
            long start = System.nanoTime();
            SearchPage page = search.searchPage(new SearchQuery(KEYWORD, PAGE, cursor));
            timings.add(System.nanoTime() - start);
            assertThat(page.total()).isEqualTo(expected.size());
            assertThat(page.documents()).isNotEmpty();
            assertThat(received.size() + page.documents().size()).isLessThanOrEqualTo(expected.size());
            if (cursor == null) {
                afterFirstPage.run();
            }
            received.addAll(page.documents().stream().map(SearchDocument::skuId).toList());
            cursor = page.nextCursor();
        } while (cursor != null);
        assertThat(received).containsExactlyElementsOf(expected);
    }

    private SearchDocument document(long id, String title, boolean saleable, long version) {
        return new SearchDocument(id, title, "catalog", BigDecimal.TEN, Set.of(), saleable, version, TIME);
    }

    private double percentileMs(List<Long> samples, double fraction) {
        return samples.get((int) Math.ceil(fraction * samples.size()) - 1) / 1_000_000.0;
    }
}
