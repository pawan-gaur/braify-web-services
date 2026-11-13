package com.braify.feature.smsoptout;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/** A phone number (E.164) that replied STOP — no SMS is sent to it until it replies START. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "sms_opt_outs")
public class SmsOptOut {
    @Id
    private String phone;
    private String keyword;
    private LocalDateTime createdAt;
}
