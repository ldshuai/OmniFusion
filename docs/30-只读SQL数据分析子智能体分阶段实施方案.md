# 只读 SQL 数据分析子智能体分阶段实施方案

> 面向 OmniFusion 数据治理助手（`data-governance` / `data-governance-private`）新增运行于独立容器沙箱中的只读 SQL 数据分析子智能体（`sql-analyst`）。现阶段实现平台主库（PostGIS）的只读 SQL 读取、空间统计、Python/Pandas 深度分析与图表交付，并预留多数据源方言扩展点。

---

## 一、设计共识与架构边界

本方案基于当前仓库现状（`backend-core` 治理 MCP `/mcp/governance`、`ds_datasource`、`deploy/deerflow/`、MinIO 成果发布链路及 DeerFlow 原生子智能体机制）制定，核心决策如下：

| 维度 | 确定方案 |
| --- | --- |
| **整体架构** | **DeerFlow 原生子智能体（`sql-analyst`）+ `backend-core` 只读 SQL 代理**：所有 SQL 统一由 `backend-core` 经 `DataSourceService` 执行，数据库凭据绝不进入沙箱或模型上下文；沙箱仅负责 Python/Pandas 统计建模与可视化出图 |
| **沙箱隔离** | **按需隔离的 AIO 容器沙箱**：`sql-analyst` 子智能体在独立 AIO 容器中执行 `bash` / Python / 制图；普通文件问答（主智能体 `ls`/`read_file`）继续直读本地线程目录，保持零容器启动开销；主智能体保持 `tool_groups: ["file:read"]` 不变 |
| **数据传递** | **混合模式**：默认走 SQL 下推聚合 + 小结果集 JSON 返回（默认 200 行、硬上限 1,000 行）；大结果集（硬上限 50,000 行 / 50 MiB）支持流式导出 UTF-8 CSV（如需 Parquet 复用已内嵌的 DuckDB）到当前线程沙箱工作区供 Pandas 读取 |
| **安全护栏** | **全库只读放行 + 敏感列脱敏 + 并发限流**：不屏蔽平台管理表（便于同时支持业务数据与运维/元数据统计），强制单条只读 SQL AST 校验（含拦截 `FOR UPDATE`/`pg_sleep`）、PostgreSQL 只读事务与超时控制、每用户并发查询限制、行数/字节限制，以及显式表列清单（含 `ds_datasource.password_enc`/`extra_props`）+ 关键词规则双层脱敏 |
| **产物交付** | **复用 MinIO 附件交付链**：子智能体将图表 PNG、CSV/Excel、报告写入 `/mnt/user-data/outputs/`，经 Core 成果发布工具转存 MinIO 并挂载到当前会话消息附件，确保历史会话稳定预览与下载 |
| **委派路由** | **按复杂度自动路由 + SQL 透明**：简单查库/单表分布仍由主智能体直接调用现有 `datasource_*` 工具；多表 JOIN、复杂聚合、PostGIS 空间分析、多步下钻与出图委派给 `sql-analyst`，并在报告与回执中透明展示执行的只读 SQL 与统计口径 |

### 范围与开关约定

- **功能开关**：在 `backend-core` 新增默认关闭的开关 `SQL_ANALYST_ENABLED=false`（对应 `AiProperties` 配置项）以及在 `deploy/deerflow/prepare.py` 中通过同源环境变量控制 `sql-analyst` 技能与 `allowed_subagents` 的按需升级，避免未完成联调前影响线上基线。
- **与现有 GIS 沙箱的边界**：不侵入 `gis-runner` 异步作业链路；仅在目录权限模型（`OMNI_DEERFLOW_HOME` 线程目录、容器 UID/GID `1000:1000`）与 MinIO 附件展示链路（`AiV2Controller` / `ConversationService`）上保持一致或复用。
- **安全红线不变**：保持主智能体与子智能体“禁止从沙箱直连业务库、禁止索取或回显数据库凭据”的原则，AIO 沙箱容器不注入任何数据库连接环境变量。

---

## 二、总体架构与数据流

