package com.datacollect.ai;

import com.datacollect.common.Result;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S2-B2 / S2-B3 质量画像短期会话登记与规则草稿应用前强校验接口。
 * 绝不调用 profiler/apply、规则保存、试跑、整改、复检或执行方案。
 */
@RestController
@RequestMapping("/api/ai/quality")
public class AiQualityController {

    public record RegisterProfileReq(
            Long datasourceId,
            String tableName,
            Long rowCount,
            List<Map<String, Object>> columns
    ) {}

    public record ValidateDraftReq(
            String profileRef,
            Long currentDatasourceId,
            String currentTableName,
            String catalogVersion,
            Map<String, Object> draft
    ) {}

    private final AiProperties properties;
    private final AiSessionService sessionService;
    private final AiQualityService qualityService;
    private final AiQualityRuleValidator ruleValidator;
    private final AiAuditLogger auditLogger;

    public AiQualityController(
            AiProperties properties,
            AiSessionService sessionService,
            AiQualityService qualityService,
            AiQualityRuleValidator ruleValidator,
            AiAuditLogger auditLogger
    ) {
        this.properties = properties;
        this.sessionService = sessionService;
        this.qualityService = qualityService;
        this.ruleValidator = ruleValidator;
        this.auditLogger = auditLogger;
    }

    @PostMapping("/profiles")
    public ResponseEntity<Result<Map<String, Object>>> registerProfile(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            @RequestBody(required = false) RegisterProfileReq req
    ) {
        if (!properties.isEnabled() || !properties.isQualityEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "质量治理 AI 助手功能已关闭"));
        }
        AiSessionService.SessionRecord session = sessionService.getValidSession(sessionToken);
        if (session == null) {
            return ResponseEntity.status(401).body(Result.fail(401, "会话不存在或已过期"));
        }
        if (req == null || req.datasourceId() == null || req.tableName() == null || req.tableName().isBlank()) {
            return ResponseEntity.status(400).body(Result.fail(400, "请先完成目标表画像分析再登记引用"));
        }
        AiQualityService.SessionProfileSnapshot snap = qualityService.registerSessionProfile(
                session.sessionToken(),
                req.datasourceId(),
                req.tableName(),
                req.rowCount() == null ? 0L : req.rowCount(),
                req.columns()
        );
        auditLogger.record("prof-reg", session.sessionDigest(), "quality.profile.register", "quality.suggest",
                "table:" + snap.tableName(), "ALLOW", 0, "OK");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("profileRef", snap.profileRef());
        data.put("datasourceId", snap.datasourceId());
        data.put("tableName", snap.tableName());
        data.put("rowCount", snap.rowCount());
        data.put("columnCount", snap.columns().size());
        data.put("catalogVersion", snap.catalogVersion());
        data.put("expiresAt", snap.expiresAt().toString());
        return ResponseEntity.ok(Result.ok(data));
    }

    @PostMapping("/drafts/validate")
    public ResponseEntity<Result<Map<String, Object>>> validateDraftForApply(
            @RequestHeader(value = "X-AI-Session", required = false) String sessionToken,
            @RequestBody(required = false) ValidateDraftReq req
    ) {
        if (!properties.isEnabled() || !properties.isQualityEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "质量治理 AI 助手功能已关闭"));
        }
        AiSessionService.SessionRecord session = sessionService.getValidSession(sessionToken);
        if (session == null) {
            return ResponseEntity.status(401).body(Result.fail(401, "会话不存在或已过期"));
        }
        if (req == null || req.draft() == null) {
            return ResponseEntity.status(400).body(Result.fail(400, "缺少规则草稿内容"));
        }

        // 1. 校验画像引用是否仍在当前会话有效期内
        AiQualityService.SessionProfileSnapshot snap = qualityService.getValidProfile(session.sessionToken(), req.profileRef());
        if (snap == null) {
            return ResponseEntity.status(409).body(Result.fail(409, "画像引用已过期或不属于当前会话，请刷新字段画像后重新生成草稿"));
        }

        // 2. 校验是否切表或切换数据源
        if (req.currentDatasourceId() != null && !req.currentDatasourceId().equals(snap.datasourceId())) {
            return ResponseEntity.status(409).body(Result.fail(409, "当前已切换数据源，草稿与目标对象不匹配，已阻断填入"));
        }
        if (req.currentTableName() != null && !req.currentTableName().isBlank()
                && !req.currentTableName().trim().equalsIgnoreCase(snap.tableName())) {
            return ResponseEntity.status(409).body(Result.fail(409, "当前已切换数据表，草稿与目标表不匹配，已阻断填入"));
        }

        // 3. 校验规则目录版本
        if (req.catalogVersion() != null && !req.catalogVersion().isBlank()
                && !AiQualityRuleValidator.CATALOG_VERSION.equals(req.catalogVersion().trim())) {
            return ResponseEntity.status(409).body(Result.fail(409, "规则目录版本已变化，请重新生成草稿"));
        }

        // 4. 强校验规则类型、枚举、上下界与参数白名单
        AiQualityRuleValidator.ValidationOutcome outcome = ruleValidator.validateDraft(req.draft());
        if (!outcome.valid()) {
            return ResponseEntity.status(400).body(Result.fail(400, "规则草稿校验未通过：" + String.join("；", outcome.errors())));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("valid", true);
        out.put("normalizedDraft", outcome.normalizedDraft());
        out.put("datasourceId", snap.datasourceId());
        out.put("tableName", snap.tableName());
        return ResponseEntity.ok(Result.ok(out));
    }
}
