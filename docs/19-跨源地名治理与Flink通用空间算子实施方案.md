# 跨源地名数据治理重设计方案与零上下文实施规范（通用算子 + Flink 存算分离版）

> **文档定位**：本文档为**自包含、零会话上下文依赖**的工程实施蓝图。任何开发者或 AI Agent 在没有任何历史对话记忆的前提下，仅凭本文档与宿主机现有代码库即可独立完成从基础设施、Flink 通用空间算子、千万级 GeoNames/OSM 跨源融合治理、ES+OpenAPI 发布到 ContiNew `/battleGround` 地图展示的全链路开发与验收。

---

## 1. 目标、红线约束与双工程环境基线

### 1.1 业务目标
以当前宿主机已收录的 **GeoNames 全球地名数据包** 与 **OSM 中国区域 PBF 数据包** 为存量基础，在不破坏 ContiNew 现有地名功能的前提下，最大化复用 `/opt/workspace/2026/1`（「网络数据采集与治理模块」1.1、1.3、1.4、1.5、1.6），构建一套 **通用文件流式接入 → Apache Flink 分布式处理整合与抽稀 → 异常质检与填报/爬虫闭环 → ES + Open-API 网关发布 → ContiNew `/battleGround` 融合地图展示** 的完整体系。

### 1.2 四条架构红线（严禁违反）
1. **ContiNew 零库表侵入、零后台菜单侵入**：
   - 完整保留 `/opt/workspace/continew` 现有的 `open_place_*`、`data_asset*`、`gis_place_name_data` 表、`place-service` 容器、后台菜单及 `/battleGround` 现有的「开放地名 (`OpenPlaces.vue`)」组件。
   - **严禁在 ContiNew 的 PostgreSQL (`continew_admin`) 中新建任何表或修改现有表**。ContiNew 仅新增 Java 无状态薄代理接口与 `/battleGround` 前端图层/搜索切换。
2. **`2026/1` 治理平台 100% 行业通用性**：
   - **严禁在 `2026/1` 算子注册表或执行引擎中硬编码任何 `geonames_*` / `osm_*` 业务专用算子**。
   - 平台仅提供通用的文本/压缩流输入（`csv_input`）、通用空间矢量文件输入（`spatial_file_input`）及通用第 9 大类「空间计算 (`SPATIAL`)」算子组；地名分类映射与融合逻辑全部通过**维表数据 + 通用画布 DAG JSON 配置**表达。
3. **存算分离（Flink 卸载 PostGIS 压力）**：
   - 500 行画布即时试跑（`dryRun=true`）走 `backend-core` 内嵌 DuckDB；正式运行（`dryRun=false`）由通用 `FlinkDagCompiler` 编译提交至 **Apache Flink 1.20**（一期单机版验证，支持直接横向扩容 TaskManager 构建分布式集群）。
   - `dc-postgres`（PostGIS）不承担千万级清洗、大表 JOIN 与空间邻近计算，仅承担批量落库与线上毫秒级索引查询。
4. **严格 `1:1` 同行双几何模型 + ES 原生拼音**：
   - **不预计算静态内部锚点、不按网格切分产生 `1:N` 子记录**。由 Flink 保拓扑抽稀算子（`spatial_simplify`）在同一条记录上生成 `geom_simplified`（与高精度原生 `geom` 同行存储），视窗查询直接基于 `GIST(geom_simplified)` 做空间相交匹配。
   - **不设 `pinyin_convert` 算子、数据库不存冗余拼音列**。全拼、首字母简拼与多音字（如“重庆/厦门/长春”）完全交由 `dc-elasticsearch` 的 `analysis-pinyin` 插件在索引层通过子字段完成。

---

### 1.3 双工程路径、端口与凭据现状表

| 项目维度 | 2026/1 数据采集与治理平台 | ContiNew GIS 平台 |
|---|---|---|
| **工程根目录** | `/opt/workspace/2026/1` | `/opt/workspace/continew` |
| **后端源码目录** | `/opt/workspace/2026/1/backend-core` (`com.datacollect.*`, Spring Boot 3.3.5, JDK 17) | `/opt/workspace/continew/backend/continew-giscenter` (`top.continew.admin.giscenter.*`, Spring Boot 3.4, JDK 17) |
| **Python 引擎目录** | `/opt/workspace/2026/1/python-engine` (FastAPI, `:18000 -> 8000`) | `/opt/workspace/continew/place-service` (保持现状不动) |
| **前端源码目录** | `/opt/workspace/2026/1/frontend-web` (Vue 3.5 + Ant Design Vue 4 + AntV X6) | `/opt/workspace/continew/frontend` (Vue 3 + Arco Design + Cesium) |
| **Compose 编排文件** | `/opt/workspace/2026/1/deploy/docker-compose.yml` | `/opt/workspace/continew/docker-compose.yml` |
| **Web / API 端口** | Web `127.0.0.1:18080` / Java API `127.0.0.1:18081` | Nginx `:9932` / Java API `:9931` |
| **PostgreSQL** | 容器 `dc-postgres` (`:15432->5432`), 库 `datacollect`, 账号 `dcadmin` / `DcAdmin@2026` | 容器 `postgis` (`:5432->5432`), 库 `continew_admin`（**只读不改**） |
| **MinIO 对象存储** | 容器 `dc-minio` (`:19000->9000`), 账号 `dcminio` / `DcMinio@2026`, 默认桶 `datacollect-files` | 无（不涉及） |
| **国密与内部令牌** | `DC_INTERNAL_TOKEN=dc-internal-secret-2026`, `DC_SM4_KEY=0123456789abcdeffedcba9876543210` | 沿用现有 Sa-Token 配置 |
| **宿主机硬件预算** | 12 核 CPU / 总内存 14 GiB（空闲约 6.3 GiB）/ NVMe 剩余磁盘 ~131 GB；所有新增容器必须严格限制内存上限 | — |

---

### 1.4 存量原始数据文件与分类规则提取位置

所有存量原始文件已存在于宿主机的 Docker 卷 `continew_open-place-originals`（宿主机物理路径 `/var/lib/docker/volumes/continew_open-place-originals/_data/`，或通过 `docker cp open-place-service:/service/data/originals/...` 提取）：

| 数据用途 | 容器内路径 (`/service/data/originals/...`) | 原始文件名 | 大小 | 说明 |
|---|---|---|---|---|
| **GeoNames 全球主包** | `governance/6677183abb854f0ab3bc20a312561eb5.zip` | `allCountries.zip` | 403 MB | 解压后为 `allCountries.txt` (1.79 GB, 13,483,856 行, 19 列 TSV) |
| **GeoNames 多语别名包** | `governance/74ab6709d95b4841bb36f5d059f7ff96.zip` | `alternateNamesV2.zip` | 196 MB | TSV，含 `alternateNameId, geonameid, isolanguage, alternate_name, isPreferredName, isShortName, isColloquial, isHistoric` |
| **GeoNames 一级行政码** | `governance/b789707de5d247f18ea5b46ac0db8928.txt` | `admin1CodesASCII.txt` | 149 KB | 4 列 TSV (`code, name, nameAscii, geonameId`) |
| **GeoNames 二级行政码** | `governance/cfe80ce70e1e43c0b6d521b188dffb02.txt` | `admin2Codes.txt` | 2.3 MB | 4 列 TSV (`code, name, nameAscii, geonameId`) |
| **OSM 中国全量快照** | `governance/c946f683e8694b01a9ba53f65473e8f9.pbf` | `china-261112.osm.pbf` | 1.63 GB | 备选同源快照：`governance/2dea63f03b2542a8826efbd03f92674f.pbf` (`china-261027.osm.pbf`, 1.61 GB) |
| **冒烟测试小样本（推荐先跑）** | `de58cadda04e463a8dc003bc833e5757.txt`<br>`482fdcafaeed475eb7458f91bfe8561e.pbf` | `CN.txt`<br>`fujian-261025.osm.pbf` | 127 MB<br>41 MB | 全量跑批前先用福建 PBF + 中国 TXT 在 1 分钟内验证全链路 |

**已核定分类规则源文件（用于生成数据库维表种子，只读引用）**：
- 679 个 GeoNames 细码与 13 大类映射表：`/opt/workspace/continew/place-service/importers/governance_categories_v2.txt`
- OSM 标签匹配优先级、状态提取与冲突判定逻辑参考：`/opt/workspace/continew/place-service/importers/governance_v2.py` 与 `governance_osm.py`

---

## 2. 基础设施扩展与容器编排规范（`2026/1`）

修改 `/opt/workspace/2026/1/deploy/docker-compose.yml`，新增以下 3 个容器服务，并放宽大文件上传限制：

### 2.1 新增容器配置清单

1. **`dc-elasticsearch`（复用本机已有镜像构建逻辑 `/opt/workspace/continew/elasticsearch/Dockerfile`）**
   - 镜像：`continew-elasticsearch:9.1.4`（已内置 `analysis-ik` 9.1.4 与 `analysis-pinyin` 9.1.4，无需外网重下；若构建新标签可命名为 `dc-demo/elasticsearch:9.1.4`）
   - 端口：`19200:9200`
   - 环境变量：`discovery.type=single-node`、`xpack.security.enabled="true"`、`xpack.security.http.ssl.enabled="false"`、`ELASTIC_PASSWORD=${ELASTICSEARCH_PASSWORD:-DcElastic@2026}`、`ES_JAVA_OPTS=-Xms1g -Xmx1g`
   - 卷：`dc_es_data:/usr/share/elasticsearch/data`

