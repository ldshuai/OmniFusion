# OmniFusion 单机部署

以下 PowerShell 命令都在 OmniFusion 的 `deploy` 目录执行。使用 Docker Desktop 的 Linux 容器和支持 `include` 的 Docker Compose。根目录的离线 Compose 和早期 AI 示例无需叠加。默认项目名为 `omnifusion`，使用独立命名卷。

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

OmniFusion 保持原有登录。Java 后端用 `OMNI_AI_GATEWAY_AUTH_TOKEN` 访问内网 Gateway，调用 `data-governance`。DeerFlow 通过 `deerflow/extensions_config.json` 连接 `http://core-service:8080/mcp/governance`，使用请求上下文中的工具令牌和请求 ID。配置和技能只读挂载，知识库关闭。原生管理页面使用单独的 DeerFlow 管理员登录。

首次签发的个人访问令牌有效期 365 天，只授权智能体读取、会话和运行操作。到期前在 DeerFlow 中新建同等权限令牌（权限见 `deerflow/initialize.py`），更新本地 `OMNI_AI_GATEWAY_AUTH_TOKEN` 后执行 `docker compose up -d --force-recreate --wait core-service web`。记忆代理使用 Gateway 内部凭据和初始化返回的真实用户 ID。未绑定主体时不回退到固定账号。

## 新主机首次部署

准备 Python 3.10+，将 `OmniFusion` 和 `deer-flow-main` 放在同一父目录。首次构建需要下载基础镜像和依赖。将下方地址换成本机实际的局域网 IPv4。已有初始化配置的主机跳过此节。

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

当前目录含 218 个工具。发现范围取决于发现主体的有效授权。验证发现、运行和工具结果时分别核对目录、执行回执与业务结果。

Gateway 内的智能体位于 `/app/backend/.deer-flow/users/<用户ID>/agents/data-governance`，由 `df_home` 卷持久化。导入源文件挂载到 `/opt/agent.json`，15 个技能从 `integration/deerflow/agents/skills` 只读挂载到 `/app/skills/custom`。检查时可执行以下命令。

```powershell
docker compose exec -T deerflow-gateway find /app/backend/.deer-flow/users -type d -name data-governance
docker compose exec -T deerflow-gateway find /app/skills/custom -name SKILL.md
```

使用 DeerFlow 管理员会话读取 `GET /api/agents/data-governance` 和 `GET /api/skills`，核对智能体的 `skills` 名单与已启用技能。平台令牌只需读取智能体，无需为此增加权限。
