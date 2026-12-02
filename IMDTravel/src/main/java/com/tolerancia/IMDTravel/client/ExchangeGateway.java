package com.tolerancia.IMDTravel.client;

import com.tolerancia.IMDTravel.dto.ExchangeDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class ExchangeGateway {

    private static final Logger log = LoggerFactory.getLogger(ExchangeGateway.class);

    public record ExchangeRateResult(ExchangeDto exchange, boolean fromCache) {}
    public record CachedRate(BigDecimal rate, Instant asOf, Instant cachedAt) {}

    private final RestClient exchangeClient;
    private final ObjectMapper objectMapper;
    private final Path cacheFile;
    private final Duration maxAge;
    private final BigDecimal minRate;
    private final BigDecimal maxRate;
    private final Clock clock;
    private final AtomicReference<CachedRate> cachedRate = new AtomicReference<>();

    @Autowired
    public ExchangeGateway(
            @Qualifier("exchangeClient") RestClient exchangeClient,
            ObjectMapper objectMapper,
            @Value("${imdtravel.exchange.cache-file:/data/exchange-cache.json}") String cacheFilePath,
            @Value("${imdtravel.exchange.cache-max-age-sec:120}") long maxAgeSec,
            @Value("${imdtravel.exchange.min-rate:5.00}") BigDecimal minRate,
            @Value("${imdtravel.exchange.max-rate:6.00}") BigDecimal maxRate) {
        this(exchangeClient, objectMapper, Path.of(cacheFilePath), Duration.ofSeconds(maxAgeSec),
                minRate, maxRate, Clock.systemUTC());
    }

    ExchangeGateway(
            RestClient exchangeClient,
            ObjectMapper objectMapper,
            Path cacheFile,
            Duration maxAge,
            BigDecimal minRate,
            BigDecimal maxRate,
            Clock clock) {
        this.exchangeClient = exchangeClient;
        this.objectMapper = objectMapper;
        this.cacheFile = cacheFile;
        this.maxAge = maxAge;
        this.minRate = minRate;
        this.maxRate = maxRate;
        this.clock = clock;
        loadCacheFromDisk();
    }

    @CircuitBreaker(name = "exchange", fallbackMethod = "fallbackRate")
    public ExchangeRateResult getExchangeRate() {
        String raw = exchangeClient.get()
                .uri("/convert")
                .retrieve()
                .body(String.class);

        ExchangeDto validated = parseAndValidate(raw);
        CachedRate entry = new CachedRate(validated.rate(), validated.asOf(), clock.instant());
        cachedRate.set(entry);
        saveCacheToDisk(entry);
        return new ExchangeRateResult(validated, false);
    }

    ExchangeDto parseAndValidate(String raw) {
        if (raw == null || raw.isBlank()) {
            log.warn("exchange.invalid_rate motivo=empty_body");
            throw new IllegalStateException("Resposta vazia do GET /convert");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (Exception e) {
            log.warn("exchange.invalid_rate motivo=invalid_json raw={}", raw);
            throw new IllegalStateException("JSON invalido do GET /convert", e);
        }

        JsonNode rateNode = root.get("rate");
        if (rateNode == null || !rateNode.isNumber()) {
            log.warn("exchange.invalid_rate motivo=non_numeric raw={}", raw);
            throw new IllegalStateException("Taxa de cambio nao numerica");
        }

        BigDecimal rate = rateNode.decimalValue();
        if (rate == null || rate.compareTo(minRate) < 0 || rate.compareTo(maxRate) > 0) {
            log.warn("exchange.invalid_rate rate={} faixa=[{},{}]", rate, minRate, maxRate);
            throw new IllegalStateException("Taxa de cambio fora da faixa valida: " + rate);
        }

        JsonNode asOfNode = root.get("asOf");
        Instant asOf;
        try {
            asOf = (asOfNode != null && asOfNode.isString() && !asOfNode.asString().isBlank())
                    ? Instant.parse(asOfNode.asString())
                    : clock.instant();
        } catch (Exception e) {
            asOf = clock.instant();
        }

        return new ExchangeDto(rate, asOf);
    }

    public ExchangeRateResult fallbackRate(Throwable t) {
        CachedRate cached = cachedRate.get();
        if (cached != null) {
            Duration age = Duration.between(cached.cachedAt(), clock.instant());
            if (!age.isNegative() && age.compareTo(maxAge) <= 0) {
                log.warn("exchange.degraded.cache rate={} ageSec={} motivo={}",
                        cached.rate(), age.toSeconds(), t.getClass().getSimpleName());
                return new ExchangeRateResult(new ExchangeDto(cached.rate(), cached.asOf()), true);
            }
            log.warn("exchange.cache.expired ageSec={} maxAgeSec={}", age.toSeconds(), maxAge.toSeconds());
        }

        log.warn("exchange.shed_load motivo={}", t.getClass().getSimpleName());
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "exchange-unavailable", t);
    }

    private void loadCacheFromDisk() {
        try {
            if (Files.exists(cacheFile)) {
                CachedRate loaded = objectMapper.readValue(cacheFile.toFile(), CachedRate.class);
                if (loaded != null && loaded.rate() != null
                        && loaded.rate().compareTo(minRate) >= 0
                        && loaded.rate().compareTo(maxRate) <= 0
                        && loaded.cachedAt() != null) {
                    cachedRate.set(loaded);
                }
            }
        } catch (Exception e) {
            log.warn("exchange.cache.load_error msg={}", e.getMessage());
        }
    }

    private synchronized void saveCacheToDisk(CachedRate entry) {
        try {
            if (cacheFile.getParent() != null) {
                Files.createDirectories(cacheFile.getParent());
            }
            Path tmp = cacheFile.resolveSibling(cacheFile.getFileName() + ".tmp");
            objectMapper.writeValue(tmp.toFile(), entry);
            try {
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("exchange.cache.save_error msg={}", e.getMessage());
        }
    }
}
