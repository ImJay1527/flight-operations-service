package pt.isep.sidis.flightops.replication;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import pt.isep.sidis.flightops.clients.LocalAircraftCopy;
import pt.isep.sidis.flightops.clients.LocalRouteCopy;
import pt.isep.sidis.flightops.clients.ReferenceCopies;
import pt.isep.sidis.flightops.cluster.Cluster;
import pt.isep.sidis.flightops.peers.PeerClient;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Takes over the peers' copies of the other services' data (aircraft, airports, routes): at startup, before the
 * instance reports ready, and then every {@code flightops.replication.sync-interval-ms}.
 *
 * <p>Those copies are fed by events, and an instance only gets the events sent since it exists. Without this, an
 * instance added by the auto-scaler becomes the owner of aircraft it knows nothing about, and can't book them while
 * the Aircraft &amp; Maintenance service is down (ADR 0014).
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 6)   // before ReplicaSync: with the flights come the bookings
@ConditionalOnProperty(name = "flightops.messaging.enabled", havingValue = "true")
public class ReferenceCopySync implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ReferenceCopySync.class);

    private final Cluster cluster;
    private final PeerClient peers;
    private final LocalAircraftCopy aircraft;
    private final LocalRouteCopy routes;
    private final long intervalMs;
    private final ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "copy-sync"));

    public ReferenceCopySync(Cluster cluster, PeerClient peers, LocalAircraftCopy aircraft, LocalRouteCopy routes,
                             @Value("${flightops.replication.sync-interval-ms:60000}") long intervalMs) {
        this.cluster = cluster;
        this.peers = peers;
        this.aircraft = aircraft;
        this.routes = routes;
        this.intervalMs = intervalMs;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!cluster.isClustered() || cluster.isQueryOnly()) {   // a query instance takes no bookings
            return;
        }
        syncSafely();
        if (intervalMs > 0) {
            thread.scheduleWithFixedDelay(this::syncSafely, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        }
    }

    /** Number of copies added or updated here. A peer that can't be asked is skipped. */
    public int syncOnce() {
        int changed = 0;
        for (ReferenceCopies copies : peers.getFromEach("/internal/copies", ReferenceCopies.class).values().stream()
                .filter(Objects::nonNull).toList()) {
            changed += (int) copies.aircraft().stream().filter(c -> aircraft.fromPeer(c.data(), c.asOf())).count();
            changed += (int) copies.airports().stream().filter(c -> routes.airportFromPeer(c.data(), c.asOf())).count();
            changed += (int) copies.routes().stream().filter(c -> routes.routeFromPeer(c.data(), c.asOf())).count();
        }
        if (changed > 0) {
            log.info("Copies of aircraft, airports and routes: {} new or updated from the other instances", changed);
        }
        return changed;
    }

    private void syncSafely() {
        try {
            syncOnce();
        } catch (RuntimeException e) {
            log.warn("Could not take over the peers' copies, will retry: {}", e.getMessage());
        }
    }

    @PreDestroy
    void shutdown() {
        thread.shutdownNow();
    }
}
