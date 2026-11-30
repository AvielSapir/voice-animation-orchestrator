package com.team5.voiceorchestrator.config;

import org.springframework.boot.web.reactive.function.client.WebClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.JdkClientHttpConnector;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Configures Spring's {@code WebClient.Builder} to use Java's standard {@link HttpClient}
 * (OS DNS resolution and reliable IPv4/IPv6 fallback on Windows and cloud containers).
 */
@Configuration
public class HttpClientConfig {

    @Bean
    public WebClientCustomizer jdkWebClientCustomizer() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        return builder -> builder.clientConnector(new JdkClientHttpConnector(httpClient));
    }
}
