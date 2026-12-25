# OmniFusion 单机部署

以下 PowerShell 命令都在 OmniFusion 的 `deploy` 目录执行。使用 Docker Desktop 的 Linux 容器和支持 `include` 的 Docker Compose。根目录的离线 Compose 和早期 AI 示例无需叠加。默认项目名为 `omnifusion`，使用独立命名卷。

## Linux 本机已有的 dc-* 容器

在 `deploy/` 中先确认使用哪套环境。新版默认入口 `docker-compose.yml` 的项目名是 `omnifusion`，使用独立的数据卷。本机环境的项目名是 `deploy`，两套环境有端口冲突，请分开启用。切换入口不会迁移数据库或 DeerFlow 用户数据。

| 本机环境操作 | 命令 |
| --- | --- |
| 查看现有容器 | `docker compose --env-file /dev/null -f compose.local.yml ps -a` |
| 启动已有容器，保留原配置 | `bash start.sh` |
| 暂停本机环境 | `docker compose --env-file /dev/null -f compose.local.yml stop` |
| 校验离线包 | `sha256sum -c SHA256SUMS` |

本机 `compose.local.yml` 使用单个 `platform-gateway`。OmniFusion 与 2026 原生管理页共用 `deploy_unified_home` 外部卷中的账号、智能体、技能、MCP 配置及会话。原 `dc-deerflow-gateway` 已停用，旧卷 `deploy_platform_home` 留作回退。看到孤立容器提示时保留旧容器，不执行 `--remove-orphans`。本机 Compose 含私有配置，请勿提交或分享。重建 Gateway 时同时重建 `deerflow-admin-nginx`，以刷新上游地址。

`bash start.sh --offline` 使用 `compose.offline.local.yml` 和旧镜像安装演示环境，与本机环境共用容器名和卷。仅在独立的演示主机上使用，需另备 Flink、Elasticsearch 镜像、作业包和外部卷 `continew_open-place-originals`。请勿对已有业务库导入演示数据。

## 从 V21 或旧版部署升级

保留当前运行的 Gateway，在 deploy 目录执行 `py -3 upgrade-env.py`。脚本补缺失的发现令牌、校正 DeerFlow 主体，并为旧智能体的空工具组启用 file:read 以读取技能文件。已有非空工具组保持原样，重复执行不轮换密钥。发现凭据与服务签名密钥必须独立。默认按平台 admin 的当前授权构建发现目录，可设置 OMNI_AI_DISCOVERY_USER。实际业务调用仍逐次核实登录主体、运行和权限。若管理员密码已改，先同步本地 DF_ADMIN_PASSWORD。新主机使用下方首次初始化步骤。

升级前备份 PostgreSQL、df_home 及本机配置，先在克隆库验证 V22 和 V23，运行 docs/evidence/migrations/reconcile_v17.sql。通过后执行 `docker compose config -q` 和 `docker compose up -d --build --wait --wait-timeout 240`。V22 保留非数字样式键，V23 记录运行来源、发起标签及计划。V18 仍须单独通过退役审批。旧版若已在其他环境执行过不同校验和的 V22，先核对历史并准备独立差异迁移，不要直接修复校验和。

## 已初始化的主机

```powershell
Set-Location E:\2026\11\1\OmniFusion\deploy
docker compose up -d --wait --wait-timeout 240
docker compose ps
docker compose logs --tail 60 core-service deerflow-gateway
```

| 操作 | 命令 |
| --- | --- |
| 暂停默认服务，保留容器 | `docker compose stop` |
| 启动已停止的容器 | `docker compose start` |
| 重启默认服务 | `docker compose restart` |
| 更新源码后重新构建启动 | `docker compose up -d --build --wait --wait-timeout 240` |
| 关闭所有模式并移除容器，保留卷 | `docker compose --profile '*' down` |
| 检查配置，避免输出密钥 | `docker compose config -q` |

不要对有数据的环境执行 `down -v`。备份时同时保存本地 `.env` 和数据卷，尤其是 DeerFlow 的 `df_home`。保留原有密钥，否则已保存的凭据可能无法解密。不要分享完整的 Compose 配置输出。

## 连接外部模型

