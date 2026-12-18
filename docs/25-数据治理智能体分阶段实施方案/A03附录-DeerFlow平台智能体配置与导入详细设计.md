# DeerFlow 平台智能体配置与导入详细设计

[A03 主任务](A03-平台智能体导入与全局会话.md) · [MCP 详设](A04附录-OmniFusion数据治理MCP%20Server与智能体工具授权详细设计.md)

## 1. 前置条件

维护者确认当前工作台使用原 admin，模型别名 omnifusion 可用。业务用户无需进入工作台。实际配置来自 A00 记录的挂载路径。A02 必须交接共享连接、旧状态清理结果与业务会话归属证据。A03 仅使用中性样例进行接入验证。

## 2. 导入材料

- 唯一 [data-governance 原生包](../../integration/deerflow/agents/data-governance.deerflow-agent.json)，format 为 deerflow.custom-agent，version=1 是原生交换格式。SOUL 为统一平台角色。memory_enabled=true，保留原生自动记忆。allowed_subagents 和 tool_groups 均为空。
- 在 admin 可用的技能挂载下按目录名安装 [整编](../../integration/deerflow/agents/skills/omni-etl/SKILL.md)、[质量](../../integration/deerflow/agents/skills/omni-quality/SKILL.md)、[问数](../../integration/deerflow/agents/skills/omni-query/SKILL.md)、[运维](../../integration/deerflow/agents/skills/omni-ops/SKILL.md)。JSON 不内嵌技能正文。核对加载时无重名、无多余通用能力。
- 先合并 [禁用态安装项](../../integration/deerflow/mcp-extensions.a03.json) 至实际 extensions 配置，保留其他设置。mcp_plugins 仅含显式 ID omni_platform。knowledge_scope 初始 disabled，A06 再核对真实空间 ID。

## 3. 原生导入和复核

1. 从项目根执行 python3 integration/deerflow/verify-import.py。脚本在现有 Gateway 的临时文件存储验证原生包、技能解析、安装 ID、导出一致性和同名冲突，不会导入正式账号。
2. 维护者在 [DeerFlow 工作台](http://127.0.0.1:2026/workspace/agents) 使用导入功能选择唯一 JSON，按 [AgentPackage](../../../deer-flow-main/backend/app/gateway/routers/agents.py) 保存。遇到 409 先导出核实，完全一致则复用；不同则停止，禁止删除或覆盖同名定义。禁止写入旧共享目录。
3. 从同一 admin 导出复核各字段、技能和工具。检查实际运行加载的系统指令、工具清单与模型。禁止通用管理、修改自身配置、脚本和旧直连工具。原生工具需在运行扩展和服务端双重限制。记录脱敏差异及实际名称。
4. 所有业务用户共用这一个定义，无用户分发、个人配置副本或 AgentStore 初始化任务。不得将 admin 凭据、会话 Cookie 或服务令牌送进模型及浏览器。

### 运行工具复核

检查 [运行组装](../../../deer-flow-main/backend/packages/harness/deerflow/agents/lead_agent/agent.py) 中的 extra_tools。具名智能体可能附带 update_agent，清空 tool_groups 不足以关闭它。A03 在 X 扩展的模型调用边界剔除管理工具，在工具执行边界再次拒绝管理、文件、脚本及子代理操作，覆盖同步与异步路径。仅限制业务运行，不拦截 DeerFlow 原生自动记忆。以中性工具清单、合成调用拒绝和定义前后摘要相同为证。若无法可靠限制则暂停对业务用户开放。A04 增加已授权 MCP 项，A06 才增开 knowledge，禁止整包覆盖已生效增量。

## 4. 单一绑定与切换

合并 [Java 绑定样例](../../integration/deerflow/assistant-bindings.example.yml)，新增 AiProperties.agentName 与 dc.ai.agent_name 绑定并验证名称。运行时用实际名称指定 assistant_id 和 context.agent_name，确认匹配 admin 名下的定义。绑定标识 bindingRef 由平台生成，不允许浏览器指定账号或智能体。

后续切换可用另名原生包。暂停新请求、结束或显式取消在途任务，改唯一配置，按 A00 串行更新后端。新绑定启用独立线程及原生记忆作用域，不复制历史。切回旧名仅恢复仍有效的本人线程。正常切换业务页面从不修改绑定。

## 5. 分阶段启用

A04 验证真实工具与出口后开放业务调用。A05 观察原生自动记忆和压缩，不再开发个人记忆功能。A06 按 [A06](A06-知识中心与治理检索.md) 将 tool_groups 改为 ["knowledge"]，同时将 knowledge_scope 调整为受限 selected，绑定已授权空间上限，实际检索按本轮平台主体取交集。A07–A10 在同一目录增加能力，禁止以页面限制跨域调用。验收结果只写入主任务交接表。
