package com.tolerancia.IMDTravel.service;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import com.tolerancia.IMDTravel.repository.SalesFileRepository;
import com.tolerancia.IMDTravel.client.AirlinesFlightGateway;
import com.tolerancia.IMDTravel.client.AirlinesSellGateway;
import com.tolerancia.IMDTravel.client.ExchangeGateway;
import com.tolerancia.IMDTravel.client.FidelityBonusGateway;
import com.tolerancia.IMDTravel.dto.BuyTicketResponse;
import com.tolerancia.IMDTravel.dto.ExchangeDto;
import com.tolerancia.IMDTravel.dto.SaleRecord;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Service
public class IMDTravelService {

    public static final String DEGRADATION_SELL_OUTCOME_UNKNOWN = "sell-outcome-unknown";
    public static final String DEGRADATION_BONUS_DEFERRED = "bonus-deferred";

    private final AirlinesFlightGateway airlinesFlightGateway;
    private final AirlinesSellGateway airlinesSellGateway;
    private final ExchangeGateway exchangeGateway;
    private final FidelityBonusGateway fidelityBonusGateway;
    private final SalesFileRepository salesRepository;

    public IMDTravelService(
            AirlinesFlightGateway airlinesFlightGateway,
            AirlinesSellGateway airlinesSellGateway,
            ExchangeGateway exchangeGateway,
            FidelityBonusGateway fidelityBonusGateway,
            SalesFileRepository salesRepository) {
        this.airlinesFlightGateway = airlinesFlightGateway;
        this.airlinesSellGateway = airlinesSellGateway;
        this.exchangeGateway = exchangeGateway;
        this.fidelityBonusGateway = fidelityBonusGateway;
        this.salesRepository = salesRepository;
    }


    public BuyTicketResponse buyTicket(String flight, LocalDate day, String user) {
        String correlationId = MDC.get("cid");
        List<String> degradations = new ArrayList<>();

        // 1. Consulta do voo (com Circuit Breaker + timeout + cache com TTL)
        AirlinesFlightGateway.FlightPriceResult flightPrice = airlinesFlightGateway.getFlightPrice(flight, day);
        if (flightPrice.fromCache()) {
            degradations.add("flight-price-cache");
        }

        // 2. Taxa de câmbio (com validação na fronteira + Circuit Breaker + timeout + cache com TTL)
        ExchangeGateway.ExchangeRateResult exchangeResult = exchangeGateway.getExchangeRate();
        if (exchangeResult.fromCache()) {
            degradations.add("exchange-rate-cache");
        }
        ExchangeDto exchange = exchangeResult.exchange();

        BigDecimal valueUSD = flightPrice.priceUSD();
        BigDecimal valueBRL = valueUSD.multiply(exchange.rate()).setScale(2, RoundingMode.HALF_UP);
        int bonusPoints = valueUSD.intValue();

        // 3. Venda do assento (sem retry, com timeout realista + Circuit Breaker + resposta honesta sob omissão)
        AirlinesSellGateway.SellResult sell = airlinesSellGateway.sell(flight, day);
        if (sell.outcomeUnknown()) {
            degradations.add(DEGRADATION_SELL_OUTCOME_UNKNOWN);
            return new BuyTicketResponse(
                    null,
                    flight,
                    day,
                    user,
                    valueUSD,
                    valueBRL,
                    exchange.rate(),
                    exchange.asOf(),
                    0,
                    true,
                    List.copyOf(degradations)
            );
        }

        // Registra a venda confirmada antes do passo nao-essencial (Fidelity)
        salesRepository.append(new SaleRecord(
                correlationId,
                sell.transactionId(),
                flight,
                day,
                user,
                valueUSD,
                valueBRL,
                Instant.now()
        ));

        // 4. Crédito de bônus (não essencial: sob falha/crash adia para BonusOutbox persistente)
        boolean bonusDeferred = fidelityBonusGateway.creditBonus(correlationId, user, bonusPoints);
        if (bonusDeferred) {
            degradations.add(DEGRADATION_BONUS_DEFERRED);
        }

        return new BuyTicketResponse(
                sell.transactionId(),
                flight,
                day,
                user,
                valueUSD,
                valueBRL,
                exchange.rate(),
                exchange.asOf(),
                bonusPoints,
                !degradations.isEmpty(),
                List.copyOf(degradations)
        );
    }
}
