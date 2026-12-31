# 只读 SQL 数据分析能力增强设计方案

> 文档编号 32 · 结合 OmniFusion 本地代码现状与 `spring-ai-alibaba/DataAgent` 工程实现修订
>
> 关联文档：[30-只读SQL数据分析子智能体分阶段实施方案.md](./30-只读SQL数据分析子智能体分阶段实施方案.md)、[31-数据治理助手右侧面板优化设计方案.md](./31-数据治理助手右侧面板优化设计方案.md)

---

## 一、背景与设计原则

### 1.1 与 DataAgent 对比结论

| 维度 | OmniFusion 当前优势 | 本轮补齐方向 |
| :--- | :--- | :--- |
| **安全与合规** | 四层只读护栏（JSqlParser AST + 只读事务 + 双层脱敏 + 并发限流与审计），可直接面向生产库 | 与治理侧 `data_resource_column` + `DataMaskingEngine` 分层打通，堵住表达式列脱敏绕过 |
| **大数据与空间** | 5 万行流式 CSV/Parquet 导出、PostGIS 空间元数据与函数专项支持、MinIO 产物闭环 | 简单聚合（≤200 行）穿透子智能体边界直接落快照，由前端自动渲染交互式 ECharts 图表，免启沙箱 |
| **语义与寻表** | 实时直查物理库元数据，零同步延迟；已有 `data_resource` / `data_resource_column` / `profile_json` | 复用资产目录补齐双模式字段语义（手填枚举 / 外键表）、指标口径、样例值与大表索引；极简两步大库寻表 |
| **多库方言** | JDBC 驱动已打包在 `backend-core/pom.xml`，抽象接口已就绪 | 补齐 MySQL / Trino / 达梦 / Oracle 四类只读执行器与方言护栏（Hive 明确排除在本轮范围外） |

### 1.2 核心架构原则

1. **控制面与数据面严格隔离**：所有语义元数据与查询快照**仅存一份在 OmniFusion 平台元数据库（MetaDB）中**，通过 `data_resource` / `datasource_id` 逻辑关联，**绝不侵入任何业务库或外部被分析数据源**。
2. **一处维护、两处复用**：复用平台已有的 `data_resource`、`data_resource_column`、`profile_json` 及 `/service-dev` 数据资产目录，不另起孤立的 AI 知识库后台，实现治理元数据与 AI 分析语义共用同源。
3. **保持行业通用与工具集极简**：不写死具体业务表；**维持 `sql-analyst` 现有 5 个核心 MCP 工具不变**（不新增 `sql_lookup_semantics` 或 `sql_preflight_check` 工具），避免增加模型决策轮次与白名单同步维护面。
4. **对齐 `docs/31` 右侧面板信息架构**：交互式查询快照与正式交付产物（PNG/CSV/报告）分离，试探性查询不污染右侧“会话产物”列表。

---

## 二、模块一：前端 SQL 结果表格 + 自动 ECharts 交互式图表视图

### 2.1 真实数据链路约束（穿透 `sql-analyst` 子智能体边界）

经核查本地代码（`deploy/deerflow/config.yaml`、`ConversationService.java`、`Workspace.vue`、`Details.vue`、`panelData.ts`）：
- `sql_query_readonly` 在 DeerFlow **`sql-analyst` 子智能体内部**调用，主会话 SSE 流只记录主智能体的 `task(...)` 与子智能体最终 Markdown 文本，**不会把子智能体内部的 `sql_query_readonly` 原始 `rows` 透传到前端 `Activity.vue` / `Details.vue`**。
- 前端聊天主界面实际位于 `frontend-web/src/assistant/chat/Workspace.vue`（而非旧入口 `AiChatView.vue`），通过 `m.artifacts` 展示 `run_id` 绑定的结构化产物；且 `Details.vue` 当前只读 `data?.sql`，漏读了 `data?.executedSql`。

因此，必须走 **`backend-core` 按 `run_id` 持久化轻量查询快照** 的闭环方案（同 `SqlAnalysisArtifacts` 的跨子智能体穿透路径，但与正式文件产物隔离）：

### 2.2 轻量查询结果快照（`V31__sql_result_snapshots.sql`）

