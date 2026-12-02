package com.tolerancia.IMDTravel.client;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Map;

@Component
public class FidelityBonusGateway {

    private static final Logger log = LoggerFactory.getLogger(FidelityBonusGateway.class);

    private final RestClient fidelityClient;
    private final BonusOutbox bonusOutbox;

    public FidelityBonusGateway(
            @Qualifier("fidelityClient") RestClient fidelityClient,
            BonusOutbox bonusOutbox) {
        this.fidelityClient = fidelityClient;
        this.bonusOutbox = bonusOutbox;
    }

    /**
     * Tenta creditar o bonus de forma sincrona.
     * Em caso de falha/crash do Fidelity ou circuito aberto, adia para o BonusOutbox (P5)
     * e retorna true (indicando degradacao "bonus-deferred"), sem nunca falhar a compra.
     */
    @CircuitBreaker(name = "fidelity", fallbackMethod = "fallbackBonus")
    public boolean creditBonus(String correlationId, String user, int bonusPoints) {
        fidelityClient.post()
                .uri("/bonus")
                .body(Map.of("user", user, "bonus", bonusPoints))
                .retrieve()
                .toBodilessEntity();
        return false;
    }

    public boolean fallbackBonus(String correlationId, String user, int bonusPoints, Throwable t) {
        log.warn("fidelity.degraded.outbox user={} bonus={} motivo={}",
                user, bonusPoints, t.getClass().getSimpleName());
        bonusOutbox.enqueue(correlationId, user, bonusPoints);
        return true;
    }
}
