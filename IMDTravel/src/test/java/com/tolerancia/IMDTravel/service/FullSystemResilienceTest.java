package com.tolerancia.IMDTravel.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tolerancia.IMDTravel.client.BonusOutbox;
import com.tolerancia.IMDTravel.controller.IMDTravelController;
import com.tolerancia.IMDTravel.dto.BuyTicketRequest;
import com.tolerancia.IMDTravel.dto.BuyTicketResponse;
import com.tolerancia.IMDTravel.repository.SalesFileRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Testes integrados ponta-a-ponta exercitando combinacoes de falhas, prazo P1 com
 * timeouts reais de producao, camada HTTP completa e concorrencia pesada sobre os 4 endpoints.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "imdtravel.flight.read-timeout-ms=800",
                "imdtravel.exchange.connect-timeout-ms=300",
                "imdtravel.exchange.read-timeout-ms=600",
                "imdtravel.sell.connect-timeout-ms=300",
                "imdtravel.sell.read-timeout-ms=1700",
                "imdtravel.bonus.connect-timeout-ms=300",
                "imdtravel.bonus.read-timeout-ms=400",
                "imdtravel.bonus.worker-interval-ms=600000"
        }
)
class FullSystemResilienceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);

    @LocalServerPort
    private int localPort;

    private static HttpServer airlinesServer;
    private static HttpServer exchangeServer;
    private static HttpServer fidelityServer;
    private static Path tempSalesFile;
    private static Path tempFlightCache;
    private static Path tempExchangeCache;
    private static Path tempOutboxFile;

    private static final AtomicLong flightDelayMs = new AtomicLong(0);
    private static final AtomicLong exchangeDelayMs = new AtomicLong(0);
    private static final AtomicReference<String> exchangePayload = new AtomicReference<>(
            "{\"rate\":5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}");
    private static final AtomicLong sellDelayMs = new AtomicLong(0);
    private static final AtomicInteger seatsRemaining = new AtomicInteger(100);
    private static final Object seatsLock = new Object();
    private static final AtomicInteger testEpoch = new AtomicInteger(0);
    private static final AtomicInteger sellCounter = new AtomicInteger(0);
    private static final AtomicLong bonusDelayMs = new AtomicLong(0);
    private static final AtomicBoolean fidelityDown = new AtomicBoolean(false);
    private static final AtomicInteger bonusCredited = new AtomicInteger(0);

    @Autowired
    private IMDTravelController controller;

    @Autowired
    private SalesFileRepository salesRepository;

    @Autowired
    private BonusOutbox bonusOutbox;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @BeforeAll
    static void startServers() throws Exception {
        tempSalesFile = Files.createTempFile("full-it-sales", ".jsonl");
        tempFlightCache = Files.createTempFile("full-it-flight-cache", ".json");
        tempExchangeCache = Files.createTempFile("full-it-exchange-cache", ".json");
        tempOutboxFile = Files.createTempFile("full-it-outbox", ".jsonl");
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);
        Files.deleteIfExists(tempOutboxFile);

        airlinesServer = HttpServer.create(new InetSocketAddress(0), 0);
        airlinesServer.setExecutor(Executors.newCachedThreadPool());
        airlinesServer.createContext("/flight", exchange -> {
            sleepQuietly(flightDelayMs.get());
            respondJson(exchange, 200,
                    "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"priceUSD\":469.50,\"seatsAvailable\":"
                            + Math.max(0, seatsRemaining.get()) + "}");
        });
        airlinesServer.createContext("/sell", exchange -> {
            int arrivalEpoch = testEpoch.get();
            sleepQuietly(sellDelayMs.get());
            if (arrivalEpoch != testEpoch.get()) {
                exchange.close();
                return;
            }
            int left;
            synchronized (seatsLock) {
                if (seatsRemaining.get() <= 0) {
                    respondJson(exchange, 409, "{\"error\":\"sold-out\"}");
                    return;
                }
                left = seatsRemaining.decrementAndGet();
            }
            int tx = sellCounter.incrementAndGet();
            respondJson(exchange, 201, "{\"transactionId\":\"tx-" + tx + "\",\"seatsRemaining\":" + left + "}");
        });
        airlinesServer.start();

        exchangeServer = HttpServer.create(new InetSocketAddress(0), 0);
        exchangeServer.setExecutor(Executors.newCachedThreadPool());
        exchangeServer.createContext("/convert", exchange -> {
            sleepQuietly(exchangeDelayMs.get());
            respondJson(exchange, 200, exchangePayload.get());
        });
        exchangeServer.start();

        fidelityServer = HttpServer.create(new InetSocketAddress(0), 0);
        fidelityServer.setExecutor(Executors.newCachedThreadPool());
        fidelityServer.createContext("/health", exchange -> {
            if (fidelityDown.get()) {
                exchange.close();
                return;
            }
            sleepQuietly(bonusDelayMs.get());
            respondJson(exchange, 200, "{\"status\":\"ok\"}");
        });
        fidelityServer.createContext("/bonus", exchange -> {
            if (fidelityDown.get()) {
                exchange.close();
                return;
            }
            sleepQuietly(bonusDelayMs.get());
            bonusCredited.incrementAndGet();
            respondJson(exchange, 201, "{\"ok\":true}");
        });
        fidelityServer.start();
    }

    @AfterAll
    static void stopServers() throws Exception {
        if (airlinesServer != null) airlinesServer.stop(0);
        if (exchangeServer != null) exchangeServer.stop(0);
        if (fidelityServer != null) fidelityServer.stop(0);
        Files.deleteIfExists(tempSalesFile);
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);
        Files.deleteIfExists(tempOutboxFile);
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("services.airlines.url", () -> "http://localhost:" + airlinesServer.getAddress().getPort());
        registry.add("services.exchange.url", () -> "http://localhost:" + exchangeServer.getAddress().getPort());
        registry.add("services.fidelity.url", () -> "http://localhost:" + fidelityServer.getAddress().getPort());
        registry.add("imdtravel.sales.file", () -> tempSalesFile.toString());
        registry.add("imdtravel.flight.cache-file", () -> tempFlightCache.toString());
        registry.add("imdtravel.exchange.cache-file", () -> tempExchangeCache.toString());
        registry.add("imdtravel.bonus.outbox-file", () -> tempOutboxFile.toString());
    }

    @BeforeEach
    void resetState() throws Exception {
        testEpoch.incrementAndGet();
        flightDelayMs.set(0);
        exchangeDelayMs.set(0);
        exchangePayload.set("{\"rate\":5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}");
        sellDelayMs.set(0);
        seatsRemaining.set(100);
        sellCounter.set(0);
        bonusDelayMs.set(0);
        fidelityDown.set(false);
        bonusCredited.set(0);
        Files.writeString(tempSalesFile, "");
        bonusOutbox.clearForTest();
        circuitBreakerRegistry.circuitBreaker("flight").reset();
        circuitBreakerRegistry.circuitBreaker("exchange").reset();
        circuitBreakerRegistry.circuitBreaker("sell").reset();
        circuitBreakerRegistry.circuitBreaker("fidelity").reset();
    }

    @Test
    void p1_worstCaseAllFourEndpointsHangingMustStillFinishUnder5000ms() {
        // Aquece os caches primeiro para que a requisicao tente passar pelos 4 endpoints!
        assertEquals(HttpStatus.CREATED,
                controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "warm")).getStatusCode());

        // Trava TODOS os 4 endpoints ao mesmo tempo (> 4s cada, simulando pausa simultanea)
        flightDelayMs.set(4500);
        exchangeDelayMs.set(4500);
        sellDelayMs.set(4500);
        bonusDelayMs.set(4500);

        long startMs = System.currentTimeMillis();
        ResponseEntity<?> resp = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "p1-worst"));
        long elapsedMs = System.currentTimeMillis() - startMs;

        // Mesmo com /flight (800ms) + /convert (600ms) + /sell (1700ms) estourando timeout juntos: ~3100ms < 5000ms!
        assertTrue(elapsedMs <= 5000, "P1 violada no pior caso combinado: levou " + elapsedMs + "ms (> 5000ms)");
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        BuyTicketResponse body = assertInstanceOf(BuyTicketResponse.class, resp.getBody());
        assertTrue(body.degraded());
        assertEquals(
                List.of("flight-price-cache", "exchange-rate-cache", "sell-outcome-unknown"),
                body.degradations());
    }

    @Test
    void combinedFaults_tempoAndRespostaAndCrashTogetherStillCompletePurchaseAndDeliverBonusOnce() {
        // 1. Aquece caches
        assertEquals(HttpStatus.CREATED,
                controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "warm")).getStatusCode());
        assertEquals(1, bonusCredited.get());

        // 2. Liga Tempo (/flight) + Resposta (/convert) + Crash (/bonus) simultaneamente
        flightDelayMs.set(2500);
        exchangePayload.set("{\"rate\":-5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}");
        fidelityDown.set(true);

        long startMs = System.currentTimeMillis();
        ResponseEntity<?> resp = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "combo"));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs <= 5000, "Prazo P1 deve valer sob falhas combinadas: " + elapsedMs + "ms");
        assertEquals(HttpStatus.CREATED, resp.getStatusCode());
        BuyTicketResponse body = assertInstanceOf(BuyTicketResponse.class, resp.getBody());
        assertTrue(body.degraded());
        assertEquals(
                List.of("flight-price-cache", "exchange-rate-cache", "bonus-deferred"),
                body.degradations());
        assertEquals(0, new BigDecimal("5.50").compareTo(body.rate()));
        assertEquals(new BigDecimal("2582.25"), body.valueBRL());
        assertEquals(2, salesRepository.findAll().size());
        assertEquals(1, bonusOutbox.pendingCount());

        // 3. Fidelity volta -> drena bonus pendente 1x
        fidelityDown.set(false);
        bonusOutbox.drainPending();
        assertEquals(0, bonusOutbox.pendingCount());
        assertEquals(2, bonusCredited.get());
    }

    @Test
    void concurrencyStorm_20ParallelRequestsWith12SeatsUnderCombinedFaults() throws Exception {
        // Aquece caches com 1 compra, depois fixa exatamente 12 assentos restantes
        assertEquals(HttpStatus.CREATED,
                controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "warm")).getStatusCode());
        Files.writeString(tempSalesFile, "");
        bonusCredited.set(0);
        seatsRemaining.set(12);

        // Liga Tempo + Resposta + Crash simultaneamente
        flightDelayMs.set(2000);
        exchangePayload.set("{\"rate\":\"NaN\",\"asOf\":\"2026-12-01T10:00:00Z\"}");
        fidelityDown.set(true);

        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final String user = "user-" + i;
                tasks.add(() -> {
                    try {
                        ResponseEntity<?> r = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, user));
                        return r.getStatusCode().value();
                    } catch (HttpClientErrorException.Conflict c) {
                        return 409;
                    }
                });
            }
            List<Future<Integer>> results = pool.invokeAll(tasks);
            int created = 0, conflicts = 0;
            for (Future<Integer> f : results) {
                int code = f.get();
                if (code == 201) created++;
                else if (code == 409) conflicts++;
                else fail("Status inesperado na tempestade concorrente: " + code);
            }

            assertEquals(12, created, "Exatamente 12 compras devem confirmar para 12 assentos");
            assertEquals(8, conflicts, "As outras 8 devem retornar 409 sold-out");
            assertEquals(12, salesRepository.findAll().size(), "Todas as 12 vendas devem estar em /sales");
            assertEquals(12, bonusOutbox.pendingCount(), "Todos os 12 bonus devem estar enfileirados");
            assertEquals(CircuitBreaker.State.CLOSED, circuitBreakerRegistry.circuitBreaker("sell").getState(),
                    "409 sob concorrencia nao pode abrir o CB de sell");

            // Fidelity volta -> drena os 12 bonus exatamente uma vez
            fidelityDown.set(false);
            bonusOutbox.drainPending();
            bonusOutbox.drainPending();
            assertEquals(0, bonusOutbox.pendingCount());
            assertEquals(12, bonusCredited.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void httpLayerEndToEnd_shouldReturnExactStatuses201_200_409_400_503AndKeepHealth200() throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        String base = "http://localhost:" + localPort;

        // 1. 400 invalid-request
        HttpResponse<String> badReq = postBuy(http, base, "cid-http-400", "{\"flight\":\"\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(400, badReq.statusCode());
        assertEquals("cid-http-400", badReq.headers().firstValue("X-Correlation-Id").orElse(""));

        // 2. 201 normal
        HttpResponse<String> ok = postBuy(http, base, "cid-http-201", "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(201, ok.statusCode());
        assertEquals("cid-http-201", ok.headers().firstValue("X-Correlation-Id").orElse(""));
        assertTrue(ok.body().contains("\"degraded\":false"));

        // 3. 200 sob omissao no /sell + 503 quando CB sell abre
        sellDelayMs.set(2500);
        HttpResponse<String> omit1 = postBuy(http, base, "cid-http-200-1", "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(200, omit1.statusCode());
        assertTrue(omit1.body().contains("\"sell-outcome-unknown\""));
        assertTrue(omit1.body().contains("\"transactionId\":null"));

        HttpResponse<String> omit2 = postBuy(http, base, "cid-http-200-2", "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(200, omit2.statusCode());

        // 3a chamada: CB sell OPEN -> HTTP 503 rapido
        HttpResponse<String> cbOpen = postBuy(http, base, "cid-http-503", "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(503, cbOpen.statusCode());
        assertTrue(cbOpen.body().contains("service-unavailable"));

        // 4. 409 sold-out
        sellDelayMs.set(0);
        circuitBreakerRegistry.circuitBreaker("sell").reset();
        seatsRemaining.set(0);
        HttpResponse<String> soldOut = postBuy(http, base, "cid-http-409", "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"user\":\"ana\"}");
        assertEquals(409, soldOut.statusCode());
        assertTrue(soldOut.body().contains("sold-out"));

        // 5. GET /health continua 200 mesmo com dependencias fora
        fidelityDown.set(true);
        HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
    }

    @Test
    void bonusOutboxEnqueueMustNotBlockWhileDrainIsWaitingOnPausedFidelity() throws Exception {
        bonusOutbox.enqueue("cid-block-1", "ana", 469);
        // Simula Fidelity pausado (health demora 1.5s, acima do read timeout de 400ms)
        bonusDelayMs.set(1500);

        CountDownLatch drainStarted = new CountDownLatch(1);
        Thread drainThread = new Thread(() -> {
            drainStarted.countDown();
            bonusOutbox.drainPending();
        });
        drainThread.start();
        assertTrue(drainStarted.await(1, TimeUnit.SECONDS));
        Thread.sleep(50); // garante que drainPending ja esta na chamada HTTP /health

        long startMs = System.currentTimeMillis();
        bonusOutbox.enqueue("cid-block-2", "bia", 350);
        long enqueueMs = System.currentTimeMillis() - startMs;

        drainThread.join(2000);
        assertTrue(enqueueMs < 150,
                "enqueue() nao pode ficar travado aguardando I/O de rede do drainPending(), levou " + enqueueMs + "ms");
        assertEquals(2, bonusOutbox.pendingCount());
    }

    private static HttpResponse<String> postBuy(HttpClient http, String base, String cid, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/buyTicket"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("X-Correlation-Id", cid)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