```sql
CREATE TABLE IF NOT EXISTS ai_sql_result_snapshot (
    snapshot_id       UUID PRIMARY KEY,
    owner_id          BIGINT NOT NULL,
    conversation_id   UUID NOT NULL,
    run_id            UUID NOT NULL,
    datasource_id     BIGINT NOT NULL,
    datasource_name   VARCHAR(128) NOT NULL DEFAULT '',
    dialect           VARCHAR(32) NOT NULL DEFAULT '',
    executed_sql      TEXT NOT NULL,
    columns_json      JSONB NOT NULL DEFAULT '[]',
    rows_json         JSONB NOT NULL DEFAULT '[]',        -- 仅存前 200 行且经脱敏后的结果
    chart_hint_json   JSONB NOT NULL DEFAULT '{}',
    row_count         INT NOT NULL DEFAULT 0,
    truncated         BOOLEAN NOT NULL DEFAULT FALSE,
    elapsed_ms        BIGINT NOT NULL DEFAULT 0,
    redacted_columns  JSONB NOT NULL DEFAULT '[]',
    notices_json      JSONB NOT NULL DEFAULT '[]',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_sql_snap_run ON ai_sql_result_snapshot (run_id, created_at);
CREATE INDEX IF NOT EXISTS idx_sql_snap_conv ON ai_sql_result_snapshot (conversation_id, created_at);
```

- **落库策略（过滤试探噪音，遵守 `docs/31`）**：
  - 在 `ReadOnlySqlService.queryReadOnly(...)` 成功执行后，若 `ctx.requestId()` 能解析为当前运行中的 `run_id`，且 `rows` 非空、SQL 非 `EXPLAIN`，将脱敏后的前 200 行快照写入 `ai_sql_result_snapshot`（单次运行最多保留最近 5 条有效查询快照，避免 `SELECT * LIMIT 3` 探查类刷屏；若某条快照 `recommendedType == 'table'` 且仅 ≤3 行探查样本，标记 `exploratory: true` 默认折叠）。
  - `ConversationService` 组装历史消息时，将 `ai_sql_result_snapshot` 加载到消息的 `sqlResults` 字段（**不混入 `m.artifacts` 的正式交付文件列表**，避免污染 `docs/31` 右侧“会话产物”区块）。
  - 同步提供鉴权读取接口 `GET /api/ai/v2/sql-snapshots/{snapshotId}`（校验 `owner_id` 与会话归属），用于历史会话点击展开详情。

### 2.3 后端零成本 `chartHint` 推断
在 `ReadOnlySqlService.queryReadOnly(...)` 中通过确定性规则生成 `chartHint`（耗时 <1ms，零额外 LLM Token）：
- 1 行且含 1~4 个纯数值列 → `recommendedType: "kpi"`
- 2~50 行且含时间列 + ≥1 数值列 → `recommendedType: "line"`（默认 X=首个时间列，Y=前 1~3 个数值列）
- 2~8 行且 1 个分类列 + 1 个非负数值列 → `recommendedType: "bar"`，同时在 `supportedTypes` 中提供 `"pie"`
- 2~50 行且含分类列 + ≥1 数值列 → `recommendedType: "bar"`
- 其余（宽表明细、纯文本、空间 GeoJSON 等） → `recommendedType: "table"`

### 2.4 前端可视化组件与接入位点
1. **新增 `frontend-web/src/components/SqlResultVisualizer.vue`**（基于已安装的 `echarts: ^6.1.0` 与 `ant-design-vue`）：
   - **纯前端列类型兜底**：无 `chartHint` 时扫描前 20 行自动识别维度列与数值列；
   - **顶部控制栏**：视图切换（`表格` / `柱状图` / `折线图` / `饼图` / `散点图`）、X 轴维度下拉、Y 轴数值多选、复制 SQL、导出 CSV（UTF-8 BOM）、导出图表 PNG（`chartInstance.getDataURL({ type: 'png', pixelRatio: 2 })`）；
   - **细节与透明度**：类目 > 15 自动启用 ECharts `dataZoom`；底部展示 `elapsedMs`、`rowCount`、截断提示、敏感列脱敏徽章与可折叠 `executedSql`。
