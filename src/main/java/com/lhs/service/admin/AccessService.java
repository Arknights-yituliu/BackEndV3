package com.lhs.service.admin;

import com.lhs.common.enums.ResultCode;
import com.lhs.common.exception.ServiceException;
import com.lhs.common.util.IdGenerator;
import com.lhs.common.util.IpUtil;
import com.lhs.common.util.UserAgentUtil;
import com.lhs.entity.dto.AccessLogDTO;
import com.lhs.entity.dto.AccessScope;
import com.lhs.service.admin.AccessReportService.Window;
import com.lhs.entity.po.admin.AccessLog;
import com.lhs.entity.vo.dev.AccessReport;
import com.lhs.entity.vo.dev.UrlPeriodDataVO;
import com.lhs.entity.vo.dev.UrlTotalVisitVO;
import com.lhs.entity.vo.dev.UrlVisitGroupVO;
import com.lhs.mapper.admin.AccessLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 访问记录服务
 * 负责访问日志的保存、流量统计、URL访问分析等功能
 */
@Service
public class AccessService {

    /** Top URL 数量 */
    private static final int TOP_URL_COUNT = 30;

    /** 允许查询的最大时间范围（35 天），覆盖整月 31 天的边界情况 */
    private static final long MAX_RANGE_MILLIS = 35L * 24 * 60 * 60 * 1000;

    /**
     * 小时维度格式：yyyy-MM-dd HH:00
     * <p>
     * 使用 DateTimeFormatter（不可变、线程安全）而非 SimpleDateFormat：
     * 后者内部持有可变 Calendar，被静态共享时并发 format 会把 A 天的时间格式化成 B 天
     */
    private static final DateTimeFormatter HOUR_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00");

    /** 天维度格式：yyyy-MM-dd */
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 日志字段最大长度，与 access_log.url / referer 的 varchar(500) 对齐 */
    private static final int LOG_FIELD_MAX_LENGTH = 500;

    /** 地域字段最大长度，与 access_log.region 的 varchar(100) 对齐 */
    private static final int REGION_MAX_LENGTH = 100;

    /** IP 字段最大长度，与 access_log.ip 的 varchar(50) 对齐 */
    private static final int IP_MAX_LENGTH = 50;

    /**
     * User-Agent 最大长度
     * <p>
     * 字段是 text（理论上限 65535 字节），但不做截断等于让客户端决定单行大小：
     * 几条 MB 级 UA 就能把整表撑爆，且 text 超长会退化为行外存储影响读取
     */
    private static final int USER_AGENT_MAX_LENGTH = 512;

    /**
     * 按天格式化（yyyy-MM-dd）
     *
     * @param date 时间
     * @return 格式化结果，按 JVM 默认时区换算
     */
    private static String formatDay(Date date) {
        return DAY_FORMAT.format(toLocalDateTime(date));
    }

    /**
     * 裁剪 URL / Referer 的查询参数并限制长度
     * <p>
     * 只保留 "?" 之前的部分：query 里可能带 token 等凭证，也会让字段长度不可控
     *
     * @param value    原始值
     * @param fallback 值为 null 时的占位内容
     * @return 裁剪后的值
     */
    private static String sanitizeUrlField(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        int queryIndex = value.indexOf('?');
        String trimmed = queryIndex >= 0 ? value.substring(0, queryIndex) : value;
        if (trimmed.length() > LOG_FIELD_MAX_LENGTH) {
            trimmed = trimmed.substring(0, LOG_FIELD_MAX_LENGTH);
        }
        return trimmed;
    }

