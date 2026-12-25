package com.datacollect.ai.sandbox;

import com.datacollect.common.BusinessException;
import java.util.*;

public record GisEvent(UUID eventId, UUID jobId, long sequence, String state, String stage,
                       Integer progress, String error, List<Output> outputs) {
    public record Output(String path, long size, String sha256) {}
    public static final Set<String> FINAL = Set.of("succeeded","failed","unknown");

    public void validate(UUID job) {
        if (!job.equals(jobId) || eventId==null || sequence<1 || state==null ||
                !Set.of("queued","running","succeeded","failed","unknown").contains(state)
                || progress!=null && (progress<0 || progress>100))
            throw new BusinessException("无效的 GIS 事件");
        if (!"succeeded".equals(state)) return;
        Set<String> seen = new HashSet<>();
        long total=0;
        if (outputs==null) throw new BusinessException("缺少成果");
        for (Output output:outputs) {
            String path=output.path();
            if (path==null || path.contains("\\") || path.codePoints().anyMatch(Character::isISOControl)
                    || Arrays.stream(path.split("/",-1)).anyMatch(p->Set.of("",".","..","execution.json").contains(p))
                    || output.size()<0 || output.size()>SandboxStagingService.BYTES-total || !seen.add(path)
                    || output.sha256()==null || !output.sha256().matches("[0-9a-f]{64}"))
                throw new BusinessException("无效的成果清单");
            total+=output.size();
        }
        if (!seen.contains("report.json")) throw new BusinessException("缺少成果报告");
    }

    public Map<String,Object> safe() {
        Map<String,Object> result=new LinkedHashMap<>();
        if (stage!=null && stage.matches("[a-zA-Z_]{1,50}")) result.put("stage",stage);
        if (progress!=null) result.put("progress",progress);
        if (error!=null && error.matches("[A-Z_]{1,64}")) result.put("error",error);
        if ("succeeded".equals(state)) result.put("outputs",outputs);
        return result;
    }
}
