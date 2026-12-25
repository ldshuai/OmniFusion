# 第六阶段 · PostGIS 直连、缓冲写回与 GIS-10

[实施方案 §7](../../29-GIS数据处理沙箱分阶段实施方案.md) · [部署与权限](../../../deploy/deerflow/GIS.md) · [集成脚本](../../../deploy/deerflow/gis_runner/tests/verify-delivery.sh) · [测试断言](../../../backend-core/src/test/java/com/datacollect/ai/sandbox/GisPostgresTest.java)

## 测试边界

Linux Docker 临时环境，平台元数据库和空间业务库使用两个独立的 postgis/postgis:17-3.5 容器。实际调用 Core 注册的工具、Runner、AIO、PostGIS 与 MinIO。会话最终答复使用测试事件，未调用外部模型。使用合成点集和运行时生成的临时凭据，结束后回收测试容器和目录。未连接已有业务库。

测试所用 Runner 为 gis-phase3-verify:local，GIS 计算镜像为 gis-phase6-verify:local，在现有 1.0.0 GIS 计算镜像上替换本阶段 gis_job.py。部署时应按部署文档正式构建 1.1.0。Gateway 目录测试使用 local/omni-gateway:73779ef，MCP 传输由离线 schema 替代。

## 核验

| 场景 | 观测 |
| --- | --- |
| 只读探查 | GDAL 打开 sample.sites，SQLAlchemy 核对 3 行、Point、EPSG:3857，报告回执返回行数和 SRID |
| 授权 | 拒绝不支持的类型、停用和越权资源、未选写入目标、只读账号写入声明。混合任务同时生成文件与数据源清单，排队后复查状态和密码轮换 |
| 数据库权限 | 只读角色无法在 analysis 建表，实际尝试失败，未留下目标表 |
| 缓冲写回 | psycopg 在事务中按 25 个投影单位缓冲。独立连接回查 analysis.buffered 有 3 个有效 Polygon，SRID 为 3857，每个平面面积约 1950.9 平方投影单位。仅为合成测试，不代表实地测距精度 |
| 报告交付 | 探查与写回两份 report.json 关联同一会话消息，鉴权下载后核对目标表 |
| 事务中断 | INSERT 后、提交前退出，任务 unknown，独立查询计数为 0 |
| GIS-10 | 提交后、产生回执前退出，任务 unknown。重复提交相同请求并对账后仍为 unknown，独立查询计数为 1。五个任务各准备一次，无自动重放 |
| 凭据检查 | 密码包括空格、引号、反斜杠、URL 保留字符和中文。检查工具返回、模拟 Gateway 请求、任务记录、历史消息、报告与日志中的随机标识。包装器检查报告字段和成果文件名，不承诺识别任意二进制内容或恶意编码 |
| 两种助手 | “PostGIS 空间缓冲分析写回新表”均命中 omni-gis-vector，隔离目录回归未创建 GIS 沙箱 |

GIS-10 的独立查询是测试核验，不将 unknown 自动改成成功。实际发生时先暂停同目标写入，人工核对业务键和目标数据。停用或回退不会撤销已提交的事务。

## 复现

仓库根目录执行。依赖 Linux Docker、Java 17、Maven、GDAL、Python 和上述镜像或对应部署镜像。若镜像名称不同，通过 GIS_RUNNER_IMAGE、GIS_SANDBOX_IMAGE、GIS_TEST_MINIO_IMAGE、TEST_GATEWAY_IMAGE 指向本地构建。

```bash
python3 -m unittest discover -s deploy/deerflow -p test_prepare.py
python3 -m unittest discover -s deploy/deerflow/gis_runner/tests
bash deploy/deerflow/gis_runner/tests/verify-agents.sh
GIS_TEST_POSTGIS=true bash deploy/deerflow/gis_runner/tests/verify-delivery.sh
bash deploy/deerflow/gis_runner/tests/verify-delivery.sh \
  -Dtest='Gis*Test,GovernanceMcpControllerTest,ConversationStreamParserTest,WorkspaceToolAccessTest,DeerFlowSessionClientTest'
```

最后一条执行文件交付与权限回归，独立 PostGIS 用例只在前一条显式启用。会话测试库同时加载 V30 附件表，以匹配当前会话服务的查询。
