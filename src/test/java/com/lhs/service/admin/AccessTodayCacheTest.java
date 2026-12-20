package com.lhs.service.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lhs.entity.dto.AccessScope;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.executor.result.DefaultResultContext;
import com.lhs.entity.vo.dev.AccessReport.*;
import com.lhs.mapper.admin.AccessLogMapper;
import com.lhs.service.admin.AccessReportService.Window;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.List;

import static com.lhs.common.util.RedisKeyUtil.ACCESS_TODAY;
import static com.lhs.entity.dto.AccessScope.ALL;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccessTodayCacheTest {
    private final LocalDateTime start = LocalDate.of(2026, 12, 31).atStartOfDay();
    private final LocalDateTime hour = start.plusHours(15);
    private final LocalDateTime now = hour.plusMinutes(17);
    private final AccessLogMapper mapper = mock(AccessLogMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private String stored;
    private Duration expiry;

    private AccessTodayCache cacheAt(LocalDateTime time) {
        Clock clock = Clock.fixed(time.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        return new AccessTodayCache(redis, new ObjectMapper().findAndRegisterModules(), mapper, clock);
    }

    @BeforeEach
    void setup() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(eq(ACCESS_TODAY + ":refresh"), anyString(), any(Duration.class))).thenReturn(true);
        when(values.get(ACCESS_TODAY)).thenAnswer(call -> stored);
        doAnswer(call -> {
            stored = call.getArgument(1);
            expiry = call.getArgument(2);
            return null;
        }).when(values).set(eq(ACCESS_TODAY), anyString(), any(Duration.class));
    }

    @Test
    void sevenDaysMergeSixSummariesWithTodayBeforeRankingAndNeverReadLogsOnRequest() {
        var cache = cacheAt(now);
        var reports = new AccessReportService(mapper, cache);
        var day = start.toLocalDate();
        var w = new Window(start.minusDays(6), now);
        when(mapper.hourly(start, hour, ALL)).thenReturn(List.of(new Hour(day, 14, 11, 4L)));
        when(mapper.todayPages(start, hour, ALL, 1025)).thenReturn(List.of(new Page("/today", 11, 3L, 0)));
        when(mapper.todayDistribution(start, hour, "device", ALL)).thenReturn(List.of(new Bucket("mobile", 11)));
        when(mapper.countUniqueVisitors(start, hour, ALL)).thenReturn(4L);
        when(mapper.countUniqueVisitors(hour.minusMinutes(5), hour, ALL)).thenReturn(2L);
        cache.refresh();
        assertEquals(Duration.ofMinutes(65), expiry);
        clearInvocations(mapper);
        when(mapper.completedDays(any(), any())).thenAnswer(call -> {
            LocalDate from = call.getArgument(0);
            return from.datesUntil(call.getArgument(1)).toList();
        });
        when(mapper.completedDaily(day.minusDays(6), day, ALL)).thenReturn(List.of(new Daily(day.minusDays(1), 20, null)));
        when(mapper.distribution(day.minusDays(6), day, "device", ALL)).thenReturn(List.of(new Bucket("mobile", 20)));
        doAnswer(call -> {
            ResultHandler<Page> handler = call.getArgument(4);
            var context = new DefaultResultContext<Page>();
            context.nextResultObject(new Page("/today", 10, 3L, 4));
            handler.handleResult(context);
            context.nextResultObject(new Page("/old", 0, null, 5));
            handler.handleResult(context);
            return null;
        }).when(mapper).pages(eq(day.minusDays(6)), eq(day), eq(day.minusDays(13)), eq(ALL), any());
        var overview = reports.overview(w);
        assertEquals(31, overview.days().stream().mapToLong(Daily::pv).sum());
        assertEquals(4L, overview.hours().get(0).ips());
        assertEquals(hour, overview.asOf());
        assertEquals(31, reports.dimensions(w).devices().get(0).pv());
        var pages = reports.pages(w);
        assertEquals(21, pages.top().get(0).pv());
        assertNull(pages.top().get(0).ips());
        assertEquals(17, pages.rising().get(0).change());
        assertEquals(-5, pages.falling().get(0).change());
        assertEquals(3, reports.pages(new Window(start, now)).top().get(0).ips());
        Live live = reports.live(ALL);
        assertEquals(hour, live.asOf());
        assertEquals(11, live.todayPv());
        assertEquals(4, live.todayIps());
        assertEquals(2, live.activeIps());
        assertNoDetailQueries();
    }

    private void assertNoDetailQueries() {
        verify(mapper, never()).countUniqueVisitors(any(), any(), any());
        verify(mapper, never()).hourly(any(), any(), any());
        verify(mapper, never()).todayPages(any(), any(), any(), anyInt());
        verify(mapper, never()).todayDistribution(any(), any(), any(), any());
    }

    @Test
    void missingSnapshotKeepsSixDaysOfHistoryAndOmitsToday() {
        var reports = new AccessReportService(mapper, cacheAt(now));
        var day = start.toLocalDate();
        var w = new Window(start.minusDays(6), now);
        var previous = day.minusDays(6).datesUntil(day).toList();
        when(mapper.completedDays(day.minusDays(6), day)).thenReturn(previous);
        when(mapper.completedDaily(day.minusDays(6), day, ALL))
                .thenReturn(previous.stream().map(d -> new Daily(d, 5, 1L)).toList());
        var overview = reports.overview(w);
        assertEquals(previous, overview.days().stream().map(Daily::day).toList());
        assertEquals(List.of(day), overview.missingDays());
        assertEquals(start, overview.asOf());
        assertEquals(30, reports.dimensions(w).totalPv());
        var pages = reports.pages(w);
        assertEquals(List.of(day), pages.missingDays());
        assertFalse(pages.comparisonAvailable());
        assertNoDetailQueries();
    }

    @Test
    void capsScopesAndBytesWithoutMixingDomainsOrHours() {
        var cache = cacheAt(now);
        for (long id = 1; id <= 10; id++) cache.find(new AccessScope(List.of(id)), now);
        when(mapper.todayPages(any(), any(), any(), anyInt())).thenReturn(
                java.util.Collections.nCopies(1024, new Page("长".repeat(500), 1, 1L, 0)));
        var reports = new AccessReportService(mapper, cache);
        cache.refresh();
        verify(mapper, times(4)).todayPages(any(), any(), any(), anyInt());
        assertTrue(stored.getBytes(StandardCharsets.UTF_8).length <= 512 * 1024);
        assertNull(cache.find(ALL, now).pages());
        assertNull(cache.find(AccessScope.UNKNOWN, now));
        assertNull(cacheAt(now.plusHours(1)).find(ALL, now.plusHours(1)));
        assertNull(cacheAt(now.plusDays(1)).find(ALL, now.plusDays(1)));
        assertEquals(List.of(start.toLocalDate()), reports.pages(new Window(start, now)).missingDays());
    }

    @Test
    void expiresByMidnightAndSkipsTheEmptyMidnightWindow() {
        LocalDateTime late = start.plusHours(23).plusMinutes(3);
        cacheAt(late).refresh();
        assertEquals(Duration.ofMinutes(57), expiry);
        cacheAt(start.plusDays(1)).refresh();
        verify(values, times(1)).set(eq(ACCESS_TODAY), anyString(), any(Duration.class));
    }

    @Test
    void redisFailureOrMalformedDataDoesNotBreakTheApi() {
        var reports = new AccessReportService(mapper, cacheAt(now));
        var w = new Window(start, now);
        assertEquals(List.of(start.toLocalDate()), reports.overview(w).missingDays());
        stored = "invalid";
        assertEquals(List.of(start.toLocalDate()), reports.dimensions(w).missingDays());
        when(values.get(ACCESS_TODAY)).thenThrow(new IllegalStateException());
        assertNull(reports.live(ALL).todayPv());
        assertTrue(reports.pages(w).top().isEmpty());
        assertTrue(reports.overview(w).days().isEmpty());
        assertNoDetailQueries();
    }
}
