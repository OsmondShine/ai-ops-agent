package com.example.aiops.config;

import com.example.aiops.config.properties.KubernetesProperties;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;

@Configuration
public class HttpClientConfiguration {

    @Bean
    JdkClientHttpRequestFactory opsRequestFactory() {
        return createFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    @Bean
    JdkClientHttpRequestFactory kubernetesRequestFactory(KubernetesProperties properties) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER);

        String caFile = properties.getCaFile();
        if (caFile != null && !caFile.isBlank() && Files.isReadable(Path.of(caFile))) {
            builder.sslContext(loadTrustContext(Path.of(caFile)));
        }
        return createFactory(builder.build());
    }

    private JdkClientHttpRequestFactory createFactory(HttpClient httpClient) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(8));
        return factory;
    }

    private SSLContext loadTrustContext(Path caFile) {
        try (InputStream input = Files.newInputStream(caFile)) {
            CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
            Collection<? extends Certificate> certificates = certificateFactory.generateCertificates(input);
            if (certificates.isEmpty()) {
                throw new IllegalStateException("No X.509 certificates found in Kubernetes CA file");
            }

            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            int index = 0;
            for (Certificate certificate : certificates) {
                trustStore.setCertificateEntry("kubernetes-ca-" + index++, certificate);
            }

            TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(trustStore);

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustManagerFactory.getTrustManagers(), null);
            return sslContext;
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot initialize Kubernetes API TLS trust from " + caFile, ex);
        }
    }
}
