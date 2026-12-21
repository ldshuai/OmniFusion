# DeerFlow 集成资产

[部署阶段](../../docs/25-数据治理助手分阶段详细实施方案/02-DeerFlow部署与原生能力配置.md) · [MCP 设计目录](../../docs/25-数据治理助手分阶段详细实施方案/附录/MCP工具完整清单.md)

本目录提供首次导入模板。运行中的智能体、用户技能及 MCP 安装通过同一个 DeerFlow Gateway 的原生页面管理，见[部署说明](../../deploy/README.md)。

- [智能体模板](agents/data-governance.deerflow-agent.json) 由部署脚本导入主智能体及无长期记忆的变体。模型由平台按本轮授权指定。
- [专业技能](agents/skills) 按所属账号初始化一次，后续修改使用「能力中心 → 技能 → 我的技能」。
- [MCP 样例](mcp-extensions.example.json) 默认禁用。[部署模板](../../deploy/deerflow/extensions_config.json) 保留只读发现和逐请求授权，首次启动写入持久化目录。不要把真实令牌写入模板。
- `python3 verify-import.py` 检查本地模板一致性。运行态另查原生管理入口和平台工具回执。
