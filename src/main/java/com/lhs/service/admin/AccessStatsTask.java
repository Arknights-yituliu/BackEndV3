package com.lhs.service.admin;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 按服务端自然日汇总昨天的访问日志，历史缺口由手动回填处理。 */
@Component
public class AccessStatsTask {
    private static final Logger log = LoggerFactory.getLogger(AccessStatsTask.class);
    private static final String RANGE = " FROM access_log WHERE access_time >= ? AND access_time < ? ";
    private static final String VALID_IP = "CASE WHEN LOWER(TRIM(ip)) NOT IN ('','unknown') THEN LOWER(TRIM(ip)) END";
    static final String COUNTS = ", COUNT(*), COUNT(DISTINCT " + VALID_IP + ")";
    private static final List<String> TABLES = List.of("access_stats_daily", "access_stats_hourly",
            "access_stats_dimension_daily", "access_stats_page_daily");
    private final JdbcTemplate jdbc;
    private final AccessSites sites;
    private final AccessTodayCache todayCache;
    private final TransactionTemplate tx;
    // 两个任务串行，避免同时执行大查询。
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "access-stats"));

    public AccessStatsTask(JdbcTemplate jdbc, AccessSites sites, AccessTodayCache todayCache,
                           PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.sites = sites;
        this.todayCache = todayCache;
        tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(cron = "0 0 * * * *")
    public void refreshToday() {
        worker.execute(todayCache::refresh);
    }

    @Scheduled(cron = "0 5 0 * * *")
    public void schedule() {
        LocalDateTime now = LocalDateTime.now();
        worker.execute(() -> {
            try {
                summarizeYesterday(now);
            } catch (RuntimeException ex) {
                log.error("昨日访问统计调度失败，日期 {}", now.toLocalDate().minusDays(1), ex);
            }
        });
    }

    @PreDestroy
    public void shutdown() {
        worker.shutdown();
    }

    void summarizeYesterday(LocalDateTime now) {
        LocalDate day = now.toLocalDate().minusDays(1);
        tx.executeWithoutResult(status -> {
            // 以昨日的 DAY 记录互斥，多实例同时触发时只汇总一次。
            jdbc.update("""
                    INSERT INTO access_stats_task (task_type, stat_day, status)
                    VALUES ('DAY', ?, 'PENDING')
                    ON DUPLICATE KEY UPDATE attempts=attempts
                    """, day);
            String state = jdbc.queryForObject("""
                    SELECT status FROM access_stats_task WHERE task_type='DAY' AND stat_day=? FOR UPDATE
                    """, String.class, day);
            if ("SUCCESS".equals(state)) return;

            Object checkpoint = status.createSavepoint();
            try {
                var hosts = assignDomains(day);
                long pv = aggregate(day);
                long ips = aggregateGlobal(jdbc, day, pv);
                // 最后更新已有域名的时间，减少占用热门域名行锁的时间。
                hosts.forEach((host, seen) -> jdbc.update("""
                        UPDATE access_domain SET first_seen=LEAST(first_seen, ?), last_seen=GREATEST(last_seen, ?)
                        WHERE id=?
                        """, seen.first, seen.last, seen.id));
                finish(day, now, pv, null);
                log.info("访问统计汇总日期 {}，PV={}，全站独立 IP={}", day, pv, ips);
            } catch (RuntimeException ex) {
                status.rollbackToSavepoint(checkpoint);
                log.error("访问统计汇总 {} 失败，请手动补算", day, ex);
                finish(day, now, 0, ex.getClass().getSimpleName());
            }
        });
    }

    private void finish(LocalDate day, LocalDateTime started, long count, String failure) {
        jdbc.update("""
                UPDATE access_stats_task
                SET status=?, attempts=attempts+1, started_at=?, finished_at=CURRENT_TIMESTAMP,
                    data_count=?, error_message=?
                WHERE task_type='DAY' AND stat_day=?
                """, failure == null ? "SUCCESS" : "FAILED", started, count, failure, day);
    }

    private record Row(long id, String host, LocalDateTime time) {}
    private record Seen(long id, LocalDateTime first, LocalDateTime last) {
        Seen include(LocalDateTime time) {
            return new Seen(id, time.isBefore(first) ? time : first, time.isAfter(last) ? time : last);
        }
    }

    private Seen findDomain(String host, LocalDateTime time) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM access_domain WHERE domain=?", Long.class, host);
        return new Seen(ids.isEmpty() ? sites.register(host, time, time) : ids.get(0), time, time);
    }

    private Map<String, Seen> assignDomains(LocalDate day) {
        Map<String, Seen> hosts = new TreeMap<>();
        while (true) {
            List<Row> rows = jdbc.query("SELECT id, url, site_host, access_time" + RANGE
                    + "AND domain_id IS NULL LIMIT 1000", (rs, n) -> {
                String host = AccessSites.historicalHost(rs.getString(2), rs.getString(3), day);
                return new Row(rs.getLong(1), AccessSites.isYituliuCnHost(host) ? host : null,
                        rs.getObject(4, LocalDateTime.class));
            }, day.atStartOfDay(), day.plusDays(1).atStartOfDay());
            if (rows.isEmpty()) return hosts;
            Map<Long, List<Long>> batches = new HashMap<>();
            for (Row row : rows) {
                long id = row.host == null ? 0 : hosts.compute(row.host, (host, seen) ->
                        seen == null ? findDomain(host, row.time) : seen.include(row.time)).id;
                batches.computeIfAbsent(id, k -> new ArrayList<>()).add(row.id);
            }
            batches.forEach((id, keys) -> {
                String marks = String.join(",", Collections.nCopies(keys.size(), "?"));
                List<Long> args = new ArrayList<>();
                args.add(id);
                args.addAll(keys);
                jdbc.update("UPDATE access_log SET domain_id=? WHERE domain_id IS NULL AND id IN (" + marks + ")",
                        args.toArray());
            });
        }
    }

    /** 与域名汇总共用单日事务。24 表示整天，不能将各小时或各域名的独立 IP 数相加。 */
    static long aggregateGlobal(JdbcTemplate jdbc, LocalDate day, long expectedPv) {
        LocalDateTime from = day.atStartOfDay(), to = from.plusDays(1);
        String insert = "INSERT INTO access_stats_global (stat_day, stat_hour, pv, unique_ip) SELECT ?, ";
        jdbc.update("DELETE FROM access_stats_global WHERE stat_day=?", day);
        jdbc.update(insert + "24" + COUNTS + RANGE, day, from, to);
        long ips = jdbc.queryForObject("SELECT pv, unique_ip FROM access_stats_global WHERE stat_day=? AND stat_hour=24",
                (rs, n) -> {
                    long actualPv = rs.getLong(1);
                    if (actualPv != expectedPv) {
                        throw new IllegalStateException(day + " 明细 PV=" + actualPv + " 与域名汇总 PV=" + expectedPv
                                + " 不一致，请检查原始日志是否完整");
                    }
                    return rs.getLong(2);
                }, day);
        if (expectedPv > 0) {
            jdbc.update(insert + "HOUR(access_time)" + COUNTS + RANGE + "GROUP BY HOUR(access_time)", day, from, to);
        }
        return ips;
    }

    private long aggregate(LocalDate day) {
        LocalDateTime from = day.atStartOfDay(), to = from.plusDays(1);
        for (String table : TABLES) jdbc.update("DELETE FROM " + table + " WHERE stat_day=?", day);
        jdbc.update("INSERT INTO access_stats_daily (stat_day, domain_id, pv, unique_ip) SELECT ?, domain_id"
                + COUNTS + RANGE + "GROUP BY domain_id", day, from, to);
        jdbc.update("INSERT INTO access_stats_hourly (stat_day, stat_hour, domain_id, pv, unique_ip) "
                + "SELECT ?, HOUR(access_time), domain_id" + COUNTS + RANGE
                + "GROUP BY domain_id, HOUR(access_time)", day, from, to);
        jdbc.update("INSERT INTO access_stats_page_daily (stat_day, domain_id, url, pv, unique_ip) "
                + "SELECT ?, domain_id, COALESCE(url,'Empty')" + COUNTS + RANGE
                + "GROUP BY domain_id, COALESCE(url,'Empty')", day, from, to);
        for (String column : List.of("device", "os", "browser", "region")) {
            String value = "COALESCE(NULLIF(TRIM(" + column + "),''),'Unknown')";
            jdbc.update("INSERT INTO access_stats_dimension_daily (stat_day, domain_id, dimension_type, dimension_value, pv)"
                    + " SELECT ?, domain_id, ?, " + value + ", COUNT(*)" + RANGE + "GROUP BY domain_id, " + value,
                    day, column, from, to);
        }
        return jdbc.queryForObject("SELECT COALESCE(SUM(pv),0) FROM access_stats_daily WHERE stat_day=?", Long.class, day);
    }
}
