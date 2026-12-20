package com.lhs.service.admin;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AccessLogDecemberCopyTest {
    @Test
    void copiesOnlyDecemberAndCanResumeWithoutOverwritingRows() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var keepAlive = db.getConnection()) {
            JdbcTemplate jdbc = new JdbcTemplate(db);
            for (String table : List.of("access_log", "access_log_12")) {
                jdbc.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, access_time DATETIME(6), url VARCHAR(100))");
            }
            jdbc.update("""
                    INSERT INTO access_log VALUES
                      (1, '2026-11-30 23:59:59', '/nov'),
                      (-2, '2026-12-01 00:00:00', '/start'),
                      (3, '2026-12-01 01:00:00', NULL),
                      (4, '2026-12-31 23:59:59.999999', '/end'),
                      (5, '2027-01-01 00:00:00', '/jan'),
                      (6, NULL, '/no-time')
                    """);
            assertEquals(3, AccessLogDecemberCopyIT.copyRows(db));
            assertEquals(List.of(-2L, 3L, 4L), jdbc.queryForList("SELECT id FROM access_log_12 ORDER BY id", Long.class));
            assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM access_log", Integer.class));
            assertEquals(0, AccessLogDecemberCopyIT.copyRows(db));

            jdbc.update("UPDATE access_log SET url='/changed' WHERE id=-2");
            jdbc.update("INSERT INTO access_log VALUES (7, '2026-12-12 03:45:00', '/late')");
            assertEquals(1, AccessLogDecemberCopyIT.copyRows(db));
            assertEquals("/start", jdbc.queryForObject("SELECT url FROM access_log_12 WHERE id=-2", String.class));
            assertEquals("/late", jdbc.queryForObject("SELECT url FROM access_log_12 WHERE id=7", String.class));

            jdbc.update("UPDATE access_log_12 SET access_time='2025-12-12 03:45:00' WHERE id=7");
            assertThrows(AssertionError.class, () -> AccessLogDecemberCopyIT.copyRows(db));
        }
    }
}
