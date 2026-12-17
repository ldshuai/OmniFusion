# OmniFusion 多源数据采集与治理平台

本项目把数据库、文件、实时消息、网页和人工填报的数据接入平台，经整编和质量检查形成可查询、可发布、可交付的数据产品。开发时从用户能进入的页面出发，沿请求找到后端服务、执行引擎和持久化记录。

本文按 2026-12-17 的 S9 验证构建整理。共享部署仍是早期版本，具体差异见[回归记录](docs/20-功能缺口与分阶段修复实施计划.md#s9)。功能范围以[主菜单](frontend-web/src/layouts/MainLayout.vue)、[页面路由](frontend-web/src/router/index.ts)和可用业务流程共同确定。仅有路由、控制器、数据表或设计文档，不能作为已交付的依据。

## 业务入口

前端页面位于 `frontend-web/src/views/`。下表中的后端包相对于 `backend-core/src/main/java/com/datacollect/`，接口路径从网关根路径算起。

| 菜单与路由 | 页面 | 用户能完成的操作 | 后端包与主要接口 |
| --- | --- | --- | --- |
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

## 接口与鉴权

- 前端 Axios 已配置 `baseURL: '/api'`，页面中使用 `http.get('/service/apis')` 即可。Java 常规响应为 `{code, message, data, timestamp}`，`code = 0` 表示成功，拦截器向页面返回 `data`。下载等二进制响应按对应接口处理。
- 常规模式通过 `POST /api/auth/login` 登录，请求携带 `Authorization: Bearer <token>`，`GET /api/auth/me` 获取当前身份。当前 Compose 启用 `shared-workspace`，业务接口可匿名访问并使用共享工作区身份。验证用户权限时先核对 `auth/SecurityConfig.java` 与实际激活的配置。
- 开放接口独立执行发布配置中的鉴权策略。`APP_SIGN` 使用 `X-App-Key`、`X-Timestamp`、`X-Nonce`、`X-Signature`。签名计算以 `service/gateway/HmacSignVerifier.java` 为准。
- 站内消息使用 `GET /api/messages` 与 WebSocket `/ws/messages`。服务间调用使用 `/internal/` 路径，相关凭据由运行环境提供。

## 本地运行与验证

当前工作区使用 `deploy/docker-compose.yml`，包含 Flink 与 Elasticsearch，依赖本机镜像、挂载目录和数据卷。`deploy/` 被 Git 忽略。仓库根目录的 `docker-compose.yml` 只定义 PostgreSQL、Kafka、MinIO、Python、Java 和 Web 六项服务，镜像标签也有差异。新检出项目时需先确认可用镜像和目标环境。

**2026-12-17 运行核对**。现有 Compose 的 Java 和 Web 镜像、挂载的 Flink JAR 与本轮验证构建不同。以下启动命令只会使用已有镜像。升级需同时更新后端包、Web dist、Flink 作业包和 Python 源码挂载，确认 V15 生效。检查新库时，`DefaultDataSource` 在 V7 之前注册平台主库，保留既有迁移校验和。空库首次启动仍会载入平台预设模板和流程。

**数据库验收范围**。PostgreSQL 与 MySQL 的连接、表结构、分页和统计已经实测。Oracle、达梦、Hive、Trino、Iceberg 经 Trino 的驱动已打包，演示地址缺少可用实例。界面上出现类型或驱动成功加载都不能证明连接可用。

在已有完整部署的主机上，从项目根目录检查状态或启动已配置的服务。

```bash
docker compose -f deploy/docker-compose.yml ps
docker compose -f deploy/docker-compose.yml up -d --no-build --pull never --wait
```

| 服务 | 本机入口 |
| --- | --- |
| Web 与反向代理 | `http://127.0.0.1:18080` |
| Java 健康检查 | `http://127.0.0.1:18081/actuator/health` |
| Python 健康检查 | `http://127.0.0.1:18000/health` |
| Flink 管理界面 | `http://127.0.0.1:18082` |

前端在 `frontend-web/` 安装依赖后运行 `npm run dev`，Vite 将业务请求代理到本机 18081 端口。构建使用 `npm run build`。后端和 Flink 作业在各自模块目录使用 Maven 执行 `mvn test` 或 `mvn package`。部署前核对 Java JAR、前端 `dist/` 和 Flink 作业包是否已进入实际运行镜像或挂载目录。

## 后续开发约束

- 通用算子、连接器、质量规则和查询引擎保持行业通用。业务分类、字段映射、数据源和发布配置放在对应业务配置或独立业务模块中。
- 优先复用已有执行引擎、调度、日志、鉴权和交付服务。修改公共接口时检查现有页面、已保存的编排定义和历史数据兼容性。
- 业务流程必须支持空数据环境。测试使用独立的中性数据，禁止通过启动逻辑、迁移或部署种子恢复已清理的订单演示数据。
- 数据库变更追加 Flyway 迁移，保留已执行版本及校验值。涉及数据清理时明确关联范围，保留共享资源。
- 功能交付时同步更新本文的入口、流程和运行条件。历史报告用于追溯当时的验证结果，当前能力以可用界面与实际执行结果为准。