```mermaid
flowchart LR
    U["用户（/assistant）"] --> Core["backend-core<br/>AiV2Controller / ConversationService"]
    Core --> Lead["DeerFlow 主智能体<br/>data-governance (file:read)"]
    Lead -- "简单单表查/字段分布" --> OldMCP["现有治理 MCP<br/>datasource_list_tables / stats"]
    Lead -- "复杂 SQL / 空间分析 / 出图<br/>task(subagent_type='sql-analyst')" --> Sub["DeerFlow 子智能体<br/>sql-analyst (AIO 容器沙箱)"]
    Sub -- "1. 元数据/只读SQL/导出" --> SqlMCP["新增治理 MCP 工具族<br/>sql_list_datasources / sql_describe_schema<br/>sql_query_readonly / sql_export_to_workspace"]
    SqlMCP --> Guard["ReadOnlySqlGuard<br/>AST校验 + 敏感列脱敏"]
    Guard --> Exec["PostgisReadOnlySqlExecutor<br/>BEGIN READ ONLY + statement_timeout"]
    Exec --> PG[("平台主库 PostGIS<br/>ds_datasource")]
    SqlMCP -- "小结果: JSON 返回<br/>大结果: 流式写 CSV/Parquet" --> WS["线程共享工作区<br/>/mnt/user-data/workspace/sql_exports/"]
    Sub -- "2. Python/Pandas/Matplotlib" --> WS
    Sub -- "3. 生成图表/CSV/报告" --> OUT["/mnt/user-data/outputs/"]
    Sub -- "4. sql_publish_outputs" --> Pub["SqlAnalysisArtifacts<br/>校验 + 上传 MinIO"]
    Pub --> MinIO[("MinIO<br/>sql-analysis-results/")]
    MinIO --> Core
```

---

## 三、分阶段实施总览

| 阶段 | 工作范围 | 依赖 | 本阶段可验证交付物 |
| --- | --- | --- | --- |
| **阶段 1** | Core 只读 SQL 引擎、四层护栏与只读查询 MCP 工具 | 现有 `backend-core` 与 PostGIS | 单测与集成测试验证 AST 拦截、只读事务、敏感列脱敏、PostGIS 空间查询与 MCP 工具调用 |
| **阶段 2** | DeerFlow AIO 容器沙箱、`sql-analyst` 子智能体与技能接入 | 阶段 1 | 主智能体按复杂度自动委派 `sql-analyst`，在独立 AIO 容器中完成 PostGIS SQL 查询 + Python 计算并透明回显 SQL |
| **阶段 3** | 大结果集导出工作区 + MinIO 成果发布与前端附件展示闭环 | 阶段 1、2 | 5 万行内结果流式导出 CSV/Parquet 供 Pandas 制图，图表 PNG/CSV 发布至 MinIO，刷新历史会话可预览与下载 |
| **阶段 4** | 多数据源方言扩展（MySQL/Trino/达梦/Oracle）与稳定性验收 | 阶段 1–3 | 扩展其他 `ds_type` 只读执行器，完成并发、超时、容器回收与开关回退验收 |

---

## 四、各阶段详细步骤与代码改动清单

> 下文 Java 路径如无特别说明，均相对于 `backend-core/src/main/java/com/datacollect/`；测试路径相对于 `backend-core/src/test/java/com/datacollect/`。

---

### 阶段 1：Core 只读 SQL 引擎、安全护栏与基础 MCP 工具

#### 1.1 依赖与配置项

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 修改 | `backend-core/pom.xml` | 新增 `com.github.jsqlparser:jsqlparser`（用于严格 SQL AST 解析，避免正则绕过） |
| 修改 | `backend-core/src/main/java/com/datacollect/ai/AiProperties.java` | 新增 `sqlAnalystEnabled`（默认 `false`）、`sqlQueryTimeoutSeconds`（默认 `15`）、`sqlExportTimeoutSeconds`（默认 `60`）、`sqlMaxJsonRows`（默认 `1000`，默认分页 `200`）、`sqlMaxExportRows`（默认 `50000`）、`sqlMaxExportBytes`（默认 `52428800`，即 50 MiB）、`sqlMaxConcurrentPerUser`（默认 `2`） |
| 修改 | `backend-core/src/main/resources/application.yml` | 映射 `SQL_ANALYST_ENABLED` 等环境变量到 `dc.ai.*` 配置 |

#### 1.2 只读 SQL 引擎与安全护栏（新增 `com.datacollect.ai.sql` 包）

