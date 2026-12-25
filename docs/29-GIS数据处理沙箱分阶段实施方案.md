# GIS 数据处理沙箱分阶段实施方案

> 依据 [第 28 号设计 v1.2](28-GIS数据处理沙箱概要与详细设计.md)，对应其第 12 节的七个阶段。实施进度与未验收项见[阶段 7 验收记录](evidence/gis-sandbox/phase-7.md)。隔离环境验收与目标环境发布分别记录。

## 一、目标与交付顺序

首个端到端样例选用平台已有的 Shapefile 目录。用户在治理助手中要求转为 EPSG:4490 的 GeoPackage，助手定位文件、准备输入、提交计算、校验成果并提供下载。回收容器并重新打开会话后仍能下载。第 4 阶段先通过受控工具调用跑通，第 5 阶段再用自然语言验证。

| 阶段 | 工作范围 | 依赖 | 本阶段可验证的结果 |
| --- | --- | --- | --- |
| 1 | Linux Docker 与独立 Runner | 现有 AI 部署 | 普通问答不启动 GIS 容器，测试任务可启动并释放容器 |
| 2 | GIS 镜像、辅助脚本与执行回执 | 1 | 用本地样例完成转换、重投影、制图 |
| 3 | 任务存储、MCP、执行回调与续跑 | 1、2 | 使用真实文件计算，验证短任务返回与长任务续跑 |
| 4 | 成果持久化、会话通知与下载 | 3 | 通过平台下载结果，离线重连可恢复 |
| 5 | 治理助手接入与三个 Skill | 4 | 两种治理助手模式可自动完成文件任务 |
| 6 | PostGIS 直连和结果写回 | 3、4、5 | 空间表读写可核验，重复请求不重复写入 |
| 7 | 配额压测、升级回退与验收 | 1–6 | 在目标 Linux 环境验证发布条件 |

按下文编号拆分提交，每项同时提交实现和对应测试。阶段 3 的存储与状态测试可在镜像构建期间先行，阶段 4 的界面可基于固定事件样例开发。真实集成验收仍按表中顺序执行。

**范围约定**

- 仅接入 `data-governance`、`data-governance-private`。Gateway 保持 LocalSandboxProvider 和现有文件工具，GIS Runner 单独加载 AioSandboxProvider。
- 按既定设计使用 Linux DooD、开放网络、任务清单、MinIO 预签名下载及数据库直连。首期数据库仅启用 PostGIS。仅做正常退出清理，不增加异常残留扫描。
- 建议用默认关闭的 GIS 功能开关控制工具发现、调用和新任务受理。基础功能未通过验收前，仅在联调环境开启。停用新任务时保留存量任务查询、回调和成果下载。

## 二、阶段 1 · 先验证 Docker 和线程目录

**1.1 建立基线。** 记录现有 Gateway、DeerFlow 源码版本、镜像和 Compose 配置。用测试会话验证普通问答、Skill 读取、文件查询及历史消息。记录真实用户目录、线程目录、UID/GID 和已有 df_home 卷内容。避免在生产卷上做首次演练。

**1.2 新增最小服务。** 在 `deploy/deerflow/` 下新增 `GisRunner.Dockerfile`、`gis-config.yaml`、`gis_runner/` 和测试目录。先实现健康检查、独立 Provider 初始化和固定测试命令。首次使用原生 AIO 镜像验证启动、读写、释放。服务启动和健康检查不得调用 acquire。测试入口仅用于集成测试。

**1.3 接入部署。** 调整 `deploy/compose.ai.yml`、AI 启用时的 Core 挂载、`deploy/init-env.py`、`deploy/upgrade-env.py` 和部署说明。核对 `deploy/docker-compose.yml` 的 include 行为，避免未启用 AI 时因必填变量插值失败。Runner 使用 host-gateway、宿主机绝对路径和内部服务令牌。构建上下文须同时满足 DeerFlow 依赖与本仓库 Runner 模块的复制需求。

**1.4 迁移演练。** 停止原卷写入后备份，复制隐藏文件、SQLite、会话和属主信息，切换 bind mount。用真实命令确认 Core 写入、AIO 读取及删除清单、Core 读取 outputs。优先相同 UID，跨 UID 按设计 §7.2 测试共享组权限。保留原卷，验证切回流程。

