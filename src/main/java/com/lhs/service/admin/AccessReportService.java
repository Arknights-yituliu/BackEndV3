package com.lhs.service.admin;

import com.lhs.common.enums.ResultCode;
import com.lhs.common.exception.ServiceException;
import com.lhs.entity.vo.dev.AccessReport.*;
import com.lhs.entity.dto.AccessScope;
import com.lhs.mapper.admin.AccessLogMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Consumer;

@Service
public class AccessReportService {
    private final AccessLogMapper mapper;
    private final AccessTodayCache todayCache;

    public AccessReportService(AccessLogMapper mapper, AccessTodayCache todayCache) {
        this.mapper = mapper;
        this.todayCache = todayCache;
    }

    /** 左闭右开。页面和维度按自然日合并，今天以缓存截止时间为准。 */
    public record Window(LocalDateTime start, LocalDateTime end, AccessScope scope) {
        public Window(LocalDateTime start, LocalDateTime end) {
            this(start, end, AccessScope.ALL);
        }

        public Window {
            Objects.requireNonNull(scope);
            if (!end.isAfter(start)) {
                throw new ServiceException(ResultCode.START_TIME_CANNOT_BE_GREATER_THAN_END_TIME);
            }
            if (end.isAfter(start.plusDays(35))) {
                throw new ServiceException(ResultCode.DATE_RANGE_TOO_LARGE);
            }
        }

        int shiftDays() {
            return (int) ChronoUnit.DAYS.between(start.toLocalDate(), end.minusNanos(1).toLocalDate()) + 1;
        }
    }

    public Live live(AccessScope scope) {
        LocalDateTime now = todayCache.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDate today = now.toLocalDate();
        var cached = todayCache.find(scope, now);
        Long yesterday = mapper.throughHour(today.minusDays(1), 24, scope);
        History history = mapper.history(today, scope);
        if (cached == null) return new Live(null, null, null, null, yesterday, null, null, history, now);
        int hour = cached.end().getHour();
        return new Live(cached.end(), cached.pv(), cached.ips(), cached.activeIps(), yesterday,
                mapper.throughHour(today.minusDays(1), hour, scope),
                mapper.throughHour(today.minusWeeks(1), hour, scope), history, now);
    }

    /** 历史只读 [start, end) 的汇总；今天独立使用 Redis，未命中不补查明细。 */
    private record Range(LocalDate start, LocalDate end, AccessScope scope, boolean includesToday,
                         AccessTodayCache.Snapshot snapshot, List<LocalDate> missing) {
        boolean hasHistory() { return start.isBefore(end); }
        LocalDateTime asOf(boolean cached) {
            return cached ? snapshot.end() : end.atStartOfDay();
        }
        List<LocalDate> missingDays(boolean cached) {
            if (!includesToday || cached) return missing;
            List<LocalDate> days = new ArrayList<>(missing);
            days.add(end);
            return days;
        }
    }

    private Range range(Window w) {
        LocalDate today = todayCache.now().toLocalDate();
        LocalDate start = w.start.toLocalDate();
        LocalDate end = w.end.toLocalDate();
        if (!w.start.equals(start.atStartOfDay()) || start.isAfter(today) || end.isAfter(today)
                || (end.isBefore(today) && !w.end.equals(end.atStartOfDay()))) {
            throw new ServiceException(ResultCode.PARAM_IS_INVALID, "历史报表请按完整自然日查询");
        }
        boolean includesToday = w.end.isAfter(today.atStartOfDay());
        if (includesToday) end = today;
        Set<LocalDate> published = start.isBefore(end)
                ? new HashSet<>(mapper.completedDays(start, end)) : Set.of();
        List<LocalDate> missing = start.datesUntil(end).filter(day -> !published.contains(day)).toList();
        var snapshot = includesToday ? todayCache.find(w.scope, w.end) : null;
        return new Range(start, end, w.scope, includesToday, snapshot, missing);
    }

    public Overview overview(Window w) {
        Range r = range(w);
        List<Daily> days = new ArrayList<>();
        List<Hour> hours = new ArrayList<>();
        if (r.hasHistory()) {
            days.addAll(mapper.completedDaily(r.start, r.end, r.scope));
            hours.addAll(mapper.completedHours(r.start, r.end, r.scope));
        }
        boolean cached = r.snapshot != null;
        if (cached) {
            days.add(new Daily(r.end, r.snapshot.pv(), r.snapshot.ips()));
            hours.addAll(r.snapshot.hours());
        }
        return new Overview(days, hours, r.missingDays(cached), r.asOf(cached));
    }

    public Dimensions dimensions(Window w) {
        Range r = range(w);
        Dimensions today = r.snapshot == null ? null : r.snapshot.dimensions();
        boolean cached = today != null;
        List<Daily> history = r.hasHistory() ? mapper.completedDaily(r.start, r.end, r.scope) : List.of();
        long total = history.stream().mapToLong(Daily::pv).sum() + (cached ? r.snapshot.pv() : 0);
        return new Dimensions(buckets(r, "device", cached ? today.devices() : List.of()),
                buckets(r, "browser", cached ? today.browsers() : List.of()),
                buckets(r, "os", cached ? today.systems() : List.of()),
                buckets(r, "region", cached ? today.regions() : List.of()),
                r.asOf(cached), r.missingDays(cached), total);
    }