    /**
     * 按列宽截断任意字符串
     *
     * @param value     原始值
     * @param maxLength 目标列的最大长度
     * @param fallback  值为 null/空白时的占位内容
     * @return 截断后的值
     */
    private static String truncate(String value, int maxLength, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    /**
     * 归一化入库的 URL：去查询参数、去结尾斜杠，保留协议与域名
     * <p>
     * 归一化放在写入侧而不是统计侧：统计 SQL 一旦用函数包裹 url 列就无法用索引，
     * 且"同一页面的不同写法"会在 GROUP BY 里被拆成多行。
     * 保留协议与域名是为了与存量数据口径一致（历史 access_log.url 均为完整地址）；
     * 兼容三种形态：{@code /a/b}、{@code /a/b/}、{@code https://host/a/b/}。
     *
     * @param value 上报的 URL
     * @return 归一化后的 URL（空值返回 "Empty"）
     */
    static String normalizeUrlForStore(String value) {
        if (value == null || value.isBlank()) {
            return "Empty";
        }
        String trimmed = sanitizeUrlField(value.trim(), "Empty");

        // 只去掉结尾斜杠，避免同一页面因写法不同在统计时被拆开；协议与域名原样保留
        if (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? "/" : trimmed;
    }

    /**
     * 按小时格式化（yyyy-MM-dd HH:00）
     *
     * @param date 时间
     * @return 格式化结果，按 JVM 默认时区换算
     */
    private static String formatHour(Date date) {
        return HOUR_FORMAT.format(toLocalDateTime(date));
    }

    /**
     * java.util.Date 转 LocalDateTime，时区与 SimpleDateFormat 默认行为保持一致
     *
     * @param date 时间
     * @return 本地时间
     */
    private static LocalDateTime toLocalDateTime(Date date) {
        return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
    }

    private final AccessLogMapper accessLogMapper;
    private final IdGenerator idGenerator;
    private final AccessSites sites;
    private final AccessReportService reports;

    public AccessService(AccessLogMapper accessLogMapper, AccessSites sites, AccessReportService reports) {
        this.reports = reports;
        this.sites = sites;
        this.accessLogMapper = accessLogMapper;
        this.idGenerator = new IdGenerator(3L);
    }

    /**
     * 保存访问日志
     *
     * @param request      HTTP请求对象
     * @param accessLogDTO 访问日志数据（url, region）
     */
    public void saveAccessLog(HttpServletRequest request, AccessLogDTO accessLogDTO) {
        AccessLog accessLog = new AccessLog();

        accessLog.setId(idGenerator.nextId());

        // Referer 与 URL 一律裁剪掉查询参数
        // 前端曾把 token 拼在 query 上（如 /user/info?token=xxx），原样入库等于把登录凭证写进数据库；
        // 同时限制长度，避免超长值触发 "Data too long for column" 导致整条日志写入失败
        accessLog.setReferer(sanitizeUrlField(request.getHeader("Referer"), "Unknown"));
        // URL 额外做归一化（去结尾斜杠、保留域名），统计侧才能直接 GROUP BY url
        String url = normalizeUrlForStore(accessLogDTO.getUrl());
        accessLog.setSiteHost(sites.identify(accessLogDTO.getUrl(), request.getHeader("Origin")));
        // 使用来源补齐站内路径，使同一路径在全站排行中仍能区分域名。
        if (accessLog.getSiteHost() != null && url.startsWith("/")) {
            url = normalizeUrlForStore(request.getHeader("Origin") + url);
        }
        accessLog.setUrl(url);

        // 访问时间
        accessLog.setAccessTime(new Date());
        accessLog.setDomainId(sites.domainId(accessLog.getSiteHost(), toLocalDateTime(accessLog.getAccessTime())));

        // IP：来源可能是客户端可伪造的 X-Forwarded-For，长度不可信
        accessLog.setIp(truncate(IpUtil.getIpAddress(request), IP_MAX_LENGTH, "Unknown").trim());

        // User-Agent 解析
        accessLog.setBrowser(UserAgentUtil.getBrowser(request));
        accessLog.setOs(UserAgentUtil.getOs(request));
        accessLog.setDevice(UserAgentUtil.getDevice(request));

        // 若浏览器/OS/设备任一为Unknown，保存完整User-Agent备查
        if ("Unknown".equals(accessLog.getBrowser()) || "Unknown".equals(accessLog.getOs()) || "Unknown".equals(accessLog.getDevice())) {
            accessLog.setUserAgent(truncate(UserAgentUtil.getUserAgent(request), USER_AGENT_MAX_LENGTH, "Unknown"));
        }

        // 地域：客户端完全可控，超长会触发 "Data too long for column region"
        String region = accessLogDTO.getRegion();
        if (region == null || region.isBlank() || "Unknown".equalsIgnoreCase(region)) {
            // 兼容只上报 URL 的客户端。由反向代理覆盖此头，未配置时归入未知。
            region = request.getHeader("X-Geo-Region");
        }
        accessLog.setRegion(truncate(region, REGION_MAX_LENGTH, "Unknown"));

        accessLogMapper.insert(accessLog);
    }

    // 兼容旧接口首尾日期均包含的约定，复用新版报表的数据来源。
    private Window legacyWindow(Date start, Date end, AccessScope scope) {
        long duration = end.getTime() - start.getTime();
        if (duration <= 0) throw new ServiceException(ResultCode.START_TIME_CANNOT_BE_GREATER_THAN_END_TIME);
        if (duration > MAX_RANGE_MILLIS) throw new ServiceException(ResultCode.DATE_RANGE_TOO_LARGE);
        LocalDateTime from = toLocalDateTime(start).toLocalDate().atStartOfDay();
        LocalDateTime until = toLocalDateTime(end).toLocalDate().plusDays(1).atStartOfDay();
        LocalDateTime now = LocalDateTime.now();
        return new Window(from, until.isAfter(now) ? now : until, scope);
    }

    public List<UrlVisitGroupVO> getUrlDailyVisits(Date start, Date end, AccessScope scope) {
        Window w = legacyWindow(start, end, scope);
        AccessReport.Pages pages = reports.pages(w);
        List<String> urls = pages.top().stream().limit(TOP_URL_COUNT).map(AccessReport.Page::url).toList();
        if (urls.isEmpty()) return List.of();
        Map<String, Map<String, Long>> counts = new HashMap<>();
        for (AccessReport.UrlDay row : reports.urlDays(w, urls)) {
            counts.computeIfAbsent(row.url(), k -> new HashMap<>()).put(row.day().toString(), row.pv());
        }
        List<String> days = generateAllDays(start, end);
        pages.missingDays().forEach(day -> days.remove(day.toString()));
        return urls.stream().map(url -> new UrlVisitGroupVO(url, periods(days, counts.getOrDefault(url, Map.of())))).toList();
    }

    public List<UrlTotalVisitVO> getUrlTotalVisits(Date start, Date end, AccessScope scope) {
        AccessReport.Pages pages = reports.pages(legacyWindow(start, end, scope));
        long other = pages.modules().stream().mapToLong(AccessReport.Bucket::pv).sum();
        List<UrlTotalVisitVO> result = new ArrayList<>();
        for (AccessReport.Page row : pages.top().stream().limit(15).toList()) {
            result.add(new UrlTotalVisitVO(row.url(), row.pv()));
            other -= row.pv();
        }
        if (other > 0) result.add(new UrlTotalVisitVO("其他", other));
        return result;
    }

    public List<UrlPeriodDataVO> getHourlyTotalVisits(Date start, Date end, AccessScope scope) {
        Map<String, Long> counts = new HashMap<>();
        var report = reports.overview(legacyWindow(start, end, scope));
        for (AccessReport.Hour row : report.hours()) {
            counts.put(HOUR_FORMAT.format(row.day().atTime(row.hour(), 0)), row.pv());
        }
        List<String> hours = generateAllHours(start, end);
        hours.removeIf(label -> report.missingDays().contains(java.time.LocalDate.parse(label.substring(0, 10)))
                || label.compareTo(HOUR_FORMAT.format(report.asOf())) >= 0);
        return periods(hours, counts);
    }

    public List<UrlPeriodDataVO> getDailyTotalVisits(Date start, Date end, AccessScope scope) {
        Map<String, Long> counts = new HashMap<>();
        var report = reports.overview(legacyWindow(start, end, scope));
        for (AccessReport.Daily row : report.days()) {
            counts.put(row.day().toString(), row.pv());
        }
        List<String> days = generateAllDays(start, end);
        report.missingDays().forEach(day -> days.remove(day.toString()));
        return periods(days, counts);
    }

    private List<UrlPeriodDataVO> periods(List<String> labels, Map<String, Long> counts) {
        return labels.stream().map(label -> new UrlPeriodDataVO(label, counts.getOrDefault(label, 0L))).toList();
    }

    /**
     * 生成时间范围内所有整点小时的时间字符串列表
     */
    private List<String> generateAllHours(Date startTime, Date endTime) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(startTime);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);

        Calendar end = Calendar.getInstance();
        end.setTime(endTime);
        end.set(Calendar.MINUTE, 0);
        end.set(Calendar.SECOND, 0);
        end.set(Calendar.MILLISECOND, 0);

        List<String> hours = new ArrayList<>();
        while (!cal.after(end)) {
            hours.add(formatHour(cal.getTime()));
            cal.add(Calendar.HOUR_OF_DAY, 1);
        }
        return hours;
    }

    /**
     * 生成时间范围内所有日期的字符串列表
     */
    private List<String> generateAllDays(Date startTime, Date endTime) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(startTime);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);

        Calendar end = Calendar.getInstance();
        end.setTime(endTime);
        end.set(Calendar.HOUR_OF_DAY, 0);
        end.set(Calendar.MINUTE, 0);
        end.set(Calendar.SECOND, 0);
        end.set(Calendar.MILLISECOND, 0);

        List<String> days = new ArrayList<>();
        while (!cal.after(end)) {
            days.add(formatDay(cal.getTime()));
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return days;
    }
}
