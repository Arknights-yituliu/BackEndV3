package com.lhs.service.admin;

import com.lhs.entity.dto.AccessScope;
import com.lhs.entity.vo.dev.AccessReport.History;
import com.lhs.entity.vo.dev.AccessReport.Page;
import com.lhs.mapper.admin.AccessLogMapper;
import com.lhs.service.admin.AccessReportService.Window;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

public class AccessStatsTaskTest {
    private final LocalDate today = LocalDate.now();
    private final LocalDateTime now = today.atTime(0, 5);
    private final JdbcDataSource db = new JdbcDataSource();
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AccessSites sites;
    private AccessReportService reports;
    private final AccessTodayCache cache = mock(AccessTodayCache.class);
    private AccessStatsTask task;
    private SqlSession session;

    @BeforeEach
    void setup() throws Exception {
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keepAlive = db.getConnection();
        jdbc = new JdbcTemplate(db);
        String schema = Files.readString(Path.of("src/main/resources/db/schema.sql")).replace("\r", "");
        schema = schema.substring(schema.indexOf("CREATE TABLE IF NOT EXISTS `access_log`"), schema.indexOf(" * 八、"));
        // 保留所有生产列、主键及唯一键，仅移除存储引擎、排序规则和普通索引。
        for (String sql : schema.split(";")) {
            if (!sql.contains("CREATE TABLE")) continue;
            jdbc.execute(sql.substring(sql.indexOf("CREATE TABLE"), sql.indexOf(" ENGINE="))
                    .replaceAll(" CHARACTER SET ascii COLLATE ascii_bin", "")
                    .replaceAll("(?m)^  KEY [^\\n]+\\n", "").replaceAll(",\\s*\\)$", ")").replace("UNSIGNED", ""));
        }
        Configuration config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String xml = Files.readString(Path.of("src/main/resources/mapper/AccessLogMapper.xml"))
                .replace("fetchSize=\"-2147483648\"", "");
        new XMLMapperBuilder(new StringReader(xml), config, "access.xml", config.getSqlFragments()).parse();
        session = new SqlSessionFactoryBuilder().build(config).openSession();
        org.mockito.Mockito.when(cache.now()).thenReturn(now);
        reports = new AccessReportService(session.getMapper(AccessLogMapper.class), cache);
        sites = new AccessSites(jdbc);
        task = newTask();
    }

    private AccessStatsTask newTask() {
        return new AccessStatsTask(jdbc, sites, cache, new DataSourceTransactionManager(db));
    }

    @AfterEach
    void close() throws SQLException {
        if (session != null) session.close();
        if (task != null) task.shutdown();
        if (keepAlive != null) keepAlive.close();
    }

    private void row(long id, LocalDate day, String url, String ip) {
        jdbc.update("INSERT INTO access_log (id,access_time,url,ip,device) VALUES (?,?,?,?,'mobile')",
                id, day.atTime(12, 0), url, ip);
    }

    @Test
    void todayLeaderboardOnlyReadsTheRequestedDomainAndCompletedHours() {
        row(1, today.minusDays(1), "/previous", "A");
        row(2, today, "/page", "A");
        row(3, today, "/page", "A");
        row(4, today, "/other", "B");
        jdbc.update("UPDATE access_log SET domain_id=0 WHERE id<>4");
        var mapper = session.getMapper(AccessLogMapper.class);
        assertEquals(2L, mapper.hourly(today.atStartOfDay(), today.atTime(13, 0), AccessScope.ALL).get(0).ips());
        assertTrue(mapper.todayPages(today.atStartOfDay(), today.atTime(12, 0), AccessScope.ALL, 10).isEmpty());
        assertEquals(List.of(new Page("/page", 2, 1L, 0)),
                mapper.todayPages(today.atStartOfDay(), today.atTime(13, 0), AccessScope.UNKNOWN, 10));
    }

