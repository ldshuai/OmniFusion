# OmniFusion 数据治理 MCP Server 与平台智能体工具授权详细设计

[实施手册](README.md) · [导入详设](A03附录-DeerFlow平台智能体配置与导入详细设计.md) · [A04](A04-页面上下文与受限工具.md) · [策略清单](../../integration/deerflow/mcp-policy.json)

配置已提供。路由、授权、模型工具过滤和业务联调待实施。

## 1. 复用边界与入口

| 当前实现 | 治理接入改动 |
|---|---|
| [main.py](../../python-engine/app/main.py) 在 dc-python 内已有 FastAPI、McpRegistry、/mcp/rpc、/mcp/sse、/internal/mcp/tools 和 refresh | 同一应用挂载独立的 /internal/ai/mcp/{profile}，不新增容器、端口或常驻代理。原 SSE 握手和普通 POST 不能直接假定兼容 Streamable HTTP。 |
| [server.py](../../python-engine/app/mcp_server/server.py) 动态生成本体查询、关系、动作、函数，执行中可用内部凭据 | 复用 JSON-RPC 方法分派和工具描述结构。提取无业务依赖的公共函数，保留原行为测试。新增 GovernanceRegistry，自有静态目录和独立调用分派。绝不回落 McpRegistry.call_tool、refresh 或共享 _tools。 |
| [McpAdminController](../../backend-core/src/main/java/com/datacollect/mcp/McpAdminController.java) 和 OsdkMcpView.vue 维护本体工具 | 不通过 /api/mcp/invoke 代理治理工具，不添加治理权限到本体管理页。旧端点仅服务原调用方，单独核对网络暴露与鉴权，禁止助手访问。 |
| [AiInternalToolController](../../backend-core/src/main/java/com/datacollect/ai/AiInternalToolController.java) 的 POST /internal/ai/tools/invoke 已校验服务令牌、requestId、上下文并审计 | 复用 Java 鉴权与服务分派，增加实际用户、助手、对象、时效、参数、响应及角色复核。禁止 Python 使用内部管理凭据代替本人。 |
| 现有 [tools.py](../../deploy/deerflow/omnifusion_ai/tools.py) 直接调用 Java，已有三个工具 | 复用业务接口与安全规则。A03–A05 的 tool_groups=[]，A06 只增加 knowledge。旧 Python 直连工具不提供旁路。 |

业务调用链为 Vue → Java → DeerFlow 当前智能体 → Python MCP → Java 受限业务服务，结果沿原路返回。A06 知识检索走原生 Provider，A05 只观察 DeerFlow 原生共享自动记忆，无个人偏好服务。保存、执行、预览运行、重跑、通知、源数据整改走页面授权接口，不注册成 MCP 工具。模型根据证据选用工具，允许零次、多次或追问。

## 2. 一个服务，一个安装项

由原 Python 服务注册 /internal/ai/mcp/platform。安装名与 capability.id 均为 omni_platform。A03 合并[禁用配置](../../integration/deerflow/mcp-extensions.a03.json)，A04 在路由及鉴权就绪后合并[启用配置](../../integration/deerflow/mcp-extensions.example.json)。profile 固定为 platform。tool_name_prefix=true，使用 [原生动态请求头](../../../deer-flow-main/backend/packages/harness/deerflow/mcp/context_headers.py)，缺凭据拒绝。仅放行指定内部目标，不放开全局网络限制。无后台代理或本体工具。

## 3. 传输与调用契约（A04）

在 python-engine/app/mcp_server/ 新增 governance.py 和独立路由，main.py 注册。复用当前 FastAPI，按本机 DeerFlow 所用 MCP 客户端协商协议。优先兼容的 MCP SDK 无状态 HTTP JSON 响应模式，若引入依赖先核验 requirements.txt 中 FastAPI、Pydantic 约束并锁定。不得把原 SSE 路由简单改名。用同机实际客户端跑通以下行为。

