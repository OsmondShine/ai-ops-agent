package com.example.aiops.config;
import com.example.aiops.config.properties.ElasticsearchProperties;
import com.example.aiops.config.properties.KnowledgeProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
@Configuration
public class KnowledgeConfiguration {
    @Bean
    @Qualifier("knowledgeRequestFactory")
    JdkClientHttpRequestFactory knowledgeRequestFactory(KnowledgeProperties properties) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(properties.getEmbedding().getTimeoutSeconds()));
        return factory;
    }
    @Bean
    @Qualifier("knowledgeEmbeddingRestClient")
    RestClient knowledgeEmbeddingRestClient(RestClient.Builder builder,
            @Qualifier("knowledgeRequestFactory") JdkClientHttpRequestFactory requestFactory,
            KnowledgeProperties properties) {
        return builder.clone().baseUrl(properties.getEmbedding().getBaseUrl())
                .requestFactory(requestFactory).build();
    }
    @Bean
    @Qualifier("knowledgeIndexRestClient")
    RestClient knowledgeIndexRestClient(RestClient.Builder builder,
            @Qualifier("knowledgeRequestFactory") JdkClientHttpRequestFactory requestFactory,
            ElasticsearchProperties properties) {
        return builder.clone().baseUrl(properties.getBaseUrl()).requestFactory(requestFactory).build();
    }
}
