package com.lhs.entity.vo.dev;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** 访问统计仅返回聚合值。时间窗口左闭右开，按服务端本地时间计算。 */
public final class AccessReport {
    private AccessReport() {}

    public record Daily(LocalDate day, long pv, Long ips) {}
    public record UrlDay(String url, LocalDate day, long pv) {}
    public record Hour(LocalDate day, int hour, long pv, Long ips) {}
    public record Overview(List<Daily> days, List<Hour> hours, List<LocalDate> missingDays, LocalDateTime asOf) {}
    public record History(long pv, long peak) {}
    public record Live(LocalDateTime asOf, Long todayPv, Long todayIps, Long activeIps,
                       Long yesterdayPv, Long yesterdaySameTime, Long lastWeekSameTime, History history,
                       LocalDateTime serverTime) {}
    public record Bucket(String name, long pv) {}
    public record Dimensions(List<Bucket> devices, List<Bucket> browsers, List<Bucket> systems,
                             List<Bucket> regions, LocalDateTime asOf, List<LocalDate> missingDays, long totalPv) {}
    public record Page(String url, long pv, @JsonInclude(JsonInclude.Include.NON_NULL) Long ips, long previousPv) {
        public long change() { return pv - previousPv; }
    }
    public record Pages(List<Page> top, List<Page> rising, List<Page> falling, List<Bucket> modules,
                        LocalDateTime asOf, boolean comparisonAvailable, List<LocalDate> missingDays) {}
}