1. 仅 POST 固定路径 /internal/ai/mcp/platform，验证 Host、Origin 和内部来源。反向代理不得转发给公网页面。当前 Python 端口有宿主映射，不能只靠 /internal 前缀授权。启动发现无个人令牌，网络只允许可信 Gateway 发现。无法可靠隔离时增加仅用于发现的部署凭据并实测，不把静态凭据当作工具调用许可。
2. initialize 返回协商的 protocolVersion、serverInfo 和 tools 能力。notifications/initialized 成功返回 HTTP 202 空体，ping 返回空对象。无状态模式不发会话 ID，不提供服务端事件流则 GET 返回 405。校验协商版本、application/json 和客户端 Accept。响应对应原请求 id，协议错误按 JSON-RPC 返回 -32601 或 -32602，未知 profile 返回 404。
3. tools/list 只返回该 profile 已上线的固定 name、description、inputSchema，禁止用户数据、对象名、密钥和默认样例。启动发现可能跨用户缓存，只展示无敏感内容的能力上限。每轮在 X 的运行扩展按 Java 允许集合再过滤，检查模型真实收到的前缀名与 MCP 来源元数据。禁止字符串截断猜测来源。工具新增后刷新客户端发现缓存，进程未支持热刷新则串行重启 Gateway。
4. tools/call 校验原始名称、所属 profile、阶段开关、凭据和输入 schema。Python 将固定映射的 Java 工具名、业务参数与绑定上下文发往 core-service:8080/internal/ai/tools/invoke。调用超时不得超过本轮剩余时间。无动态 URL、任意工具名透传或自动重放。响应只接受 Java 明确成功并通过输出审查的结构。
5. 为原生 MCP 客户端返回 content 数组的 text 项，文本为下节结构序列化的 JSON。失败用 isError=true 和安全错误码。不得直接返回 HTTP 响应体、堆栈或第三方异常。Python 路由与旧本体目录互不可见，手写跨路由调用也必须被拒绝。

### 凭据和上下文

Java 在 AiGatewayClient 对平台智能体使用每次运行的 config.context.secrets，键 omni_tool_token 与 omni_request_id。按实际 thread_runs 的上下文合并规则验证运行时能读到。现有 configurable.omni_service_token 不再给平台智能体传递。不得复制到 messages、工具参数、metadata、线程存储或调试日志。DeerFlow 将二者映射至 X-AI-Service-Token 和 X-AI-Request-Id。发现阶段不得缓存某个用户的凭据。缺任何一个均终止调用。若网关过滤该字段，先用 X 运行扩展修复并复核脱敏，禁止切到静态管理令牌。

1. Java 在签发前冻结主体、实际智能体名、线程、本轮请求、快照、对象范围、允许的 Java 工具集和过期时间。令牌绑定用途、请求 ID 与随机标识，服务端保存可撤销的请求记录。收到 runId 后关联到同一记录。并行工具调用独立计数，允许一轮多次取证。到期、取消、失权或切换绑定立即失效。
2. Python 由 URL 决定 profile，由固定清单选 Java 工具。扩展 ToolInvokeRequest 增加 profile，沿用 tool、params 和 context。context 由 Java 根据有效请求恢复，忽略空占位，若传入引用则必须匹配。检查令牌绑定的 profile 与路径一致，禁止客户端或模型指定其他目录。旧入口不得接受缺 profile 的治理凭据。
3. Java 有效权限取当前登录主体角色、业务资源策略、平台工具清单、当前阶段、AiProperties.allowedTools、凭据工具集、对象范围交集。按工具和对象逐次复核，允许用户有权访问的跨域工具和对象。仅有表名、URL 或模型自述不能建立授权。关联关系不明时让用户在原页面选择授权对象。查询与聚合先过滤再计数或分页。
4. AiToolService 只接收验证后的类型化参数，禁止调用任意内部方法。先对结果投影、截断、脱敏，再经过 AiEgressGuard 和模型出口检查。敏感结果不允许借助历史、摘要、重试或异常泄漏。取消时停止发新请求并丢弃迟到结果。
5. 审计记录匿名主体、实际名、请求与调用标识、工具、资源摘要、决策、错误码和耗时。拒绝、执行失败与成功分别记录。禁用原始参数、响应和令牌落盘，不直接沿用原本体日志的原文记录方式。

### 消息样例

以下为已获授权的局部图查询。工具名使用 MCP 原名，前缀由原生客户端管理。模型不能设置身份字段。Java 和 Python 两端均拒绝额外参数。

```json
{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"etl_graph","arguments":{"pipelineRef":"p1"}}}
```

```json
{"profile":"platform","tool":"etl.graph","params":{"pipelineRef":"p1"},"context":null}
```

Java Result 成功时 data 采用以下结构。Python 仅序列化该字段，SSE 给前端返回已审核的摘要与引用。

