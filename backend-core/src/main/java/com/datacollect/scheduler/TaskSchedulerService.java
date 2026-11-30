package com.datacollect.scheduler;

import com.datacollect.common.BusinessException;
import org.quartz.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Date;

@Service
public class TaskSchedulerService {
    private final Scheduler scheduler;

    public TaskSchedulerService(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    public void scheduleEtlJob(Long pipelineId, String scheduleType, String scheduleExpr, boolean enabled) {
        JobKey jobKey = JobKey.jobKey("etl-" + pipelineId, "ETL");
        TriggerKey triggerKey = TriggerKey.triggerKey("etl-trig-" + pipelineId, "ETL");
        try {
            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }
            if (!enabled || scheduleType == null || "MANUAL".equalsIgnoreCase(scheduleType)) {
                return;
            }

            JobDetail job = JobBuilder.newJob(EtlQuartzJob.class)
                    .withIdentity(jobKey)
                    .usingJobData("pipelineId", pipelineId)
                    .build();

            Trigger trigger = switch (scheduleType.toUpperCase()) {
                case "ONCE" -> {
                    Instant runAt = Instant.parse(scheduleExpr);
                    yield TriggerBuilder.newTrigger()
                            .withIdentity(triggerKey)
                            .startAt(Date.from(runAt))
                            .withSchedule(SimpleScheduleBuilder.simpleSchedule().withRepeatCount(0))
                            .build();
                }
                case "INTERVAL" -> {
                    int seconds = Math.max(5, Integer.parseInt(scheduleExpr.trim()));
                    yield TriggerBuilder.newTrigger()
                            .withIdentity(triggerKey)
                            .startNow()
                            .withSchedule(SimpleScheduleBuilder.simpleSchedule().withIntervalInSeconds(seconds).repeatForever())
                            .build();
                }
                case "CRON" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .withSchedule(CronScheduleBuilder.cronSchedule(scheduleExpr.trim()))
                        .build();
                default -> throw new BusinessException("不支持的调度策略: " + scheduleType);
            };

            scheduler.scheduleJob(job, trigger);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("配置调度任务失败: " + e.getMessage());
        }
    }

