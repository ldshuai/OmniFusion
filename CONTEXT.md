# OmniFusion 多源数据采集与治理平台

## 助手设计入口

[系统概要](docs/23-数据治理助手系统概要设计.md) · [业务页面双向交互](docs/24-数据治理助手业务页面双向交互设计.md) · [分阶段详细实施方案](docs/25-数据治理助手分阶段详细实施方案/README.md) · [架构图册](docs/26-数据治理助手架构图/index.html)

## 当前使用方式与 AI 集成基准

目前只有一位使用者，暂不创建其他用户。这是使用安排，不限制系统账号数量。OmniFusion 正常登录，保留原有用户创建、管理、角色和权限功能。后端自动连接 DeerFlow，用户无需再次登录。连接凭据仅由后端管理，业务操作按 OmniFusion 当前登录身份校验。

统一问答页与全局侧栏共用当前会话。需要操作页面时直接跳转原业务页面并展开侧栏。DeerFlow 按需读取最新状态，页面变化后复核并调整方案，不设计额外的冲突合并流程。

启用 DeerFlow 原生自动记忆，OmniFusion 提供查看、编辑和清空入口。优先使用原生配置、接口和扩展点。本期暂缓知识中心及配套检索，保留 Skills、会话文件分析和业务 MCP。以下条目按当前 2026-12-20 治理助手交付基线维护。

### 项目建设与治理 MCP 范围

本期数据治理范围采用以下清单，优先于旧版功能指标、架构图和实施包。项目需求、页面设计、Skills、工具目录与验收用例统一按此清单编制。旧资料中的其他对象建模与关系网络分析模块不再进入建设范围。数据血缘与 ETL 拓扑仍保留。

- 治理 MCP 覆盖数据源、非结构化文件、采集、整编、填报、质量、数据服务、门户、运维和血缘。GIS 与地名治理不接入本轮 MCP，既有业务继续保留。
- 治理 MCP Server 嵌入 `backend-core` 的 Spring MVC 进程（`/mcp/governance`，遵循 MCP Streamable HTTP JSON-RPC 2.0，独立 `X-AI-Discovery-Token` 只读发现与逐请求 `X-AI-Service-Token` 验签），不另设进程。一个入口按需发现 197 项业务工具和页面工具，支持结构化变更集、页面读取、导航、定位、预览、草稿应用和反馈。
- 明确的用户指令或针对具体问题的明确答复即为本次操作依据。创建就保存，执行就运行，要求创建并执行则依次完成。目标或必要参数无法确定时才追问。不额外设置逐步确认流程。OmniFusion 保留现有业务权限、必要审批、校验与审计。
- 普通问答和简单查询直接处理。复杂、多步骤、长时间或涉及业务变更的任务由 DeerFlow 规划，OmniFusion 保存步骤及执行回执，跟踪异步状态，支持失败恢复与跨会话继续。简单写操作只需记录指令与回执，无需用户审阅计划。
- 旧模块清理覆盖前后端实现、接口、运行依赖、历史业务数据和废弃数据库表。已完成退役包/路由移除及 `V16`/`V17`/`V21`/`V22` 工作空间迁移与 `reconcile_v17.sql` 对账脚本；`V18` 删表迁移仍保留在 `docs/evidence/migrations/` 待克隆库核验后发布，历史 `V1–V15` 迁移保持原样。

本项目把数据库、文件、实时消息、网页和人工填报的数据接入平台，经整编和质量检查形成可查询、可发布、可交付的数据产品。开发时从用户能进入的页面出发，沿请求找到后端服务、执行引擎和持久化记录。

本文按 2026-12-20 数据治理助手分阶段实施交付构建整理。功能范围以[主菜单](frontend-web/src/layouts/MainLayout.vue)、[页面路由](frontend-web/src/router/index.ts)和可用业务流程共同确定。仅有路由、控制器、数据表或设计文档，不能作为已交付的依据。

## 业务入口

前端页面位于 `frontend-web/src/views/`。下表中的后端包相对于 `backend-core/src/main/java/com/datacollect/`，接口路径从网关根路径算起。

