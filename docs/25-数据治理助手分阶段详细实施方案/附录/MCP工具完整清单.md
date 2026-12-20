# 治理 MCP 工具契约

[实施导航](../README.md) · [接口契约](前后端接口契约.md) · [验收矩阵](功能覆盖与验收矩阵.md) · [结构化定义](mcp-tools.json) · [Java 落点](Java方法映射.md)

这是设计注册表。193 项由既有控制器反查，25 项是新增 MCP 封装，含复用已有分析服务的操作。上线目录只发布已通过测试的子集，禁止根据方法名自动暴露全部接口。M 编号在本版内固定。工具名是逻辑名，客户端可能附加安装前缀，Java 注册时不重复添加。

## 如何读表

- 参数中 s 为非空字符串，i 为整数，b 为布尔，ids 为 ID 数组，arr 为对象数组，obj 为受限对象。问号表示可选。实际 JSON Schema、权限键、目标页面、验收条件逐项见同目录 JSON。注册时只提取协议字段，meta 留在平台。权限键为拟新增的操作标识，必须映射到真实业务权限，未映射不发布。
- read 返回受控摘要或分页项。write 返回资源引用和写入回执。execute 可先返回 accepted 及实例引用。page 返回页面应答。draft 只产生临时引用。file 返回用户界面专用短时下载引用。表内 Java 返回类型是裁剪前来源，禁止透传 Result、完整行、密钥、原始异常或二进制。
- payloadRef 由 draft_describe 获取指定工具的字段定义，按定义调用 draft_prepare 暂存。Java 对请求体 DTO 做 Bean Validation，对 Map 类按各工具单独定义必填、枚举及字段白名单。来源见方法映射。未给出白名单的工具不注册。引用绑定登录人、对话、目标工具、对象版本和到期时间，严禁跨工具使用。密码、Webhook、连接串等只能从受控表单注入。fileRef 同样绑定授权上传记录。
- dagRef 指向校验用图副本。节点具有 id、operatorKey、label、position、params；边具有 id、source、target、sourcePort、targetPort。changes 每项为 op、id、value，op 仅允许 addNode、updateNode、removeNode、addEdge、removeEdge。应用到副本后再校验，不将模型文本作为脚本。steps 由 stepId、goal、dependsOn 和可选 tool 组成，拒绝环路和不存在的依赖。
- 主体、凭据、运行绑定、请求号、操作编号和实际版本来自受信服务，不能由模型指定。原接口参数里的 AuthPrincipal、HttpServletRequest 等只用于源码定位。自动化迁移后使用 workspaceId。所有工具遵循[统一错误和回执约定](前后端接口契约.md)。


