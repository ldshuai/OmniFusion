# DeerFlow 集成资产

[部署阶段](../../docs/25-数据治理助手分阶段详细实施方案/02-DeerFlow部署与原生能力配置.md) · [MCP 设计目录](../../docs/25-数据治理助手分阶段详细实施方案/附录/MCP工具完整清单.md)

这些文件是目标配置样例，未导入运行环境。Java MCP 端点尚待开发。初始状态关闭工具连接与 AI 开关，避免样例误连已运行服务。

1. 按 [后端绑定样例](assistant-bindings.example.yml) 实现配置绑定。分别核对两个 Compose 项目的真实服务别名、模型别名和凭据来源。服务凭据只在部署环境提供。
2. 注册 [MCP 安装样例](mcp-extensions.example.json)，先维持禁用。验证请求绑定能在受信上下文中传入 omni_tool_token、omni_request_id，缺少上下文时拒绝。按 SDK 和客户端实际协商验证 Streamable HTTP。
3. 在原生维护入口安装 [技能目录](agents/skills) 各子目录，再导入 [智能体定义](agents/data-governance.deerflow-agent.json)。在有效配置中开启 tool_search.enabled。确认能按需读取技能，按部署版本为获准的文件、文档、隔离计算能力选择工具组。初始 tool_groups 为空，不可据此宣称沙箱或技能读取已可用。默认不启用子智能体和通用 Shell。
4. 只在隔离环境启用 MCP，按 P03 验证目录和真实调用，再分阶段开放。目录来自 Java 注册表中的已验收子集。审核旧安装项并避免双注册。模型切换限后端白名单。知识检索保持禁用。
5. py -3 verify-import.py 仅检查本地样例。真实导入、模型调用、记忆和工具发现必须在有效 Gateway 上另验。
