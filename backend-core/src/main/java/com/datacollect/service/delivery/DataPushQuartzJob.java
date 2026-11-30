package com.datacollect.service.delivery;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class DataPushQuartzJob implements Job {
    @Autowired
    private DataPushService pushService;

    @Override
    public void execute(JobExecutionContext context) {
        Long pushJobId = context.getMergedJobDataMap().getLong("pushJobId");
        pushService.executePushJob(pushJobId, "SCHEDULED");
    }
}
