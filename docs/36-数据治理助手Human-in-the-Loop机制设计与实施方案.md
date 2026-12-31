# OmniFusion 数据治理助手 Human-in-the-Loop（HITL）机制设计与实施方案

[项目基准](../CONTEXT.md) · [系统概要设计](23-数据治理助手系统概要设计.md) · [业务页面双向交互设计](24-数据治理助手业务页面双向交互设计.md) · [Steering 与 Follow-up 持久化调度方案](33-数据治理助手Steering与Follow-up持久化调度设计方案.md)

> **文档基线**：基于 OmniFusion 当前主干（Flyway `V35__ai_run_dispatch.sql`、207 项治理 MCP 工具、`deploy/compose.ai.yml` 直接构建上游 `deer-flow-main`）与 DeerFlow 当前代码基线（已内置 `ClarificationMiddleware` v1/v2 与 `ToolApprovalMiddleware` v2）编制。

---

## 1. 背景与建设目标

### 1.1 现状背景
OmniFusion 数据治理助手通过 `Vue 前端` ⇄ `Spring Boot AI 网关（/api/ai/v2/*）` ⇄ `DeerFlow Gateway` ⇄ `嵌入式治理 MCP（/mcp/governance）` 链路驱动 207 项平台业务工具。随着助手从“只读咨询”演进到“建流程、跑任务、改规则、发服务、空间计算”，系统面临两类矛盾需求：

1. **低扰动执行基线**：[CONTEXT.md](../CONTEXT.md) 与 [系统概要设计](23-数据治理助手系统概要设计.md) 明确规定——“明确的用户指令即为本次操作依据，创建就保存、执行就运行，不额外设置逐步确认流程；仅在目标或必要参数无法确定时追问”。
2. **高风险可控与交互可纠偏**：删除数据源/文件/流程、生产接口发布/下线、高成本批量作业重跑、参数存在歧义或越权倾向时，仅靠 System Prompt（`soul`）软约束无法提供硬安全边界；且模型发起追问时，当前前端仅降级展示纯文本，无法提供结构化选项/表单体验。

与此同时，上游 **DeerFlow 已经原生实现了完整的双轨 HITL 引擎**（结构化澄清 `ClarificationMiddleware` + 工具执行前硬审批 `ToolApprovalMiddleware` v2），但 OmniFusion 侧尚未打通协议解析、状态机持久化、审批恢复接口与前端交互卡片。

### 1.2 当前要达成的目标

#### （1）业务与体验目标
- **分层分级介入，不破坏“明确指令直达”原则**：
  - **L1（软中断：意图/参数澄清）**：当源表、目标表、坐标系、流程 ID 等关键参数缺失，或存在多种可选方案时，助手通过结构化卡片（单选/多选/表单）收集用户输入并续接，替代纯文本来回追问。
  - **L2（硬中断：高风险工具执行前审批）**：在真实调用 `/mcp/governance` 执行高风险写操作前由 DeerFlow 中间件强制暂停，向用户清晰展示“将调用什么工具、影响哪个对象、完整参数（敏感凭据脱敏）及审批理由”，支持用户**批准、修改参数后批准、拒绝并反馈原因、本会话记住此次相同操作（同工具同参数精确指纹授权）**。
  - **L3（业务编辑与平台既有审核边界清晰）**：复杂画布/规则草稿继续走 `draft_prepare` + `ui_apply_draft` 进入原业务页面；填报审核、数据产品订阅审核继续走平台 `AuthPrincipal.requireReviewer` 既有审批流，不与 Agent HITL 混淆。
- **默认智能低扰动（`auto` 模式），兼顾严格受控（`ask` 模式）**：
  - 113 项无副作用治理工具（90 `read` + 6 `page` + 5 `draft` + 8 `file` 只读导出 + 4 调试/查询类）以及 `sql-analyst` 隔离沙箱工具默认免审直通，零额外延迟；
  - 31 项删除、发布/下线/废止、业务审核、批量数据整改与高危推送控制类工具强制人工确认（`always_ask_tools`），不受自动放行或线程授权豁免；
  - 其余 63 项常规创建/更新/试跑等写操作在 `auto` 模式下由独立无工具 Reviewer LLM 根据用户原始指令与具体参数评估：指令明确且中低风险自动放行，意图不明或高风险自动升级为人工审批卡片；用户也可在会话级手动切换为严格确认（`ask`）模式。

#### （2）工程与安全目标
- **零自建工作流引擎**：100% 复用 DeerFlow 原生 LangGraph Checkpoint Interrupt / Resume 与 `ToolApprovalMiddleware` v2 协议，避免在 Java 与 Python 之间维护双套中断状态机。
- **批准不绕过平台安全底线（“Approve to try executing”）**：用户批准或 `edit` 修改参数后，仍必须通过 DeerFlow JSON Schema 校验、Java 实时 RBAC 权限重核、短期 `omni_tool_token` 重签发、`/mcp/governance` `ToolGuard` 验签以及 `OperationLedger` 幂等占位。
- **状态可持久、可恢复、无死锁**：
  - 页面刷新、跨页切换（`/assistant` ⇄ 业务页侧栏）、SSE 断线重连后，未决的审批卡片与澄清卡片均可完整恢复；
  - 审批挂起期间严格阻塞同会话并发新请求与 `FollowUpService` 自动出队（避免撞上 DeerFlow `409 approval_pending`）；
  - 用户取消待审批 Run 时自动通过 DeerFlow `all-reject` 逃生通道释放挂起检查点，杜绝会话永久卡死。

#### （3）可量化验收指标
| 维度 | 验收标准 |
|---|---|
| 只读零扰动 | 全部 113 项 `allow` 治理工具与 `sql-analyst` 隔离沙箱分析调用 0 审批弹窗、0 Reviewer LLM 额外调用 |
| 高危必拦截 | 31 项 `always_ask_tools` 名单内任一工具在 `ask`/`auto` 模式下 100% 在调用 `/mcp/governance` 之前被拦截，挂起期间 `ai_operation` 无脏占位 |
| 参数编辑与脱敏有效 | 通过 `edit` 修改合法参数后，实际落库/执行结果与修改后参数完全一致；非法参数或注入未知字段在网关与 MCP 层被 422 拦截；`password`/`secret`/`token` 等敏感字段不落明文、不回显前端 |
| 权限撤销即生效 | 审批等待期间撤销用户对应工具角色权限，点击“批准”后被 Java 侧拒绝，绝不执行工具 |
| 刷新、多波次与取消健壮性 | `waiting_approval` 状态下刷新页面 100% 恢复审批卡；单 Run 连续触发多次审批均不出现 `Upstream identity conflict`；点击停止后线程通过 `all-reject` 恢复可正常发起下一轮对话；审批挂起时 Follow-up 队列保持阻断不抢跑 |

---

## 2. 详细用户交互流程

### 2.1 会话与 Run 状态流转总览

```mermaid
stateDiagram-v2
    [*] --> idle: 打开/新建会话
    idle --> running: 用户发送消息 (POST /runs)

    running --> done: 模型正常结束
    running --> waiting_clarification: 调用 ask_clarification (软中断, 上游 run=success)
    running --> waiting_approval: 命中 ToolApprovalMiddleware (硬中断, 上游 run=waiting_for_input)
    running --> failed: 上游异常 / 鉴权失败
    running --> cancelled: 用户停止生成

    waiting_clarification --> running: 用户提交澄清卡片 (POST /runs 带 humanInputResponse)
    waiting_clarification --> running: 用户直接输入新消息覆盖

    waiting_approval --> running: 用户批准 / 改参批准 / 线程授权 / 拒绝 (POST /approvals/{requestId} -> command.resume)
    waiting_approval --> cancelled: 用户点击停止 (后端发 all-reject resume 清理挂起检查点)

    done --> idle
    failed --> idle
    cancelled --> idle
```