| 操作 | 文件路径 | 核心职责与实现要点 |
| --- | --- | --- |
| 新增 | `ai/sql/ReadOnlySqlGuard.java` | **四层护栏核心**：<br>1. `validateSql(String sql)`：使用 JSqlParser 解析，拒绝空语句、多语句（`;`）、注释注入畸形 SQL；仅允许 `Select`（含 `WithItem` CTE）与非 `ANALYZE` 的 `Explain`；拦截行锁子句（`FOR UPDATE` / `FOR SHARE` / `FOR KEY SHARE` / `FOR NO KEY UPDATE`）；递归遍历表达式树拦截危险或耗尽资源的函数（`pg_read_file`、`pg_read_binary_file`、`pg_ls_dir`、`pg_stat_file`、`lo_import`、`lo_export`、`dblink*`、`pg_terminate_backend`、`pg_cancel_backend`、`set_config`、`pg_sleep`、`pg_advisory_*`、`copy` 等）。<br>2. `redactRow(ResultSetMetaData, Map<String, Object>)`：**双层敏感列脱敏**：<br>   - 显式表+列脱敏清单（覆盖 `ds_datasource.password_enc`、`ds_datasource.extra_props`、`sys_user.password_hash`、`sys_app.app_secret` 等，防止 JSONB 连接属性泄露凭据）；<br>   - 通用列名关键词匹配（`password`、`passwd`、`pwd`、`secret`、`token`、`api_key`、`access_key`、`private_key`、`sm4`、`encrypted_config`、`credential` 等，不区分大小写）。命中列统一替换为 `"[REDACTED]"` 并收集 `redactedColumns`。 |
| 新增 | `ai/sql/ReadOnlySqlExecutor.java` | **多数据源只读执行器抽象接口**：<br>- `boolean supports(String dsType)`<br>- `List<TableSchemaSummary> describeSchema(ConnInfo info, SchemaFilter filter)`<br>- `SqlQueryResult executeJson(ConnInfo info, String sql, int maxRows, int timeoutSec)`<br>- `SqlExportResult exportCsv(ConnInfo info, String sql, Path targetFile, int maxRows, long maxBytes, int timeoutSec)`（阶段 3 实现/启用） |
| 新增 | `ai/sql/PostgisReadOnlySqlExecutor.java` | **PostGIS / PostgreSQL 首期实现**：<br>- `supports` 匹配 `POSTGRESQL` / `POSTGIS`。<br>- 复用 `DataSourceService.openJdbcConnection(info)`；连接打开后执行 `conn.setAutoCommit(false)`、`conn.setReadOnly(true)`、`SET TRANSACTION READ ONLY`、`SET LOCAL statement_timeout`、`SET LOCAL lock_timeout = '3000'`，在 `finally` 中强制 `conn.rollback()`。<br>- `describeSchema` 批量查询 `information_schema.tables/columns`、`pg_description`（表/列注释）、`pg_class.reltuples`（近似行数）以及 `geometry_columns` / `geography_columns`（空间列类型与 SRID）。<br>- `executeJson` 使用 `setMaxRows(maxRows + 1)` 判断 `truncated`，并对单值超长文本/原始 WKB 几何字段按上限截断并给出 `ST_AsGeoJSON`/`ST_Area` 建议。 |
| 新增 | `ai/sql/ReadOnlySqlService.java` | **业务编排与数据源解析**：<br>- `listDatasources(ToolCallContext ctx)`：读取 `ds_datasource`，标注每项 `dsType`、`supported`、`isPlatformMain`（识别平台主库），绝不返回密码与明文连接串。<br>- `resolveDatasource(Long datasourceId)`：若 `datasourceId == null`，自动解析平台主库（`UPPER(ds_type) IN ('POSTGRESQL','POSTGIS')` 且 `host='postgres'` 或 `id=1`）；若目标类型暂不支持，返回明确错误提示。<br>- `describeSchema` / `queryReadOnly`：串联 `ReadOnlySqlGuard` → 每用户并发限流（`sqlMaxConcurrentPerUser`，默认 2，超限返回 429 提示排队）→ `ReadOnlySqlExecutor` → `AiAuditLogger` 审计落库（记录 `userId`、`datasourceId`、SQL、耗时、行数、是否截断、脱敏列、状态）。 |