    @Test
    void allReportApisKeepWorkingWithoutTheLogTable() {
        LocalDate yesterday = today.minusDays(1);
        row(1, yesterday, "https://a.yituliu.cn/", "A");
        row(2, yesterday, "https://b.yituliu.cn/", "A");
        row(3, yesterday, "https://b.yituliu.cn/", "B");
        row(4, yesterday, "https://c.yituliu.cn/", "C");
        row(5, yesterday.minusDays(1), "https://a.yituliu.cn/", "A");
        row(6, yesterday.minusDays(1), "https://a.yituliu.cn/", "Unknown");
        task.summarizeYesterday(now.minusDays(1));
        task.summarizeYesterday(now);
        assertEquals(4, sites.options().size());
        long a = sites.domainId("a.yituliu.cn", now), b = sites.domainId("b.yituliu.cn", now);
        AccessScope pair = new AccessScope(List.of(b, a, b));
        // 仅在独立 H2 内存库中移除明细表，检查报表没有明细依赖。
        jdbc.execute("DROP TABLE access_log");
        assertEquals(new History(5, 3), reports.live(pair).history());
        assertEquals(new History(3, 2), reports.live(new AccessScope(List.of(a))).history());
        assertEquals(new History(6, 4), reports.live(AccessScope.ALL).history());
        Window w = new Window(today.minusDays(2).atStartOfDay(), today.atStartOfDay(), pair);
        var overview = reports.overview(w);
        assertEquals(1, overview.days().get(0).ips());
        assertNull(overview.days().get(1).ips());
        assertEquals(3, overview.hours().get(1).pv());
        assertEquals(5, reports.dimensions(w).devices().get(0).pv());
        Window last = new Window(yesterday.atStartOfDay(), today.atStartOfDay(), pair);
        assertNull(reports.overview(last).days().get(0).ips());
        var all = reports.overview(new Window(last.start(), last.end()));
        assertEquals(3L, all.days().get(0).ips());
        assertEquals(3L, all.hours().get(0).ips());
        assertNull(reports.overview(last).hours().get(0).ips());
        assertEquals(1, reports.overview(new Window(last.start(), last.end(), new AccessScope(List.of(a)))).days().get(0).ips());
        assertEquals(2, reports.pages(last).falling().get(0).previousPv());
        assertEquals(2L, reports.pages(last).top().get(0).ips());
        assertNull(reports.pages(w).top().get(0).ips());
        var legacy = new AccessService(session.getMapper(AccessLogMapper.class), sites, reports);
        var from = java.sql.Timestamp.valueOf(w.start());
        var to = java.sql.Timestamp.valueOf(now);
        assertEquals(2, legacy.getDailyTotalVisits(from, to, pair).size());
        assertEquals(48, legacy.getHourlyTotalVisits(from, to, pair).size());
        assertEquals(2, legacy.getUrlDailyVisits(from, to, pair).size());
        assertEquals(3L, legacy.getUrlTotalVisits(from, to, pair).get(0).getTotalCount());
        assertNull(reports.live(pair).todayPv());
    }

    @Test
    void backfillOnlyAddsMissingGlobalCountsAndDeduplicatesAcrossHoursAndDomains() {
        LocalDate day = today.minusDays(1);
        row(1, day, "/", " 2001:DB8::1 ");
        row(2, day, "/", "2001:db8::1");
        row(3, day, "/", "2001:db8::1");
        row(4, day, "/", " Unknown ");
        row(5, day, "/", " ");
        row(6, day, "/", null);
        row(7, today, "/", "next");
        jdbc.update("UPDATE access_log SET domain_id=CASE WHEN id=1 THEN 0 ELSE 2 END");
        jdbc.update("UPDATE access_log SET access_time=? WHERE id=3", day.atTime(13, 0));
        task.summarizeYesterday(now);
        jdbc.update("DELETE FROM access_stats_global");
        var backfill = new AccessStatsBackfill1Test();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = AccessStatsBackfill1Test.modeFor(jdbc, day);
        assertEquals(AccessStatsBackfill1Test.Mode.GLOBAL_ONLY, mode);
        assertEquals(6L, backfill.backfillDay(jdbc, tx, day, mode));
        assertEquals(AccessStatsBackfill1Test.Mode.SKIP, AccessStatsBackfill1Test.modeFor(jdbc, day));
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM access_stats_task", Integer.class));
        var all = reports.overview(new Window(day.atStartOfDay(), today.atStartOfDay()));
        assertEquals(6L, all.days().get(0).pv());
        assertEquals(1L, all.days().get(0).ips());
        assertEquals(1L, all.hours().get(0).ips());
        assertEquals(1L, all.hours().get(1).ips());
        var explicit = reports.overview(new Window(day.atStartOfDay(), today.atStartOfDay(),
                new AccessScope(List.of(0L, 2L))));
        assertEquals(all, explicit);
    }

