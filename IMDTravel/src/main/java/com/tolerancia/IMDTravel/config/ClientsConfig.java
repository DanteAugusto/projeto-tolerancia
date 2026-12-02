package com.tolerancia.IMDTravel.config;
import java.net.http.HttpClient;
import java.time.Duration;

import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import com.tolerancia.IMDTravel.component.CorrelationAndLoggingFilter;

@Configuration
public class ClientsConfig {

    private ClientHttpRequestInterceptor correlationInterceptor() {
        return (request, body, execution) -> {
            String cid = MDC.get("cid");
            if (cid != null && !cid.isBlank()
                    && !request.getHeaders().containsHeader(CorrelationAndLoggingFilter.HEADER)) {
                request.getHeaders().set(CorrelationAndLoggingFilter.HEADER, cid);
            }
            return execution.execute(request, body);
        };
    }

    @Bean
    public RestClient airlinesFlightClient(
            @Value("${services.airlines.url:http://airlineshub:8080}") String baseUrl,
            @Value("${imdtravel.flight.connect-timeout-ms:300}") long connectTimeoutMs,
            @Value("${imdtravel.flight.read-timeout-ms:800}") long readTimeoutMs) {

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .requestInterceptor(correlationInterceptor())
                .build();
    }

    @Bean
    public RestClient airlinesSellClient(
            @Value("${services.airlines.url:http://airlineshub:8080}") String baseUrl,
            @Value("${imdtravel.sell.connect-timeout-ms:300}") long connectTimeoutMs,
            @Value("${imdtravel.sell.read-timeout-ms:1700}") long readTimeoutMs) {

        // Usa JdkClientHttpRequestFactory (java.net.http.HttpClient) em vez de SimpleClientHttpRequestFactory
        // porque HttpURLConnection faz retry implicito de POST ao receber EOF (sun.net.http.retryPost=true),
        // o que violaria P3 consumindo 2 assentos sob falha de Omissao.
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .requestInterceptor(correlationInterceptor())
                .build();
    }

    @Bean
    RestClient exchangeClient(
            @Value("${services.exchange.url:http://exchange:8080}") String url,
            @Value("${imdtravel.exchange.connect-timeout-ms:300}") long connectTimeoutMs,
            @Value("${imdtravel.exchange.read-timeout-ms:600}") long readTimeoutMs) {

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        return RestClient.builder()
                .baseUrl(url)
                .requestFactory(factory)
                .requestInterceptor(correlationInterceptor())
                .build();
    }

    @Bean
    RestClient fidelityClient(
            @Value("${services.fidelity.url:http://fidelity:8080}") String url,
            @Value("${imdtravel.bonus.connect-timeout-ms:300}") long connectTimeoutMs,
            @Value("${imdtravel.bonus.read-timeout-ms:400}") long readTimeoutMs) {

        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        return RestClient.builder()
                .baseUrl(url)
                .requestFactory(factory)
                .requestInterceptor(correlationInterceptor())
                .build();
    }
}
