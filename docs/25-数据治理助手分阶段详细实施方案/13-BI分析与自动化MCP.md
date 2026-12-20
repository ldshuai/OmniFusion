# 13 · BI分析与自动化MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[01](01-项目基线与废弃模块清理.md)、[11](11-数据服务与门户MCP.md)、[12](12-运维调度与数据血缘MCP.md)

在清理完成的普通数据源和工作空间上提供 BI 与自动化能力。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/bi/BiController.java](../../backend-core/src/main/java/com/datacollect/bi/BiController.java)
- [backend-core/src/main/java/com/datacollect/bi/BiService.java](../../backend-core/src/main/java/com/datacollect/bi/BiService.java)
- [backend-core/src/main/java/com/datacollect/automate/AutomateController.java](../../backend-core/src/main/java/com/datacollect/automate/AutomateController.java)
- [backend-core/src/main/java/com/datacollect/automate/AutomateService.java](../../backend-core/src/main/java/com/datacollect/automate/AutomateService.java)
- [frontend-web/src/views/BiDashboardView.vue](../../frontend-web/src/views/BiDashboardView.vue)
- [frontend-web/src/views/AutomateView.vue](../../frontend-web/src/views/AutomateView.vue)

**拟新增或交付**　BiTools、AutomationTools、WorkspaceResolver。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P13-01**　按资源引用建立数据集，校验字段、聚合、分页及图表组件。看板操作绑定实际数据集与可见字段。
- [ ] **P13-02**　迁移后按 workspaceId 查规则与日志。模拟与正式执行使用不同操作类型，模拟不能触发生产动作。
- [ ] **P13-03**　建立自动化触发去重及循环保护。插件没有可用工作空间时隐藏对应工具并报告依赖。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M001|automation_list_rules|列出自动化规则|AutomateService.listRules|
|M002|automation_save_rule|保存自动化规则|AutomateService.saveRule|
|M003|automation_toggle_rule|切换规则启用状态|AutomateService.toggleRule|
|M004|automation_delete_rule|删除自动化规则|AutomateService.deleteRule|
|M005|automation_run_scheduled|触发定时规则|AutomateService.runScheduledRule|
|M006|automation_simulate|模拟规则事件|AutomateService.simulateRule|
|M007|automation_list_logs|查询自动化日志|AutomateService.listRunLogs|
|M008|bi_list_folders|列出数据集文件夹|BiService.listFolders|
|M009|bi_create_folder|新建文件夹|BiService.createFolder|
|M010|bi_delete_folder|删除文件夹|BiService.deleteFolder|
|M011|bi_list_datasets|列出数据集|BiService.listDatasets|
|M012|bi_save_dataset|保存数据集|BiService.saveDataset|
|M013|bi_rename_dataset|重命名数据集|BiService.renameDataset|
|M014|bi_move_dataset|移动数据集|BiService.moveDataset|
|M015|bi_copy_dataset|复制数据集|BiService.copyDataset|
|M016|bi_delete_dataset|删除数据集|BiService.deleteDataset|
|M017|bi_preview_dataset|预览数据集|BiService.previewDataset|
|M018|bi_query_widget|查询图表组件|BiService.queryWidgetData|
|M019|bi_list_dashboards|列出看板|BiService.listDashboards|
|M020|bi_save_dashboard|保存看板|BiService.saveDashboard|
|M021|bi_delete_dashboard|删除看板|BiService.deleteDashboard|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P13-T1 | 将同一授权产品按地区计数，核对图表与表格；规则模拟后执行一次，核对日志与副作用。 |
| P13-T2 | 重复事件、无权工作空间和已删除字段均须明确失败，不能无限触发。 |

- [ ] **交接**　看板数据对账及自动化模拟、执行、停用记录。
- [ ] **回退演练**　停用新触发器，恢复已验证的数据集快照。

[填写进度与证据](进度记录.md) · [后续阶段](14-Skills与跨业务智能协作.md)
