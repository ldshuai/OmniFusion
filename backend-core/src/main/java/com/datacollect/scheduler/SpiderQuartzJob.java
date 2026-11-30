package com.datacollect.scheduler;

import com.datacollect.spider.SpiderService;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class SpiderQuartzJob implements Job {
    @Autowired
    private SpiderService spiderService;

    @Override
    public void execute(JobExecutionContext context) {
        Long flowId = context.getMergedJobDataMap().getLong("flowId");
        spiderService.runFlow(flowId, "SCHEDULE", null);
    }
}
