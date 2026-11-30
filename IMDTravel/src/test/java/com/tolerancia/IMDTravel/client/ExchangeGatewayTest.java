package com.tolerancia.IMDTravel.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ExchangeGatewayTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Clock mutableClock(AtomicReference<Instant> now) {
        return new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
    }

    @Test
    void p2_shouldRejectAllCorruptedExchangeRateVariants(@TempDir Path tempDir) {
        ExchangeGateway gateway = new ExchangeGateway(
                RestClient.builder().baseUrl("http://localhost:1").build(),
                MAPPER,
                tempDir.resolve("exchange-cache.json"),
                Duration.ofSeconds(120),
                new BigDecimal("5.00"),
                new BigDecimal("6.00"),
                Clock.systemUTC());

        List<String> corruptedPayloads = List.of(
                "{\"rate\":0,\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":-5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":550000000,\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":\"5,50\",\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":\"NaN\",\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":\"abc\",\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":\"\",\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":4.99,\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{\"rate\":6.01,\"asOf\":\"2026-12-01T10:00:00Z\"}",
                "{invalid-json",
                ""
        );

        for (String payload : corruptedPayloads) {
            assertThrows(IllegalStateException.class, () -> gateway.parseAndValidate(payload),
                    "Deve rejeitar payload corrompido: " + payload);
        }
    }

    @Test
    void p6_shouldPersistValidRateUseCacheWithinTtlAndRejectWhenExpired(@TempDir Path tempDir) throws Exception {
        AtomicReference<String> serverPayload = new AtomicReference<>(
                "{\"rate\":5.52,\"asOf\":\"2026-12-01T10:00:00Z\"}");
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/convert", exchange -> {
            byte[] bytes = serverPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        try {
            RestClient client = RestClient.builder()
                    .baseUrl("http://localhost:" + server.getAddress().getPort())
                    .build();
            Path cacheFile = tempDir.resolve("exchange-cache.json");
            AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T10:00:00Z"));

            ExchangeGateway gateway = new ExchangeGateway(
                    client, MAPPER, cacheFile, Duration.ofSeconds(120),
                    new BigDecimal("5.00"), new BigDecimal("6.00"), mutableClock(now));

            // 1. Leitura sadia popula cache em memoria e disco
            ExchangeGateway.ExchangeRateResult fresh = gateway.getExchangeRate();
            assertFalse(fresh.fromCache());
            assertEquals(0, new BigDecimal("5.52").compareTo(fresh.exchange().rate()));

            // 2. Simula reinicio do IMDTravel dentro do TTL (60s <= 120s)
            now.set(Instant.parse("2026-12-01T10:01:00Z"));
            ExchangeGateway restarted = new ExchangeGateway(
                    client, MAPPER, cacheFile, Duration.ofSeconds(120),
                    new BigDecimal("5.00"), new BigDecimal("6.00"), mutableClock(now));

            ExchangeGateway.ExchangeRateResult fromCache = restarted.fallbackRate(new IllegalStateException("corrupted"));
            assertTrue(fromCache.fromCache());
            assertEquals(0, new BigDecimal("5.52").compareTo(fromCache.exchange().rate()));

            // 3. Apos expirar o TTL (121s > 120s), fallback deve recusar com 503
            now.set(Instant.parse("2026-12-01T10:02:01Z"));
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> restarted.fallbackRate(new IllegalStateException("corrupted")));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        } finally {
            server.stop(0);
        }
    }
}
