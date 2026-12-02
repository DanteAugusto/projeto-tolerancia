package com.tolerancia.IMDTravel.client;

import com.tolerancia.IMDTravel.component.CorrelationAndLoggingFilter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class BonusOutbox {

    private static final Logger log = LoggerFactory.getLogger(BonusOutbox.class);
    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SENT = "SENT";

    public record OutboxEntry(
            String id,
            String cid,
            String user,
            int bonus,
            String status,
            Instant createdAt
    ) {}

    private final Path filePath;
    private final RestClient fidelityClient;
    private final ObjectMapper objectMapper;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final Object stateLock = new Object();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final List<OutboxEntry> entries = new ArrayList<>();

    @Autowired
    public BonusOutbox(
            @Value("${imdtravel.bonus.outbox-file:/data/bonus-outbox.jsonl}") String outboxFilePath,
            @Qualifier("fidelityClient") RestClient fidelityClient,
            ObjectMapper objectMapper,
            CircuitBreakerRegistry circuitBreakerRegistry) {
        this(Path.of(outboxFilePath), fidelityClient, objectMapper, circuitBreakerRegistry);
    }

    BonusOutbox(
            Path filePath,
            RestClient fidelityClient,
            ObjectMapper objectMapper,
            CircuitBreakerRegistry circuitBreakerRegistry) {
        this.filePath = filePath;
        this.fidelityClient = fidelityClient;
        this.objectMapper = objectMapper;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        loadFromDisk();
    }

    public OutboxEntry enqueue(String cid, String user, int bonus) {
        String safeCid = (cid != null && !cid.isBlank()) ? cid : UUID.randomUUID().toString();
        OutboxEntry entry = new OutboxEntry(
                UUID.randomUUID().toString(),
                safeCid,
                user,
                bonus,
                STATUS_PENDING,
                Instant.now()
        );
        long pending;
        synchronized (stateLock) {
            entries.add(entry);
            persistToDisk();
            pending = countPendingLocked();
        }
        log.warn("bonus.outbox.enqueued user={} bonus={} pending={}", user, bonus, pending);
        return entry;
    }

    public long pendingCount() {
        synchronized (stateLock) {
            return countPendingLocked();
        }
    }

    public List<OutboxEntry> allEntries() {
        synchronized (stateLock) {
            return List.copyOf(entries);
        }
    }

    public void clearForTest() {
        synchronized (stateLock) {
            entries.clear();
            persistToDisk();
        }
    }

    @Scheduled(
            initialDelayString = "${imdtravel.bonus.worker-interval-ms:1000}",
            fixedDelayString = "${imdtravel.bonus.worker-interval-ms:1000}"
    )
    public void drainPending() {
        if (!draining.compareAndSet(false, true)) {
            return;
        }
        try {
            List<OutboxEntry> snapshot;
            synchronized (stateLock) {
                snapshot = entries.stream()
                        .filter(e -> STATUS_PENDING.equals(e.status()))
                        .toList();
            }
            if (snapshot.isEmpty()) {
                return;
            }
            if (!isFidelityHealthy()) {
                return;
            }

            boolean deliveredAny = false;
            for (OutboxEntry entry : snapshot) {
                String previousCid = MDC.get("cid");
                MDC.put("cid", entry.cid());
                try {
                    fidelityClient.post()
                            .uri("/bonus")
                            .header(CorrelationAndLoggingFilter.HEADER, entry.cid())
                            .body(Map.of("user", entry.user(), "bonus", entry.bonus()))
                            .retrieve()
                            .toBodilessEntity();

                    markSent(entry.id());
                    deliveredAny = true;
                    log.info("bonus.outbox.delivered user={} bonus={}", entry.user(), entry.bonus());
                } catch (Exception e) {
                    log.warn("bonus.outbox.retry_later user={} motivo={}", entry.user(), e.getClass().getSimpleName());
                    break;
                } finally {
                    if (previousCid == null) {
                        MDC.remove("cid");
                    } else {
                        MDC.put("cid", previousCid);
                    }
                }
            }

            if (deliveredAny && circuitBreakerRegistry != null) {
                CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker("fidelity");
                if (cb.getState() != CircuitBreaker.State.CLOSED) {
                    cb.transitionToClosedState();
                }
            }
        } finally {
            draining.set(false);
        }
    }

    private void markSent(String entryId) {
        synchronized (stateLock) {
            for (int i = 0; i < entries.size(); i++) {
                OutboxEntry current = entries.get(i);
                if (current.id().equals(entryId)) {
                    entries.set(i, new OutboxEntry(
                            current.id(),
                            current.cid(),
                            current.user(),
                            current.bonus(),
                            STATUS_SENT,
                            current.createdAt()
                    ));
                    persistToDisk();
                    return;
                }
            }
        }
    }

    private long countPendingLocked() {
        return entries.stream().filter(e -> STATUS_PENDING.equals(e.status())).count();
    }

    private boolean isFidelityHealthy() {
        try {
            fidelityClient.get()
                    .uri("/health")
                    .retrieve()
                    .toBodilessEntity();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void loadFromDisk() {
        try {
            if (Files.notExists(filePath)) {
                return;
            }
            synchronized (stateLock) {
                for (String line : Files.readAllLines(filePath)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    try {
                        entries.add(objectMapper.readValue(line, OutboxEntry.class));
                    } catch (Exception lineError) {
                        log.warn("bonus.outbox.skip_corrupted_line msg={}", lineError.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("bonus.outbox.load_error msg={}", e.getMessage());
        }
    }

    private void persistToDisk() {
        try {
            if (filePath.getParent() != null) {
                Files.createDirectories(filePath.getParent());
            }
            StringBuilder sb = new StringBuilder();
            for (OutboxEntry entry : entries) {
                sb.append(objectMapper.writeValueAsString(entry)).append(System.lineSeparator());
            }
            Path tmp = filePath.resolveSibling(filePath.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString());
            try {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicNotSupported) {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("bonus.outbox.save_error msg={}", e.getMessage());
        }
    }
}
