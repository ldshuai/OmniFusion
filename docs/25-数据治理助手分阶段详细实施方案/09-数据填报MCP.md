# 09 · 数据填报MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[07](07-数据源与文件管理MCP.md)

连通模板设计、填报、导入及审核。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/form/FormController.java](../../backend-core/src/main/java/com/datacollect/form/FormController.java)
- [backend-core/src/main/java/com/datacollect/form/FormService.java](../../backend-core/src/main/java/com/datacollect/form/FormService.java)
- [frontend-web/src/views/FormWorkbenchView.vue](../../frontend-web/src/views/FormWorkbenchView.vue)

**拟新增或交付**　FormTools、FormPageAdapter。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P09-01**　从目标表生成字段映射，保留必填、类型和枚举限制。用原校验器验证模板后创建任务。
- [ ] **P09-02**　区分单次和批量提交。导入文件持久化 jobId，按进度查询异常行，导出返回短期下载引用。
- [ ] **P09-03**　复用审核人校验和归档状态机，分开记录提交、审核通过和实际入库结果。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M050|form_list_templates|列出模板|FormService.listTemplates|
|M051|form_get_template|查看模板|FormService.getTemplate|
|M052|form_create_template|创建模板|FormService.createTemplate|
|M053|form_update_template|更新模板|FormService.updateTemplate|
|M054|form_from_datasource|从数据源生成模板|FormService.generateSchemaFromDatasource|
|M055|form_export_excel|导出Excel模板|FormService.exportExcel|
|M056|form_export_html|导出HTML模板|FormService.exportHtml|
|M057|form_list_tasks|列出填报任务|FormService.listTasks|
|M058|form_create_task|创建填报任务|FormService.createTask|
|M059|form_archive_task|归档任务|FormService.archiveTask|
|M060|form_reopen_task|重新开放任务|FormService.reopenTask|
|M061|form_submit|提交填报记录|FormService.submit|
|M062|form_submit_batch|批量提交填报|FormService.submitBatch|
|M063|form_list_submissions|列出提交记录|FormService.listSubmissions|
|M064|form_get_submission|查看提交详情|FormService.getSubmissionDetail|
|M065|form_audit|审核填报|FormService.auditSubmission|
|M066|form_import_progress|查询导入进度|FormService.getSubmissionImportProgress|
|M067|form_import_file|导入填报文件|FormService.importDataFile|
|M068|form_import_jobs|列出导入作业|FormService.listImportJobs|
|M069|form_import_errors|查询导入错误|FormService.listImportErrors|
|M070|form_export_errors|导出错误记录|FormService.exportImportErrors|
|M071|form_stats|统计填报结果|FormService.stats|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P09-T1 | 导入 3 行含 1 行非法枚举，核对已接受与拒绝数、错误行号，修正后只补失败行。 |
| P09-T2 | 归档后提交和非审核身份审核均被拒绝，重复提交不得重复入库。 |

- [ ] **交接**　FormSchemaValidatorTest、导入日志及审核前后计数。
- [ ] **回退演练**　恢复原模板版本，停用测试任务。

[填写进度与证据](进度记录.md) · [后续阶段](10-数据质量管理MCP.md)
