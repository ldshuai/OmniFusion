# Linux GIS Runner · 第一至七阶段

对应 [实施方案 §2–8](../../docs/29-GIS数据处理沙箱分阶段实施方案.md)。以下命令在仓库的 deploy 目录执行。仅支持本机 Linux Docker 引擎，使用带 include 和 service 构建上下文支持的 Docker Compose V2 或更高版本。Runner 使用单进程 Provider，保持单副本。不要给不同项目配置相同的容器前缀。

**启用前先准备临时盘。** 在 Linux 主机单独挂载 30 GiB 文件系统，例如 /mnt/gis-work。在 .env 中填写 `GIS_WORK_HOST_ROOT=/mnt/gis-work`，保留 `GIS_REQUIRE_WORK_QUOTA=true` 和 `GIS_MAX_CONCURRENT_JOBS=1`。路径须为独立挂载点，与 DeerFlow home、Docker 数据目录分开。不要使用软链接、普通子目录或已有业务卷。只在隔离测试中允许显式关闭配额检查。未启用 GIS 的普通部署无需准备此盘。

```bash
findmnt --mountpoint /mnt/gis-work -o TARGET,SOURCE,FSTYPE,OPTIONS
df -B1 /mnt/gis-work
```

启用 GIS 后若缺少挂载或容量不符，Runner 会拒绝启动。考虑文件系统元数据，允许数据区容量在 27 至 30 GiB 之间。Runner 按用户和线程分目录，挂载到对应 AIO 的 /tmp/gis_work。输入、计算中间文件、TMPDIR、CPL_TMPDIR 和待交付结果使用此盘。所有线程共享总容量，单个线程没有独占 30 GiB。该配额不覆盖容器其余路径、持久化 outputs 或 MinIO，须另行监控。更新挂载前排空任务并回收旧容器。

## 1. 准备镜像

新安装先按主部署说明执行 init-env.py。已有新版安装在原 Gateway 运行时执行 upgrade-env.py，升级会保留已有 GIS 令牌。检查 .env 中 DEERFLOW_DIR、GATEWAY_DOCKERFILE、DEER_FLOW_HOST_BASE_DIR、GIS_RUNNER_TOKEN 和 GIS_SANDBOX_IMAGE。不要公开 .env、完整 Compose 展开结果或令牌。

```bash
docker compose -f docker-compose.gis.yml --profile ai config --quiet
docker compose -f docker-compose.gis.yml --profile ai build gis-runner core-service
docker build -f deerflow/GisSandbox.Dockerfile -t omnifusion/gis-aio-sandbox:1.1.0 deerflow
```

Runner 通过 additional_contexts 复用同一项目构建的 Gateway 镜像，并从 docker:29-cli 复制 Docker 客户端。构建不需要运行服务。测试脚本不打入 Runner 镜像。可直接使用已有本地 Gateway 镜像构建，示例如下。

```bash
docker build --build-context gateway=docker-image://omnifusion/deerflow-gateway:local \
  -t omnifusion/gis-runner:local -f deerflow/GisRunner.Dockerfile deerflow
```

## 2. 先在隔离环境验证

```bash
python3 -m unittest discover -s deerflow/gis_runner/tests
bash deerflow/gis_runner/tests/verify-linux.sh
bash deerflow/gis_runner/tests/verify-linux.sh --gis
```

脚本用临时配置、随机项目名和临时卷，不启动业务服务。需要已有的 Core、Gateway、Runner、AIO 及 alpine:latest 镜像。镜像名可用 TEST_CORE_IMAGE、TEST_GATEWAY_IMAGE、GIS_RUNNER_IMAGE、GIS_SANDBOX_IMAGE 覆盖。测试使用合成 SQLite 记录，校验迁移前后与旧卷回读、Gateway 混合 Provider 在 SQL 沙箱关闭时的本地路径、Runner 健康、测试清单读删、成果回读和容器回收。仅测试进程可执行固定命令。成功时显示 GIS_PROBE_OK 和 GIS phase 1 integration passed。

