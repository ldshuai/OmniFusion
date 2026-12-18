package com.datacollect.ai;

import com.datacollect.common.Result;
import com.datacollect.etl.DagModels.DagDefinition;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S4 离线 ETL 草稿浏览器同源接口：
 * - GET /api/ai/etl/catalog：获取版本化的首批可生成算子清单
 * - POST /api/ai/etl/propose：基于当前画布内存快照提交草稿并由 Java 副本校验（不保存、不预跑、不执行）
 * - POST /api/ai/etl/verify-apply：应用前重新核对开关权限与最新画布摘要
 */
@RestController
@RequestMapping("/api/ai/etl")
public class AiEtlController {

    private final AiProperties properties;
    private final AiEtlDraftService draftService;
    private final AiAuditLogger auditLogger;

    public AiEtlController(AiProperties properties, AiEtlDraftService draftService, AiAuditLogger auditLogger) {
        this.properties = properties;
        this.draftService = draftService;
        this.auditLogger = auditLogger;
    }

    public record ProposeReq(
            Long baseRevision,
            String contextRef,
            String mode,
            DagDefinition dag,
            String question,
            Map<String, Object> bindings,
            List<Map<String, Object>> operations
    ) {}

    public record VerifyApplyReq(
            Long baseRevision,
            Long currentRevision,
            String expectedDigest,
            String mode,
            DagDefinition currentDag
    ) {}

    @GetMapping("/catalog")
    public ResponseEntity<Result<Map<String, Object>>> catalog() {
        if (!properties.isEnabled() || !properties.isEtlDraftEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "离线 ETL 草稿 AI 能力已关闭"));
        }
        return ResponseEntity.ok(Result.ok(draftService.generatableCatalog()));
    }

    @PostMapping("/propose")
    public ResponseEntity<Result<Map<String, Object>>> propose(@RequestBody ProposeReq req) {
        if (!properties.isEnabled() || !properties.isEtlDraftEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "离线 ETL 草稿 AI 能力已关闭"));
        }
        if (req == null || (req.mode() != null && !req.mode().isBlank() && !"etl".equalsIgnoreCase(req.mode().trim()))) {
            return ResponseEntity.status(400).body(Result.fail(400, "仅离线 ETL 画布支持 AI 草稿生成"));
        }
        long baseRev = req.baseRevision() != null ? req.baseRevision() : 0L;
        Map<String, Object> proposal = draftService.propose(
                baseRev, req.contextRef(), req.dag(), req.question(), req.bindings(), req.operations());
        auditLogger.record(
                "etl-draft-" + baseRev, "browser-etl-draft", "etl.propose", "etl",
                req.contextRef() == null ? "" : req.contextRef(),
                Boolean.TRUE.equals(proposal.get("applyAllowed")) ? "ALLOW" : "REJECTED",
                0L, null
        );
        return ResponseEntity.ok(Result.ok(proposal));
    }

    @PostMapping("/verify-apply")
    public ResponseEntity<Result<Map<String, Object>>> verifyApply(@RequestBody VerifyApplyReq req) {
        if (!properties.isEnabled() || !properties.isEtlDraftEnabled()) {
            return ResponseEntity.status(403).body(Result.fail(403, "离线 ETL 草稿 AI 能力已关闭"));
        }
        if (req == null || (req.mode() != null && !req.mode().isBlank() && !"etl".equalsIgnoreCase(req.mode().trim()))) {
            return ResponseEntity.status(400).body(Result.fail(400, "仅离线 ETL 画布支持应用草稿"));
        }
        String latestDigest = draftService.computeSnapshotDigest(req.currentDag());
        boolean revMatch = req.baseRevision() != null && req.baseRevision().equals(req.currentRevision());
        boolean digestMatch = req.expectedDigest() != null && req.expectedDigest().equals(latestDigest);
        boolean allowed = revMatch && digestMatch;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("allowed", allowed);
        out.put("latestDigest", latestDigest);
        if (!allowed) {
            out.put("reason", !revMatch
                    ? "画布在草稿生成后已发生手动变更（版本序号不一致），该草稿已失效"
                    : "当前画布快照摘要与草稿基线不一致，为防止覆盖最新改动已拒绝应用");
        }
        return ResponseEntity.ok(Result.ok(out));
    }
}
