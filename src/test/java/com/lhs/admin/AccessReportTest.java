package com.lhs.admin;

import com.lhs.common.exception.ServiceException;
import com.lhs.controller.admin.AccessController;
import com.lhs.entity.dto.AccessScope;
import com.lhs.entity.dto.AccessLogDTO;
import com.lhs.entity.po.admin.AccessLog;
import com.lhs.service.admin.AccessSites;
import com.lhs.service.admin.AccessTodayCache;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import com.lhs.entity.vo.dev.AccessReport.*;
import com.lhs.mapper.admin.AccessLogMapper;
import com.lhs.service.admin.AccessReportService;
import com.lhs.service.admin.AccessReportService.Window;
import com.lhs.service.admin.AccessService;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.executor.result.DefaultResultContext;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class AccessReportTest {
    private static final AccessScope PAIR = new AccessScope(List.of(1L, 4L));
    private final AccessLogMapper mapper = mock(AccessLogMapper.class);
    private final AccessTodayCache cache = mock(AccessTodayCache.class);
    private final AccessReportService reports = new AccessReportService(mapper, cache);
    private final LocalDateTime start = LocalDateTime.of(2026, 12, 1, 0, 0);

    @BeforeEach
    void clock() {
        when(cache.now()).thenReturn(start.plusDays(20));
    }

    @Test
    void rejectsEmptyAndExcessiveWindows() {
        assertThrows(ServiceException.class, () -> new Window(start, start));
        assertThrows(ServiceException.class, () -> new Window(start, start.plusDays(35).plusSeconds(1)));
        assertDoesNotThrow(() -> new Window(start, start.plusDays(35)));
    }

    @Test
    void missingDaysAreExplicitAndHistoryNeverUsesDetails() {
        var day = start.toLocalDate();
        Window w = new Window(start, start.plusDays(2), PAIR);
        when(mapper.completedDays(day, day.plusDays(2))).thenReturn(List.of(day));
        when(mapper.completedDaily(day, day.plusDays(2), PAIR)).thenReturn(List.of(new Daily(day, 5, null)));
        var overview = reports.overview(w);
        assertEquals(List.of(day.plusDays(1)), overview.missingDays());
        assertEquals(5, overview.days().get(0).pv());
        assertNull(overview.days().get(0).ips());
        verify(mapper, never()).hourly(any(), any(), any());
        verify(mapper, never()).countUniqueVisitors(any(), any(), any());
        assertThrows(ServiceException.class, () -> reports.pages(new Window(start.plusHours(2), w.end())));
    }

    @Test
    void separatesScopesAndKeepsSingleDomainDailyIps() {
        LocalDate day = start.toLocalDate();
        when(mapper.completedDays(day, day.plusDays(1))).thenReturn(List.of(day));
        when(mapper.completedDaily(day, day.plusDays(1), PAIR)).thenReturn(List.of(new Daily(day, 5, 3L)));
        assertEquals(3, reports.overview(new Window(start, start.plusDays(1), PAIR)).days().get(0).ips());
        assertTrue(reports.overview(new Window(start, start.plusDays(1), AccessScope.UNKNOWN)).days().isEmpty());
    }

    @Test
    void separateHostsAndRankDroppedPagesEvenWhenOutsideTopThirty() {
        Window w = new Window(start, start.plusDays(2));
        var day = start.toLocalDate();
        when(mapper.completedDays(any(), any())).thenAnswer(invocation -> {
            LocalDate first = invocation.getArgument(0);
            return List.of(first, first.plusDays(1));
        });
        doAnswer(invocation -> {
            ResultHandler<Page> handler = invocation.getArgument(4);
            DefaultResultContext<Page> ctx = new DefaultResultContext<>();
            for (int i = 0; i < 50; i++) {
                ctx.nextResultObject(new Page("https://host" + i + ".cn/material/store", i, (long) i, 0));
                handler.handleResult(ctx);
            }
            ctx.nextResultObject(new Page("/old", 0, null, 999));
            handler.handleResult(ctx);
            return null;
        }).when(mapper).pages(eq(day), eq(day.plusDays(2)), eq(day.minusDays(2)), eq(AccessScope.ALL), any());
        Pages result = reports.pages(w);
        assertEquals(30, result.top().size());
        assertNull(result.top().get(0).ips());
        assertEquals(49, result.rising().get(0).pv());
        assertEquals(-999, result.falling().get(0).change());
        assertEquals(List.of(new Bucket("其他站点内页", 1225)), result.modules());
    }

    @Test
    void summaryStatementsNeverReferenceLogsAndRespectDomains() throws Exception {
        Configuration config = new Configuration();
        String xml = "src/main/resources/mapper/AccessLogMapper.xml";
        try (var in = Files.newInputStream(Path.of(xml))) {
            new XMLMapperBuilder(in, config, xml, config.getSqlFragments()).parse();
        }
        String ns = AccessLogMapper.class.getName() + ".";
        for (String id : List.of("urlDays", "distribution", "pages", "completedDaily", "completedHours", "history", "throughHour")) {
            var values = Map.of("scope", AccessScope.UNKNOWN, "urls", List.of("/"));
            String sql = config.getMappedStatement(ns + id).getBoundSql(values).getSql();
            assertTrue(sql.contains("domain_id IN"), id);
            assertFalse(sql.contains("access_log"), id);
        }
    }

    @Test
    void controllerAcceptsCsvAndRepeatedIdsAndKeepsGlobalDefault() throws Exception {
        var sites = new AccessSites(mock(JdbcTemplate.class));
        var mvc = standaloneSetup(new AccessController(mock(AccessService.class), reports, sites)).build();
        when(mapper.history(any(), eq(AccessScope.ALL))).thenReturn(new History(17, 8));
        when(mapper.history(any(), eq(PAIR))).thenReturn(new History(12, 6));
        mvc.perform(get("/admin/access-log/realtime").param("domainIds", "4,1,4"))
                .andExpect(jsonPath("$.data.history.pv").value(12));
        mvc.perform(get("/admin/access-log/realtime")).andExpect(jsonPath("$.data.history.pv").value(17));
        mvc.perform(get("/admin/access-log/overview").param("domainIds", "1", "4")
                .param("start", "2025-01-01 00:00:00").param("end", "2025-01-02 00:00:00"))
                .andExpect(jsonPath("$.data.ips").doesNotHaveJsonPath());
        verify(mapper).completedDaily(any(), any(), eq(PAIR));
        assertEquals(AccessScope.UNKNOWN, sites.resolve(null, List.of(0L)));
        assertThrows(ServiceException.class, () -> sites.resolve(null, List.of(-1L)));
    }

    @Test
    void recognizesNewDomainsWithoutRegistration() {
        AccessSites sites = new AccessSites(mock(JdbcTemplate.class));
        assertEquals(AccessScope.ALL, sites.resolve(null, null));
        assertEquals("tools.example.com", sites.identify("https://TOOLS.EXAMPLE.COM.:8888/path?x=1", null));
        assertEquals("ark.yituliu.cn", sites.identify("/", "https://ark.yituliu.cn"));
        assertEquals("xn--fsqu00a.xn--fiqs8s", sites.identify("https://例子.中国/", null));
        assertEquals("ark.yituliu.cn.fake.net", sites.identify("https://ark.yituliu.cn.fake.net/", null));
        assertNull(sites.identify("//other.example.com/", "https://ark.yituliu.cn"));
        assertNull(sites.identify("https://tools.example.com/", "https://ark.yituliu.cn"));
        assertNull(sites.identify("ftp://ark.yituliu.cn", null));
        assertNull(sites.identify("https://name@ark.yituliu.cn", null));
    }

    @Test
    void recordsPathUnderRegisteredOrigin() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq("tools.yituliu.cn"))).thenReturn(11L);
        var service = new AccessService(mapper, new AccessSites(jdbc), reports);
        var request = new MockHttpServletRequest();
        request.addHeader("Origin", "https://tools.yituliu.cn");
        request.addHeader("User-Agent", "Chrome/120");
        var dto = new AccessLogDTO();
        dto.setUrl("/tool/?param=1");
        service.saveAccessLog(request, dto);
        verify(mapper).insert(argThat((AccessLog row) -> "tools.yituliu.cn".equals(row.getSiteHost())
                && row.getDomainId() == 11L && "https://tools.yituliu.cn/tool".equals(row.getUrl())));
    }
}
