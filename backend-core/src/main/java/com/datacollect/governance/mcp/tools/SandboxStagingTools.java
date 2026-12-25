package com.datacollect.governance.mcp.tools;

import com.datacollect.ai.sandbox.*;
import com.datacollect.common.BusinessException;
import com.datacollect.governance.mcp.ToolRegistry;
import org.springframework.stereotype.Component;
import java.util.*;

@Component
public class SandboxStagingTools {
    public SandboxStagingTools(ToolRegistry registry, GisAccess access, SandboxStagingService staging,
                               GisJobs jobs, Optional<GisPublisher> publisher) {
        if (!access.enabled()) return;
        if (access.accepting()) {
            registry.registerHandler("sandbox_stage_inputs",staging::stage);
            registry.registerHandler("sandbox_execute",jobs::execute);
        }
        registry.registerHandler("sandbox_job_status",(ctx,args)->jobs.status(ctx,GisAccess.id(args.get("jobId"))));
        publisher.ifPresent(service->registry.registerHandler("sandbox_publish_outputs",(ctx,args)->{
            UUID job=GisAccess.id(args.get("jobId"));
            var status=jobs.status(ctx,job);
            if (!"succeeded".equals(status.get("execution_state"))) throw new BusinessException(409,"任务未成功");
            List<?> outputs=(List<?>)status.get("outputs");
            Set<String> selected=new LinkedHashSet<>(List.of("report.json"));
            for (Object path:(List<?>)args.getOrDefault("paths",List.of())) selected.add((String)path);
            var allowed=outputs.stream().map(item->((Map<?,?>)item).get("path")).toList();
            if (!allowed.containsAll(selected)) throw new BusinessException(403,"成果路径未登记");
            return service.publish(job,GisAccess.id(ctx.requestId()),List.copyOf(selected));
        }));
    }
}