2. **接入 `frontend-web/src/assistant/chat/Workspace.vue`**：
   - 在每条助手消息下方渲染 `m.sqlResults`：对 `recommendedType !== 'table'` 的快照直接内联展示紧凑版 `<SqlResultVisualizer :result="snap" :compact="true" />`（高度 240px），并提供“在右侧面板展开”按钮；探查类纯表格默认折叠为一行“查看 SQL 查询结果（N 行）”。
3. **更新 `frontend-web/src/assistant/chat/Details.vue` 与 `panelData.ts`**：
   - 修复 `Details.vue` 中 `source` 表达式为 `props.value.code || data?.executedSql || data?.sql || data?.script || ''`；
   - 详情视图检测到 `data?.executedSql && Array.isArray(data?.rows)` 时渲染完整版 `<SqlResultVisualizer :result="data" :compact="false" />`；
   - `panelData.ts` 保持右侧“会话产物”仅归类正式文件（`kind: 'gis' | 'sql'` 的 MinIO 文件），不把 `sqlResults` 快照混入产物计数。
4. **联动更新 `integration/deerflow/agents/skills/omni-sql-analyst/SKILL.md` & `deploy/deerflow/prepare.py`**：
   - Skill 中明确：普通聚合统计（TopN、分类占比、时间趋势，结果 ≤200 行）只需用 `sql_query_readonly` 输出规范列名（1 维度列 + 1~3 数值列），前端自动渲染交互式图表，**无需为简单柱状/折线图启动 AIO 沙箱画静态 PNG**；仅在多子图、统计学拟合/相关性、空间专题图或 >1,000 行明细分析时使用 `sql_export_to_workspace` + Python 沙箱。
   - 同步递增 `deploy/deerflow/prepare.py` 中 `_upgrade_sql_analyst` 的版本标记（如 `.omni-sql-analyst-v2`），确保已部署环境重启时自动刷新升级后的 `SKILL.md`。

---

## 三、模块二：多数据源方言只读执行器（MySQL / Trino / 达梦 / Oracle）

### 3.1 现状与范围边界
- `backend-core/pom.xml` 已打包 `mysql-connector-j`、`ojdbc8`、`DmJdbcDriver18`、`trino-jdbc`、`duckdb_jdbc` 与 `jsqlparser 5.2`；`DataSourceService.openJdbcConnection(info)` 已封装 `JdbcDataSourceAdapter`。
- **明确范围边界**：本轮覆盖 `POSTGRESQL/POSTGIS`、`MYSQL/MARIADB`、`TRINO/ICEBERG`、`DAMENG`、`ORACLE`；`JdbcDataSourceAdapter` 中包含的 **`HIVE` 暂不纳入本轮只读 SQL 分析范围**，`sql_list_datasources` 明确返回 `supported=false`。

### 3.2 抽取 `AbstractJdbcReadOnlySqlExecutor` 公共基类
将 `PostgisReadOnlySqlExecutor` 中的通用能力下沉至 `com.datacollect.ai.sql.AbstractJdbcReadOnlySqlExecutor implements ReadOnlySqlExecutor`：
- **基类统一承担**：`executeJson`（`setMaxRows(maxRows + 1)`、唯一列名生成、超长文本截断、分层脱敏调用）、`exportToFile`（流式 UTF-8 CSV、行数/字节上限控制、DuckDB 转 Parquet、临时文件清理）、异常转译、默认 Schema 逐级解析。
- **默认 Schema 统一解析链**（修复 `ConnInfo` 无 `schema()` 字段的问题，参考 DataAgent `OracleJdbcDdl`）：
  `filter.schema()` → `info.extraProps().get("schema")` → `conn.getSchema()` → 方言兜底（PG=`public`、MySQL=`info.databaseName()`、Oracle/达梦=`info.username().toUpperCase()`）。
- **子类仅实现 4 个方言钩子**：
  1. `openReadOnlyConnection(ConnInfo info, int timeoutSeconds)`
  2. `cleanupConnection(Connection conn)`（传统关系库 `rollback()`，无事务引擎 Trino 跳过）
  3. `formatDialectValue(Object rawVal, String typeName, Set<String> notices)`（**必须将非 PG 特有对象转为标准 Java 类型**，防止 Jackson 序列化失败：如 PostGIS `PGobject`、Oracle `oracle.sql.TIMESTAMP`/`CLOB`/`ROWID`、达梦 `dm.jdbc.driver.DmdbClob`/`DmdbBlob`、MySQL `BigInteger`）
  4. `describeSchema(ConnInfo info, SchemaFilter filter)`