#### 1.3 治理 MCP 工具注册与授权

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 修改 | `backend-core/src/main/resources/mcp/mcp-tools.json` | 注册阶段 1 三个只读工具契约（`meta.kind: "read"`、`meta.permission: "governance.sql.read"`）：<br>- `sql_list_datasources`<br>- `sql_describe_schema`（参数：`datasourceId?`, `schema?`, `tablePattern?`, `tableNames?`, `limit?`）<br>- `sql_query_readonly`（参数：`datasourceId?`, `sql`, `maxRows?`） |
| 新增 | `governance/mcp/tools/SqlAnalysisTools.java` | `@Component`，当 `AiProperties.isSqlAnalystEnabled()` 为 `true` 时，向 `ToolRegistry` 注册上述三个工具处理器；阶段 3 追加注册导出与发布工具 |
| 修改 | `governance/mcp/GovernanceMcpController.java` / `governance/mcp/ResultProjector.java` | 核对新工具在 `tools/list` 发现与 `ResultProjector` 回执投影中的结构，确保 `executed_sql`、`row_count`、`truncated`、`elapsed_ms`、`redacted_columns` 完整保留在工具回执中 |
| 修改 | `ai/conversation/ConversationService.java`（或令牌签发处） | 当 `SQL_ANALYST_ENABLED=true` 时，将 `sql_*` 工具纳入发给 DeerFlow 的 `allowedTools` 授权范围（按当前用户角色/权限校验） |

#### 1.4 阶段 1 测试清单与通过条件

| 操作 | 文件路径 | 验证内容 |
| --- | --- | --- |
| 新增 | `ai/sql/ReadOnlySqlGuardTest.java` | 覆盖 `SELECT`/`WITH`/`EXPLAIN` 放行；拦截 `INSERT`/`UPDATE`/`DELETE`/`DROP`/`ALTER`/`COPY`/`TRUNCATE`/多语句分号/`EXPLAIN ANALYZE`/`SELECT ... FOR UPDATE`/`pg_sleep`/`pg_read_file`/`dblink`；验证 `ds_datasource.password_enc`/`extra_props` 显式脱敏与关键词脱敏 |
| 新增 | `ai/sql/PostgisReadOnlySqlExecutorTest.java` | 验证只读事务回滚、超时中断、`maxRows` 截断标记、`describeSchema` 返回空间列 SRID 与近似行数、PostGIS 空间聚合查询 |
| 新增 | `governance/mcp/tools/SqlAnalysisToolsTest.java` | 验证开关关闭时工具不注册、开关开启时 MCP 调用鉴权与审计日志记录 |

**阶段 1 通过条件**：
```bash
cd backend-core
mvn test -Dtest=ReadOnlySqlGuardTest,PostgisReadOnlySqlExecutorTest,SqlAnalysisToolsTest
```
全部通过，且在 `SQL_ANALYST_ENABLED=false` 时对现有 197 项治理 MCP 工具与单测零回归。

---

### 阶段 2：DeerFlow AIO 容器沙箱、`sql-analyst` 子智能体与技能接入

#### 2.1 DeerFlow 最小框架扩展（解决子智能体工具组继承与零容器基线）

> **前置代码核查结论**：
> 1. DeerFlow 当前 `task_tool.py` 会直接继承主智能体的 `parent_tool_groups`；若主智能体保持 `tool_groups: ["file:read"]`，子智能体 `sql-analyst` 将无法获得 `bash`/`write_file`/`str_replace`。
> 2. DeerFlow 每个 Gateway 进程默认只有一个全局 `sandbox:` Provider；若全局改为 `AioSandboxProvider`，主智能体普通 `ls`/`read_file` 问答也会拉起 Docker 容器，破坏零容器开销基线。