```json
{"data":{"nodes":[{"ref":"n1","kind":"filter"}],"edges":[]},"evidenceRefs":[{"ref":"p1","revision":"r7"}],"warnings":[],"truncated":false}
```

错误字段为 code、safeMessage、retryable。令牌或上下文无效返回 AUTH_REQUIRED、SCOPE_DENIED 或 SNAPSHOT_EXPIRED，禁止泄露对象是否存在。参数非法返回 INVALID_ARGUMENT，版本变化返回 STALE_BASE，出口失败返回 OUTPUT_BLOCKED。工具不可用或超时返回 TOOL_UNAVAILABLE 或 TIMEOUT，不凭空填充结果。A04 新增 Java 业务错误到安全码的显式映射。

## 4. 工具目录与授权上限

| 阶段 | MCP 原名 → Java 名 | 入参（? 可选） | 类型 | 返回或约束 |
|---|---|---|---|---|
| A04 | context_summary → context.summary | — | 读 | 本轮已授权的最小页面摘要，不含完整草稿 |
| A04 | etl_catalog → etl.catalog | category? | 读 | 真实算子、参数和引擎支持范围 |
| A04 | ops_instance → ops.instance | instanceRef | 读 | 关联实例状态、脱敏失败分类及运行引用 |
| A07 | etl_graph → etl.graph | pipelineRef | 读 | 局部节点和连线，不返回完整脚本 |
| A07 | etl_fields → etl.fields | sourceRef | 读 | 授权字段名、类型和约束 |
| A07 | etl_validate → etl.validate | pipelineRef baseRevision operations | 校验 | 在图副本校验，返回差异、错误与警告 |
| A08 | quality_profile → quality.profile | tableRef | 读 | 有效画像统计、结构摘要与时效，附获准的上游实例及流程引用 |
| A08 | quality_rules → quality.rules | tableRef | 读 | 可用规则 ID、字段类型和参数约束 |
| A08 | quality_compare → quality.compare | reportRef baselineRef | 读 | 同口径报告差异和覆盖范围 |
| A08 | quality_validate → quality.validate | tableRef baseRevision plan | 校验 | 方案副本校验，返回规则冲突和阈值问题 |
| A09 | catalog_search → catalog.search | keyword? | 读 | 已发布且获授权的产品引用及标题 |
| A09 | catalog_metrics → catalog.metrics | productRef | 读 | 允许指标、维度、空值与抑制口径 |
| A09 | catalog_aggregate → catalog.aggregate | productRef metric dimension filters? | 统计 | 服务端完整单产品聚合，返回分组与统计口径 |
| A10 | ops_failure_summary → ops.failureSummary | start end taskRef? | 读 | 授权时间窗内失败分布与范围 |
| A10 | ops_baseline → ops.baseline | instanceRef | 读 | 昨日可比成功实例及选择依据 |
| A10 | ops_diff → ops.diff | instanceRef baselineRef | 读 | 使用实际快照返回变化和证据缺口 |

### 目录实现与参数约束

- 将 X/mcp-policy.json 作为只读资源挂载给 Java 和 Python，按 A00 记录路径。新增解析器严格检查 default=deny、唯一 platform profile、阶段编号、重复键、未注册工具、空集合与非法模式。用已注册实现与本机当前可验收阶段的开关取交集。验收期间仅向测试身份开启新增项，验收后再按业务权限开放，首个实现阶段 A04。缺失或解析失败关闭治理工具。不得将清单内容用作反射方法名。Java 逐项登记实现，配置 allowedTools 与实际开放项同步，禁止只改配置就执行新工具。
- Python 在治理模块定义严禁多余字段的 Pydantic 请求模型，输出 JSON Schema。Java 独立使用类型化 DTO 验证。清单的 required 和 optional 与两端一致。所有引用和 baseRevision 为本轮可解析的非空字符串，不能作为 SQL 或路径直接拼接。Java 负责解析真实 ID。无参数工具只接受空对象。category、metric、dimension 为目录白名单值，keyword 为有长度限制的已筛查文本，start/end 为带偏移量的 ISO 时间，按用户业务时区校验半开区间和最大跨度。
- operations 为 A07 允许的节点和边操作数组，空白画布通过快照生成临时 pipelineRef。plan 为 A08 的 planForm 候选。filters 为 A09 允许字段、运算符和类型化值的结构化条件数组。沿用各阶段上限，新增参数必须定义大小、深度、数量和超时上限。禁止接受原始 SQL、脚本、下载地址或任意嵌套透传。对照 A07–A10 原文实现业务输出，所有结果附证据和时效。
- 已有 Java 分支 etl.catalog、ops.instance、ops.failureSummary、quality.compare、catalog.search、catalog.aggregate 要适配引用、参数和输出，多余分支 quality.suggest、etl.propose 不自动开放。其余 Java 映射新增。A04 的实例和目录调用仅提供通用已授权事实，A07/A10 再补领域能力。
- context_summary 只返回当前入口获批字段。严格限制在本页所属领域，绝不借通用摘要读取其他页面或执行校验。没有可信关联引用时提示用户选择来源，禁止全局枚举。聚合要求产品统计权限，不能把聚合请求转换为读取明细。