**通过条件**：核心服务单独运行不依赖 Runner。AI 模式下三个服务看到同一测试线程，Runner 可通过宿主机映射端口执行命令。普通问答和目录查询的 GIS acquire 增量为零。

## 三、阶段 2 · 固化 GIS 计算环境

| 步骤 | 开发内容 | 验证 |
| --- | --- | --- |
| 2.1 | 新增 `deploy/deerflow/GisSandbox.Dockerfile` 和 `gis-tools/requirements.lock`，锁定 AIO 基础镜像、系统包和 Python 依赖，保留原入口 | 在实际运行 UID 下验证 AIO 就绪、QGIS 算法、GIS 解释器及中文字体 |
| 2.2 | 实现 gis-fetch-inputs、gis-ds-env、gis-cleanup，按 jobId 分开清单、inputs、intermediate、results 和 outputs | 测试嵌套目录、中文名、重名、越界、大小不符、空输入组与两个任务互不删除 |
| 2.3 | Runner 包装脚本设置任务环境、执行脚本、复查成果并原子写 execution.json。Runner 读取后释放临时目录 | 模拟退出码非零、缺少回执、结果与实际文件不一致。内部回执不出现在交付列表 |
| 2.4 | 准备可重复使用的小型矢量、栅格、中文地图样例及预期指标 | 比较矢量要素数、CRS、几何类型、栅格范围、NoData、分类值与中文渲染 |

样例固定输入校验值与预期结果。坐标转换至少核对一个已知控制点及允许误差，避免只改 CRS 标签也通过。阶段 2 用测试清单和模拟连接参数，真实数据库写回留到阶段 6。

## 四、阶段 3 · 打通治理助手与计算任务

后端 Java 路径以下均相对于 `backend-core/src/main/java/com/datacollect/`。优先将状态规则写成可用固定时钟、模拟 Runner 验证的测试。

### 3.1 存储与接口契约

- 在 `backend-core/src/main/resources/db/migration/` 按合入时下一个可用版本新增 Flyway 迁移。建立 ai_gis_job、事件去重记录、待续跑事件和成果引用的存储，避免占用其他分支已使用的版本。
- 按设计 §8.3 区分 stage_run_id、origin_run_id、resume_run_id 和两类状态。jobId、eventId、交付键、任务与成果相对路径分别建立适用的唯一约束。为会话快照、到期等待、失联任务和待续跑查询建立索引。
- 固化四项 MCP 工具、Runner 提交与快照、内部回调、execution.json 的请求响应样例。区分缺失回执、明确失败与结果不确定。任务记录不得持久化明文连接串和签名 URL。
- Runner 在确认受理前持久化 jobId、请求摘要、状态、事件序号及待发终态。重启后仍可返回快照。无法证明未执行时禁止再次运行脚本。

### 3.2 数据准备

1. 在 `backend-core/src/main/resources/mcp/mcp-tools.json`、`governance/mcp/ToolRegistry.java` 和新增 `governance/mcp/tools/SandboxStagingTools.java` 登记工具。同步核对 GovernanceMcpController、RunAccess、ToolGuard、AiV2Controller 和 ResultProjector 的发现、授权、幂等及回执投影。
2. 新增 `ai/sandbox/SandboxStagingService.java`。由服务端直接使用 ctx.scopeRef() 和 ctx.ownerId() 查询未删除的 ai_conversation.thread_id。拒绝外部 threadId、工作目录和其他会话的 jobId。DeerFlow 用户目录使用服务端配置的用户 UUID。
3. 复用 `datasource/FileResourceService.java` 的目录规范，按 archive_root、folder_path、name 还原逻辑目录，仅以 bucket、object_key 访问对象。逐项校验权限、去重和限额，整个任务准备成功后再返回 staged。
4. 使用外部可达地址签发有效期默认 900 秒的下载 URL。启动下载前检查剩余有效期，必要时重新授权生成。首个版本只接受文件类任务，阶段 6 开放 datasourceIds。

**专项测试**：根目录、空选择、跨用户、已删除会话、斜杠和下划线、同名目录、解压后 UUID 对象键、.gdb、Shapefile 伴随文件、2,000 与 2,001 个文件、5 GiB 边界。仅准备清单不得创建 GIS 容器。

### 3.3 执行和回调

