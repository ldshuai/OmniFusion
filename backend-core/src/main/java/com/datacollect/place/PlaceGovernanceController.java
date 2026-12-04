package com.datacollect.place;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/place-governance")
public class PlaceGovernanceController {
    private final PlaceGovernanceService service;

    public PlaceGovernanceController(PlaceGovernanceService service) {
        this.service = service;
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        return Result.ok(service.getStatus());
    }

    @PostMapping("/run-dwd")
    public Result<Map<String, Object>> runDwd(@RequestBody(required = false) Map<String, Object> req) {
        return Result.ok(service.submitDwdPipeline(req != null ? req : Map.of()));
    }

    @PostMapping("/publish-blue-green")
    public Result<Map<String, Object>> publishBlueGreen(@RequestBody(required = false) Map<String, Object> req) {
        int parallelism = req != null && req.get("parallelism") != null ? Integer.parseInt(req.get("parallelism").toString()) : 4;
        int esBatchSize = req != null && req.get("esBatchSize") != null ? Integer.parseInt(req.get("esBatchSize").toString()) : 5000;
        return Result.ok(service.publishBlueGreen(parallelism, esBatchSize));
    }
}
