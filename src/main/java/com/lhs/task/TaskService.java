package com.lhs.task;

import com.lhs.service.maa.RecruitTagUploadService;
import com.lhs.service.survey.OperatorCarryRateService;
import com.lhs.service.material.*;

import com.lhs.service.survey.QuestionnaireService;
import com.lhs.service.user.BindService;
import com.lhs.service.user.UserSessionService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service

public class TaskService {

    private final StageService stageService;
    private final RecruitTagUploadService recruitTagUploadService;
    private final OperatorCarryRateService operatorCarryRateService;

    private final QuestionnaireService questionnaireService;

    private final UserSessionService userSessionService;
    private final BindService bindService;


    private final StageDropHourStatisticsService stageDropHourStatisticsService;

    private final RecycleDropDailyStatisticsService recycleDropDailyStatisticsService;

    public TaskService(

            StageService stageService,
            RecruitTagUploadService recruitTagUploadService,
            OperatorCarryRateService operatorCarryRateService,
            QuestionnaireService questionnaireService,
            UserSessionService userSessionService,
            BindService bindService,
            StageDropHourStatisticsService stageDropHourStatisticsService,
            RecycleDropDailyStatisticsService recycleDropDailyStatisticsService) {
        this.stageDropHourStatisticsService = stageDropHourStatisticsService;

        this.recycleDropDailyStatisticsService = recycleDropDailyStatisticsService;

        this.stageService = stageService;
        this.recruitTagUploadService = recruitTagUploadService;
        this.operatorCarryRateService = operatorCarryRateService;
        this.questionnaireService = questionnaireService;
        this.userSessionService = userSessionService;
        this.bindService = bindService;
    }

    // 每天执行一次的任务

     /**
     * 备份用户数据
     */
    @Scheduled(cron = "0 31 4 * * ?")
    public void backupUserInfo() {
        userSessionService.backupUserInfo();
        bindService.backupUserExternalAccountBinding();
    }

    /**
     * 备份问卷数据
     */
    @Scheduled(cron = "0 32 4 * * ?")
    public void backupQuestionnaireResult() {
        questionnaireService.backup();
    }

    // 按小时执行的任务


    /**
     * 统计上一个小时的关卡掉率数据
     */
    @Scheduled(cron = "0 15 * * * ?")
    public void statisticsLastHour() {
        stageDropHourStatisticsService.statisticsLastHour();
    }

    /**
     * 统计当天回收站每个物品的产出数量与上报批次数
     * 每小时执行一次，反复刷新当天数据，重跑幂等（旧数据置为过期）
     */
    @Scheduled(cron = "0 25 * * * ?")
    public void statisticsTodayRecycleDrop() {
        recycleDropDailyStatisticsService.statisticsToday();
    }

    /**
     * 统计昨天回收站每个物品的产出数量与上报批次数
     * 每天 4:00、22:00 各执行一次，22:00 用于补齐 4:00 之后补传的前一天数据
     */
    @Scheduled(cron = "0 0 4,22 * * ?")
    public void statisticsYesterdayRecycleDrop() {
        recycleDropDailyStatisticsService.statisticsYesterday();
    }

    /**
     * 删除回收站每日产出统计中已过期的数据
     * 每天 4:40 执行一次，清理重跑后遗留的 EXPIRE 记录
     */
    @Scheduled(cron = "0 40 4 * * ?")
    public void deleteExpireRecycleDropStatistics() {
        recycleDropDailyStatisticsService.deleteExpireStatistics();
    }

    /**
     * 公招统计
     */
    @Scheduled(cron = "0 1 * * * ?")
    public void recruitStatistics() {
        recruitTagUploadService.recruitStatistics();
    }

    /**
     * 拉取企鹅的关卡表
     */
    @Scheduled(cron = "0 4 * * * ?")
    public void pullPenguinStagesApi() {
        stageService.getPenguinStagesDropData();
    }

    /**
     * 统计昨天的干员携带率数据
     */
    @Scheduled(cron = "0 0 0/6 * * ?")
    public void statisticsYesterdayOperatorCarryRateTask() {
        operatorCarryRateService.statisticsYesterdayOperatorCarryRate();
    }



    // 按分钟执行的任务


    /**
     * 保存企鹅物流数据到本地
     */
    @Scheduled(cron = "0 0/10 * * * ?")
    public void savePenguinData() {
        stageService.savePenguinData();
    }

    /**
     * 统计今天的干员携带率数据
     */
    @Scheduled(cron = "0 0/30 * * * ?")
    public void statisticsTodayOperatorCarryRateTask() {
        operatorCarryRateService.statisticsTodayOperatorCarryRate();
    }

    /**
     * 删除过期的干员携带率数据
     */
    @Scheduled(cron = "0 0/10 * * * ?")
    public void deleteOperatorCarryRateExpireData() {
        operatorCarryRateService.deleteExpireData();
    }

    

   

}