    @Test
    void emptyDayBackfillPublishesOneZeroAndCanBeSkipped() {
        LocalDate day = today.minusDays(1);
        var backfill = new AccessStatsBackfill1Test();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var mode = AccessStatsBackfill1Test.modeFor(jdbc, day);
        assertEquals(AccessStatsBackfill1Test.Mode.FULL, mode);
        assertEquals(0L, backfill.backfillDay(jdbc, tx, day, mode));
        assertEquals(List.of(24), jdbc.queryForList("SELECT stat_hour FROM access_stats_global", Integer.class));
        assertEquals(0L, jdbc.queryForObject("SELECT unique_ip FROM access_stats_global", Long.class));
        assertEquals(AccessStatsBackfill1Test.Mode.SKIP, AccessStatsBackfill1Test.modeFor(jdbc, day));
        assertTrue(reports.overview(new Window(day.atStartOfDay(), today.atStartOfDay())).missingDays().isEmpty());
    }

    @Test
    void incompleteLogsCannotReplacePublishedStatsWithZeroes() {
        LocalDate day = today.minusDays(1);
        row(1, day, "/", "A");
        task.summarizeYesterday(now);
        jdbc.update("DELETE FROM access_stats_global");
        jdbc.update("DELETE FROM access_log");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var backfill = new AccessStatsBackfill1Test();
        assertThrows(IllegalStateException.class, () -> backfill.backfillDay(jdbc, tx, day,
                AccessStatsBackfill1Test.modeFor(jdbc, day)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM access_stats_global", Integer.class));
        assertEquals(1L, jdbc.queryForObject("SELECT pv FROM access_stats_daily", Long.class));
        assertEquals(AccessStatsBackfill1Test.Mode.GLOBAL_ONLY, AccessStatsBackfill1Test.modeFor(jdbc, day));
    }

    @Test
    void onlySummarizesYesterdayAndSkipsAlreadyCompletedDates() {
        LocalDate yesterday = today.minusDays(1);
        row(1, yesterday.minusDays(1), "/", "A");
        row(2, yesterday, "/", "B");
        row(3, today, "/", "C");
        jdbc.update("INSERT INTO access_stats_task(task_type,stat_day,status) VALUES ('DAY',?,'PENDING')",
                yesterday.minusDays(1));
        task.summarizeYesterday(now);
        task.summarizeYesterday(now.plusMinutes(1));
        assertEquals(List.of(2L), jdbc.queryForList("SELECT id FROM access_log WHERE domain_id IS NOT NULL", Long.class));
        assertEquals(List.of(yesterday), jdbc.queryForList("SELECT stat_day FROM access_stats_daily", LocalDate.class));
        assertEquals(1, jdbc.queryForObject("SELECT attempts FROM access_stats_task WHERE stat_day=?", Integer.class, yesterday));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM access_stats_task WHERE stat_day=?",
                String.class, yesterday.minusDays(1)));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM access_stats_task", Integer.class));

        task.summarizeYesterday(now.plusDays(1));
        assertEquals(List.of(yesterday, today), jdbc.queryForList(
                "SELECT stat_day FROM access_stats_daily ORDER BY stat_day", LocalDate.class));
    }

    @Test
    void failedDayRollsBackAndIsNotRetriedOnTheNextDay() {
        LocalDate yesterday = today.minusDays(1);
        row(1, yesterday, "https://a.yituliu.cn", "A");
        jdbc.execute("ALTER TABLE access_stats_page_daily ADD CONSTRAINT fail_day CHECK (pv < 1)");
        task.summarizeYesterday(now);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(domain_id) FROM access_log", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM access_stats_daily", Integer.class));
        jdbc.execute("ALTER TABLE access_stats_page_daily DROP CONSTRAINT fail_day");
        task.summarizeYesterday(now.plusDays(1));
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM access_stats_task WHERE stat_day=?",
                String.class, yesterday));
        assertEquals("SUCCESS", jdbc.queryForObject("SELECT status FROM access_stats_task WHERE stat_day=?",
                String.class, today));
    }

    @Test
    void dateFallbackRespectsTheMigration() {
        LocalDate cutoff = LocalDate.of(2025, 1, 1);
        assertEquals("yituliu.site", AccessSites.historicalHost("/", null, cutoff.minusDays(1)));
        assertEquals("ark.yituliu.cn", AccessSites.historicalHost(null, null, cutoff));
        assertEquals("a.yituliu.cn", AccessSites.historicalHost("https://A.yituliu.cn/", null, cutoff));
        assertNull(AccessSites.historicalHost("//malformed", null, cutoff));
    }
}