原生 AIO 1.11.0 实测命令身份为 gem（1000:1000），与当前 Core 镜像的 root 不同。测试使用 GIS_TEST_GID=1000，Core 按共享组创建清单父目录、任务目录（0770）、文件（0640）和每任务输出目录（2770）。镜像变更后重新核对 id。不要递归更改整个用户目录。DeerFlow 的 ensure_thread_dirs 会重置顶层 workspace、outputs 权限，应在其下单独创建受控任务目录。Core 下发时必须同时设置 .gis-context 父目录和任务目录的属组及写权限，确保回执生成后能移除清单。终端会对只读文件的交互式删除要求确认，脚本应使用限定任务路径的非交互删除。

## 3. 选择新装或迁移

在 .env 中配置专用绝对路径，以下以默认路径为例。先确认路径不与其他安装共用。Compose 不会代建目录。

- 新装只需创建空目录。后续初始化和启动全程使用同一个入口。

```bash
sudo install -d -m 0700 /opt/omnifusion/runtime/deerflow-home
export COMPOSE_FILE=docker-compose.gis.yml
python3 init-gateway.py
```

- 存量安装先记录现有版本、普通问答、Skill 和文件查询、历史会话基线，备份数据库、配置及 df_home。检查原卷实际名称，不要把下面的默认卷名直接套用到其他项目。停写后再复制，脚本拒绝正在使用的源卷或已存在的目标目录。目标父目录须已存在且可写。

```bash
docker compose -f docker-compose.yml --profile ai stop deerflow-gateway
sudo mkdir -p /opt/omnifusion/runtime
sudo bash deerflow/migrate-gis-home.sh omnifusion_df_home /opt/omnifusion/runtime/deerflow-home
export COMPOSE_FILE=docker-compose.gis.yml
```

迁移工具通过只读挂载复制原卷并执行目录差异检查，不删除源卷。默认 rootful Docker 环境下 sudo 必须连接同一 Docker 引擎。若中途失败，保留现场，排查后改用新的目标目录。

## 4. 启动与回退

```bash
docker compose -f docker-compose.gis.yml --profile ai up -d --wait --wait-timeout 240
docker compose -f docker-compose.gis.yml ps
docker compose -f docker-compose.gis.yml exec -T gis-runner python -c \
  "import urllib.request; print(urllib.request.urlopen('http://127.0.0.1:8090/health/ready').status)"
```

启动后复查历史会话、普通问答、Skill 和文件查询。观察 Docker 容器创建事件，常规操作应无 GIS 沙箱创建。Runner 没有模型，加载配置时提示未配置模型属预期行为。健康检查只验证配置初始化、目录访问和 Docker 引擎可用性，无法代替 AIO 集成测试。

后续终端须继续显式传入 GIS 入口或设置 COMPOSE_FILE，避免误用旧卷。回退时先停止 GIS 入口的写入、备份并核对新增会话。有新数据时先完成增量迁移，禁止直接切回旧卷。确认后停止并移除 Runner 服务容器，取消 COMPOSE_FILE，使用原 docker-compose.yml 重建 Gateway 与 Core，核对登录、历史消息和附件。不要执行 down -v。

## 5. 第二阶段计算环境与脚本契约

新建 GIS 部署默认使用 `omnifusion/gis-aio-sandbox:1.1.0`。原先已显式指定原生镜像的安装需要在构建后切换 .env 中的 GIS_SANDBOX_IMAGE，并重建 Runner。第一阶段验证脚本默认使用原生镜像，`--gis` 默认使用定制镜像。测试前请检查 shell 是否已经设置同名变量。