> **语义区分说明**：
> - `waiting_clarification` 属于**软中断**：DeerFlow 本轮 Run 已正常结束（`ai_run.state = 'done'`，`ai_run_dispatch.interaction_state = 'pending'`），仅在前端最新助手消息下方挂载可交互的 `ClarificationCard`，用户既可点击卡片提交，也可直接在输入框自由回复。
> - `waiting_approval` 属于**硬中断**：DeerFlow 图执行停在 LangGraph `interrupt()` 检查点（上游 Run 为 `waiting_for_input`，`ai_run.state = 'waiting_approval'`），线程被锁定等待审批结果。用户**必须**在审批卡片中表态（或点击停止以全拒绝退出），才能继续下一轮普通对话。

---

### 2.2 场景 A：L1 软中断 — 参数缺失/方案选择澄清流程

**典型示例**：用户说“把气象观测表去重后建一个 ETL 流程并执行”，但未指定目标写入表与去重主键。

```mermaid
sequenceDiagram
    actor U as 用户 (Vue 前端)
    participant API as OmniFusion Java 网关
    participant DF as DeerFlow Gateway
    participant MCP as 治理 MCP Server

    U->>API: POST /api/ai/v2/conversations/{id}/runs
    API->>DF: POST /api/threads/{tid}/runs/stream
    DF->>MCP: tools/call (datasource_list / get_table_schema)
    MCP-->>DF: 返回源表字段信息
    Note over DF: 模型发现缺少目标表与去重策略<br/>调用 ask_clarification (fields/options)<br/>ClarificationMiddleware 丢弃同轮并行写工具
    DF-->>API: SSE messages-tuple (ToolMessage + artifact.human_input)
    API-->>U: SSE clarification.required + run.done
    Note over API: ai_run=done<br/>ai_run_dispatch.interaction_state='pending'<br/>FollowUpGate 暂停后台自动出队
    Note over U: 在消息流底部渲染 ClarificationCard<br/>(v1 选项按钮 / v2 多字段表单)

    U->>U: 填写目标表名、选择去重键与写入模式并点击“提交”
    U->>API: POST /api/ai/v2/conversations/{id}/runs<br/>{ text: 摘要文本, humanInputResponse: { version:1, request_id, response_kind, value } }
    API->>DF: POST /api/threads/{tid}/runs/stream<br/>(input.messages[0].additional_kwargs.human_input_response)
    DF->>MCP: tools/call (etl_create_pipeline -> etl_run_pipeline)
    MCP-->>DF: 返回流程 ID 与运行实例回执
    DF-->>API: SSE text.delta + run.done
    API-->>U: 卡片切换为“已回答”只读态，展示执行结果与跳转链接
```

**前端交互细节**：
1. **`choice_with_other` 模式（v1）**：展示问题标题、背景说明（`context`）、选项按钮列表与“其他（自定义输入）”文本框；点击任一选项立即提交或勾选后点确认。
2. **`form` 模式（v2）**：按 `fields` 定义渲染表单控件（`text`/`textarea`/`number`/`select`/`multi_select`/`checkbox`/`date`），带必填校验与字段提示；提交后自动将各字段拼装为人类可读摘要写入 `text`，同时携带 `humanInputResponse` 结构化元数据。
3. **自由回复降级**：若用户未操作卡片而直接在底部输入框打字发送，视为常规新消息，原卡片自动折叠为历史态，不影响正常对话。

---

### 2.3 场景 B：L2 硬中断 — 高风险工具执行前审批流程

**典型示例**：用户说“清理掉废弃的历史临时目录并删除旧的测试数据源”，模型依次准备调用 `file_delete_folder` 或 `datasource_delete`（均属于 `always_ask_tools`）。

```mermaid
sequenceDiagram
    actor U as 用户 (Vue 前端)
    participant API as OmniFusion Java 网关
    participant DF as DeerFlow Gateway
    participant MCP as 治理 MCP Server

    U->>API: POST /api/ai/v2/conversations/{id}/runs
    API->>DF: POST /api/threads/{tid}/runs/stream (context.tool_approval_mode='auto')
    DF->>MCP: tools/call (datasource_list 查询目标 ID，在 allow_tools 中免审直通)
    MCP-->>DF: 返回数据源列表
    Note over DF: 模型发起 datasource_delete(id=12)<br/>ToolApprovalMiddleware 命中 always_ask_tools<br/>触发 LangGraph interrupt(hitl_approval v2)<br/>【尚未调用 /mcp/governance】
    DF-->>API: SSE event: values (__interrupt__: [{ kind: 'hitl_approval', actions: [...] }])
    DF-->>API: SSE event: end (上游 run status = waiting_for_input)
    API->>API: 落库 ai_approval_request (status='pending')<br/>ai_run.state='waiting_approval'<br/>ai_run_dispatch.interaction_state='pending_approval'
    API-->>U: SSE approval.required + run.waiting_approval
    Note over U: 渲染 ToolApprovalCard<br/>锁定普通输入框，提示“请先处理待确认操作”

    alt 分支 1：用户点击“批准执行” (approve) 或“本会话记住此次相同操作（同工具同参数）” (approve_thread)
        U->>API: POST /api/ai/v2/runs/{runId}/approvals/{requestId}<br/>{ responses: [{ requestId, toolCallId, optionId: 'approve' }] }
    else 分支 2：用户点击“修改参数” (edit)
        U->>U: 在卡片表单中修改目标参数（如改目标表名/过滤条件）
        U->>API: POST /api/ai/v2/runs/{runId}/approvals/{requestId}<br/>{ responses: [{ requestId, toolCallId, optionId: 'edit', args: {...} }] }
    else 分支 3：用户点击“拒绝” (reject)
        U->>U: 可选填写拒绝原因（如“保留主库，仅删临时表”）
        U->>API: POST /api/ai/v2/runs/{runId}/approvals/{requestId}<br/>{ responses: [{ requestId, toolCallId, optionId: 'reject', value: '原因' }] }
    end

    API->>API: 1. 校验 owner + pending 唯一消费<br/>2. 实时重查 RBAC (resolveAuthorizedTools)<br/>3. 重签短期 omni_tool_token (复用 runId)<br/>4. ai_run.state -> 'running', 更新 ai_approval_request
    API-->>U: 返回 202 { runId, eventsUrl }，前端续订 SSE
    API->>DF: POST /api/threads/{tid}/runs/stream<br/>{ command: { resume: { responses: [...] } }, config.context.secrets: 新 token }

    alt 批准或改参批准
        Note over DF: ToolApprovalMiddleware 校验 fingerprint 与 args schema
        DF->>MCP: tools/call (携带新 X-AI-Service-Token 与最终 args)
        Note over MCP: ToolGuard 验权 + Schema 校验 + OperationLedger 占位执行
        MCP-->>DF: 返回真实业务回执
    else 拒绝
        Note over DF: ToolApprovalMiddleware 返回 error ToolMessage<br/>不调用 MCP，模型根据拒绝原因调整方案或回复用户
    end

    DF-->>API: SSE text.delta + tool.result + end (status=success)
    API->>API: 写入 ai_message + ai_run.state='done'<br/>ai_run_dispatch.interaction_state='clear'
    API-->>U: SSE approval.resolved -> text.delta -> run.done
    Note over U: 审批卡转为“已批准/已改参批准/已拒绝”只读审计态，解锁输入框
```

---

### 2.4 场景 C：单轮并发多工具审批交互

当模型在同一个 Turn 中并行发出多个需审批工具调用（例如同时删除 2 个过期质量规则 `quality_delete_rule`）：
1. DeerFlow `combine_approval_payloads()` 自动将多个中断合并为一个 `hitl_approval` 载荷，包含 `actions[]`（每项有独立的 `request_id`、`tool_call_id`、`tool_name`、`args`、`args_schema`、`reason`、`grant_allowed`）与 `pending_tool_call_ids[]`。
2. 前端 `ToolApprovalCard.vue` 将多条 `action` 以折叠列表呈现，允许用户**逐项独立决定**（如第 1 项批准、第 2 项拒绝或改参），也提供“全部批准 / 全部拒绝”快捷按钮。
3. 仅当每一项都有明确决策后，“提交决策”按钮可点击，后端校验 `responses.size() == actions.size()` 且 `toolCallId`/`requestId` 一一匹配后，一次性通过 `command.resume` 提交给 DeerFlow。