### 3.3 四类新增方言实现规范与工程陷阱防护

| 执行器类 & `supports()` | 只读与超时保护（严格顺序） | 元数据视图与系统表过滤 | 方言危险函数与特殊陷阱 |
| :--- | :--- | :--- | :--- |
| **`MysqlReadOnlySqlExecutor`**<br>`MYSQL`, `MARIADB` | 1. 核对连接参数关闭 `allowMultiQueries=false`<br>2. `setAutoCommit(false)` + `setReadOnly(true)`<br>3. `SET SESSION TRANSACTION READ ONLY`<br>4. `SET SESSION MAX_EXECUTION_TIME = <ms>`<br>5. `finally rollback()` | `information_schema.TABLES`（`TABLE_ROWS`、`TABLE_COMMENT`）、`COLUMNS`、`KEY_COLUMN_USAGE`；过滤 `mysql`/`sys`/`information_schema`/`performance_schema` | 拦截 `load_file`、`sleep`、`benchmark`、`get_lock`、`release_lock`、`is_free_lock`；AST 拦截 `INTO OUTFILE` / `INTO DUMPFILE` / `LOCK IN SHARE MODE` |
| **`TrinoReadOnlySqlExecutor`**<br>`TRINO`, `ICEBERG` | **严禁调用 `setAutoCommit(false)` / `rollback()`**；设置 `st.setQueryTimeout(sec)` + `SET SESSION query_max_run_time = '<sec>s'` | `information_schema.tables`、`columns`（按 `catalog` + `schema` 过滤，跳过 `information_schema`）；`estimatedRows = -1` | 严格 AST 仅放行 `SELECT` / `WITH` / `EXPLAIN` |
| **`DamengReadOnlySqlExecutor`**<br>`DAMENG`, `DM`, `DM8` | 1. `setAutoCommit(false)`<br>2. **`SET TRANSACTION READ ONLY` 必须是事务第一条语句**（先于版本探测）<br>3. `st.setQueryTimeout(sec)`<br>4. `finally rollback()` | `ALL_TABLES`（`NUM_ROWS` 判空转 `-1`）、`ALL_TAB_COMMENTS`、`ALL_TAB_COLUMNS`、`ALL_COL_COMMENTS`、`ALL_CONSTRAINTS`；过滤 `SYS`/`SYSTEM`/`SYSAUX`/`CTISYS`/`SYSDBA` | 拦截 `sf_set_system_para_value`、`sp_set_para_value`、`dbms_lock.*`、`utl_file.*`、`utl_http.*`、`dbms_sql.*`；`DmdbClob` 转字符串并按上限截断 |
| **`OracleReadOnlySqlExecutor`**<br>`ORACLE` | 1. `setAutoCommit(false)`<br>2. **`SET TRANSACTION READ ONLY` 必须是事务第一条语句**<br>3. `st.setQueryTimeout(sec)`<br>4. `finally rollback()` | `ALL_TABLES`（`NUM_ROWS` 判空转 `-1`）、`ALL_TAB_COMMENTS`、`ALL_TAB_COLUMNS`、`ALL_COL_COMMENTS`、`ALL_CONSTRAINTS`/`ALL_CONS_COLUMNS`；过滤 `SYS`/`SYSTEM`/`CTXSYS`/`MDSYS`/`XDB` 等系统 Owner | 拦截 `dbms_lock.*`、`utl_file.*`、`utl_http.*`、`utl_tcp.*`、`utl_inaddr.*`、`dbms_pipe.*`、`dbms_scheduler.*`、`dbms_sql.*`；`CLOB`/`TIMESTAMP` 标准化转换 |

### 3.4 `ReadOnlySqlGuard` 方言升级
- 新增重载 `validateReadOnlySql(String rawSql, String dialect)`：先按通用规则校验单条只读 AST，再叠加方言黑名单（支持识别带包前缀的函数调用，如 `dbms_lock.sleep`、`utl_file.fopen`）及 MySQL `INTO OUTFILE`/`DUMPFILE` 拦截。
- `ReadOnlySqlService` 中调整为先 `resolveSource(datasourceId)` 获取 `dialect`，再调用 `guard.validateReadOnlySql(rawSql, dialect)`。

