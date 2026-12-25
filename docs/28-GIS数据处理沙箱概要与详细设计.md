# OmniFusion GIS 数据处理沙箱概要与详细设计

> 文档版本：v1.2（设计稿，含拟新增组件与配置）  
> 适用基线：OmniFusion 2026-12-20 治理助手交付基线 / DeerFlow `AioSandboxProvider`  
> 关联文档：[数据治理助手系统概要设计](23-数据治理助手系统概要设计.md) · [GIS 文件预览设计](16-GIS文件预览设计.md)

---

## 第一部分：概要设计（High-Level Design）

### 1. 背景与建设目标

OmniFusion 数据治理助手已通过内置 Governance MCP 覆盖数据源、非结构化文件、采集整编、填报、质量、服务与门户等常规治理能力，但 **GIS 空间计算与地名治理未纳入本轮 MCP**。在实际业务中，用户仍存在大量平台标准算子之外的 GIS 处理需求，例如：

- 多源矢量数据的坐标系重投影、格式互转（Shapefile / GeoPackage / GeoJSON / FileGDB / KML）、拓扑检查与空间叠加裁剪；
- 栅格影像与 DEM 的裁剪、重采样、镶嵌、坡度/坡向/山体阴影提取；
- 基于无头 QGIS（`qgis_process` / PyQGIS）的复杂空间处理算法与带中文标注的静态专题地图渲染出图；
- 对平台「非结构化文件」中的整目录型 GIS 数据（如 `.gdb`、Shapefile 套件目录、3D Tiles 瓦片树）以及「数据源管理」中已登记的 PostGIS / MySQL 等空间表进行按需加工，并将成果回流至会话交付或目标数据源。

本方案基于 DeerFlow 原生的 `AioSandboxProvider` 机制，构建**定制化的 GIS 数据处理沙箱**，并打通 OmniFusion 治理助手与沙箱之间的受控数据通路。

### 2. 设计决策与适用范围

- **入口**仅限数据治理助手的 `data-governance` 和 `data-governance-private`。沿用同一对话、现有身份和 Governance MCP，不创建 GIS Agent，不修改其他 Agent。
- **执行分离**。Gateway 保留 LocalSandboxProvider 和现有文件读取能力。新增独立进程 `gis-runner`，通过专用 MCP 工具接收 Agent 编写的 Bash/Python 处理脚本。只有提交 GIS 计算时才调用 AioSandboxProvider 获取容器。启动执行服务本身不创建计算容器。
- **直接传输**。后台按授权解密选定数据源的连接信息，与文件预签名 URL 一起写入任务清单。沙箱使用 `gis-ds-env` 直连数据库，使用 `gis-fetch-inputs` 直读 MinIO。保留 `network.mode: open` 和 Linux Docker DooD。
- **成果持久化**。文件成果由后端校验、发布到 MinIO 并关联助手消息。写回空间表时保留目标表标识与校验报告。历史下载不依赖计算容器。

### 3. 总体架构与部署拓扑

```mermaid
flowchart TB
    UI["OmniFusion 治理助手"] --> Core["core-service"]
    Core --> GW["DeerFlow Gateway · LocalSandboxProvider"]
    GW -->|治理助手专用工具| MCP["Governance MCP · core-service"]
    MCP -->|写入任务清单| Home["宿主机线程目录"]
    MCP -->|内部任务接口| R["gis-runner · AioSandboxProvider"]
    R -->|Docker CLI + docker.sock| D["宿主机 Docker"]
    D -->|按需创建| SB["GIS AIO · GDAL / QGIS"]
    R -->|宿主机映射端口| SB
    Home <-->|挂载 user-data| SB
    SB -->|签名下载| F["MinIO"]
    SB <-->|连接串直连| DB["已选空间数据库"]
    Home -->|读取指定成果| MCP
    MCP -->|发布成果| F
    MCP -->|登记附件| A["任务记录与 ai_message.artifacts"]
    Core -->|鉴权下载与预览| UI
    Core -->|会话级任务事件| UI
    Core -->|消费待续跑事件| Q["会话续跑调度器"]
    Q -->|会话空闲时创建新运行| GW
```

### 4. 端到端时序

```mermaid
sequenceDiagram
    actor U as 用户
    participant A as 治理助手
    participant C as Governance MCP / core-service
    participant R as gis-runner
    participant S as GIS AIO
    participant M as MinIO
    U->>A: 选择数据并描述处理目标
    A->>C: 查询数据源、文件或目录
    A->>C: sandbox_stage_inputs(资源选择)
    C->>C: 解析会话、校验权限、创建 jobId、写清单
    C-->>A: jobId、资源摘要、下载截止时间
A->>C: sandbox_execute(jobId, script)
    C->>C: 持久化 queued、waiting 和等待截止时间
    C->>R: 按 jobId 幂等提交
    R-->>C: 受理确认
    par 执行与回调
        R->>S: 按用户和线程获取容器并执行包装脚本
        S->>M: 按需下载
        S->>S: 计算、校验、生成执行回执及成果
        R->>C: 推送进度和最终结果
        C->>C: 去重、落库、裁决交付路径
    and 原轮次等待
        alt 窗口内终态抢占成功
            C-->>A: inline，返回执行结果
        else 截止时未选定当轮交付
            C->>C: 原子转为 pending_resume
            C-->>A: 返回实际状态及后台交付标志
            A-->>U: 任务已受理，本轮结束
        end
    end
    opt 后台任务已有执行结果或需要核实
        C-->>U: 会话级 SSE 通知，离线可补读
        C->>C: 等待会话空闲，校验归属并幂等创建新运行
        C->>A: 以新令牌发送内部完成事件
    end
    alt 计算成功
        A->>C: sandbox_publish_outputs(jobId, paths)
        C->>M: 保存并登记附件
        C-->>A: 成果引用及报告
        A-->>U: 展示已发布成果
    else 失败或结果待核实
        A-->>U: 报告原因或待核实事项，不自动重算
    end
```