- 基线为 Linux amd64 的 AIO 1.11.0。使用 Jammy 系统包提供 GDAL、QGIS 和 Python GIS 绑定，/opt/gis/bin/python 仅引入系统 dist-packages 和锁定的额外依赖，不向 AIO 的 Python 环境安装 pip 包。保留 AIO 启动入口和 8080 服务。
- `gis-tools/ubuntu.lock` 存放基础镜像以外的包路径和 SHA256。构建用 BuildKit 缓存并在安装前逐项校验，可通过 `--build-arg UBUNTU_MIRROR=https://archive.ubuntu.com/ubuntu` 指定镜像源。升级时在固定基础镜像的临时容器中以 Jammy main、universe 和 jammy-updates 的签名索引执行 apt-get update，再用系统 Python 运行 lock_ubuntu.py 生成新锁。检查变更后重跑两阶段验收。
- `gis_runner.execution.execute` 仅供内部调用。传入已校验的用户、线程、jobId、Bash 脚本及超时。仅 Core 通过内部鉴权接口提交任务。AIO 环境变量承载脚本，入口限制 UTF-8 脚本最多 90,000 字节。提交端不得在脚本文本中写密码或签名 URL。
- 包装器从当前任务的 files.json 下载输入，或在纯数据库场景创建空 inputs。脚本在 GIS_WORK_DIR 下执行，使用 inputs、intermediate 和 results。命令默认使用 GIS 解释器和离屏 Qt。只把成果写入 results，包装器负责拷贝到 GIS_OUTPUT_DIR。results/report.json 必须包含布尔字段 validationPassed 和业务校验结果。GIS 语义校验由任务脚本完成，Runner 复核回执、文件路径、字节数和 SHA256。
- gis-ds-env 只按 ID 选择当前任务清单中的 PostGIS 连接。命令替换获取 gdal、psycopg、sqlalchemy 或 json 格式，不能将其输出回显给模型。真实数据库回归使用独立临时库。默认丢弃计算脚本的 stdout/stderr，错误用状态码返回。
- 正常结束后先清除清单，Runner 确认回执后清除临时工作目录。结果不确定时返回 unknown，不自动重放。异常残留清扫不在本期范围内，真实数据库写回安排在第六阶段。

## 6. 第三阶段文件任务

应用 V27、V28 迁移并重建 Core、Runner 和前端。默认 `GIS_ENABLED=false`。在 GIS 专用入口设置为 true 后，Core 仅为数据治理助手及其无记忆模式提供输入准备、执行、状态查询和成果发布。仅准备输入不会拉起计算容器。

- Core 从 DF_OWNER_USER_ID 获取 DeerFlow 用户 UUID，按平台用户和会话解析线程。文件由 MinIO 内部地址查询，以 LAN_IP 和 MINIO_PORT 签名，计算容器应能访问这个地址。GIS_SANDBOX_GID 默认 1000。
- 管理员及共享工作区主体沿用原有管理员权限。普通用户须有 governance.gis.execute，默认仅能下发本人创建的文件，governance.gis.files.all 允许读取其他用户的文件。服务端在容器就绪后再次检查授权并更新签名。
- GIS_INLINE_WAIT_SECONDS 默认 20，MCP 和上游请求超时需留出额外网络时间。GIS_RECONCILE_INTERVAL_SECONDS 默认 60。GIS_MAX_CONCURRENT_JOBS 默认 1，同一平台用户同时只允许一个排队或运行中的任务。
- Core 与 Runner 共用内部 GIS_RUNNER_TOKEN。不要映射 Runner 端口。Runner 的 gis-runner/jobs.sqlite 随 DeerFlow home 持久化。启动恢复将未确认完成的任务标记为 unknown，保留回调和快照，不重放脚本。
- 暂停新任务可保持 GIS_ENABLED=true，将 GIS_ACCEPT_NEW_JOBS=false 后仅重建 Core。此时保留状态查询、回调和续跑。确认在途任务已处理后再完全停用。

[第三阶段接口样例与验收记录](../../docs/evidence/gis-sandbox/phase-3.md)

## 7. 第四阶段成果与历史会话