---

## 四、模块三：基于 `data_resource` 的轻量语义层（一处维护、两处复用）

### 4.1 复盘复用关系与最小增量表（`V32__sql_semantic_layer.sql`）

充分利用平台现有 `data_resource`（含 `profile_json` 画像）与 `data_resource_column`（含 `cn_name`、`sensitivity`、`default_mask_rule`），仅补齐缺失的 `schema_name`、字段值域/同义词、逻辑外键与指标词典：

```sql
-- 1. 补齐 schema_name（解决多 schema 同名表挂接冲突）与表级默认口径过滤
ALTER TABLE data_resource
    ADD COLUMN IF NOT EXISTS schema_name    VARCHAR(128) NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS default_filter TEXT NOT NULL DEFAULT '';

-- 存量 PostgreSQL/PostGIS 数据源回填默认 schema='public'
UPDATE data_resource r
SET schema_name = 'public'
FROM ds_datasource ds
WHERE r.datasource_id = ds.id
  AND UPPER(ds.ds_type) IN ('POSTGRESQL', 'POSTGIS')
  AND r.schema_name = '';

CREATE INDEX IF NOT EXISTS idx_data_resource_ds_schema_tbl
    ON data_resource (datasource_id, schema_name, table_name);

-- 2. 扩展字段同义词与值域模式（NONE / MANUAL 手填枚举 / FOREIGN_KEY 指定外键表）
ALTER TABLE data_resource_column
    ADD COLUMN IF NOT EXISTS synonyms          TEXT[] NOT NULL DEFAULT '{}',
    ADD COLUMN IF NOT EXISTS value_source_type VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS enum_values       JSONB;

-- 3. 表间逻辑关联（承接扫描自动发现的物理外键 + 字段配置同步的逻辑外键）
CREATE TABLE IF NOT EXISTS data_resource_relation (
    id                   BIGSERIAL PRIMARY KEY,
    datasource_id        BIGINT NOT NULL,
    source_resource_id   BIGINT NOT NULL REFERENCES data_resource(id) ON DELETE CASCADE,
    source_column        VARCHAR(128) NOT NULL,
    target_resource_id   BIGINT NOT NULL REFERENCES data_resource(id) ON DELETE CASCADE,
    target_column        VARCHAR(128) NOT NULL,
    target_label_column  VARCHAR(128),                           -- 可选：维表/码表展示名列
    join_type            VARCHAR(16) NOT NULL DEFAULT 'LEFT',
    cardinality          VARCHAR(16) NOT NULL DEFAULT 'N:1',
    source_type          VARCHAR(16) NOT NULL DEFAULT 'MANUAL',  -- PHYSICAL / MANUAL
    description          TEXT NOT NULL DEFAULT '',
    enabled              BOOLEAN NOT NULL DEFAULT TRUE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (source_resource_id, source_column, target_resource_id, target_column)
);

CREATE INDEX IF NOT EXISTS idx_res_rel_ds ON data_resource_relation (datasource_id) WHERE enabled;
CREATE INDEX IF NOT EXISTS idx_res_rel_src ON data_resource_relation (source_resource_id) WHERE enabled;
CREATE INDEX IF NOT EXISTS idx_res_rel_tgt ON data_resource_relation (target_resource_id) WHERE enabled;

-- 4. 业务指标口径词典
CREATE TABLE IF NOT EXISTS data_semantic_metric (
    id                    BIGSERIAL PRIMARY KEY,
    datasource_id         BIGINT,                                -- NULL 表示跨数据源通用口径
    metric_name           VARCHAR(128) NOT NULL,
    aliases               TEXT[] NOT NULL DEFAULT '{}',
    domain_category       VARCHAR(64) NOT NULL DEFAULT '',
    formula_sql           TEXT NOT NULL,
    filter_condition      TEXT NOT NULL DEFAULT '',
    related_resource_ids  BIGINT[] NOT NULL DEFAULT '{}',
    unit                  VARCHAR(32) NOT NULL DEFAULT '',
    description           TEXT NOT NULL DEFAULT '',
    enabled               BOOLEAN NOT NULL DEFAULT TRUE,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_sem_metric_res ON data_semantic_metric USING GIN (related_resource_ids) WHERE enabled;
```

