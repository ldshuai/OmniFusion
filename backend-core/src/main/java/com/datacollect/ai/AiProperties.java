package com.datacollect.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * OmniFusion AI 助手受限配置（默认关闭，缺少授权时拒绝）。
 */
@Component
@ConfigurationProperties(prefix = "dc.ai")
public class AiProperties {

    private boolean enabled = false;
    private String gatewayUrl = "http://deerflow-gateway:8001";
    private String serviceSecret = "";
    private String discoveryToken = "";
    private String mcpAudience = "omni-governance-mcp";
    private long tokenTtlSeconds = 120;
    private String allowedModel = "omnifusion";
    private List<String> allowedModels = new ArrayList<>(List.of("omnifusion"));
    private String assistantId = "data-governance";
    private String gatewayAuthToken = "";
    private String gatewayAuthHeader = "Authorization";
    private String gatewayInternalToken = "";
    private String gatewayOwnerUserId = "";
    private String mcpEndpointPath = "/mcp/governance";
    private List<String> allowedTools = new ArrayList<>(List.of(
            "etl.catalog", "ops.failureSummary", "ops.instance",
            "quality.compare", "quality.suggest",
            "catalog.search", "catalog.aggregate",
            "etl.propose"
    ));
    private List<String> allowedOperators = new ArrayList<>(List.of(
            "resource_input", "table_input", "csv_input",
            "filter", "clean_filter", "clean_dedup", "clean_drop_col", "clean_add_col", "clean_fill",
            "type_cast", "sort", "agg_group", "agg_count", "agg_sum", "table_output"
    ));
    private int maxConcurrentRuns = 1;
    private int gatewayTimeoutSeconds = 60;
    private long sessionIdleTtlSeconds = 1800;
    private boolean opsEnabled = true;
    private boolean qualityEnabled = true;
    private boolean catalogEnabled = true;
    private boolean etlDraftEnabled = true;
    private boolean sqlAnalystEnabled = false;
    private int sqlQueryTimeoutSeconds = 15;
    private int sqlExportTimeoutSeconds = 60;
    private int sqlDefaultJsonRows = 200;
    private int sqlMaxJsonRows = 1000;
    private int sqlMaxExportRows = 50000;
    private long sqlMaxExportBytes = 52_428_800L;
    private int sqlMaxConcurrentPerUser = 2;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getGatewayUrl() {
        return gatewayUrl;
    }

    public void setGatewayUrl(String gatewayUrl) {
        this.gatewayUrl = gatewayUrl;
    }

    public String getServiceSecret() {
        return serviceSecret;
    }

    public void setServiceSecret(String serviceSecret) {
        this.serviceSecret = serviceSecret;
    }

    public String getDiscoveryToken() {
        return discoveryToken;
    }

    public void setDiscoveryToken(String discoveryToken) {
        this.discoveryToken = discoveryToken;
    }

    public String getMcpAudience() {
        return mcpAudience == null || mcpAudience.isBlank() ? "omni-governance-mcp" : mcpAudience.trim();
    }

    public void setMcpAudience(String mcpAudience) {
        this.mcpAudience = mcpAudience;
    }

    public long getTokenTtlSeconds() {
        return tokenTtlSeconds;
    }