### 跨域引用与权限

context_summary 只读发问时的页面快照。其他工具接受本轮合法引用，来源可为当前对象、用户明确选择、服务端确认的历史引用或上一步工具返回的授权关联。Java 为每个新增引用复核路径、类型、权限和版本，加入本轮短期引用集合。需要从质量报告找到上游实例和画布时，由质量服务根据真实关联返回获准的 instanceRef 和 pipelineRef，缺少关联时提示用户选择。不得根据同名表推测关联。不同域权限独立，页面路由不构成授权条件。

每项读取要求相应资源可读，校验额外检查目标编辑或创建权限，聚合另查已发布、产品授权、指标和字段策略。未保存草稿由所属会话提供，禁止跨用户复用。没有写入型 MCP 工具。切页不撤销仍在运行的合法授权，过期、退出或失权立即撤销。

## 5. 实施、验收与恢复

**阶段矩阵。** 四项专业技能不是权限角色。每个新工具在首个实现阶段登记允许与拒绝证据，A11 按工具名复用。阶段累计开放数依次为 A04 三项、A07 六项、A08 十项、A09 十三项、A10 十六项。若一个动作需要多个权限，取交集。校验无写入权。

| 工具原名 | 业务权限或资源要求 |
|---|---|
| context_summary | 有效会话和该页面对象的读取权。无页面返回 NO_PAGE，失效会话拒绝 |
| etl_catalog、etl_graph、etl_fields | 流程读取，局部图另核流程，字段另核数据源元数据 |
| etl_validate | 流程读、编辑或新建操作对应的权限，以及输入输出对象授权 |
| quality_profile、quality_rules、quality_compare | 质量读取，逐个核对表、画像或两份报告；关联引用逐端授权 |
| quality_validate | 质量读取及方案创建权限，引用规则需可用 |
| catalog_search、catalog_metrics | 产品读取、发布、有效应用授权、AI 白名单。搜索先过滤后分页 |
| catalog_aggregate | 前述产品范围加统计权限、指标及维度白名单 |
| ops_instance、ops_failure_summary、ops_baseline、ops_diff | 任务与相应业务类型读取权限。核对时间窗及每个实例归属，日志另查可见性 |

**引用传递。** 实现 X 中间件时先用两条合成运行查验 config.context.secrets → headers_from_context → Python → Java，含缺头、混用和取消后重放。路由对应同一 platform，凭据签发时只包含允许工具和授权引用边界。取得新关联后只由 Java 扩展本轮合法引用集，不接受客户端自报权限。每次 tools/call 都重新核准业务主体，模型清单过滤不能替代本步骤。

- A00–A03 检查网络、策略挂载、共享账号、禁用安装项和单包导入。身份来自 OmniFusion，admin 只负责 DeerFlow 接入。
- A04 仅上线 context_summary、etl_catalog、ops_instance。验证发现、阶段开关、动态头、并发用户互换令牌、错误实例、伪造 profile、过期和旧本体路由拒绝。确保普通问答无需强制工具。
- A05–A06 检查原生记忆与知识不能授予业务权限，Provider 不得从共享身份推定业务角色。
- A07–A10 每阶段仅增开表内该阶段的工具，复核实际发现、模型可见与 Java 决策三份清单。阶段开关在本机受控启用后验收，失败关闭新增项。
- A11 对每个工具至少验证获准和不获准两种调用，共 32 个基础用例。无参数工具用失效会话作拒绝样例。另验跨域合法关联、缺权限、版本冲突与直接伪造请求。复用已有实测证据，仅补缺口。
- 故障先在 Java 拒绝并撤销令牌，再关闭 Python 对应工具或安装项，刷新发现缓存。保留单智能体原生记忆和会话，不得回落到 admin 直连业务接口。