### 4.2 字段语义与外键“双模式”交互（修复保存冲突与采样风险）

1. **抽屉主表保持整洁（`DataServiceDevView.vue`）**：
   - 保持现有 6 列（字段名、类型、中文名、敏感分级、脱敏规则、说明）布局不变，最右侧仅增加 1 列 **「语义/关联」摘要 + 「配置」按钮**（未配置显 `未设置`，手填显 `枚举(N项)`，外键显 `→ target_table.target_column`）。
2. **字段配置弹窗（手填枚举 vs 指定外键表二选一）**：
   - **同义词**：`a-select mode="tags"` 回车敲词。
   - **方式一：手填枚举（`MANUAL`）**
     - 动态键值对表格（`编码` | `业务含义` + 增删行，绝不手写 JSON）；
     - 提供 **「读取库中枚举值」** 按钮：调用 `GET /api/service/resources/{id}/columns/{col}/sample-values`。
     - **采样接口安全防护**：① 阻断 `L3`/`L4` 列及命中 `ReadOnlySqlGuard.isSensitiveColumn` 的列，防止明文泄露；② 强制只读事务 + 5s 超时 + 有界子查询采样（如 `SELECT DISTINCT col FROM (SELECT col FROM tbl WHERE col IS NOT NULL LIMIT 5000) t LIMIT 30`，按方言适配行数上限），防止千万级大表全表扫挂起。
   - **方式二：指定外键表及字段（`FOREIGN_KEY`）**
     - 三级联动下拉（无需手打表名列名）：目标表（同数据源）→ 关联字段（`target_column`）→ 可选展示名称字段（`target_label_column`，维表填写，普通关联留空）；基数与连接类型折叠为高级项（默认 `N:1` / `LEFT`）。
3. **统一保存生命周期（消除覆盖冲突）**：
   - 弹窗点击“确定”仅更新当前抽屉内存中的 `dictRows` 行状态并标记“待保存”徽标，由抽屉右上角 **「保存字典与脱敏配置」**（`PUT /api/service/resources/{id}/columns`）在同一事务内原子更新 `data_resource_column` 并同步 upsert/清理对应的单列 `data_resource_relation`，避免内外层保存互相覆盖或漏保存。
4. **冷启动减负**：
   - `POST /api/service/resources/scan`（`AssetCatalogLineageService`）同时写入 `schema_name`，并调用 JDBC `DatabaseMetaData.getImportedKeys(...)` 自动导入已有物理外键写入 `data_resource_relation`（`source_type = 'PHYSICAL'`）。

### 4.3 “两处复用”落地与分层防绕过脱敏

1. **治理与服务侧复用**：
   - 数据资产目录展示表/字段业务名、枚举说明、物理+逻辑关联关系与指标口径；
   - 开放网关（`OpenApiGatewayService`）、数据导出、数据推送继续消费 `data_resource_column.default_mask_rule`。
2. **AI 只读 SQL 分析侧复用**：
   - **`sql_describe_schema(includeColumns=true)` 自动合入语义与样例值**：
     - 查完物理表结构后，按 `(datasource_id, schema_name, table_name)`（兼容空 `schema_name`）批量读取本地 MetaDB 的 `data_resource`、`data_resource_column`、`data_resource_relation`、`data_semantic_metric`，合并返回表业务名、`defaultFilter`、字段同义词、枚举字典、外键关联（含维表展示列）与指标口径；
     - **零成本复用 `data_resource.profile_json`**（借鉴 DataAgent `sampleColumn`）：若目标表已做过画像分析，直接从 `profile_json` 中为非敏感文本/枚举列附带前 3~5 个高频样例值，降低日期格式、行政区划名、大小写猜错导致的 0 行查询。
   - **分层脱敏与防绕过（修正一刀切 `[REDACTED]` 缺陷）**：
     - **第一层（凭据强阻断）**：`ReadOnlySqlGuard` 现有显式凭据列（`password_enc`/`extra_props`/`password_hash`/`app_secret`）与密钥关键词列，一律 `[REDACTED]`；
     - **第二层（治理脱敏规则复用）**：对 `data_resource_column` 配置了 `default_mask_rule <> 'NONE'`（如 `PHONE`/`ID_CARD`/`EMAIL`/`NAME`/`BANK_CARD`）的非凭据业务列，**复用平台已有的 `DataMaskingEngine` 做掩码脱敏**（如 `138****1234`），既合规又保留分组/分析可读性；
     - **防表达式列绕过**：执行前由 `ReadOnlySqlGuard` 从 SQL AST 提取全部引用的源表；若源表在 `data_resource_column` 存在 `L4` / 凭据列且返回列 `ResultSetMetaData.getTableName()` 为空（例如被 `COALESCE`/`SUBSTRING`/CTE 包装），自动退化按源表敏感列名集合 + 输出列别名做二次核验并给出脱敏告警。