| 操作 | 文件路径（相对 `deer-flow-main/` 或 `OmniFusion/`） | 具体改动 |
| --- | --- | --- |
| 修改 | `deer-flow-main/backend/packages/harness/deerflow/subagents/config.py`<br>`deer-flow-main/backend/packages/harness/deerflow/config/subagents_config.py` | 为 `SubagentConfig` 与 `CustomSubagentConfig` 增加可选字段 `tool_groups: list[str] | None = None`（仅支持部署级 `config.yaml` 配置，默认 `None` 保持兼容） |
| 修改 | `deer-flow-main/backend/packages/harness/deerflow/tools/builtins/task_tool.py` | 在装配子智能体工具时，若 `config.tool_groups is not None`，使用 `config.tool_groups` 替代 `parent_tool_groups` 传入 `get_available_tools(...)`，从而在不扩大主智能体权限的前提下赋予 `sql-analyst` 独立沙箱工具组 |
| 新增 | `deploy/deerflow/omnifusion_ai/hybrid_sandbox.py`（或 DeerFlow 侧混合 Provider） | 实现 `HybridLocalAioSandboxProvider`（包装 `LocalSandboxProvider` + `AioSandboxProvider`）：`list_dir` / `read_file` 直接委托给 `LocalSandboxProvider`（零容器开销），仅当调用 `execute_command`（`bash`）或写操作时按需 `acquire` 线程级 `AioSandboxProvider` 容器；同步支持线程释放与空闲回收 |

#### 2.2 分析沙箱镜像、Gateway Docker 能力与双端目录挂载

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 新增 | `deploy/deerflow/SqlSandbox.Dockerfile` | 基于与 `GisSandbox.Dockerfile` 同源的 AIO 1.11.0 镜像，预装数据分析依赖（`pandas`、`numpy`、`matplotlib`、`seaborn`、`scipy`、`duckdb`、`openpyxl`、`pyarrow`）及中文字体（`fonts-noto-cjk`），配置 Matplotlib 默认中文字体，不安装任何数据库凭据与直连脚本 |
| 修改 | `deploy/deerflow/Gateway.Dockerfile` | 参照 `GisRunner.Dockerfile`，复制轻量 `docker` CLI 客户端（供 `AioSandboxProvider` 通过 `/var/run/docker.sock` 拉起/回收线程级 AIO 容器） |
| 修改 | `deploy/compose.ai.yml`（或新增可选叠加 `deploy/compose.sql-analyst.yml`） | **对齐 `compose.gis.yml` 的宿主机目录共享方案**：<br>1. `deerflow-gateway`：增加 `extra_hosts: ["host.docker.internal:host-gateway"]`、挂载 `/var/run/docker.sock:/var/run/docker.sock` 与宿主机绝对路径 `${DEER_FLOW_HOST_BASE_DIR}:/app/backend/.deer-flow`，配置 `DEER_FLOW_HOST_BASE_DIR`、`DEER_FLOW_SANDBOX_HOST=host.docker.internal`、`SQL_SANDBOX_IMAGE`、`SQL_CONTAINER_PREFIX`、`SQL_ANALYST_ENABLED`。<br>2. `core-service`：**同步挂载** `${DEER_FLOW_HOST_BASE_DIR}:/app/deerflow-home`，配置 `OMNI_DEERFLOW_HOME=/app/deerflow-home`、`DF_OWNER_USER_ID`、`SQL_ANALYST_ENABLED`，并将 `OMNI_AI_TOKEN_TTL_SECONDS` 在启用 SQL 分析时调高至 `900`（须严格大于 `sql-analyst.timeout_seconds`） |

