package com.example.aiops.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.example.aiops.config.properties.KnowledgeProperties;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class BailianEmbeddingProviderTest {
    @Test
    void callsSingaporeCompatibleEndpointAndRestoresEmbeddingOrder() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder.baseUrl("https://workspace.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1").build();
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.getEmbedding().setApiKey("test-key");
        String vector = "[" + IntStream.range(0, 1024).mapToObj(i -> "0.01").collect(Collectors.joining(",")) + "]";
        String response = "{\"data\":[{\"index\":1,\"embedding\":" + vector
                + "},{\"index\":0,\"embedding\":" + vector + "}]}";
        server.expect(requestTo("https://workspace.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1/embeddings"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-key"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));

        BailianEmbeddingProvider provider = new BailianEmbeddingProvider(client, properties);
        List<List<Double>> vectors = provider.embedAll(List.of("first", "second"));

        assertThat(vectors).hasSize(2);
        assertThat(vectors.get(0)).hasSize(1024);
        assertThat(vectors.get(1)).hasSize(1024);
        assertThat(provider.modelName()).isEqualTo("text-embedding-v4");
        server.verify();
    }

    @Test
    void rejectsInvalidBatchSizeBeforeCallingRemoteService() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.getEmbedding().setApiKey("test-key");
        properties.getEmbedding().setBatchSize(11);
        BailianEmbeddingProvider provider = new BailianEmbeddingProvider(
                RestClient.builder().baseUrl("https://workspace.example/v1").build(), properties);
        assertThatThrownBy(() -> provider.embedAll(List.of("text")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("batch");
    }

    @Test
    void rejectsDimensionMismatchInProviderResponse() {
        KnowledgeProperties properties = new KnowledgeProperties();
        properties.getEmbedding().setApiKey("test-key");
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder.baseUrl("https://workspace.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1").build();
        server.expect(requestTo("https://workspace.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1/embeddings"))
                .andRespond(withSuccess("{\"data\":[{\"index\":0,\"embedding\":[0.1]}]}", MediaType.APPLICATION_JSON));
        BailianEmbeddingProvider provider = new BailianEmbeddingProvider(client, properties);
        assertThatThrownBy(() -> provider.embedAll(List.of("text")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("dimensions");
        server.verify();
    }
}
