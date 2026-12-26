package com.tomatolive.dispatch;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue dispatchQueue;
    private final DispatchService dispatchService;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    public DispatchWorker(DispatchQueue dispatchQueue, DispatchService dispatchService) {
        this.dispatchQueue = dispatchQueue;
        this.dispatchService = dispatchService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            dispatchService.recoverOnStartup();
        } catch (Exception e) {
            log.warn("Startup recovery failed: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 500)
    public void pollJobs() {
        List<String> jobs = dispatchQueue.claimDueJobs(10);
        for (String job : jobs) {
            pool.submit(() -> runJob(job));
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void reconcile() {
        dispatchService.reconcileAwaitingOrders();
    }

    private void runJob(String job) {
        try {
            if (job.startsWith("DISPATCH:")) {
                UUID orderId = UUID.fromString(job.substring("DISPATCH:".length()));
                dispatchService.processDispatch(orderId);
            } else if (job.startsWith("EXPIRE:")) {
                String[] parts = job.split(":");
                UUID offerId = UUID.fromString(parts[1]);
                UUID orderId = UUID.fromString(parts[2]);
                dispatchService.processExpiry(offerId, orderId);
            }
        } catch (Exception e) {
            log.error("Dispatch job failed for {}: {}", job, e.getMessage(), e);
        }
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdown();
    }
}