- 在 `ai/sandbox/` 拆分任务服务、Runner 客户端与事件接收器。Runner 实现 `POST /jobs`、`GET /jobs/{jobId}`，Core 实现 `POST /internal/gis/jobs/{jobId}/events`。双方验证 GIS_RUNNER_TOKEN。
- 先原子写入 queued 和 waiting，再提交任务。同一 jobId 相同摘要返回已有状态，摘要冲突拒绝。提交应答丢失先查快照。排队和执行均返回真实状态。
- 回调以 eventId 去重、sequence 排序，原子更新快照与交付决策，提交后再确认并唤醒等待者。重复终态无副作用。只有异常对账可自动查询 Runner，Agent 不循环轮询。
- Runner 执行期间独立调用 get_scoped 保活，显式传入命令超时，读取结构化回执并核实成果。任务心跳不能替代 Provider 保活。首次接入时即启用基础资源限制，阶段 7 通过压测复核。

### 3.4 短等待、会话续跑和对账

| 情况 | 必须执行的动作 |
| --- | --- |
| 截止前收到结果且原运行可接收 | 原子选定 inline，提交后完成 Future，当轮处理 |
| 到达 20 秒截止时间或原运行不可接收 | 选定 pending_resume，终态到达时持久化唯一待续跑事件 |
| 回调先于等待器注册、通知丢失或多实例处理 | 注册后和超时返回前重读数据库，禁止依赖内存 Future 决定交付归属 |
| 会话正忙或创建运行返回 409 | 保留事件，在当前运行结束或恢复调度时重试 |
| 会话空闲且仍有权限 | ConversationService 复用会话、线程与助手模式，按交付键新建 ai_run、签发新令牌，不生成虚假用户消息 |
| 会话删除或权限撤销 | 记录 suppressed，不唤醒、不发布 |
| failed 或 unknown | 只反馈失败或待核实事项，不发布、不自动重算 |

参考 `ai/execution/InstanceReconciler.java` 实现启动恢复和定时对账。覆盖未交付的 inline、回调丢失、续跑事件重复消费和发布后消息保存中断。此阶段用测试替身验证成果发布调用次数，第 4 阶段替换为真实存储。

**通过条件**：按设计 GIS-01 至 GIS-06、GIS-08、GIS-09 验证对应状态和调用次数。19.9、20、20.1 秒采用固定时钟和受控并发测试，再用一次真实长任务验证。

## 五、阶段 4 · 交付文件并恢复历史消息

1. **成果服务**。实现 sandbox_publish_outputs。仅发布 succeeded 任务中已登记且再次通过校验的普通文件。拒绝越界、符号链接、超额和内部回执。流式写入 MinIO，按 jobId 和相对路径复用已有引用。测试对象写入与元数据提交之间的中断恢复。
2. **消息归档**。修改 `ai/conversation/ConversationService.java` 和 `AiV2Controller.java`。按发布运行归集 artifact，保存助手消息时写入 ai_message.artifacts。交付键防止重复保存。下载时重新验证当前用户、会话和 artifactId 的关联。
3. **会话通知**。按设计 §10.1 增加会话级 job-events SSE，提供初始快照、递增游标和 Last-Event-ID 补读。原 ai_run 完成后仍可收到后台终态。发布完成前不显示下载按钮。
4. **前端**。在 `frontend-web/src/api/aiV2.ts`、`stores/aiV2Store.ts` 和 `assistant/chat/` 接入快照、任务卡片、续跑事件和下载。按 jobId 合并更新，切换会话时关闭旧订阅。PNG/PDF 可预览，其他格式下载。

**通过条件**：通过真实工具调用完成首个 Shapefile 到 GPKG 样例。覆盖 GIS-07、GIS-08，确认离线期间交付、重复发布、容器回收、页面重连、历史下载和跨用户拒绝。发布失败后只重试发布，计算调用次数保持不变。

## 六、阶段 5 · 接入两种治理助手模式

