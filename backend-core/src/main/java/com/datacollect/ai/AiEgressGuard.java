package com.datacollect.ai;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 外部模型出口校验器。
 * 覆盖问题、多轮历史、工具响应、工具错误与重试载荷，确保只允许指定模型与业务工具，
 * 并在发现任何敏感标记/凭据/原始日志时阻断外发。
 */
@Component
public class AiEgressGuard {

    public record EgressDecision(boolean allowed, String reasonCode, String safeMessage) {
        public static EgressDecision ok() {
            return new EgressDecision(true, null, null);
        }

        public static EgressDecision block(String reasonCode, String safeMessage) {
            return new EgressDecision(false, reasonCode, safeMessage);
        }
    }

    public record OutboundPayload(
            String requestId,
            String modelName,
            String question,
            List<String> history,
            List<String> requestedTools,
            Object toolOutputOrError,
            boolean retry
    ) {}

    private final AiProperties properties;
    private final AiInputScreener screener;
    private final AtomicLong blockedCount = new AtomicLong(0);
    private final AtomicLong passedCount = new AtomicLong(0);

    public AiEgressGuard(AiProperties properties, AiInputScreener screener) {
        this.properties = properties;
        this.screener = screener;
    }

    public EgressDecision inspectOutbound(OutboundPayload payload) {
        if (payload == null) {
            blockedCount.incrementAndGet();
            return EgressDecision.block("EMPTY_PAYLOAD", "请求内容为空");
        }
        String allowedModel = properties.getAllowedModel();
        if (allowedModel == null || allowedModel.isBlank()
                || payload.modelName() == null
                || !allowedModel.trim().equals(payload.modelName().trim())) {
            blockedCount.incrementAndGet();
            return EgressDecision.block("DISALLOWED_MODEL", "未授权的模型配置");
        }

        Set<String> allowedTools = properties.allowedToolSet();
        if (payload.requestedTools() != null) {
            for (String tool : payload.requestedTools()) {
                if (!allowedTools.contains(tool)) {
                    blockedCount.incrementAndGet();
                    return EgressDecision.block("DISALLOWED_TOOL", "未授权的业务工具");
                }
            }
        }

        AiInputScreener.ScreeningResult qCheck = screener.screenText(payload.question());
        if (!qCheck.allowed()) {
            blockedCount.incrementAndGet();
            return EgressDecision.block("EGRESS_" + qCheck.reasonCode(), AiInputScreener.SAFE_GUIDANCE);
        }

        if (payload.history() != null) {
            for (String turn : payload.history()) {
                AiInputScreener.ScreeningResult hCheck = screener.screenText(turn);
                if (!hCheck.allowed()) {
                    blockedCount.incrementAndGet();
                    return EgressDecision.block("EGRESS_HISTORY_" + hCheck.reasonCode(), AiInputScreener.SAFE_GUIDANCE);
                }
            }
        }

        if (payload.toolOutputOrError() != null) {
            AiInputScreener.ScreeningResult tCheck = screener.screenStructuredValue(payload.toolOutputOrError());
            if (!tCheck.allowed()) {
                blockedCount.incrementAndGet();
                return EgressDecision.block("EGRESS_TOOL_" + tCheck.reasonCode(), "工具返回包含受限信息，已阻断外发");
            }
        }

        passedCount.incrementAndGet();
        return EgressDecision.ok();
    }

    public Map<String, Object> sanitizeToolError(String errorCode) {
        String safeCode = (errorCode == null || errorCode.isBlank()) ? "TOOL_ERROR" : errorCode.replaceAll("[^A-Za-z0-9_.-]", "");
        return Map.of(
                "ok", false,
                "errorCode", safeCode,
                "message", "业务工具调用失败或被安全策略拒绝"
        );
    }

    public long getBlockedCount() {
        return blockedCount.get();
    }

    public long getPassedCount() {
        return passedCount.get();
    }
}
