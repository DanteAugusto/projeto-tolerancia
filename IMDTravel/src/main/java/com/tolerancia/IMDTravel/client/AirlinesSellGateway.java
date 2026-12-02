package com.tolerancia.IMDTravel.client;

import com.tolerancia.IMDTravel.dto.SellDto;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.Map;

@Component
public class AirlinesSellGateway {

    private static final Logger log = LoggerFactory.getLogger(AirlinesSellGateway.class);

    public record SellResult(String transactionId, boolean outcomeUnknown) {
        public static SellResult confirmed(String transactionId) {
            return new SellResult(transactionId, false);
        }

        public static SellResult unknown() {
            return new SellResult(null, true);
        }
    }

    private final RestClient airlinesSellClient;

    public AirlinesSellGateway(@Qualifier("airlinesSellClient") RestClient airlinesSellClient) {
        this.airlinesSellClient = airlinesSellClient;
    }

    /**
     * Executa POST /sell sem nenhuma retentativa (P3 - operacao nao idempotente).
     * Em caso de omissao/timeout apos o envio, devolve resultado incerto (P4 -> HTTP 200).
     * Com o Circuit Breaker aberto, falha rapido com 503 sem enviar a chamada (P7).
     */
    @CircuitBreaker(name = "sell", fallbackMethod = "fallbackSell")
    public SellResult sell(String flight, LocalDate day) {
        SellDto dto = airlinesSellClient.post()
                .uri("/sell")
                .body(Map.of("flight", flight, "day", day))
                .retrieve()
                .body(SellDto.class);

        if (dto == null || dto.transactionId() == null || dto.transactionId().isBlank()) {
            throw new IllegalStateException("Resposta vazia do POST /sell");
        }
        return SellResult.confirmed(dto.transactionId());
    }

    public SellResult fallbackSell(String flight, LocalDate day, Throwable t) {
        if (t instanceof HttpClientErrorException clientError) {
            throw clientError;
        }
        if (t instanceof CallNotPermittedException) {
            log.warn("sell.shed_load par={} {} motivo=CallNotPermittedException", flight, day);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "airlines-sell-unavailable", t);
        }
        log.warn("sell.outcome.unknown par={} {} motivo={}", flight, day, t.getClass().getSimpleName());
        return SellResult.unknown();
    }
}
