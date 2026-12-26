package dev.tapri.dispatch.dispatch;

import dev.tapri.dispatch.riders.LocationStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Workers and sweepers. Run in-process; set WORKERS=false for API-only replicas.
 * @Scheduled uses fixedDelay so a slow run never overlaps with itself.
 */
@Component
@ConditionalOnProperty(name = "tapri.workers", havingValue = "true", matchIfMissing = true)
public class Background {
    private static final Logger log = LoggerFactory.getLogger(Background.class);
    private static final int WORKERS = 2;

    private final DispatchQueue queue;
    private final DispatchService dispatch;
    private final LocationStore locations;
    private volatile boolean running = true;

    public Background(DispatchQueue queue, DispatchService dispatch, LocationStore locations) {
        this.queue = queue;
        this.dispatch = dispatch;
        this.locations = locations;
    }

    @PostConstruct
    void start() {
        for (int i = 0; i < WORKERS; i++) {
            Thread t = new Thread(this::loop, "dispatch-worker-" + i);
            t.setDaemon(true);
            t.start();
        }
    }

    @PreDestroy
    void stop() {
        running = false;
    }

    private void loop() {
        while (running) {
            try {
                UUID id = queue.poll();
                if (id != null) dispatch.dispatchOrder(id);
            } catch (Exception e) {
                log.error("dispatch worker: {}", e.getMessage());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    @Scheduled(fixedDelay = 2000)
    void expire() {
        try {
            dispatch.expireOffers();
        } catch (Exception e) {
            log.error("offer-expiry: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15000)
    void housekeeping() {
        try {
            dispatch.reconcileReadyOrders();
            List<String> gone = locations.sweepOffline();
            if (!gone.isEmpty()) log.info("{} riders went offline", gone.size());
        } catch (Exception e) {
            log.error("housekeeping: {}", e.getMessage());
        }
    }
}
