package com.datacollect.gis;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/gis")
public class GisSituationController {
    private final GisSituationService situationService;

    public GisSituationController(GisSituationService situationService) {
        this.situationService = situationService;
    }

    @GetMapping("/{ontologyId}/situation")
    public Result<Map<String, Object>> situation(@PathVariable Long ontologyId) {
        return Result.ok(situationService.getSituation(ontologyId));
    }

    @PostMapping("/{ontologyId}/tracks/ingest")
    public Result<Map<String, Object>> ingestTrack(@PathVariable Long ontologyId, @RequestBody Map<String, Object> body) {
        Long instanceId = Long.parseLong(body.get("instanceId").toString());
        double lng = Double.parseDouble(body.get("lng").toString());
        double lat = Double.parseDouble(body.get("lat").toString());
        double alt = body.get("altitude") != null ? Double.parseDouble(body.get("altitude").toString()) : 0;
        double spd = body.get("speed") != null ? Double.parseDouble(body.get("speed").toString()) : 0;
        double hdg = body.get("heading") != null ? Double.parseDouble(body.get("heading").toString()) : 0;
        String recordedAt = body.get("recordedAt") != null ? body.get("recordedAt").toString() : null;
        return Result.ok(situationService.ingestTrackPoint(ontologyId, instanceId, lng, lat, alt, spd, hdg, recordedAt));
    }

    @PostMapping("/{ontologyId}/tracks/simulate-step")
    public Result<List<Map<String, Object>>> simulateStep(@PathVariable Long ontologyId) {
        return Result.ok(situationService.simulateTrackStep(ontologyId));
    }
}