在本机 `.env` 的 `DEEPSEEK_API_KEY=` 后填写密钥。变更环境变量后需重建容器，单独 restart 不会重读环境变量。

```powershell
docker compose up -d --force-recreate --wait --wait-timeout 180 deerflow-gateway deerflow
```

`deerflow/config.yaml` 把 OmniFusion 使用的模型名 `omnifusion` 映射到 `deepseek-flash`，地址为 `https://api.deepseek.com`。密钥只注入 Gateway。留空时服务可以启动，无法使用真实推理。启动和健康检查均不请求模型。实际问答会将模型上下文发送到外部服务。

OmniFusion 保持原有登录。Java 后端用 `OMNI_AI_GATEWAY_AUTH_TOKEN` 访问内网 Gateway，调用 `data-governance`。DeerFlow 通过 `deerflow/extensions_config.json` 连接 `http://core-service:8080/mcp/governance`，使用请求上下文中的工具令牌和请求 ID。知识库保持关闭。管理页使用平台访问令牌所属的 DeerFlow 管理账号。

升级数据治理助手时，同步更新 core-service、Python 引擎和 Gateway 配置。MCP 参数变化时，在后端健康且没有运行中的会话后重启 platform-gateway，避免工具发现沿用旧参数。在新会话核对 spider_debug、etl_preview_pipeline、etl_run_pipeline 均能发现 compact 参数。已有环境在 DeerFlow 原生技能管理页将 `integration/deerflow/agents/skills/` 下的 `omni-collection`、`omni-etl` 模板变更合并到同名技能，保留本地定制。核对 `data-governance` 已启用两项技能，再新建会话验证。首次导入脚本不会替已有用户合并修改。

多步网页调试和整编预览可能超过原来的 200 步或 120 秒。Gateway 的 `recursion_limit` 和 `max_recursion_limit` 设为 400，Compose 的 `OMNI_AI_TOKEN_TTL_SECONDS` 默认 300 秒。检查本地覆盖项。前者可能增加单轮耗时和模型费用，后者延长本轮工具凭据有效期，每次调用仍检查运行状态、主体和业务权限。遇到中断先核对任务和实例再继续，自动建表仅支持 PostgreSQL 新表，重复执行会因同名表已存在而失败。

首次签发的个人访问令牌有效期 365 天，只授权智能体读取、会话和运行操作。到期前在 DeerFlow 中新建同等权限令牌（权限见 `deerflow/initialize.py`），更新本地 `OMNI_AI_GATEWAY_AUTH_TOKEN` 后执行 `docker compose up -d --force-recreate --wait core-service web`。记忆代理使用 Gateway 内部凭据和初始化返回的真实用户 ID。未绑定主体时不回退到固定账号。

## 新主机首次部署

准备 Python 3.10+，将 `OmniFusion` 和 `deer-flow-main` 放在同一父目录。首次构建需要下载基础镜像和依赖。初始化脚本按实际项目目录名生成 `GATEWAY_DOCKERFILE`，路径相对于 DeerFlow 构建目录。已有新版 `.env` 的主机若改过项目目录名，请同步修改此变量。将下方地址换成本机实际的局域网 IPv4。已有初始化配置的主机跳过此节。

```powershell
py -3 init-env.py --ip 192.168.0.16
docker compose config -q
docker compose build
py -3 init-gateway.py
docker compose up -d --wait --wait-timeout 240
docker compose ps
```

逐条执行，发生错误先检查失败步骤。`init-env.py` 从 `.env.example` 生成随机密码，不覆盖已有文件。`init-gateway.py` 在临时容器内完成 DeerFlow 原生管理员初始化、智能体导入和令牌签发，写回本地 `.env`。首次发布端口前完成此步骤。已有数据库的密码不会随环境变量自动更新。

## 运行模式

默认 `COMPOSE_PROFILES=ai`，启动六项基础服务、DeerFlow Gateway、原生前端和反向代理。切换模式前先执行 `docker compose --profile '*' down`。

- 仅基础服务时，将 `.env` 中的 `COMPOSE_PROFILES` 设为 `core`，`OMNI_AI_ENABLED` 设为 `false`。
- 完整模式将两项设为 `full` 和 `true`，增加 Flink 作业包、JobManager、TaskManager、管理入口和 Elasticsearch。作业包容器复制 JAR 后正常退出。
- 恢复默认模式将两项设为 `ai` 和 `true`。

