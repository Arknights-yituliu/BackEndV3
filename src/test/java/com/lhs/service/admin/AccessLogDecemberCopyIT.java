package com.lhs.service.admin;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 手动运行 copyDecember2026，将当前数据库 access_log 中 2026 年 12 月的记录复制到 access_log_12。
 * 每小时独立提交，保留源表，重跑只补缺失 ID。复制期间请勿清理源数据。
 * 使用 IT 后缀，避免常规 mvn test 触发真实写入。
 */
@JdbcTest
@ContextConfiguration(classes = AccessLogDecemberCopyIT.JdbcSliceConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccessLogDecemberCopyIT {
    @Configuration(proxyBeanMethods = false)
    static class JdbcSliceConfig {}

    private static final Logger log = LoggerFactory.getLogger(AccessLogDecemberCopyIT.class);
    private static final LocalDateTime START = LocalDateTime.of(2026, 12, 1, 0, 0);
    private static final LocalDateTime END = START.plusMonths(1);

    @Test
    void copyDecember2026(@Autowired DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        log.info("准备复制 2026 年 12 月访问日志，数据库={}", jdbc.queryForObject("SELECT DATABASE()", String.class));
        jdbc.execute("CREATE TABLE IF NOT EXISTS access_log_12 LIKE access_log");
        copyRows(dataSource);
    }

    static long copyRows(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // 兼容尚未增加域名字段的旧库，同时防止已有目标表列顺序不同导致写错列。
        assertArrayEquals(jdbc.queryForRowSet("SELECT * FROM access_log WHERE 1=0").getMetaData().getColumnNames(),
                jdbc.queryForRowSet("SELECT * FROM access_log_12 WHERE 1=0").getMetaData().getColumnNames(),
                "两表列名或顺序不一致，已停止复制");
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        long copied = 0;
        for (LocalDateTime day = START; day.isBefore(END); day = day.plusDays(1)) {
            long daily = 0;
            for (int hour = 0; hour < 24; hour++) {
                LocalDateTime from = day.plusHours(hour);
                daily += tx.execute(status -> jdbc.update("""
                        INSERT INTO access_log_12
                        SELECT s.* FROM access_log s
                        LEFT JOIN access_log_12 t ON t.id = s.id
                        WHERE s.access_time >= ? AND s.access_time < ? AND t.id IS NULL
                        """, from, from.plusHours(1)));
            }
            copied += daily;
            log.info("{} 新增 {} 行，本次累计复制 {} 行", day.toLocalDate(), daily, copied);
        }

        // 一次查询核对同一快照中的源记录和目标记录，不把日志明细读入 JVM。
        long matched = jdbc.queryForObject("""
                SELECT COUNT(*), COUNT(t.id)
                FROM access_log s LEFT JOIN access_log_12 t ON t.id = s.id AND t.access_time = s.access_time
                WHERE s.access_time >= ? AND s.access_time < ?
                """, (rs, n) -> {
            assertEquals(rs.getLong(1), rs.getLong(2), "有未复制的记录，请重跑补齐。若仍失败，请检查同 ID 的访问时间冲突");
            return rs.getLong(2);
        }, START, END);
        log.info("access_log_12 复制完成，本次新增 {} 行，按 ID 和访问时间核对通过 {} 行", copied, matched);
        return copied;
    }
}
