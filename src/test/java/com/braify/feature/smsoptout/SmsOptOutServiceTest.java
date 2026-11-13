package com.braify.feature.smsoptout;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SmsOptOutServiceTest {

    MongoTemplate mongo = mock(MongoTemplate.class);
    SmsOptOutService svc = new SmsOptOutService(mongo);

    @Test
    void stopKeywordsOptOutNormalizedNumber() {
        assertThat(svc.handleInbound("+250 788-123 456", "Stop please")).isEqualTo("OPTED_OUT");
        ArgumentCaptor<SmsOptOut> saved = ArgumentCaptor.forClass(SmsOptOut.class);
        verify(mongo).save(saved.capture());
        assertThat(saved.getValue().getPhone()).isEqualTo("+250788123456");
        assertThat(svc.handleInbound("+250788123456", "unsubscribe")).isEqualTo("OPTED_OUT");
    }

    @Test
    void startKeywordsOptBackIn() {
        assertThat(svc.handleInbound("+250788123456", "START")).isEqualTo("OPTED_IN");
        verify(mongo).remove(any(Query.class), eq(SmsOptOut.class));
    }

    @Test
    void otherMessagesAndBadSendersAreIgnored() {
        assertThat(svc.handleInbound("+250788123456", "thanks, signed it")).isEqualTo("IGNORED");
        assertThat(svc.handleInbound("12345", "STOP")).isEqualTo("IGNORED");   // short code, not E.164
        assertThat(svc.handleInbound(null, "STOP")).isEqualTo("IGNORED");
        verify(mongo, never()).save(any());
    }

    @Test
    void optedOutLookupUsesNormalizedNumber() {
        when(mongo.findById("+250788123456", SmsOptOut.class)).thenReturn(new SmsOptOut());
        assertThat(svc.isOptedOut("+250 788 123 456")).isTrue();
        assertThat(svc.isOptedOut("not a number")).isFalse();
    }
}