#### 2.3 DeerFlow 配置、会话委托开关与子智能体定义

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 修改 | `backend-core/src/main/java/com/datacollect/ai/gateway/DeerFlowSessionClient.java` | 在 `buildStreamPayload(...)` 中，当 `properties.isSqlAnalystEnabled()` 为 `true` 时，向 `context` 写入 `context.put("subagent_enabled", true)`（Ultra 模式），确保 DeerFlow 为主智能体挂载原生 `task` 工具；同步核对子智能体运行事件的 SSE 透传 |
| 修改 | `deploy/deerflow/config.yaml` | 1. 将 `sandbox.use` 配置为 `HybridLocalAioSandboxProvider`（`image: $SQL_SANDBOX_IMAGE`、`container_prefix`、`port: 8080`、`idle_timeout: 600`、`bash_command_timeout: 300`）。<br>2. 在 `tools` 中补齐沙箱执行工具（`write_file`、`str_replace`、`bash`，归属 `file:write` / `bash` 分组；主智能体 `tool_groups` 仍只保留 `file:read`）。<br>3. 新增 `subagents.custom_agents.sql-analyst`：<br>   - `model: inherit`、`max_turns: 50`、`timeout_seconds: 480`（严格小于 `OMNI_AI_TOKEN_TTL_SECONDS=900`）<br>   - `tool_groups`: `["file:read", "file:write", "bash"]`<br>   - `tools`: `["ls", "read_file", "write_file", "str_replace", "bash", "omni_platform__sql_list_datasources", "omni_platform__sql_describe_schema", "omni_platform__sql_query_readonly", "omni_platform__sql_export_to_workspace", "omni_platform__sql_publish_outputs"]`<br>   - `disallowed_tools`: `["task", "ask_clarification", "present_files"]`<br>   - `skills`: `["omni-sql-analyst"]`<br>   - `system_prompt`: 约束优先 SQL 下推聚合、先查 schema 再写 SQL、图表使用中文字体、报告必须列出完整只读 SQL 与数据口径 |
| 新增 | `integration/deerflow/agents/skills/omni-sql-analyst/SKILL.md` | 编写专属分析技能：<br>- 数据源发现与 PostGIS 元数据勘察流程<br>- SQL 下推聚合原则与大结果集导出阈值指引<br>- PostGIS 常用空间统计模式（`ST_Area`、`ST_Intersects`、`ST_Within`、坐标系核验）<br>- Matplotlib/Seaborn 中文绘图规范与 `/mnt/user-data/outputs/` 命名约定<br>- 透明报告格式（结论摘要 + 统计口径 + 可复现 SQL 清单 + 附件清单） |
| 修改 | `integration/deerflow/agents/data-governance.deerflow-agent.json` | 1. `allowed_subagents` 增加 `"sql-analyst"`（受 `prepare.py` 开关控制）。<br>2. 更新 `soul`：明确简单查表/单表统计仍直调 `datasource_*`；多表 JOIN、复杂聚合、PostGIS 空间统计、多步下钻、Pandas 统计或出图委派给 `sql-analyst`；重申禁止沙箱直连业务库 |
| 修改 | `deploy/deerflow/prepare.py` | 参照 `_upgrade_gis(user)` 模式，新增幂等升级函数 `_upgrade_sql_analyst(user)`：当 `SQL_ANALYST_ENABLED=true` 时，复制 `omni-sql-analyst` 到 `skills/custom`，在 `extensions_config.json` 启用该技能，并向 `data-governance` / `data-governance-private` 的 `config.yaml` 幂等追加 `allowed_subagents: ["sql-analyst"]`（使用 `.omni-sql-analyst-v1` 标记，不覆盖人工编辑） |
| 修改 | `deploy/deerflow/test_prepare.py` | 补充 `_upgrade_sql_analyst` 幂等性、开关关闭不修改、已有手工配置不被覆盖的单测 |

#### 2.4 阶段 2 验证清单与通过条件

1. 运行 `python3 -m unittest deploy/deerflow/test_prepare.py` 及 DeerFlow `pytest tests/test_subagent_declared_tool_policy.py`（补充 `tool_groups` 覆盖单测）。
2. 构建并启动 `deerflow-gateway`、`core-service` 与 `SqlSandbox` 镜像，发起普通问答与 `read_file` 文件读取 → 通过 `docker events` 确认**零 AIO 容器创建**。
3. 在 `/assistant` 发起简单问题（如“列出平台主库有哪些表”）→ 验证主智能体直接调用 `datasource_list_tables`，未触发 `sql-analyst`。
4. 在 `/assistant` 发起复杂分析问题（如“按地名分类统计 `dwd_place_standard` 各大类数量及占比，并计算平均空间覆盖范围”）→ 验证 `DeerFlowSessionClient` 开启 `subagent_enabled: true`，主智能体通过 `task` 委派 `sql-analyst`，子智能体能正常调用 `sql_*` 与 `bash`/`write_file`，最终回复透明展示执行的只读 SQL、口径与工具回执。

---

### 阶段 3：大结果集导出工作区 + MinIO 成果发布闭环

#### 3.1 数据库迁移（记录 SQL 分析产物与运行发布关系）

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 新增 | `backend-core/src/main/resources/db/migration/V30__sql_analysis_artifacts.sql` | 新建 `ai_sql_artifact`（`artifact_id`, `owner_id`, `conversation_id`, `thread_id`, `run_id`, `relative_path`, `file_name`, `mime_type`, `bucket`, `object_key`, `size_bytes`, `sha256`, `created_at`）及索引 `(conversation_id, created_at)`、`(run_id)`、唯一约束 `(run_id, relative_path)`，用于持久化保存子智能体发布的图表/CSV/报告引用，完全独立于 `ai_gis_job` 生命周期 |

