package com.tolerancia.IMDTravel.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "imdtravel.flight.read-timeout-ms=350",
        "imdtravel.flight.cache-max-age-sec=1",
        "imdtravel.bonus.worker-interval-ms=600000",
        "resilience4j.circuitbreaker.instances.flight.sliding-window-size=4",
        "resilience4j.circuitbreaker.instances.flight.minimum-number-of-calls=2",
        "resilience4j.circuitbreaker.instances.flight.failure-rate-threshold=60",
        "resilience4j.circuitbreaker.instances.flight.wait-duration-in-open-state=300ms",
        "resilience4j.circuitbreaker.instances.flight.permitted-number-of-calls-in-half-open-state=1"
})
class AirlinesFlightGatewayIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);

    private static HttpServer airlinesServer;
    private static Path tempSalesFile;
    private static Path tempFlightCache;
    private static Path tempExchangeCache;
    private static Path tempOutboxFile;

    private static final AtomicLong delayMs = new AtomicLong(0);
    private static final AtomicInteger statusCode = new AtomicInteger(200);
    private static final AtomicReference<String> bodyJson = new AtomicReference<>(
            "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"priceUSD\":469.50,\"seatsAvailable\":20}");
    private static final AtomicInteger flightCalls = new AtomicInteger(0);

    @Autowired
    private AirlinesFlightGateway gateway;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startServer() throws Exception {
        tempSalesFile = Files.createTempFile("flight-it-sales", ".jsonl");
        tempFlightCache = Files.createTempFile("flight-it-cache", ".json");
        tempExchangeCache = Files.createTempFile("flight-it-exchange-cache", ".json");
        tempOutboxFile = Files.createTempFile("flight-it-outbox", ".jsonl");
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);
        Files.deleteIfExists(tempOutboxFile);

        airlinesServer = HttpServer.create(new InetSocketAddress(0), 0);
        airlinesServer.setExecutor(Executors.newCachedThreadPool());
        airlinesServer.createContext("/flight", exchange -> {
            flightCalls.incrementAndGet();
            long d = delayMs.get();
            if (d > 0) {
                try {
                    Thread.sleep(d);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            respondJson(exchange, statusCode.get(), bodyJson.get());
        });
        airlinesServer.start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (airlinesServer != null) airlinesServer.stop(0);
        Files.deleteIfExists(tempSalesFile);
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);
        Files.deleteIfExists(tempOutboxFile);
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("services.airlines.url", () -> "http://localhost:" + airlinesServer.getAddress().getPort());
        registry.add("imdtravel.sales.file", () -> tempSalesFile.toString());
        registry.add("imdtravel.flight.cache-file", () -> tempFlightCache.toString());
        registry.add("imdtravel.exchange.cache-file", () -> tempExchangeCache.toString());
        registry.add("imdtravel.bonus.outbox-file", () -> tempOutboxFile.toString());
    }

    @BeforeEach
    void resetState() {
        delayMs.set(0);
        statusCode.set(200);
        bodyJson.set("{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"priceUSD\":469.50,\"seatsAvailable\":20}");
        flightCalls.set(0);
        circuitBreakerRegistry.circuitBreaker("flight").reset();
    }

    @Test
    void p6_p7_shouldServeCachedFlightUnderTempoOpenCircuitRejectExpiredAndSurviveRestart() throws Exception {
        // 1. Chamada normal popula cache em RAM e disco
        AirlinesFlightGateway.FlightPriceResult fresh = gateway.getFlightPrice("IMD200", DAY);
        assertFalse(fresh.fromCache());
        assertEquals(0, new BigDecimal("469.50").compareTo(fresh.priceUSD()));
        assertTrue(Files.exists(tempFlightCache), "Cache deve ser gravado em disco");

        // 2. Testa reload do cache em disco (simula reinicio do IMDTravel!)
        RestClient dummyClient = RestClient.builder().baseUrl("http://127.0.0.1:1").build();
        AirlinesFlightGateway restarted = new AirlinesFlightGateway(
                dummyClient, objectMapper, tempFlightCache.toString(), 300);
        // Chamando diretamente para testar deserializacao real de CachedPrice do JSON em disco
        assertDoesNotThrow(() -> {
            // Verifica que o JSON recarregado e desserializado como CachedPrice valido (sem ClassCastException)
            var method = AirlinesFlightGateway.class.getDeclaredMethod(
                    "fallbackPrice", String.class, LocalDate.class, Throwable.class);
            method.setAccessible(true);
            AirlinesFlightGateway.FlightPriceResult reloaded =
                    (AirlinesFlightGateway.FlightPriceResult) method.invoke(
                            restarted, "IMD200", DAY, new RuntimeException("timeout"));
            assertTrue(reloaded.fromCache());
            assertEquals(0, new BigDecimal("469.50").compareTo(reloaded.priceUSD()));
        });

        // 3. Falha de Tempo (delay > 350ms): serve do cache dentro do TTL e abre CB apos 2 falhas
        delayMs.set(1200);
        AirlinesFlightGateway.FlightPriceResult deg1 = gateway.getFlightPrice("IMD200", DAY);
        assertTrue(deg1.fromCache());
        AirlinesFlightGateway.FlightPriceResult deg2 = gateway.getFlightPrice("IMD200", DAY);
        assertTrue(deg2.fromCache());

        CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("flight");
        assertEquals(CircuitBreaker.State.OPEN, cb.getState());

        // Com circuito OPEN nao chama o AirlinesHub
        int callsWhenOpened = flightCalls.get();
        AirlinesFlightGateway.FlightPriceResult fastCached = gateway.getFlightPrice("IMD200", DAY);
        assertTrue(fastCached.fromCache());
        assertEquals(callsWhenOpened, flightCalls.get());

        // 4. Apos expirar o TTL (1s), recusa com 503 (nao serve dado vencido!)
        Thread.sleep(1150);
        ResponseStatusException expired = assertThrows(ResponseStatusException.class,
                () -> gateway.getFlightPrice("IMD200", DAY));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, expired.getStatusCode());

        // 5. AirlinesHub volta ao normal -> HALF_OPEN fecha circuito sozinho
        delayMs.set(0);
        Thread.sleep(350);
        AirlinesFlightGateway.FlightPriceResult recovered = gateway.getFlightPrice("IMD200", DAY);
        assertFalse(recovered.fromCache());
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
    }

    @Test
    void notFound404ShouldPropagateAndNotOpenFlightCircuitBreaker() {
        statusCode.set(404);
        bodyJson.set("{\"error\":\"not-found\"}");

        for (int i = 0; i < 4; i++) {
            assertThrows(HttpClientErrorException.NotFound.class,
                    () -> gateway.getFlightPrice("NOPE999", DAY));
        }

        assertEquals(CircuitBreaker.State.CLOSED, circuitBreakerRegistry.circuitBreaker("flight").getState(),
                "404 not-found e erro de negocio e nao deve abrir o Circuit Breaker");
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