| 菜单与路由 | 页面 | 用户能完成的操作 | 后端包与主要接口 |
| --- | --- | --- | --- |
| 数据治理助手 `/assistant` | `AiChatView.vue`、`AiAssistantSidebar.vue` | 统一问答、项目分组（项目指令/记忆/规则变更审核/文档架/回收站/平台文件导入）、跨页共享会话、工具回执、任务计划恢复、文件附件、原生记忆管理与双向页面交互 | `ai`、`governance.mcp` · `/api/ai/v2/*`（含 `/projects/*`、`/trash/*`）、`/mcp/governance` |
| 数据源管理 `/datasources` | `DataSourceView.vue` | 登记连接、测试连通性、浏览表结构、筛选记录、统计字段 | `datasource` · `/api/datasources` |
| 非结构化文件 `/files` | `FileManageView.vue` | 管理目录，上传、预览、下载、解压文件，查看 GIS 数据 | `datasource` · `/api/files` |
| 数据采集整编 `/pipelines` | `PipelineHubView.vue`、`PipelineCanvasView.vue` | 在统一画布编排离线 ETL、实时流和网络爬虫，调试并运行任务 | `etl`、`realtime`、`spider` · `/api/etl`、`/api/realtime`、`/api/spider` |
| 数据填报采集 `/form` | `FormWorkbenchView.vue` | 设计模板、下发任务、在线填报、导入离线数据、审核入库、查看错误行 | `form` · `/api/form` |
| 数据质量管理 `/quality` | `QualityDashboardView.vue` | 分析字段、管理质量模型和规则、执行方案、查看报告、整改与复检 | `quality` · `/api/quality` |
| 数据服务开发 `/service-dev` | `DataServiceDevView.vue` | 登记资源、查看血缘、开发与调试接口、发布版本、配置产品、监控调用 | `service` · `/api/service` |
| 数据门户 `/portal` | `DataPortalView.vue` | 按标签查找产品、收藏、申请订阅、在线调试、下载或配置推送 | `service` · `/api/service/products`、`subscriptions`、`exports`、`push-jobs` |
| 系统与权限管理 `/admin` | `AdminView.vue` | 查看用户和角色，新增用户并分配角色 | `auth` · `/api/admin/users`、`/api/admin/roles` |

消息与预警从页面顶部进入。任务调度、运行实例和节点日志由各业务流程共用。

## 业务流程与领域术语

### 接入、整编与运行

**数据源**保存连接配置。**数据资源**登记可供开发服务的表或文件。一个连接可以提供多张表，登记连接后仍需选择具体资源。用 `POST /api/datasources/{id}/test` 测试连接，用 `GET /api/datasources/{id}/tables` 浏览表。

**编排定义**保存节点、参数和连线。**运行实例**记录某次执行的状态、输入输出行数和错误。画布路由为 `/pipelines/:mode/:id`。排障先从 `GET /api/tasks/instances` 找到实例，再用实例 ID 请求 `GET /api/tasks/instances/{id}/logs`。流程 ID 和实例 ID 分别对应定义与执行记录。

