package com.braify.feature.emaillog.service;

import com.braify.feature.emaillog.model.EmailLog;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Query;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EmailCountsTest {

    MongoTemplate mongo;
    EmailCounts counts;
    static final LocalDateTime CUTOVER = LocalDateTime.of(2026, 8, 9, 10, 0);

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        counts = new EmailCounts(mongo);
        EmailLog first = new EmailLog();
        first.setCreatedAt(CUTOVER);
        when(mongo.findOne(any(Query.class), eq(EmailLog.class), eq("email_logs"))).thenReturn(first);
    }

    void aggregateReturns(String collection, List<Document> rows) {
        when(mongo.aggregate(any(Aggregation.class), eq(collection), eq(Document.class)))
                .thenReturn(new AggregationResults<>(rows, new Document()));
    }

    @Test void monthlyCountIsEverySentLogRowOfTheOrg() {
        when(mongo.count(any(Query.class), eq("email_logs"))).thenReturn(42L);
        LocalDateTime from = LocalDateTime.of(2026, 11, 1, 0, 0);
        assertThat(counts.sentSince("org1", from)).isEqualTo(42);
        verify(mongo).count(argThat((Query q) -> {
            String s = q.toString();
            // only SENT, only this org, from the month start — and NOT limited to a category or to non-CC rows
            return s.contains("SENT") && s.contains("org1") && s.contains("createdAt")
                    && !s.contains("category") && !s.contains("\"cc\"");
        }), eq("email_logs"));
    }

    @Test void allTimeAddsBulkCampaignsFromBeforeLoggingStarted() {
        when(mongo.count(any(Query.class), eq("email_logs"))).thenReturn(1_000L);
        aggregateReturns("bulk_email_jobs", List.of(new Document("_id", null).append("n", 250)));
        assertThat(counts.allTime("org1")).isEqualTo(1_250);
        verify(mongo).aggregate(argThat((Aggregation a) -> a.toString().contains("$lt")
                && a.toString().contains("org1") && a.toString().contains("sentCount")), eq("bulk_email_jobs"), eq(Document.class));
    }

    @Test void allTimeByOrgMergesLoggedAndLegacy() {
        aggregateReturns("email_logs", List.of(new Document("_id", "a").append("n", 10L), new Document("_id", "b").append("n", 3L)));
        aggregateReturns("bulk_email_jobs", List.of(new Document("_id", "a").append("n", 5), new Document("_id", "c").append("n", 7)));
        assertThat(counts.allTimeByOrg()).isEqualTo(Map.of("a", 15L, "b", 3L, "c", 7L));
    }

    @Test void nothingLoggedYetCountsAllBulkHistory() {
        when(mongo.findOne(any(Query.class), eq(EmailLog.class), eq("email_logs"))).thenReturn(null);
        aggregateReturns("bulk_email_jobs", List.of(new Document("_id", null).append("n", 9)));
        assertThat(counts.allTime(null)).isEqualTo(9);
    }

    @Test void ccCopiesOfACampaign() {
        when(mongo.count(any(Query.class), eq("email_logs"))).thenReturn(6L);
        assertThat(counts.ccSentForBulkJob("job1")).isEqualTo(6);
        verify(mongo).count(argThat((Query q) -> q.toString().contains("job1") && q.toString().contains("\"cc\" : true")
                && q.toString().contains("BULK_EMAIL_JOB") && q.toString().contains("SENT")), eq("email_logs"));
    }

    /**
     * Guard: every email the app sends must leave an email_logs row, or it silently drops out of
     * every count. Each EmailDispatcher send must sit inside EmailLogService.recorded(..), except the
     * bulk processor, which writes its rows itself (recordEmailLog: To + one per CC).
     */
    @Test void everyEmailSendIsLogged() throws IOException {
        Path root = Path.of("src/main/java/com/braify");
        Pattern send = Pattern.compile("(?:emailDispatcher|dispatcher)(?:\\.getObject\\(\\))?\\s*\\.\\s*send\\w*\\(");
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String file = f.toString().replace('\\', '/');
                if (file.contains("config/infra/email/")) continue;
                String src = Files.readString(f);
                Matcher m = send.matcher(src);
                while (m.find()) {
                    if (file.endsWith("bulkemail/service/BulkEmailProcessor.java")) {
                        assertThat(src).as("bulk processor must log To + CC").contains("recordEmailLog(job, r, ccRecipients");
                        continue;
                    }
                    String before = src.substring(Math.max(0, m.start() - 900), m.start());
                    assertThat(before).as("unlogged email send in %s", file).contains("recorded(");
                }
            }
        }
    }
}