- 使用 Core 已有的 MinIO 客户端及 dc.minio.default-bucket。为 gis-results/ 前缀提供读取、写入和对象元数据查询权限。禁止将此前缀设为匿名可读。历史下载依赖已发布对象，不依赖 Runner 或原计算目录。
- sandbox_publish_outputs 接受 jobId 和已登记的相对路径数组 paths，自动包含 report.json。单个 Shapefile 文件会带上已登记的同名伴随文件，FileGDB 成员会带上库内其他已登记文件，均以 ZIP 交付。Core 在临时目录中逐个校验、打包，再流式上传。为每个并行发布预留至少一个最大成果的临时空间。报告上限 16 MiB，任务成果上限 5 GiB。
- 保持 /api/ai/v2/ 的 SSE 代理缓冲关闭，允许 Last-Event-ID、Authorization 和 Content-Disposition。会话事件与运行事件分别连接。前端从消息快照恢复历史附件，PNG 和 PDF 通过鉴权下载后本地预览。
- 对象已写入而元数据尚未提交时，仅重试同一任务的发布操作。若发布已提交但续答中断，后台从已保存的引用恢复消息。回退时保留 V28 表、数据库备份与 MinIO 对象，避免历史附件丢失。

[第四阶段验收与复现](../../docs/evidence/gis-sandbox/phase-4.md)

## 8. 第五阶段治理助手接入

完成前述迁移和镜像准备后，检查 DF_OWNER_USER_ID 与 Gateway 平台账号一致，在 GIS 入口设置 `GIS_ENABLED=true`。重建 Runner、Core 与 Gateway 后再发起新会话，确保共享 MCP 目录包含新工具。

```bash
docker compose -f docker-compose.gis.yml --profile ai up -d --build gis-runner core-service deerflow-gateway
```

- Gateway 启动时在平台账号下检查两个助手，首次安装由 initialize.py 导入后再次检查。两份配置齐备后，增量补齐矢量、栅格和 QGIS 制图技能，最后写入 `users/<owner>/.omni-gis-skills-v1`。保留原初始化标记、已有技能文件、显式禁用项、个性化提示和记忆设置。升级会重新序列化需要追加技能的 YAML 文件，修改前应备份自定义注释。
- 每轮按平台账号、助手和本次授权过滤工具。后台受理后结束原轮次，成功续跑仅允许查询当前任务和发布，失败续跑仅允许查询。停用时按第 6 节先排空任务，再同步关闭 Core 和 Gateway 的 GIS 开关，保留升级标记。
- 单独发布 report.json 时可返回 probe 中的结构化探查结果。CRS 不明时先向用户确认依据。PostGIS 直连与写回见第 9 节。
- Gateway 使用 DeerFlow 内部组装接口。升级 Gateway 镜像前用目标镜像运行[第五阶段回归](../../docs/evidence/gis-sandbox/phase-5.md)，检查技能及延迟工具目录。

## 9. 第六阶段 PostGIS 直连与写回

- 升级前完成第 6 节的排空步骤，备份数据库和 DeerFlow home。Core 需执行 V29 数据源引用迁移以及当前版本其余迁移。按第 1 节构建带新版 gis_job.py 的 1.1.0 镜像，已有部署同步修改 .env 的 GIS_SANDBOX_IMAGE，并重新创建 Runner、Gateway 和 Core。旧镜像没有写入回执不确定时的保护。
- Gateway 的 `.omni-gis-skills-v2` 只升级内容与第五阶段原版一致的三个技能，并替换两种助手提示中“GIS 仅支持文件”的旧句。定制技能需对照新版 [omni-gis-vector](../../integration/deerflow/agents/skills/omni-gis-vector/SKILL.md) 核对数据库操作约定。
- `GIS_DB_ENDPOINTS` 按 `源主机:端口=目标主机:端口` 逐项匹配，多项用逗号分隔。默认将 postgres:5432 映射到 LAN_IP 与 POSTGRES_PORT（默认 15432）。显式设置会替换默认映射。未匹配的地址保持不变，容器中的 localhost 指向容器自身。仅支持启用状态的 POSTGRESQL 数据源，先在目标库探查 PostGIS 扩展。
- 管理员以外须有 `governance.gis.execute`，且为数据源创建者或拥有 `governance.gis.datasources.all`。可写账号另需 `governance.gis.datasource.write`。对没有写入权限的用户，先在 PostgreSQL 建立只读角色、授予指定表查询权限并登记为独立数据源，再将其 ID 加入 `GIS_READ_ONLY_DATASOURCE_IDS`（逗号分隔）。此列表拒绝写入声明，包括管理员。默认留空，所有直接下发的账号均按可写账号授权。
- 只读探查示例为 `{"datasourceIds":[3]}`。写入示例为 `{"datasourceIds":[3,7],"writeDatasourceIds":[7]}`。可与 fileIds、folderPaths 混用。未声明写入的连接默认开启只读事务。由于沙箱使用真实账号，实际权限由数据库 GRANT 决定，声明与事务默认值都不能限制账号的底层权限。账号或目标库变化时先停发任务、核对映射和权限再恢复。
- 清单位于线程的 `workspace/.gis-context/<jobId>/datasources.json`，由 Core 在准备和出队时重新授权生成。只在任务脚本内捕获 gis-ds-env 的输出。downloadExpiresAt 只适用于文件签名，清单清理不会使数据库密码失效。
- 写入使用显式事务和已确认的新表或追加策略。若显示 unknown，暂停写入，由授权人员独立回查目标表、业务键、记录数、SRID 与几何有效性，记录核验结论后再决定是否另开任务。重复提交相同 jobId 不会再次执行。新 jobId 不提供跨任务去重。停用、回退和删除会话均不会撤销已提交的数据库变更。