普通问答、读取 Skill、常规 MCP 查询和仅准备清单均不触发 `acquire`。已有空闲容器可能仍在等待回收，验收以新增获取请求和容器创建事件为准。

### 5. 授权与数据边界

| 环节 | 约定 |
| --- | --- |
| 工具授权 | 服务端按当前运行、治理助手身份、资源权限校验。执行任意脚本和发布成果须显式授权，不能仅依赖通用 read/file 分类放行。 |
| 凭据 | 沙箱不注入平台全局 Token 和 SM4 密钥。优先统一 UID，清单目录 0700、文件 0600。跨 UID 时采用第 7.2 节的共享组权限。清单和内部执行回执不得进入附件或普通文件工具返回值。 |
| 模型可见内容 | MCP 只返回资源摘要、状态和成果引用。执行器过滤标准输出、错误和日志，禁止输出连接串、密码、签名参数及原始异常。脚本能读取明文，脱敏不能保证任意脚本下的绝对保密。 |
| 网络 | 开放网络供 MinIO 和数据库直连。禁止脚本主动探测平台或访问未授权资源，此项依靠执行规范，开放网络不提供地址隔离。 |
| 数据库 | 选择数据源前校验操作权限。直连时实际可访问范围取决于登记账号的数据库权限。文件 URL 到期或删除清单均不会撤销数据库密码。 |
| 文件配额 | 拒绝根目录展开。合并去重后每任务最多 2,000 个输入文件、5 GiB，输出合计最多 5 GiB。 |

## 第二部分：详细设计（Detailed Design）

### 6. GIS 镜像和任务目录

#### 6.1 镜像构建

保留 AIO 的入口、8080 服务和原有运行环境。先验证基础镜像的发行版、系统 Python、QGIS 软件源和实际运行 UID。以下为 `deploy/deerflow/GisSandbox.Dockerfile` 构建骨架，以 `deploy/deerflow` 为构建上下文。

```dockerfile
FROM enterprise-public-cn-beijing.cr.volces.com/vefaas-public/all-in-one-sandbox:1.11.0

USER root
ENV DEBIAN_FRONTEND=noninteractive \
    QT_QPA_PLATFORM=offscreen \
    XDG_RUNTIME_DIR=/tmp/runtime-gis \
    QGIS_PREFIX_PATH=/usr \
    GDAL_PAM_ENABLED=NO \
    MPLBACKEND=Agg

# 1. 安装 GDAL/OGR、无头 QGIS、PROJ 及中文字体
RUN apt-get update && apt-get install -y --no-install-recommends \
      gdal-bin \
      python3-venv \
      python3-gdal \
      proj-bin \
      qgis \
      qgis-providers \
      python3-qgis \
      fonts-noto-cjk \
      fonts-wqy-zenhei \
      curl \
      ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /tmp/runtime-gis && chmod 700 /tmp/runtime-gis

# 2. 安装锁定的 GIS Python 依赖
RUN /usr/bin/python3 -m venv --system-site-packages /opt/gis
COPY gis-tools/requirements.lock /opt/gis/requirements.lock
RUN /opt/gis/bin/python -m pip install --require-hashes -r /opt/gis/requirements.lock
# 3. 预装轻量任务清单拉取与清理工具
COPY gis-tools/gis-fetch-inputs /usr/local/bin/gis-fetch-inputs
COPY gis-tools/gis-ds-env /usr/local/bin/gis-ds-env
COPY gis-tools/gis-cleanup /usr/local/bin/gis-cleanup
RUN chmod +x /usr/local/bin/gis-fetch-inputs /usr/local/bin/gis-ds-env /usr/local/bin/gis-cleanup

# 保留上游 ENTRYPOINT / CMD，不修改 8080 端口与 /mnt/user-data 挂载点
```

构建前固定基础镜像 digest、APT 快照与包版本，生成含传递依赖和哈希的锁文件。锁定 GeoPandas、Shapely、Rasterio、PyProj、Fiona、psycopg、SQLAlchemy、Matplotlib 与 requests。PyQGIS 和 osgeo 使用系统包，避免 pip 覆盖。对齐 GDAL、PROJ、GEOS 动态库，必要时针对系统库编译 wheel。脚本显式使用 `/opt/gis/bin/python`，不替换 AIO 的默认解释器。

验收覆盖 AIO 启动与命令执行、`qgis_process list`、同一 GIS 解释器导入全部依赖、Shapefile 转 GPKG、栅格重投影、PostGIS 读写和中文 PNG/PDF 渲染。首期支持 PostGIS 与文件数据，MySQL Spatial 在驱动和读写验证通过后启用。Oracle、达梦、Hive、Trino 等暂不下发。

#### 6.2 按任务组织目录

```text
/mnt/user-data/workspace/.gis-context/{jobId}/
    files.json
    datasources.json
/tmp/gis_work/{jobId}/
    inputs/{group}/...
    intermediate/
    results/
    execution.json  （内部回执，Runner 读取后再清理）
/mnt/user-data/outputs/{jobId}/
    report.json
    成果文件
```