    public void scheduleSpiderJob(Long flowId, String scheduleType, String scheduleExpr, boolean enabled) {
        JobKey jobKey = JobKey.jobKey("spider-" + flowId, "SPIDER");
        TriggerKey triggerKey = TriggerKey.triggerKey("spider-trig-" + flowId, "SPIDER");
        try {
            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }
            if (!enabled || scheduleType == null || "MANUAL".equalsIgnoreCase(scheduleType)) {
                return;
            }
            JobDetail job = JobBuilder.newJob(SpiderQuartzJob.class)
                    .withIdentity(jobKey)
                    .usingJobData("flowId", flowId)
                    .build();
            Trigger trigger = switch (scheduleType.toUpperCase()) {
                case "ONCE" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startAt(Date.from(Instant.parse(scheduleExpr)))
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule().withRepeatCount(0))
                        .build();
                case "INTERVAL" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startNow()
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                                .withIntervalInSeconds(Math.max(10, Integer.parseInt(scheduleExpr.trim()))).repeatForever())
                        .build();
                case "CRON" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .withSchedule(CronScheduleBuilder.cronSchedule(scheduleExpr.trim()))
                        .build();
                default -> throw new BusinessException("不支持的调度策略: " + scheduleType);
            };
            scheduler.scheduleJob(job, trigger);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("配置爬虫定时调度失败: " + e.getMessage());
        }
    }

    public void scheduleQualityJob(Long planId, String scheduleType, String scheduleExpr, boolean enabled) {
        JobKey jobKey = JobKey.jobKey("dq-" + planId, "QUALITY");
        TriggerKey triggerKey = TriggerKey.triggerKey("dq-trig-" + planId, "QUALITY");
        try {
            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }
            if (!enabled || scheduleType == null || "MANUAL".equalsIgnoreCase(scheduleType)) {
                return;
            }
            JobDetail job = JobBuilder.newJob(com.datacollect.quality.QualityQuartzJob.class)
                    .withIdentity(jobKey)
                    .usingJobData("planId", planId)
                    .build();
            Trigger trigger = switch (scheduleType.toUpperCase()) {
                case "ONCE" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startAt(Date.from(Instant.parse(scheduleExpr)))
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule().withRepeatCount(0))
                        .build();
                case "INTERVAL" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startNow()
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                                .withIntervalInSeconds(Math.max(10, Integer.parseInt(scheduleExpr.trim()))).repeatForever())
                        .build();
                case "CRON" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .withSchedule(CronScheduleBuilder.cronSchedule(scheduleExpr.trim()))
                        .build();
                default -> throw new BusinessException("不支持的调度策略: " + scheduleType);
            };
            scheduler.scheduleJob(job, trigger);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("配置质量检测调度失败: " + e.getMessage());
        }
    }

    public void scheduleMappingJob(Long mappingId, String scheduleType, String scheduleExpr, boolean enabled) {
        JobKey jobKey = JobKey.jobKey("ont-map-" + mappingId, "ONTOLOGY_MAPPING");
        TriggerKey triggerKey = TriggerKey.triggerKey("ont-map-trig-" + mappingId, "ONTOLOGY_MAPPING");
        try {
            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }
            if (!enabled || scheduleType == null || "MANUAL".equalsIgnoreCase(scheduleType)) {
                return;
            }
            JobDetail job = JobBuilder.newJob(com.datacollect.ontology.OntologyMappingQuartzJob.class)
                    .withIdentity(jobKey)
                    .usingJobData("mappingId", mappingId)
                    .build();
            Trigger trigger = switch (scheduleType.toUpperCase()) {
                case "ONCE" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startAt(Date.from(Instant.parse(scheduleExpr)))
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule().withRepeatCount(0))
                        .build();
                case "INTERVAL" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startNow()
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule()
                                .withIntervalInSeconds(Math.max(10, Integer.parseInt(scheduleExpr.trim()))).repeatForever())
                        .build();
                case "CRON" -> TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .withSchedule(CronScheduleBuilder.cronSchedule(scheduleExpr.trim()))
                        .build();
                default -> throw new BusinessException("不支持的调度策略: " + scheduleType);
            };
            scheduler.scheduleJob(job, trigger);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("配置本体映射调度失败: " + e.getMessage());
        }
    }

    public void scheduleAutomateJob(Long ruleId, String scheduleExpr, boolean enabled) {
        JobKey jobKey = JobKey.jobKey("auto-" + ruleId, "AUTOMATE");
        TriggerKey triggerKey = TriggerKey.triggerKey("auto-trig-" + ruleId, "AUTOMATE");
        try {
            if (scheduler.checkExists(jobKey)) {
                scheduler.deleteJob(jobKey);
            }
            if (!enabled || scheduleExpr == null || scheduleExpr.isBlank()) {
                return;
            }
            JobDetail job = JobBuilder.newJob(com.datacollect.automate.AutomateQuartzJob.class)
                    .withIdentity(jobKey)
                    .usingJobData("ruleId", ruleId)
                    .build();
            String expr = scheduleExpr.trim();
            Trigger trigger;
            if (expr.matches("\\d+")) {
                int sec = Math.max(10, Integer.parseInt(expr));
                trigger = TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .startNow()
                        .withSchedule(SimpleScheduleBuilder.simpleSchedule().withIntervalInSeconds(sec).repeatForever())
                        .build();
            } else {
                trigger = TriggerBuilder.newTrigger()
                        .withIdentity(triggerKey)
                        .withSchedule(CronScheduleBuilder.cronSchedule(expr))
                        .build();
            }
            scheduler.scheduleJob(job, trigger);
        } catch (Exception e) {
            throw new BusinessException("配置定时监控调度失败: " + e.getMessage());
        }
    }
}
