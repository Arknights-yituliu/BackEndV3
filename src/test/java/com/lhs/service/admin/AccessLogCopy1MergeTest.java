package com.lhs.service.admin;

import org.junit.jupiter.api.Assumptions;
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
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 本地合并测试：把 ef.yituliu.cn 的旧日志表 access_log_copy1 合并进 access_log。
 *
 * <p>用法：把当前激活的配置文件切到 dev（测试只加载 JDBC 测试切片，复用其数据源，不启动整个应用），
 * 然后直接运行本类的 {@link #mergeAccessLogCopy1IntoAccessLog()}。
 *
 * <p>规则与 todo/access_log_copy1_merge.sql 保持一致：
 * <ul>
 *   <li>源 ID 映射为 {@code -1 - 原ID}，与主表正数雪花 ID 区分，不改源表、不覆盖主表；</li>
 *   <li>站点固定为 ef.yituliu.cn，自动登记到 access_domain；URL 主机不属于 ef.yituliu.cn 的记录
 *   保留并统一归入缺省桶 domain_id=0（其他域名），site_host 置空；</li>
 *   <li>URL / Referer 去掉查询串，站内路径补齐 https://ef.yituliu.cn，并去掉 URL 末尾斜杠；</li>
 *   <li>用 access_log_copy1_merge_state 记录批次断点，中断后再次运行会从上次位置继续，完成后只复核数量；</li>
 *   <li>合并完成后把源数据涉及的日期重新标记为待汇总（仅当 access_stats_task 表存在）。</li>
 * </ul>
 * 可重复运行；如怀疑导错，先核对数据，不要直接删进度表。
 */
// 只加载 DataSource / JdbcTemplate / 事务自动配置，不加载业务 Bean、@MapperScan、定时任务和 Web 层。
// 用空配置类替代 @SpringBootApplication，避免连带加载 @EnableScheduling；replace=NONE 保留真实数据源。
@JdbcTest
@ContextConfiguration(classes = AccessLogCopy1MergeTest.JdbcSliceConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
// @JdbcTest 默认把测试方法包在会回滚的事务里，这里关闭，让合并的每批事务真实提交、支持断点续跑。
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccessLogCopy1MergeTest {
    @Configuration(proxyBeanMethods = false)
    static class JdbcSliceConfig {
    }

    private static final Logger log = LoggerFactory.getLogger(AccessLogCopy1MergeTest.class);

    private static final String SOURCE_TABLE = "access_log_copy1";
    private static final String TARGET_TABLE = "access_log";
    private static final String STATE_TABLE = "access_log_copy1_merge_state";
    private static final String SITE_HOST = "ef.yituliu.cn";

    /** 每批写入行数，本地测试可比线上脚本更大以减少提交次数 */
    private static final int BATCH_SIZE = 10000;
    /** 批次间暂停毫秒，本地可设为 0；线上低峰脚本原值为 100 */
    private static final long PAUSE_MS = 0;
    /** 合并完成后是否把源数据涉及日期重置为待汇总；仅合并数据不想触发统计重算可设为 false */
    private static final boolean RESET_STATS_TASKS = true;

    @Autowired
    private DataSource dataSource;

    @Test
    void mergeAccessLogCopy1IntoAccessLog() throws Exception {
        long t0 = System.nanoTime();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String database = jdbc.queryForObject("SELECT DATABASE()", String.class);
        String version = jdbc.queryForObject("SELECT VERSION()", String.class);
        log.info("访问日志合并测试：当前数据库={}，MySQL 版本={}", database, version);
        assertNotNull(database, "连接未选定数据库，请检查 dev 数据源 URL");

        Assumptions.assumeTrue(tableExists(jdbc, SOURCE_TABLE),
                "当前数据库 " + database + " 不存在 " + SOURCE_TABLE + "，跳过合并测试");
        assertTrue(tableExists(jdbc, TARGET_TABLE), "当前数据库缺少表 " + TARGET_TABLE);

        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        TransactionTemplate tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        ensureMergeSchema(jdbc);
        log.info("表结构检查完成，耗时 {} ms", elapsedMs(t0));

        long tInit = System.nanoTime();
        State existing = loadState(jdbc);
        if (existing != null) {
            checkResumeState(jdbc, existing);
        }
        final State state = existing != null ? existing : initJob(jdbc, tx);
        log.info("初始化/校验阶段耗时 {} ms", elapsedMs(tInit));

        long loopStart = System.nanoTime();
        long copiedStart = (existing != null ? existing.copiedRows() : 0L);
        long lastId = state.lastId();
        long copied = state.copiedRows();
        int batchNo = 0;
        while (lastId < state.upperId()) {
            final long from = lastId;
            final long[] nextHolder = new long[1];
            final long[] rowsHolder = new long[1];
            final long doneBefore = copied;
            tx.executeWithoutResult(status -> {
                // 非 ef.yituliu.cn 主机的记录保留并统一归入 domain_id=0（其他域名））
                long[] batch = jdbc.queryForObject("""
                        SELECT MAX(id), COUNT(*) FROM (
                            SELECT id FROM access_log_copy1
                            WHERE id > ? AND id <= ? ORDER BY id LIMIT ?
                        ) AS batch_ids
                        """, (rs, n) -> {
                    long max = rs.getLong(1);
                    return new long[]{rs.wasNull() ? -1L : max, rs.getLong(2)};
                }, from, state.upperId(), BATCH_SIZE);
                if (batch == null || batch[0] < 0 || batch[1] == 0) {
                    fail("源表在进度范围 " + from + " .. " + state.upperId() + " 内缺少记录，无法继续");
                }
                long nextId = batch[0];
                long expected = batch[1];

                String insertSql = "INSERT INTO access_log "
                        + "(id, domain_id, site_host, url, ip, region, referer, device, browser, os, user_agent, access_time) "
                        + "SELECT -1 - c.id, "
                        + "CASE WHEN " + efHostCondition("c.url") + " THEN ? ELSE 0 END, "
                        + "CASE WHEN " + efHostCondition("c.url") + " THEN ? ELSE NULL END, "
                        + "TRIM(TRAILING '/' FROM CASE "
                        + " WHEN LEFT(SUBSTRING_INDEX(TRIM(c.url), '?', 1), 2) = '//' "
                        + "   THEN CONCAT('https:', SUBSTRING_INDEX(TRIM(c.url), '?', 1)) "
                        + " WHEN LEFT(SUBSTRING_INDEX(TRIM(c.url), '?', 1), 1) = '/' "
                        + "   THEN CONCAT('https://ef.yituliu.cn', SUBSTRING_INDEX(TRIM(c.url), '?', 1)) "
                        + " ELSE COALESCE(NULLIF(SUBSTRING_INDEX(TRIM(c.url), '?', 1), ''), 'Empty') END), "
                        + "c.ip, c.region, SUBSTRING_INDEX(c.referer, '?', 1), "
                        + "c.device, c.browser, c.os, c.user_agent, c.access_time "
                        + "FROM access_log_copy1 AS c WHERE c.id > ? AND c.id <= ? ORDER BY c.id";
                int inserted = jdbc.update(insertSql, state.domainId(), SITE_HOST, from, nextId);
                if (inserted != expected) {
                    fail("批次 " + from + ".." + nextId + " 写入行数不一致：期望 " + expected + "，实际 " + inserted);
                }
                jdbc.update("UPDATE access_log_copy1_merge_state SET last_id = ?, copied_rows = ? WHERE job_id = 1",
                        nextId, doneBefore + inserted);
                nextHolder[0] = nextId;
                rowsHolder[0] = inserted;
            });
            lastId = nextHolder[0];
            copied += rowsHolder[0];
            batchNo++;
            if (batchNo <= 3 || batchNo % 10 == 0) {
                double seconds = elapsedMs(loopStart) / 1000.0;
                double speed = seconds <= 0 ? 0 : (copied - copiedStart) / seconds;
                log.info("合并进度：{}/{} 行（{}%），已耗时 {} s，平均 {} 行/秒", copied, state.sourceRows(),
                        String.format("%.1f", state.sourceRows() == 0 ? 100.0 : copied * 100.0 / state.sourceRows()),
                        String.format("%.1f", seconds), String.format("%.0f", speed));
            }
            if (PAUSE_MS > 0 && lastId < state.upperId()) {
                Thread.sleep(PAUSE_MS);
            }
        }
        log.info("批量写入完成：本次写入 {} 行，耗时 {} ms", copied - copiedStart, elapsedMs(loopStart));

        // 复核负数 ID 区间与状态断点（不再全表 COUNT 源表，避免大表多次全表扫描）
        long tVerify = System.nanoTime();
        long[] verified = jdbc.queryForObject("""
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN domain_id = ? THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN domain_id = 0 THEN 1 ELSE 0 END), 0)
                FROM access_log WHERE id BETWEEN ? AND ?
                """, (rs, n) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)},
                state.domainId(), -1 - state.upperId(), -1L);
        assertEquals(state.sourceRows(), copied, "状态表 copied_rows 与快照行数不一致");
        assertEquals(state.sourceRows(), verified[0], "access_log 中合并后的负数 ID 行数与源表不一致");
        assertEquals(state.sourceRows(), verified[1] + verified[2],
                "负数 ID 区间中存在既非 " + SITE_HOST + " 也非其他域名(0) 的归属异常行");
        log.info("结果校验耗时 {} ms（ef 行数={}，其他域名行数={}）",
                elapsedMs(tVerify), verified[1], verified[2]);

        int requeued = state.requeuedDays();
        if (RESET_STATS_TASKS && !"DONE".equals(state.status())) {
            long tRequeue = System.nanoTime();
            requeued = requeueStatsDays(jdbc, tx);
            log.info("重置统计任务耗时 {} ms", elapsedMs(tRequeue));
        }

        // 合并完成后再补部署计划要求的 access_log 复合索引，避免写入阶段逐行维护索引拖慢合并
        long tIndex = System.nanoTime();
        ensureTargetIndexes(jdbc);
        log.info("目标表索引检查/创建耗时 {} ms", elapsedMs(tIndex));

        log.info("""

                ===================== 合并完成 =====================
                数据库: {} / MySQL {}
                域名: {} (domain_id={})
                源表行数: {}
                已复制行数: {}
                校验行数(负数ID区间): {}（ef={}，其他主机归入其他域名domain_id=0={}）
                重新排队日期数: {}
                总耗时: {} ms
                ====================================================
                """, database, version, SITE_HOST, state.domainId(),
                state.sourceRows(), copied, verified[0], verified[1], verified[2], requeued, elapsedMs(t0));
    }

    /** URL 属于 ef.yituliu.cn：绝对 URL 主机必须是 ef.yituliu.cn，或为站内路径/空值等非绝对地址。 */
    private static String efHostCondition(String urlColumn) {
        return "(NOT (LOWER(TRIM(" + urlColumn + ")) REGEXP '^(https?:)?//'"
                + " AND LOWER(TRIM(" + urlColumn + ")) NOT REGEXP '^(https?:)?//ef[.]yituliu[.]cn[.]?(:[0-9]+)?([/?#]|$)'))";
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    // ---------------------------------------------------------------- 表结构准备

    private void ensureMergeSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_domain (
                  id INT UNSIGNED NOT NULL AUTO_INCREMENT,
                  domain VARCHAR(253) NOT NULL,
                  first_seen DATETIME NOT NULL,
                  last_seen DATETIME NOT NULL,
                  PRIMARY KEY (id),
                  UNIQUE KEY uk_domain (domain)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_log_copy1_merge_state (
                  job_id TINYINT NOT NULL PRIMARY KEY,
                  domain_id INT UNSIGNED NOT NULL,
                  upper_id BIGINT NOT NULL,
                  last_id BIGINT NOT NULL DEFAULT -1,
                  source_rows BIGINT NOT NULL,
                  copied_rows BIGINT NOT NULL DEFAULT 0,
                  requeued_days INT NOT NULL DEFAULT 0,
                  status VARCHAR(12) NOT NULL DEFAULT 'RUNNING',
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                ) ENGINE=InnoDB
                """);
        ensureColumn(jdbc, TARGET_TABLE, "domain_id", "INT UNSIGNED DEFAULT NULL COMMENT '域名ID，NULL 待回填，0 其他域名'");
        ensureColumn(jdbc, TARGET_TABLE, "site_host", "VARCHAR(253) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT '访问页面主机名'");
        AccessTestSupport.ensureDefaultDomain(jdbc);
    }

    private void ensureColumn(JdbcTemplate jdbc, String table, String column, String definition) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
                """, Integer.class, table, column);
        if (count == null || count == 0) {
            log.info("补充字段 {}.{}", table, column);
            jdbc.execute("ALTER TABLE `" + table + "` ADD COLUMN `" + column + "` " + definition);
        }
    }

    /** 仅当源表 device 实际最长值超出主表列宽时才扩容，避免无谓的 ALTER TABLE。 */
    private void ensureDeviceWidth(JdbcTemplate jdbc, int maxDeviceLength) {
        Integer width = jdbc.queryForObject("""
                SELECT character_maximum_length FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? AND column_name = 'device'
                """, Integer.class, TARGET_TABLE);
        if (width == null || maxDeviceLength <= width) {
            return;
        }
        int targetWidth = Math.max(50, maxDeviceLength);
        log.info("扩容 {}.device：{} -> {}（源表最长 {}）", TARGET_TABLE, width, targetWidth, maxDeviceLength);
        jdbc.execute("ALTER TABLE `" + TARGET_TABLE + "` MODIFY COLUMN `device` VARCHAR(" + targetWidth
                + ") DEFAULT NULL COMMENT '设备类型', ALGORITHM=INPLACE, LOCK=NONE");
    }

    /**
     * 补齐部署计划 access_domain_upgrade.sql 中 access_log 的 4 个复合索引。
     * 与升级 SQL 一样按列顺序前缀检查，已存在同前缀索引则跳过。
     */
    private void ensureTargetIndexes(JdbcTemplate jdbc) {
        record IndexDef(String name, String columns, String prefix) {}
        List<IndexDef> defs = List.of(
                new IndexDef("idx_access_time_ip", "access_time, ip", "access_time,ip,"),
                new IndexDef("idx_ip_access_time", "ip, access_time", "ip,access_time,"),
                new IndexDef("idx_domain_time_ip", "domain_id, access_time, ip", "domain_id,access_time,ip,"),
                new IndexDef("idx_domain_ip_time", "domain_id, ip, access_time", "domain_id,ip,access_time,"));
        List<String> existing = jdbc.query("""
                SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index)
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = ? AND index_type = 'BTREE'
                GROUP BY index_name
                """, (rs, n) -> rs.getString(1), TARGET_TABLE);
        List<String> adds = new ArrayList<>();
        for (IndexDef d : defs) {
            boolean covered = existing.stream().anyMatch(c -> c != null && (c + ",").startsWith(d.prefix));
            if (!covered) {
                adds.add("ADD INDEX `" + d.name + "` (" + d.columns + ")");
            }
        }
        if (adds.isEmpty()) {
            log.info("access_log 复合索引已齐全，无需创建");
            return;
        }
        log.info("合并完成后补齐 access_log 缺失索引（{} 个），大表创建索引可能耗时较长：{}", adds.size(), adds);
        jdbc.execute("ALTER TABLE `" + TARGET_TABLE + "` " + String.join(", ", adds)
                + ", ALGORITHM=INPLACE, LOCK=NONE");
        log.info("access_log 索引补齐完成");
    }

    private boolean tableExists(JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = ?
                """, Integer.class, table);
        return count != null && count > 0;
    }

    // ---------------------------------------------------------------- 状态与首次校验

    private record State(long domainId, long upperId, long lastId, long sourceRows,
                         long copiedRows, int requeuedDays, String status) {}

    private State loadState(JdbcTemplate jdbc) {
        List<State> rows = jdbc.query("""
                SELECT domain_id, upper_id, last_id, source_rows, copied_rows, requeued_days, status
                FROM access_log_copy1_merge_state WHERE job_id = 1
                """, (rs, n) -> new State(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getLong(4), rs.getLong(5), rs.getInt(6), rs.getString(7)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private State initJob(JdbcTemplate jdbc, TransactionTemplate tx) {
        // 一次全表扫描同时完成行数/ID/时间范围/字段宽度/URL 归属/路径长度校验，避免大表反复全扫
        // 全部记录都保留：URL 属于 ef.yituliu.cn 的写入 ef 域名；其他主机的记录归入 domain_id=0（其他域名）
        String ef = efHostCondition("url");
        String statsSql = "SELECT COUNT(*), MIN(id), MAX(id),"
                + " COALESCE(SUM(CASE WHEN " + ef + " THEN 1 ELSE 0 END), 0),"
                + " COALESCE(SUM(CASE WHEN " + ef + " THEN 0 ELSE 1 END), 0),"
                + " MIN(CASE WHEN " + ef + " THEN access_time END),"
                + " MAX(CASE WHEN " + ef + " THEN access_time END),"
                + " COALESCE(MAX(CHAR_LENGTH(device)), 0),"
                + " COALESCE(SUM(CASE WHEN LEFT(TRIM(url), 1) = '/'"
                + "   AND CHAR_LENGTH(SUBSTRING_INDEX(TRIM(url), '?', 1))"
                + "   + IF(LEFT(TRIM(url), 2) = '//', 6, CHAR_LENGTH('https://ef.yituliu.cn')) > 500"
                + "   THEN 1 ELSE 0 END), 0)"
                + " FROM access_log_copy1";
        SourceStats stats = jdbc.queryForObject(statsSql, (rs, n) -> {
            Timestamp minTs = rs.getTimestamp(6);
            Timestamp maxTs = rs.getTimestamp(7);
            return new SourceStats(rs.getLong(1), rs.getLong(4), rs.getLong(5),
                    rs.getObject(2, Long.class), rs.getObject(3, Long.class),
                    minTs == null ? null : minTs.toLocalDateTime(),
                    maxTs == null ? null : maxTs.toLocalDateTime(),
                    rs.getInt(8), rs.getLong(9));
        });
        if (stats == null || stats.totalRows == 0 || stats.minId == null || stats.maxId == null) {
            fail("源表 access_log_copy1 为空，无法合并");
        }
        if (stats.minId < 0) {
            fail("源表存在负数 id（最小 " + stats.minId + "），停止合并");
        }
        Long negativeRows = jdbc.queryForObject("SELECT COUNT(*) FROM access_log WHERE id < 0", Long.class);
        if (negativeRows != null && negativeRows > 0) {
            fail("access_log 中已存在负数 id 记录（" + negativeRows + " 条），可能此前已用相同映射导入过，请先核对");
        }
        if (stats.tooLongPath > 0) {
            fail("access_log_copy1 中有 " + stats.tooLongPath + " 条站内路径补全域名后超过 500 字符，无法写入 access_log.url");
        }
        if (stats.efRows == 0 || stats.minTime == null || stats.maxTime == null) {
            fail("源表 access_log_copy1 中没有 URL 属于 ef.yituliu.cn 的记录，无法登记域名");
        }
        if (stats.otherRows > 0) {
            log.info("源表 access_log_copy1 共 {} 行：其中 {} 条 URL 属于 ef.yituliu.cn，{} 条其他主机记录保留并统一归入其他域名 domain_id=0",
                    stats.totalRows, stats.efRows, stats.otherRows);
        }

        ensureDeviceWidth(jdbc, stats.deviceLength);

        final LocalDateTime firstTime = stats.minTime;
        final LocalDateTime lastTime = stats.maxTime;
        final long sourceRows = stats.totalRows;
        final long upperId = stats.maxId;
        final long[] domainHolder = new long[1];

        tx.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO access_domain (domain, first_seen, last_seen) VALUES (?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                        first_seen = LEAST(first_seen, ?), last_seen = GREATEST(last_seen, ?)
                    """, SITE_HOST, firstTime, lastTime, firstTime, lastTime);
            Long domainId = jdbc.queryForObject(
                    "SELECT id FROM access_domain WHERE domain = ?", Long.class, SITE_HOST);
            if (domainId == null) {
                fail("access_domain 中未找到 " + SITE_HOST);
            }
            Long overlap = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM access_log
                    WHERE domain_id = ? AND access_time BETWEEN ? AND ?
                    """, Long.class, domainId, firstTime, lastTime);
            if (overlap != null && overlap > 0) {
                fail("access_log 中已存在 " + overlap + " 条 " + SITE_HOST
                        + " 在该时间范围内的记录，疑似重复导入或时间重叠，请先核对");
            }
            jdbc.update("""
                    INSERT INTO access_log_copy1_merge_state (job_id, domain_id, upper_id, source_rows)
                    VALUES (1, ?, ?, ?)
                    """, domainId, upperId, sourceRows);
            domainHolder[0] = domainId;
        });

        log.info("首次运行校验通过：源表总 {} 行（ef {} 行，其他域名 {} 行），id {}..{}，ef 时间 {} ~ {}，域名 {} -> domain_id={}",
                stats.totalRows, stats.efRows, stats.otherRows, stats.minId, upperId, firstTime, lastTime,
                SITE_HOST, domainHolder[0]);
        return new State(domainHolder[0], upperId, -1L, sourceRows, 0L, 0, "RUNNING");
    }

    private record SourceStats(long totalRows, long efRows, long otherRows,
                               Long minId, Long maxId, LocalDateTime minTime,
                               LocalDateTime maxTime, int deviceLength, long tooLongPath) {}

    private void checkResumeState(JdbcTemplate jdbc, State state) {
        Long domainExists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM access_domain WHERE id = ? AND domain = ?",
                Long.class, state.domainId(), SITE_HOST);
        if (domainExists == null || domainExists == 0) {
            fail("进度表中的域名不存在或已变化（domain_id=" + state.domainId() + "），请停止并核对");
        }
        Long sourceMax = jdbc.queryForObject("SELECT MAX(id) FROM " + SOURCE_TABLE, Long.class);
        if (!Objects.equals(sourceMax, state.upperId())) {
            fail("源表 access_log_copy1 的 MAX(id) 已变化（快照=" + state.upperId()
                    + "，当前=" + sourceMax + "），请确认源表未继续写入");
        }
        log.info("检测到已有进度：status={}，last_id={}，copied_rows={}/{}，继续合并",
                state.status(), state.lastId(), state.copiedRows(), state.sourceRows());
    }

    // ---------------------------------------------------------------- 统计任务重新排队

    private int requeueStatsDays(JdbcTemplate jdbc, TransactionTemplate tx) {
        if (!tableExists(jdbc, "access_stats_task")) {
            log.info("未找到 access_stats_task 表，跳过统计任务重置");
            jdbc.update("UPDATE access_log_copy1_merge_state SET status = 'DONE' WHERE job_id = 1");
            return 0;
        }
        List<LocalDate> days = jdbc.query(
                "SELECT DISTINCT DATE(access_time) FROM " + SOURCE_TABLE + " ORDER BY 1",
                (rs, n) -> rs.getDate(1).toLocalDate());
        final int[] requeued = new int[1];
        tx.executeWithoutResult(status -> {
            for (int i = 0; i < days.size(); i += 500) {
                List<LocalDate> chunk = days.subList(i, Math.min(i + 500, days.size()));
                String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
                requeued[0] += jdbc.update("""
                        UPDATE access_stats_task
                        SET status = 'PENDING', finished_at = NULL, error_message = NULL
                        WHERE task_type = 'DAY' AND stat_day IN ("""
                                + placeholders + ") AND status IN ('SUCCESS', 'FAILED')",
                        chunk.toArray());
            }
            log.info("已标记 {} 个日期待手动汇总", requeued[0]);
            jdbc.update("""
                    UPDATE access_log_copy1_merge_state
                    SET status = 'DONE', requeued_days = ? WHERE job_id = 1
                    """, requeued[0]);
        });
        return requeued[0];
    }
}
