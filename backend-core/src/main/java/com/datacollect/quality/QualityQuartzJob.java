package com.datacollect.quality;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class QualityQuartzJob implements Job {
    @Autowired
    private QualityService qualityService;

    @Override
    public void execute(JobExecutionContext context) {
        Long planId = context.getMergedJobDataMap().getLong("planId");
        qualityService.runPlan(planId, "SCHEDULE");
    }
}