    private List<Bucket> buckets(Range r, String type, List<Bucket> today) {
        Map<String, Long> totals = new HashMap<>();
        if (r.hasHistory()) {
            for (Bucket row : mapper.distribution(r.start, r.end, type, r.scope)) {
                totals.merge(row.name(), row.pv(), Long::sum);
            }
        }
        for (Bucket row : today) totals.merge(row.name(), row.pv(), Long::sum);
        return totals.entrySet().stream().map(e -> new Bucket(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingLong(Bucket::pv).reversed().thenComparing(Bucket::name))
                .limit(100).toList();
    }

    public Pages pages(Window w) {
        Range r = range(w);
        boolean cached = r.snapshot != null && r.snapshot.pages() != null;
        List<LocalDate> missing = r.missingDays(cached);
        LocalDate previousStart = r.start.minusDays(w.shiftDays());
        boolean compare = missing.isEmpty() && mapper.completedDays(previousStart, r.start).size() == w.shiftDays();
        boolean single = w.shiftDays() == 1;
        Ranking top = new Ranking(Comparator.comparingLong(Page::pv).reversed());
        Ranking rising = new Ranking(Comparator.comparingLong(Page::change).reversed());
        Ranking falling = new Ranking(Comparator.comparingLong(Page::change));
        Map<String, Long> modules = new HashMap<>();
        Map<String, Page> current = new HashMap<>();
        if (cached) r.snapshot.pages().forEach(page -> current.put(page.url(), page));

        // 先合并每个 URL 的历史与今日浏览量，再计算排行和模块。历史结果逐行读取。
        Consumer<Page> collect = row -> {
            Page extra = current.remove(row.url());
            long pv = row.pv() + (extra == null ? 0 : extra.pv());
            Long ips = single ? (extra == null ? row.ips() : extra.ips()) : null;
            Page page = new Page(row.url(), pv, ips, compare ? row.previousPv() : 0);
            if (pv > 0) {
                top.add(page);
                modules.merge(module(page.url()), pv, Long::sum);
            }
            if (compare && page.change() > 0) rising.add(page);
            if (compare && page.change() < 0) falling.add(page);
        };
        if (r.hasHistory() || compare) {
            mapper.pages(r.start, r.end, compare ? previousStart : r.start, r.scope, ctx -> collect.accept(ctx.getResultObject()));
        }
        for (String url : List.copyOf(current.keySet())) collect.accept(new Page(url, 0, null, 0));
        List<Bucket> groups = modules.entrySet().stream().map(e -> new Bucket(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingLong(Bucket::pv).reversed().thenComparing(Bucket::name)).toList();
        return new Pages(top.list(), rising.list(), falling.list(), groups, r.asOf(cached), compare, missing);
    }

    List<UrlDay> urlDays(Window w, List<String> urls) {
        Range r = range(w);
        List<UrlDay> rows = new ArrayList<>();
        if (r.hasHistory()) rows.addAll(mapper.urlDays(r.start, r.end, urls, r.scope));
        if (r.snapshot != null && r.snapshot.pages() != null) {
            for (Page page : r.snapshot.pages()) {
                if (urls.contains(page.url())) rows.add(new UrlDay(page.url(), r.end, page.pv()));
            }
        }
        return rows;
    }

    /** 分别取三个榜单，避免先按 PV 截断导致遗漏访问量下降的页面。 */
    private static class Ranking {
        private final TreeSet<Page> rows;

        Ranking(Comparator<Page> order) {
            rows = new TreeSet<>(order.thenComparing(Page::url));
        }

        void add(Page row) {
            rows.add(row);
            if (rows.size() > 30) rows.pollLast();
        }

        List<Page> list() { return List.copyOf(rows); }
    }

    static String module(String url) {
        String path;
        try {
            URI uri = URI.create(url);
            path = uri.getPath();
            if (path == null || (!uri.isAbsolute() && !url.startsWith("/"))) return "其他";
            // 只有明日方舟站使用下方路由约定，其他站点的根路径不能记作关卡推荐。
            if (uri.isAbsolute()) {
                String host = AccessSites.httpHost(url, false);
                if (host == null) return "其他";
                if (!AccessSites.ARK_HOSTS.contains(host)) {
                    return path.isEmpty() || path.equals("/") ? "其他站点首页" : "其他站点内页";
                }
            }
        } catch (IllegalArgumentException ignored) {
            return "其他";
        }
        if (path.isEmpty() || path.equals("/") || path.equals("/i")) return "关卡推荐";
        if (path.equals("/lb/recycle-drop")) return "回收站统计";
        if (path.equals("/survey/maarecruitdata")) return "公开招募";
        if (path.matches("/tools/(riic-|schedule|mower-|maa-schedule-).*")) return "基建";
        return switch (path.split("/", 3)[1]) {
            case "material", "statistics-material" -> "材料与商店";
            case "riic", "riicdev" -> "基建";
            case "survey" -> "干员调查";
            case "account" -> "用户中心";
            case "integrated-strategies" -> "集成战略";
            case "tools" -> "实用工具";
            case "lb" -> "制图工具";
            default -> "其他";
        };
    }
}
