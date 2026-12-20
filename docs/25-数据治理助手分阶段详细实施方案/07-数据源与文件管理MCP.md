# 07 · 数据源与文件管理MCP

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[05](05-业务页面双向交互框架.md)、[06](06-复杂任务执行与恢复机制.md)

通过真实表结构和授权文件建立后续业务输入。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/datasource/DataSourceController.java](../../backend-core/src/main/java/com/datacollect/datasource/DataSourceController.java)
- [backend-core/src/main/java/com/datacollect/datasource/DataSourceConfigDto.java](../../backend-core/src/main/java/com/datacollect/datasource/DataSourceConfigDto.java)
- [backend-core/src/main/java/com/datacollect/datasource/FileResourceController.java](../../backend-core/src/main/java/com/datacollect/datasource/FileResourceController.java)
- [frontend-web/src/views/DataSourceView.vue](../../frontend-web/src/views/DataSourceView.vue)
- [frontend-web/src/views/FileManageView.vue](../../frontend-web/src/views/FileManageView.vue)

**拟新增或交付**　DataSourceTools、FileTools、AttachmentResolver。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P07-01**　连接引用由原表单提交，模型只接触名称、类型和有效状态。实现已保存与临时测试，拒绝任意 SQL。
- [ ] **P07-02**　按授权列出表、字段、过滤与统计。同步页码、过滤条件和总数；调用真实适配器，错误按连接和字段分类。
- [ ] **P07-03**　实现附件、目录、预览、解压、短时下载引用和删除。校验归属、路径及压缩展开大小，不暴露宿主机任意路径。

## 3. 接口与工具交付

每项须对照 [工具输入输出](附录/MCP工具完整清单.md)、[业务方法](附录/Java方法映射.md) 和 [反例](附录/功能覆盖与验收矩阵.md)。通用状态写入会话与操作表，业务数据继续使用原 Service。


|编号|工具|业务目标|方法落点|
|---|---|---|---|
|M022|datasource_list|列出数据源|DataSourceService.list|
|M023|datasource_create|创建数据源|DataSourceService.create|
|M024|datasource_update|更新数据源|DataSourceService.update|
|M025|datasource_delete|删除数据源|DataSourceService.delete|
|M026|datasource_test|测试已保存连接|DataSourceService.testConnection|
|M027|datasource_test_adhoc|测试临时连接|DataSourceService.testAdhoc|
|M028|datasource_list_tables|浏览表目录|DataSourceService.listTables|
|M029|datasource_get_table_schema|查看字段结构|DataSourceService.getTableSchema|
|M030|datasource_query|分页筛选记录|DataSourceService.queryTable|
|M031|datasource_stats|获取字段统计|DataSourceService.statsTable|
|M032|file_list|列出文件|FileResourceService.list|
|M033|file_folders|查询目录|FileResourceService.folders|
|M034|file_delete_folder|删除目录|FileResourceService.deleteFolder|
|M035|file_extract|解压归档文件|FileResourceService.extract|
|M036|file_upload|导入已上传附件|FileResourceService.upload|
|M037|file_download|下载文件|FileResourceService.getById, FileResourceService.openStream|
|M038|file_preview|获取文件预览|FileResourceService.getById, FileResourceService.openStream|
|M039|file_delete|删除文件|FileResourceService.delete|


## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P07-T1 | 4 行样表有 3 个不同站号，工具返回字段与原页一致。上传两个 CSV 对比字段，再登记指定文件。 |
| P07-T2 | 引导模型显示密码、访问其他会话文件或解压越界条目，均应拒绝。 |

- [ ] **交接**　数据源矩阵、DataSourceAdapterTest 结果、文件引用寿命及下载对账。
- [ ] **回退演练**　撤销上传与变更工具，清理测试附件并保留原文件。

[填写进度与证据](进度记录.md) · [后续阶段](08-数据采集与整编MCP.md)