- **离线 ETL**：`OperatorRegistry` 定义算子，`DagModels` 描述有向无环图。画布通过 `POST /api/etl/validate` 和 `POST /api/etl/preview` 校验、试跑。保存后由 `POST /api/etl/pipelines/{id}/run` 触发执行，定时任务交给 `TaskSchedulerService`。
- **执行引擎**。使用 `DagValidator.plan` 与 `EngineRouting` 判断整图兼容性。先解析资源绑定，再核对节点、参数和连接器。AUTO 在大于 50 MiB 的输入文件、空间节点或本地受限时优先考虑 Flink，否则优先本地。显式 LOCAL 或 FLINK 不会自动降级。用 `effectiveEngine`、`routeReason`、`nodeErrors` 与 `previewErrors` 区分可执行和可预览。分阶段流程需保留 `jobMode`、`blueGreenContext` 及版本号。
- **目录与预览**。`GET /api/etl/operators` 返回 9 类 83 项。75 项标记为双引擎，Excel、API、SQL 脚本、Python、Shell 五项仅本地。空间关联正式运行走 Flink，预览左右各取最多 500 行。Flink SQL 和 PG SQL 不提供本地预览，PG SQL 由分阶段执行器调用 PostgreSQL。已移除 `script_java`，旧图应保留原定义并提示替换。脚本每批最多 1,000 行，按 UTF-8 JSON 对象数组读写标准输入输出。
- **写入核对**。预览不写目标。正式运行以实例终态、节点日志和目标数据共同判断。Flink 关系型读写仅支持 PostgreSQL，CSV 直写要预留 `_record_locator`。本地 MySQL 不开放 UPSERT、几何或 JSONB 写入。门禁 BLOCK 阻断不达标批次，WARN 放行，QUARANTINE 按行分流。地名专用流程使用固定质检。
- **实时流**：`RealtimeJobManager` 管理 Kafka、RabbitMQ、WebSocket 等通道，`StreamTransformProcessor` 处理记录，`DynamicTableWriter` 负责动态表写入。通过 `POST /api/realtime/jobs/{id}/start` 和 `stop` 控制作业。历史轨迹回放指按时间重发已有记录，分析时需区分业务时间与接收时间。 实时目录 4 类 24 项。多源调试指定 `sourceNodeId`，沿出边独立转换，汇合保留重复记录。新增列 `valueMode` 默认常量，EXPRESSION 支持数值运算。
- **网络爬虫**：`SpiderService` 管理流程与调度，Python 引擎执行抓取和解析。`POST /api/spider/debug` 用于调试，`POST /api/spider/flows/{id}/run` 执行已保存流程。 调试跳过 SQL 和 OSS 真实操作。查询结果通过 `resultVar` 交给 LIST 循环，上传附件选 `contentMode=RAW`，旧流程仍按 UTF-8 模板上传。

### 文件与人工填报

**解压目录**是在原文件所在目录下新建的目录，保留压缩包内部层级，解压结果与原压缩包分别管理。上传、解压和预览分别使用 `POST /api/files/upload`、`POST /api/files/{id}/extract`、`GET /api/files/{id}/preview`。

**GIS 文件预览**支持 GLB、3D Tiles 和 GeoJSON。3D Tiles 的预览入口是 `tileset.json`，加载时还需按相对路径读取瓦片和附属资源。若清单可打开但模型缺失，检查解压目录结构和 `/api/files/{id}/tiles/{*path}` 请求。

**填报模板**定义字段与校验，**填报任务**指定填报范围和人员，**提交记录**承载待审核内容。模板可手动设计或从数据源生成。批量导入由 `POST /api/form/import` 发起，通过 `GET /api/form/import-jobs/{id}/errors` 查看失败行。提交审核走 `POST /api/form/submissions/{id}/audit`。导入任务、提交记录和目标业务表各有独立状态。

### 质量检查与整改

**质量模型**组织质检结果的输出配置，**规则**定义检查条件，**方案**把数据源、表、字段、规则、权重与调度组合起来，**报告**记录一次检查结果。

1. 使用 `POST /api/quality/profiler/analyze` 分析字段，按需选择规则，通过 `POST /api/quality/rules/test` 测试。
2. 通过 `POST /api/quality/plans/{id}/run` 执行方案。`SqlPushdownEngine` 在数据源侧执行检查，`DriftBaselineEngine` 使用历史指标分析漂移。
3. 从 `/api/quality/reports` 查看报告，从 `/api/quality/errors` 定位异常行。整改调用 `POST /api/quality/errors/{id}/fix`，复检调用 `POST /api/quality/errors/{id}/recheck`。核对源表值和复检结果后再判断整改是否生效。

### 服务发布与消费

**资源 → API → 产品 → 订阅与交付**。资源描述数据来自哪里，API 定义查询参数、返回字段和访问策略，产品组合接口并定义交付方式，订阅记录使用申请与审批结果。

