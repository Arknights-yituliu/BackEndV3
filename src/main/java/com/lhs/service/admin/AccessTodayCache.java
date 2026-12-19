package com.lhs.service.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.lhs.entity.dto.AccessScope;
import com.lhs.mapper.admin.AccessLogMapper;
import com.lhs.entity.vo.dev.AccessReport.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.lhs.common.util.RedisKeyUtil.ACCESS_TODAY;

/** 只缓存今天的聚合结果。一次 SET 发布整个快照，避免累积日期、小时或域名组合的键。 */
@Component
public class AccessTodayCache {
    private static final Logger log = LoggerFactory.getLogger(AccessTodayCache.class);
    private static final int MAX_BYTES = 512 * 1024;
    private static final Duration TTL = Duration.ofMinutes(65);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Clock clock;
    private final AccessLogMapper mapper;
    private static final int MAX_PAGES = 1024;
    private final Cache<AccessScope, Boolean> active = CacheBuilder.newBuilder()
            .maximumSize(3).expireAfterWrite(TTL).build();

    // 页面按 PV 排序。超过容量时省略整个页面榜，不能用截断结果计算涨跌。
    record Snapshot(AccessScope scope, LocalDateTime end, List<Hour> hours, long ips, long activeIps,
                    List<Page> pages, Dimensions dimensions) {
        long pv() { return hours.stream().mapToLong(Hour::pv).sum(); }
        Snapshot withoutPages() { return new Snapshot(scope, end, hours, ips, activeIps, null, dimensions); }
        Snapshot withoutDimensions() { return new Snapshot(scope, end, hours, ips, activeIps, pages, null); }
    }

    private record Batch(LocalDateTime end, List<Snapshot> snapshots) {}

    @Autowired
    public AccessTodayCache(StringRedisTemplate redis, ObjectMapper json, AccessLogMapper mapper) {
        this(redis, json, mapper, Clock.systemDefaultZone());
    }

    AccessTodayCache(StringRedisTemplate redis, ObjectMapper json, AccessLogMapper mapper, Clock clock) {
        this.redis = redis;
        this.json = json;
        this.clock = clock;
        this.mapper = mapper;
    }

    public LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    // 查询只读快照。未命中的域名会在下一次定时任务中参与预计算。
    Snapshot find(AccessScope scope, LocalDateTime end) {
        LocalDateTime hour = LocalDateTime.now(clock).truncatedTo(ChronoUnit.HOURS);
        if (!end.toLocalDate().equals(hour.toLocalDate()) || scope.domainIds().size() > 32) return null;
        if (!scope.equals(AccessScope.ALL)) active.put(scope, true);
        if (hour.getHour() == 0 || end.isBefore(hour)) return null;
        try {
            String value = redis.opsForValue().get(ACCESS_TODAY);
            if (value == null || value.length() > MAX_BYTES) return null;
            Batch batch = json.readValue(value, Batch.class);
            if (!hour.equals(batch.end)) return null;
            for (Snapshot row : batch.snapshots) {
                if (scope.equals(row.scope) && row.hours != null
                        && hour.equals(row.end())) return row;
            }
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("读取当日访问缓存失败，跳过今日：{}", ex.getClass().getSimpleName());
        }
        return null;
    }

    // 只有定时任务调用此处。不会读取昨天的日志，包括午夜前的活跃 IP。
    private Snapshot load(AccessScope scope, LocalDateTime end) {
        LocalDateTime start = end.toLocalDate().atStartOfDay();
        List<Hour> hours = mapper.hourly(start, end, scope);
        long ips = mapper.countUniqueVisitors(start, end, scope);
        long activeIps = mapper.countUniqueVisitors(end.minusMinutes(5), end, scope);
        List<Page> pages = mapper.todayPages(start, end, scope, MAX_PAGES + 1);
        Dimensions dimensions = new Dimensions(mapper.todayDistribution(start, end, "device", scope),
                mapper.todayDistribution(start, end, "browser", scope),
                mapper.todayDistribution(start, end, "os", scope),
                mapper.todayDistribution(start, end, "region", scope), end, List.of(), hours.stream().mapToLong(Hour::pv).sum());
        // 需要全量桶才能与历史合并，超过上限时不发布截断的维度。
        if (List.of(dimensions.devices(), dimensions.browsers(), dimensions.systems(), dimensions.regions())
                .stream().anyMatch(list -> list.size() > 1024)) dimensions = null;
        return new Snapshot(scope, end, hours, ips, activeIps,
                pages.size() > MAX_PAGES ? null : pages, dimensions);
    }

    void refresh() {
        LocalDateTime end = LocalDateTime.now(clock).truncatedTo(ChronoUnit.HOURS);
        // 零点尚无已结束的小时，绝不为上一天创建快照。
        if (end.getHour() == 0) return;
        try {
            // 多实例只让一个执行，Redis 不可用时跳过预计算。
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                    ACCESS_TODAY + ":refresh", end.toString(), Duration.ofMinutes(10)))) return;
            List<AccessScope> scopes = new ArrayList<>();
            scopes.add(AccessScope.ALL);
            scopes.addAll(active.asMap().keySet());
            List<Snapshot> rows = new ArrayList<>();
            String payload = null;
            for (AccessScope scope : scopes) {
                Snapshot row = load(scope, end);
                rows.add(row);
                String candidate = json.writeValueAsString(new Batch(end, rows));
                if (candidate.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES && row.pages != null) {
                    rows.set(rows.size() - 1, row.withoutPages());
                    candidate = json.writeValueAsString(new Batch(end, rows));
                }
                if (candidate.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES && row.dimensions != null) {
                    rows.set(rows.size() - 1, rows.get(rows.size() - 1).withoutDimensions());
                    candidate = json.writeValueAsString(new Batch(end, rows));
                }
                if (candidate.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                    rows.remove(rows.size() - 1);
                    continue;
                }
                payload = candidate;
            }
            LocalDateTime now = LocalDateTime.now(clock);
            if (payload == null || !now.truncatedTo(ChronoUnit.HOURS).equals(end)) return;
            Duration untilMidnight = Duration.between(now, end.toLocalDate().plusDays(1).atStartOfDay());
            Duration ttl = untilMidnight.compareTo(TTL) < 0 ? untilMidnight : TTL;
            redis.opsForValue().set(ACCESS_TODAY, payload, ttl);
            log.info("当日访问缓存更新至 {}，共 {} 组，{} 字节", end, rows.size(), payload.getBytes(StandardCharsets.UTF_8).length);
        } catch (RuntimeException | JsonProcessingException ex) {
            log.warn("更新当日访问缓存失败，接口将跳过未缓存的今日数据", ex);
        }
    }
}