执行器根据服务端绑定的 jobId 设置 `GIS_JOB_ID`、`GIS_CONTEXT_DIR`、`GIS_WORK_DIR` 和 `GIS_OUTPUT_DIR`。各工具拒绝缺失或非法任务标识，禁止回退到共享根目录。目录用于区分任务，同线程挂载仍共享。

- `gis-fetch-inputs --workers 4` 读取当前任务的 files.json，校验 group 为单个安全目录名，拒绝绝对路径、越界、符号链接与重名覆盖。按相对路径流式下载，校验状态、实际字节数与累计配额，只输出本地文件摘要。
- `gis-ds-env <id> --format gdal|psycopg|sqlalchemy|json` 从当前任务的 datasources.json 获取连接参数，用命令替换或进程内读取传入工具。禁止直接输出到工具回执，关闭命令回显。
- `gis-cleanup [--keep-work]` 仅删除当前任务清单，未指定保留时同时删除该任务临时目录。正常退出时由包装脚本在 EXIT 处理阶段先复制校验通过的成果并以原子改名提交回执，再运行 `gis-cleanup --keep-work`。Runner 读取回执后删除本任务临时目录。本期不增加异常残留扫描与补偿清理。

### 7. Linux Docker 部署

#### 7.1 进程与挂载

新增 `deploy/deerflow/GisRunner.Dockerfile`，复用 Gateway 镜像的 DeerFlow Python 依赖，安装 Docker CLI，加入内部任务服务模块 `gis_runner`。由该模块独立加载 GIS 配置并管理 Provider。Gateway 保持现有 `deploy/deerflow/config.yaml`、工具组、启动命令和本地 Provider。计算容器只由 Runner 创建。

`deploy/.env` 示例，沿用已有 LAN_IP、MINIO_PORT 和 DF_OWNER_USER_ID。

```dotenv
DEER_FLOW_HOST_BASE_DIR=/opt/omnifusion/runtime/deerflow-home
GIS_SANDBOX_IMAGE=omnifusion/gis-aio-sandbox:1.0.0
GIS_MAX_CONCURRENT_JOBS=1
GIS_INLINE_WAIT_SECONDS=20
GIS_PROVIDER_KEEPALIVE_SECONDS=60
GIS_JOB_HEARTBEAT_SECONDS=30
GIS_CALLBACK_RETRY_MAX=5
GIS_RECONCILE_INTERVAL_SECONDS=60
```

以下是两个 Compose 文件合并后的关键配置摘录。修改原服务时保留其余环境变量和挂载项，原位替换 `df_home` 挂载。内部服务凭证 `GIS_RUNNER_TOKEN` 由部署环境提供。

```yaml
services:
  # compose.ai.yml
  deerflow-gateway:
    environment:
      DEER_FLOW_HOST_BASE_DIR: ${DEER_FLOW_HOST_BASE_DIR:?}
    volumes:
      - ${DEER_FLOW_HOST_BASE_DIR:?}:/app/backend/.deer-flow
  gis-runner:
    profiles: [ai, full]
    image: omnifusion/gis-runner:local
    command: ["python", "-m", "gis_runner"]
    extra_hosts:
      - "host.docker.internal:host-gateway"
    environment:
      DEER_FLOW_HOME: /app/backend/.deer-flow
      DEER_FLOW_HOST_BASE_DIR: ${DEER_FLOW_HOST_BASE_DIR:?}
      DEER_FLOW_CONFIG_PATH: /app/backend/gis-config.yaml
      DEER_FLOW_SANDBOX_HOST: host.docker.internal
      GIS_SANDBOX_IMAGE: ${GIS_SANDBOX_IMAGE:?}
      DEER_FLOW_SANDBOX_CPUS: "4"
      DEER_FLOW_SANDBOX_MEMORY: 8g
      GIS_MAX_CONCURRENT_JOBS: ${GIS_MAX_CONCURRENT_JOBS:-1}
      GIS_PROVIDER_KEEPALIVE_SECONDS: ${GIS_PROVIDER_KEEPALIVE_SECONDS:-60}
      GIS_JOB_HEARTBEAT_SECONDS: ${GIS_JOB_HEARTBEAT_SECONDS:-30}
      GIS_CALLBACK_RETRY_MAX: ${GIS_CALLBACK_RETRY_MAX:-5}
      GIS_RUNNER_TOKEN: ${GIS_RUNNER_TOKEN:?}
      OMNI_CORE_CALLBACK_URL: http://core-service:8080
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
      - ${DEER_FLOW_HOST_BASE_DIR:?}:/app/backend/.deer-flow
      - ./deerflow/gis-config.yaml:/app/backend/gis-config.yaml:ro
  # compose.core.yml
  core-service:
    environment:
      OMNI_DEERFLOW_HOME: /app/deerflow-home
      DC_AI_GATEWAY_OWNER_USER_ID: ${DF_OWNER_USER_ID:-}
      OMNI_MINIO_EXTERNAL_ENDPOINT: http://${LAN_IP:?}:${MINIO_PORT:-19000}
      GIS_RUNNER_URL: http://gis-runner:8090
      GIS_RUNNER_TOKEN: ${GIS_RUNNER_TOKEN:-}
      GIS_INLINE_WAIT_SECONDS: ${GIS_INLINE_WAIT_SECONDS:-20}
      GIS_RECONCILE_INTERVAL_SECONDS: ${GIS_RECONCILE_INTERVAL_SECONDS:-60}
    volumes:
      - ${DEER_FLOW_HOST_BASE_DIR:?}:/app/deerflow-home:rw
```