---

## 五、模块四：极简大库表召回与内联自检（不新增 MCP 工具）

### 5.1 极简两步大库表召回（仅扩展 `sql_describe_schema` 2 个可选参数）

保持 `sql-analyst` 工具数不变（维持现有 5 个工具），不引入 BM25 打分引擎、内存缓存或 `sql_lookup_semantics` 新工具，仅在现有 `sql_describe_schema` 上扩展：

- **新增可选入参**：
  - `includeColumns?: boolean`（默认 `true`，兼容现有调用）
  - `keyword?: string`（可选，模糊匹配物理表名、物理注释、`data_resource.display_name` 以及 `data_semantic_metric` 指标名/别名）
- **两步寻表工作流**：
  1. **看纯表目录（`includeColumns=false`）**：不查询列信息，单表仅返回极简四元组 `{schema, tableName, comment(优先取资产中文名), estimatedRows}`，上限放宽至 **300~500 张表**（约 3k~5k Token）；同时在返回体顺带附带 `matchedMetrics`（按 `keyword` 命中的指标口径与 `relatedTables`）。由 LLM 直接语义筛出 3~8 张目标表。
  2. **精查目标表结构（`includeColumns=true`）**：模型传入 `tableNames=[...]` 一次性拉取完整列定义、主键、SRID、语义信息（枚举、外键、口径、画像样例值）以及大表索引。
- **未命中早停规则（仅一条）**：
  - 带 `keyword` 未命中 → 去掉 `keyword` 调一次 `sql_describe_schema(includeColumns=false)` 看全库表目录（若未指定数据源，可查 `sql_list_datasources` 确认是否有其他库）；
  - 看完表目录仍无相关业务表 → **立即停止，严禁编造表名**，如实告知用户未找到相关表，并列出目录中最相近的 3~5 张表请用户确认。

### 5.2 零额外轮次的执行前自检（替代 `sql_preflight_check` 工具）

1. **查表顺带返回大表索引（省掉 `pg_indexes` 探测和 `EXPLAIN` 轮次）**：
   - 在 `sql_describe_schema(includeColumns=true)` 中，若某表 `estimatedRows > 500,000`，由各执行器顺带查询该表索引定义（PG 查 `pg_indexes`、MySQL 查 `information_schema.STATISTICS`、Oracle/达梦查 `ALL_IND_COLUMNS`）放入 `indexes` 字段，模型写 SQL 前即可按索引列组织 `WHERE` / `GROUP BY`。
2. **AST 静态提醒内联进 `sql_query_readonly` 的 `notices`**：
   - 复用 `ReadOnlySqlGuard` 解析好的 AST，不阻断执行、不增往返轮次，仅在命中以下情况时向返回体的 `notices` 追加提醒：
     - 目标表配置了 `data_resource.default_filter` 而 `WHERE` 未出现对应条件；
     - PostGIS 查询对 `SRID=4326` 的 `geometry` 直接调用 `ST_Area`/`ST_Distance` 而未转 `::geography` 或投影坐标；
     - 存在除法 `/` 但未包含 `NULLIF` 防除零保护。
3. **Skill 执行前 5 项自检清单**：
   - 固化在 `omni-sql-analyst/SKILL.md`：凡涉及 ≥2 表 JOIN、多层 CTE、占比/同比或空间关联，执行前核对 ① JOIN 基数是否引发 1:N 行膨胀（需先聚合再 JOIN）；② `LEFT JOIN` 过滤放 `ON` 还是 `WHERE`；③ 除法 `NULLIF` 防除零；④ PostGIS 坐标 SRID/单位；⑤ 是否遵守语义层默认过滤与枚举编码。

