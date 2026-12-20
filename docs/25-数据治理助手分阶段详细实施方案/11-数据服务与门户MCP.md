# 11 · 数据服务与门户MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[07](07-数据源与文件管理MCP.md)、[10](10-数据质量管理MCP.md)

完成资源、接口、产品、订阅、统计与交付全路径。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/service/DataServiceController.java](../../backend-core/src/main/java/com/datacollect/service/DataServiceController.java)
- [backend-core/src/main/java/com/datacollect/service/DataServiceHubService.java](../../backend-core/src/main/java/com/datacollect/service/DataServiceHubService.java)
- [backend-core/src/main/java/com/datacollect/ai/AiCatalogService.java](../../backend-core/src/main/java/com/datacollect/ai/AiCatalogService.java)
- [frontend-web/src/views/DataServiceDevView.vue](../../frontend-web/src/views/DataServiceDevView.vue)
- [frontend-web/src/views/DataPortalView.vue](../../frontend-web/src/views/DataPortalView.vue)

**拟新增或交付**　DataServiceTools、PortalTools、DeliveryReceiptMapper。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P11-01**　扫描并登记资源与字段，受控调试接口，记录版本、发布、下线和回滚结果。应用管理输出删除凭据。
- [ ] **P11-02**　按发布与产品策略筛选可见项。订阅审核沿用原业务，指标、维度和筛选走受控单产品聚合，小组抑制不外泄。
- [ ] **P11-03**　导出区分同步文件和异步作业。推送按 jobId 和批次核对水位，防止重复投递。展示指标单位、去重口径与时间范围。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M126|service_list_resources|列出数据资源|DataServiceHubService.listResources|
|M127|service_create_resource|注册资源|DataServiceHubService.createResource|
|M128|service_update_resource|更新资源|DataServiceHubService.updateResource|
|M129|service_delete_resource|删除资源|DataServiceHubService.deleteResource|
|M130|service_preview_resource|预览资源|DataServiceHubService.previewResource|
|M131|service_profile_resource|分析资源画像|DataServiceHubService.profileResource|
|M132|service_scan_datasource|扫描数据源|AssetCatalogLineageService.scanDatasource|
|M133|service_list_resource_columns|列出资源字段|AssetCatalogLineageService.listResourceColumns|
|M134|service_save_resource_columns|保存资源字段|AssetCatalogLineageService.saveResourceColumns|
|M136|service_list_apis|列出接口|DataServiceHubService.listServices|
|M137|service_create_api|创建接口|DataServiceHubService.createService|
|M138|service_update_api|更新接口|DataServiceHubService.updateService|
|M139|service_delete_api|删除接口|DataServiceHubService.deleteService|
|M140|service_publish_api|发布接口|DataServiceHubService.publishService|
|M141|service_offline_api|下线接口|DataServiceHubService.changeServiceStatus|
|M142|service_deprecate_api|废止接口|DataServiceHubService.changeServiceStatus|
|M143|service_list_api_versions|列出接口版本|DataServiceHubService.listServiceVersions|
|M144|service_rollback_api_version|回滚接口版本|DataServiceHubService.rollbackServiceVersion|
|M145|service_debug_api|调试接口|OpenApiGatewayService.debugInvoke|
|M146|service_api_open_api_doc|获取接口规范|DataServiceHubService.getServiceOpenApiDoc|
|M147|service_clear_api_cache|清理接口缓存|OpenApiGatewayService.clearServiceCache|
|M148|service_upload_doc|上传接口文档|FileResourceService.upload, DataServiceHubService.updateServiceDoc|
|M149|service_monitor|查询服务监控|DataServiceHubService.apiMonitorStats|
|M150|service_monitor_overview|查询监控总览|ServiceMonitorAlertService.getMonitorOverview|
|M151|service_search_call_logs|检索调用记录|ServiceMonitorAlertService.searchCallLogs|
|M152|service_export_call_logs|导出调用记录|ServiceMonitorAlertService.exportCallLogsCsv|
|M153|service_list_alert_rules|列出告警规则|ServiceMonitorAlertService.listAlertRules|
|M154|service_create_alert_rule|创建告警规则|ServiceMonitorAlertService.createAlertRule|
|M155|service_delete_alert_rule|删除告警规则|ServiceMonitorAlertService.deleteAlertRule|
|M156|service_list_apps|列出应用|DataServiceAppService.listApps|
|M157|service_create_app|创建应用|DataServiceAppService.createApp|
|M158|service_update_app|修改应用|DataServiceAppService.updateApp|
|M159|service_delete_app|删除应用|DataServiceAppService.deleteApp|
|M160|portal_list_tags|列出标签|DataServiceHubService.listTags|
|M161|portal_create_tag|创建标签|DataServiceHubService.createTag|
|M162|portal_update_tag|更新标签|DataServiceHubService.updateTag|
|M163|portal_delete_tag|删除标签|DataServiceHubService.deleteTag|
|M164|portal_list_products|列出产品|DataServiceHubService.listProducts|
|M165|portal_create_product|创建产品|DataServiceHubService.createProduct|
|M166|portal_update_product|更新产品|DataServiceHubService.updateProduct|
|M167|portal_delete_product|删除产品|DataServiceHubService.deleteProduct|
|M168|portal_product_detail|查看产品详情|DataServiceHubService.getProductDetail|
|M169|portal_toggle_favorite|切换收藏|SubscriptionApprovalService.toggleFavorite|
|M170|portal_my_favorites|查看收藏|SubscriptionApprovalService.listMyFavorites|
|M171|portal_apply_subscription|申请订阅|SubscriptionApprovalService.applySubscription|
|M172|portal_my_subscriptions|查询本人订阅|SubscriptionApprovalService.listMySubscriptions|
|M173|portal_list_subscriptions|查询订阅申请|SubscriptionApprovalService.listSubscriptions|
|M174|portal_review_subscription|审核订阅|SubscriptionApprovalService.reviewSubscription|
|M175|portal_download_product|下载产品|DeliveryExportService.exportSync|
|M176|portal_submit_async_export|提交异步导出|DeliveryExportService.submitAsyncExport|
|M177|portal_my_exports|查询本人导出|DeliveryExportService.listMyExports|
|M178|portal_download_export_job|下载导出文件|DeliveryExportService.downloadExportJob|
|M179|portal_push_product|推送产品|DataServiceHubService.triggerProductPush|
|M180|portal_list_push_jobs|查询推送任务|DataPushService.listPushJobs|
|M181|portal_create_push_job|创建推送任务|DataPushService.createPushJob|
|M182|portal_update_push_job|更新推送任务|DataPushService.updatePushJob|
|M183|portal_delete_push_job|删除推送任务|DataPushService.deletePushJob|
|M184|portal_trigger_push_job|执行推送任务|DataPushService.executePushJob|
|M185|portal_list_push_logs|查询推送记录|DataPushService.listPushLogs|
|M212|portal_search|搜索可访问数据产品|AiCatalogService.searchProducts|
|M213|portal_aggregate|在授权产品内聚合|AiCatalogService.aggregateProduct|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P11-T1 | 为测试资源发布 v1，注册产品并经合法订阅下载，核对导出条数。发布 v2 后回滚，复核当前版本。 |
| P11-T2 | 未发布产品、无授权字段、失效下载引用及错误订阅状态均不能读取明细。 |

- [ ] **交接**　DataServiceStage1Test 至 Stage3Test、订阅状态与交付回执。
- [ ] **回退演练**　取消测试推送并下线测试版本，核对存量消费者。

[填写进度与证据](进度记录.md) · [后续阶段](12-运维调度与数据血缘MCP.md)