以上挂载用于启用 AI 的部署。仅运行核心服务时用 AI 专用 Compose 覆盖文件添加 GIS 相关配置，避免强制依赖 Runner。首次迁移先停止写入、备份并复制原卷内容（包括隐藏文件、SQLite、用户和权限），核对现有登录、会话、Agent、Skill 及附件后切换，保留原卷供回退。

#### 7.2 Runner 独立配置

`deploy/deerflow/gis-config.yaml` 由同版本可加载配置派生，以下仅展示替换的段落。不要覆盖 Gateway 配置。

```yaml
sandbox:
  use: deerflow.community.aio_sandbox:AioSandboxProvider
  image: $GIS_SANDBOX_IMAGE
  port: 8080
  container_prefix: omnifusion-gis-sandbox
  idle_timeout: 600
  bash_command_timeout: 900
  bash_output_max_chars: 20000
  read_file_output_max_chars: 50000
  ls_output_max_chars: 20000
  network:
    mode: open
```

Runner 通过 `host.docker.internal` 访问宿主机发布的沙箱端口。联调验证 host-gateway 解析、端口绑定、AIO 就绪探测和实际命令执行。确认三个进程看到同一线程目录，并在首阶段实测 AIO 命令进程的 UID、GID、附属组及 umask。优先通过 `DEER_FLOW_SANDBOX_CONTAINER_USER` 对齐 UID，验证镜像启动和实际命令身份。跨 UID 时使用专用共享 GID，并按下表实测。

| 对象 | 权限 | 验证动作 |
| --- | --- | --- |
| 任务清单目录及其直接父目录 | 0770 | 共享组可遍历、创建、删除任务清单和任务子目录，逐级检查上层目录的执行权限 |
| 清单文件 | 0640 | Core 写入，沙箱只读文件内容，清理由目录权限控制 |
| outputs 及任务输出目录 | 2770 | 继承共享 GID，沙箱可创建文件，Core 可读取与打包 |
| 输出文件 | 0640 | 复制完成后核对实际属组和权限，避免沿用源文件的私有权限 |

权限仅授予指定服务组。共享目录可写意味着同组进程可替换目录项，不能据此推断任务间具有强隔离。

MinIO 内部读写沿用 `http://minio:9000`。另建指向 `OMNI_MINIO_EXTERNAL_ENDPOINT` 的 MinioClient 生成签名 URL，保持签名 Host 与实际访问地址一致。数据库地址按部署映射表转换，例如 `postgres:5432` 对应 `${LAN_IP}:15432`，不盲目替换未知主机或回环地址。

### 8. 数据准备与独立执行接口

#### 8.1 sandbox_stage_inputs

在 `mcp-tools.json` 声明工具，`SandboxStagingTools` 注册到 ToolRegistry，由 `SandboxStagingService` 完成授权、查询和清单写入。

```json
{
  "type": "object",
  "additionalProperties": false,
  "anyOf": [
    {"required": ["datasourceIds"]},
    {"required": ["fileIds"]},
    {"required": ["folderPaths"]}
  ],
  "properties": {
    "datasourceIds": {
      "type": "array",
      "minItems": 1,
      "items": { "type": "integer" },
      "description": "本次允许沙箱访问的数据源 ID 列表"
    },
    "fileIds": {
      "type": "array",
      "minItems": 1,
      "items": { "type": "integer" },
      "description": "本次允许沙箱拉取的非结构化文件 ID 列表（支持解压后的目录资源）"
    },
    "folderPaths": {
      "type": "array",
      "minItems": 1,
      "items": { "type": "string" },
      "description": "本次允许沙箱拉取的非结构化文件目录路径列表（禁止传入根目录 '/'）"
    },
    "recursive": {
      "type": "boolean",
      "default": true,
      "description": "展开 folderPaths 时是否递归包含子目录"
    },
    "ttlSeconds": {
      "type": "integer",
      "default": 900,
      "minimum": 60,
      "maximum": 3600,
      "description": "预签名下载 URL 有效期（秒）"
    }
  }
}
```

**会话解析**。RunAccess 验证当前运行有效后，SandboxStagingService 直接解析 `UUID.fromString(ctx.scopeRef())`，以该会话 UUID 和 `ctx.ownerId()` 绑定以下 SQL 参数。

```sql
SELECT thread_id
FROM ai_conversation
WHERE id = ? AND owner_id = ? AND deleted_at IS NULL
```

无记录、非法 UUID、空线程或线程字符不符合 `^[A-Za-z0-9_-]+$` 时拒绝。工具不接受 threadId、用户 ID 或工作目录。DeerFlow 用户目录采用服务端配置的 DF_OWNER_USER_ID，经 UUID 校验后使用，平台 ownerId 用于会话鉴权。

服务端生成 UUID jobId，在拟新增的 `ai_gis_job` 中保存 owner_id、conversation_id、thread_id、创建时的 stage_run_id、job_id、状态、时间、资源引用、限额和成果元数据，不存密码及签名。第 8.3 节另记提交计算和续跑的运行 ID。后续调用重新校验当前运行和会话归属，以便同一会话后续轮次查询或发布。清单写入：