2. **`dc-flink-jobmanager`（单机版主节点，后续可直接扩展分布式）**
   - 基础镜像：`flink:1.20-java17`
   - 命令：`jobmanager`
   - 端口：`127.0.0.1:18082:8081`
   - 挂载卷：
     - `./flink-usrlib:/opt/flink/usrlib:ro`（存放纯 Java 空间与通用算子插件 Fat-JAR `dc-flink-operators.jar` 及 `flink-s3-fs-hadoop` 插件）
     - `dc_flink_tmp:/tmp/flink-io`
   - `FLINK_PROPERTIES`：
     ```properties
     jobmanager.rpc.address: dc-flink-jobmanager
     jobmanager.memory.process.size: 768m
     rest.flamegraph.enabled: true
     execution.batch-shuffle-mode: ALL_EXCHANGES_BLOCKING
     s3.endpoint: http://minio:9000
     s3.access-key: dcminio
     s3.secret-key: DcMinio@2026
     s3.path.style.access: true
     ```

3. **`dc-flink-taskmanager`（单机版工作节点；未来分布式扩容仅需增加该服务副本或跨机部署）**
   - 基础镜像：`flink:1.20-java17`
   - 命令：`taskmanager`
   - 挂载卷：同 `jobmanager`（共享 `./flink-usrlib` 与大容量 NVMe 溢写目录 `dc_flink_tmp:/tmp/flink-io`）
   - `FLINK_PROPERTIES`：
     ```properties
     jobmanager.rpc.address: dc-flink-jobmanager
     taskmanager.numberOfTaskSlots: 4
     taskmanager.memory.process.size: 2048m
     taskmanager.memory.managed.fraction: 0.45
     io.tmp.dirs: /tmp/flink-io
     s3.endpoint: http://minio:9000
     s3.access-key: dcminio
     s3.secret-key: DcMinio@2026
     s3.path.style.access: true
     ```
   - 说明：`flink:1.20` 容器启动脚本中确保将 `/opt/flink/opt/flink-s3-fs-hadoop-*.jar` 软链或复制到 `/opt/flink/plugins/s3-fs-hadoop/`，以激活 `s3a://` 直读 MinIO。

### 2.2 大文件流式上传与本地快速注册支持
- 在 `/opt/workspace/2026/1/frontend-web/nginx.conf` 与 `deploy/nginx/` 中设置：`client_max_body_size 4096m; proxy_request_buffering off;`。
- 在 `/opt/workspace/2026/1/backend-core/src/main/resources/application.yml` 中设置：
  ```yaml
  spring:
    servlet:
      multipart:
        max-file-size: 4GB
        max-request-size: 4GB
  dc:
    flink:
      rest-url: ${FLINK_REST_URL:http://dc-flink-jobmanager:8081}
      usrlib-jar: /opt/flink/usrlib/dc-flink-operators.jar
  ```
- 在 `FileResourceService.java` 中：
  1. `putObject` 流式分片大小指定为 `16 * 1024 * 1024` (`stream(is, file.getSize(), 16777216)`)，避免未知长度流在内存中缓冲；
  2. 新增管理员接口 `POST /api/files/register-local`（参数：`localPath`、`folderPath`），允许将服务器本地已有的 GB 级原件通过 `Files.newInputStream` 直传 MinIO 并写入 `ds_file_resource`，免去浏览器二次上传耗时。

---

## 3. 数据库迁移与表结构设计（`2026/1` `dc-postgres`）

当前 `/opt/workspace/2026/1/backend-core/src/main/resources/db/migration/` 最新版本为 `V11__shared_workspace_actor.sql`。新建 **`V12__flink_spatial_and_place_governance.sql`**，启用 PostGIS 并创建以下维表与分层业务表：

