package com.datacollect.automate;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class AutomateQuartzJob implements Job {
    private static final Logger log = LoggerFactory.getLogger(AutomateQuartzJob.class);

    @Autowired
    private AutomateService automateService;

    @Override
    public void execute(JobExecutionContext context) {
        Long ruleId = context.getMergedJobDataMap().getLong("ruleId");
        try {
            automateService.runScheduledRule(ruleId);
        } catch (Exception e) {
            log.error("Quartz 执行定时监控规则失败 ruleId={}: {}", ruleId, e.getMessage());
        }
    }
}
