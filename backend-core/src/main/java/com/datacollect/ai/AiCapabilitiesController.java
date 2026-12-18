package com.datacollect.ai;

import com.datacollect.common.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 浏览器同源访问的 AI 能力探测接口。
 * 严禁返回任何服务密钥、内部地址或敏感凭据。
 */
@RestController
@RequestMapping("/api/ai")
public class AiCapabilitiesController {

    private final AiProperties properties;

    public AiCapabilitiesController(AiProperties properties) {
        this.properties = properties;
    }

    @GetMapping("/capabilities")
    public Result<Map<String, Object>> capabilities() {
        boolean enabled = properties.isEnabled();
        Map<String, Boolean> features = new LinkedHashMap<>();
        features.put("etlCatalog", enabled && properties.allowedToolSet().contains("etl.catalog"));
        features.put("opsDiagnosis", enabled && properties.isOpsEnabled()
                && properties.allowedToolSet().contains("ops.failureSummary")
                && properties.allowedToolSet().contains("ops.instance"));
        features.put("qualityGovernance", enabled && properties.isQualityEnabled()
                && properties.allowedToolSet().contains("quality.compare")
                && properties.allowedToolSet().contains("quality.suggest"));
        features.put("dataQuery", enabled && properties.isCatalogEnabled()
                && properties.allowedToolSet().contains("catalog.search")
                && properties.allowedToolSet().contains("catalog.aggregate"));
        features.put("etlDraft", enabled && properties.isEtlDraftEnabled()
                && properties.allowedToolSet().contains("etl.propose"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", enabled);
        payload.put("features", features);
        return Result.ok(payload);
    }
}
