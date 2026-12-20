# 03 · Java-MCP-Server基础框架

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[01](01-项目基线与废弃模块清理.md)、[02](02-DeerFlow部署与原生能力配置.md)

在同一个 Spring MVC 进程交付可发现、可授权、可测试的 MCP 端点。

## 1. 现有入口与改造落点

- [backend-core/pom.xml](../../backend-core/pom.xml)
- [backend-core/src/main/java/com/datacollect/auth/SecurityConfig.java](../../backend-core/src/main/java/com/datacollect/auth/SecurityConfig.java)
- [backend-core/src/main/java/com/datacollect/ai/AiServiceTokenManager.java](../../backend-core/src/main/java/com/datacollect/ai/AiServiceTokenManager.java)
- [backend-core/src/main/java/com/datacollect/ai/AiToolAuthorizationService.java](../../backend-core/src/main/java/com/datacollect/ai/AiToolAuthorizationService.java)
- [backend-core/src/main/java/com/datacollect/ai/AiInternalToolController.java](../../backend-core/src/main/java/com/datacollect/ai/AiInternalToolController.java)

**拟新增或交付**　governance/mcp 下 GovernanceMcpConfig、ToolRegistry、ToolGuard、ResultProjector。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P03-01**　沿用 Java 17、Spring MVC、Jackson 的轻量协议实现，锁定协议兼容范围，使用 DeerFlow 原生客户端验证互操作。注册 /mcp/governance，验证 initialize、协议版本、tools/list、tools/call 和关闭。
- [ ] **P03-02**　独立安全链只允许受信服务凭据和有效运行绑定。校验受众、过期、请求号及业务主体。禁止将全局工具列表用作空授权的回退。
- [ ] **P03-03**　按工具目录实现适配器，先接通 etl_list_operators 和 datasource_list。Schema 必填校验先于 Service 调用，输出只保留投影。
- [ ] **P03-04**　DeerFlow 原生发现两项工具，并核对搜索结果与实际调用。对传输中断和 Java 线程切换做身份传递验证，P06 前不开放业务写入。

## 3. 接口与数据边界

先在只读环境使用 P07 和 P08 的两个探针工具，核对 tools/list 和 tools/call。授权记录未持久化前禁止写入。

## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P03-T1 | 真实模型根据“有哪些可用算子”选择工具，编号和类别同 OperatorRegistry 对账。 |
| P03-T2 | 无凭据、过期、替换 requestId、隐藏工具名直接调用、空工具授权均拒绝且无业务写入。 |

- [ ] **交接**　协议协商日志、工具清单快照、实际模型调用与权限反例证据。
- [ ] **回退演练**　撤销插件绑定并禁用新端点，不开放旧内部通道。

[填写进度与证据](进度记录.md) · [后续阶段](04-统一问答页面与会话管理.md)
