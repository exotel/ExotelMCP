package com.example.mcp_api.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** VO-6436: sms_callbacks rows (destination numbers) are deleted after the retention period. */
class SmsCallbackRetentionTest {

    private static JdbcTemplate db(String name) {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE sms_callbacks (id BIGINT PRIMARY KEY, sms_sid VARCHAR(64), to_number VARCHAR(20), "
                + "created_at TIMESTAMP(6) WITH TIME ZONE)");
        return jdbc;
    }

    private static void row(JdbcTemplate jdbc, long id, String sid, Instant createdAt) {
        jdbc.update("INSERT INTO sms_callbacks (id, sms_sid, to_number, created_at) VALUES (?, ?, '09999999999', ?)",
                id, sid, createdAt == null ? null : Timestamp.from(createdAt));
    }

    private static List<String> sids(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT sms_sid FROM sms_callbacks ORDER BY id", String.class);
    }

    @Test
    void purgeDeletesRowsOlderThanTheRetentionAndLegacyRowsWithoutATimestamp() {
        JdbcTemplate jdbc = db("vo6436_retention");
        Instant now = Instant.now();
        row(jdbc, 1, "OLD", now.minus(Duration.ofDays(8)));
        row(jdbc, 2, "LEGACY", null);
        row(jdbc, 3, "RECENT", now.minus(Duration.ofDays(6)));
        row(jdbc, 4, "NEW", now);

        new SmsCallbackRetention(jdbc, 7).purge();
        assertEquals(List.of("RECENT", "NEW"), sids(jdbc));

        new SmsCallbackRetention(jdbc, 1).purge();
        assertEquals(List.of("NEW"), sids(jdbc));
    }

    @Test
    void deleteOlderThanReturnsTheCountAndKeepsRowsAtOrAfterTheCutoff() {
        JdbcTemplate jdbc = db("vo6436_retention_cutoff");
        Instant cutoff = Instant.parse("2026-12-01T00:00:00Z");
        row(jdbc, 1, "BEFORE", cutoff.minusSeconds(1));
        row(jdbc, 2, "AT", cutoff);
        row(jdbc, 3, "AFTER", cutoff.plusSeconds(1));
        assertEquals(1, new SmsCallbackRetention(jdbc, 7).deleteOlderThan(cutoff));
        assertEquals(List.of("AT", "AFTER"), sids(jdbc));
    }

    @Test
    void retentionBelowOneDayIsRejected() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:vo6436_bad;DB_CLOSE_DELAY=-1", "sa", ""));
        assertThrows(IllegalArgumentException.class, () -> new SmsCallbackRetention(jdbc, 0));
    }

    @Test
    void aMissingTableDoesNotThrowFromTheScheduledRun() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:vo6436_empty;DB_CLOSE_DELAY=-1", "sa", ""));
        assertDoesNotThrow(() -> new SmsCallbackRetention(jdbc, 7).purge());
    }
}
