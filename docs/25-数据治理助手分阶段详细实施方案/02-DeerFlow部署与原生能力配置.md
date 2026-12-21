# 02 · DeerFlow部署与原生能力配置

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　本机单 Gateway 迁移已验证，其他验收项按下表跟进　　**前置阶段**　[00](00-总体实施计划与依赖关系.md)

让同一平台身份通过后端连接原生 Gateway，固定角色、模型和线程。

## 1. 现有入口与改造落点

- [backend-core/src/main/java/com/datacollect/ai/AiGatewayClient.java](../../backend-core/src/main/java/com/datacollect/ai/AiGatewayClient.java)
- [backend-core/src/main/java/com/datacollect/ai/AiProperties.java](../../backend-core/src/main/java/com/datacollect/ai/AiProperties.java)
- [backend-core/src/main/resources/application.yml](../../backend-core/src/main/resources/application.yml)
- [integration/deerflow/agents/data-governance.deerflow-agent.json](../../integration/deerflow/agents/data-governance.deerflow-agent.json)
- [标准部署](../../deploy/compose.ai.yml) · [本机部署与原生维护](../../deploy/README.md)

**现有实现**　deploy/compose.ai.yml 模板、ai/gateway/DeerFlowSessionClient.java。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [x] **P02-01**　核对同级独立项目版本、有效挂载、Gateway 认证和原生管理页。建立限制访问的共享容器网络，保证两方向服务名可解析。
- [x] **P02-02**　导入智能体和专业技能，核对 data-governance 的运行身份。启用 tool_search.enabled 和原生记忆，知识检索保持禁用。模型列表由服务端过滤。
- [ ] **P02-03**　接通建线程、流、取消、事件恢复与原生记忆的查看、编辑、清空。验证相同 agent_name 下的作用域，501 时只禁用对应操作。
- [ ] **P02-04**　使用短期测试标记验证 headers_from_context。检查网关运行记录、工具参数、检查点和日志不含凭据。P03 通过后再启用 MCP 安装项。

## 3. 接口与数据边界

核验模型列表、threads、runs/stream、原生记忆 API 及双向凭证，配置与文档分离。无新增业务表。

### 本机单 Gateway 迁移记录

1. 停写后备份两套 SQLite、用户目录、原部署文件和密钥。核对数据库版本、用户及线程标识冲突。使用独立卷合并，保留原账号、角色、用户目录和会话归属，按原运行时钟偏移旧库变更序号。保留原 `default` 身份的两个历史线程。
2. 复用平台的运行镜像、平台用户 ID、访问令牌和 Java 授权链。原生前端、Nginx 和 Java 同指 `platform-gateway:8001`。模板仅供初始化，原生页面修改写入卷。清理已退役的 BI 与自动化技能绑定。
3. 合并数据为 2 个账号、1 个项目、13 个线程、14 次运行、817 个检查点、1146 条检查点写入。原生页面验证智能体显示名修改和还原，核对 13 个技能与已启用的 MCP 插件。管理接口保存技能和 MCP 配置，验证重启持久化。发现凭据能列出 197 项，不能执行工具。未提供凭据时发现和执行均返回 401。
4. 回退前停止写入并另存当前统一卷。恢复旧本机 Compose 与原 Nginx 配置，将 Java 指回原平台卷对应服务，原管理容器使用原账号库和用户目录。若旧容器已移除，先恢复其内部 SQLite。核验两端账号、会话与令牌再恢复访问。切换后的新增数据和密码不会自动同步到旧卷。

## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P02-T1 | 同一线程连续两次问答，切换允许模型后复查运行记录。另开线程核实记忆，清空测试记忆后再次读取。 |
| P02-T2 | 错误模型、不可用 Gateway、错误智能体、模型越权都应显式失败，原页面仍可操作。 |

- [ ] **交接**　有效绑定、技能发现证据、双向连通回执及无凭据泄漏记录。
- [ ] **回退演练**　回退绑定配置，关闭 AI 总开关，不改 DeerFlow 原生源码。

[填写进度与证据](进度记录.md) · [后续阶段](03-Java-MCP-Server基础框架.md)
