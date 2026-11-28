package com.braify.shared;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Runs a task on the default async executor. Use {@link #runOrInline} from request handlers that
 * must answer before slow / timing-revealing work (lookups, email sends) finishes.
 */
@Slf4j
@Component
public class AsyncRunner {

    private final org.springframework.beans.factory.ObjectProvider<com.braify.feature.support.service.ErrorReporter> errorReporter;

    public AsyncRunner(org.springframework.beans.factory.ObjectProvider<com.braify.feature.support.service.ErrorReporter> errorReporter) {
        this.errorReporter = errorReporter;
    }

    @Async
    public void run(Runnable task) {
        try {
            task.run();
        } catch (Exception e) {
            log.warn("Async task failed: {}", e.getMessage(), e);
            var reporter = errorReporter.getIfAvailable();
            if (reporter != null) reporter.reportJob("Background task", e);
        }
    }

    /** Submits through {@code self} (the Spring proxy) and falls back to inline if the pool is full. */
    public static void runOrInline(AsyncRunner self, Runnable task) {
        try {
            self.run(task);
        } catch (TaskRejectedException e) {
            log.warn("Async pool full — running inline");
            task.run();
        }
    }
}
