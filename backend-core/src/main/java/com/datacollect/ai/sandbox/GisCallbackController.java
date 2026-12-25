package com.datacollect.ai.sandbox;

import org.springframework.web.bind.annotation.*;
import com.datacollect.common.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

@RestController
@RequestMapping("/internal/gis/jobs/{job}")
public class GisCallbackController {
    private final GisJobs jobs;
    private final SandboxStagingService staging;
    private final String token;

    public GisCallbackController(GisJobs jobs, SandboxStagingService staging,
                                 @Value("${GIS_RUNNER_TOKEN:}") String token) {
        this.jobs=jobs;
        this.staging=staging;
        this.token=token;
    }

    private void verify(String authorization) {
        if (token.isBlank() || !MessageDigest.isEqual(("Bearer "+token).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8)))
            throw new BusinessException(401,"Unauthorized");
    }

    @PostMapping("/events")
    public void event(@PathVariable UUID job,@RequestHeader(value="Authorization",defaultValue="") String auth,
                      @RequestBody GisEvent event) {
        verify(auth);
        jobs.event(job,event);
    }

    @PostMapping("/prepare")
    public void prepare(@PathVariable UUID job,@RequestHeader(value="Authorization",defaultValue="") String auth) {
        verify(auth);
        try { staging.prepare(job); }
        catch (Exception failed) { throw new BusinessException(409,"GIS preparation failed"); }
    }
}