```text
{OMNI_DEERFLOW_HOME}/users/{dfUserId}/threads/{threadId}/user-data/workspace/.gis-context/{jobId}/
```

逐级拒绝符号链接和目录越界，临时文件写完后原子改名。仅在清单就绪后返回 jobId。

**目录展开**。统一为带首尾斜杠的路径，规范化前拒绝空值和父级路径段，规范化后拒绝根目录。复用 FileResourceService 的路径规则。令 `dir = rtrim(coalesce(folder_path, '/'), '/') || '/'`，递归使用 `starts_with(dir, ?)`，非递归使用 `dir = ?`。例如 `/roads_1/` 不匹配 `/roadsA1/` 或 `/roads_10/`。

- 解压文件以 ds_file_resource 的 archive_root、folder_path、name 还原逻辑层级，bucket 和 object_key 只用于对象访问。解压对象可能是 `extracted/{UUID}`，禁止按 MinIO 前缀推断目录。空目录如需保留，额外读取 ds_file_folder 并记录相对目录。
- 单文件按 ID 定位。目录以所选目录名作为 group，保留 .gdb 后缀，内部相对路径由目录前缀之后的层级和文件名组成。同名组用唯一父目录区分。Shapefile 套件按目录整体选择，检查必要伴随文件。
- 对每个资源校验读取权限，合并重复选择，重叠目录优先保留完整父树。不同目标路径所需的副本按实际下载量计入配额。超过 2,000 文件或 5 GiB 时整批拒绝，缺失大小先查询对象元数据。路径冲突时拒绝覆盖。

**数据库下发**。校验 datasourceIds 和首期驱动支持范围，查询 ds_datasource，在内存中调用 `CryptoService.decryptSm4(password_enc)`，按驱动规则转义并写入当前任务的 datasources.json。PostGIS 提供 gdal_dsn、psycopg_dsn 与 sqlalchemy_url。沙箱脚本直接使用连接串进行空间表读写。

**清单示例**。下列签名与密码仅作占位，实际文件包含可用连接参数。

`files.json`

```json
{
  "generated_at": "2026-12-24T15:10:00+08:00",
  "expires_at": "2026-12-24T15:25:00+08:00",
  "items": [
    {
      "file_id": 108,
      "group": "dem_beijing",
      "relative_path": "tiles/n39_e116.tif",
      "size_bytes": 48291044,
      "download_url": "http://192.168.x.x:19000/datacollect-files/...?X-Amz-Signature=..."
    }
  ]
}
```

`datasources.json`

```json
{
  "generated_at": "2026-12-24T15:10:00+08:00",
  "datasources": [
    {
      "id": 3,
      "name": "主空间库",
      "ds_type": "POSTGRESQL",
      "host": "192.168.x.x",
      "port": 15432,
      "database_name": "datacollect",
      "username": "datacollect",
      "password": "******",
      "gdal_dsn": "PG:host=192.168.x.x port=15432 dbname=datacollect user=datacollect password=******",
      "psycopg_dsn": "host=192.168.x.x port=15432 dbname=datacollect user=datacollect password=******",
      "sqlalchemy_url": "postgresql+psycopg://datacollect:******@192.168.x.x:15432/datacollect"
    }
  ]
}
```

**工具返回示例**。downloadExpiresAt 仅表示文件下载 URL 到期时间，纯数据库任务返回 null。

```json
{
  "jobId": "b2bd6ace-1097-42a9-a961-6c39ec91c260",
  "execution_state": "staged",
  "downloadExpiresAt": "2026-12-24T15:25:00+08:00",
  "datasources": [{"id": 3, "name": "主空间库", "dsType": "POSTGRESQL"}],
  "files": {"totalFiles": 1, "totalBytes": 48291044, "groups": ["dem_beijing"]}
}
```

#### 8.2 执行与查询契约

| MCP 工具 | 输入 | 行为 |
| --- | --- | --- |
| sandbox_execute | jobId、script、可选 timeoutSeconds | 接收 Bash 脚本，可内嵌 GIS Python。校验权限、配额和时限，原子提交一次。默认最多等待 20 秒，返回 jobId、execution_state、delivery_state 和可用的脱敏结果。 |
| sandbox_job_status | jobId | 按需复查计算与交付状态、阶段、可选进度、资源统计、可发布路径和错误码。禁止 Agent 循环轮询。 |
| sandbox_publish_outputs | jobId、paths | 仅允许成功任务发布已校验的相对路径，详见第 10 节。 |

Core 调用 Runner 的 `POST /jobs`，传递服务端绑定的用户、线程、任务 ID、脚本、超时和回调配置。Runner 持久化受理记录后立即确认。相同 jobId 和相同请求摘要重放只返回已有状态，摘要冲突则拒绝。提交应答丢失时先按 jobId 对账。排队过久时，开始下载前由 Core 重新校验资源权限、刷新即将过期的签名并原子替换清单。

#### 8.3 计算状态、交付状态与短等待窗口

`ai_gis_job` 以 job_id 为主键。计算和交付分别记录，避免把计算完成当作附件已送达。