    public void setTokenTtlSeconds(long tokenTtlSeconds) {
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    public String getAllowedModel() {
        return allowedModel;
    }

    public void setAllowedModel(String allowedModel) {
        this.allowedModel = allowedModel;
    }

    public List<String> getAllowedTools() {
        return allowedTools;
    }

    public void setAllowedTools(List<String> allowedTools) {
        this.allowedTools = allowedTools == null ? new ArrayList<>() : new ArrayList<>(allowedTools);
    }

    public Set<String> allowedToolSet() {
        Set<String> set = new LinkedHashSet<>();
        if (allowedTools != null) {
            for (String item : allowedTools) {
                if (item != null && !item.isBlank()) {
                    set.add(item.trim());
                }
            }
        }
        return set;
    }

    public List<String> getAllowedOperators() {
        return allowedOperators;
    }

    public void setAllowedOperators(List<String> allowedOperators) {
        this.allowedOperators = allowedOperators == null ? new ArrayList<>() : new ArrayList<>(allowedOperators);
    }

    public Set<String> allowedOperatorSet() {
        Set<String> set = new LinkedHashSet<>();
        if (allowedOperators != null) {
            for (String item : allowedOperators) {
                if (item != null && !item.isBlank()) {
                    set.add(item.trim());
                }
            }
        }
        return set;
    }

    public int getMaxConcurrentRuns() {
        return Math.max(1, maxConcurrentRuns);
    }

    public void setMaxConcurrentRuns(int maxConcurrentRuns) {
        this.maxConcurrentRuns = maxConcurrentRuns;
    }

    public int getGatewayTimeoutSeconds() {
        return Math.max(5, gatewayTimeoutSeconds);
    }

    public void setGatewayTimeoutSeconds(int gatewayTimeoutSeconds) {
        this.gatewayTimeoutSeconds = gatewayTimeoutSeconds;
    }

    public long getSessionIdleTtlSeconds() {
        return Math.max(30, sessionIdleTtlSeconds);
    }

    public void setSessionIdleTtlSeconds(long sessionIdleTtlSeconds) {
        this.sessionIdleTtlSeconds = sessionIdleTtlSeconds;
    }

    public boolean isOpsEnabled() {
        return opsEnabled;
    }

    public void setOpsEnabled(boolean opsEnabled) {
        this.opsEnabled = opsEnabled;
    }

    public boolean isQualityEnabled() {
        return qualityEnabled;
    }

    public void setQualityEnabled(boolean qualityEnabled) {
        this.qualityEnabled = qualityEnabled;
    }

    public boolean isCatalogEnabled() {
        return catalogEnabled;
    }

    public void setCatalogEnabled(boolean catalogEnabled) {
        this.catalogEnabled = catalogEnabled;
    }

    public boolean isEtlDraftEnabled() {
        return etlDraftEnabled;
    }

    public void setEtlDraftEnabled(boolean etlDraftEnabled) {
        this.etlDraftEnabled = etlDraftEnabled;
    }

    public boolean isSqlAnalystEnabled() {
        return sqlAnalystEnabled;
    }

    public void setSqlAnalystEnabled(boolean sqlAnalystEnabled) {
        this.sqlAnalystEnabled = sqlAnalystEnabled;
    }

    public int getSqlQueryTimeoutSeconds() {
        return Math.max(1, Math.min(300, sqlQueryTimeoutSeconds));
    }

    public void setSqlQueryTimeoutSeconds(int sqlQueryTimeoutSeconds) {
        this.sqlQueryTimeoutSeconds = sqlQueryTimeoutSeconds;
    }

    public int getSqlExportTimeoutSeconds() {
        return Math.max(5, Math.min(600, sqlExportTimeoutSeconds));
    }

    public void setSqlExportTimeoutSeconds(int sqlExportTimeoutSeconds) {
        this.sqlExportTimeoutSeconds = sqlExportTimeoutSeconds;
    }

    public int getSqlDefaultJsonRows() {
        return Math.max(1, Math.min(getSqlMaxJsonRows(), sqlDefaultJsonRows));
    }

    public void setSqlDefaultJsonRows(int sqlDefaultJsonRows) {
        this.sqlDefaultJsonRows = sqlDefaultJsonRows;
    }

    public int getSqlMaxJsonRows() {
        return Math.max(1, Math.min(2000, sqlMaxJsonRows));
    }

    public void setSqlMaxJsonRows(int sqlMaxJsonRows) {
        this.sqlMaxJsonRows = sqlMaxJsonRows;
    }

    public int getSqlMaxExportRows() {
        return Math.max(1, Math.min(200_000, sqlMaxExportRows));
    }

    public void setSqlMaxExportRows(int sqlMaxExportRows) {
        this.sqlMaxExportRows = sqlMaxExportRows;
    }

    public long getSqlMaxExportBytes() {
        return Math.max(1024L, Math.min(200L * 1024 * 1024, sqlMaxExportBytes));
    }

    public void setSqlMaxExportBytes(long sqlMaxExportBytes) {
        this.sqlMaxExportBytes = sqlMaxExportBytes;
    }

    public int getSqlMaxConcurrentPerUser() {
        return Math.max(1, Math.min(16, sqlMaxConcurrentPerUser));
    }

    public void setSqlMaxConcurrentPerUser(int sqlMaxConcurrentPerUser) {
        this.sqlMaxConcurrentPerUser = sqlMaxConcurrentPerUser;
    }

    public List<String> getAllowedModels() {
        if (allowedModels == null || allowedModels.isEmpty()) {
            return List.of(allowedModel);
        }
        return allowedModels;
    }

    public void setAllowedModels(List<String> allowedModels) {
        this.allowedModels = allowedModels == null ? new ArrayList<>() : new ArrayList<>(allowedModels);
    }

    public String getAssistantId() {
        return assistantId == null || assistantId.isBlank() ? "data-governance" : assistantId.trim();
    }

    public void setAssistantId(String assistantId) {
        this.assistantId = assistantId;
    }

    public String getGatewayAuthToken() {
        return gatewayAuthToken;
    }

    public void setGatewayAuthToken(String gatewayAuthToken) {
        this.gatewayAuthToken = gatewayAuthToken;
    }

    public String getGatewayAuthHeader() {
        return gatewayAuthHeader == null || gatewayAuthHeader.isBlank() ? "Authorization" : gatewayAuthHeader.trim();
    }

    public void setGatewayAuthHeader(String gatewayAuthHeader) {
        this.gatewayAuthHeader = gatewayAuthHeader;
    }

    public String getGatewayInternalToken() {
        return gatewayInternalToken;
    }

    public void setGatewayInternalToken(String gatewayInternalToken) {
        this.gatewayInternalToken = gatewayInternalToken;
    }

    public String getGatewayOwnerUserId() {
        return gatewayOwnerUserId;
    }

    public void setGatewayOwnerUserId(String gatewayOwnerUserId) {
        this.gatewayOwnerUserId = gatewayOwnerUserId;
    }

    public String getMcpEndpointPath() {
        return mcpEndpointPath == null || mcpEndpointPath.isBlank() ? "/mcp/governance" : mcpEndpointPath.trim();
    }

    public void setMcpEndpointPath(String mcpEndpointPath) {
        this.mcpEndpointPath = mcpEndpointPath;
    }

    public boolean isModelAllowed(String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        return getAllowedModels().stream().anyMatch(m -> m.equals(modelId.trim()));
    }
}
