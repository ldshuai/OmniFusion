package com.datacollect.service.monitor;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class ServiceAlertCheckJob implements Job {
    @Autowired
    private ServiceMonitorAlertService monitorAlertService;

    @Override
    public void execute(JobExecutionContext context) {
        monitorAlertService.evaluateAllRules();
    }
}