- 修改 `integration/deerflow/agents/data-governance.deerflow-agent.json` 及其私密模式初始化路径。核对 `deploy/deerflow/initialize.py`、`prepare.py` 和扩展注册。存量实例按版本增量合并，保留用户定制和私密模式记忆设置，不重置初始化标记。
- 在 `integration/deerflow/agents/skills/` 新增 omni-gis-vector、omni-gis-raster、omni-gis-qgis-map。三者共用资源发现、执行、校验、报告、交付约定，按设计 §9 分别补足专业规则。仅两种治理助手可发现和调用四项工具。
- 验证工具搜索、跨轮次重新授权、后台受理后停止调用、续跑只发布。数据库能力未启用时清楚说明支持范围。普通问答和既有治理场景回归时记录容器创建数。

**验收输入**：分别用自然语言要求转换道路目录、重采样分类栅格、生成带中文图例的专题图。另以缺失 CRS 的数据验证助手先询问依据。重复执行配置升级，比较两种助手与其他 Agent 的配置差异。

## 七、阶段 6 · PostGIS 直连与写回

1. 扩展 SandboxStagingService，校验数据源和操作权限，按部署映射转换地址，生成 GDAL、psycopg、SQLAlchemy 连接参数。只写入任务清单，MCP 返回脱敏元数据。
2. 在独立测试库准备已知 SRID、要素数、几何类型的测试表。先做只读探查，再执行缓冲分析写入新表，核对目标模式、行数、SRID 和几何有效性。输出 report.json 并关联会话。
3. 验证特殊字符密码、拒绝未支持的数据库、无写权限、重复提交、执行中断和提交后丢失响应。测试凭据不得出现在工具回执、模型上下文、任务快照、报告、日志和验收证据中。
4. 执行 GIS-10。模拟事务已提交但回执缺失，确认 unknown、无自动重放。核对目标表后再人工确认结果。停用功能或回退版本不会自动撤销已提交的数据变更。

## 八、阶段 7 · 压测、验收和发布

### 7.1 参数与验证方法

| 参数 | 初始值 | 验证方法 |
| --- | --- | --- |
| CPU、内存、临时磁盘 | 4 核、8 GiB、30 GiB | 核对实际容器限制和挂载配额，在测试环境验证触限行为 |
| 输入、输出 | 各 5 GiB，输入最多 2,000 文件 | 检查元数据、实际流量与写入配额，验证边界与超额拒绝 |
| 每用户、全局并发 | 各 1 个 | 两个会话、两个用户并发提交，验证排队、签名刷新和槽位释放 |
| 短等待、命令时限 | 20 秒、默认 900 秒、上限 3,600 秒 | 代理和 MCP 请求预算覆盖短等待及传输余量，长命令按部署上限校验 |
| Provider 保活、任务心跳、空闲回收 | 60、30、600 秒 | 设置 1,800 秒命令时限，静默计算 15 分钟，验证完成后空闲回收 |
| 回调重试、异常对账 | 最多重试 5 次、每 60 秒检查 | 注入乱序、重复、丢失和重启，核对续跑、发布与消息记录数量 |

### 7.2 测试入口及证据

从仓库根目录执行。默认入口包含临时配置、Python、后端全量测试、前端构建和浏览器回放。`--full` 追加隔离容器、磁盘配额、大文件和真实计时验收。依赖及部署步骤见 [GIS 操作手册](../deploy/deerflow/GIS.md)。

```bash
bash deploy/deerflow/gis_runner/tests/verify-release.sh
bash deploy/deerflow/gis_runner/tests/verify-release.sh --full
```

逐项执行 [设计 §12.1 的 GIS-01 至 GIS-10](28-GIS数据处理沙箱概要与详细设计.md#121-长任务与交付专项验收)。建议将脱敏证据保存在 `docs/evidence/gis-sandbox/`，记录版本、样例校验值、任务状态迁移、运行次数、发布次数、结果指标、截图和失败原因。未实测项标记为待验证。

### 7.3 发布与回退

- 发布前备份数据库和 df_home，先部署向后兼容的存储结构、服务与镜像，再启用两种助手。依次验证文件转换、后台续跑和 PostGIS 测试表写回。
- 若出现重复写入、越权、结果丢失或普通问答意外启动 GIS 容器，立即停止受理新计算，保留回调和查询直到核清在途任务。按 jobId 核实数据库结果，不盲目重试。
- 回退应用与 Agent 配置时保留任务、成果和事件记录。切回原卷前停写并核对切换后的新增会话，先备份并完成增量迁移，防止旧卷覆盖新数据。恢复后再次验证历史会话与普通治理功能。
