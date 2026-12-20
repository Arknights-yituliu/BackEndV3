package com.lhs.mapper.admin;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lhs.entity.dto.AccessScope;
import com.lhs.entity.po.admin.AccessLog;
import com.lhs.entity.vo.dev.AccessReport.*;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ResultType;
import org.apache.ibatis.session.ResultHandler;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 访问日志Mapper接口
 * 对应数据库表：access_log
 */
@Repository
public interface AccessLogMapper extends BaseMapper<AccessLog> {

    // 仅供当日缓存加载器使用。
    long countUniqueVisitors(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end, @Param("scope") AccessScope scope);
    List<Hour> hourly(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end, @Param("scope") AccessScope scope);
    List<Page> todayPages(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end,
                          @Param("scope") AccessScope scope, @Param("limit") int limit);
    List<Bucket> todayDistribution(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end,
                                   @Param("dimension") String dimension, @Param("scope") AccessScope scope);

    // 历史区间只读已发布的汇总。
    History history(@Param("today") LocalDate today, @Param("scope") AccessScope scope);
    List<LocalDate> completedDays(@Param("start") LocalDate start, @Param("end") LocalDate end);
    List<Daily> completedDaily(@Param("start") LocalDate start, @Param("end") LocalDate end, @Param("scope") AccessScope scope);
    List<Hour> completedHours(@Param("start") LocalDate start, @Param("end") LocalDate end, @Param("scope") AccessScope scope);
    Long throughHour(@Param("day") LocalDate day, @Param("hour") int hour, @Param("scope") AccessScope scope);
    List<Bucket> distribution(@Param("start") LocalDate start, @Param("end") LocalDate end,
                              @Param("dimension") String dimension, @Param("scope") AccessScope scope);
    @ResultType(Page.class)
    void pages(@Param("start") LocalDate start, @Param("end") LocalDate end,
               @Param("previousStart") LocalDate previousStart, @Param("scope") AccessScope scope, ResultHandler<Page> handler);
    List<UrlDay> urlDays(@Param("start") LocalDate start, @Param("end") LocalDate end,
                         @Param("urls") List<String> urls, @Param("scope") AccessScope scope);
}
