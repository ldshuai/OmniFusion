# 第五阶段 · 两种治理助手接入验证

在仓库根目录运行。Gateway 测试使用本机已有的 `local/omni-gateway:73779ef`，可用 TEST_GATEWAY_IMAGE 指定目标版本。交付脚本的镜像、Java 17、Maven 和 GDAL 准备见[第四阶段](phase-4.md)。

```bash
python3 -m unittest discover -s deploy/deerflow -p test_prepare.py
python3 -m unittest discover -s deploy/deerflow/gis_runner/tests
TEST_GATEWAY_IMAGE=local/omni-gateway:73779ef bash deploy/deerflow/gis_runner/tests/verify-agents.sh
bash deploy/deerflow/gis_runner/tests/verify-delivery.sh \
  -Dtest='Gis*Test,GovernanceMcpControllerTest,ConversationStreamParserTest,WorkspaceToolAccessTest,DeerFlowSessionClientTest'
```

## 已验证

- 配置测试 2 项、Runner 测试 15 项通过。模拟缺失种子后重试，保留自定义技能、模型、记忆、提示、禁用项与原初始化标记。其他 Agent 配置字节不变，重复升级文件内容与修改时间不变。
- 后端专项 44 项通过，覆盖带签名的 MCP 目录及调用、撤权、旧令牌跨轮拒绝、后台受理后原轮次停止和续跑限制。使用临时 PostgreSQL、MinIO、Runner 和真实计算容器将 Shapefile 转为 GPKG，复核 2 个要素、EPSG:3857 和控制点。重复发布未重算。仅请求 `paths=["report.json"]` 时从已存报告取回 CRS 与要素数，额外文本字段未返回。
- 断网的临时 Gateway 通过原生 API 导入两种助手。默认模式开启记忆，私密模式关闭记忆。使用 Core 目录中的四项 GIS 工具及两项传统工具的真实 schema 替代远程 MCP 加载，检查原生 Agent 组装、SkillCatalog 和 tool_search。未开放通用 Bash 和文件写入。其他 Agent、子 Agent 和同线程未授权轮次看不到 GIS 工具。成功续跑仅可查状态与发布，失败续跑仅可查状态。
- 两种模式下，问候“你好”未命中 GIS 技能，文件和 ETL 技能及工具仍能检索。整个隔离目录测试期间，Docker events 记录的 GIS 沙箱创建数为 0。此计数不含另行执行的交付集成测试。

| 两种模式的检索输入 | 首项命中 |
| --- | --- |
| 请转换道路目录，输出 GPKG | omni-gis-vector |
| 重采样分类栅格，保留原有类别 | omni-gis-raster |
| 生成带中文图例的专题图，输出 PNG | omni-gis-qgis-map |
| 缺失 CRS 的数据探查 | omni-gis-vector |

## 仍需验证

未调用在线模型。上表仅验证技能检索。接入真实模型后，需两种模式分别核对道路目录各图层、分类编码和 NoData、中文图例与比例尺，并对缺失 CRS 的输入验证助手先询问依据、无擅自赋值或转换。还需对普通问答和既有治理对话复测实际容器创建数。

后端全量离线回归共 169 项，136 项通过，32 项因环境条件跳过，1 项报错。PageBridgeAndPlanTest 第 51 行使用空 nodes 且缺少 edges 的采集流程，触发 DraftService 校验。本阶段未改动该测试和校验。
