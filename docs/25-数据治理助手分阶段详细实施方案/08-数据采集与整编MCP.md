# 08 · 数据采集与整编MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[07](07-数据源与文件管理MCP.md)

打通离线整编、实时任务和爬虫的创建、运行与页面定位。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/etl/EtlController.java](../../backend-core/src/main/java/com/datacollect/etl/EtlController.java)
- [backend-core/src/main/java/com/datacollect/etl/DagModels.java](../../backend-core/src/main/java/com/datacollect/etl/DagModels.java)
- [backend-core/src/main/java/com/datacollect/etl/DagValidator.java](../../backend-core/src/main/java/com/datacollect/etl/DagValidator.java)
- [backend-core/src/main/java/com/datacollect/etl/OperatorRegistry.java](../../backend-core/src/main/java/com/datacollect/etl/OperatorRegistry.java)
- [backend-core/src/main/java/com/datacollect/realtime/RealtimeController.java](../../backend-core/src/main/java/com/datacollect/realtime/RealtimeController.java)
- [backend-core/src/main/java/com/datacollect/spider/SpiderController.java](../../backend-core/src/main/java/com/datacollect/spider/SpiderController.java)
- [frontend-web/src/views/PipelineCanvasView.vue](../../frontend-web/src/views/PipelineCanvasView.vue)

**拟新增或交付**　EtlTools、RealtimeTools、SpiderTools、GraphPatchService。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P08-01**　从真实目录取参数、引擎和预览支持，按节点与端口建副本，先校验缺字段、循环、引擎不匹配及不支持组合。
- [ ] **P08-02**　预览调用原预览入口并核对目标行数未变。更新时先由 etl_get_pipeline 读取 expectedVersion，etl_update_pipeline 原样带回，版本不符返回 stale 后重读。创建保存后取真实 ID；仅明确执行时启动，关联实例与节点日志。
- [ ] **P08-03**　实时路径单独验证模拟、启动、停止和消费位点。爬虫只访问授权测试站点，区分调试、运行与调度。
- [ ] **P08-04**　使用原画布定位失败节点。画布变化后重读受影响节点，禁止把旧预览当成本次运行结果。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M040|etl_list_operators|列出整编算子|OperatorRegistry.listGrouped|
|M041|etl_validate_pipeline|校验离线画布|DagValidator.validate|
|M042|etl_preview_pipeline|预览整编数据|DagValidator.plan, DuckDbEtlEngine.execute|
|M043|etl_list_pipelines|列出整编流程|EtlPipelineService.list|
|M044|etl_get_pipeline|查询流程定义|EtlPipelineService.getById|
|M045|etl_create_pipeline|创建整编流程|EtlPipelineService.create|
|M046|etl_update_pipeline|更新整编流程|EtlPipelineService.update|
|M047|etl_delete_pipeline|删除整编流程|EtlPipelineService.delete|
|M048|etl_run_pipeline|执行整编流程|EtlPipelineService.executePipeline|
|M049|etl_schedule_pipeline|配置离线调度|EtlPipelineService.updateSchedule|
|M112|realtime_list_operators|列出实时算子|RealtimeOperatorRegistry.listGrouped|
|M113|realtime_validate|校验实时画布|RealtimeJobManager.validate|
|M114|realtime_preview|预览实时处理|RealtimeJobManager.previewDag|
|M115|realtime_list|列出实时任务|RealtimeJobManager.list|
|M116|realtime_get|查询实时任务|RealtimeJobManager.getById|
|M117|realtime_create|创建实时任务|RealtimeJobManager.create|
|M118|realtime_update|更新实时任务|RealtimeJobManager.update|
|M119|realtime_delete|删除实时任务|RealtimeJobManager.delete|
|M120|realtime_start|启动实时任务|RealtimeJobManager.startJob|
|M121|realtime_stop|停止实时任务|RealtimeJobManager.stopJob|
|M122|realtime_simulate|模拟实时输入|RealtimeJobManager.simulateMessage|
|M186|spider_list|列出采集流程|SpiderService.list|
|M187|spider_get|获取采集定义|SpiderService.getById|
|M188|spider_create|新建爬虫|SpiderService.create|
|M189|spider_update|更新爬虫|SpiderService.update|
|M190|spider_delete|删除爬虫|SpiderService.delete|
|M191|spider_debug|调试采集|SpiderService.debugFlow|
|M192|spider_run|启动采集|SpiderService.runFlow|
|M193|spider_schedule|配置采集调度|SpiderService.updateSchedule|
|M206|etl_get_operator_schema|获取单算子参数与端口|OperatorRegistry.listGrouped|
|M207|etl_apply_patch|在副本上变更节点和边|GraphPatchService.apply|
|M208|etl_new_dag|构建空画布或导入节点列表|GraphPatchService.create|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P08-T1 | 在隔离库准备 4 行、其中 2 行完全相同，按明确字段去重，预览得到 3 行，创建后未执行，运行后目标为 3 行。 |
| P08-T2 | 无效端口、脚本正文、未授权地址、缺目标表与并行重复运行各验证一次。 |

- [ ] **交接**　DuckDbEtlEngineTest、RealtimeRoutingTest、实例日志和目标表行数。
- [ ] **回退演练**　暂停新任务与调度，核对已有实例状态，按测试标记回收产物。

[填写进度与证据](进度记录.md) · [后续阶段](09-数据填报MCP.md)
