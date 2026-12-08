package com.example.mcp_api.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

/**
 * VO-6436: sms_callbacks holds destination numbers (exotel_sms_get_delivery_status looks messages up by number), so
 * rows are kept only for exotel.callbacks.retention-days (default 7). Rows without created_at were written before
 * this column existed (with the old MD5 owner id, which no longer matches) and are removed on the first run.
 */
@Component
@EnableScheduling
public class SmsCallbackRetention {

    private static final Logger logger = LoggerFactory.getLogger(SmsCallbackRetention.class);

    private final JdbcTemplate jdbc;
    private final int retentionDays;

    public SmsCallbackRetention(JdbcTemplate jdbc, @Value("${exotel.callbacks.retention-days:7}") int retentionDays) {
        if (retentionDays < 1) {
            throw new IllegalArgumentException("exotel.callbacks.retention-days must be at least 1, got " + retentionDays);
        }
        this.jdbc = jdbc;
        this.retentionDays = retentionDays;
    }

    @Scheduled(initialDelayString = "${exotel.callbacks.retention-initial-delay-ms:60000}",
               fixedDelayString = "${exotel.callbacks.retention-interval-ms:3600000}")
    public void purge() {
        try {
            int deleted = deleteOlderThan(Instant.now().minus(Duration.ofDays(retentionDays)));
            if (deleted > 0) {
                logger.info("Deleted {} sms_callbacks rows older than {} days", deleted, retentionDays);
            }
        } catch (Exception e) {
            logger.warn("sms_callbacks retention run failed: {}", e.toString());
        }
    }

    /** Deletes rows created before the cutoff, and rows with no created_at (written by earlier versions). */
    int deleteOlderThan(Instant cutoff) {
        return jdbc.update("DELETE FROM sms_callbacks WHERE created_at IS NULL OR created_at < ?", Timestamp.from(cutoff));
    }
}
