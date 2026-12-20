package com.lhs.controller.admin;

import com.lhs.common.util.Result;
import com.lhs.entity.dto.AccessLogDTO;
import com.lhs.entity.vo.dev.AccessReport.*;
import com.lhs.entity.vo.dev.UrlPeriodDataVO;
import com.lhs.entity.vo.dev.UrlTotalVisitVO;
import com.lhs.entity.vo.dev.UrlVisitGroupVO;
import com.lhs.service.admin.AccessService;
import com.lhs.service.admin.AccessSites;
import com.lhs.service.admin.AccessReportService;
import com.lhs.service.admin.AccessReportService.Window;
import jakarta.servlet.http.HttpServletRequest;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 访问记录控制器
 * 提供访问日志的上报和统计接口
 */
@RestController
public class AccessController {

    private final AccessService accessService;
    private final AccessReportService reports;
    private final AccessSites sites;

    public AccessController(AccessService accessService, AccessReportService reports, AccessSites sites) {
        this.sites = sites;
        this.reports = reports;
        this.accessService = accessService;
    }

    /**
     * 保存访问日志
     *
     * @param accessLogDTO 访问日志对象（url, region）
     * @return 操作结果
     */
    @PostMapping("/access-log")
    public Result<Void> saveAccessLog(HttpServletRequest request, @RequestBody AccessLogDTO accessLogDTO) {
        accessService.saveAccessLog(request, accessLogDTO);
        return Result.success();
    }


    /**
     * 按URL维度获取指定时间范围内每个URL每天的访问次数分布（按URL分组）
     * 返回Top 30 URL，时间范围最大不超过35天
     * @param start 开始时间（格式 yyyy-MM-dd HH:mm:ss）
     * @param end   结束时间（格式 yyyy-MM-dd HH:mm:ss）
     * @return URL分组访问量列表
     */
    @GetMapping("/admin/access-log/url/daily")
    public Result<List<UrlVisitGroupVO>> getUrlDailyVisits(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        List<UrlVisitGroupVO> visits = accessService.getUrlDailyVisits(start, end, sites.resolve(site, domainIds));
        return Result.success(visits);
    }

    /**
     * 按URL维度获取指定时间范围内每个URL的总访问次数
     * Top 15 单独列出，其余合并为"其他"，时间范围最大不超过35天
     * @param start 开始时间（格式 yyyy-MM-dd HH:mm:ss）
     * @param end   结束时间（格式 yyyy-MM-dd HH:mm:ss）
     * @return URL总访问量列表
     */
    @GetMapping("/admin/access-log/url/total")
    public Result<List<UrlTotalVisitVO>> getUrlTotalVisits(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        List<UrlTotalVisitVO> visits = accessService.getUrlTotalVisits(start, end, sites.resolve(site, domainIds));
        return Result.success(visits);
    }

    /**
     * 按小时维度获取指定时间范围内每小时的总访问量（所有URL聚合）
     * 时间范围最大不超过35天
     * @param start 开始时间（格式 yyyy-MM-dd HH:mm:ss）
     * @param end   结束时间（格式 yyyy-MM-dd HH:mm:ss）
     * @return 每小时总访问量列表
     */
    @GetMapping("/admin/access-log/hourly")
    public Result<List<UrlPeriodDataVO>> getHourlyTotalVisits(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        List<UrlPeriodDataVO> visits = accessService.getHourlyTotalVisits(start, end, sites.resolve(site, domainIds));
        return Result.success(visits);
    }

    /**
     * 按天维度获取指定时间范围内每日的总访问量（所有URL聚合）
     * 时间范围最大不超过35天
     * @param start 开始时间（格式 yyyy-MM-dd HH:mm:ss）
     * @param end   结束时间（格式 yyyy-MM-dd HH:mm:ss）
     * @return 每日总访问量列表
     */
    @GetMapping("/admin/access-log/daily")
    public Result<List<UrlPeriodDataVO>> getDailyTotalVisits(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") Date end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        List<UrlPeriodDataVO> visits = accessService.getDailyTotalVisits(start, end, sites.resolve(site, domainIds));
        return Result.success(visits);
    }

    @GetMapping("/admin/access-log/sites")
    public Result<List<AccessSites.Option>> sites() {
        return Result.success(sites.options());
    }

    @GetMapping("/admin/access-log/realtime")
    public Result<Live> live(@RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        return Result.success(reports.live(sites.resolve(site, domainIds)));
    }

    @GetMapping("/admin/access-log/overview")
    public Result<Overview> overview(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        return Result.success(reports.overview(new Window(start, end, sites.resolve(site, domainIds))));
    }

    @GetMapping("/admin/access-log/dimension")
    public Result<Dimensions> dimensions(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        return Result.success(reports.dimensions(new Window(start, end, sites.resolve(site, domainIds))));
    }

    @GetMapping("/admin/access-log/pages")
    public Result<Pages> pages(
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime start,
            @RequestParam @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime end,
            @RequestParam(name = "site", required = false) String site,
            @RequestParam(name = "domainIds", required = false) List<Long> domainIds) {
        return Result.success(reports.pages(new Window(start, end, sites.resolve(site, domainIds))));
    }
}