```sql
-- V12__flink_spatial_and_place_governance.sql
CREATE EXTENSION IF NOT EXISTS postgis;

-- 1. ETL 流水线表与真实任务执行日志表扩展 (注意：平台实际运行实例表为 task_instance 与 task_node_log)
ALTER TABLE etl_pipeline
    ADD COLUMN IF NOT EXISTS engine_mode VARCHAR(16) NOT NULL DEFAULT 'AUTO'; -- AUTO | FLINK | LOCAL

ALTER TABLE task_instance
    ADD COLUMN IF NOT EXISTS engine_used     VARCHAR(16) DEFAULT 'LOCAL',
    ADD COLUMN IF NOT EXISTS flink_job_id    VARCHAR(64),
    ADD COLUMN IF NOT EXISTS reconcile_json  JSONB NOT NULL DEFAULT '{}'::jsonb;

ALTER TABLE task_node_log
    ADD COLUMN IF NOT EXISTS quarantined_rows BIGINT NOT NULL DEFAULT 0;

CREATE UNIQUE INDEX IF NOT EXISTS uk_task_node_log_inst_node ON task_node_log (instance_id, node_id);

-- 2. 地名统一分类维表 (13 大类 + 标准细类，导入 governance_categories_v2.txt 全部 679 条映射)
CREATE TABLE IF NOT EXISTS dim_place_category_v2 (
    source_scheme       VARCHAR(16)  NOT NULL, -- 'GEONAMES'
    raw_code            VARCHAR(64)  NOT NULL, -- 如 'H.LK', 'P.PPLA', 'S.RSTNQ'
    category_group      VARCHAR(64)  NOT NULL, -- 13 大类中文名，如 '自然水文'
    category_code       VARCHAR(64)  NOT NULL, -- 标准细类编码，如 'lake'
    category_name       VARCHAR(64)  NOT NULL, -- 标准细类中文名，如 '湖泊'
    default_status      VARCHAR(16)  NOT NULL DEFAULT 'active', -- active | historical | abandoned | destroyed
    display_tier        SMALLINT     NOT NULL DEFAULT 6 CHECK (display_tier BETWEEN 1 AND 6),
    extra_role          VARCHAR(64),           -- 如历史首都角色等附加特征
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0, -- 跨源空间关联允许最大距离(米)
    PRIMARY KEY (source_scheme, raw_code)
);

-- 3. OSM 标签分类优先级规则维表
CREATE TABLE IF NOT EXISTS dim_osm_tag_rule_v2 (
    rule_id             SERIAL PRIMARY KEY,
    priority            INT          NOT NULL, -- 数值越小优先级越高（复合具体标签优先于宽泛标签）
    tag_key_1           VARCHAR(64)  NOT NULL, -- 如 'natural'
    tag_val_1           VARCHAR(64)  NOT NULL, -- 如 'water' ('*' 表示任意非空值)
    tag_key_2           VARCHAR(64),           -- 可选复合标签键，如 'water'
    tag_val_2           VARCHAR(64),           -- 可选复合标签值，如 'reservoir'
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    default_status      VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL DEFAULT 6 CHECK (display_tier BETWEEN 1 AND 6),
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0
);

-- 4. 质检门禁异常隔离表 (联动 1.4 表单填报认领纠偏)
CREATE TABLE IF NOT EXISTS dq_place_quarantine (
    id                  BIGSERIAL PRIMARY KEY,
    run_instance_id     BIGINT,
    source_type         VARCHAR(32)  NOT NULL, -- 'geonames' | 'osm' | 'spider'
    source_id           VARCHAR(128),
    record_locator      VARCHAR(255),          -- 文件名:行号 或 node/way/relation:ID
    raw_name            TEXT,
    error_codes         VARCHAR(255) NOT NULL, -- 如 'MISSING_NAME,INVALID_GEOM'
    raw_payload         JSONB        NOT NULL DEFAULT '{}'::jsonb,
    remediation_status  VARCHAR(16)  NOT NULL DEFAULT 'PENDING', -- PENDING | CLAIMED | FIXED | IGNORED
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_dq_place_quarantine_status ON dq_place_quarantine (remediation_status, source_type);

-- 5. 人工填报补录与纠偏审核落地表 (1.4 数据填报目标表) + 爬虫增量落地表 (1.3 爬虫目标表)
CREATE TABLE IF NOT EXISTS ods_place_manual (
    id                  BIGSERIAL PRIMARY KEY,
    source_id           VARCHAR(128) UNIQUE NOT NULL, -- 如 'manual:<uuid>' 或纠偏原 'geonames:12345'
    origin_quarantine_id BIGINT,
    name_zh             VARCHAR(512) NOT NULL,
    primary_name        VARCHAR(512) NOT NULL,
    aliases             JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    object_status       VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL DEFAULT 6,
    lon                 DOUBLE PRECISION NOT NULL,
    lat                 DOUBLE PRECISION NOT NULL,
    properties          JSONB        NOT NULL DEFAULT '{}'::jsonb,
    audit_status        VARCHAR(16)  NOT NULL DEFAULT 'APPROVED',
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS ods_place_spider_delta (
    id                  BIGSERIAL PRIMARY KEY,
    source_type         VARCHAR(32)  NOT NULL DEFAULT 'geonames',
    source_id           VARCHAR(128) NOT NULL,
    action_type         VARCHAR(16)  NOT NULL DEFAULT 'UPSERT', -- UPSERT | DELETE
    raw_payload         JSONB        NOT NULL,
    fetched_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    processed           BOOLEAN      NOT NULL DEFAULT FALSE
);

-- 6. DWD 统一标准地名表 (保留各来源独立身份，同行存储原生几何与保拓扑抽稀几何)
CREATE TABLE IF NOT EXISTS dwd_place_standard (
    std_id              UUID         PRIMARY KEY, -- UUIDv5(source_type + ':' + source_id) 确定性生成以保障幂等
    source_type         VARCHAR(32)  NOT NULL,    -- 'geonames' | 'osm' | 'manual'
    source_id           VARCHAR(128) NOT NULL,
    name_zh             VARCHAR(512),             -- 优选中文名 (若无中文则为 NULL)
    primary_name        VARCHAR(512) NOT NULL,    -- 来源原主名
    display_name        VARCHAR(512) NOT NULL,    -- COALESCE(name_zh, primary_name)
    aliases             JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    object_status       VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL CHECK (display_tier BETWEEN 1 AND 6),
    geom_kind           VARCHAR(16)  NOT NULL CHECK (geom_kind IN ('point', 'line', 'area')),
    match_max_dist_m    DOUBLE PRECISION NOT NULL DEFAULT 500.0,
    country_code        VARCHAR(8),
    admin1_code         VARCHAR(32),
    admin2_code         VARCHAR(64),
    population          BIGINT,
    elevation           INT,
    raw_category        VARCHAR(128),
    record_locator      VARCHAR(255),
    extra_attributes    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    geom                geometry(Geometry, 4326) NOT NULL,
    geom_simplified     geometry(Geometry, 4326) NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (source_type, source_id)
);
CREATE INDEX IF NOT EXISTS idx_dwd_place_source_cat ON dwd_place_standard (source_type, category_group, object_status);
CREATE INDEX IF NOT EXISTS idx_dwd_place_geom_simp  ON dwd_place_standard USING GIST (geom_simplified);

-- 7. DWS 蓝绿双物理槽表与跨库统一发布状态指针 (解决换配唯一键冲突、旧单源幽灵残留及 PG/ES 跨库读写撕裂)
-- 每次全量/重融合发布始终 TRUNCATE 并 COPY 写入非活跃槽 (inactive slot)，经对账校验后在同一 PG 事务内切换视图与 active_es_index
CREATE TABLE IF NOT EXISTS dws_place_publication_state (
    singleton_id        SMALLINT     PRIMARY KEY DEFAULT 1 CHECK (singleton_id = 1),
    publish_version     BIGINT       NOT NULL DEFAULT 0,
    active_slot         CHAR(1)      NOT NULL DEFAULT 'A' CHECK (active_slot IN ('A', 'B')),
    active_es_index     VARCHAR(128) NOT NULL DEFAULT '',
    dwd_source_count    BIGINT       NOT NULL DEFAULT 0,
    cross_link_count    BIGINT       NOT NULL DEFAULT 0,
    fused_total_count   BIGINT       NOT NULL DEFAULT 0,
    published_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
INSERT INTO dws_place_publication_state (singleton_id, publish_version, active_slot, active_es_index)
VALUES (1, 0, 'A', '') ON CONFLICT (singleton_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS dws_place_cross_link_slot_a (
    link_id             UUID         PRIMARY KEY,
    osm_std_id          UUID         NOT NULL UNIQUE REFERENCES dwd_place_standard(std_id) ON DELETE CASCADE,
    geonames_std_id     UUID         NOT NULL UNIQUE REFERENCES dwd_place_standard(std_id) ON DELETE CASCADE,
    osm_source_id       VARCHAR(128) NOT NULL,
    geonames_source_id  VARCHAR(128) NOT NULL,
    category_group      VARCHAR(64)  NOT NULL,
    matched_name        VARCHAR(512) NOT NULL,
    distance_meters     DOUBLE PRECISION NOT NULL,
    match_score         DOUBLE PRECISION NOT NULL,
    linked_at           TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE TABLE IF NOT EXISTS dws_place_cross_link_slot_b (LIKE dws_place_cross_link_slot_a INCLUDING ALL);

CREATE TABLE IF NOT EXISTS dws_place_fused_slot_a (
    id                  UUID         PRIMARY KEY, -- 融合记录取 UUIDv5('fused:' + osm_source_id + ':' + geonames_source_id)，单源记录直接复用 std_id
    display_name        VARCHAR(512) NOT NULL,
    name_zh             VARCHAR(512),
    primary_name        VARCHAR(512) NOT NULL,
    aliases             JSONB        NOT NULL DEFAULT '[]'::jsonb,
    category_group      VARCHAR(64)  NOT NULL,
    category_code       VARCHAR(64)  NOT NULL,
    category_name       VARCHAR(64)  NOT NULL,
    object_status       VARCHAR(16)  NOT NULL DEFAULT 'active',
    display_tier        SMALLINT     NOT NULL CHECK (display_tier BETWEEN 1 AND 6),
    source_mode         VARCHAR(16)  NOT NULL CHECK (source_mode IN ('fused', 'geonames', 'osm', 'manual')),
    is_fused            BOOLEAN      NOT NULL DEFAULT FALSE,
    geom_kind           VARCHAR(16)  NOT NULL CHECK (geom_kind IN ('point', 'line', 'area')),
    country_code        VARCHAR(8),
    admin1_code         VARCHAR(32),
    admin2_code         VARCHAR(64),
    population          BIGINT,
    elevation           INT,
    bbox_min_lon        DOUBLE PRECISION NOT NULL,
    bbox_min_lat        DOUBLE PRECISION NOT NULL,
    bbox_max_lon        DOUBLE PRECISION NOT NULL,
    bbox_max_lat        DOUBLE PRECISION NOT NULL,
    linked_sources      JSONB        NOT NULL DEFAULT '{}'::jsonb,
    geom                geometry(Geometry, 4326) NOT NULL,
    geom_simplified     geometry(Geometry, 4326) NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_dws_fused_a_geom_simp   ON dws_place_fused_slot_a USING GIST (geom_simplified);
CREATE INDEX IF NOT EXISTS idx_dws_fused_a_tier_status ON dws_place_fused_slot_a (object_status, display_tier, source_mode);

CREATE TABLE IF NOT EXISTS dws_place_fused_slot_b (LIKE dws_place_fused_slot_a INCLUDING ALL);

-- 线上 API 固定查询稳定视图（切版时通过单事务 CREATE OR REPLACE VIEW 指向新活跃槽）
CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM dws_place_cross_link_slot_a;
CREATE OR REPLACE VIEW v_dws_place_fused      AS SELECT * FROM dws_place_fused_slot_a;
```

---

## 4. 平台通用算子扩展与 Flink 引擎实现规范（`2026/1`）

### 4.1 工程模块组织
在 `/opt/workspace/2026/1/` 下新建独立 Maven 模块 `flink-operators/`（编译产出 Shade Fat-JAR 输出至 `deploy/flink-usrlib/dc-flink-operators.jar`，注意 `flink-table-api-java-bridge`、`flink-streaming-java`、`flink-clients` 设为 `provided` 避免与集群类加载冲突，打入 `org.locationtech.jts:jts-core:1.20.0`、`org.geotools:gt-shapefile`/`gt-geojson`、`de.topobyte:osm4j-pbf`、`org.mapdb:mapdb`、`org.postgresql:postgresql`）：

```text
/opt/workspace/2026/1/
├── flink-operators/                     # 新增：通用 Flink IO / JTS 空间 / 质量门禁执行算子包
│   ├── pom.xml
│   └── src/main/java/com/datacollect/flink/
│       ├── DcFlinkBatchJobMain.java     # Flink REST 提交入口 main(String[] args)，接收序列化 JobSpec JSON
│       ├── io/
│       │   ├── GenericCsvArchiveSource.java   # 支持自定义分隔符、无表头列名、ZIP/GZ 内成员流式读取
│       │   ├── SpatialFileSource.java         # GeoTools (GeoJSON/SHP/GPKG) + osm4j (PBF + MapDB 临时盘节点索引)
│       │   ├── PostgresCopyUpsertSink.java    # JDBC 批量 / COPY + ON CONFLICT UPSERT + WKB ST_GeomFromWKB
│       │   └── EsStreamingBulkSink.java       # 分批 _bulk 写入 + 完成后原子切换 ES Alias
│       ├── spatial/
│       │   ├── JtsSpatialFunctions.java       # MakePoint / ValidateAndFix / SimplifyTopologyPreserving
│       │   ├── GeoHashGridBucketer.java       # 严格同级网格精确求交多桶发射(折线逐段+多边形扫描线预筛) + 右流单点单桶发射
│       │   └── DistributedSpatialJoinExecutor.java # 分区 Join + PreparedGeometry 精筛 + 连通分量二分图全局最优 1:1 消歧
│       └── quality/
│           └── FlinkQualityGateFunction.java  # 主流放行 + SideOutput 异常隔离流 + Accumulator 统计评分
└── backend-core/src/main/java/com/datacollect/etl/
    ├── OperatorRegistry.java            # 注册升级 IO 算子与第 9 大类 SPATIAL 算子
    ├── DuckDbEtlEngine.java             # 同步补齐 Local 500 行试跑对新通用算子的支持
    └── flink/
        ├── FlinkDagCompiler.java        # 将 DagDefinition 校验并转换为 Flink JobSpec JSON
        └── FlinkRestClient.java         # 调用 Flink REST API (:8081) 提交作业、轮询状态与节点读写计数
```

---

### 4.2 通用算子精确参数定义（注册于 `OperatorRegistry.java`）