| 字段 | 取值或用途 |
| --- | --- |
| execution_state | staged → queued → running → succeeded / failed。无法确认计算结果时记 unknown，停止自动重算，待核实后才可修正。允许对账直接补入缺失的终态。 |
| delivery_state | 提交前为空。提交后 waiting → inline 或 pending_resume → resuming。inline 和 resuming 均可转 delivered。会话删除或失去授权时记 suppressed。 |
| origin_run_id / resume_run_id | 提交计算的运行 ID 与后台续跑的新运行 ID，后者可空 |
| wait_until / completed_at / delivered_at | 服务端等待截止时间、已确认计算终态时间、助手消息持久化时间 |
| last_sequence / last_heartbeat_at | 已应用事件序号和 Runner 最近一次有效存活时间 |
| request_digest / delivery_key | 校验重复提交和唯一交付，交付键为 `gis-completed:{jobId}` |

本节的交付判定适用于 succeeded、failed 和 unknown。unknown 表示本次执行已停止等待确认，只交付待核实提示。后续核实更新任务卡片，用户可按需查询并在确认成功后手动发布，不再自动续跑。

1. Core 在短事务内抢占 staged，写入 queued、waiting、origin_run_id 及 wait_until，提交后再调用 Runner。等待预算从受理开始，包含提交开销。不得持有数据库事务或连接等待 Future。MCP 客户端、Gateway 和反向代理的请求超时须大于等待窗口并预留传输余量。
2. 终态回调和等待超时使用同一任务行锁或条件更新。仅当状态仍为 waiting、数据库时间早于截止且原运行可接收时，终态事务可选 inline。提交后通知 `CompletableFuture`。注册等待器后和超时返回前均重读数据库，覆盖回调先到、通知丢失及多实例情况。
3. 截止时仍为 waiting 则原子转 pending_resume。先到的超期回调也执行相同转换。后台响应保留实际 queued 或 running 等状态，明确本轮不发布。即使原运行尚在生成提示，终态也必须先持久化，不能依赖原运行已经结束。
4. 上述任一结果与 pending_resume 同时满足时，在同一事务插入唯一待续跑事件。unknown 只安排待核实通知。原运行中断或重启后，按原运行状态和已保存消息对账。若 inline 未实际交付且原运行已结束，先复用已发布引用，再转待续跑补交；已有交付记录则直接结束。禁止并行走两条交付路径。

#### 8.4 Runner 事件与对账

Runner 通过 `POST /internal/gis/jobs/{jobId}/events` 主动推送，内部提交、回调和 `GET /jobs/{jobId}` 快照查询均校验 GIS_RUNNER_TOKEN。示例为进度事件。

```json
{
  "eventId": "63bdc1cb-5780-43a7-ae4b-c3892e05b247",
  "jobId": "b2bd6ace-1097-42a9-a961-6c39ec91c260",
  "sequence": 12,
  "state": "running",
  "stage": "raster_processing",
  "progress": 65,
  "message": "正在执行栅格重投影",
  "timestamp": "2026-12-24T15:10:00+08:00"
}
```

- 每个任务的 sequence 持久化递增。重试沿用原 eventId 和序号。进度未知时省略百分比，终态附已校验成果清单或脱敏错误码。校验路径和载荷 jobId 一致。
- Core 按 eventId 去重，按任务序号和合法状态转换更新快照。旧事件不覆盖新状态，终态不回退，重复终态不重复唤醒。进度和心跳仅更新状态与通知，不能完成等待器。事务提交后确认回调。
- Runner 持久化待发送终态，失败后指数退避，默认最多重试 5 次。Core 参考 InstanceReconciler，在启动时及默认每 60 秒扫描等待超期、心跳中断、序号缺口或交付未完成的任务。仅对异常任务调用快照接口，采用相同的状态更新规则。查无记录且无法排除已执行时转 unknown，禁止自动重放写表脚本。

#### 8.5 会话续跑调度

- 调度器在终态到达、会话当前运行结束和启动恢复时消费待续跑事件。按会话串行处理，重新检查会话未删除、归属、治理助手模式和当前权限。会话正忙或创建运行遇到 409 时保留事件，待空闲再尝试。不得打断用户的新问题。
- 使用原 conversation_id、thread_id 和治理助手模式，按 delivery_key 幂等创建新的 ai_run，记录 resume_run_id 并转 resuming。签发绑定新运行的 X-AI-Service-Token。内部消息只包含 jobId、状态、脱敏摘要和允许的后续动作，不追加伪造的用户消息。重复消费应查回已有续跑记录。
- succeeded 才允许发布成果。failed 只说明失败原因，unknown 只提示核实目标表或执行结果。续跑只处理交付，不重新提交计算。保存结果消息和任务交付标记时按 delivery_key 去重；发布已成功而消息保存中断时，用已有引用恢复。

#### 8.6 执行回执与结果判定

Runner 通过独立 AioSandboxProvider 按用户、线程获取容器。包装脚本设置任务目录，按需下载、计算、复查并复制成果。执行时显式调用 `sandbox.execute_command(..., timeout=timeoutSeconds)`。该接口返回文本，不能仅凭未抛异常或输出字符串判断成功。包装脚本在 `$GIS_WORK_DIR/execution.json` 写入内部回执，Runner 在释放容器前通过沙箱文件接口读取。

```json
{
  "jobId": "b2bd6ace-1097-42a9-a961-6c39ec91c260",
  "success": true,
  "exitCode": 0,
  "durationMs": 25420,
  "outputs": [
    {"path": "result.gpkg", "size": 12843520},
    {"path": "report.json", "size": 1024}
  ],
  "validationPassed": true
}
```

Runner 校验 jobId、成功标志、退出码、校验状态、路径、文件大小和实际成果。确认正常结束且全部通过才标记 succeeded。明确执行失败或校验不通过记 failed。连接中断、回执缺失或状态冲突且无法确认结果时记 unknown。对可能已提交的数据库写入先核实目标表和事务结果，禁止根据超时自动重算。