---

## 六、分阶段实施计划与完整联动清单

| 阶段 | 交付内容 | 核心改动文件（含联动项） | 验收标准 |
| :--- | :--- | :--- | :--- |
| **Step 1**<br>前端 SQL 交互式图表视图 | `V31__sql_result_snapshots.sql` + `chartHint` 推断 + `run_id` 快照持久化 + `SqlResultVisualizer.vue` + 修复 `Details.vue` + `Workspace.vue` 内联渲染 + Skill 与 `prepare.py` 升级标记 | `V31__sql_result_snapshots.sql`、`ReadOnlySqlService.java`、`ConversationService.java`、`AiV2Controller.java`、`SqlResultVisualizer.vue`、`Workspace.vue`、`Details.vue`、`panelData.ts`、`omni-sql-analyst/SKILL.md`、`deploy/deerflow/prepare.py` | `cd frontend-web && npm run build` & `cd backend-core && mvn test` 通过；`sql-analyst` 子智能体执行 TopN/趋势 SQL 后，**零 AIO 沙箱启动**即在消息区呈现可切换柱/折/饼图与 SQL 折叠展示，刷新历史会话仍可交互，且不污染右侧“会话产物”列表 |
| **Step 2**<br>多方言只读执行器 | 抽取 `AbstractJdbcReadOnlySqlExecutor` + MySQL / Trino / 达梦 / Oracle 4 个执行器 + 方言 Guard + JDBC 类型标准化 + Schema 解析链 | `ai/sql/AbstractJdbcReadOnlySqlExecutor.java`、`PostgisReadOnlySqlExecutor.java`、4 个方言执行器、`ReadOnlySqlGuard.java`、`ReadOnlySqlService.java`、`JdbcDataSourceAdapter.java`（核对 MySQL `allowMultiQueries=false`） | `cd backend-core && mvn test -Dtest=ReadOnlySqlGuard*,*ReadOnlySqlExecutorTest` 全通过；验证只读事务拦截写操作、系统 Schema 过滤、Oracle/达梦 `NUM_ROWS` 判空与 `CLOB`/`TIMESTAMP` 序列化、`HIVE` 返回 `supported=false` |
| **Step 3**<br>基于 `data_resource` 的轻量语义层 | `V32__sql_semantic_layer.sql` + `scan` 写入 `schema_name` 并自动导入物理外键 + 枚举安全采样接口 + `DataServiceDevView.vue` 字段双模式配置弹窗与原子保存 + `sql_describe_schema` 合入语义/画像样例 + 分层脱敏（复用 `DataMaskingEngine`）与防绕过 | `V32__sql_semantic_layer.sql`、`AssetCatalogLineageService.java`、`DataServiceController.java`、`ReadOnlySqlService.java`、`ReadOnlySqlGuard.java`、`DataServiceDevView.vue` | 在 `/service-dev` 验证字段“手填枚举（含采样与敏感列阻断）”与“指定外键表+展示列（原子保存同步 `data_resource_relation`）”；验证 `sql_describe_schema` 自动带出枚举、外键、口径与 `profile_json` 样例值；验证 `PHONE`/`NAME` 走 `DataMaskingEngine` 掩码且表达式包装 `L4` 列无法绕过脱敏 |
| **Step 4**<br>极简大库表召回与内联自检 | `sql_describe_schema` 扩展 `includeColumns`、`keyword`、`matchedMetrics` 与大表 `indexes` + `sql_query_readonly` 内联 AST `notices` + 更新 Skill 与 `mcp-tools.json` | `ReadOnlySqlExecutor.java`、`AbstractJdbcReadOnlySqlExecutor.java`、各方言实现、`ReadOnlySqlService.java`、`SqlAnalysisTools.java`、`mcp-tools.json`、`omni-sql-analyst/SKILL.md`、`deploy/deerflow/prepare.py` | 验证 `includeColumns=false` 单次返回 300+ 表纯目录与命中指标且体积可控；未命中时退化浏览目录或透明止损；千万级大表 `includeColumns=true` 自动带回 `indexes` |