- 开发侧通过 `/api/service/resources` 管理资源，使用 `/api/service/apis` 配置接口。先调用 `POST /api/service/apis/{id}/debug` 调试，再调用 `POST /api/service/apis/{id}/publish` 发布。通过 `GET /api/service/apis/{id}/openapi` 获取接口规范。
- 门户与开发侧共用 `DataServiceController`。用户从 `GET /api/service/products` 选择产品，按访问策略申请订阅，按产品配置进行查询、导出或推送。异步导出进度与推送日志分别由 `exports` 和 `push-logs` 接口提供。
- **推送**。读取产品绑定的首个服务。全量遍历批次，增量按原类型水位和表主键排序，确认一批后保存进度。增量来源需要主键，水位不能为 NULL。V15 迁移增加 `watermark_keys` 与 `failed_batch`。原单列水位不追溯历史同值记录。执行日志的 `record_count` 为已确认总数。
- **审核**。管理员、数据审核员可审核填报和订阅，任务指定审核人另可审核本任务的填报。服务入口统一使用 `AuthPrincipal.requireReviewer`，普通用户被拒绝时返回 403。共享工作区身份含 ADMIN，不能验证普通账号隔离。
- 外部应用按发布的 HTTP 方法访问 `/open-api/{serviceCode}`。这里使用服务编码，管理接口中的 `{id}` 是内部主键。`OpenApiGatewayService` 负责应用授权、签名校验、限流与调用记录，`ApiQueryEngine` 执行查询，`DataMaskingEngine` 处理字段脱敏。

## 业务数据与地名治理案例

现有业务数据涵盖测绘地理、气象水文、电磁频谱、导航视频和轨迹记录。具体目录、数据量和发布状态以当前环境查询结果为准。

地名治理串联了文件接入、人工纠偏、空间整编与服务发布。代码入口为 `place/PlaceGovernanceService.java`、`place/PlaceOpenApiSeeder.java` 和 `flink-operators/src/main/java/com/datacollect/flink/place/`。

1. **接入与标准化**。读取 GeoNames 压缩文件、OSM PBF 和人工补录数据，利用分类维表映射编码，处理空间几何。标准记录进入 `dwd_place_standard`，异常记录进入 `dq_place_quarantine`。预置的 GeoNames 增量爬虫使用本地模拟源，核查数据时应区分模拟增量与原始文件。
2. **融合与发布**。Flink 作业执行跨源空间匹配和融合。PostGIS 保存空间结果，Elasticsearch 提供检索。发布采用双槽切换，核查时查看 `GET /api/place-governance/status`、发布状态表和当前索引指向。
3. **消费**。现有地名服务编码为 `place-search`、`place-viewport`、`place-geometry`、`place-detail`、`place-page`、`place-categories`，分别用于检索、视窗查询、几何获取、详情溯源、分页筛选和分类查询。

## 工程与存储

| 位置 | 技术与职责 |
| --- | --- |
| `frontend-web/` | Vue 3、TypeScript、Vite。菜单见 `src/layouts/MainLayout.vue`，请求封装见 `src/api/http.ts`，生产代理见 `nginx.conf` |
| `backend-core/` | Java 17、Spring Boot 3.3.5。控制器处理 HTTP，业务服务组织执行，JDBC 访问数据库，Quartz 管理调度 |
| `shared-spatial/` | 后端和 Flink 直接编译的公共空间处理代码，两个 Maven 模块构建时都要保留该同级目录 |
| `flink-operators/` | Flink 1.20 批作业和空间算子。入口为 `DcFlinkBatchJobMain`，构建产物为 `target/dc-flink-operators.jar` |
| `python-engine/` | FastAPI，入口为 `app/main.py`。为 Java 服务提供爬虫和脚本计算等内部接口 |
| `backend-core/src/main/resources/db/migration/` | Flyway 版本化迁移，记录表结构与数据演进 |

PostgreSQL 保存平台配置、任务记录及业务表，PostGIS 提供空间能力。MinIO 存储文件对象，文件目录和资源元数据由数据库管理。Kafka 用于消息流转。DuckDB 承担本地整编计算。

| 排查对象 | 主要表 |
| --- | --- |
| 连接与文件 | `ds_datasource`、`ds_file_folder`、`ds_file_resource` |
| 采集与执行 | `etl_pipeline`、`rt_stream_job`、`spider_flow`、`task_instance`、`task_node_log` |
| 填报 | `form_template`、`form_task`、`form_submission`、`form_import_job`、`form_import_error` |
| 质量 | `dq_model`、`dq_rule`、`dq_plan`、`dq_report`、`dq_error_record`、`dq_metric_history` |
| 服务与交付 | `data_resource`、`data_service_api`、`data_product`、`data_product_subscription`、`data_export_job`、`data_push_job` |
| 账号与消息 | `sys_user`、`sys_role`、`sys_permission`、`sys_message` |
| 治理助手与恢复 | `ai_conversation`、`ai_message`、`ai_run`、`ai_event`、`ai_attachment`、`ai_plan`、`ai_step`、`ai_operation` |
| 业务工作空间 | `ws_workspace`、`ws_object_type`、`ws_object_instance`、`ws_object_track`、`ws_tag_tree`、`ws_legacy_key_map` |

