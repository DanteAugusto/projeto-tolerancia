package com.tolerancia.IMDTravel.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.tolerancia.IMDTravel.config.ClientsConfig;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "imdtravel.sell.connect-timeout-ms=200",
        "imdtravel.sell.read-timeout-ms=400",
        "resilience4j.circuitbreaker.instances.sell.sliding-window-size=4",
        "resilience4j.circuitbreaker.instances.sell.minimum-number-of-calls=2",
        "resilience4j.circuitbreaker.instances.sell.failure-rate-threshold=60",
        "resilience4j.circuitbreaker.instances.sell.wait-duration-in-open-state=300ms",
        "resilience4j.circuitbreaker.instances.sell.permitted-number-of-calls-in-half-open-state=1"
})
class AirlinesSellGatewayIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 5);

    private static HttpServer airlinesServer;
    private static HttpServer exchangeServer;
    private static HttpServer fidelityServer;
    private static Path tempSalesFile;
    private static Path tempFlightCache;
    private static Path tempExchangeCache;

    // Mode: "OK", "OMIT_EOF", "OMIT_HANG", "CONFLICT"
    private static final AtomicReference<String> sellMode = new AtomicReference<>("OK");
    private static final AtomicLong sellHangMs = new AtomicLong(1500);
    private static final AtomicInteger sellCalls = new AtomicInteger(0);
    private static final AtomicInteger bonusCalls = new AtomicInteger(0);

    @Autowired
    private IMDTravelController controller;

    @Autowired
    private SalesFileRepository salesRepository;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @BeforeAll
    static void startServers() throws Exception {
        tempSalesFile = Files.createTempFile("sell-it-sales", ".jsonl");
        tempFlightCache = Files.createTempFile("sell-it-flight-cache", ".json");
        tempExchangeCache = Files.createTempFile("sell-it-exchange-cache", ".json");
        Files.deleteIfExists(tempFlightCache);
        Files.deleteIfExists(tempExchangeCache);

        airlinesServer = HttpServer.create(new InetSocketAddress(0), 0);
        airlinesServer.setExecutor(Executors.newCachedThreadPool());
        airlinesServer.createContext("/flight", exchange -> respondJson(
                exchange, 200,
                "{\"flight\":\"IMD200\",\"day\":\"2026-12-05\",\"priceUSD\":469.50,\"seatsAvailable\":20}"));
        airlinesServer.createContext("/sell", exchange -> {
            int n = sellCalls.incrementAndGet();
            String mode = sellMode.get();
            switch (mode) {
                case "OMIT_EOF" -> exchange.close();
                case "OMIT_HANG" -> {
                    try {
                        Thread.sleep(sellHangMs.get());
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    exchange.close();
                }
                case "CONFLICT" -> respondJson(exchange, 409, "{\"error\":\"sold-out\"}");
                default -> respondJson(exchange, 201, "{\"transactionId\":\"tx-" + n + "\",\"seatsRemaining\":19}");
            }
        });
        airlinesServer.start();

        exchangeServer = HttpServer.create(new InetSocketAddress(0), 0);
        exchangeServer.createContext("/convert", exchange -> respondJson(
                exchange, 200, "{\"rate\":5.50,\"asOf\":\"2026-12-01T10:00:00Z\"}"));
        exchangeServer.start();

        fidelityServer = HttpServer.create(new InetSocketAddress(0), 0);
        fidelityServer.createContext("/bonus", exchange -> {
            bonusCalls.incrementAndGet();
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
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("services.airlines.url", () -> "http://localhost:" + airlinesServer.getAddress().getPort());
        registry.add("services.exchange.url", () -> "http://localhost:" + exchangeServer.getAddress().getPort());
        registry.add("services.fidelity.url", () -> "http://localhost:" + fidelityServer.getAddress().getPort());
        registry.add("imdtravel.sales.file", () -> tempSalesFile.toString());
        registry.add("imdtravel.flight.cache-file", () -> tempFlightCache.toString());
        registry.add("imdtravel.exchange.cache-file", () -> tempExchangeCache.toString());
    }

    @BeforeEach
    void resetState() throws Exception {
        sellMode.set("OK");
        sellCalls.set(0);
        bonusCalls.set(0);
        Files.writeString(tempSalesFile, "");
        circuitBreakerRegistry.circuitBreaker("flight").reset();
        circuitBreakerRegistry.circuitBreaker("exchange").reset();
        circuitBreakerRegistry.circuitBreaker("sell").reset();
    }

    @Test
    void p1_p3_p4_shouldTimeoutPromptlyNeverRetrySellAndReturn200UnknownOnOmission() {
        sellMode.set("OMIT_HANG");

        long startMs = System.currentTimeMillis();
        ResponseEntity<?> response = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana"));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertTrue(elapsedMs < 2000, "P1: deve responder bem antes dos 5000ms, levou " + elapsedMs + "ms");
        assertEquals(1, sellCalls.get(), "P3: POST /sell nunca pode ser retentado");
        assertEquals(HttpStatus.OK, response.getStatusCode(), "P4: omissao no /sell deve retornar HTTP 200");

        BuyTicketResponse body = assertInstanceOf(BuyTicketResponse.class, response.getBody());
        assertNull(body.transactionId());
        assertEquals(0, body.bonus());
        assertTrue(body.degraded());
        assertTrue(body.degradations().contains(IMDTravelService.DEGRADATION_SELL_OUTCOME_UNKNOWN));
        assertTrue(salesRepository.findAll().isEmpty(), "Venda incerta nao deve ser gravada em /sales");
        assertEquals(0, bonusCalls.get(), "Bonus nao deve ser creditado sem confirmacao de venda");
    }

    @Test
    void p4_conflict409ShouldPropagateAndNotOpenCircuitBreaker() {
        sellMode.set("CONFLICT");

        for (int i = 0; i < 4; i++) {
            assertThrows(HttpClientErrorException.Conflict.class,
                    () -> controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana")));
        }

        CircuitBreaker sellCb = circuitBreakerRegistry.circuitBreaker("sell");
        assertEquals(CircuitBreaker.State.CLOSED, sellCb.getState(),
                "409 sold-out e resposta de negocio e nao deve abrir o Circuit Breaker");
    }

    @Test
    void p7_shouldOpenCircuitOnPersistentOmissionFailFastWith503AndAutoRecover() throws Exception {
        sellMode.set("OMIT_EOF");

        // 2 omissoes consecutivas -> 200 incerto e circuito sell abre
        assertEquals(HttpStatus.OK, controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana")).getStatusCode());
        assertEquals(HttpStatus.OK, controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana")).getStatusCode());
        assertEquals(2, sellCalls.get());

        CircuitBreaker sellCb = circuitBreakerRegistry.circuitBreaker("sell");
        assertEquals(CircuitBreaker.State.OPEN, sellCb.getState());

        // 3a compra: circuito OPEN -> falha rapido com 503 SEM chamar /sell (0 assentos extras)
        long startMs = System.currentTimeMillis();
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana")));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        assertTrue(elapsedMs < 200, "Circuito OPEN deve responder rapido, levou " + elapsedMs + "ms");
        assertEquals(2, sellCalls.get(), "Circuito OPEN nao deve enviar POST /sell");

        // AirlinesHub volta + quarentena passa -> sonda HALF_OPEN confirma 201 e fecha o circuito
        sellMode.set("OK");
        Thread.sleep(350);

        ResponseEntity<?> recovered = controller.buyTicket(new BuyTicketRequest("IMD200", DAY, "ana"));
        assertEquals(HttpStatus.CREATED, recovered.getStatusCode());
        assertEquals(CircuitBreaker.State.CLOSED, sellCb.getState());
        assertEquals(3, sellCalls.get());
        assertEquals(1, salesRepository.findAll().size());
        assertEquals(1, bonusCalls.get());
    }

    @Test
    void p3_airlinesSellClientMustNotSilentlyRetryPostOnCleanTcpEofAfterKeepAlive() throws Exception {
        AtomicInteger serverPosts = new AtomicInteger(0);
        try (ServerSocket rawServer = new ServerSocket(0)) {
            Thread t = new Thread(() -> {
                try {
                    for (int c = 0; c < 4; c++) {
                        Socket s = rawServer.accept();
                        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                        OutputStream out = s.getOutputStream();
                        while (readOneHttpRequest(in)) {
                            int n = serverPosts.incrementAndGet();
                            if (n == 1) {
                                String body = "{\"transactionId\":\"tx-keepalive-1\",\"seatsRemaining\":19}";
                                String resp = "HTTP/1.1 201 Created\r\n"
                                        + "Content-Type: application/json\r\n"
                                        + "Content-Length: " + body.length() + "\r\n"
                                        + "Connection: keep-alive\r\n\r\n" + body;
                                out.write(resp.getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            } else {
                                // Omissao real: le toda a requisicao (assento vendido) e fecha o socket sem bytes
                                s.close();
                                break;
                            }
                        }
                    }
                } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();

            ClientsConfig cfg = new ClientsConfig();
            RestClient sellClient = cfg.airlinesSellClient("http://127.0.0.1:" + rawServer.getLocalPort(), 300, 1700);
            AirlinesSellGateway gateway = new AirlinesSellGateway(sellClient);

            // 1a venda confirmada com keep-alive
            AirlinesSellGateway.SellResult r1 = gateway.sell("IMD200", DAY);
            assertFalse(r1.outcomeUnknown());
            assertEquals("tx-keepalive-1", r1.transactionId());

            // 2a venda sofre EOF limpo apos corpo lido -> NAO pode gerar retry implicito no cliente HTTP!
            assertThrows(Exception.class, () -> gateway.sell("IMD200", DAY));
            Thread.sleep(150);

            assertEquals(2, serverPosts.get(),
                    "P3: 2 chamadas ao sell devem gerar exatamente 2 POSTs no servidor (zero retry implicito em EOF)");
        }
    }

    private static boolean readOneHttpRequest(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream();
        int b, state = 0;
        while ((b = in.read()) != -1) {
            headerBuf.write(b);
            if (b == '\r' && (state == 0 || state == 2)) state++;
            else if (b == '\n' && (state == 1 || state == 3)) state++;
            else state = (b == '\r') ? 1 : 0;
            if (state == 4) break;
        }
        if (headerBuf.size() == 0) return false;
        int contentLength = 0;
        for (String line : headerBuf.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        return in.readNBytes(contentLength).length == contentLength;
    }

    private static void respondJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