#### A. 升级现有通用 `IO` 算子（4 项）
1. **`csv_input`（分隔符文本/压缩流输入）**
   - 保留原有参数：`fileId`、`delimiter`（支持输入 `\t` 自动反转义为制表符）
   - 新增可选参数：
     - `hasHeader`（`boolean`，默认 `true`）
     - `columnNames`（`string`，无表头时逗号分隔列名，如 `geonameid,name,asciiname,...`；留空则自动生成 `c0,c1,...`）
     - `zipEntry`（`string`，可选；当文件为 `.zip` 时指定读取内部条目名如 `allCountries.txt` 或 `alternateNamesV2.txt`，流式 `ZipInputStream` 定位读取，不落解压大文件）
     - `quoteChar`（`string`，默认 `"`；设为 `NONE` 时按纯分隔符切分，防止原始文本中的未闭合引号吞行——**对 GeoNames TSV 至关重要**）
2. **`spatial_file_input`（新增：空间矢量文件输入）**
   - 参数：
     - `fileId`（`file`，必填，MinIO 文件 ID）
     - `format`（`select`：`AUTO` / `OSM_PBF` / `GEOJSON` / `SHAPEFILE_ZIP` / `GEOPACKAGE`，默认 `AUTO`）
     - `layer`（`select`：`ALL` / `points` / `lines` / `multipolygons`，默认 `ALL`）
     - `requiredTagKeys`（`string`，可选前置快速过滤键，如 `name,name:zh`，无任何指定键的纯拓扑节点/道路直接跳过不拼装多边形，提速 5~10 倍）
   - 固定输出通用 Schema：
     - `fid VARCHAR`（如 `node:123` / `way:456` / `relation:789` 或要素 FID）
     - `layer VARCHAR`（`point` / `line` / `area`）
     - `geom_wkb VARBINARY`（标准 OGC WKB 字节数组，SRID 4326）
     - `properties_json VARCHAR`（全量原始属性/标签 JSON 对象字符串）
   - **OSM PBF 纯 Java 无堆溢出拼装细节**：
     - Pass 1：流式扫 PBF，将所有 `Node(id -> lon_int, lat_int)` 存入 `/tmp/flink-io/osm-<jobId>.mapdb`（`HTreeMap/BTreeMap` 磁盘文件映射，开启紧凑 `long -> long` 坐标位压缩编码 `(latBits << 32) | lonBits`，3 亿节点仅占约 2.5~3.5 GB 临时盘，JVM 堆占用 < 150 MB，作业 `close()` 自动删除临时文件）；同时记录候选 `Relation` 所需的成员 `way_id` 集合。
     - Pass 2：重扫 `Way` 与 `Relation`，从磁盘映射查坐标拼出 JTS `LineString` / `Polygon` / `MultiPolygon`（利用 JTS `Polygonizer` 处理 Multipolygon 外环与内洞 `inner/outer`），输出 WKB。
3. **`table_output`（升级：支持批量/COPY、UPSERT 与多几何列）**
   - 新增参数：
     - `writeMode`：扩展为 `APPEND` / `OVERWRITE` / `UPSERT`
     - `upsertKeys`（`string`，`UPSERT` 模式下逗号分隔的冲突唯一键，如 `source_type,source_id` 或 `id`）
     - `geomColumns`（`string`，逗号分隔的 WKB 几何列名，如 `geom,geom_simplified`；写入 PostGIS 时生成 `ST_SetSRID(ST_GeomFromWKB(?), 4326)`）
     - `jsonbColumns`（`string`，逗号分隔的 JSONB 列名，写入时自动加 `CAST(? AS JSONB)`）
     - `batchSize`（`number`，默认 `5000`，使用 PostgreSQL `reWriteBatchedInserts=true` 批量提交）
4. **`es_output`（升级：流式分批 Bulk 与零停机蓝绿别名切换）**
   - 新增参数：
     - `docIdField`（`string`，指定作为 ES `_id` 的列名，如 `id`）
     - `batchSize`（`number`，默认 `5000`）
     - `indexSettingsJson`（`code`，可选：新建物理索引时应用的 `settings + mappings` JSON）
     - `aliasName`（`string`，可选：若填写如 `place-fused-search`，作业先创建新物理索引 `place-fused-search-<yyyyMMddHHmmss>`，全量 Bulk 写入并 `_refresh` 后，调用 `POST /_aliases` 原子将 `aliasName` 从旧物理索引切至新索引并删除旧索引）

---

#### B. 新增第 9 大类：`SPATIAL`（空间计算，4 个通用算子）

1. **`spatial_make_point`（坐标构建点几何）**
   - 参数：`lonField`（经度列）、`latField`（纬度列）、`targetGeomField`（输出 WKB 列名，默认 `geom`）
   - 逻辑：解析双精度经纬度，若满足 `lon ∈ [-180, 180]` 且 `lat ∈ [-90, 90]` 且非 `NaN`，生成 JTS `Point` WKB，否则置 `NULL`。
2. **`spatial_validate_fix`（空间几何校验与保拓扑修复）**
   - 参数：`geomField`（输入 WKB 列）、`autoFix`（`boolean`，默认 `true`）、`validFlagField`（输出布尔列名，默认 `is_geom_valid`）
   - 逻辑：反序列化 WKB → 若 `!geom.isValid()` 且 `autoFix=true`，调用 JTS `org.locationtech.jts.geom.util.GeometryFixer.fix(geom)` 修复自相交环 → 重新校验 `!fixed.isEmpty() && fixed.isValid()` 写入 `validFlagField`，并更新 `geomField`。
3. **`spatial_simplify`（保拓扑线/面几何抽稀 —— 同行双几何核心算子）**
   - 参数：
     - `geomField`（源高精度 WKB 列，如 `geom`）
     - `targetGeomField`（输出抽稀后 WKB 列，如 `geom_simplified`）
     - `tolerance`（抽稀距离容差，单位度，默认 `0.0008`，约合赤道 85 米；保障宏观与局部河道/湖岸走向清晰且顶点数压缩 90%+）
   - 逻辑：
     - 若输入几何为 `Point` 或顶点数 `<= 4`，直接原样拷贝字节数组至 `targetGeomField`（零损耗）；
     - 若为线（`LineString`/`MultiLineString`）或面（`Polygon`/`MultiPolygon`），调用 JTS `TopologyPreservingSimplifier.simplify(geom, tolerance)`，确保不产生拓扑自相交、不使有效小多边形坍缩为空，结果序列化为 WKB 存入同一条记录的 `targetGeomField` 列。
4. **`spatial_join`（分布式网格分桶空间关联与双向 1:1 消歧）**
   - 输入端口：`2`（端口 0 左流基准侧，端口 1 右流探测侧）；输出端口：`1`
   - 参数：
     - `joinType`（`INNER` / `LEFT` / `FULL`，默认 `INNER`）
     - `leftIdField`、`rightIdField`（左右唯一主键列，用于跨桶去重与 `1:1` 窗口消歧）
     - `leftGeomField`、`rightGeomField`（参与空间计算的 WKB 列，建议传 `geom_simplified` 进一步提速）
     - `distanceExpr`（允许最大距离米数，支持常量如 `500` 或左流字段名如 `match_max_dist_m`）
     - `gridPrecision`（GeoHash 精度，默认 `5`）
     - `equalKeys`（附加分区等值键对，格式 `leftCol1=rightCol1,leftCol2=rightCol2`，如 `category_group=category_group,object_status=object_status`）
     - `extraMatchMode`（附加语义过滤：`NONE` / `NORMALIZED_NAME_INTERSECT` / 自定义 SQL 条件）
     - `scoreExpr`（打分公式）
     - `oneToOne`（`boolean`，默认 `true`）
   - **必须严格实现的四步算法**：
     - **Step 1（严格同级精度左扩右单桶 —— 严禁单侧降级缩短 GeoHash 位数）**：
       - **同级键不变量**：左右两流在同一次关联中**必须严格输出相同长度 `gridPrecision`（默认 `5` 位）的 GeoHash 编码**。严禁出现“大几何降级发 4 位码 `abcd`、点仍发 5 位码 `abcd1`”的跨级混用（否则等值连接键失配会导致大面内部点 100% 漏检）！
       - **左流精确相交网格枚举（替代粗略矩形外包框）**：左流按 `distanceExpr` 折算经纬度缓冲 $\Delta\text{lat} = d / 111320$, $\Delta\text{lon} = d / (111320 \cdot \max(\cos(\text{lat}), 0.01))$；对长折线按线段逐段求交 5 位格，对大面采用按纬度带扫描线（Scanline）结合 `PreparedGeometry.intersects(expandedCellRect)` 精确筛出**真正与缓冲几何相交**的 5 位格并发射 `(bucketKey, LeftRow)`（消除凹形与斜向几何的空白格，无需设桶上限降级）。
       - **右流单桶零膨胀**：右流点要素仅计算自身坐标所在的 **1 个** `gridPrecision` 位 GeoHash 桶码发射 `(bucketKey, RightRow)`。
     - **Step 2（联合键分区连接）**：分区键 `bucketKey = geohash + "|" + equalKeyValues`，执行 Flink Batch Hash/Sort-Merge Join。
     - **Step 3（去重与 JTS 精确球面测距）**：按 `(leftId, rightId)` 去重后，用 JTS `PreparedGeometry.intersects` 判断包含（包含则 `distance_meters = 0`）；若不相交，计算最近点对并用 Haversine 公式换算真实球面距离 `distance_meters`，保留 `distance_meters <= maxDist` 且通过附加名称过滤的候选对，计算 `match_score`。
     - **Step 4（连通分量二分图全局最优 1:1 消歧 —— 严禁两轮串联 `ROW_NUMBER` 截断）**：
       - **禁止**使用“先按 `leftId` 取第 1 名、再按 `rightId` 取第 1 名”的两轮独立截断（该做法在 `(O1,G1)=95, (O2,G1)=90, (O2,G2)=88` 场景下会在首轮误删 `(O2,G2)` 并在次轮淘汰 `(O2,G1)`，导致 `O2,G2` 永久失配）。
       - **正确算法**：当 `oneToOne=true` 时，按 `equalKeyValues` 分组收集全部候选边 `(leftId, rightId, match_score, distance_meters)`，通过并查集（Union-Find）切分不相交的二分图连通分量：
         - 若连通分量边数 $\le 50$，执行精确 **最大权二分图匹配（Kuhn-Munkres / 带权增广路）**；
         - 若连通分量边数 $> 50$，保留该分量全部候选边，按 **`(match_score DESC, distance_meters ASC, leftId ASC, rightId ASC)`** 严格全序扫描，维护 `matchedLeft` 与 `matchedRight` 集合（两端均未被占用则锁定配对并标记占用，否则跳过继续检查后续候选边），确保次优合法配对绝不丢失且结果确定唯一。

