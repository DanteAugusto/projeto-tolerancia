package com.tolerancia.IMDTravel.client;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "imdtravel.sales.file=${java.io.tmpdir}/imdtravel-exchange-it-sales.jsonl",
        "imdtravel.flight.cache-file=${java.io.tmpdir}/imdtravel-exchange-it-flight-cache.json",
        "imdtravel.exchange.cache-max-age-sec=120",
        "resilience4j.circuitbreaker.instances.exchange.sliding-window-size=4",
        "resilience4j.circuitbreaker.instances.exchange.minimum-number-of-calls=2",
        "resilience4j.circuitbreaker.instances.exchange.failure-rate-threshold=60",
        "resilience4j.circuitbreaker.instances.exchange.wait-duration-in-open-state=300ms",
        "resilience4j.circuitbreaker.instances.exchange.permitted-number-of-calls-in-half-open-state=1"
})
class ExchangeGatewayIntegrationTest {

    private static HttpServer exchangeServer;
    private static Path tempCacheFile;
    private static final AtomicReference<String> serverPayload = new AtomicReference<>(
            "{\"rate\":5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}");
    private static final AtomicInteger serverCalls = new AtomicInteger(0);

    @Autowired
    private ExchangeGateway exchangeGateway;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @BeforeAll
    static void startServer() throws Exception {
        tempCacheFile = Files.createTempFile("exchange-it-cache", ".json");
        Files.deleteIfExists(tempCacheFile);

        exchangeServer = HttpServer.create(new InetSocketAddress(0), 0);
        exchangeServer.createContext("/convert", exchange -> {
            serverCalls.incrementAndGet();
            byte[] bytes = serverPayload.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        exchangeServer.start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (exchangeServer != null) {
            exchangeServer.stop(0);
        }
        if (tempCacheFile != null) {
            Files.deleteIfExists(tempCacheFile);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("services.exchange.url", () -> "http://localhost:" + exchangeServer.getAddress().getPort());
        registry.add("imdtravel.exchange.cache-file", () -> tempCacheFile.toString());
    }

    @BeforeEach
    void resetState() {
        serverCalls.set(0);
        circuitBreakerRegistry.circuitBreaker("exchange").reset();
    }

    @Test
    void p2_p6_p7_shouldServeCachedRateOpenCircuitOnCorruptedResponsesAndAutoRecover() throws Exception {
        // 1. Chamada sadia aquece o cache
        serverPayload.set("{\"rate\":5.55,\"asOf\":\"2026-12-01T10:00:00Z\"}");
        ExchangeGateway.ExchangeRateResult ok = exchangeGateway.getExchangeRate();
        assertFalse(ok.fromCache());
        assertEquals(0, new BigDecimal("5.55").compareTo(ok.exchange().rate()));
        assertEquals(1, serverCalls.get());

        // 2. Exchange passa a devolver taxa corrompida (0 e nao-numerico): fallback devolve cache valido e abre CB
        serverPayload.set("{\"rate\":0,\"asOf\":\"2026-12-01T10:00:10Z\"}");
        ExchangeGateway.ExchangeRateResult degraded1 = exchangeGateway.getExchangeRate();
        assertTrue(degraded1.fromCache());
        assertEquals(0, new BigDecimal("5.55").compareTo(degraded1.exchange().rate()));

        serverPayload.set("{\"rate\":\"abc\",\"asOf\":\"2026-12-01T10:00:20Z\"}");
        ExchangeGateway.ExchangeRateResult degraded2 = exchangeGateway.getExchangeRate();
        assertTrue(degraded2.fromCache());
        assertEquals(0, new BigDecimal("5.55").compareTo(degraded2.exchange().rate()));

        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("exchange");
        assertEquals(CircuitBreaker.State.OPEN, cb.getState(), "Circuito exchange deve abrir apos falhas persistentes");

        // 3. Com circuito OPEN, nao chama mais o Exchange (serverCalls nao aumenta) e responde do cache
        int callsWhenOpened = serverCalls.get();
        ExchangeGateway.ExchangeRateResult fastCached = exchangeGateway.getExchangeRate();
        assertTrue(fastCached.fromCache());
        assertEquals(callsWhenOpened, serverCalls.get(), "Circuito OPEN nao deve sobrecarregar o Exchange");

        // 4. Exchange volta a responder valido + quarentena passa -> recupera automaticamente para CLOSED
        serverPayload.set("{\"rate\":5.60,\"asOf\":\"2026-12-01T10:01:00Z\"}");
        Thread.sleep(350);

        ExchangeGateway.ExchangeRateResult recovered = exchangeGateway.getExchangeRate();
        assertFalse(recovered.fromCache());
        assertEquals(0, new BigDecimal("5.60").compareTo(recovered.exchange().rate()));
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
    }
}