---

### 2.5 场景 D：异常与边界交互流程

| 边界场景 | 预期交互与系统行为 |
|---|---|
| **审批挂起期间刷新页面 / 切换至业务页侧栏** | 前端调用 `GET /api/ai/v2/conversations/{id}/messages`，响应携带 `activeRun.state = 'waiting_approval'` 与 `pendingApproval` 对象；页面自动恢复半成品流式内容并重新渲染未决 `ToolApprovalCard`，不丢失上下文 |
| **审批挂起期间点击“停止生成”** | 前端调用 `POST /api/ai/v2/runs/{runId}/cancel`；后端识别 `ai_run.state == 'waiting_approval'` 后，自动向 DeerFlow 发送 `all-reject` 的 `command.resume` 释放挂起检查点，再将 `ai_approval_request` 标记为 `cancelled`、`ai_run` 标记为 `cancelled`，线程立即可发起新对话 |
| **审批挂起期间用户尝试发送新消息 / Follow-up 队列有待发消息** | 前端锁定普通发送并提示先处理审批卡；后端兜底返回 `409 Conflict`（“当前会话存在待审批操作，请先批准、拒绝或取消”）；`FollowUpGate` 将其判为阻塞态，后台队列保持暂停直到审批闭环 |
| **等待审批期间权限被管理员撤销** | 用户点击“批准”时，Java 后端在签发新 `omni_tool_token` 前重查 `resolveAuthorizedTools(user)`；若所需工具已不在授权集合内，直接返回 `403` 并自动通过 `reject` resume 通知模型权限已失效，杜绝越权执行 |
| **用户想查看或撤销本会话已授予的 `approve_thread` 权限** | 对话头部（模型选择器旁）展示“已授权 N 项”徽章，点击弹窗展示各已授权工具与**精确参数指纹摘要**（注：`approve_thread` 按工具 + 完整精确参数 + 策略摘要绑定，仅对同工具同参数再次调用生效，并非工具级通配授权），支持一键“撤销全部会话授权”（`DELETE /api/ai/v2/conversations/{id}/approvals/grants`） |
| **用户切换审批模式** | 对话输入栏提供轻量化模式开关：**智能审批（Auto，默认）** / **严格确认（Ask）**，仅影响后续新发起的 Run，通过 `context.tool_approval_mode` 传给 DeerFlow，受服务端 `allowed_modes` 白名单约束 |

---

## 3. 架构分工：可复用资产 vs 需新增/修改清单

### 3.1 DeerFlow 侧（`/opt/workspace/2026/deer-flow-main`）