#### 3.2 Core 工作区导出与 MinIO 发布服务

| 操作 | 文件路径 | 核心职责与实现要点 |
| --- | --- | --- |
| 修改 | `ai/sql/PostgisReadOnlySqlExecutor.java` | 实现流式导出 `exportCsv`（首期直接流式写出 UTF-8 CSV，严格校验 `maxRows` / `maxBytes`，防止大结果集占满 Core 堆内存；若超限则中断并清理临时文件；如需 Parquet 格式则复用 `pom.xml` 已内嵌的 `org.duckdb:duckdb_jdbc:1.1.3` 从 CSV 转换，不引入额外 Hadoop/Parquet 依赖） |
| 新增 | `ai/sql/SqlWorkspaceBridge.java` | 复用 `SandboxStagingService.locate(ctx)` 的会话归属校验逻辑（仅信任 `ctx.scopeRef()` + `ctx.ownerId()` 查 `ai_conversation.thread_id`，拒绝外部传入 `threadId`）：<br>- 将导出文件原子写入 `${OMNI_DEERFLOW_HOME}/users/{ownerUuid}/threads/{threadId}/user-data/workspace/sql_exports/{exportId}.{csv|parquet}`，按共享组（GID `1000`）设置目录 `0770`、文件 `0640`，保证 AIO 容器内 `gem(1000:1000)` 可读。<br>- 解析 `/mnt/user-data/outputs/` 下的待发布文件路径，执行路径穿越防护（canonical path 必须位于当前线程 `outputs` 目录内）与单文件/总大小上限校验（如单文件 50 MiB、单次运行总计 200 MiB） |
| 新增 | `ai/sql/SqlAnalysisArtifacts.java` | 参照 `GisArtifacts.java` 实现成果发布与鉴权下载：<br>- `publish(ToolCallContext ctx, List<String> paths)`：校验当前运行处于 `running` 状态，计算 SHA-256、流式上传至 MinIO（`sql-analysis-results/{conversationId}/{runId}/{fileName}`，禁止匿名读），幂等写入 `ai_sql_artifact`。<br>- `forRun(JdbcTemplate, UUID runId)` 与 `streamDownload(UUID artifactId, Long ownerId)`：供历史消息快照与前端鉴权预览/下载使用 |
| 修改 | `backend-core/src/main/resources/mcp/mcp-tools.json` & `governance/mcp/tools/SqlAnalysisTools.java` | 新增注册两个工具：<br>- `sql_export_to_workspace`（参数：`datasourceId?`, `sql`, `format` (`csv`/`parquet`), `fileName?`, `maxRows?`），返回沙箱相对路径（如 `sql_exports/sales_2026.csv`）、行数、列信息与前 5 行预览。<br>- `sql_publish_outputs`（参数：`paths: string[]`，相对于 `/mnt/user-data/outputs/`），返回已发布的 `artifacts` 列表（`artifactId`, `fileName`, `mimeType`, `sizeBytes`） |
| 修改 | `ai/conversation/ConversationService.java` & `ai/conversation/AiV2Controller.java` | 1. 在消息历史组装（同 `GisArtifacts.forRun` 位置）合并加载 `SqlAnalysisArtifacts.forRun(jdbc, runId)`，使已发布的 PNG/CSV/PDF/Markdown 报告直接以消息附件展示。<br>2. 新增鉴权下载/预览端点 `GET /api/ai/v2/sql-artifacts/{artifactId}/download`（校验 `owner_id` 与未删除会话，设置 `Content-Disposition` 与 `Content-Type`，PNG/PDF 支持内联预览） |

#### 3.3 前端最小适配（如有必要）

| 操作 | 文件路径 | 具体改动 |
| --- | --- | --- |
| 检查/微调 | `frontend-web/src/views/AiChatView.vue` & `frontend-web/src/components/`（附件渲染组件） | 确认消息附件列表已统一支持 `image/png` 内联缩略图预览与 `text/csv` / `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` 下载；若当前附件 URL 硬编码 `/gis-artifacts/`，扩展为按附件 `downloadUrl` 字段或类型路由到 `/api/ai/v2/sql-artifacts/{id}/download` |