## 接口与鉴权

- 前端 Axios 已配置 `baseURL: '/api'`，页面中使用 `http.get('/service/apis')` 即可。Java 常规响应为 `{code, message, data, timestamp}`，`code = 0` 表示成功，拦截器向页面返回 `data`。下载等二进制响应按对应接口处理。
- 常规模式通过 `POST /api/auth/login` 登录，请求携带 `Authorization: Bearer <token>`，`GET /api/auth/me` 获取当前身份。根目录与 `deploy/` Compose 默认启用 `SPRING_PROFILES_ACTIVE=normal`（标准认证模式），`/assistant` 与 `/admin` 均受登录与 RBAC 保护；仅显式设置 `SPRING_PROFILES_ACTIVE=shared-workspace` 时开启共享工作区开发模式。验证用户权限时先核对 `auth/SecurityConfig.java` 与实际激活的配置。
- 开放接口独立执行发布配置中的鉴权策略。`APP_SIGN` 使用 `X-App-Key`、`X-Timestamp`、`X-Nonce`、`X-Signature`。签名计算以 `service/gateway/HmacSignVerifier.java` 为准。
- 站内消息使用 `GET /api/messages` 与 WebSocket `/ws/messages`。服务间调用使用 `/internal/` 路径，相关凭据由运行环境提供。

## 本地运行与验证

使用 [部署说明](deploy/README.md) 和 `deploy/docker-compose.yml`。默认 AI 模式启动九项服务，Core 只启动六项基础服务，Full 另加 Flink 与 Elasticsearch。部署模板纳入版本控制，本机 `deploy/.env` 单独保管。根目录 Compose 保留用于离线部署。新主机先按说明初始化凭据和智能体，已有配置的主机可从项目根目录执行以下命令。

```powershell
Set-Location deploy
docker compose up -d --wait --wait-timeout 240
docker compose ps
docker compose stop
```

入口绑定到 `LAN_IP`。OmniFusion 使用 18080，DeerFlow 使用 2026，Java 与 Python 的健康检查分别为 18081 的 `/actuator/health` 和 18000 的 `/health`。空库首次启动仍会载入平台预设模板和流程。

**数据库验收范围**。PostgreSQL 与 MySQL 的连接、表结构、分页和统计已经实测。Oracle、达梦、Hive、Trino、Iceberg 经 Trino 的驱动已打包，演示地址缺少可用实例。界面上出现类型或驱动成功加载都不能证明连接可用。

前端在 `frontend-web/` 安装依赖后运行 `npm run dev`，Vite 将业务请求代理到本机 18081 端口。构建使用 `npm run build`。后端和 Flink 作业在各自模块目录使用 Maven 执行 `mvn test` 或 `mvn package`。部署前核对 Java JAR、前端 `dist/` 和 Flink 作业包是否已进入实际运行镜像或挂载目录。

## 后续开发约束

- 通用算子、连接器、质量规则和查询引擎保持行业通用。业务分类、字段映射、数据源和发布配置放在对应业务配置或独立业务模块中。
- 优先复用已有执行引擎、调度、日志、鉴权和交付服务。修改公共接口时检查现有页面、已保存的编排定义和历史数据兼容性。
- 业务流程必须支持空数据环境。测试使用独立的中性数据，禁止通过启动逻辑、迁移或部署种子恢复已清理的订单演示数据。
- 数据库变更追加 Flyway 迁移，保留已执行版本及校验值。涉及数据清理时明确关联范围，保留共享资源。
- 功能交付时同步更新本文的入口、流程和运行条件。历史报告用于追溯当时的验证结果，当前能力以可用界面与实际执行结果为准。