[第六阶段验收与复现](../../docs/evidence/gis-sandbox/phase-6.md)

## 10. 第七阶段验收与发布

在独立 Linux 验收机操作。准备 JDK 17、Maven、Node、前端依赖、playwright-core 与 Chrome（默认 `/usr/bin/google-chrome`，可设置 CHROME_BIN）、GDAL 命令行、Python 3、Docker Compose、cgroup v2、mkfs.ext4、findmnt 与可非交互挂载本人临时文件的 udisksctl。预留至少 35 GiB 磁盘余量。完整测试还需 postgis/postgis:17-3.5、MinIO、nginx:stable-alpine 和第 2 节所列镜像。可用 GIS_TEST_MINIO_IMAGE 指定已有 MinIO 镜像。检查本地 Maven 缓存后可设置 GIS_TEST_OFFLINE=true。

```bash
bash deerflow/gis_runner/tests/verify-release.sh
bash deerflow/gis_runner/tests/verify-release.sh --full
```

第二条命令包含第一条的全部检查。大文件测试在本机回环地址传输，磁盘测试只格式化新生成的稀疏文件，经 loop 挂载后验证 ENOSPC，退出时卸载。可用 GIS_LIMIT_TEST_PARENT 指向有足够空间的测试目录。静默计算与空闲回收合计约 26 分钟。单独诊断可运行 `GIS_SOAK_SMOKE=true bash deerflow/gis_runner/tests/verify-soak.sh`，此模式只验证短任务，不计入长任务验收。验收结果与限制见[实测记录](../../docs/evidence/gis-sandbox/phase-7.md)。

1. 记录旧版本、镜像 ID 和两个治理助手的配置。按第 6 节暂停新任务，核对排队、执行、续跑和发布中的 jobId。停写后在同一时间点备份 PostgreSQL、df_home、配置及关联的 MinIO 对象。先在隔离库、独立目录和测试桶恢复，核对任务、发布引用、会话附件和文件摘要。
2. 保持 GIS_ENABLED=false，先部署兼容的数据库迁移、服务与镜像。核对挂载、Runner 健康和普通问答，按第 8 节启用共享和私有治理助手。升级已有安装时，切换前先完成在途任务核对。保留 Runner 两分钟停止宽限期，避免多个空闲容器尚未释放就被强制终止。
3. 在目标环境用测试账号依次验证 EPSG:4490 文件转换、离线续跑和专用 PostGIS 测试表写回。重新打开历史会话并下载，核对摘要、行数和权限。只有实际模型和浏览器联调通过后再开放业务流量。
4. 遇到重复写入、越权、成果丢失或普通问答创建 GIS 容器，立即按第 6 节暂停受理，保持回调与查询。对 unknown 写操作按 jobId 核实目标表，禁止直接重放。保留任务、事件、发布记录和对象，按第 4 节核对增量后回退应用和助手配置。恢复后再验证普通治理、历史会话与下载。