---

### 4.3 双引擎异步路由与多源多汇守恒对账（`EtlPipelineService` + `TaskInstanceController`）
- 前端 [`PipelineCanvasView.vue`](file:///opt/workspace/2026/1/frontend-web/src/views/PipelineCanvasView.vue) 顶部工具栏增加引擎下拉框：`自动路由 (AUTO)` / `Flink 批处理引擎 (FLINK)` / `本地轻量引擎 (LOCAL)`。
- **异步提交与非阻塞轮询（修复现有同步 HTTP 超时与假表名问题）**：
  - 点击「**预运行 / 预览**」（`dryRun = true`）：始终同步走 `DuckDbEtlEngine`（截取前 500 行样本并复用 `JtsSpatialFunctions`，响应 < 2 秒）。
  - 点击「**正式运行**」或 Quartz 定时触发（`dryRun = false`）：当 `engine_mode = 'FLINK'`（或 `AUTO` 且含 `spatial_*` 算子或输入文件 `> 50MB`）时：
    1. `EtlPipelineService.executePipeline` 向真实表 **`task_instance`** 插入 `status='RUNNING', engine_used='FLINK'`，向 **`task_node_log`** 批量初始化各节点 `status='RUNNING'`，调用 `FlinkRestClient` 提交异步作业写入 `flink_job_id` 后**立即返回 HTTP 200**（`DagModels.RunResult` 扩展 `status` 字段返回 `"RUNNING"`，不阻塞请求线程）；
    2. 后台 `@Scheduled(fixedDelay = 2000)` 轮询器查询 Flink `/jobs/{flinkJobId}` 与 Accumulators，通过 `ON CONFLICT (instance_id, node_id) DO UPDATE` 实时更新 `task_node_log` 的 `in_rows / out_rows / quarantined_rows / status`；前端复用现有 [`TaskInstanceController`](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/scheduler/TaskInstanceController.java) 的 `/api/tasks/instances` 与 `/api/tasks/instances/{id}/logs` 展示实时进度。
- **多输入多输出汇总与分源守恒对账门禁（修复首尾单节点计数失真）**：
  - 废除原 `EtlPipelineService`“取拓扑第 1 个节点当总输入、最后 1 个节点当总输出”的逻辑，改为：
    - `task_instance.input_rows` = **所有入度为 0 的源算子节点（`inPorts == 0`）实际读取行数之和**；
    - `task_instance.output_rows` = **所有出度为 0 的汇算子节点（`outPorts == 0`）实际成功落库行数之和**；
  - 作业进入收尾阶段时，从 Flink 自定义 `LongCounter` 累加器提取分路明细写入 `task_instance.reconcile_json`，并强制执行**守恒对账断言**（任一不等式违反则判为 `FAILED` 并禁止下游切流）：
    - **流水线 1 分源守恒**：
      - `geonames_main_read == geonames_dwd_upserted + geonames_quarantined + geonames_dup_dropped`
      - `osm_candidate_read == osm_dwd_upserted + osm_quarantined`
      - `manual_delta_read == manual_dwd_upserted`
    - **流水线 2 跨库守恒**：
      - `dwd_total_count - cross_link_slot_written == pg_fused_slot_written == es_new_index_count`

---

## 5. 地名治理数据流水线、规则导入与 ES 索引规范

### 5.1 分类规则维表初始化脚本
编写一次性初始化导入器（可作为 Spring `ApplicationRunner` 或管理端导入脚本），读取：
1. `/opt/workspace/continew/place-service/importers/governance_categories_v2.txt`：解析全部 **679 条 GeoNames 细码规则** 写入 `dim_place_category_v2`；
   - `display_tier` 规则：`country / PCLI` → `1`；`ADM1 / PPLC` → `2`；`ADM2 / PPLA` → `3`；`ADM3 / PPLA2` → `4`；`ADM4 / PPLA3 / town` → `5`；其余自然与设施细类 → `6`（大洋/海/大洲/大型山脉/大型湖泊设为 `2~4`）。
   - `match_max_dist_m` 规则：建筑/学校/医院/车站/桥梁等设施类设为 `300`；公园/港口/机场/居民地类设为 `1000`；山峰/湖泊/岛屿/水系/区域类设为 `2000`。
2. 将 OSM 标签映射规则（对应 `governance_v2.py` 中的 `place=*`、`natural=*`、`waterway=*`、`aeroway=*`、`railway=*`、`amenity=*`、`leisure=*`、`tourism=*`、`historic=*`、`landuse=*`、`man_made=*` 等复合与单标签规则及 `abandoned:/disused:/historic:` 状态前缀规则）写入 `dim_osm_tag_rule_v2`。

---

### 5.2 两条标准 Flink ETL 流水线拓扑（存于 `etl_pipeline`）

#### 流水线 1：《全球 GeoNames 与中国 OSM 多源流式标准化入仓（ODS → DWD）》
- **分支 A（GeoNames 流）**：
  1. `csv_input` 读取 `alternateNamesV2.zip`（`\t`, 无表头, `quoteChar=NONE`）→ `filter` 过滤有效别名 → `agg_group` 按 `geonameid` 聚合去重别名 JSON 数组与首选中文名（优先 `isolanguage IN ('zh','zh-CN','cmn')`，其次含汉字 `/[\u4e00-\u9fa5]/` 名称）；
  2. `csv_input` 读取 `allCountries.zip`（`\t`, 无表头 19 列, `quoteChar=NONE`）→ `join` 关联别名聚合流与 `dim_place_category_v2`（拼接 `feature_class + '.' + feature_code`）；
  3. `spatial_make_point`（`longitude, latitude -> geom`）+ 复制 `geom -> geom_simplified`（点要素无需抽稀）；
  4. `quality_gate`（校验：`primary_name` 非空、`geom` 非空、分类命中维表；`failAction = QUARANTINE` 将约 9.49 万条异常细码或坏坐标行旁路输出至 `dq_place_quarantine`）。
- **分支 B（OSM 流）**：
  1. `spatial_file_input` 读取 `china-261112.osm.pbf`（`requiredTagKeys = "name,name:zh"`）；
  2. `json_query` / 规则匹配关联 `dim_osm_tag_rule_v2`（按 `priority ASC` 取最具体主类别；若同优先级冲突则标记分类冲突送隔离流；提取 `name:zh`、原 `name` 及全部 `name:* / alt_name / old_name` 别名数组）；
  3. `spatial_validate_fix`（`autoFix = true` 修复轻微自相交多边形）→ `spatial_simplify`（`tolerance = 0.0008`，在同一行产出 `geom_simplified`）；
  4. `quality_gate`（校验：主名非空、`is_geom_valid = true`、无分类冲突；违规行旁路写入 `dq_place_quarantine`）。
- **分支 C（人工填报与爬虫增量流）**：
  - `table_input` 读取 `ods_place_manual (WHERE audit_status = 'APPROVED')` 与 `ods_place_spider_delta`，构造点几何。
- **汇合落库**：
  - 三路通过 `union` 合流 → `table_output`（`writeMode = UPSERT`, `upsertKeys = "source_type,source_id"`, `geomColumns = "geom,geom_simplified"`）写入 **`dwd_place_standard`**。

#### 流水线 2：《跨源空间互补融合与 ES 检索蓝绿发布（DWD → DWS → ES）》
1. `table_input` 分别读取 `dwd_place_standard` 的 `osm` 子集（左流）与 `geonames` 子集（右流）；
2. `spatial_join`：
   - `equalKeys = "category_group=category_group,object_status=object_status"`
   - `distanceExpr = "match_max_dist_m"`
   - `extraMatchMode = "NORMALIZED_NAME_INTERSECT"`（归一化去除首尾空格与小写化后，`{name_zh, primary_name} ∪ aliases` 至少有一个精确交集词）
   - 打分公式：
     `score = (norm(l.name_zh) == norm(r.name_zh) ? 50 : 30) + (l.category_code == r.category_code ? 20 : 0) + 30 * (1.0 - distance_meters / match_max_dist_m)`
   - `oneToOne = true` 连通分量二分图最优消歧 → 输出待写入非活跃槽表 **`dws_place_cross_link_slot_{inactive}`**。
3. **互补合并构造融合集（写空闲蓝绿槽，杜绝旧版单源/旧融合记录幽灵残留与换配唯一键冲突）**：
   - 启动前读取 `dws_place_publication_state.active_slot`：若当前线上读 `'A'`，本次目标空闲槽为 `'B'`（反之亦然），先对 `dws_place_cross_link_slot_{inactive}` 与 `dws_place_fused_slot_{inactive}` 执行 `TRUNCATE` 清空；
   - 关联命中的配对合并为 1 行 `source_mode = 'fused'`（单源 `O1, G1` 不再单独输出到本轮融合集）：
     - `geom` 与 `geom_simplified`：优先取 OSM（保留真实线/面轮廓与抽稀骨架）；
     - `aliases`：合并双方 `aliases` 与异形原主名并去重；
     - `category_code / category_name`：若一方为 `unspecified_*`（未细分细类）而另一方为具体细类，取具体细类；
     - `country_code / admin1_code / admin2_code / population / elevation`：取 `COALESCE(geonames.val, osm.val)`；
     - `bbox_min_lon/lat, bbox_max_lon/lat`：取 `geom` 的外包框极值；
     - `linked_sources`：组装包含双方 `stdId`、`sourceId`、`matchScore`、`distanceMeters` 与原始摘要的 JSONB。
   - 本轮未配对的 `osm`、`geonames`、`manual` 记录保持各自 `source_mode` 原样并入。
4. **双库写空闲副本 + 单事务协调原子发布（消灭 PG 与 ES 跨存储版本撕裂）**：
   - **Step A（无干扰写空闲副本）**：
     - 一路 `table_output (COPY/APPEND)` 高速灌入空的 `dws_place_cross_link_slot_{inactive}` 与 `dws_place_fused_slot_{inactive}` 并执行 `ANALYZE`；
     - 一路 `es_output` 全量写入**未挂载别名**的新物理索引 `place-fused-search-v{nextVer}` 并执行 `_refresh`（此阶段**不切换** ES 别名，线上流量仍 100% 读旧槽与旧 ES 物理索引；推入 ES 的文档只含文本、分类、状态、档位与 `bbox` 四个浮点数，严禁将 WKB/GeoJSON 顶点数组写入 ES）。
   - **Step B（守恒对账校验）**：核验 `dwd_total - count(cross_link_slot_inactive) == count(fused_slot_inactive) == count(es_new_index)`。若不一致，保留空闲槽现场并将任务标为 `FAILED`，线上服务零影响。
   - **Step C（PG 单事务统一协调切流）**：对账通过后，由发布协调器在 `dc-postgres` **单个事务**内完成切换：
     ```sql
     BEGIN;
     CREATE OR REPLACE VIEW v_dws_place_cross_link AS SELECT * FROM dws_place_cross_link_slot_b; -- 或 slot_a
     CREATE OR REPLACE VIEW v_dws_place_fused      AS SELECT * FROM dws_place_fused_slot_b;      -- 或 slot_a
     UPDATE dws_place_publication_state
        SET publish_version   = publish_version + 1,
            active_slot       = 'B',
            active_es_index   = 'place-fused-search-v{nextVer}',
            dwd_source_count  = ?,
            cross_link_count  = ?,
            fused_total_count = ?,
            published_at      = NOW()
      WHERE singleton_id = 1;
     COMMIT;
     ```
     提交成功后清空网关本地 LRU 缓存，同步更新 ES 别名 `place-fused-search` 供运维查询，并延迟 5 分钟异步清理已退役的旧 ES 物理索引（保护切版瞬间在途请求）。

---

### 5.3 Elasticsearch 索引模板（`analysis-ik` + `analysis-pinyin` 原生多音字方案）

`es_output` 自动建索引时使用的标准模板如下：

```json
{
  "settings": {
    "number_of_shards": 3,
    "number_of_replicas": 0,
    "refresh_interval": "30s",
    "index.max_ngram_diff": 10,
    "analysis": {
      "tokenizer": {
        "place_ngram": { "type": "ngram", "min_gram": 2, "max_gram": 12 }
      },
      "normalizer": {
        "place_lowercase": { "type": "custom", "filter": ["lowercase"] }
      },
      "filter": {
        "place_pinyin": {
          "type": "pinyin",
          "keep_first_letter": true,
          "keep_separate_first_letter": false,
          "keep_full_pinyin": false,
          "keep_joined_full_pinyin": true,
          "keep_original": true,
          "limit_first_letter_length": 16,
          "lowercase": true
        }
      },
      "analyzer": {
        "place_pinyin_index": {
          "tokenizer": "ik_max_word",
          "filter": ["lowercase", "place_pinyin"]
        },
        "place_contains": {
          "tokenizer": "place_ngram",
          "filter": ["lowercase"]
        }
      }
    }
  },
  "mappings": {
    "properties": {
      "id":            { "type": "keyword" },
      "displayName":   {
        "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
        "fields": {
          "keyword":  { "type": "keyword", "normalizer": "place_lowercase" },
          "pinyin":   { "type": "text", "analyzer": "place_pinyin_index", "search_analyzer": "standard" },
          "contains": { "type": "text", "analyzer": "place_contains", "search_analyzer": "standard" }
        }
      },
      "primaryName":   { "type": "text", "analyzer": "standard", "fields": { "keyword": { "type": "keyword", "normalizer": "place_lowercase" } } },
      "aliases":       {
        "type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
        "fields": {
          "keyword":  { "type": "keyword", "normalizer": "place_lowercase" },
          "pinyin":   { "type": "text", "analyzer": "place_pinyin_index", "search_analyzer": "standard" },
          "contains": { "type": "text", "analyzer": "place_contains", "search_analyzer": "standard" }
        }
      },
      "categoryGroup": { "type": "keyword" },
      "categoryCode":  { "type": "keyword" },
      "categoryName":  { "type": "keyword" },
      "objectStatus":  { "type": "keyword" },
      "sourceMode":    { "type": "keyword" },
      "isFused":       { "type": "boolean" },
      "geomKind":      { "type": "keyword" },
      "displayTier":   { "type": "integer" },
      "countryCode":   { "type": "keyword" },
      "bboxMinLon":    { "type": "double" },
      "bboxMinLat":    { "type": "double" },
      "bboxMaxLon":    { "type": "double" },
      "bboxMaxLat":    { "type": "double" }
    }
  }
}
```

### 5.4 表单填报纠偏（1.4）与增量爬虫（1.3）预置配置
1. **表单填报（`FormService`）**：预置模板《标准地名补录与异常纠偏单》，字段绑定 `ods_place_manual`（含名称、多语别名、13 大类下拉、对象状态、经纬度拾取器、原隔离记录 ID `origin_quarantine_id`）。审批通过（`POST /api/forms/submissions/{id}/audit`）后写入 `ods_place_manual` 并将对应 `dq_place_quarantine.remediation_status` 置为 `FIXED`。
2. **可视化爬虫（`SpiderInterpreter`）**：预置流程《GeoNames 每日增量变更采集》，定时请求指定增量源解析 TSV 变更行写入 `ods_place_spider_delta`（内网离线环境同时内置 `/demo-site/geonames-modifications.txt` 模拟端点确保离线可演示验证）。

---

## 6. Open-API 网关扩展与 4 个标准服务精确契约（`2026/1`）

### 6.1 `ApiQueryEngine.java` 扩展 `ES_TEMPLATE` 模式与跨库版本指针绑定
在 [`ApiQueryEngine.java`](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/service/engine/ApiQueryEngine.java) 的 `execute(...)` 方法中：
- 当绑定数据源类型为 `ES` / `ELASTICSEARCH`（或 `api_mode = 'ES_TEMPLATE'`）时，`sql_template` 字段存放参数化 ES `_search` JSON DSL（同样支持 `/*[ ... ]*/` 可选条件块与 `#{param}` JSON 字符串安全转义替换）；
- **统一版本一致性保障**：当 `table_name` 配置为动态指针宏 `@ACTIVE_PLACE_ES_INDEX` 时，查询引擎从 `dws_place_publication_state.active_es_index` 解析当前已提交发布的物理索引名（与 PG 视图 `v_dws_place_fused` 由同一个事务切换），委托 `ElasticsearchAdapter` 发送 `POST /{active_es_index}/_search`——确保任何时刻 ES 搜索到的 `id` 与 PG 地图视口/详情读取到的 `v_dws_place_fused` **100% 处于同一发布世代**，同时继承 `OpenApiGatewayService` 的 **`AppKey + HMAC` 鉴权、QPS 限流、LRU 缓存、动态脱敏与调用监控日志**！

### 6.2 注册并上架门户的 4 个标准 Open-API 服务

在 `2026/1` 初始化并上架数据产品《全球与中国跨源融合地名标准服务》（编码 `PROD_PLACE_FUSED_V2`），创建消费应用 `continew-battleground-app`（设置 `auth_mode = 'APP_SIGN'`，默认 `qps_limit = 200`，`daily_quota = 500000`）：

#### API 1：`place-search`（全文 / 外文别名 / 全拼 / 简拼 / 多音字检索）
- **路径**：`GET /open-api/place-search`（底层绑定 ES 别名 `place-fused-search`）
- **入参**：`q`（必填，关键词）、`sourceMode`（可选：`all` 默认 / `fused` / `geonames` / `osm` / `manual`；选 `geonames` 时匹配 `sourceMode IN ('geonames','fused')`，选 `osm` 时匹配 `sourceMode IN ('osm','fused')`）、`categoryGroup`（可选）、`objectStatus`（默认 `active`）、`pageSize`（默认 `20`，最大 `100`）
- **ES 查询权重排序**：`displayName.keyword` 精确匹配 (`boost: 100`) > `aliases.keyword` (`boost: 70`) > `displayName` IK 分词 (`boost: 40`) > `displayName.pinyin` 全拼/简拼 (`boost: 25`) > `aliases.pinyin` (`boost: 15`) > `displayName.contains` 子串 (`boost: 8`)，叠加 `displayTier` 越高等级（数值越小）微调加权（如搜“北京”优先出省级/首都而非同名小村）。
- **返回字段**：`id, displayName, primaryName, aliases, categoryGroup, categoryName, objectStatus, sourceMode, isFused, geomKind, displayTier, bboxMinLon, bboxMinLat, bboxMaxLon, bboxMaxLat`。

#### API 2：`place-viewport`（基于 `geom_simplified` 的零漏检视窗空间查询）
- **路径**：`GET /open-api/place-viewport`（`api_mode = 'SQL'`, `cache_ttl_sec = 15`, `max_page_size = 5000`）
- **入参**：`west, south, east, north`（必填，浮点数）、`displayTier`（必填，整数 `1~6`）、`sourceMode`（可选）、`categoryGroup`（可选）、`objectStatus`（默认 `active`）
- **SQL 模板**：
  ```sql
  SELECT
      id::text AS id,
      display_name AS "displayName",
      category_group AS "categoryGroup",
      category_name AS "categoryName",
      source_mode AS "sourceMode",
      is_fused AS "isFused",
      geom_kind AS "geomKind",
      display_tier AS "displayTier",
      ST_AsGeoJSON(
          CASE
              WHEN geom_kind = 'point' THEN geom_simplified
              ELSE ST_ClipByBox2D(geom_simplified, ST_MakeEnvelope(#{west}, #{south}, #{east}, #{north}, 4326))
          END, 6
      ) AS "geometryJson"
  FROM v_dws_place_fused
  WHERE object_status = #{objectStatus}
    AND display_tier <= #{displayTier}
    AND geom_simplified && ST_MakeEnvelope(#{west}, #{south}, #{east}, #{north}, 4326)
    AND ST_Intersects(geom_simplified, ST_MakeEnvelope(#{west}, #{south}, #{east}, #{north}, 4326))
    /*[ AND (
          (#{sourceMode} = 'fused' AND is_fused = TRUE)
       OR (#{sourceMode} = 'geonames' AND source_mode IN ('geonames', 'fused'))
       OR (#{sourceMode} = 'osm' AND source_mode IN ('osm', 'fused'))
       OR (#{sourceMode} = 'manual' AND source_mode = 'manual')
    ) ]*/
    /*[ AND category_group = #{categoryGroup} ]*/
  ORDER BY display_tier ASC, is_fused DESC, population DESC NULLS LAST
  ```
  > **关键优势**：① 空间过滤直接命中 `GIST(geom_simplified)`，无论长河或大湖的中心在哪，只要当前视窗扫过其任意局部河湾/湖岸即 100% 命中；② 返回时对抽稀几何用极轻量的 `ST_ClipByBox2D` 裁出视窗内可见段，既节省带宽，又让前端可直接对可见段取中点放置屏幕内文字标注！

#### API 3：`place-geometry`（按需加载全精度原生几何）
- **路径**：`GET /open-api/place-geometry`
- **入参**：`id`（必填，UUID）
- **SQL 模板**：
  ```sql
  SELECT id::text AS id, geom_kind AS "geomKind",
         bbox_min_lon AS "bboxMinLon", bbox_min_lat AS "bboxMinLat",
         bbox_max_lon AS "bboxMaxLon", bbox_max_lat AS "bboxMaxLat",
         ST_AsGeoJSON(geom, 7) AS "geometryJson"
  FROM v_dws_place_fused
  WHERE id = CAST(#{id} AS UUID)
  ```

#### API 4：`place-detail`（融合详情与双源原始证据溯源）
- **路径**：`GET /open-api/place-detail`
- **入参**：`id`（必填，UUID）
- **SQL 模板**：查询 `v_dws_place_fused` 全字段（除大几何列外），并通过 `linked_sources` JSONB 一并返回关联的 `dwd_place_standard` 双源原始属性（OSM `raw_category / extra_attributes` 与 GeoNames `country_code / admin1_code / admin2_code / population / elevation / record_locator`）及匹配得分 `matchScore`、匹配距离 `distanceMeters`。

---

### 6.3 网关 HMAC-SHA256 签名规范（供 ContiNew 代理端严格对齐）
依据 [`HmacSignVerifier.java`](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/service/gateway/HmacSignVerifier.java)：
1. 请求头：
   - `X-App-Key`: `<appKey>`
   - `X-Timestamp`: 当前 Unix 秒级时间戳字符串（允许 ±300 秒误差）
   - `X-Nonce`: 随机唯一 UUID 字符串（5 分钟内防重放）
   - `X-Signature`: 小写十六进制 HMAC-SHA256 值
2. 待签名原文 `payload`（5 行，以 `\n` 连接）：
   ```text
   GET
   {serviceCode}
   {按参数名字典序升序排列的 key1=val1&key2=val2 (包含分页参数)}
   {X-Timestamp}
   {X-Nonce}
   ```
3. 计算：`hmacSha256Hex(appSecret, payload)`。

---

## 7. ContiNew 无状态薄代理与 `/battleGround` 地图展示规范

### 7.1 ContiNew Java 后端薄代理（零库表改动）
在 `/opt/workspace/continew/backend/continew-giscenter/src/main/java/top/continew/admin/giscenter/governedplace/` 下新建 3 个类（参照同级 `openplace/` 风格）：
1. **`GovernedPlaceProperties.java`**：
   - 前缀：`continew.gis.governed-places`（默认 `enabled: true`）
   - 属性：`baseUrl`（默认 `http://172.17.0.1:18081` 或宿主机可达地址）、`appKey`、`appSecret`、`connectTimeoutMs = 5000`、`readTimeoutMs = 15000`。
2. **`GovernedPlaceClient.java`**：
   - 基于 JDK `HttpClient` 实现上述 `HmacSignVerifier` 同款签名逻辑，封装 `invokeOpenApi(String serviceCode, Map<String, String> queryParams)`，校验 HTTP 状态与业务码并剥离外层包装返回 `records / total`。
   - 对上游返回的 JSON 解析异常或超时统一抛出业务异常（严禁在失败时伪造空数组 `[]`）。
3. **`GovernedPlaceController.java`**（路由前缀 `/giscenter/governedPlaces`，登录态校验沿用 ContiNew 默认 Sa-Token 拦截器，复用权限码 `@SaCheckPermission("giscenter:openPlaces:list")` 以便现有授权账号开箱即用）：
   - `GET /giscenter/governedPlaces/search` → 调 `place-search`
   - `GET /giscenter/governedPlaces/viewport` → 调 `place-viewport`（注意：若前端跨 180° 日界线 `west > east`，代理或前端拆分为 `[west, 180]` 与 `[-180, east]` 两次调用并按 `id` 去重合并）
   - `GET /giscenter/governedPlaces/{id}/geometry` → 调 `place-geometry`
   - `GET /giscenter/governedPlaces/{id}/detail` → 调 `place-detail`

---

### 7.2 ContiNew 前端 `/battleGround` 极简共存改造

严格遵守 `[script, template]` 在 `<style>` 之前的 ESLint 规范（`@antfu/eslint-config`）：

1. **新增 API 模块**：`/opt/workspace/continew/frontend/src/apis/giscenter/governedPlaces.ts`
   - 定义 `searchGovernedPlaces`、`fetchGovernedViewport`、`fetchGovernedGeometry`、`fetchGovernedDetail` 四个强类型方法。
2. **顶部搜索栏增加数据源切换胶囊**：修改 [`SearchBar/index.vue`](file:///opt/workspace/continew/frontend/src/views/reconfig/layout/SearchBar/index.vue) 与 `composables/usePlaceSearch.ts`
   - 在展开的搜索框旁增加紧凑双态切换按钮：`融合地名`（默认） | `开放地名(旧)`。
   - 切为 `开放地名(旧)` 时，100% 保持现有 `/giscenter/openPlaces/search` 行为不变。
   - 切为 `融合地名` 时：
     - 调用 `/giscenter/governedPlaces/search`（支持中文、外文别名、全拼如 `xihu`、简拼如 `xh`、多音字如 `chongqing`/`xiamen`）；
     - 候选下拉项展示：`displayName`（高亮匹配词）+ 来源徽标（`融合` 蓝色渐变徽标 / `GeoNames` / `OSM` / `人工`）+ `categoryGroup · categoryName` + 几何形态小标签（`面` / `线` / `点`）；
     - 选中某项时：利用返回的 `[bboxMinLon, bboxMinLat, bboxMaxLon, bboxMaxLat]` 调用 Cesium `viewer.camera.flyTo`（若点要素框退化则按 `displayTier` 设定合理相机高度），同时触发事件通知 `GovernedPlaces.vue` 自动加载该要素的全精度 `geom` 高亮轮廓并打开详情卡片！
3. **新增独立「融合地名」地图图层与跨源详情卡片**：新建目录 `/opt/workspace/continew/frontend/src/views/reconfig/layout/governedPlaces/` 并在 [`layout/index.vue`](file:///opt/workspace/continew/frontend/src/views/reconfig/layout/index.vue) 中紧邻 `<OpenPlaces :viewer="cesiumViewer" />` 挂载 `<GovernedPlaces :viewer="cesiumViewer" />`：
   - **`GovernedPlaces.vue`（图层控制条）**：
     - 位置避让现有 `OpenPlaces` 控制条（如并排或紧邻下方，统一遵循 `--gis-*` 深海蓝玻璃拟态主题变量）；
     - 包含：`a-switch`「融合地名」、模式选择（`全部(跨源融合)` / `仅融合命中` / `GeoNames视图` / `OSM视图` / `人工补录`）、13 大类下拉筛选（`全部类别` + 13 大类）。
   - **视窗分级加载与屏内动态标注算法（`viewport.ts` + `layer.ts`）**：
     - 监听相机 `moveEnd`（带防抖与 AbortController 作废旧请求），根据相机海拔高度映射 `displayTier (1~6)` 请求 `/giscenter/governedPlaces/viewport`；
     - **几何与文字渲染**：
       - `point` 要素：绘制 Cesium `Billboard + Label`（`isFused=true` 使用双环融合高亮图标）；
       - `line` 要素（来自视窗裁剪后的 `geom_simplified`）：绘制轻量半透明流光折线 `Polyline`，并取**可见折线段中间顶点**放置地名 `Label`；
       - `area` 要素（来自视窗裁剪后的 `geom_simplified`）：绘制轻量描边与低透明填充多边形，并取**可见多边形段外包框/顶点几何中心**放置地名 `Label`——**彻底保证无论放大到长河哪一湾、大湖哪一岸，轮廓与文字标注始终稳稳出现在当前屏幕内且绝不重复**！
   - **点击高精高亮与 `FusedPlaceCard.vue`（跨源互补详情抽屉/卡片）**：
     - 左键拾取任一融合地名要素时，并发请求 `/{id}/geometry`（在独立高亮 `CustomDataSource` 中绘制全精度原生 `geom` 发光边界）与 `/{id}/detail`；
     - 卡片展示：① 标准主名与多语种别名标签云；② 13 大类 / 细类 / 存续状态 / 宏观行政与人口海拔；③ 当 `isFused = true` 时展示 **「GeoNames × OSM 跨源互补证据对照」面板**（显示匹配得分 `matchScore`、空间距离 `distanceMeters`，左栏列出 OSM 贡献的几何类型与原始 `tags`，右栏列出 GeoNames 贡献的多语别名与行政编码）。

---

## 8. 分阶段实施切片计划与零上下文验收清单

请严格按 **S1 → S5** 顺序逐步推进，每完成一个切片通过对应验收命令后再进入下一切片：

### 切片 S1：基础设施容器、数据库 V12 迁移与通用流式 IO 底座
- **任务**：
  1. 在 `2026/1/deploy/docker-compose.yml` 增加 `dc-elasticsearch`、`dc-flink-jobmanager`、`dc-flink-taskmanager`，配置大文件上传参数与 `POST /api/files/register-local`。
  2. 编写 `V12__flink_spatial_and_place_governance.sql` 并启动 `dc-core` 自动完成 Flyway `V12` 迁移。
  3. 创建 `flink-operators` 模块，实现 `GenericCsvArchiveSource`（`csv_input` 升级）、`SpatialFileSource`（`spatial_file_input` 纯 Java `GeoTools + osm4j + MapDB`）、`PostgresCopyUpsertSink`（`table_output` 升级）与 `EsStreamingBulkSink`（`es_output` 升级）。
- **验收标准**：
  - `docker ps` 中 `dc-flink-jobmanager` (`:18082`)、`dc-flink-taskmanager`、`dc-elasticsearch` (`:19200`) 均为 `healthy`；
  - 将 `CN.txt` / `allCountries.zip` 与 `fujian-261025.osm.pbf` / `china-261112.osm.pbf` 注册入 `2026/1` MinIO 文件管理；
  - 在 X6 画布分别对 `csv_input`（ZIP TSV）与 `spatial_file_input`（PBF）执行 `dryRun=true` 预览，2 秒内返回 500 行样本列与 WKB 长度。

### 切片 S2：第 9 大类通用 `SPATIAL` 算子库与 `FlinkDagCompiler` 双引擎路由
- **任务**：
  1. 在 `OperatorRegistry.java` 注册 `spatial_make_point`、`spatial_validate_fix`、`spatial_simplify`、`spatial_join`，并在 `DuckDbEtlEngine`（本地试跑）与 `flink-operators`（Flink 集群正式跑）双端对齐实现。
  2. 实现 `FlinkQualityGateFunction`（主流 + `SideOutput` 隔离流 + 评分写回 `dq_report`）。
  3. 实现 `FlinkDagCompiler`、`FlinkRestClient` 与前端画布 `AUTO / FLINK / LOCAL` 引擎选择器。
- **验收标准**：
  - JUnit 单元测试必须覆盖：① 自相交多边形修复；② `spatial_simplify` 保拓扑抽稀前后顶点数对比且同行保留双几何；③ **`spatial_join` 覆盖超过 3,000 个 5 位 GeoHash 格的超大面内部点 100% 命中（验证无跨级降级丢点）以及跨网格边界 50 米邻近点面命中**；④ **二分图消歧反例测试：构造 `(O1,G1)=95, (O2,G1)=90, (O2,G2)=88`，验证同时产出 `(O1,G1)` 与 `(O2,G2)` 而非丢失 `(O2,G2)`**；
  - 用 `CN.txt` + `fujian-261025.osm.pbf` 异步提交 Flink 批作业，`POST /api/etl/pipelines/{id}/run` 在 1 秒内返回 `RUNNING`，`task_instance` 与 `task_node_log` 实时刷新并在完成后满足 `reconcile_json` 分源守恒等式。

### 切片 S3：维表导入、千万级全量蓝绿融合跑批与填报/爬虫闭环
- **任务**：
  1. 导入 679 条 GeoNames 细码规则至 `dim_place_category_v2` 及 OSM 标签规则至 `dim_osm_tag_rule_v2`。
  2. 编排并触发两条正式 Flink 流水线跑通全量 `allCountries.zip` + `alternateNamesV2.zip` + `china-261112.osm.pbf`，通过蓝绿双槽机制产出 `dwd_place_standard`、`v_dws_place_cross_link`、`v_dws_place_fused`、`dq_place_quarantine` 与 ES 索引并完成单事务切版。
  3. 预置 1.4《标准地名补录与异常纠偏单》表单模板与 1.3《GeoNames 每日增量采集》爬虫任务并验证重发布换配场景。
- **验收标准**：
  - **数据守恒与换配无残留核验**：验证从「单源未配对 `O1, G1`」到「配对融合为 `F1`」再到「换配为 `(O1, G2)`」连续两次重发布后，`v_dws_place_fused` 中绝无旧 `O1, G1` 幽灵残留、无唯一键冲突报错，且 `count(v_dws_place_fused) == ES active_es_index 文档数 == count(dwd) - count(v_dws_place_cross_link)`；
  - ES 核验：通过 `active_es_index` 检索 `xihu`、`xh`、`chongqing`、`xiamen`、`West Lake` 均在 50ms 内精准返回目标记录及 `bbox`。

### 切片 S4：`2026/1` Open-API 网关扩展与数据门户产品发布
- **任务**：
  1. 扩展 `ApiQueryEngine` 支持 `ES_TEMPLATE` 数据源执行。
  2. 注册发布 `place-search`、`place-viewport`、`place-geometry`、`place-detail` 四个服务，组装为数据产品上架【数据门户】，关联 1.6 质量健康分，创建 `continew-battleground-app` 并授权。
- **验收标准**：
  - 在 `2026/1`【数据门户】可见该产品、质量健康分徽章与自动生成的 OpenAPI 3.0 文档；
  - 使用 `HmacSignVerifier` 生成签名请求 4 个 `/open-api/place-*` 接口均返回 `200`，篡改签名或重放 `X-Nonce` 返回 `401`。

### 切片 S5：ContiNew 薄代理与 `/battleGround` 融合地图展示验收
- **任务**：
  1. 实现 `continew-giscenter` 下的 `governedplace` 无表代理包并配置连接密钥。
  2. 完成 `/battleGround` 顶部搜索源切换胶囊、`GovernedPlaces.vue` 图层控制条、视窗 `geom_simplified` 裁剪渲染 + 屏内动态标注、`FusedPlaceCard.vue` 双源对照卡片，执行 `pnpm typecheck` 与 `pnpm lint` 确保零错误。
- **验收标准**：
  1. **零回归核验**：`continew_admin` 库表数量未变；后台原有地名菜单正常；`/battleGround` 切回 `开放地名(旧)` 搜索与图层功能 100% 原样可用。
  2. **融合搜索与多音字核验**：顶部搜索切至 `融合地名`，输入 `chongqing`、`xiamen`、`xh`（西湖）、`West Lake` 均能下拉联想并飞跃定位。
  3. **长线与大面局部视窗不漏检核验**：开启「融合地名」图层，将视角放大到长江局部河段（如南京段）或太湖/西湖局部岸线（使几何全局中心落出屏幕外），视窗仍稳定渲染可见段河道/湖岸轮廓并在屏幕内显示名称标注，且无同名重复标注。
  4. **高精几何与跨源详情核验**：点击任一 `融合` 标识地物，场景高亮渲染原生高精度 `geom` 线/面轮廓，详情卡片完整展示多语别名与「OSM 空间形态 × GeoNames 权威属性」对照证据。
