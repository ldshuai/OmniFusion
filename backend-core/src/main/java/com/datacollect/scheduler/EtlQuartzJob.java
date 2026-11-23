package com.datacollect.scheduler;

import com.datacollect.etl.EtlPipelineService;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class EtlQuartzJob implements Job {
    @Autowired
    private EtlPipelineService etlPipelineService;

    @Override
    public void execute(JobExecutionContext context) {
        Long pipelineId = context.getMergedJobDataMap().getLong("pipelineId");
        etlPipelineService.executePipeline(pipelineId, "SCHEDULE", null);
    }
}
