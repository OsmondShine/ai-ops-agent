package com.example.aiops.config;

import com.example.aiops.config.properties.ElasticsearchProperties;
import com.example.aiops.config.properties.KubernetesProperties;
import com.example.aiops.config.properties.PrometheusProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class RestClientConfiguration {

    @Bean
    RestClient prometheusRestClient(RestClient.Builder builder,
                                    @Qualifier("opsRequestFactory") JdkClientHttpRequestFactory requestFactory,
                                    PrometheusProperties properties) {
        return builder.clone()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    @Bean
    RestClient elasticsearchRestClient(RestClient.Builder builder,
                                       @Qualifier("opsRequestFactory") JdkClientHttpRequestFactory requestFactory,
                                       ElasticsearchProperties properties) {
        return builder.clone()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(requestFactory)
                .build();
    }

    @Bean
    RestClient kubernetesRestClient(RestClient.Builder builder,
                                    @Qualifier("kubernetesRequestFactory") JdkClientHttpRequestFactory kubernetesRequestFactory,
                                    KubernetesProperties properties) {
        return builder.clone()
                .baseUrl(properties.getBaseUrl())
                .requestFactory(kubernetesRequestFactory)
                .build();
    }
}