### 9. 治理助手 Skill 与 GIS 正确性

#### 9.1 配置范围

在 `integration/deerflow/agents/skills/` 增加以下三个 Skill，在治理助手模板的 skills 白名单与扩展注册表中增量登记。仅为 `data-governance` 和 `data-governance-private` 暴露 GIS Skill 及四个专用 MCP 工具。保留原有 `file:read` 和 `omni_platform`，不开放通用 Bash 和文件写入工具。工具发现与实际调用均按服务端治理助手身份过滤。

存量部署由 `prepare.py` 增加版本化迁移，不能只改首次初始化种子。合并缺失项，保留已有定制、私密模式记忆设置与其他 Agent 的配置，全部成功后写新版本标记。重复升级应无额外变更。

| Skill | 处理能力 | 必查项 |
| --- | --- | --- |
| omni-gis-vector | Shapefile、GPKG、GeoJSON、FileGDB、KML 转换，缓冲、叠加、融合、拓扑修复和 PostGIS 读写 | 核对 CRS、几何有效性、字段类型、中文编码与字段截断。距离和面积使用适用的投影单位或测地线算法。 |
| omni-gis-raster | 裁剪、重采样、镶嵌、波段计算、DEM 坡度坡向、等高线、COG | 对齐分辨率、范围和像元网格，保留 NoData。分类栅格优先最近邻，连续数据按用途选择插值。核对 DEM 水平及垂直单位，分块控制内存。 |
| omni-gis-qgis-map | qgis_process、PyQGIS、中文专题图 PNG/PDF | 检查图层投影、显示范围、图例、比例尺、离屏渲染与中文字体。 |

#### 9.2 共用处理流程

1. 通过 omni-source 和 omni-file 定位资源，明确输入、目标、算法与写回方式。
2. 下发并执行探查，检查 CRS 和数据结构。缺失 CRS 时要求用户提供依据，禁止猜测。需要先探查再决策时，用单独任务发布探查报告，计算阶段重新下发。
3. 计算前统一坐标参照与单位。脚本不得打印密码、签名或连接串，不主动探测平台。写表前明确库、模式、表名和追加或新建方式，避免隐式覆盖。
4. 重新打开成果，检查矢量要素数、几何类型、有效性、CRS 和范围，或栅格波段、尺寸、分辨率、NoData 和范围。写回表需回查实际结果。校验失败不得标记成功。
5. 输出 `report.json`，记录资源 ID、算法与版本、关键参数、输入输出 CRS、校验指标、告警、耗时及成果相对路径。只写库的任务也要发布报告。
6. 根据 delivery_state 决定本轮动作。pending_resume 只提示后台受理并结束本轮；inline 或 resuming 按执行结果交付。禁止循环查询、重复执行脚本或对失败任务发布成果。

### 10. 成果发布与历史会话

1. `sandbox_publish_outputs` 接受相对路径列表，默认包含 report.json。后端从授权任务解析 `user-data/outputs/{jobId}/`，拒绝绝对路径、父目录、符号链接、非普通文件和未登记路径。校验扩展名、文件内容、实际大小及总配额。多文件套件打包并保留目录结构。
2. 后端流式写入 MinIO 的独立成果前缀，为每项生成 artifactId。记录归属、任务、相对路径、对象键、文件名、类型、字节数和校验值。按任务与路径幂等发布，重复调用返回已有引用。
3. 返回 `{artifactId, name, mimeType, sizeBytes, jobId}`，通过 artifact 事件更新前端。ConversationService 按发布所在 run 归集成果，保存助手消息时写入 `ai_message.artifacts`，历史消息读取时保留 GIS 附件类型。消息中不保存短期签名或宿主机路径。
4. 拟增 `GET /api/ai/v2/conversations/{conversationId}/artifacts/{artifactId}/download`，每次按当前用户、未删除会话和成果归属鉴权，后端流式返回。前端展示名称、大小与下载按钮，PNG/PDF 支持预览。刷新页面或回收容器后仍可下载。会话删除后立即停止授权，按平台保留策略回收无引用的成果对象。
5. 只有完成平台发布才能向用户报告文件可下载。发布失败可直接重试发布，无需重跑 GIS 脚本或再次写表。

#### 10.1 会话级任务通知

拟增 `GET /api/ai/v2/conversations/{conversationId}/job-events`，使用独立于运行级 SSE 的会话订阅。连接前校验会话归属，删除或失去访问权时关闭订阅。Core 发送持久化的会话事件 ID、jobId、阶段、执行与交付状态及可选进度。会话事件 ID 跨任务递增，与 Runner 的单任务 sequence 分开。

- `gis.job.queued`、`gis.job.started`、`gis.job.progress` 更新原任务卡片。
- `gis.job.completed` 代表计算成功，发布前显示“计算完成，待发布”。`gis.job.failed` 和 `gis.job.unknown` 分别展示失败与待核实。禁止把待发布状态显示为可下载。
- `gis.job.resumed` 携带新运行 ID，前端可接入新运行的 SSE。`gis.job.delivered` 关联已保存的助手消息，成功发布后才展示下载入口。
- 客户端重连携带 Last-Event-ID 补读；首次进入或游标失效时，通过会话详情返回任务快照和最新游标，并加载历史消息。前端按 jobId 合并卡片。断开订阅不影响后台执行、续跑或消息保存。

