package com.tolerancia.IMDTravel.client;

import com.tolerancia.IMDTravel.dto.FlightDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class AirlinesFlightGateway {

    private static final Logger log = LoggerFactory.getLogger(AirlinesFlightGateway.class);

    public record FlightPriceResult(BigDecimal priceUSD, boolean fromCache) {}
    public record CachedPrice(BigDecimal priceUSD, Instant cachedAt) {}

    private final RestClient airlinesFlightClient;
    private final ObjectMapper objectMapper;
    private final Path cacheFile;
    private final Duration maxAge;
    private final Map<String, CachedPrice> priceCache = new ConcurrentHashMap<>();

    public AirlinesFlightGateway(
            @Qualifier("airlinesFlightClient") RestClient airlinesFlightClient,
            ObjectMapper objectMapper,
            @Value("${imdtravel.flight.cache-file:/data/flight-cache.json}") String cacheFilePath,
            @Value("${imdtravel.flight.cache-max-age-sec:300}") long maxAgeSec) {
        this.airlinesFlightClient = airlinesFlightClient;
        this.objectMapper = objectMapper;
        this.cacheFile = Path.of(cacheFilePath);
        this.maxAge = Duration.ofSeconds(maxAgeSec);
        loadCacheFromDisk();
    }

    @CircuitBreaker(name = "flight", fallbackMethod = "fallbackPrice")
    public FlightPriceResult getFlightPrice(String flight, LocalDate day) {
        FlightDto dto = airlinesFlightClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/flight")
                        .queryParam("flight", flight)
                        .queryParam("day", day)
                        .build())
                .retrieve()
                .body(FlightDto.class);

        if (dto == null || dto.priceUSD() == null) {
            throw new IllegalStateException("Resposta vazia do GET /flight");
        }

        priceCache.put(cacheKey(flight, day), new CachedPrice(dto.priceUSD(), Instant.now()));
        saveCacheToDisk();
        return new FlightPriceResult(dto.priceUSD(), false);
    }

    private FlightPriceResult fallbackPrice(String flight, LocalDate day, Throwable t) {
        if (t instanceof HttpClientErrorException.NotFound notFound) {
            throw notFound;
        }

        CachedPrice cached = priceCache.get(cacheKey(flight, day));
        if (cached != null) {
            Duration age = Duration.between(cached.cachedAt(), Instant.now());
            if (age.compareTo(maxAge) <= 0) {
                log.warn("flight.degraded.cache par={} {} ageSec={} motivo={}",
                        flight, day, age.toSeconds(), t.getClass().getSimpleName());
                return new FlightPriceResult(cached.priceUSD(), true);
            }
            log.warn("flight.cache.expired par={} {} ageSec={} maxAgeSec={}",
                    flight, day, age.toSeconds(), maxAge.toSeconds());
        }

        log.warn("flight.shed_load par={} {} motivo={}", flight, day, t.getClass().getSimpleName());
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "airlines-flight-unavailable", t);
    }

    private String cacheKey(String flight, LocalDate day) {
        return flight + "|" + day;
    }

    private void loadCacheFromDisk() {
        try {
            if (Files.exists(cacheFile)) {
                Map<String, CachedPrice> loaded = objectMapper.readValue(
                        cacheFile.toFile(), new TypeReference<>() {});
                priceCache.putAll(loaded);
            }
        } catch (Exception e) {
            log.warn("flight.cache.load_error msg={}", e.getMessage());
        }
    }

    private synchronized void saveCacheToDisk() {
        try {
            if (cacheFile.getParent() != null) {
                Files.createDirectories(cacheFile.getParent());
            }
            objectMapper.writeValue(cacheFile.toFile(), priceCache);
        } catch (Exception e) {
            log.warn("flight.cache.save_error msg={}", e.getMessage());
        }
    }
}