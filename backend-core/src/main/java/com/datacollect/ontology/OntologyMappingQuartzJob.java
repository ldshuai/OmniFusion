package com.datacollect.ontology;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class OntologyMappingQuartzJob implements Job {
    private static final Logger log = LoggerFactory.getLogger(OntologyMappingQuartzJob.class);

    @Autowired
    private OntologyMappingService mappingService;

    @Override
    public void execute(JobExecutionContext context) {
        Long mappingId = context.getMergedJobDataMap().getLong("mappingId");
        try {
            mappingService.runMapping(mappingId);
        } catch (Exception e) {
            log.error("Quartz 执行本体映射任务失败 mappingId={}: {}", mappingId, e.getMessage());
        }
    }
}
