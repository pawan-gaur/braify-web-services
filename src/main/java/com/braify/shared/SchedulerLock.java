package com.braify.shared;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Cluster-wide "only one node runs this job" guard for {@code @Scheduled} tasks (collection
 * {@code scheduler_locks}). A node claims the job with one conditional upsert; the lease is not
 * released early, so with a lease a little shorter than the schedule interval the job runs at
 * most once per interval across all nodes — and never twice at the same time.
 *
 * <p>On a single server this costs one tiny write per run and changes nothing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SchedulerLock {

    private static final String COLLECTION = "scheduler_locks";
    private static final String NODE = ManagementFactory.getRuntimeMXBean().getName();   // pid@host

    private final MongoTemplate mongoTemplate;

    /** Runs {@code task} if this node wins the lease for {@code job}; otherwise skips it. */
    public boolean runLocked(String job, Duration lease, Runnable task) {
        if (!claim(job, lease)) {
            log.debug("Scheduled job '{}' skipped — another node holds the lease", job);
            return false;
        }
        task.run();
        return true;
    }

    boolean claim(String job, Duration lease) {
        LocalDateTime now = LocalDateTime.now();
        Query free = new Query(new Criteria().andOperator(
                Criteria.where("_id").is(job),
                new Criteria().orOperator(Criteria.where("lockedUntil").lte(now),
                                          Criteria.where("lockedUntil").exists(false))));
        try {
            mongoTemplate.findAndModify(free,
                    new Update().set("lockedUntil", now.plus(lease)).set("lockedAt", now).set("lockedBy", NODE),
                    FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, COLLECTION);
            return true;
        } catch (DuplicateKeyException held) {
            return false;   // the row exists and its lease hasn't expired
        } catch (Exception e) {
            // Never stop the job because the lock store hiccuped — single-node is the normal setup.
            log.warn("Scheduler lock for '{}' unavailable ({}); running anyway", job, e.getMessage());
            return true;
        }
    }
}
