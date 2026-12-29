package com.example.aiops.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.example.aiops.config.properties.ElasticsearchProperties;
import com.example.aiops.config.properties.KnowledgeProperties;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ElasticsearchKnowledgeIndexSearchTest {
    private static final String BASE = "http://es.test:9200";
    private static final String INDEX = "aiops-knowledge-v2";

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void appliesRelevanceThresholdsAndFusesRemainingCandidatesWithRrf() {
        KnowledgeProperties properties = new KnowledgeProperties();
        Fixture fixture = fixture(properties,
                hit("a", "doc-1", "chunk A") + "," + hit("b", "doc-1", "chunk B"),
                hit("b", "doc-1", "chunk B") + "," + hit("c", "doc-2", "chunk C"));

        List<KnowledgeSearchHit> hits = fixture.index().search("tenant-a", "dev", "ticket-order",
                List.of(new ElasticsearchKnowledgeIndex.AllowedDocument("doc-1", 1), new ElasticsearchKnowledgeIndex.AllowedDocument("doc-2", 1)),
                "redis 慢查询", List.of(0.1, 0.2), 5);

        fixture.server().verify();
        assertThat(hits).extracting(KnowledgeSearchHit::chunkId).containsExactly("b", "a", "c");
        assertThat(hits.get(0).score()).isCloseTo(1.0d / 61 + 1.0d / 62, within(1e-9));
        assertThat(hits.get(1).score()).isCloseTo(1.0d / 61, within(1e-9));
        assertThat(hits.get(2).score()).isCloseTo(1.0d / 62, within(1e-9));

        JsonNode lexical = json.readTree(fixture.searchBodies().get(0));
        assertThat(lexical.path("min_score").asDouble()).isEqualTo(2.5d);
        assertThat(lexical.path("size").asInt()).isEqualTo(30);
        JsonNode multiMatch = lexical.path("query").path("bool").path("must").get(0).path("multi_match");
        assertThat(multiMatch.path("minimum_should_match").asString()).isEqualTo("80%");
        assertThat(multiMatch.path("operator").asString()).isEqualTo("or");

        JsonNode knn = json.readTree(fixture.searchBodies().get(1)).path("knn");
        assertThat(knn.path("similarity").asDouble()).isEqualTo(0.72d);
        assertThat(knn.path("k").asInt()).isEqualTo(30);
        assertThat(knn.path("num_candidates").asInt()).isEqualTo(120);
    }

    @Test
    void returnsNoHitsWhenBothBranchesFilterOutEveryCandidate() {
        KnowledgeProperties properties = new KnowledgeProperties();
        Fixture fixture = fixture(properties, "", "");

        List<KnowledgeSearchHit> hits = fixture.index().search("tenant-a", "dev", "ticket-order",
                List.of(new ElasticsearchKnowledgeIndex.AllowedDocument("doc-1", 1)), "知识库中ES故障排查有哪些文档", List.of(0.1, 0.2), 5);

        fixture.server().verify();
        assertThat(hits).isEmpty();
    }

    @Test
    void thresholdsAreConfigurable() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.setMinSimilarity(0.5);
        properties.setMinLexicalScore(0.0);
        Fixture fixture = fixture(properties, hit("a", "doc-1", "chunk A"), "");

        List<KnowledgeSearchHit> hits = fixture.index().search("tenant-a", "dev", "ticket-order",
                List.of(new ElasticsearchKnowledgeIndex.AllowedDocument("doc-1", 1)), "bigkey", List.of(0.1, 0.2), 5);

        fixture.server().verify();
        assertThat(hits).extracting(KnowledgeSearchHit::chunkId).containsExactly("a");
        assertThat(json.readTree(fixture.searchBodies().get(0)).path("min_score").asDouble()).isEqualTo(0.0d);
        assertThat(json.readTree(fixture.searchBodies().get(1)).path("knn").path("similarity").asDouble()).isEqualTo(0.5d);
    }

    private Fixture fixture(KnowledgeProperties properties, String lexicalHits, String vectorHits) {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        List<String> searchBodies = new ArrayList<>();
        server.expect(requestTo(BASE + "/" + INDEX)).andExpect(method(HttpMethod.HEAD)).andRespond(withSuccess());
        server.expect(requestTo(BASE + "/" + INDEX + "/_mapping")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"" + INDEX + "\":{\"mappings\":{\"properties\":{\"embedding\":{\"dims\":1024}}}}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/" + INDEX + "/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(request -> searchBodies.add(((MockClientHttpRequest) request).getBodyAsString()))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[" + lexicalHits + "]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/" + INDEX + "/_search")).andExpect(method(HttpMethod.POST))
                .andExpect(request -> searchBodies.add(((MockClientHttpRequest) request).getBodyAsString()))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[" + vectorHits + "]}}", MediaType.APPLICATION_JSON));
        ElasticsearchProperties elasticsearch = new ElasticsearchProperties();
        elasticsearch.setBaseUrl(BASE);
        ElasticsearchKnowledgeIndex index = new ElasticsearchKnowledgeIndex(builder.build(), properties, elasticsearch, json);
        return new Fixture(server, index, searchBodies);
    }

    private static String hit(String chunkId, String documentId, String content) {
        return "{\"_source\":{\"chunk_id\":\"" + chunkId + "\",\"document_id\":\"" + documentId
                + "\",\"document_version\":1,\"title\":\"Redis.md\",\"source_uri\":\"file://Redis.md\""
                + ",\"section_path\":\"section\",\"content\":\"" + content + "\"}}";
    }

    private record Fixture(MockRestServiceServer server, ElasticsearchKnowledgeIndex index, List<String> searchBodies) {}
}
