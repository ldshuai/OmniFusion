# 12 · 运维调度与数据血缘MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[08](08-数据采集与整编MCP.md)、[11](11-数据服务与门户MCP.md)

通过实例、节点、告警和血缘证据解释故障及影响。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/scheduler/TaskInstanceController.java](../../backend-core/src/main/java/com/datacollect/scheduler/TaskInstanceController.java)
- [backend-core/src/main/java/com/datacollect/ai/OpsDiagnosisService.java](../../backend-core/src/main/java/com/datacollect/ai/OpsDiagnosisService.java)
- [backend-core/src/main/java/com/datacollect/message/MessageController.java](../../backend-core/src/main/java/com/datacollect/message/MessageController.java)
- [backend-core/src/main/java/com/datacollect/service/DataServiceController.java](../../backend-core/src/main/java/com/datacollect/service/DataServiceController.java)
- [frontend-web/src/views/PipelineHubView.vue](../../frontend-web/src/views/PipelineHubView.vue)

**拟新增或交付**　TaskReadService、OpsTools、LineageTools、MessageTools。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P12-01**　将控制器直接 JDBC 查询抽取为应用服务，限制分页与可见列。按业务时区解释昨日与今天，选同任务可比基线。
- [ ] **P12-02**　原始日志只在平台内分类，按稳定节点 ID 提供失败定位。血缘查询说明方向、节点类型和缺失边界。
- [ ] **P12-03**　重跑只响应明确要求，复用原业务分支，保留原失败实例及新实例引用。站内消息已读与重跑独立。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M072|message_list|列出站内消息|MessageService.listByUser, MessageService.unreadCount|
|M073|message_mark_read|标记消息已读|MessageService.markRead|
|M074|message_mark_all_read|标记全部消息已读|MessageService.markRead|
|M123|ops_list_instances|查询任务实例|JdbcTemplate.queryForList|
|M124|ops_node_logs|获取节点日志摘要|JdbcTemplate.queryForList|
|M125|ops_rerun|重跑指定实例|JdbcTemplate.queryForList, EtlPipelineService.executePipeline, SpiderService.runFlow|
|M135|lineage_get|查询数据血缘|AssetCatalogLineageService.buildLineageGraph|
|M209|ops_failure_summary|分组汇总失败任务|OpsDiagnosisService.failureSummary|
|M210|ops_diagnose|诊断实例失败位置|OpsDiagnosisService.diagnoseInstance|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P12-T1 | 构造同任务一次成功一次失败，定位到变化节点并查看下游接口，不要求重跑时实例数不变。 |
| P12-T2 | 历史节点已删除时不定位到同名新节点，缺基线明确说明。 |

- [ ] **交接**　实例时间线、错误类别与上下游关联证据。
- [ ] **回退演练**　关闭新增重跑工具并保留现有实例。

[填写进度与证据](进度记录.md) · [后续阶段](13-BI分析与自动化MCP.md)
