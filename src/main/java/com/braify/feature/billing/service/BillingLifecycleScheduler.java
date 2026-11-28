package com.braify.feature.billing.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Hourly: ends expired trials, lapsed subscriptions and manual plans past their planExpiresAt. */
@Slf4j
@Component
@RequiredArgsConstructor
public class BillingLifecycleScheduler {

    private final BillingService billingService;
    private final com.braify.shared.SchedulerLock schedulerLock;
    private final com.braify.feature.support.service.ErrorReporter errorReporter;

    @Scheduled(fixedDelayString = "${app.billing.lifecycle-interval-ms:3600000}", initialDelay = 120_000)
    public void run() {
        // Only one node runs this per interval (multi-instance safe).
        schedulerLock.runLocked("billing-lifecycle", java.time.Duration.ofMinutes(50), () -> {
            try {
                billingService.notifyTrialsEnding();
                int n = billingService.downgradeExpired();
                if (n > 0) log.info("Billing lifecycle: {} organisation(s) moved to Free", n);
            } catch (Exception e) {
                log.error("Billing lifecycle run failed: {}", e.getMessage(), e);
                errorReporter.reportJob("Billing lifecycle", e);
            }
        });
    }
}
