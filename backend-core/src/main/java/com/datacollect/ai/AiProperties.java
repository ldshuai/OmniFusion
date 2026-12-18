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
    private long tokenTtlSeconds = 120;
    private String allowedModel = "omnifusion";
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
}