| 模块 / 文件 | 归类 | 说明 |
|---|---|---|
| [middleware.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/approvals/middleware.py) (`ToolApprovalMiddleware`) | **直接复用** | 完整实现工具拦截、指纹校验、`ask/auto/full` 模式、`approve/reject/edit/approve_thread`、Schema 校验与 `interrupt()` |
| [policy.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/approvals/policy.py) & [reviewer.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/approvals/reviewer.py) | **直接复用** | 确定性边界（`effective_outcome`、`action_fingerprint`）与独立无工具 Reviewer LLM 评审 |
| [hitl_approval.py](file:///opt/workspace/2026/deer-flow-main/backend/app/gateway/hitl_approval.py) & [services.py](file:///opt/workspace/2026/deer-flow-main/backend/app/gateway/services.py) | **直接复用** | `command.resume` 校验、`resume_map` 构建、`reject_new_run_when_approval_pending`（409 守卫）、`all-reject` 逃生通道；已支持 `AUTH_SOURCE_INTERNAL` 调用 `start_run` |
| [clarification_middleware.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/agents/middlewares/clarification_middleware.py) & [human_input.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/agents/human_input.py) | **直接复用** | 完整的 `ask_clarification` v1/v2 表单协议、并行工具丢弃、未回答澄清检测 |
| [mcp/tools.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/mcp/tools.py#L1418) | **直接复用** | 已为 MCP 工具注入 `deerflow_approval_binding`，天然支持 MCP 工具的 `approve_thread` 精确指纹授权 |
| [thread_runs.py](file:///opt/workspace/2026/deer-flow-main/backend/app/gateway/routers/thread_runs.py#L107-L122) | **直接复用** | 已提供 `GET /api/threads/{tid}/tool-approvals` 与 `DELETE /api/threads/{tid}/tool-approvals/grants` |
| [tool_approvals.py](file:///opt/workspace/2026/deer-flow-main/backend/app/gateway/tool_approvals.py#L55-L59) | **按需修改（Phase 3 可选）** | 当前 `answer_approval()` 硬拒绝 `AUTH_SOURCE_INTERNAL`（403）。**Phase 1~2 无需改动**（`sql-analyst` 只读工具进 `allow_tools` 不触发 live approval）；仅在未来新增写操作子智能体时，再放通带可信人类交互声明头的内部网关调用 |

---

### 3.2 OmniFusion 后端与部署侧（`/opt/workspace/2026/1`）

| 模块 / 文件 | 归类 | 具体职责 / 变更内容 |
|---|---|---|
| [ToolRegistry.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/governance/mcp/ToolRegistry.java)、[ToolGuard.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/governance/mcp/ToolGuard.java) | **直接复用** | 207 项工具 Schema 校验、逐请求验签与实时权限守卫；审批通过后依然必经此关 |
| [GovernanceMcpController.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/governance/mcp/GovernanceMcpController.java) (`OperationLedger`) | **直接复用** | 写操作幂等占位与回执记录；因审批拦截在 MCP 调用前，不会产生脏 `ai_operation` |
| [DraftService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/interaction/DraftService.java)、`PageBridge.java` | **直接复用** | L3 草稿暂存与业务页面回填能力 |
| [AiServiceTokenManager.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/AiServiceTokenManager.java) | **直接复用** | 审批恢复时调用其 `issueToken()` 重签短期 `omni_tool_token` |
| [mcp-tools.json](file:///opt/workspace/2026/1/backend-core/src/main/resources/mcp/mcp-tools.json) | **需要修改** | 为 207 项工具在 `meta` 中补齐 `approvalPolicy`（`allow` / `auto` / `always_ask`）与面向用户的中文 `displayName` |
| [config.yaml](file:///opt/workspace/2026/1/deploy/deerflow/config.yaml)、`scripts/sync_hitl_tool_policy.py`（新增） | **需要修改 / 新增** | 在 `config.yaml` 开启 `hitl_approval`；因 `config.yaml` 在 [compose.ai.yml](file:///opt/workspace/2026/1/deploy/compose.ai.yml#L29) 中以 `:ro` 只读挂载，需通过构建/开发期脚本从 `mcp-tools.json` 自动同步带 `omni_platform_` 前缀的 `allow_tools` 与 `always_ask_tools` 并配合 `test_prepare.py` 漂移校验 |
| `V36__ai_hitl.sql`（新 Flyway 迁移） | **全新新增** | 新增 `ai_approval_request` 表；为 `ai_run_dispatch` 增加 `wave`（续跑轮次）支持；更新 `idx_ai_run_single_active`、`idx_ai_plan_active_run`、`ai_followup_run_change()`、`ai_dispatch_close_ready()` 触发器及 `ai_run_dispatch.interaction_state` 约束 |
| [DeerFlowSessionClient.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/gateway/DeerFlowSessionClient.java) | **需要修改** | 新增 `resumeRun()`（含 camelCase → snake_case 载荷转换）、`getToolApprovals()`、`revokeApprovalGrants()`；升级 `inspectRun()` 解析 `waiting_for_input` + `hitl_approval`；`buildStreamPayload()` 支持 `tool_approval_mode` 与 `human_input_response` |
| [ConversationService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/ConversationService.java) | **需要修改** | `parseGatewayEvent()` 解析 `event: values` 的 `__interrupt__` 与 `artifact.human_input`；`executeTurn()` 支持 `waiting_approval` 挂起与恢复；`notifySubscribers()`/`replayAndSubscribe()` 适配 `run.waiting_approval` 温和结束当前等待流；`getMessages()` 快照返回未决审批/澄清并将审批事件纳入 `turn.events` 审计白名单；`deleteConversation()` 与 `branch()` 增加 `waiting_approval` 保护 |
| [RunDispatchService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/RunDispatchService.java)、[UpstreamCancellation.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/execution/UpstreamCancellation.java) | **需要修改** | 支持同一 `ai_run` 多次审批恢复波次（`resume` 派发重置 `admission_key`/`upstream_run_id`/`wave`、允许 `attachResume()` 更新 `ai_run.upstream_run_id`）；`scan()` 避免对 `settled + pending_approval` 无意义高频轮询；取消 `waiting_approval` 时走 `all-reject` 持久化清理而非 `/cancel` |
| `ApprovalService.java`（新服务） | **全新新增** | 封装 `ai_approval_request` 持久化、单次消费锁、敏感参数（如 `password`/`secret`）脱敏、审批决策 Schema 预检、实时 RBAC 复核、工具元信息中文装饰、以及 `all-reject` 取消清理 |
| [AiV2Controller.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/AiV2Controller.java)、[FollowUpService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpService.java) | **需要修改** | 新增 `/conversations/{id}/approvals`、`/runs/{runId}/approvals/{requestId}`、`/conversations/{id}/approvals/grants` 接口；扩展 `POST /runs` 与 **`FollowUpService.Input`/`submit()`** 透传 `approvalMode` 与 `humanInputResponse`；更新 `FollowUpService` 的 `current()`、`hardBlock()`（新增 `APPROVAL_REQUIRED`）与 `guardChange()` |
| [ExecutionControlService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/execution/ExecutionControlService.java)、[PlanStateTransitions.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/execution/PlanStateTransitions.java)、[FollowUpGate.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpGate.java) | **需要修改** | 停止 `waiting_approval` Run 时走 `all-reject` resume；`PlanStateTransitions.active()` 与 `ExecutionControlService.active()` 将 `waiting_approval` 视为活跃态防计划误回退；`FollowUpGate` 将 `waiting_approval` 与 `pending_approval` 识别为阻塞态 |

---

### 3.3 OmniFusion 前端侧（`frontend-web/`）

| 模块 / 文件 | 归类 | 具体职责 / 变更内容 |
|---|---|---|
| `streamSse()`（[aiV2.ts](file:///opt/workspace/2026/1/frontend-web/src/api/aiV2.ts#L280-L333)） | **直接复用** | 已支持同源鉴权、`Last-Event-ID` 断线重连与任意 `event:` 帧分发 |
| `Details.vue`、`PageRegistry.ts`、侧栏与主问答共享状态 | **直接复用** | 跨页共享同一 `aiV2State`，审批卡天然同时工作于 `/assistant` 与业务页侧栏 |
| [aiV2.ts](file:///opt/workspace/2026/1/frontend-web/src/api/aiV2.ts) | **需要修改** | 新增审批与澄清类型定义、`getApprovals()`、`submitApproval()`、`revokeApprovalGrants()`；扩展 `startRun()` 支持 `approvalMode` 与 `humanInputResponse` |
| [aiV2Store.ts](file:///opt/workspace/2026/1/frontend-web/src/stores/aiV2Store.ts) | **需要修改** | 扩展 `runState`（增加 `'waiting_approval'`），维护 `pendingApproval` / `pendingClarification` / `approvalMode` / `threadGrants`，处理新增 SSE 事件并支持刷新恢复 |
| `ToolApprovalCard.vue` | **全新新增** | 工具审批主卡片（单工具/批量多工具列表、中文语义与风险标签、参数只读预览、基于 `args_schema` 的参数编辑表单、四类决策按钮） |
| `ClarificationCard.vue` | **全新新增** | 结构化澄清卡片（支持 `free_text` / `choice_with_other` / `form` v2 全部 7 种字段类型） |
| `ApprovalGrantsPopover.vue` | **全新新增** | 会话头部“已授权操作”查看与一键撤销弹窗 |
| `AiChatView.vue`、`AiAssistantSidebar.vue` | **需要修改** | 挂载审批/澄清卡片与授权管理入口；在 `waiting_approval` 态下切换输入框为待确认提示横幅；增加 `Auto / Ask` 模式切换器 |

---

## 4. 详细实现步骤

实施分为 **3 个增量可交付阶段**，每个阶段均可独立验证与上线，避免一次性大改带来回归风险。

---

### 阶段一：L1 结构化澄清闭环（低风险先行）

#### 步骤 1.1：后端透传 `human_input_request` 与 `human_input_response`
1. **修改 [ConversationService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/ConversationService.java) 的 `parseGatewayEvent()`**：
   - 在 `tool` / `toolmessage` 分支中，检查 `msg.get("artifact")` 是否存在 `human_input` 且 `kind == "human_input_request"`。
   - 若存在，额外产出一个 `ParsedStreamItem("clarification.required", humanInputMap)`，其中保留 `version`、`request_id`、`clarification_type`、`question`、`context`、`input_mode`、`options`、`fields`。
   - 原 `msg.get("content")` 仍作为兜底文本保留（供导出与旧客户端降级），避免历史文本展示退化。
2. **修改 `ConversationService.getMessages()`**：
   - 当会话最新一条已完成 Run 的 `ai_run_dispatch.interaction_state = 'pending'` 时，从 `ai_event` 取该 Run 最新一条 `clarification.required` 载荷，作为 `pendingClarification` 返回给前端，保证刷新页面卡片不丢失。
3. **修改 [AiV2Controller.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/AiV2Controller.java)、[FollowUpService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpService.java) 与 [DeerFlowSessionClient.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/gateway/DeerFlowSessionClient.java)**：
   - `POST /api/ai/v2/conversations/{id}/runs` 接收可选 `humanInputResponse` 对象（校验 `version == 1`、`kind == "human_input_response"`、`requestId`、`responseKind in ("text","option")`、`value` 非空）。
   - **关键（Follow-up 启用路径）**：由于开启 `omni.follow-up.dispatch-enabled=true` 后 `AiV2Controller.startRun()` 会路由至 `followUps.submit()`，必须同步扩展 `FollowUpService.Input`、`submit()` 与 `RunDispatchService.Snapshot`，透传 `humanInputResponse`（并在存在未决澄清 `pendingReply()` 时支持直接回复入队/下发），避免该字段在持久化调度模式下被静默丢弃。
   - `DeerFlowSessionClient.buildStreamPayload()` 当存在 `humanInputResponse` 时，将 `input.messages[0]` 构造为：
     ```json
     {
       "role": "user",
       "content": "<userText>",
       "additional_kwargs": {
         "human_input_response": {
           "version": 1,
           "kind": "human_input_response",
           "source": "ask_clarification",
           "request_id": "<requestId>",
           "response_kind": "option|text",
           "option_id": "<optionId>",
           "value": "<value>"
         }
       }
     }
     ```
   - 同步把 `humanInputResponse` 纳入 `RunDispatchService.Snapshot`，确保持久化派发重试时元数据不丢失。

#### 步骤 1.2：前端实现 `ClarificationCard.vue` 并接入 `aiV2Store.ts`
1. 在 [aiV2.ts](file:///opt/workspace/2026/1/frontend-web/src/api/aiV2.ts) 新增 `ClarificationRequest`、`ClarificationField`、`HumanInputResponse` 接口，扩展 `startRun()` 参数。
2. 在 [aiV2Store.ts](file:///opt/workspace/2026/1/frontend-web/src/stores/aiV2Store.ts) 监听 `evt.event === 'clarification.required'` 写入 `aiV2State.pendingClarification`，并在新消息发送成功或加载新会话时清空。
3. 新建 `frontend-web/src/assistant/chat/ClarificationCard.vue`：
   - 按 `input_mode` 分支渲染：`free_text`（单文本框）、`choice_with_other`（选项按钮 + “其他”补充输入）、`form`（遍历 `fields` 渲染 Element Plus / 原生表单控件并校验 `required`）；
   - 提交时组装人类可读 `text`（表单模式按 `字段名：值` 多行拼接）与 `humanInputResponse`，调用 `sendV2Message`。
4. 在 `AiChatView.vue` 与 `AiAssistantSidebar.vue` 消息列表末尾挂载 `ClarificationCard.vue`。

**阶段一验证**：触发缺失目标表/多方案场景（如“帮我新建一个清洗流程并运行”），验证模型调用 `ask_clarification` 后前端渲染选项/表单卡、刷新后仍可见、提交后 DeerFlow 正常续跑且 `ai_run_dispatch.interaction_state` 变为 `clear`。

---

### 阶段二：L2 主智能体硬审批与状态机闭环（核心交付）

#### 步骤 2.1：治理 MCP 工具风险分级与 DeerFlow 配置自动化
1. **在 [mcp-tools.json](file:///opt/workspace/2026/1/backend-core/src/main/resources/mcp/mcp-tools.json) 为全部 207 项工具补充 `meta.approvalPolicy`（精确合计 `113 + 31 + 63 = 207`）**：
   - `allow`（免审直通，共 **113** 项）：
     - 全部 90 项 `kind = "read"`（含 `sql_list_datasources`、`sql_describe_schema`、`sql_query_readonly`、`sql_export_to_workspace`、`sql_publish_outputs`）；
     - 全部 6 项 `kind = "page"`（`ui_navigate`、`ui_open_dialog`、`ui_highlight`、`ui_focus_node`、`ui_apply_draft`、`ui_show_result`）；
     - 全部 5 项 `kind = "draft"`（`draft_prepare`、`etl_apply_patch`、`etl_new_dag`、`plan_create`、`plan_update`）；
     - 全部 8 项 `kind = "file"` 只读导出/下载类（`file_download`、`form_export_*`、`quality_export_errors`、`service_export_call_logs`、`portal_download_*`）；
     - 4 项无副作用查询/调试类：`sandbox_job_status`、`spider_debug`、`service_debug_api`、`realtime_simulate`。
   - `always_ask`（强制人工确认，禁用线程级授权，共 **31** 项）：
     - 删除类（17 项）：`datasource_delete`、`file_delete`、`file_delete_folder`、`etl_delete_pipeline`、`quality_delete_model`、`quality_delete_rule`、`quality_delete_plan`、`quality_delete_alert_channel`、`realtime_delete`、`service_delete_resource`、`service_delete_api`、`service_delete_alert_rule`、`service_delete_app`、`portal_delete_tag`、`portal_delete_product`、`portal_delete_push_job`、`spider_delete`；
     - 生产服务/作业高影响控制类（8 项）：`service_publish_api`、`service_offline_api`、`service_deprecate_api`、`service_rollback_api_version`、`service_clear_api_cache`、`realtime_stop`、`ops_rerun`、`plan_cancel`；
     - 业务审核、批量数据整改、空间写回与对外推送类（6 项）：`form_audit`、`portal_review_subscription`、`quality_batch_fix_errors`、`sandbox_publish_outputs`、`portal_push_product`、`portal_trigger_push_job`。
   - `auto`（其余 **63** 项常规 `write`/`execute`/`gis`，如 `etl_create_pipeline`、`etl_run_pipeline`、`quality_run_plan`、`datasource_create`、`sandbox_stage_inputs`、`sandbox_execute` 等）：交由 `auto` 模式 Reviewer LLM 结合用户指令上下文动态判定。
2. **更新 [config.yaml](file:///opt/workspace/2026/1/deploy/deerflow/config.yaml) 并处理 `sql-analyst` 沙箱内置工具**：
   - **只读挂载约束**：[compose.ai.yml](file:///opt/workspace/2026/1/deploy/compose.ai.yml#L29) 将 `deploy/deerflow/config.yaml` 以 `:ro` 挂载进容器，因此**不可**在容器启动脚本 `prepare.py` 中直接回写 `/app/backend/config.yaml`。改为提供离线同步脚本 `scripts/sync_hitl_tool_policy.py`（从 `mcp-tools.json` 导出带 `omni_platform_` 前缀的 `allow_tools` 与 `always_ask_tools` 写入 `deploy/deerflow/config.yaml`），并在 `deploy/deerflow/test_prepare.py` 增加漂移与冲突单测（验证与 `mcp-tools.json` 一致且三名单两两不相交）。
   - **`sql-analyst` 沙箱防 403 卡死策略**：主智能体 `data-governance` 的 `tool_groups` 仅有 `["file:read"]`（本身无法调用 `write_file`/`str_replace`/`bash`），仅隔离沙箱子智能体 `sql-analyst` 拥有这三个工具；而 `is_routine_tool()` 不豁免这三个工具，若在 `sql-analyst` 中触发 Live Approval 会因 `AUTH_SOURCE_INTERNAL` 被 DeerFlow `tool_approvals.py` 403 拒收而卡死至 300s 超时。**Phase 2 将 `write_file`、`str_replace`、`bash` 纳入 `allow_tools`**（隔离沙箱内仅操作 `/mnt/user-data/workspace` 且无业务库直连权限），保证 `sql-analyst` 顺畅运行；Phase 3 如需对子智能体高危命令弹窗审批，再按步骤 3.4 放通 Live Approval。
   - 在 `deploy/deerflow/config.yaml` 启用 `hitl_approval`：
     - `enabled: true`
     - `default_mode: auto`
     - `allowed_modes: [ask, auto]`
     - `review_unknown_tools: true`
     - `non_interactive: deny`
     - `max_actions: 16`

#### 步骤 2.2：编写 Flyway 迁移 `V36__ai_hitl.sql`
在 `backend-core/src/main/resources/db/migration/V36__ai_hitl.sql` 中执行四项精确变更（**严禁破坏既有 `V34`/`V35` 触发器与唯一约束**）：

```sql
-- 1. 审批请求持久化表（归属 owner + conversation + run，作为刷新恢复与审计事实源）
CREATE TABLE ai_approval_request (
    request_id        TEXT PRIMARY KEY,
    run_id            UUID NOT NULL REFERENCES ai_run(id) ON DELETE CASCADE,
    conversation_id   UUID NOT NULL REFERENCES ai_conversation(id) ON DELETE CASCADE,
    owner_id          BIGINT NOT NULL,
    upstream_run_id   TEXT,
    kind              TEXT NOT NULL DEFAULT 'hitl_approval',
    status            TEXT NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending','approved','edited','rejected','cancelled','expired')),
    payload           JSONB NOT NULL,
    decision_payload  JSONB,
    resolved_by       BIGINT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at       TIMESTAMPTZ
);
CREATE INDEX ix_ai_approval_conv_pending
    ON ai_approval_request (conversation_id, created_at DESC)
    WHERE status = 'pending';
CREATE INDEX ix_ai_approval_run
    ON ai_approval_request (run_id, created_at DESC);

-- 2. 扩展活跃 Run 唯一索引，将 waiting_approval 纳入互斥（防止审批期间并发新 Run 或并发续跑计划）
DROP INDEX IF EXISTS idx_ai_run_single_active;
CREATE UNIQUE INDEX idx_ai_run_single_active
    ON ai_run (conversation_id)
    WHERE state IN ('running', 'waiting_approval');

DROP INDEX IF EXISTS idx_ai_plan_active_run;
CREATE UNIQUE INDEX idx_ai_plan_active_run
    ON ai_run (plan_id)
    WHERE plan_id IS NOT NULL AND state IN ('running', 'waiting_approval');

-- 3. 扩展 ai_run_dispatch：支持同一 ai_run 多次审批恢复波次（wave）与审批挂起状态
--    DeerFlow command.resume 会产生新的 upstream_run_id；引入 wave 后每次恢复可重置
--    admission_key / upstream_run_id / state='ready' 并保留完整持久化派发与崩溃对账语义。
ALTER TABLE ai_run_dispatch ADD COLUMN IF NOT EXISTS wave INT NOT NULL DEFAULT 0;
ALTER TABLE ai_run_dispatch DROP CONSTRAINT IF EXISTS ai_run_dispatch_interaction_state_check;
ALTER TABLE ai_run_dispatch ADD CONSTRAINT ai_run_dispatch_interaction_state_check
    CHECK (interaction_state IN ('unknown','pending','pending_approval','clear'));

-- 4. 关键：更新 V34 的 ai_followup_run_change() 与 V35 的 ai_dispatch_close_ready() 触发器！
--    (a) V34 原触发器对 NEW.state <> 'running' 一律结算 inbox 为 done/unanswered；
--        必须排除 'waiting_approval'，否则进入审批挂起会误结算 inbox 甚至触发 CHECK 崩溃！
--    (b) V35 原触发器仅在 OLD.state='running' -> 'cancelled' 时关闭 dispatch；
--        需扩展至 OLD.state IN ('running','waiting_approval')（已发出的审批取消由 all-reject 清理完成后关闭）。
CREATE OR REPLACE FUNCTION ai_followup_run_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='INSERT' THEN
   INSERT INTO ai_inbox_schedule(conversation_id,latest_run_id)
   VALUES(NEW.conversation_id,NEW.id)
   ON CONFLICT(conversation_id) DO UPDATE SET latest_run_id=NEW.id,
       inbox_revision=ai_inbox_schedule.inbox_revision+1,wake_at=now();
 ELSIF NEW.state NOT IN ('running', 'waiting_approval')
       AND (OLD.state IS DISTINCT FROM NEW.state OR NEW.answer_message_id IS DISTINCT FROM OLD.answer_message_id) THEN
   IF NEW.state<>'done' OR NEW.answer_message_id IS NOT NULL THEN
     UPDATE ai_conversation_inbox SET
       status=CASE WHEN NEW.state='done' AND EXISTS(SELECT FROM ai_message WHERE id=NEW.answer_message_id
            AND conversation_id=NEW.conversation_id AND (trim(body)<>'' OR artifacts<>'[]'::jsonb)) THEN 'done' ELSE 'unanswered' END,
       reason=CASE NEW.state WHEN 'cancelled' THEN 'run_cancelled' WHEN 'failed' THEN 'run_failed'
          ELSE CASE WHEN NOT EXISTS(SELECT FROM ai_message WHERE id=NEW.answer_message_id
            AND conversation_id=NEW.conversation_id AND (trim(body)<>'' OR artifacts<>'[]'::jsonb)) THEN 'no_answer' END END,
       answer_message_id=NEW.answer_message_id, revision=revision+1, updated_at=now(), settled_at=now()
       WHERE dispatched_run_id=NEW.id AND status='placed';
   END IF;
   UPDATE ai_inbox_schedule SET wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=NEW.conversation_id;
 ELSIF NEW.state = 'waiting_approval' AND OLD.state IS DISTINCT FROM NEW.state THEN
   UPDATE ai_inbox_schedule SET wake_at=now(),inbox_revision=inbox_revision+1 WHERE conversation_id=NEW.conversation_id;
 END IF;
 RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS ai_dispatch_close_ready ON ai_run;
CREATE TRIGGER ai_dispatch_close_ready AFTER UPDATE OF state ON ai_run
    FOR EACH ROW WHEN (OLD.state IN ('running', 'waiting_approval') AND NEW.state='cancelled')
    EXECUTE FUNCTION ai_dispatch_close_ready();

-- 5. 优化扫描索引：settled + pending_approval 处于等待人类点击态，无需每 1.5s 唤醒 scan() 空转
DROP INDEX IF EXISTS ix_ai_dispatch_due;
CREATE INDEX ix_ai_dispatch_due ON ai_run_dispatch(next_at, lease_until)
    WHERE state NOT IN ('settled','cancelled')
       OR interaction_state NOT IN ('clear','pending_approval');
```

#### 步骤 2.3：扩展 `DeerFlowSessionClient` 协议层
修改 [DeerFlowSessionClient.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/gateway/DeerFlowSessionClient.java)：
1. **扩展 `RunEvidence` 记录**：新增 `Map<String, Object> approvalPayload` 字段。
2. **升级 `inspectRun(...)`**：
   - 当上游 Run `status` 为 `"waiting_for_input"` 时：
     - 优先读取 `run.path("metadata").path("hitl_approval")`；若缺失则调用 `/api/threads/{thread}/state` 读取 `tasks[*].interrupts[*].value` 中 `kind == "hitl_approval"` 的载荷；
     - 若拿到有效载荷，返回 `interaction = "pending_approval"` 及 `approvalPayload`；否则保持 `"unknown"`。
3. **新增 `resumeRun(...)`**：
   - 签名：`resumeRun(String threadId, String requestId, String ownerDigest, String modelId, Map<String, Object> pageContext, List<String> toolScopes, List<Map<String, Object>> responses, Consumer<String> onUpstreamRunId, Consumer<GatewayEvent> onEvent, DispatchIdentity identity)`。
   - **重签短期 `omni_tool_token`**：以本次实时授权的 `toolScopes` 和原 `requestId`（即 `runId.toString()`）调用 `tokenManager.issueToken(...)`。
   - **字段命名转换（防 422）**：将前端/Java 侧的 camelCase 决策项显式映射为 DeerFlow 要求的 `snake_case`：`requestId` → `request_id`、`toolCallId` → `tool_call_id`、`optionId` → `option_id`、`args` → `args`、`value` → `value`。
   - 构造请求体：复用 `buildStreamPayload` 的 `config`（含新 `secrets`）、`context`（含 `model_name`、`agent_name`、`tool_approval_mode`）与 `stream_mode: ["messages-tuple", "values"]`，**移除 `input` 字段，写入 `command: { "resume": { "responses": snakeCaseResponses } }`**。
   - 若带 `identity`（持久化派发），传入新波次的 `Idempotency-Key`（`sha256(dispatchScope|owner|conv|thread|run|wave)`）与 `on_disconnect: "continue"`，同时在 `metadata` 中携带新波次的 `omni_admission_key` 与 `omni_request_digest`，保证 `inspectRun()` 的 `matches()` 精确识别本次续跑对应的上游 Run。
4. **新增 `listToolApprovals(String threadId, Long omniOwnerId)` 与 `revokeApprovalGrants(String threadId, Long omniOwnerId)`**：对接 DeerFlow `GET /api/threads/{tid}/tool-approvals` 与 `DELETE /api/threads/{tid}/tool-approvals/grants`。

#### 步骤 2.4：实现 `ApprovalService` 与 `ConversationService` 挂起/恢复流
1. **新建 `backend-core/src/main/java/com/datacollect/ai/conversation/ApprovalService.java`**：
   - `recordPendingApproval(UUID runId, UUID conversationId, Long ownerId, String upstreamRunId, Map<String, Object> payload)`：幂等写入 `ai_approval_request`（`ON CONFLICT (request_id) DO NOTHING`），用 `ToolRegistry` 装饰每条 action 的 `displayName`、`description`、`kind`、`riskLevel`（剥离 `omni_platform_` 前缀映射），并**对敏感参数字段（`password`、`passwd`、`secret`、`token`、`apiKey` 等）做脱敏掩码处理**，避免数据库明文存储或向前端回显数据源/应用凭据。
   - `resolveApproval(AuthPrincipal user, UUID runId, String requestId, List<Map<String, Object>> responses)`：
     - 开启事务锁住 `ai_conversation` 与 `ai_run`（校验 `ai_run.state == 'waiting_approval'` 与归属权）；
     - 校验 `ai_approval_request.status == 'pending'`（若已处理且提交内容完全一致则幂等返回，否则 `409 Conflict`）；
     - 校验 `responses` 数量与 `pending_tool_call_ids` / `request_id` 完整匹配、`option_id` 属于 `allowed_decisions`；
     - 若存在非 `reject` 决策，**实时调用 `AiV2Controller.resolveAuthorizedTools(user)` 核查该用户当前仍持有目标工具权限**；若权限已被撤销，返回 `403` 或自动转 `reject`；
     - 原子更新 `ai_approval_request.status`（`approved`/`edited`/`rejected`）与 `ai_run.state = 'running'`，写入 `approval.resolved` 事件；
     - **持久化派发波次切换（关键）**：若启用 `RunDispatchService`，在同一事务内调用 `runDispatch.prepareResume(runId, newWaveSnapshotWithResponses)` 将 `ai_run_dispatch` 的 `wave = wave + 1`、`state = 'ready'`、`interaction_state = 'unknown'`、重新计算 `admission_key` 与 `request_digest`、清空旧 `upstream_run_id`（并在 `attachResume()` 允许覆写 `ai_run.upstream_run_id` 为新上游 Run ID），随后事务提交后由 `RunDispatchService.wake(runId)` 可靠派发，避免与首轮 `upstream_run_id` 发生 `Upstream identity conflict`；未启用持久化派发时由 `afterCommit` 异步调用 `ConversationService.resumeUpstreamRun(...)`。
   - `cancelWaitingApproval(Long ownerId, UUID runId, String reason)`：读取该 Run 所有 `pending` 审批项，构造 `all-reject` 的 `responses` 列表调用 DeerFlow `resumeRun` 清理挂起检查点（不走仅发 `/cancel` 的 `UpstreamCancellation` 队列；若上游网络临时失败则记录待重试控制任务直至确认无挂起中断），再将 `ai_approval_request` 置为 `cancelled`、`ai_run` 置为 `cancelled`、`ai_run_dispatch` 置为 `cancelled / clear`。
2. **修改 [ConversationService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/ConversationService.java)**：
   - **`parseGatewayEvent()`**：新增 `else if ("values".equals(eventType))` 分支，解析顶层 `__interrupt__` 数组，识别 `value.kind == "hitl_approval"`，去重后发射 `ParsedStreamItem("approval.required", combinedPayload)`。
   - **`executeTurn()`**：
     - 当流捕获到 `approval.required` 或 `evidence.status() == "waiting_for_input"` 时，不走 `run.failed` 也不调用 `PlanStateTransitions.cancelReserved()`，而是调用新方法 `pauseForApproval(runId, lease, approvalPayload)`：
       - 持久化 `ai_approval_request`；
       - 在事务中将 `ai_run.state` 更新为 `'waiting_approval'`（不写最终 `ai_message`，保留已有 `text.delta` 在 `ai_event` 中）；
       - 更新 `ai_run_dispatch` 为 `state = 'settled', interaction_state = 'pending_approval'`（同时**保留 `snapshot` 中的 `thread/project/agent/model/page/files/scopes`** 供后续恢复复用，不要清空）；
       - 写入 `run.waiting_approval` 事件并通知 SSE 订阅者；
     - **SSE 连接收尾对齐**：更新 `notifySubscribers()`，当事件为 `run.waiting_approval` 时与 `run.done`/`run.failed` 一样调用 `completeEmitters(runId)` 温和关闭当前等待流（前端收到 `run.waiting_approval` 后不触发断线重连，待用户提交审批后再从 `lastSeq` 重新订阅），且 `replayAndSubscribe()` 对 `waiting_approval` 态重放完缺失事件后立即完成，避免长时间空挂 Servlet 异步连接占用 Tomcat 线程。
     - 新增 `resumeUpstreamRun(...)`：复用原 `runId` 的 `assistantBuf`（从 `ai_event` 恢复已输出前缀），调用 `deerFlow.resumeRun(...)`，继续追加 `text.delta` / `tool.*` 事件，若后续再次命中审批则再次进入 `waiting_approval`，直至真正 `run.done` 写入完整 `ai_message`。
   - **`getMessages()`**：
     - 将 `activeRun` 的查询条件从 `state = 'running'` 改为 `state IN ('running', 'waiting_approval')`；当为 `waiting_approval` 时额外返回 `pendingApproval` 对象；
     - 将 `turns` 历史事件查询 SQL 中的白名单 `e.kind IN ('tool.started','tool.result','artifact','run.failed','plan.step')` 扩展加入 `'approval.required','approval.resolved','clarification.required'`，保证已完成对话刷新后仍完整展示审批审计轨迹。
   - **`placeAcceptedRun()` / `deleteConversation()` / `branch()`**：把原先检查 `state = 'running'` 的防重与删除拦截条件统一扩展为 `state IN ('running', 'waiting_approval')`。

#### 步骤 2.5：暴露 REST 审批接口（[AiV2Controller.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/AiV2Controller.java)）
新增以下端点（全部走 `@AuthenticationPrincipal AuthPrincipal user` 标准鉴权）：
- `GET /api/ai/v2/conversations/{id}/approvals`：返回 `{ pending: [...], grants: [...] }`（`pending` 来自 `ai_approval_request`，`grants` 来自 DeerFlow `listToolApprovals`）。
- `POST /api/ai/v2/runs/{runId}/approvals/{requestId}`：提交审批决策，返回 `202 Accepted` 及 `{ runId, eventsUrl, accepted: true }`。
- `DELETE /api/ai/v2/conversations/{id}/approvals/grants`：调用 DeerFlow 撤销当前会话全部线程级授权。
- 修改 `POST /api/ai/v2/conversations/{id}/runs`：接收并透传 `approvalMode`（仅允许 `ask` / `auto`）。

#### 步骤 2.6：前端实现 `ToolApprovalCard.vue` 并打通审批流
1. **扩展 [aiV2.ts](file:///opt/workspace/2026/1/frontend-web/src/api/aiV2.ts)**：新增 `ApprovalAction`、`ApprovalRequest`、`ApprovalDecisionInput` 类型及 `getApprovals`、`submitApproval`、`revokeApprovalGrants` API。
2. **扩展 [aiV2Store.ts](file:///opt/workspace/2026/1/frontend-web/src/stores/aiV2Store.ts)**：
   - `runState` 扩展为 `'idle' | 'running' | 'waiting_approval' | 'failed'`；
   - `subscribeV2Run()` 处理：
     - `approval.required` → 设置 `aiV2State.pendingApproval = evt.data`；
     - `run.waiting_approval` → 设置 `aiV2State.runState = 'waiting_approval'`，关闭当前等待流（不触发错误重连）；
     - `approval.resolved` → 清除或标记 `pendingApproval` 为已提交；
   - 新增 `submitV2Approval(requestId, responses)`：调用 `POST /runs/{runId}/approvals/{requestId}`，成功后将 `runState` 置回 `'running'` 并以当前 `lastSeqByRun[runId]` 重新调用 `subscribeV2Run(runId, lastSeq)` 无缝续接后续流。
   - 在 `restoreRun()` 中支持 `activeRun.state === 'waiting_approval'`，恢复 `partialBody` 与 `pendingApproval` 而不发起无效 SSE 订阅。
3. **新建 `frontend-web/src/assistant/chat/ToolApprovalCard.vue`**：
   - 展示审批头部（风险徽章 + 审批原因 `reason` + 待确认工具数）；
   - 逐项展示工具中文名称（`displayName`）、目标对象摘要、只读 JSON/键值参数预览；
   - 操作区：支持**批准**、**拒绝（展开原因输入框）**、以及 `grant_allowed === true` 时的**本会话允许此精确操作**。
4. **修改 `AiChatView.vue` 与 `AiAssistantSidebar.vue`**：
   - 在当前运行消息区域挂载 `ToolApprovalCard.vue`；
   - 当 `runState === 'waiting_approval'` 时，禁用普通发送按钮并在输入区上方显示引导横幅（含快捷“停止并取消待审批操作”按钮）。

**阶段二验证**：
- 端到端测试 1（免审）：提问“列出所有数据源并查看第 1 张表结构” → 全程无弹窗、无 `waiting_approval`。
- 端到端测试 2（自动放行）：在 `auto` 模式下明确指令“基于表 A 创建 ETL 草稿/流程” → Reviewer LLM 判中风险显式授权并放行。
- 端到端测试 3（强制拦截 + 批准/拒绝/刷新）：指令“删除测试数据源 X” → 触发 `ToolApprovalCard`，检查数据库 `ai_operation` 此时无记录；刷新页面卡片仍在；点拒绝后模型改方案且数据源未删；重新触发点批准后成功删除并生成回执。

---

### 阶段三：参数在线编辑、线程授权管理与系统边界加固

#### 步骤 3.1：`edit` 参数在线编辑表单与双端校验
1. 在 `ToolApprovalCard.vue` 为每条 `action` 增加“编辑参数”切换态：
   - 根据 `action.args_schema.properties` 自动渲染表单字段（字符串、整数、布尔、枚举下拉；复杂嵌套对象提供格式化 JSON 编辑器并实时校验语法）；
   - 禁止新增不在 `args_schema.properties` 内的未知键（与 DeerFlow [middleware.py](file:///opt/workspace/2026/deer-flow-main/backend/packages/harness/deerflow/approvals/middleware.py#L202-L207) 的防注入校验完全一致）；
   - 用户确认后以 `optionId: "edit"` + `args: editedArgs` 提交。
2. 后端 `ApprovalService` 预检编辑后参数不超过 `max_payload_bytes`（默认 512KB）且为 JSON Object，提交给 DeerFlow 后由 `Draft202012Validator` 与 MCP `ToolRegistry.validateArguments()` 双重校验。

#### 步骤 3.2：模式切换与线程授权管理 UI
1. 在 `AiChatView.vue` / `AiAssistantSidebar.vue` 输入工具栏新增 `Auto / Ask` 审批模式下拉（默认 `Auto`，存储在 `aiV2State.approvalMode`）。
2. 新建 `frontend-web/src/assistant/chat/ApprovalGrantsPopover.vue`：
   - 会话打开或审批完成后拉取 `GET /api/ai/v2/conversations/{id}/approvals`；
   - 当 `grants.length > 0` 时展示徽章，弹窗列出工具名、参数摘要，支持点击“撤销全部会话授权”并提示下次执行将重新确认。

#### 步骤 3.3：与 `FollowUpService`、`PlanStateTransitions`、`ExecutionControlService` 联调加固
1. **修改 [FollowUpGate.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpGate.java) 与 [FollowUpService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpService.java)**：
   - `FollowUpGate` `FACTS` SQL 中将 `ai_run.state IN ('running','waiting_approval')` 视为活跃未完结 Run，将 `ai_run_dispatch.interaction_state = 'pending_approval'` 归类为 `APPROVAL_REQUIRED` 阻塞原因，禁止排队中的 Follow-up 自动抢发；
   - `FollowUpService` 同步更新：`current()` 排序条件改为 `(r.state IN ('running','waiting_approval')) DESC`；`hardBlock()` 将 `pending_approval` 显式映射为 `APPROVAL_REQUIRED`（而不是 `OUTCOME_UNKNOWN`）；`guardChange()` 将拦截查询扩展为 `state IN ('running','waiting_approval')`（禁止审批挂起期间归档或移动会话）；`Input`/`submit()` 透传 `approvalMode` 与 `humanInputResponse`。
2. **修改 [PlanStateTransitions.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/execution/PlanStateTransitions.java) 与 [ExecutionControlService.java](file:///opt/workspace/2026/1/backend-core/src/main/java/com/datacollect/ai/execution/ExecutionControlService.java)**：
   - `PlanStateTransitions.active()` 与 `ExecutionControlService.active()` 的查询条件改为 `state IN ('running', 'waiting_approval')`，防止绑定计划在 Run 等待审批时被 `refresh()` 错误回退为 `planned`；
   - 取消 Run 或取消绑定计划时，若 `ai_run.state == 'waiting_approval'`，路由至 `ApprovalService.cancelWaitingApproval(...)`（发送 `all-reject` resume 并持久化核验），确保上游挂起检查点彻底释放。
3. **补充自动化回归测试**（折叠入现有测试套件，不另建碎片文件）：
   - `ConversationStreamParserTest`：覆盖 `event: values` `__interrupt__`（单工具 & 多工具合并）与 `artifact.human_input`（v1/v2）解析；
   - `ConversationStreamTest` / `AiOpsAndSessionTest`：覆盖 `waiting_approval` 落库、刷新恢复、单 Run 多波次审批恢复（`ai_run_dispatch.wave` 递增与 `upstream_run_id` 切换）、重签 `omni_tool_token` 续跑、敏感参数脱敏、权限撤销拒绝、`all-reject` 取消清理、以及 `FollowUpGate` / `FollowUpService` 阻塞回归；
   - `deploy/deerflow/test_prepare.py`：校验 `hitl_approval` 名单与 `mcp-tools.json` 一致且 `allow_tools` / `always_ask_tools` 无交集冲突。

#### 步骤 3.4（远期可选）：写操作子智能体 Live Approval 适配
- 当未来引入需要执行写操作的子智能体时：
  1. 在 DeerFlow [tool_approvals.py](file:///opt/workspace/2026/deer-flow-main/backend/app/gateway/tool_approvals.py#L55-L59) 增加对受信内部网关交互式人类会话的放通校验（校验 `X-DeerFlow-Internal-Token` + 交互态会话头）；
  2. 在 `ConversationService` 运行期通过 SSE 或轻量轮询 `GET /api/threads/{tid}/tool-approvals` 发现子智能体 `transport: "live"` 审批请求，转发给前端同一套 `ToolApprovalCard.vue`，提交时路由至 DeerFlow `POST /api/threads/{tid}/runs/{upstreamRunId}/tool-approvals/{requestId}`。

---

## 5. 核心契约速查表

| 方向 | 接口 / 事件 | 关键载荷字段 |
|---|---|---|
| 下行 SSE（Java → Vue） | `clarification.required` | `version`, `request_id`, `clarification_type`, `question`, `context`, `input_mode`, `options`, `fields` |
| 下行 SSE（Java → Vue） | `approval.required` | `version: 2`, `request_id`, `actions[]` (`request_id`, `tool_call_id`, `tool_name`, `displayName`, `riskLevel`, `args`, `args_schema`, `reason`, `grant_allowed`), `allowed_decisions`, `pending_tool_call_ids` |
| 下行 SSE（Java → Vue） | `run.waiting_approval` | `runId`, `requestId`, `state: "waiting_approval"` |
| 下行 SSE（Java → Vue） | `approval.resolved` | `runId`, `requestId`, `decisions[]` |
| 上行 REST（Vue → Java） | `POST /api/ai/v2/conversations/{id}/runs` | 新增可选 `approvalMode: "auto" \| "ask"`, `humanInputResponse` |
| 上行 REST（Vue → Java） | `POST /api/ai/v2/runs/{runId}/approvals/{requestId}` | `{ responses: [{ requestId, toolCallId, optionId, args?, value? }] }`（Java 层转发 DeerFlow 时转换为 `snake_case`：`request_id`、`tool_call_id`、`option_id`） |
| 上行 REST（Vue → Java） | `GET /api/ai/v2/conversations/{id}/approvals` | 返回 `{ pending: ApprovalRequest[], grants: ThreadGrant[] }` |
| 上行 REST（Vue → Java） | `DELETE /api/ai/v2/conversations/{id}/approvals/grants` | 返回 `{ revoked: true }` |
| 上游契约（Java → DeerFlow） | `POST /api/threads/{tid}/runs/stream` | 恢复审批传 `command: { resume: { responses: [{ request_id, tool_call_id, option_id, args?, value? }] } }` + 重签 `config.context.secrets.omni_tool_token`；澄清回复传 `input.messages[0].additional_kwargs.human_input_response` |