|编号|阶段|名称|业务语义|类型|输入|结果来源|技能|页面|
|---|---|---|---|---|---|---|---|---|
|M001|13|`automation_list_rules`|列出自动化规则|read|workspaceId:i|`Result<List<Map<String, Object>>>`|omni-automation|Automate|
|M002|13|`automation_save_rule`|保存自动化规则|write|workspaceId:i payloadRef:s|`Result<Map<String, Long>>`|omni-automation|Automate|
|M003|13|`automation_toggle_rule`|切换规则启用状态|write|id:i payloadRef:s|`Result<Void>`|omni-automation|Automate|
|M004|13|`automation_delete_rule`|删除自动化规则|write|id:i|`Result<Void>`|omni-automation|Automate|
|M005|13|`automation_run_scheduled`|触发定时规则|execute|id:i|`Result<Map<String, Object>>`|omni-automation|Automate|
|M006|13|`automation_simulate`|模拟规则事件|execute|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-automation|Automate|
|M007|13|`automation_list_logs`|查询自动化日志|read|workspaceId:i ruleId:i?|`Result<List<Map<String, Object>>>`|omni-automation|Automate|
|M008|13|`bi_list_folders`|列出数据集文件夹|read|∅|`Result<List<Map<String, Object>>>`|omni-bi|BiDashboard|
|M009|13|`bi_create_folder`|新建文件夹|write|payloadRef:s|`Result<Map<String, Long>>`|omni-bi|BiDashboard|
|M010|13|`bi_delete_folder`|删除文件夹|write|id:i|`Result<Void>`|omni-bi|BiDashboard|
|M011|13|`bi_list_datasets`|列出数据集|read|folderId:i?|`Result<List<Map<String, Object>>>`|omni-bi|BiDashboard|
|M012|13|`bi_save_dataset`|保存数据集|write|payloadRef:s|`Result<Map<String, Long>>`|omni-bi|BiDashboard|
|M013|13|`bi_rename_dataset`|重命名数据集|write|id:i payloadRef:s|`Result<Void>`|omni-bi|BiDashboard|
|M014|13|`bi_move_dataset`|移动数据集|write|id:i payloadRef:s|`Result<Void>`|omni-bi|BiDashboard|
|M015|13|`bi_copy_dataset`|复制数据集|write|id:i|`Result<Map<String, Long>>`|omni-bi|BiDashboard|
|M016|13|`bi_delete_dataset`|删除数据集|write|id:i|`Result<Void>`|omni-bi|BiDashboard|
|M017|13|`bi_preview_dataset`|预览数据集|read|id:i limit:i?|`Result<Map<String, Object>>`|omni-bi|BiDashboard|
|M018|13|`bi_query_widget`|查询图表组件|read|payloadRef:s|`Result<Map<String, Object>>`|omni-bi|BiDashboard|
|M019|13|`bi_list_dashboards`|列出看板|read|∅|`Result<List<Map<String, Object>>>`|omni-bi|BiDashboard|
|M020|13|`bi_save_dashboard`|保存看板|write|payloadRef:s|`Result<Map<String, Long>>`|omni-bi|BiDashboard|
|M021|13|`bi_delete_dashboard`|删除看板|write|id:i|`Result<Void>`|omni-bi|BiDashboard|
|M022|07|`datasource_list`|列出数据源|read|category:s?|`Result<List<Map<String, Object>>>`|omni-source|DataSource|
|M023|07|`datasource_create`|创建数据源|write|payloadRef:s|`Result<Map<String, Long>>`|omni-source|DataSource|
|M024|07|`datasource_update`|更新数据源|write|id:i payloadRef:s|`Result<Void>`|omni-source|DataSource|
|M025|07|`datasource_delete`|删除数据源|write|id:i|`Result<Void>`|omni-source|DataSource|
|M026|07|`datasource_test`|测试已保存连接|read|id:i|`Result<Map<String, Object>>`|omni-source|DataSource|
|M027|07|`datasource_test_adhoc`|测试临时连接|read|payloadRef:s|`Result<Map<String, Object>>`|omni-source|DataSource|
|M028|07|`datasource_list_tables`|浏览表目录|read|id:i|`Result<List<String>>`|omni-source|DataSource|
|M029|07|`datasource_get_table_schema`|查看字段结构|read|id:i tableName:s|`Result<List<Map<String, Object>>>`|omni-source|DataSource|
|M030|07|`datasource_query`|分页筛选记录|read|id:i tableName:s filterColumn:s? filterOp:s? filterValue:s? page:i? size:i?|`Result<PageResult<Map<String, Object>>>`|omni-source|DataSource|
|M031|07|`datasource_stats`|获取字段统计|read|id:i tableName:s|`Result<Map<String, Object>>`|omni-source|DataSource|
|M032|07|`file_list`|列出文件|read|fileType:s? keyword:s? folderPath:s?|`Result<List<Map<String, Object>>>`|omni-file|FileManage|
|M033|07|`file_folders`|查询目录|read|folderPath:s?|`Result<List<String>>`|omni-file|FileManage|
|M034|07|`file_delete_folder`|删除目录|write|folderPath:s|`Result<Void>`|omni-file|FileManage|
|M035|07|`file_extract`|解压归档文件|write|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-file|FileManage|
|M036|07|`file_upload`|导入已上传附件|write|fileRef:s folderPath:s?|`Result<Map<String, Object>>`|omni-file|FileManage|
|M037|07|`file_download`|下载文件|file|id:i|`ResponseEntity<InputStreamResource>`|omni-file|FileManage|
|M038|07|`file_preview`|获取文件预览|read|id:i|`ResponseEntity<InputStreamResource>`|omni-file|FileManage|
|M039|07|`file_delete`|删除文件|write|id:i|`Result<Void>`|omni-file|FileManage|
|M040|08|`etl_list_operators`|列出整编算子|read|∅|`Result<List<Map<String, Object>>>`|omni-etl|PipelineCanvas|
|M041|08|`etl_validate_pipeline`|校验离线画布|read|dagRef:s|`Result<ValidationResult>`|omni-etl|PipelineCanvas|
|M042|08|`etl_preview_pipeline`|预览整编数据|read|dagRef:s limit:i?|`Result<RunResult>`|omni-etl|PipelineCanvas|
|M043|08|`etl_list_pipelines`|列出整编流程|read|∅|`Result<List<Map<String, Object>>>`|omni-etl|PipelineHub|
|M044|08|`etl_get_pipeline`|查询流程定义|read|id:i|`Result<Map<String, Object>>`|omni-etl|PipelineCanvas|
|M045|08|`etl_create_pipeline`|创建整编流程|write|name:s description:s? dagRef:s engineMode:s?|`Result<Map<String, Long>>`|omni-etl|PipelineCanvas|
|M046|08|`etl_update_pipeline`|更新整编流程|write|id:i expectedVersion:s name:s description:s? dagRef:s engineMode:s?|`Result<Void>`|omni-etl|PipelineCanvas|
|M047|08|`etl_delete_pipeline`|删除整编流程|write|id:i|`Result<Void>`|omni-etl|PipelineHub|
|M048|08|`etl_run_pipeline`|执行整编流程|execute|id:i|`Result<RunResult>`|omni-etl|PipelineCanvas|
|M049|08|`etl_schedule_pipeline`|配置离线调度|write|id:i scheduleType:s scheduleExpr:s? enabled:b|`Result<Void>`|omni-etl|PipelineHub|
|M050|09|`form_list_templates`|列出模板|read|∅|`Result<List<Map<String, Object>>>`|omni-form|FormWorkbench|
|M051|09|`form_get_template`|查看模板|read|id:i|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M052|09|`form_create_template`|创建模板|write|payloadRef:s|`Result<Map<String, Long>>`|omni-form|FormWorkbench|
|M053|09|`form_update_template`|更新模板|write|id:i payloadRef:s|`Result<Void>`|omni-form|FormWorkbench|
|M054|09|`form_from_datasource`|从数据源生成模板|write|payloadRef:s|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M055|09|`form_export_excel`|导出Excel模板|file|id:i|`ResponseEntity<byte[]>`|omni-form|FormWorkbench|
|M056|09|`form_export_html`|导出HTML模板|file|id:i|`ResponseEntity<byte[]>`|omni-form|FormWorkbench|
|M057|09|`form_list_tasks`|列出填报任务|read|∅|`Result<List<Map<String, Object>>>`|omni-form|FormWorkbench|
|M058|09|`form_create_task`|创建填报任务|write|payloadRef:s|`Result<Map<String, Long>>`|omni-form|FormWorkbench|
|M059|09|`form_archive_task`|归档任务|write|id:i|`Result<Void>`|omni-form|FormWorkbench|
|M060|09|`form_reopen_task`|重新开放任务|write|id:i|`Result<Void>`|omni-form|FormWorkbench|
|M061|09|`form_submit`|提交填报记录|write|payloadRef:s|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M062|09|`form_submit_batch`|批量提交填报|write|payloadRef:s|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M063|09|`form_list_submissions`|列出提交记录|read|taskId:i? auditStatus:s?|`Result<List<Map<String, Object>>>`|omni-form|FormWorkbench|
|M064|09|`form_get_submission`|查看提交详情|read|id:i|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M065|09|`form_audit`|审核填报|write|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M066|09|`form_import_progress`|查询导入进度|read|id:i|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M067|09|`form_import_file`|导入填报文件|execute|templateId:i taskId:i? importMode:s? fileRef:s|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M068|09|`form_import_jobs`|列出导入作业|read|taskId:i?|`Result<List<Map<String, Object>>>`|omni-form|FormWorkbench|
|M069|09|`form_import_errors`|查询导入错误|read|id:i keyword:s?|`Result<List<Map<String, Object>>>`|omni-form|FormWorkbench|
|M070|09|`form_export_errors`|导出错误记录|file|id:i|`ResponseEntity<byte[]>`|omni-form|FormWorkbench|
|M071|09|`form_stats`|统计填报结果|read|granularity:s?|`Result<Map<String, Object>>`|omni-form|FormWorkbench|
|M072|12|`message_list`|列出站内消息|read|category:s?|`Result<Map<String, Object>>`|omni-ops|PipelineHub|
|M073|12|`message_mark_read`|标记消息已读|write|id:i|`Result<Void>`|omni-ops|PipelineHub|
|M074|12|`message_mark_all_read`|标记全部消息已读|write|∅|`Result<Void>`|omni-ops|PipelineHub|
|M075|10|`quality_dashboard`|查询质量总览|read|days:i?|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M076|10|`quality_rule_catalog`|获取规则目录|read|∅|`Result<List<DqRuleCatalog.RuleTypeMeta>>`|omni-quality|QualityDashboard|
|M077|10|`quality_table_summary`|查询表质量摘要|read|datasourceId:i tableName:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M078|10|`quality_list_models`|列出模型|read|∅|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M079|10|`quality_create_model`|新建模型|write|payloadRef:s|`Result<Map<String, Long>>`|omni-quality|QualityDashboard|
|M080|10|`quality_update_model`|更新模型|write|id:i payloadRef:s|`Result<Void>`|omni-quality|QualityDashboard|
|M081|10|`quality_delete_model`|删除模型|write|id:i|`Result<Void>`|omni-quality|QualityDashboard|
|M082|10|`quality_list_rules`|列出规则|read|∅|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M083|10|`quality_create_rule`|创建规则|write|payloadRef:s|`Result<Map<String, Long>>`|omni-quality|QualityDashboard|
|M084|10|`quality_update_rule`|修改规则|write|id:i payloadRef:s|`Result<Void>`|omni-quality|QualityDashboard|
|M085|10|`quality_delete_rule`|删除规则|write|id:i|`Result<Void>`|omni-quality|QualityDashboard|
|M086|10|`quality_test_rule`|测试规则|read|payloadRef:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M087|10|`quality_list_plans`|列出质量方案|read|∅|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M088|10|`quality_create_plan`|新建方案|write|payloadRef:s|`Result<Map<String, Long>>`|omni-quality|QualityDashboard|
|M089|10|`quality_update_plan`|更新方案|write|id:i payloadRef:s|`Result<Void>`|omni-quality|QualityDashboard|
|M090|10|`quality_delete_plan`|删除方案|write|id:i|`Result<Void>`|omni-quality|QualityDashboard|
|M091|10|`quality_run_plan`|执行质量检查|execute|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M092|10|`quality_schedule_plan`|设置质量调度|write|id:i scheduleType:s scheduleExpr:s? enabled:b|`Result<Void>`|omni-quality|QualityDashboard|
|M093|10|`quality_list_reports`|列出质量报告|read|planId:i? tableName:s?|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M094|10|`quality_get_report_detail`|获取报告详情|read|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M095|10|`quality_list_errors`|列出异常记录|read|reportId:i? fixStatus:s? tableName:s?|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M096|10|`quality_get_error_row_detail`|获取异常行摘要|read|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M097|10|`quality_fix_error`|整改单条异常|write|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M098|10|`quality_batch_fix_errors`|批量整改|write|payloadRef:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M099|10|`quality_recheck_error`|复查异常|write|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M100|10|`quality_export_errors`|导出异常记录|file|reportId:i?|`ResponseEntity<byte[]>`|omni-quality|QualityDashboard|
|M101|10|`quality_list_alerts`|列出告警|read|status:s?|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M102|10|`quality_get_alert_detail`|查询告警详情|read|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M103|10|`quality_mark_alert_read`|标记告警已读|write|id:i|`Result<Void>`|omni-quality|QualityDashboard|
|M104|10|`quality_mark_all_alerts_read`|全部告警已读|write|∅|`Result<Void>`|omni-quality|QualityDashboard|
|M105|10|`quality_list_alert_channels`|列出告警渠道|read|∅|`Result<List<Map<String, Object>>>`|omni-quality|QualityDashboard|
|M106|10|`quality_create_alert_channel`|新增告警渠道|write|payloadRef:s|`Result<Map<String, Long>>`|omni-quality|QualityDashboard|
|M107|10|`quality_update_alert_channel`|更新告警渠道|write|id:i payloadRef:s|`Result<Void>`|omni-quality|QualityDashboard|
|M108|10|`quality_delete_alert_channel`|删除告警渠道|write|id:i|`Result<Void>`|omni-quality|QualityDashboard|
|M109|10|`quality_test_alert_channel`|测试告警渠道|execute|id:i|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M110|10|`quality_analyze_table`|分析字段画像|read|payloadRef:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M111|10|`quality_apply_recommendations`|应用规则建议|write|payloadRef:s|`Result<Map<String, Object>>`|omni-quality|QualityDashboard|
|M112|08|`realtime_list_operators`|列出实时算子|read|∅|`Result<List<Map<String, Object>>>`|omni-realtime|PipelineCanvas|
|M113|08|`realtime_validate`|校验实时画布|read|dagRef:s|`Result<ValidationResult>`|omni-realtime|PipelineCanvas|
|M114|08|`realtime_preview`|预览实时处理|read|payloadRef:s|`Result<Map<String, Object>>`|omni-realtime|PipelineCanvas|
|M115|08|`realtime_list`|列出实时任务|read|∅|`Result<List<Map<String, Object>>>`|omni-realtime|PipelineHub|
|M116|08|`realtime_get`|查询实时任务|read|id:i|`Result<Map<String, Object>>`|omni-realtime|PipelineCanvas|
|M117|08|`realtime_create`|创建实时任务|write|payloadRef:s|`Result<Map<String, Long>>`|omni-realtime|PipelineCanvas|
|M118|08|`realtime_update`|更新实时任务|write|id:i payloadRef:s|`Result<Void>`|omni-realtime|PipelineCanvas|
|M119|08|`realtime_delete`|删除实时任务|write|id:i|`Result<Void>`|omni-realtime|PipelineHub|
|M120|08|`realtime_start`|启动实时任务|execute|id:i|`Result<Map<String, Object>>`|omni-realtime|PipelineHub|
|M121|08|`realtime_stop`|停止实时任务|write|id:i|`Result<Map<String, Object>>`|omni-realtime|PipelineHub|
|M122|08|`realtime_simulate`|模拟实时输入|execute|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-realtime|PipelineCanvas|
|M123|12|`ops_list_instances`|查询任务实例|read|taskType:s? taskId:i?|`Result<List<Map<String, Object>>>`|omni-ops|PipelineHub|
|M124|12|`ops_node_logs`|获取节点日志摘要|read|id:i|`Result<List<Map<String, Object>>>`|omni-ops|PipelineHub|
|M125|12|`ops_rerun`|重跑指定实例|execute|id:i|`Result<Object>`|omni-ops|PipelineHub|
|M126|11|`service_list_resources`|列出数据资源|read|∅|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M127|11|`service_create_resource`|注册资源|write|payloadRef:s|`Result<Map<String, Long>>`|omni-service|DataServiceDev|
|M128|11|`service_update_resource`|更新资源|write|id:i payloadRef:s|`Result<Void>`|omni-service|DataServiceDev|
|M129|11|`service_delete_resource`|删除资源|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M130|11|`service_preview_resource`|预览资源|read|id:i tableName:s filterColumn:s? filterOp:s? filterValue:s? page:i? size:i?|`Result<PageResult<Map<String, Object>>>`|omni-service|DataServiceDev|
|M131|11|`service_profile_resource`|分析资源画像|read|id:i|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M132|11|`service_scan_datasource`|扫描数据源|execute|payloadRef:s|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M133|11|`service_list_resource_columns`|列出资源字段|read|id:i|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M134|11|`service_save_resource_columns`|保存资源字段|write|id:i payloadRef:s|`Result<Void>`|omni-service|DataServiceDev|
|M135|12|`lineage_get`|查询数据血缘|read|nodeType:s? nodeId:i?|`Result<Map<String, Object>>`|omni-lineage|DataServiceDev|
|M136|11|`service_list_apis`|列出接口|read|∅|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M137|11|`service_create_api`|创建接口|write|payloadRef:s|`Result<Map<String, Long>>`|omni-service|DataServiceDev|
|M138|11|`service_update_api`|更新接口|write|id:i payloadRef:s|`Result<Void>`|omni-service|DataServiceDev|
|M139|11|`service_delete_api`|删除接口|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M140|11|`service_publish_api`|发布接口|write|id:i payloadRef:s?|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M141|11|`service_offline_api`|下线接口|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M142|11|`service_deprecate_api`|废止接口|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M143|11|`service_list_api_versions`|列出接口版本|read|id:i|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M144|11|`service_rollback_api_version`|回滚接口版本|write|id:i versionNo:i|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M145|11|`service_debug_api`|调试接口|execute|id:i payloadRef:s?|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M146|11|`service_api_open_api_doc`|获取接口规范|read|id:i|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M147|11|`service_clear_api_cache`|清理接口缓存|write|id:i|`Result<Map<String, Integer>>`|omni-service|DataServiceDev|
|M148|11|`service_upload_doc`|上传接口文档|write|id:i fileRef:s|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M149|11|`service_monitor`|查询服务监控|read|∅|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M150|11|`service_monitor_overview`|查询监控总览|read|excludeServiceCode:s? hours:i? serviceId:i? appId:i?|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M151|11|`service_search_call_logs`|检索调用记录|read|excludeServiceCode:s? serviceCode:s? statusCode:i? clientIp:s? minLatencyMs:i? hours:i? page:i? pageSize:i?|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M152|11|`service_export_call_logs`|导出调用记录|file|excludeServiceCode:s? serviceCode:s? statusCode:i? clientIp:s? minLatencyMs:i? hours:i?|`ResponseEntity<byte[]>`|omni-service|DataServiceDev|
|M153|11|`service_list_alert_rules`|列出告警规则|read|∅|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M154|11|`service_create_alert_rule`|创建告警规则|write|payloadRef:s|`Result<Map<String, Long>>`|omni-service|DataServiceDev|
|M155|11|`service_delete_alert_rule`|删除告警规则|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M156|11|`service_list_apps`|列出应用|read|∅|`Result<List<Map<String, Object>>>`|omni-service|DataServiceDev|
|M157|11|`service_create_app`|创建应用|write|payloadRef:s|`Result<Map<String, Object>>`|omni-service|DataServiceDev|
|M158|11|`service_update_app`|修改应用|write|id:i payloadRef:s|`Result<Void>`|omni-service|DataServiceDev|
|M159|11|`service_delete_app`|删除应用|write|id:i|`Result<Void>`|omni-service|DataServiceDev|
|M160|11|`portal_list_tags`|列出标签|read|∅|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M161|11|`portal_create_tag`|创建标签|write|payloadRef:s|`Result<Map<String, Long>>`|omni-query|DataPortal|
|M162|11|`portal_update_tag`|更新标签|write|id:i payloadRef:s|`Result<Void>`|omni-query|DataPortal|
|M163|11|`portal_delete_tag`|删除标签|write|id:i|`Result<Void>`|omni-query|DataPortal|
|M164|11|`portal_list_products`|列出产品|read|onlyPublished:b? keyword:s? tagIds:ids?|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M165|11|`portal_create_product`|创建产品|write|payloadRef:s|`Result<Map<String, Long>>`|omni-query|DataPortal|
|M166|11|`portal_update_product`|更新产品|write|id:i payloadRef:s|`Result<Void>`|omni-query|DataPortal|
|M167|11|`portal_delete_product`|删除产品|write|id:i|`Result<Void>`|omni-query|DataPortal|
|M168|11|`portal_product_detail`|查看产品详情|read|id:i|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M169|11|`portal_toggle_favorite`|切换收藏|write|id:i|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M170|11|`portal_my_favorites`|查看收藏|read|∅|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M171|11|`portal_apply_subscription`|申请订阅|write|payloadRef:s|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M172|11|`portal_my_subscriptions`|查询本人订阅|read|∅|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M173|11|`portal_list_subscriptions`|查询订阅申请|read|status:s?|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M174|11|`portal_review_subscription`|审核订阅|write|id:i payloadRef:s|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M175|11|`portal_download_product`|下载产品|file|id:i format:s? filters:obj?|`ResponseEntity<byte[]>`|omni-query|DataPortal|
|M176|11|`portal_submit_async_export`|提交异步导出|execute|id:i payloadRef:s?|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M177|11|`portal_my_exports`|查询本人导出|read|∅|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M178|11|`portal_download_export_job`|下载导出文件|file|jobId:i|`ResponseEntity<byte[]>`|omni-query|DataPortal|
|M179|11|`portal_push_product`|推送产品|execute|id:i|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M180|11|`portal_list_push_jobs`|查询推送任务|read|productId:i?|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M181|11|`portal_create_push_job`|创建推送任务|write|payloadRef:s|`Result<Map<String, Long>>`|omni-query|DataPortal|
|M182|11|`portal_update_push_job`|更新推送任务|write|id:i payloadRef:s|`Result<Void>`|omni-query|DataPortal|
|M183|11|`portal_delete_push_job`|删除推送任务|write|id:i|`Result<Void>`|omni-query|DataPortal|
|M184|11|`portal_trigger_push_job`|执行推送任务|execute|id:i|`Result<Map<String, Object>>`|omni-query|DataPortal|
|M185|11|`portal_list_push_logs`|查询推送记录|read|jobId:i?|`Result<List<Map<String, Object>>>`|omni-query|DataPortal|
|M186|08|`spider_list`|列出采集流程|read|∅|`Result<List<Map<String, Object>>>`|omni-collection|PipelineHub|
|M187|08|`spider_get`|获取采集定义|read|id:i|`Result<Map<String, Object>>`|omni-collection|PipelineCanvas|
|M188|08|`spider_create`|新建爬虫|write|payloadRef:s|`Result<Map<String, Long>>`|omni-collection|PipelineCanvas|
|M189|08|`spider_update`|更新爬虫|write|id:i payloadRef:s|`Result<Void>`|omni-collection|PipelineCanvas|
|M190|08|`spider_delete`|删除爬虫|write|id:i|`Result<Void>`|omni-collection|PipelineHub|
|M191|08|`spider_debug`|调试采集|execute|payloadRef:s|`Result<Map<String, Object>>`|omni-collection|PipelineCanvas|
|M192|08|`spider_run`|启动采集|execute|id:i|`Result<Map<String, Object>>`|omni-collection|PipelineCanvas|
|M193|08|`spider_schedule`|配置采集调度|write|id:i scheduleType:s scheduleExpr:s? enabled:b|`Result<Void>`|omni-collection|PipelineHub|
|M194|05|`ui_get_context`|读取目标页最新摘要|read|pageRef:s?|`PageSnapshot`|omni-page|MainLayout|
|M195|05|`ui_get_selection`|读取选中项|read|pageRef:s|`Selection`|omni-page|MainLayout|
|M196|05|`ui_get_canvas_state`|读取局部节点与连线|read|pageRef:s nodeId:s?|`GraphSlice`|omni-page|MainLayout|
|M197|05|`ui_get_form_state`|读取脱敏表单值|read|pageRef:s|`FieldSet`|omni-page|MainLayout|
|M198|05|`ui_navigate`|按路由键打开对象|page|routeKey:s targetRef:s?|`PageAck`|omni-page|MainLayout|
|M199|05|`ui_open_dialog`|打开已注册面板|page|pageRef:s panel:s|`PageAck`|omni-page|MainLayout|
|M200|05|`ui_highlight`|高亮业务对象|page|pageRef:s targetRef:s|`PageAck`|omni-page|MainLayout|
|M201|05|`ui_focus_node`|定位画布节点|page|pageRef:s nodeId:s|`PageAck`|omni-page|MainLayout|
|M202|05|`ui_apply_draft`|带入未保存草稿|page|pageRef:s draftRef:s revision:i|`PageAck`|omni-page|MainLayout|
|M203|05|`ui_show_result`|展示已授权结果|page|pageRef:s resultRef:s|`PageAck`|omni-page|MainLayout|
|M204|05|`draft_describe`|查询可填写字段及约束|read|tool:s|`FieldSchema`|omni-page|MainLayout|
|M205|05|`draft_prepare`|校验并暂存业务参数|draft|tool:s values:obj targetRef:s?|`PayloadRef`|omni-page|MainLayout|
|M206|08|`etl_get_operator_schema`|获取单算子参数与端口|read|operatorKey:s|`OperatorSpec`|omni-etl|PipelineCanvas|
|M207|08|`etl_apply_patch`|在副本上变更节点和边|draft|dagRef:s changes:arr|`DagRef`|omni-etl|PipelineCanvas|
|M208|08|`etl_new_dag`|构建空画布或导入节点列表|draft|nodes:arr? edges:arr?|`DagRef`|omni-etl|PipelineCanvas|
|M209|12|`ops_failure_summary`|分组汇总失败任务|read|from:s to:s taskType:s?|`FailureSummary`|omni-ops|PipelineHub|
|M210|12|`ops_diagnose`|诊断实例失败位置|read|instanceId:i|`Diagnosis`|omni-ops|PipelineHub|
|M211|10|`quality_compare`|对比同口径质量报告|read|reportId:i baselineId:i?|`ReportDiff`|omni-quality|QualityDashboard|
|M212|11|`portal_search`|搜索可访问数据产品|read|keyword:s tags:ids?|`Products`|omni-query|DataPortal|
|M213|11|`portal_aggregate`|在授权产品内聚合|read|productId:i metric:s groupBy:s? filters:arr?|`Aggregate`|omni-query|DataPortal|
|M214|06|`plan_create`|保存任务目标与依赖步骤|draft|goal:s steps:arr|`Plan`|omni-coordination|AiChat|
|M215|06|`plan_get`|读取计划和进度|read|planId:s|`Plan`|omni-coordination|AiChat|
|M216|06|`plan_update`|调整未执行的步骤|draft|planId:s revision:i steps:arr|`Plan`|omni-coordination|AiChat|
|M217|06|`plan_get_results`|核对任务回执|read|planId:s stepId:s?|`Receipts`|omni-coordination|AiChat|
|M218|06|`plan_cancel`|停止后续步骤|write|planId:s|`Plan`|omni-coordination|AiChat|
