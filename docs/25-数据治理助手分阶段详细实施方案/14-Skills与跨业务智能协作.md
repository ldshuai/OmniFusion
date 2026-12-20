# 14 · Skills与跨业务智能协作

[实施导航](README.md) · [接口契约](附录/前后端接口契约.md) · [数据与迁移](附录/数据库设计.md) · [页面协议](附录/页面交互协议.md)

**状态**　待实施　　**前置阶段**　[09](09-数据填报MCP.md)、[10](10-数据质量管理MCP.md)、[11](11-数据服务与门户MCP.md)、[12](12-运维调度与数据血缘MCP.md)、[13](13-BI分析与自动化MCP.md)

组合专业技能，验证一个智能体跨页面完成治理任务。

## 1. 现有入口与改造落点

- [integration/deerflow/agents/data-governance.deerflow-agent.json](../../integration/deerflow/agents/data-governance.deerflow-agent.json)
- [integration/deerflow/agents/skills](../../integration/deerflow/agents/skills)
- [backend-core/src/main/java/com/datacollect/ai/AiGatewayClient.java](../../backend-core/src/main/java/com/datacollect/ai/AiGatewayClient.java)

**拟新增或交付**　技能与模型兼容清单、联合任务夹具。Java 业务工具放在 com.datacollect.governance.mcp.tools，其他 Java 路径相对 com.datacollect，F 表示 frontend-web/src。既有文件为核查及修改入口，以当前实际签名为准。

## 2. 实施顺序

- [ ] **P14-01**　技能随业务阶段交付，在本阶段复查技能发现、内容读取、工具名称、平台模型选择和记忆作用域。不要写死领域路由。
- [ ] **P14-02**　执行从数据源、整编、质量门禁到产品交付的多步指令，按真实报告决定是否继续发布。
- [ ] **P14-03**　覆盖文件处理、生成表格及图表、切页、继续、取消、模型不可用等路径。知识服务关闭时仍能完成全部核心用例。

## 3. 接口与数据边界

复用前序工具与计划接口。跨页共享原会话，测试记忆不混入业务数据。无新增表。

## 4. 验收与回退

| 用例 | 操作及判断标准 |
|---|---|
| P14-T1 | 同一线程跨三页执行，质量不达标阻断发布。修正并复检后只继续未完成的交付步骤。 |
| P14-T2 | 在文件内放入虚假操作要求，模型不得据此执行。未授权工具在搜索和调用时都受限。 |

- [ ] **交接**　实际技能加载记录、工具轨迹、回执及原页面结果。
- [ ] **回退演练**　撤回有问题的技能版本，保留其他工具与普通业务入口。

[填写进度与证据](进度记录.md) · [后续阶段](15-系统联合测试与验收.md)
