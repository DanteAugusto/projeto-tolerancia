package com.tolerancia.IMDTravel.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.tolerancia.IMDTravel.component.CorrelationAndLoggingFilter;
import com.tolerancia.IMDTravel.controller.IMDTravelController;
import com.tolerancia.IMDTravel.dto.BuyTicketRequest;
import com.tolerancia.IMDTravel.dto.BuyTicketResponse;
import com.tolerancia.IMDTravel.repository.SalesFileRepository;
import com.tolerancia.IMDTravel.service.IMDTravelService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "imdtravel.bonus.connect-timeout-ms=200",
        "imdtravel.bonus.read-timeout-ms=300",
        "imdtravel.bonus.worker-interval-ms=600000",
        "resilience4j.circuitbreaker.instances.fidelity.sliding-window-size=4",
        "resilience4j.circuitbreaker.instances.fidelity.minimum-number-of-calls=2",
        "resilience4j.circuitbreaker.instances.fidelity.failure-rate-threshold=60",
        "resilience4j.circuitbreaker.instances.fidelity.wait-duration-in-open-state=5s",
        "resilience4j.circuitbreaker.instances.fidelity.permitted-number-of-calls-in-half-open-state=1"
})
class FidelityBonusGatewayIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);

    private static HttpServer airlinesServer;
    private static HttpServer exchangeServer;
    private static HttpServer fidelityServer;
    private static Path tempSalesFile;
    private static Path tempFlightCache;
    private static Path tempExchangeCache;
    private static Path tempOutboxFile;

    private static final AtomicInteger sellCounter = new AtomicInteger(0);
    private static final AtomicBoolean fidelityDown = new AtomicBoolean(false);
    private static final AtomicInteger crashAfterCredits = new AtomicInteger(Integer.MAX_VALUE);
    private static final AtomicInteger bonusAttempts = new AtomicInteger(0);
    private static final AtomicInteger bonusCredited = new AtomicInteger(0);
    private static final List<String> creditedCids = new CopyOnWriteArrayList<>();

    @Autowired
    private IMDTravelController controller;

    @Autowired
    private SalesFileRepository salesRepository;

    @Autowired
    private BonusOutbox bonusOutbox;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startServers() throws Exception {
        tempSalesFile = Files.createTempFile("bonus-it-sales", ".jsonl");
        tempFlightCache = Files.createTempFile("bonus-it-flight-cache", ".json");
        tempExchangeCache = Files.createTempFile("bonus-it-exchange-cache", ".json");
        tempOutboxFile = Files.createTempFile("bonus-it-outbox", ".jsonl");
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);
        Files.deleteIfExists(tempOutboxFile);

        airlinesServer = HttpServer.create(new InetSocketAddress(0), 0);
        airlinesServer.setExecutor(Executors.newCachedThreadPool());
        airlinesServer.createContext("/flight", exchange -> respondJson(
                exchange, 200,
                "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"priceUSD\":469.50,\"seatsAvailable\":20}"));
        airlinesServer.createContext("/sell", exchange -> {
            int n = sellCounter.incrementAndGet();
            respondJson(exchange, 201, "{\"transactionId\":\"tx-" + n + "\",\"seatsRemaining\":19}");
        });
        airlinesServer.start();

        exchangeServer = HttpServer.create(new InetSocketAddress(0), 0);
        exchangeServer.createContext("/convert", exchange -> respondJson(
                exchange, 200, "{\"rate\":5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}"));
        exchangeServer.start();

        fidelityServer = HttpServer.create(new InetSocketAddress(0), 0);
        fidelityServer.setExecutor(Executors.newCachedThreadPool());
        fidelityServer.createContext("/health", exchange -> {
            if (fidelityDown.get()) {
                exchange.close();
                return;
            }
            respondJson(exchange, 200, "{\"status\":\"ok\"}");
        });
        fidelityServer.createContext("/bonus", exchange -> {
            bonusAttempts.incrementAndGet();
            if (fidelityDown.get() || bonusCredited.get() >= crashAfterCredits.get()) {
                exchange.close();
                return;
            }
            bonusCredited.incrementAndGet();
            creditedCids.add(exchange.getRequestHeaders().getFirst(CorrelationAndLoggingFilter.HEADER));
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
        fidelityDown.set(false);
        crashAfterCredits.set(Integer.MAX_VALUE);
        bonusAttempts.set(0);
        bonusCredited.set(0);
        creditedCids.clear();
        Files.writeString(tempSalesFile, "");
        bonusOutbox.clearForTest();
        circuitBreakerRegistry.circuitBreaker("flight").reset();
        circuitBreakerRegistry.circuitBreaker("exchange").reset();
        circuitBreakerRegistry.circuitBreaker("sell").reset();
        circuitBreakerRegistry.circuitBreaker("fidelity").reset();
    }

    @Test
    void p5_p7_shouldCompletePurchasesDuringFidelityCrashOpenCircuitAndDeliverExactlyOnceEvenWithMidDrainCrash() {
        fidelityDown.set(true);

        // 5 compras durante Crash do Fidelity: TODAS retornam 201 degradado com bonus-deferred
        for (int i = 1; i <= 5; i++) {
            MDC.put("cid", "cid-crash-" + i);
            try {
                ResponseEntity<?> resp = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana"));
                assertEquals(HttpStatus.CREATED, resp.getStatusCode());
                BuyTicketResponse body = assertInstanceOf(BuyTicketResponse.class, resp.getBody());
                assertTrue(body.degraded());
                assertEquals(List.of(IMDTravelService.DEGRADATION_BONUS_DEFERRED), body.degradations());
                assertEquals(469, body.bonus());
            } finally {
                MDC.remove("cid");
            }
        }

        // Todas as 5 vendas gravadas em /sales, 5 bonus no outbox, CB fidelity OPEN (so 2 tentativas na rede!)
        assertEquals(5, salesRepository.findAll().size());
        assertEquals(5, bonusOutbox.pendingCount());
        assertEquals(0, bonusCredited.get());
        assertEquals(2, bonusAttempts.get(), "P7: apos 2 falhas CB abre e compras 3..5 nao batem no Fidelity");
        assertEquals(CircuitBreaker.State.OPEN, circuitBreakerRegistry.circuitBreaker("fidelity").getState());

        // Enquanto Fidelity continua caido, worker nao envia /bonus
        bonusOutbox.drainPending();
        assertEquals(5, bonusOutbox.pendingCount());
        assertEquals(2, bonusAttempts.get());

        // Fidelity volta, credita 2 e CAI NOVAMENTE no 3o (crash no meio da drenagem!)
        fidelityDown.set(false);
        crashAfterCredits.set(2);
        bonusOutbox.drainPending();
        assertEquals(2, bonusCredited.get());
        assertEquals(3, bonusOutbox.pendingCount());

        // Simula reinicio do IMDTravel recarregando outbox do disco e Fidelity voltando de vez
        crashAfterCredits.set(Integer.MAX_VALUE);
        RestClient client = RestClient.builder()
                .baseUrl("http://localhost:" + fidelityServer.getAddress().getPort())
                .build();
        BonusOutbox restartedOutbox = new BonusOutbox(tempOutboxFile, client, objectMapper, circuitBreakerRegistry);
        assertEquals(3, restartedOutbox.pendingCount(), "Deve recarregar apenas os 3 pendentes apos reinicio");

        restartedOutbox.drainPending();
        restartedOutbox.drainPending(); // chamada extra nao pode duplicar!

        assertEquals(0, restartedOutbox.pendingCount());
        assertEquals(5, bonusCredited.get(), "P5: exatamente 5 bonus creditados (1x cada)");
        assertEquals(
                List.of("cid-crash-1", "cid-crash-2", "cid-crash-3", "cid-crash-4", "cid-crash-5"),
                creditedCids,
                "Deve propagar o X-Correlation-Id original de cada compra");
        assertEquals(CircuitBreaker.State.CLOSED, circuitBreakerRegistry.circuitBreaker("fidelity").getState(),
                "P7: circuito fidelity deve voltar para CLOSED apos recuperacao");
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