#### 3.4 阶段 3 端到端验证清单

1. **大结果导出**：发起需要绘制趋势图或相关性分析的任务（返回 >1,000 行）→ 验证 `sql_export_to_workspace` 写入 `sql_exports/*.csv`，沙箱内 Pandas 正常读取且无权限错误。
2. **图表生成与发布**：验证 Matplotlib 渲染中文标题/坐标轴无乱码，写入 `/mnt/user-data/outputs/*.png` 并调用 `sql_publish_outputs` 上传 MinIO。
3. **历史回看与隔离**：停止并回收 AIO 沙箱容器后，刷新浏览器重新打开该会话 → PNG 图表仍可正常预览，CSV 仍可下载；使用其他普通账号访问该 `artifactId` 返回 `403`。
4. **路径穿越防护**：传入 `../../workspace/secret` 或不存在路径调用 `sql_publish_outputs` → 明确拒绝并返回 `400`/`403`。

---

### 阶段 4：多数据源方言扩展与稳定性验收（后续迭代）

| 步骤 | 具体内容 |
| --- | --- |
| **4.1 多方言只读执行器** | 基于阶段 1 已建立的 `ReadOnlySqlExecutor` 抽象，按业务优先级逐步新增 `MysqlReadOnlySqlExecutor`（`SET SESSION TRANSACTION READ ONLY` + `MAX_EXECUTION_TIME`）、`TrinoReadOnlySqlExecutor`（只读查询与 `information_schema` 元数据）、`OracleReadOnlySqlExecutor` / `DamengReadOnlySqlExecutor`，MCP 工具入参与 `sql-analyst` 子智能体配置无需变动 |
| **4.2 并发与容量治理** | 在 `deploy/deerflow/config.yaml` 复核 `subagent_runtime` 并发上限、`token_budget` 与 AIO 容器 CPU/内存限额（如单容器 `2 CPU / 4g RAM`），验证取消任务与超时中断时 AIO 容器及 Core JDBC 语句均能及时释放 |
| **4.3 回退预案验证** | 将 `SQL_ANALYST_ENABLED=false` 并重启 `core-service` 与 `deerflow-gateway`：新任务不再发现/调用 `sql_*` 工具，历史会话中已发布至 MinIO 的图表与 CSV 附件仍可正常预览下载（保留 `V30` 表与 MinIO 对象） |

---

## 五、关键风险与核对要点

1. **目录属主与权限（UID/GID 1000）**：AIO 1.11.0 默认以 `gem (1000:1000)` 执行命令，而 `core-service` 默认以 `root` 运行。`SqlWorkspaceBridge` 写入 `sql_exports/` 必须显式设置共享组 `1000` 与 `0770/0640` 权限，且禁止递归修改 DeerFlow 顶层 `workspace/` 或 `outputs/` 目录权限（遵循 [GIS.md](../deploy/deerflow/GIS.md) 实测经验）。
2. **防止 `sql-analyst` 越权调用其他治理写工具**：`subagents.custom_agents.sql-analyst.tools` 必须使用**显式白名单**，仅放行沙箱工具与 5 个 `omni_platform__sql_*` 工具，切勿设为 `null`（否则会继承主智能体的全部治理 MCP 工具）。
3. **令牌 TTL 与子智能体超时匹配**：`X-AI-Service-Token` 在整轮运行开始时一次性签发。必须保证 `OMNI_AI_TOKEN_TTL_SECONDS`（建议 `900` 秒）**严格大于** `sql-analyst.timeout_seconds`（建议 `480` 秒），避免子智能体在末尾调用 `sql_publish_outputs` 时触发 `401 TOKEN_EXPIRED`。
4. **DeerFlow `tool_search` 延迟工具兼容**：当前 `deploy/deerflow/config.yaml` 开启了 `tool_search.enabled: true`，需在阶段 2 联调时确认 `sql-analyst` 显式白名单中的 `omni_platform__sql_*` 工具是否能被直接激活或经 `tool_search` 正常发现，并在 `omni-sql-analyst` 技能中写入对应工具名线索。
5. **文档同步**：每阶段交付后同步更新 [CONTEXT.md](../CONTEXT.md) 中的能力基线与 [integration/deerflow/README.md](../integration/deerflow/README.md) 的模板说明。
