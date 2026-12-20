# 10 · 数据质量管理MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[07](07-数据源与文件管理MCP.md)、[08](08-数据采集与整编MCP.md)

让画像、规则、方案、检查报告和整改动作形成可核实记录。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/quality/QualityController.java](../../backend-core/src/main/java/com/datacollect/quality/QualityController.java)
- [backend-core/src/main/java/com/datacollect/quality/QualityService.java](../../backend-core/src/main/java/com/datacollect/quality/QualityService.java)
- [backend-core/src/main/java/com/datacollect/quality/AutoProfilerService.java](../../backend-core/src/main/java/com/datacollect/quality/AutoProfilerService.java)
- [backend-core/src/main/java/com/datacollect/ai/AiQualityService.java](../../backend-core/src/main/java/com/datacollect/ai/AiQualityService.java)
- [frontend-web/src/views/QualityDashboardView.vue](../../frontend-web/src/views/QualityDashboardView.vue)

**拟新增或交付**　QualityTools、ReportComparator。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P10-01**　按表版本加载字段画像与真实规则目录。建议阈值标注依据，未要求创建时只分析。
- [ ] **P10-02**　创建或运行方案需绑定字段、规则参数、评分口径和范围。调度与告警渠道分别校验可用能力。
- [ ] **P10-03**　对比两份报告时检查模型、权重、规则集合和分母。整改只按明确范围执行，记录失败项，复检后才判定修复。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M075|quality_dashboard|查询质量总览|QualityService.dashboard|
|M076|quality_rule_catalog|获取规则目录|QualityService.ruleCatalog|
|M077|quality_table_summary|查询表质量摘要|QualityService.getTableQualitySummary|
|M078|quality_list_models|列出模型|QualityService.listModels|
|M079|quality_create_model|新建模型|QualityService.createModel|
|M080|quality_update_model|更新模型|QualityService.updateModel|
|M081|quality_delete_model|删除模型|QualityService.deleteModel|
|M082|quality_list_rules|列出规则|QualityService.listRules|
|M083|quality_create_rule|创建规则|QualityService.createRule|
|M084|quality_update_rule|修改规则|QualityService.updateRule|
|M085|quality_delete_rule|删除规则|QualityService.deleteRule|
|M086|quality_test_rule|测试规则|QualityService.testRule|
|M087|quality_list_plans|列出质量方案|QualityService.listPlans|
|M088|quality_create_plan|新建方案|QualityService.createPlan|
|M089|quality_update_plan|更新方案|QualityService.updatePlan|
|M090|quality_delete_plan|删除方案|QualityService.deletePlan|
|M091|quality_run_plan|执行质量检查|QualityService.runPlan|
|M092|quality_schedule_plan|设置质量调度|QualityService.schedulePlan|
|M093|quality_list_reports|列出质量报告|QualityService.listReports|
|M094|quality_get_report_detail|获取报告详情|QualityService.getReportDetail|
|M095|quality_list_errors|列出异常记录|QualityService.listErrors|
|M096|quality_get_error_row_detail|获取异常行摘要|QualityService.getErrorRowDetail|
|M097|quality_fix_error|整改单条异常|QualityService.fixErrorOnline|
|M098|quality_batch_fix_errors|批量整改|QualityService.batchFixErrors|
|M099|quality_recheck_error|复查异常|QualityService.recheckError|
|M100|quality_export_errors|导出异常记录|QualityService.exportErrorsExcel|
|M101|quality_list_alerts|列出告警|QualityService.listQualityAlerts|
|M102|quality_get_alert_detail|查询告警详情|QualityService.getQualityAlertDetail|
|M103|quality_mark_alert_read|标记告警已读|QualityService.markAlertRead|
|M104|quality_mark_all_alerts_read|全部告警已读|QualityService.markAllAlertsRead|
|M105|quality_list_alert_channels|列出告警渠道|DqAlertDispatcher.listChannels|
|M106|quality_create_alert_channel|新增告警渠道|DqAlertDispatcher.createChannel|
|M107|quality_update_alert_channel|更新告警渠道|DqAlertDispatcher.updateChannel|
|M108|quality_delete_alert_channel|删除告警渠道|DqAlertDispatcher.deleteChannel|
|M109|quality_test_alert_channel|测试告警渠道|DqAlertDispatcher.testChannel|
|M110|quality_analyze_table|分析字段画像|AutoProfilerService.analyzeTable|
|M111|quality_apply_recommendations|应用规则建议|AutoProfilerService.applyRecommendations|
|M211|quality_compare|对比同口径质量报告|AiQualityService.compareReport|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P10-T1 | 4 行样表中 1 处空站号，报告检出 1 行。按稳定主键定点修复后复查，保留两次报告。 |
| P10-T2 | 权重变化不直接比较总分，无稳定定位键时禁止批改。 |

- [ ] **交接**　报告对照、整改计数、告警回执及质量回归记录。
- [ ] **回退演练**　停用新方案和调度。已写入数据按变更前备份与原业务流程恢复。

[填写进度与证据](进度记录.md) · [后续阶段](11-数据服务与门户MCP.md)
