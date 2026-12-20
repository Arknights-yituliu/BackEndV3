package com.lhs.service.admin;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static com.lhs.service.admin.AccessStatsTask.COUNTS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 本地回填访问统计测试：从 2026-12-19（含）开始往前，回填过去一年（2025-12-20 ~ 2026-12-19）的统计结果。
 *
 * <p>用法：把当前激活的配置文件切到 dev，直接运行 {@link #backfillPastYearStats()}。
 * 只加载 JDBC 测试切片，不启动整个应用；不加载大表到 JVM：聚合全部由 MySQL
 * {@code INSERT ... SELECT ... GROUP BY} 完成，按天一个短事务分批提交，Java 侧最多持有 1000 行用于补域名，
 * 避免 OOM。
 *
 * <p>统计口径与 {@link AccessStatsTask#aggregate} 保持一致：
 * access_stats_daily / hourly / page_daily / dimension_daily 以及全站去重表 access_stats_global，
 * 补算前先清理当天旧结果，成功后写入 access_stats_task（DAY + SUCCESS）。
 * 只给 domain_id IS NULL 的记录补域名。
 */
// 只加载 DataSource / JdbcTemplate / 事务自动配置，不启动业务 Bean、@MapperScan、定时任务和 Web 层
@JdbcTest
@ContextConfiguration(classes = AccessStatsBackfill1Test.JdbcSliceConfig.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
// @JdbcTest 默认包一层会回滚的事务，这里关掉，让每天的统计事务真实提交、支持中断后续跑
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AccessStatsBackfill1Test {
    @Configuration(proxyBeanMethods = false)
    static class JdbcSliceConfig {
    }

    private static final Logger log = LoggerFactory.getLogger(AccessStatsBackfill1Test.class);

    /** 最新一天（含），从这里开始往前回填 */
    private static final LocalDate END_DAY = LocalDate.of(2026, 12, 19);
    /** 一年前同日（含）；2026-12-20 往前一年为 2025-12-20 */
    private static final LocalDate START_DAY = LocalDate.of(2026, 11, 30);
    /** 已成功的日期只补缺失的全站汇总（支持中断后续跑）；改为 false 则强制全部重算 */
    private static final boolean SKIP_SUCCEEDED_DAYS = true;
    /** 每天之间的暂停毫秒，本地可保持 0 */
    private static final long DAY_PAUSE_MS = 0;
    /** 单日失败后是否立即停止整个回填 */
    private static final boolean STOP_ON_ERROR = false;
    /** 补域名时每批读取的行数，限制 Java 内存占用 */
    private static final int DOMAIN_BATCH_SIZE = 1000;
    /** 单日事务遇到死锁/锁等待超时时的最大重试次数（每次重试会重跑当天事务） */
    private static final int MAX_LOCK_RETRIES = 5;
    /** 锁冲突重试的基础退避毫秒，第 n 次重试等待 n * 该值 */
    private static final long LOCK_RETRY_BACKOFF_MS = 500;

    private static final String RANGE = " FROM access_log WHERE access_time >= ? AND access_time < ? ";
    private static final List<String> STAT_TABLES = List.of(
            "access_stats_daily", "access_stats_hourly", "access_stats_dimension_daily",
            "access_stats_page_daily");

    @Autowired
    private DataSource dataSource;

    @Test
    void backfillPastYearStats() throws Exception {
        long t0 = System.nanoTime();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        String database = jdbc.queryForObject("SELECT DATABASE()", String.class);
        String version = jdbc.queryForObject("SELECT VERSION()", String.class);
        assertNotNull(database, "连接未选定数据库，请检查 dev 数据源 URL");
        log.info("访问统计回填：当前数据库={}，MySQL={}，日期范围 {} ~ {}（从 {} 往前）",
                database, version, START_DAY, END_DAY, END_DAY);

        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
        TransactionTemplate tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        log.info("步骤 1/2：检查/创建统计相关表结构 ...");
        ensureStatsSchema(jdbc);
        log.info("统计表结构就绪。步骤 2/2：检查 access_time 索引 ...");
        ensureAccessTimeIndex(jdbc);
        log.info("准备完成，开始按天回填（从 {} 往前到 {}，共 {} 天）", END_DAY, START_DAY,
                ChronoUnit.DAYS.between(START_DAY, END_DAY) + 1);

        int totalDays = (int) ChronoUnit.DAYS.between(START_DAY, END_DAY) + 1;
        int index = 0;
        int successDays = 0;
        int skippedDays = 0;
        int failedDays = 0;
        long totalPv = 0;
        int lockRetries = 0;
        boolean stop = false;

        for (LocalDate day = END_DAY; !day.isBefore(START_DAY); day = day.minusDays(1)) {
            index++;
            Mode mode = modeFor(jdbc, day);
            if (mode == Mode.SKIP) {
                skippedDays++;
                log.info("[{}/{}] {} 已成功，跳过", index, totalDays, day);
                continue;
            }
            long dayStart = System.nanoTime();
            boolean dayDone = false;
            boolean dayFailed = false;
            int attempt = 0;
            while (!dayDone) {
                attempt++;
                try {
                    long pv = backfillDay(jdbc, tx, day, mode);
                    successDays++;
                    totalPv += pv;
                    log.info("[{}/{}] {} 完成：PV={}，耗时={}ms，成功={}，跳过={}，失败={}，JVM已用={}MB",
                            index, totalDays, day, pv, elapsedMs(dayStart), successDays, skippedDays, failedDays, usedHeapMb());
                    dayDone = true;
                } catch (RuntimeException ex) {
                    if (isTransientLockFailure(ex) && attempt <= MAX_LOCK_RETRIES) {
                        lockRetries++;
                        long backoff = LOCK_RETRY_BACKOFF_MS * attempt;
                        log.warn("[{}/{}] {} 遇到锁冲突/死锁（第 {} 次），当天事务已回滚，{} ms 后重试：{}",
                                index, totalDays, day, attempt, backoff, shortError(ex));
                        Thread.sleep(backoff);
                        continue;
                    }
                    dayFailed = true;
                    dayDone = true;
                    failedDays++;
                    String message = shortError(ex);
                    try {
                        // 单独补全站统计失败时保留已发布的域名报表，下次仍只重试全站汇总。
                        if (mode == Mode.FULL) finishDay(jdbc, day, LocalDateTime.now(), 0L, "FAILED", message);
                    } catch (RuntimeException finishEx) {
                        log.error("[{}/{}] {} 记录失败状态也出错：{}", index, totalDays, day, finishEx.toString());
                    }
                    log.error("[{}/{}] {} 回填失败：{}", index, totalDays, day, ex.toString(), ex);
                }
            }
            if (dayFailed && STOP_ON_ERROR) {
                stop = true;
            }
            if (stop) {
                break;
            }
            if (DAY_PAUSE_MS > 0 && index < totalDays) {
                Thread.sleep(DAY_PAUSE_MS);
            }
        }

        log.info("""

                ================== 统计回填完成 ==================
                数据库: {} / MySQL {}
                日期范围: {} ~ {}（共 {} 天，从新到旧处理）
                成功: {} 天，跳过: {} 天，失败: {} 天，锁冲突重试: {} 次
                累计 PV: {}
                总耗时: {} ms
                ==================================================
                """, database, version, START_DAY, END_DAY, totalDays,
                successDays, skippedDays, failedDays, lockRetries, totalPv, elapsedMs(t0));
        assertEquals(0, failedDays, "有 " + failedDays + " 天回填失败，请查看日志和 access_stats_task.error_message");
    }

    // ---------------------------------------------------------------- 单日回填

    enum Mode { FULL, GLOBAL_ONLY, SKIP }

    static Mode modeFor(JdbcTemplate jdbc, LocalDate day) {
        if (!SKIP_SUCCEEDED_DAYS) return Mode.FULL;
        List<Mode> modes = jdbc.query("""
                SELECT g.stat_day FROM access_stats_task t
                LEFT JOIN access_stats_global g ON g.stat_day=t.stat_day AND g.stat_hour=24
                WHERE t.task_type='DAY' AND t.stat_day=? AND t.status='SUCCESS'
                """, (rs, n) -> rs.getDate(1) == null ? Mode.GLOBAL_ONLY : Mode.SKIP, day);
        return modes.isEmpty() ? Mode.FULL : modes.get(0);
    }

    long backfillDay(JdbcTemplate jdbc, TransactionTemplate tx, LocalDate day, Mode mode) {
        if (mode == Mode.SKIP) return 0L;
        LocalDateTime from = day.atStartOfDay();
        LocalDateTime to = from.plusDays(1);
        LocalDateTime started = LocalDateTime.now();
        Long pv = tx.execute(status -> {
            if (mode == Mode.GLOBAL_ONLY) {
                long count = dailyPv(jdbc, day);
                long ips = AccessStatsTask.aggregateGlobal(jdbc, day, count);
                log.info("  [{}] 已补全站汇总，PV={}，独立 IP={}", day, count, ips);
                return count;
            }
            log.info("  [{}] 开启单日事务：探测当天是否有 access_log 明细 ...", day);
            boolean hasRows = !jdbc.queryForList(
                    "SELECT 1 FROM access_log WHERE access_time >= ? AND access_time < ? LIMIT 1",
                    Integer.class, from, to).isEmpty();
            if (!hasRows) {
                log.info("  [{}] 当天无 access_log 明细，清理当天旧统计并标记 SUCCESS", day);
                for (String table : STAT_TABLES) {
                    jdbc.update("DELETE FROM " + table + " WHERE stat_day = ?", day);
                }
                AccessStatsTask.aggregateGlobal(jdbc, day, 0L);
                finishDay(jdbc, day, started, 0L, "SUCCESS", null);
                log.info("  [{}] 空日处理完成", day);
                return 0L;
            }
            log.info("  [{}] 当天有日志，开始补域名（第 1 步）...", day);
            assignDomains(jdbc, day);
            log.info("  [{}] 补域名完成，开始聚合域名和全站统计（第 2 步）...", day);
            long count = aggregateDay(jdbc, day, from, to);
            long ips = AccessStatsTask.aggregateGlobal(jdbc, day, count);
            log.info("  [{}] 聚合完成（PV={}，全站独立 IP={}），写入 DAY 任务状态（第 3 步）...", day, count, ips);
            finishDay(jdbc, day, started, count, "SUCCESS", null);
            log.info("  [{}] 单日事务提交", day);
            return count;
        });
        return pv == null ? 0L : pv;
    }

    /** 与 AccessStatsTask#aggregate 相同的统计口径，全部在 MySQL 内聚合，Java 不接收明细行。 */
    private long aggregateDay(JdbcTemplate jdbc, LocalDate day, LocalDateTime from, LocalDateTime to) {
        long stepStart = System.nanoTime();
        log.info("    [{}] 聚合 (1/6) 删除 4 张统计表当天旧结果 ...", day);
        for (String table : STAT_TABLES) {
            jdbc.update("DELETE FROM " + table + " WHERE stat_day = ?", day);
        }
        log.info("    [{}] 聚合 (1/6) 完成：耗时 {} ms", day, elapsedMs(stepStart));

        stepStart = System.nanoTime();
        log.info("    [{}] 聚合 (2/6) 写入 access_stats_daily（按域名日汇总）...", day);
        int n = jdbc.update("INSERT INTO access_stats_daily (stat_day, domain_id, pv, unique_ip)"
                + " SELECT ?, domain_id" + COUNTS + RANGE + "GROUP BY domain_id", day, from, to);
        log.info("    [{}] 聚合 (2/6) 完成：{} 行，耗时 {} ms", day, n, elapsedMs(stepStart));

        stepStart = System.nanoTime();
        log.info("    [{}] 聚合 (3/6) 写入 access_stats_hourly（按小时汇总）...", day);
        n = jdbc.update("INSERT INTO access_stats_hourly (stat_day, stat_hour, domain_id, pv, unique_ip)"
                + " SELECT ?, HOUR(access_time), domain_id" + COUNTS + RANGE
                + "GROUP BY domain_id, HOUR(access_time)", day, from, to);
        log.info("    [{}] 聚合 (3/6) 完成：{} 行，耗时 {} ms", day, n, elapsedMs(stepStart));

        stepStart = System.nanoTime();
        log.info("    [{}] 聚合 (4/6) 写入 access_stats_page_daily（按 URL 汇总）...", day);
        n = jdbc.update("INSERT INTO access_stats_page_daily (stat_day, domain_id, url, pv, unique_ip)"
                + " SELECT ?, domain_id, COALESCE(url,'Empty')" + COUNTS + RANGE
                + "GROUP BY domain_id, COALESCE(url,'Empty')", day, from, to);
        log.info("    [{}] 聚合 (4/6) 完成：{} 行，耗时 {} ms", day, n, elapsedMs(stepStart));

        log.info("    [{}] 聚合 (5/6) 写入 access_stats_dimension_daily（device/os/browser/region）...", day);
        for (String column : List.of("device", "os", "browser", "region")) {
            stepStart = System.nanoTime();
            log.info("      [{}] 维度 {} 开始聚合 ...", day, column);
            String value = "COALESCE(NULLIF(TRIM(" + column + "),''),'Unknown')";
            n = jdbc.update("INSERT INTO access_stats_dimension_daily (stat_day, domain_id, dimension_type, dimension_value, pv)"
                    + " SELECT ?, domain_id, ?, " + value + ", COUNT(*)" + RANGE
                    + "GROUP BY domain_id, " + value, day, column, from, to);
            log.info("      [{}] 维度 {} 完成：{} 行，耗时 {} ms", day, column, n, elapsedMs(stepStart));
        }

        stepStart = System.nanoTime();
        long pv = dailyPv(jdbc, day);
        log.info("    [{}] 聚合 (6/6) 汇总 PV={}，耗时 {} ms", day, pv, elapsedMs(stepStart));
        return pv;
    }

    // ---------------------------------------------------------------- 补域名（domain_id IS NULL）

    private record Row(long id, String host, LocalDateTime time) {}

    private record IndexHint(String sql, String name) {}

    /**
     * 为「domain_id IS NULL + access_time 范围」查询选择索引。
     * 原 SQL 带 ORDER BY id LIMIT 1000，优化器为省排序会走主键从最小 id 全扫（每次 60+ 秒）；
     * 这里去掉 ORDER BY 并强制走 (domain_id, access_time, ...) 或 (access_time, ...) 前缀索引。
     */
    private static IndexHint domainNullIndexHint(JdbcTemplate jdbc) {
        List<String[]> indexes = jdbc.query("""
                SELECT index_name, GROUP_CONCAT(column_name ORDER BY seq_in_index)
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'access_log' AND index_type = 'BTREE'
                GROUP BY index_name
                """, (rs, n) -> new String[]{rs.getString(1), rs.getString(2)});
        String best = null;
        for (String[] index : indexes) {
            String cols = index[1] == null ? "" : index[1] + ",";
            if (cols.startsWith("domain_id,access_time,")) {
                best = index[0];
                break;
            }
        }
        if (best == null) {
            for (String[] index : indexes) {
                String cols = index[1] == null ? "" : index[1] + ",";
                if (cols.startsWith("access_time,")) {
                    best = index[0];
                    break;
                }
            }
        }
        if (best == null) {
            return new IndexHint("", "无可用前缀索引");
        }
        return new IndexHint("FORCE INDEX (`" + best + "`)", best);
    }

    private record Seen(long id, LocalDateTime first, LocalDateTime last) {
        Seen include(LocalDateTime time) {
            return new Seen(id, time.isBefore(first) ? time : first, time.isAfter(last) ? time : last);
        }
    }

    private void assignDomains(JdbcTemplate jdbc, LocalDate day) {
        AccessSites sites = new AccessSites(jdbc);
        // 固定按域名/域名 id 排序处理，保证多会话同时补域名时的加锁顺序一致，降低死锁概率
        Map<String, Seen> hosts = new TreeMap<>();
        LocalDateTime from = day.atStartOfDay();
        LocalDateTime to = from.plusDays(1);
        IndexHint hint = domainNullIndexHint(jdbc);
        log.info("    [{}] 补域名：查询 domain_id IS NULL 的明细（每批 {} 行），使用索引：{} ...",
                day, DOMAIN_BATCH_SIZE, hint.name());
        int batchNo = 0;
        long scannedRows = 0;
        while (true) {
            int nextBatch = batchNo + 1;
            long queryStart = System.nanoTime();
            log.info("    [{}] 补域名 第 {} 批：查询中（{}）...", day, nextBatch, hint.name());
            List<Row> rows = jdbc.query(
                    "SELECT id, url, site_host, access_time FROM access_log " + hint.sql()
                            + " WHERE access_time >= ? AND access_time < ? AND domain_id IS NULL LIMIT ?",
                    (rs, n) -> new Row(rs.getLong(1),
                            yituliuCnOnly(AccessSites.historicalHost(rs.getString(2), rs.getString(3), day)),
                            rs.getObject(4, LocalDateTime.class)),
                    from, to, DOMAIN_BATCH_SIZE);
            log.info("    [{}] 补域名 第 {} 批：查询返回 {} 行，耗时 {} ms",
                    day, nextBatch, rows.size(), elapsedMs(queryStart));
            if (rows.isEmpty()) {
                log.info("    [{}] 补域名：没有更多待补记录（已处理 {} 批 / {} 行）", day, batchNo, scannedRows);
                break;
            }
            batchNo = nextBatch;
            scannedRows += rows.size();
            long batchStart = System.nanoTime();
            log.info("    [{}] 补域名 第 {} 批：读到 {} 行，计算域名并更新 access_log ...", day, batchNo, rows.size());
            Map<Long, List<Long>> batches = new TreeMap<>();
            for (Row row : rows) {
                long id = row.host == null ? 0L : hosts.compute(row.host,
                        (host, seen) -> seen == null ? findDomain(jdbc, sites, host, row.time) : seen.include(row.time)).id();
                batches.computeIfAbsent(id, k -> new ArrayList<>()).add(row.id);
            }
            int[] updated = {0};
            batches.forEach((id, ids) -> {
                String marks = String.join(",", Collections.nCopies(ids.size(), "?"));
                List<Object> args = new ArrayList<>(ids.size() + 1);
                args.add(id);
                args.addAll(ids);
                updated[0] += jdbc.update("UPDATE access_log SET domain_id = ? WHERE domain_id IS NULL AND id IN (" + marks + ")",
                        args.toArray());
            });
            log.info("    [{}] 补域名 第 {} 批：更新 {} 行（分 {} 个域名/缺省桶），耗时 {} ms，累计 {} 行",
                    day, batchNo, updated[0], batches.size(), elapsedMs(batchStart), scannedRows);
            if (rows.size() < DOMAIN_BATCH_SIZE) {
                break;
            }
        }
        if (!hosts.isEmpty()) {
            log.info("    [{}] 补域名：更新 {} 个 *.yituliu.cn 域名的 first_seen/last_seen ...", day, hosts.size());
        }
        hosts.forEach((host, seen) -> jdbc.update("""
                UPDATE access_domain
                SET first_seen = LEAST(first_seen, ?), last_seen = GREATEST(last_seen, ?)
                WHERE id = ?
                """, seen.first, seen.last, seen.id));
        log.info("    [{}] 补域名结束：共扫描 {} 批 / {} 行", day, batchNo, scannedRows);
    }

    private Seen findDomain(JdbcTemplate jdbc, AccessSites sites, String host, LocalDateTime time) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM access_domain WHERE domain = ?", Long.class, host);
        long id = ids.isEmpty() ? sites.register(host, time, time) : ids.get(0);
        return new Seen(id, time, time);
    }

    /**
     * access_domain 只录入任意前缀的 .yituliu.cn 子域名（如 ark.yituliu.cn、ef.yituliu.cn）。
     * 其他主机（含旧别名 yituliu.site、其他站点）返回 null，统一归入缺省值 domain_id=0（其他域名），不写入 access_domain。
     */
    private static String yituliuCnOnly(String host) {
        if (host == null) {
            return null;
        }
        return AccessSites.isYituliuCnHost(host) ? host.trim().toLowerCase(java.util.Locale.ROOT) : null;
    }

    // ---------------------------------------------------------------- 任务状态与表结构

    private long dailyPv(JdbcTemplate jdbc, LocalDate day) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(pv),0) FROM access_stats_daily WHERE stat_day = ?", Long.class, day);
    }

    /** 与 AccessStatsTask#finish 相同的 upsert；error_message 为空表示成功。 */
    private void finishDay(JdbcTemplate jdbc, LocalDate day, LocalDateTime started,
                           long count, String result, String errorMessage) {
        jdbc.update("""
                INSERT INTO access_stats_task (task_type, stat_day, status, attempts, started_at, finished_at,
                                               data_count, error_message)
                VALUES ('DAY', ?, ?, 1, ?, CURRENT_TIMESTAMP, ?, ?)
                ON DUPLICATE KEY UPDATE status=?, attempts=attempts+1, started_at=?, finished_at=CURRENT_TIMESTAMP,
                                        data_count=?, error_message=?
                """, day, result, started, count, errorMessage, result, started, count, errorMessage);
    }

    private void ensureStatsSchema(JdbcTemplate jdbc) {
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
                CREATE TABLE IF NOT EXISTS access_stats_global (
                  stat_day DATE NOT NULL,
                  stat_hour TINYINT UNSIGNED NOT NULL,
                  pv BIGINT NOT NULL,
                  unique_ip BIGINT NOT NULL,
                  PRIMARY KEY (stat_day, stat_hour)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_stats_daily (
                  stat_day DATE NOT NULL,
                  domain_id INT UNSIGNED NOT NULL,
                  pv BIGINT NOT NULL,
                  unique_ip BIGINT NOT NULL,
                  PRIMARY KEY (stat_day, domain_id),
                  KEY idx_domain_day (domain_id, stat_day)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_stats_hourly (
                  stat_day DATE NOT NULL,
                  stat_hour TINYINT UNSIGNED NOT NULL,
                  domain_id INT UNSIGNED NOT NULL,
                  pv BIGINT NOT NULL,
                  unique_ip BIGINT NOT NULL,
                  PRIMARY KEY (stat_day, stat_hour, domain_id),
                  KEY idx_domain_day (domain_id, stat_day)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_stats_dimension_daily (
                  stat_day DATE NOT NULL,
                  domain_id INT UNSIGNED NOT NULL,
                  dimension_type VARCHAR(20) NOT NULL,
                  dimension_value VARCHAR(100) NOT NULL,
                  pv BIGINT NOT NULL,
                  PRIMARY KEY (stat_day, domain_id, dimension_type, dimension_value),
                  KEY idx_type_domain_day (dimension_type, domain_id, stat_day)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_stats_page_daily (
                  stat_day DATE NOT NULL,
                  domain_id INT UNSIGNED NOT NULL,
                  url VARCHAR(500) NOT NULL,
                  pv BIGINT NOT NULL,
                  unique_ip BIGINT NOT NULL,
                  PRIMARY KEY (stat_day, domain_id, url),
                  KEY idx_domain_day (domain_id, stat_day)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS access_stats_task (
                  task_type VARCHAR(16) NOT NULL,
                  stat_day DATE NOT NULL,
                  status VARCHAR(16) NOT NULL,
                  attempts INT NOT NULL DEFAULT 0,
                  started_at DATETIME DEFAULT NULL,
                  finished_at DATETIME DEFAULT NULL,
                  data_count BIGINT NOT NULL DEFAULT 0,
                  error_message VARCHAR(255) DEFAULT NULL,
                  PRIMARY KEY (task_type, stat_day)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        AccessTestSupport.ensureDefaultDomain(jdbc);
    }

    /** 统计按 access_time 范围查明细，没有以 access_time 开头的索引时每天都会全表扫，先补一个。 */
    private void ensureAccessTimeIndex(JdbcTemplate jdbc) {
        log.info("检查 access_log 是否有以 access_time 开头的索引 ...");
        List<String> existing = jdbc.query("""
                SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index)
                FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'access_log' AND index_type = 'BTREE'
                GROUP BY index_name
                """, (rs, n) -> rs.getString(1));
        boolean covered = existing.stream().anyMatch(c -> c != null && (c + ",").startsWith("access_time,"));
        if (covered) {
            log.info("已存在 access_time 前缀索引，无需创建");
            return;
        }
        log.info("access_log 缺少以 access_time 开头的索引，开始创建 idx_access_time_ip（大表可能耗时数分钟，请耐心等待）...");
        long start = System.nanoTime();
        jdbc.execute("ALTER TABLE access_log ADD INDEX idx_access_time_ip (access_time, ip), ALGORITHM=INPLACE, LOCK=NONE");
        log.info("access_log 索引创建完成，耗时 {} ms", elapsedMs(start));
    }

    private static boolean isTransientLockFailure(RuntimeException ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof PessimisticLockingFailureException) {
                return true;
            }
            String message = String.valueOf(t.getMessage()).toLowerCase(Locale.ROOT);
            if (message.contains("deadlock") || message.contains("lock wait timeout")) {
                return true;
            }
        }
        return false;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static long usedHeapMb() {
        Runtime runtime = Runtime.getRuntime();
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
    }

    private static String shortError(RuntimeException ex) {
        String message = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        return message.length() > 255 ? message.substring(0, 255) : message;
    }
}
