package com.tolerancia.IMDTravel.service;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.tolerancia.IMDTravel.repository.SalesFileRepository;
import com.tolerancia.IMDTravel.client.AirlinesFlightGateway;
import com.tolerancia.IMDTravel.client.ExchangeGateway;
import com.tolerancia.IMDTravel.dto.BuyTicketResponse;
import com.tolerancia.IMDTravel.dto.ExchangeDto;
import com.tolerancia.IMDTravel.dto.SaleRecord;
import com.tolerancia.IMDTravel.dto.SellDto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class IMDTravelService {

    private final RestClient airlinesClient;
    private final AirlinesFlightGateway airlinesFlightGateway;
    private final ExchangeGateway exchangeGateway;
    private final RestClient fidelityClient;
    private final SalesFileRepository salesRepository;

    public IMDTravelService(
            RestClient airlinesClient,
            RestClient fidelityClient,
            AirlinesFlightGateway airlinesFlightGateway,
            ExchangeGateway exchangeGateway,
            SalesFileRepository salesRepository) {
        this.airlinesClient = airlinesClient;
        this.fidelityClient = fidelityClient;
        this.airlinesFlightGateway = airlinesFlightGateway;
        this.exchangeGateway = exchangeGateway;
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

        // 3. Venda do assento
        SellDto sell = airlinesClient.post()
                .uri("/sell")
                .body(Map.of("flight", flight, "day", day))
                .retrieve()
                .body(SellDto.class);

        // 4. Crédito de bônus
        fidelityClient.post()
                .uri("/bonus")
                .body(Map.of("user", user, "bonus", bonusPoints))
                .retrieve()
                .toBodilessEntity();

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
    }}