### 11. 资源配额与生命周期

| 参数 | 初始值 | 实施方式 |
| --- | --- | --- |
| 单容器 CPU、内存 | 4 核、8 GiB | Runner 设置 Provider 环境变量，创建后核对 Docker 实际限制。 |
| 临时磁盘 | 每容器 30 GiB | 为 /tmp/gis_work 配置受限卷或宿主机项目配额，Runner 挂载适配需单独实现。不能以输入限额代替磁盘配额。 |
| 输入与输出 | 各 5 GiB，输入最多 2,000 文件 | 下发前、下载时和发布时校验，输出目录另做写入配额控制。 |
| 并发 | 每平台用户 1 个，全局默认 1 个 | 服务端按 ownerId 和全局槽位调度，按压测调整。 |
| 执行时限 | 默认 900 秒，大任务最多 3,600 秒 | 显式传递命令超时，同步调整客户端等待时限。超过部署上限则拒绝。超时请求终止，按第 8.6 节确认最终结果。 |
| 空闲回收 | 600 秒 | 计算期间保持活跃，释放后由 Provider 回收，验证长任务不被提前销毁。 |

执行期间分开处理以下三个计时机制。

1. **容器保活**。Runner 在独立调度线程或异步任务中默认每 60 秒调用 `provider.get_scoped(sandbox_id, thread_id=thread_id, user_id=user_id)`，刷新 Provider 的活跃时间。命令执行不得阻塞保活调度。保活周期必须小于 idle_timeout。返回空时停止并核实任务状态，不得直接换容器重跑。读取回执后在 finally 中停止保活并释放租约。
2. **命令超时**。使用 AIO 的命令硬超时与请求宽限期。当前版本按命令超时计算 no_change_timeout，无需向脚本标准输出注入心跳。验证静默计算可持续到配置时限。
3. **任务心跳**。Runner 默认每 30 秒向 Core 报告运行状态，供前端展示和异常对账。该事件不延长命令时限，也不替代 Provider 保活。

操作系统配额、长任务超时传递和执行中租约保持均需联调验证。正常退出按第 6.2 节处理任务目录，异常残留治理不纳入本期。

### 12. 实施顺序与验收

| 阶段 | 交付内容 | 验收条件 |
| --- | --- | --- |
| 1 | Linux DooD、独立 Runner、共享目录和存量迁移 | 普通问答、读取 Skill、ETL 查询和仅下发均无 GIS 获取请求。首次执行能连接 AIO、读清单、写成果。旧会话可用。 |
| 2 | 固定依赖的 GIS 镜像、三个辅助脚本 | 通过第 6 节真实数据测试，校验两个 jobId 的目录互不覆盖，正常清理不影响其他任务。 |
| 3 | MCP 下发、执行、事件回调与唤醒 | 拒绝显式 threadId、无效会话、跨用户任务、根目录和超限请求。验证带下划线、尾斜杠、非递归、UUID 对象键及 .gdb 树还原；验证短任务 20s 窗口内直返、长任务终态回调自动唤醒会话续跑，以及回调丢失时的 `GET /jobs/{jobId}` 兜底对账。 |
| 4 | 发布工具、成果存储、会话前端 | Shapefile 目录转 EPSG:4490 GPKG，检查要素数和 CRS。回收容器并刷新会话后仍可下载，其他用户不能下载。 |
| 5 | 两种治理助手模式、三个 GIS Skill | 验证缺失 CRS 中止、分类栅格重采样、DEM 单位、中文专题图。重复升级不修改其他 Agent。 |
| 6 | 数据库直连与写回 | 按数据源 ID 获取连接，PostGIS 缓冲分析写入新表并回查。检查工具回执、报告、错误日志和对话无明文密码与签名。 |
| 7 | 配额和并发 | 核对 CPU、内存、磁盘限制，验证排队、签名刷新、超时、重复提交、超过 600 秒的活跃任务以及空闲回收。 |

#### 12.1 长任务与交付专项验收

| 用例 | 场景 | 预期结果 |
| --- | --- | --- |
| GIS-01 | 5 秒成功 | 当轮发布并保存一条结果消息，不创建续跑 |
| GIS-02 | 默认窗口下分别在 19.9、20、20.1 秒收到终态，且原运行仍在生成回复 | 以数据库截止时刻裁决，达到截止时间走后台，每次仅交付一次 |
| GIS-03 | 终态到达时用户正进行另一轮对话 | 等待空闲后新建运行、签发新令牌，不打断用户、不伪造用户消息 |
| GIS-04 | 重复提交和重复终态回调 | 一次计算、一次发布、最多一次自动续跑 |
| GIS-05 | 连续多次进度更新，成功后又收到旧 running | 新进度可见，终态不回退 |
| GIS-06 | 配置 1,800 秒命令上限，GDAL 静默执行 15 分钟 | 超过 600 秒仍存活，结束释放后可空闲回收 |
| GIS-07 | 关闭浏览器后任务完成 | 后台仍交付，重开会话可查看报告并下载 |
| GIS-08 | Core 在短等待或发布后重启，丢失 Future 或回调 | 通过任务记录、快照与交付键恢复，不漏发、不重复发布 |
| GIS-09 | 计算明确失败 | 报告脱敏原因，不发布成果、不提供下载 |
| GIS-10 | 写表后连接中断且结果不确定 | 标记 unknown，提示核实，不自动再次写表 |