保存后执行 `docker compose up -d --build`，再用 `docker compose ps -a` 查看状态。可用 `docker compose --profile full config -q` 单独检查完整模式配置。

## 局域网入口

端口绑定到 `.env` 的 `LAN_IP`，浏览器使用该地址。地址变化后更新变量并重新执行 `docker compose up -d`。HTTP 和 Kafka 的 SASL_PLAINTEXT 不加密传输，限可信局域网使用。防火墙应仅允许可信网段。原生前端经 2026 访问。

| 服务 | 默认端口 | 账号、密码变量或检查路径 |
| --- | --- | --- |
| OmniFusion | 18080 | admin / `DC_BOOTSTRAP_ADMIN_PASSWORD`（空库首启） |
| Java | 18081 | `/actuator/health` |
| Python | 18000 | `/health` |
| DeerFlow | 2026 | admin@omnifusion.example.com / `DF_ADMIN_PASSWORD` |
| Gateway | 8001 | `/health/ready` |
| PostgreSQL | 15432 | 库和用户均为 datacollect / `POSTGRES_PASSWORD` |
| Kafka | 19092 | SASL_PLAINTEXT，PLAIN，omni / `KAFKA_PASSWORD` |
| MinIO API、控制台 | 19000、19001 | omniadmin / `MINIO_ROOT_PASSWORD` |
| Flink 管理入口（full） | 18082 | admin / `FLINK_PASSWORD` |
| Elasticsearch（full） | 19200 | elastic / `ELASTIC_PASSWORD` |

## 验证边界

当前目录含 197 个工具。发现范围取决于发现主体的有效授权。验证发现、运行和工具结果时分别核对目录、执行回执与业务结果。

标准部署的 `deerflow-gateway` 与本机的 `platform-gateway` 承担相同职责，每套环境只运行一个 Gateway。首次部署先执行上面的初始化步骤。管理页登录 `admin@omnifusion.example.com`，用「智能体 → 智能体设置」管理显示名、默认模型和插件与技能绑定，用「能力中心 → 技能 → 我的技能」编辑，进入「工具与集成 → 已安装」管理 `omni_platform`。普通与无记忆智能体分别保存绑定。平台指定的本轮模型优先。全局 MCP 配置影响所有账号，仅授权可信维护者管理。

`deerflow/prepare.py` 在首次启动时复制扩展模板，在平台账号创建后将 13 个技能初始化到 `$DEER_FLOW_HOME/users/<平台用户ID>/skills/custom`。标准部署由 `DF_OWNER_USER_ID` 指定所属人，本机与 Java 的 `DC_AI_GATEWAY_OWNER_USER_ID` 一致。初始化标记 `.omni-native-skills-v1` 防止重启时恢复已删除的技能。MCP 的可写文件为 `$DEER_FLOW_HOME/config/extensions_config.json`，与 SQLite、智能体及记忆一起备份。初始化模板和公共技能只读。现有部署如已自定义扩展配置，切换前将生效文件复制到该路径并保留原凭据密钥。

保留 `omni_platform` 的名称、前缀、内部地址、发现头和 `headers_from_context`，缺失动态凭据时应拒绝调用。原生页面直接聊天不会获得平台业务权限。升级后先核对原生页面，再从 OmniFusion 新发起一轮验证工具回执。

使用 DeerFlow 管理员会话读取 `GET /api/agents/data-governance` 和 `GET /api/skills`，核对智能体的 `skills` 名单与已启用技能。平台令牌只需读取智能体，无需为此增加权限。

## Linux GIS 独立执行服务（第一、二阶段，可选）

默认入口仍使用 df_home 命名卷。仅在明确切换至 `docker-compose.gis.yml` 时，Gateway、Core、Runner 才共享预先创建的宿主机绝对目录。该入口针对新版 Compose 项目，不适用于 `compose.local.yml`、`deploy_unified_home` 或离线演示环境。Runner 只开放内部就绪检查，不接收用户脚本。详细步骤见 [GIS 部署与验证](deerflow/GIS.md)。
