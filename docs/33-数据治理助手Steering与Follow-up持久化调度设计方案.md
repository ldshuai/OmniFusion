# 数据治理助手 Steering 与 Follow-up 持久化调度设计方案

> 文档编号 33 · 阶段 0A 和阶段 1 已在隔离环境通过发布验收，未向原服务发布。逐项证据和限制见[联调验收记录](./验收记录/33-阶段0A与阶段1联调验收记录.md)。阶段 0B 已暂停，尚未放行。阶段 2 未启动。见[真实环境验证与恢复位置](./验收记录/33-阶段0B真实环境验证与暂停记录.md)。
>
> 关联文档 [系统概要设计](./23-数据治理助手系统概要设计.md) · [业务页面双向交互](./24-数据治理助手业务页面双向交互设计.md) · [对话工作区](./27-数据治理助手对话工作区.md) · [右侧面板与 2A 运行控制](./31-数据治理助手右侧面板优化设计方案.md)

## 1. 交付目标与实施边界

用户在助手回答期间可以做两件事。

| 用户选择 | 执行对象 | 何时生效 | 不能执行时 |
| --- | --- | --- | --- |
| 完成后继续（Follow-up） | 同会话下一次独立运行 | 本轮和关联业务满足条件后逐条启动。请求到达时若已满足条件，可立即衔接 | 已入队时显示阻塞原因，领取前可编辑或撤回。未受理时保留草稿 |
| 中途纠偏（Steering） | 用户提交时明确选定的本轮运行 | DeerFlow 在安全边界注入，检查点确认后标记已应用 | 保留草稿或显示未应用，绝不静默启动新运行或改投其他运行 |

例如，“改用按月份统计”可以纠偏本轮分析。“导入完成后发布服务”需要等导入的实际结果，助手回复“已提交”不能触发发布。纠偏不撤销已提交的业务操作，不替代停止回答、取消计划、停止指定业务批次或业务审批。

阶段 0A 和阶段 1 已交付隔离环境验收结果。恢复后先完成阶段 0B 可行性验证，通过后才实施阶段 2。本文的“首版纠偏”仅指阶段 2 基础范围。保留文档 31 的全部 2A 约束，不引入计划暂停、2B 历史聚合、计划内纠偏或批量消费。

### 1.1 现状及源码依据

阶段 1 验收基线为 `3e9117b`，本次设计另核对至 `fce9de2`，包括[文档 36 的人工澄清与工具审批](./36-数据治理助手Human-in-the-Loop机制设计与实施方案.md)。历史勾选仅表示当时的验收结果，不覆盖新增审批及纠偏组合。阶段 0A 的 5 项、阶段 1 的 33 项及 T43 共 39 项已有[隔离环境证据](./验收记录/33-阶段0A与阶段1联调验收记录.md)。阶段 1 使用原版 Gateway，未修改 DeerFlow。下文的上游源码相对同级 `deer-flow-main/backend/`，源码目录不能证明部署镜像具备同等能力。阶段 0B 须重新固定镜像摘要、源码校验值、依赖和存储配置。

| 实现位置 | 当前行为 | 设计约束 |
| --- | --- | --- |
| [AiV2Controller](../backend-core/src/main/java/com/datacollect/ai/conversation/AiV2Controller.java)、[FollowUpService](../backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpService.java) | 持久派发开启后由收件箱处理正式提交、同键回放、指定应答、待办管理与轮询。现有策略拒绝 steer 和预期计划字段 | 在统一防重入口按模式分流，保留旧摘要和应答路径。现有按 queued 取首的查询必须隔离模式 |
| [FollowUpGate](../backend-core/src/main/java/com/datacollect/ai/conversation/FollowUpGate.java)、[RunDispatchService](../backend-core/src/main/java/com/datacollect/ai/conversation/RunDispatchService.java)、[DeerFlowSessionClient](../backend-core/src/main/java/com/datacollect/ai/gateway/DeerFlowSessionClient.java) | 依赖和控制事实决定待办能否启动。正式派发持久化快照、准入键与租约，按元数据核实上游身份 | 保留原派发、取消与交互核查。纠偏不调用创建运行接口 |
| [ConversationService](../backend-core/src/main/java/com/datacollect/ai/conversation/ConversationService.java) | 持久模式通过 placeAcceptedRun 创建派发任务。消息按整轮增量恢复，分支依赖相邻消息 | 关联记录不改消息序号、原依据或事件流。旧启动路径不得接管新任务 |
| [ExecutionControlService](../backend-core/src/main/java/com/datacollect/ai/execution/ExecutionControlService.java)、[PlanStateTransitions](../backend-core/src/main/java/com/datacollect/ai/execution/PlanStateTransitions.java)、[OperationLedger](../backend-core/src/main/java/com/datacollect/ai/execution/OperationLedger.java) | 停止与独立取消可直接写终态。计划、运行、步骤、操作分别判定 | 取消不一定经过 `finish`。新调度必须覆盖所有终态路径且不能绕过领取、授权和对账 |
| [GisDelivery](../backend-core/src/main/java/com/datacollect/ai/sandbox/GisDelivery.java) 的 `resume` | 可创建恢复运行、直接写通知或抑制交付 | 三条路径都要唤醒调度并重新判断 |
| [Composer.vue](../frontend-web/src/assistant/chat/Composer.vue)、[useInbox.ts](../frontend-web/src/assistant/chat/useInbox.ts)、[aiV2Store.ts](../frontend-web/src/stores/aiV2Store.ts) | 已有 ordinary、follow、append、reply 和原键核查 | 纠偏新增独立模式和纯文本构造器，沿用草稿代次与快照交接 |

[V36](../backend-core/src/main/resources/db/migration/V36__ai_hitl.sql) 已将 waiting_approval 纳入运行互斥，等待审批仍占用活动名额。一个会话最多一个活动运行，一个计划最多一个活动绑定。V33 的控制请求、实时批次、上游取消通知继续独立工作。收件箱只记录用户输入及其调度结果。

### 1.2 从 Pi Durable Harness 借鉴什么

以下路径相对 `pi-main/packages/durable/src/harness/`。

| 源码 | Pi 的语义 | 本项目的选择 |
| --- | --- | --- |
| `submissions.ts:221–301` 的 `admitSubmission` | 先按请求查提交，再判忙闲。空闲时也可能有旧队列。`continue` 有独立语义 | 直接开始和入队共用提交台账，另校验完整摘要。队列继续与计划继续分开 |
| `inbox.ts:95–137` 的 `applyBoundary` | `postTools` 取纠偏，`final` 分别按两类模式取项，再按原序排列 | 图内边界由 DeerFlow 控制。本地只消费可独立运行的输入，按会话序号执行，不能让纠偏越过早先的排队项变成新任务 |
| `generation.ts:1400–1419` 的 `startRun` | 事务创建持久化生成任务并关联本次输入 | 本地正式运行与派发任务同事务创建，提交后唤醒仅用于降低延迟 |
| `agent.ts:83–87`、`types.ts:846`、`inbox.ts:185–191` | 默认逐条。`afterFailedRun` 有 keep、continue、withdraw。取消默认撤回，条目可指定 keep | 治理场景失败默认保留并阻止自动消费，取消默认 keep。新问题不能恢复旧队列，需用户明确操作 |
| `harness.ts` 的会话创建与分支初始化 | 新分支有独立运行状态和空收件箱 | 仅复制选定边界前的可见历史，不能复制待办、租约或执行权 |

### 1.3 DeerFlow 的真实能力边界

以下路径相对 `deer-flow-main/backend/`。Gateway 指 `app/gateway/`，运行时指 `packages/harness/deerflow/runtime/runs/`。

1. 项目使用 `X-DeerFlow-Internal-Token` 和主体用户头。Gateway 的 `auth_middleware.py:151–153` 识别为 internal。`extension_agent_runs.py:62–78` 的 `bind` 只接受 session 或 auth-disabled 来源。`deps.py:get_agent_runs` 因此可能返回空。`run_inputs.py:111–112` 会返回 503，说明缺少已授权会话。运行时 `worker.py:1587` 还要求原运行具备 AgentRuns、输入存储且为交互运行，才会创建 `RunInputControl`。只补一个 POST 接口不能解决这两层限制。
2. `routers/features.py` 中的 run_inputs 标志只说明输入存储可用。不能推断当前调用身份、目标运行和检查点都支持纠偏。当前链路默认关闭 Steering，阶段 0B 验证可行且阶段 2 基础验收通过后再逐运行开放。不得伪造会话、保存管理员 Cookie、关闭认证或给内部用户开放通用 AgentRuns 权限。
3. `inputs.py:52–109` 按上游运行内的 `request_id` 防重，先找旧项再检查关闭状态。文本按 UTF-8 字节计，单条 16 KiB，单次运行累计最多 16 条、64 KiB，已应用或已取消且仍在列表中的项也计入。附件只接受 queue。Steer 会丢弃额外 context。
4. `input_control.py:114–170` 一次可领取多条输入。注入 HumanMessage 后，还要通过 `confirm_checkpoint` 核实 `applied_run_inputs`。检查点确认说明输入进入图状态，不能证明模型已按要求执行或业务已成功。
5. `run_inputs.py:225–245` 的线程列表只返回最多 32 条，优先保留未决项，部分状态还是根据运行终态推算的。查不到或看到推算的 not_applied 都不足以证明从未注入。`inputs.py:219–227` 不允许撤回 applying 或 applied。
6. Gateway 自己派发 queue 时也会检查 `thread_awaiting_reply`。本地 Follow-up 必须保留同等保护。由 Java 独占正式运行创建，不把同一条再提交给 DeerFlow queue，不使用其输入 retry 接口另起一轮。

## 2. 用户意图、提交身份与状态

### 2.1 准入规则

所有面板提交统一走现有 `POST /api/ai/v2/conversations/{id}/runs`。不另设第二个入队 POST。旧请求缺省 `whenBusy=reject`、`whenIdle=start`。新版按用户选择显式提交策略。应用层使用 `followUp`，存储层写 `follow_up`。重新生成与系统请求不允许入队。

| 用户动作 | whenBusy | whenIdle | 目标与约束 |
| --- | --- | --- | --- |
| 空闲时普通提问 | reject | start | 不带前序运行。忙时 409 CONVERSATION_BUSY，有派发占位时 409 DISPATCH_PENDING |
| 完成后继续（默认） | followUp | start | 必填 expectedRunId=R1。允许 R1 刚结束时按其结果自动衔接。onAbort 缺省 keep，可显式 withdraw |
| 只在 R1 仍活动时排队（兼容显式请求） | followUp | reject | 同样绑定 R1。若受理时 R1 已结束且仍是最新运行，返回 409 CONVERSATION_IDLE |
| 明确追加到已有队列 | followUp | reject | appendToQueue=true，必填 expectedInboxRevision，不传 expectedRunId。只追加，不创建新队列 |
| 指定交互应答 | 普通提交 | 普通提交 | 仅对服务端确认的 pending 交互传 replyToRunId。沿用原应答约束，不能与纠偏、排队、重新生成、附件或资源引用混用 |
| 中途纠偏 | steer | reject | 必填 expectedRunId。首版 expectedPlanId、expectedPlanRevision 必须显式传 null。实际存在绑定或运行可新增绑定均拒绝 |

`whenIdle` 仅规定首次受理时没有活动运行怎么办。已受理的条目按第 3 节调度。普通提问的 start 表示可独立启动，Follow-up 的 start 表示允许基于原前驱继续。两者都受会话互斥保护。新模式须显式传两项策略，缺目标、目标混用、非法组合返回 400。onAbort 仅适用于 Follow-up。

#### 2.1.1 服务端判定顺序

1. 先校验身份、会话可见性和原提交键，按 2.2 回放已受理记录。新请求才检查策略、能力、权限、输入与容量。所有路径在提交前重查防重键。
2. 按 3.2 锁序核对当前线程、运行、占位和队列。明确追加先比对队列版本及批次，失败返回 409 REVISION_CHANGED。普通提问沿用原规则，held 期间只有满足 3.1 的独立问题可启动。不得把独立问题的后续项并入旧链。
3. 对运行目标验证主体、会话、线程和来源类型。不可见返回 404。目标必须是当前活动运行，或在空闲时为该会话最后创建的运行。若 R1 之后创建过 R2，即使 R2 也已结束，均返回 409 RUN_CHANGED。不能用最近完成时间、前端缓存或“当前没有活动运行”证明 R1 仍有效。无法确认顺序时拒绝并刷新。
4. 先分流明确的 replyToRunId，按 pendingReply 校验原交互与其他未决项。等待澄清、审批、无法确认交互状态或派发归属不明时禁止其他新提交，纠偏分别返回 409 INTERACTION_REQUIRED、APPROVAL_REQUIRED 或 OUTCOME_UNKNOWN。审批仍走原审批入口。已确认 R1 归属但关联业务结果未知时可保存待办，禁止启动。纠偏未决的专门规则见 3.4。
5. Steering 仅对仍活动且通过第 4 节校验的 R1 受理。等待审批优先返回 409 APPROVAL_REQUIRED。已进入收尾返回 409 RUN_CLOSING，已结束且仍为最新运行返回 409 CONVERSATION_IDLE。Follow-up 依据锁内可见结果对照下表处理。显式要求 reject 且 R1 仍活动时，同样执行队列和取消策略检查。

#### 2.1.2 默认 Follow-up 的受理结果

下表适用于 `followUp + start` 且原目标校验通过的首次提交。先处理取消策略，再合并全部阻塞。队列顺序、人工阻塞和第 3 节的启动条件始终有效。

| 受理时的事实 | 本地事务结果 | 用户看到的结果 |
| --- | --- | --- |
| R1 仍活动 | 202 queued，追加队尾，绑定 R1 | 已排队，等待当前任务完成 |
| R1 已正常回答，关联业务全部成功或确证没有业务，无队首、占位或其他阻塞 | 202 started，在受理事务内复用 T2 创建 R2 | 已开始下一轮，无需再次发送 |
| 回答已结束，关联业务仍在执行、停止待核实或 GIS 待交付 | 202 queued，登记来源依赖和唤醒 | 等待具体业务或交付完成 |
| R1 无有效回答、运行或业务失败、部分成功，或已确认取消且 onAbort=keep | 202 queued，held | 显示原因，等待用户处理 |
| 关联业务结果不明 | 202 queued，held，禁止人工越过 | 等待核查，结果明确后重新判定 |
| 原依赖链已确认取消且 onAbort=withdraw | 409 PREDECESSOR_CANCELLED，不创建待办 | 前序已取消，保留草稿。若取消发生在入队之后，按 3.1 撤回已受理项 |
| 同一依赖链已有待办或占位 | 202 queued，追加队尾，继承该批次阻塞。不得直接启动或抢占队首 | 显示排队位置和实际等待原因 |

已有队列与 R1 无关时返回 409 QUEUE_CHANGED，用户可另选明确追加。若原队首已启动 R2，则先适用 RUN_CHANGED。仅在首次受理时要求 R1 仍为最新运行。受理后由队列游标追踪合法后继，不能因正常推进而拒绝已排队项。

**严格纠偏**固定使用 `whenIdle=reject`，搭配 start 返回 400。首版禁止 PATCH 跨模式转换。仅当原项已确认撤回或确定未应用，用户才可恢复原文到草稿，明确选择新目标或新模式，以新 clientMessageId 重新准入。原项终态、顺序和摘要不变。恢复草稿本身不发请求，不继承队首授权。

Steer 仅接受纯文本，不能夹带附件、资源引用、技能切换、模型切换、页面切换、记忆模式更改、重新生成或系统恢复标记。计入当前运行既有权限，不能借纠偏扩大范围。用户选择附件或引用时，界面明确展示“完成后继续”，纠偏快捷键只提示原因，不替用户发送。

### 2.2 防重与并发编辑

- 使用 `clientMessageId` 作为会话内唯一外部提交键。新客户端生成 UUID，旧客户端继续接受原有合法 ID。禁止占用 GIS、计划继续和系统派发保留前缀。收件箱 `id` 是服务端 UUID，上游输入 `request_id` 固定取该 UUID，控制命令 `requestId` 另属控制命名空间。
- 先核对身份与目标可见性，再查提交台账及旧 `ai_run(conversation_id,client_message_id)`。旧运行仅按旧摘要规则回放，不能改造成入队项。锁内重查后才判断忙闲、余额和动态条件。新提交与直接启动共用唯一约束，冲突重读已提交结果。未受理的 4xx 不创建可执行条目。
- 保留阶段 1 的 v1 摘要、缺省值与旧请求回放。纠偏单独固定摘要版本，按固定键序编码模式、策略、原目标、显式空绑定与原始文本。仅用空白判断拒绝空输入，禁止复用会 trim 的 text() 改写投递正文。另算 SHA-256(实际文本 UTF-8 字节) 核对上游，保留首尾空格、换行与 Unicode 序列。缺字段与显式 null 不等价。
- 编辑仅改当前载荷、当前摘要和版本，原始摘要永不改写。原请求重放不会撤销编辑或恢复已撤回项。用户改变已结算意图需新键。网络超时先按原键查提交，结果未知时保留草稿和原键，禁止生成新键重发。
- 编辑待办、撤回、清空及恢复均用独立命令 ID 和预期版本。先回放同操作者已提交的命令，再校验版本。异参或跨动作复用返回 409。清空只针对确认时的 Follow-up 队列版本和条目集合。

### 2.3 三类状态分别记录

**提交状态**描述输入是否进入正式上下文。

| 状态 | 含义与允许的后续动作 |
| --- | --- |
| `queued` | 仅 Follow-up 未领取待办，允许同模式编辑和撤回 |
| `pending_delivery` | 仅 Steering，已绑定原上游运行，尚未领取。可撤回，不可编辑 |
| `forwarding` | 纠偏已领取，可能尚未发出、已接收或正在应用。禁止编辑，由单项回执核实 |
| `cancel_requested` | 请求撤回已转发输入。等待上游给出权威结果，期间不能复制重发 |
| `placed` | 正式输入已创建本地运行及派发任务，或纠偏已确认应用并完成关联投影。纠偏的回答归属单独判断 |
| `done` | 有可归属的最终回答，保存 answer_message_id。业务结果仍按原计划、操作和实例显示 |
| `unanswered` | 已确定不再取得本轮回答，必填结算原因。保持可追溯，禁止自动复活 |

直接开始或排队取首后进入 placed。纠偏由 pending_delivery 经 forwarding 进入 placed，撤回竞争见 4.2。确定未应用可结算 unanswered，原因包括 aborted、run_ended、access_revoked、invalid_context。正式输入沿用 attachment_expired、run_failed、run_cancelled 等原因。纠偏投递不明时保留当前阶段并置 resolution=unknown，条件更新核实后解除。不能将超时当成终态。

正式输入按 V34 原规则结算。纠偏先核实应用，再按 4.3 核实回答。运行失败、停止或确证无后续答复时可同时保留 applied 和 unanswered。仅回答证据不足时保留 placed，单独标记回答待核实。终态不可逆，矛盾证据登记异常并隔离相关线程。

**会话消费状态**分为 `ready`（允许自动消费）、`waiting`（等待可核实的业务或交付事实）、`held`（需要用户确认）。另存原因、来源运行、阻塞对象和版本。状态只描述消费意愿，所有路径仍须满足 3.1 的硬性条件。多个阻塞并存时逐个记录，人工阻塞优先于自动等待。取消、失败、未完成计划和结果不明不能由无关回答的成功清除。空队列且所有未决项已解决时清理仅属于该批待办的阻塞，不遗留到未来的新队列。

**正式运行派发状态**独立于原 `ai_run.state`。任务依次为 `ready → sending → attached → settled`，不明时进入 `verifying`，确定未发出且已取消时进入 `cancelled`。本地 running 可能仍在启动中，此时显示“正在启动”，只有明确获得本地运行 ID 后才允许受保护停止。
## 3. Follow-up 调度与运行恢复

### 3.1 谁可以启动下一轮

以会话为调度单位。R1 正在运行时依次收到 F1、F2。二者的 target_run_id 都指 R1。F1 启动 R2 时写入 F1.dispatched_run_id=R2，并把队尾的 wait_for_run_id 更新为 R2。R2 失败时 F2 必须留待确认，即使 R1 已成功。后来在 R2 期间加入的 F3 也排在 F2 之后。已登记的来源依赖一直保留到核销，移动游标不能抹去旧依赖。被撤回的队首由同一事务更新队首与唤醒版本。

每次准入和领取都重新核对下表。所有适用条件取交集。自动领取只取最早的一条 queued Follow-up，不跳过异常队首。Steer 有独立的运行内时序，不占下一轮名额。

| 事实 | 动作 | 解除条件 |
| --- | --- | --- |
| 有活动运行，或正式派发、上游取消、纠偏归属仍不明 | 禁止新运行。保留已受理项 | 查明同一线程、运行和输入的最终事实，已发出的写操作另查账本 |
| 线程处于 waiting_for_input、等待澄清、人工审批或读取交互状态失败 | 禁止把普通文本当作应答。提示返回对应交互 | 由原应答流程完成并复查。当前项目无法识别时禁止自动消费该类运行 |
| 存在应交付的 GIS pending_resume 或正在 resuming | 先交付，同会话后续启动等待 | 见 3.2。GIS 服务不可用时显示等待及核查入口，不能超时跳过 |
| 关联计划、步骤、操作或实际实例仍在执行、取消处理中，或 2A 停止请求未决 | waiting，显示对象和来源。不能单凭 run.done 解锁 | 监听计划、操作账本、GIS、实时批次和控制对账的提交结果，定时复核兜底 |
| 来源运行失败、停止，业务失败、取消、部分成功、计划仍有待办却无执行者 | held。默认保留。仅来源链确实被取消且条目显式 onAbort=withdraw 时撤回该链尚未领取的项 | 用户处理原计划或明确选择独立执行下一条。失败不触发自动撤回 |
| 业务归属不全、结果不明、快照过期或无法查询 | held，标明需核查，禁止强制派发 | 恢复可验证事实。确认失败后仍需处理失败阻塞 |
| 有最终回答，所有相关业务成功或确证没有业务，交互已结束且无其他阻塞 | ready，已有队首即预留下一轮 | 领取事务再次验证所有条件 |

依赖集合从运行实际绑定、同计划全部步骤、操作与实例关联、GIS origin/resume、实时批次及控制记录推导，不能只读面板展示的前几条或解析自然语言。工具提交前须先登记关联。没有权威完成信号的异步工具默认禁止自动衔接。计划在会话 B 继续时，唤醒来源 A 重新核对，不能把 A 的输入带往 B。跨会话只展示已授权摘要。

**人工处理**　held 时“执行下一条”展示队首文本、来源、已知失败及可能脱离原计划的影响。携带队首 ID、版本和已确认的阻塞 ID 集合，只放行这一条可确认的历史失败。剩余队列仍受原阻塞约束。不能越过未决运行、正在执行的业务、未知结果、审批、权限、GIS 优先级或写操作确认。与原计划有关且尚需继续的任务走原计划入口，不能借此接管计划。普通新问题不更新旧队列的依赖游标，不解除旧阻塞。旧队列恢复前若有新的活动业务，仍执行会话互斥检查。

**无队列时的保护**　上游结果不明和待人工交互是线程级阻塞，独立于待办批次存储。即使撤回最后一项也不能清掉。若等待中先发生取消后又收到同一业务的成功回执，保留取消导致的人工阻塞。无最终答复、依赖不完整或未列出的组合一律不自动派发。

### 3.2 交接事务与锁

**请求跨过终态提交时的处理**　以会话锁内提交顺序为准。请求先于 T1 入队时，T1 能看到该项并唤醒调度。T1 先提交且当时没有队列时，后到请求必须从持久运行、最终回答、控制记录和业务账本重建依赖，自行登记唤醒，不能等待已经发生过的终态事件。外部事实先在事务外读取，锁内核对版本。无法确认业务事实时保留待办核查。

满足立即启动条件时，在同一事务写入提交记录及 T2 的全部结果（本次提交就是唯一候选，无需事先存在队首），保留 mode=follow_up、target_run_id=R1、dispatched_run_id=R2、admission=started。R2 的依据是本次新消息。禁止另走普通提问入口或先独立提交待办再补写 started。若需要排队，同事务写 queued、依赖、序号和调度状态。事务冲突回滚后从原键重判，不允许同时返回排队和启动两种受理结果。停止自动消费时同步禁止 Follow-up 立即启动，仍开放受理时显示“已排队，等待恢复调度”。

1. **T1 结算本轮**。在原终态事务中保存运行终态、最终消息及其关联、产物和终态事件。按 dispatched_run_id 结算正式输入。按 target_run_id 唤醒纠偏核查，禁止用正式运行终态直接确认应用或回答。会话锁内登记持久唤醒和待判定占位。停止、独立取消、超时、GIS 过期及异常清理同样处理。终态事件是该运行最后一个事件。若本轮已有未决操作，在同一事务保留可供核查的来源引用。不得调用下一轮校验、创建或网络服务。
2. **提交后判定**。提交后通知失败只记日志，不能让异常回到原流的 catch 再写 run.failed。后台扫描“有待办且前驱终态”“过期租约”“有未决依赖”的记录重建遗漏唤醒。准入即使没看到唤醒也要查待办，不能利用空窗插队。只有已明确 held 且满足 3.1 的情况允许独立提问。
3. **T2 启动下一轮**。工作器先在事务外解析候选、授权及外部事实。短事务内重读队首、依赖版本、前驱、会话归属和线程、能力、取消及 GIS 状态。版本变化退回重判。对依赖外部系统的事实，要求可验证的不可逆终态或带版本的条件执行。无法消除检查到使用间隙时改为人工核查。成功时一次提交用户消息、R2、run.started、派发任务、条目 placed、队尾游标和新版本。失败整个 T2 回滚。临时故障退避。确认附件已过期等永久错误另起条件事务标记 unanswered 并阻止队尾自动越过，保留可修订副本。绝不影响 R1。
4. **竞争入口**。普通发送、重新生成、计划继续、人工取首、GIS 恢复和调度器共用准入检查。计划继续沿用现有绑定事务，不能先改计划再发现会话被占用。处理阻塞来源的计划继续可在 held 下按原权限进行。已有运行绝不抢占。GIS 入待交付与新运行准入在同一会话锁下排序，先提交者优先。
5. **GIS 三条路径**。保留 GisDelivery 的独立领取和原交付去重。启动恢复时写同样的派发任务，保留系统标识、原记忆选项、受限工具集，不合成用户提问。直接写通知或 suppressed 时在提交后唤醒，即使没有 run.done 也会重判。抑制交付不能推导业务成功。内部恢复不接受纠偏，普通待办保留在原会话。GIS 恢复同样服从未决上游和人工交互保护。

涉及多个对象时预读 ID，按计划 ID、会话 ID、运行、步骤、操作及关联业务行、收件箱、派发任务依次锁定，同类按稳定主键升序。重读发现新增绑定则释放重试，禁止持会话锁反查并等待计划锁。GIS 原有联合 SKIP LOCKED 若与该顺序冲突须拆出候选查询并顺序重锁。只改队列的事务从会话锁开始。需要调用外部鉴权时先取结果再锁内验证版本。工作器抢租约用独立短事务和 FOR UPDATE SKIP LOCKED，提交后再进入上述顺序。禁止持业务锁等 HTTP 或 SSE 发送。流锁只协调本进程投影和订阅，提交后通知不在行锁内争抢流锁。

### 3.3 从本地提交到 DeerFlow 的故障窗口

直接开始、排队取首、重新生成、计划继续和 GIS 恢复共用持久派发。保留各自原授权和输入构造。新旧启动器必须互斥，afterCommit 只唤醒工作器。启动器、流接管和现有超时回收必须共享代次检查。

| 中断位置 | 恢复动作 |
| --- | --- |
| 本地事务未提交 | 查原键，无记录才按原请求重试。不得出现孤立消息或运行 |
| 已提交 ready，进程退出或线程池拒绝 | 扫描到期任务。重新核对主体、资源、会话和版本，原子领取，沿用原 R2 |
| sending 后没有上游 ID，包括还未真正发包 | 当前基线只读核查，保留 verifying。没有可依赖的永久防重窗口，禁止自动重发正式创建 POST |
| 已受理但响应丢失、返回 409 或连接中断 | 核对 Content-Location、持久准入记录、用户、线程、运行元数据与摘要。只接管原上游 ID。无等价查询能力时 verifying，禁止按“最近一次运行”猜测 |
| attached 后流断开或节点切换 | 从已持久游标重连。没有可靠重放时读取同一运行最终状态和完整内容，核对后补投影。缺失产物、工具结果或最终正文时保留待核实，不能拼出假成功 |
| 已写终态后旧工作器返回 | 按运行状态、租约代次、事件游标拒绝重复投影。晚到的上游 ID 仍需交给原取消任务或异常对账 |
| 停止与派发竞争 | ready 可原子取消。sending 或 attached 先按 2A 记本地停止和上游取消意图，补获 ID 后由 UpstreamCancellation 处理。未确证前封锁下一轮。上游取消受理不代表业务已停 |

Gateway 的 `routers/thread_runs.py:186–216,1387–1443` 对内部准入键按主体隔离，流桥涉及进程内状态。固定键使用部署域、主体、会话、本地运行 ID 的规范化摘要，长度按实测限制，持久保存并随每次同一请求发送。请求跟踪头继续独立使用。验证 store_only、桥丢失、重启、键过期和流缺口，不能把任何 409 解释为可重新创建。若上游在缺口状态会重新准入，须先补持久查询与禁止重复创建的约束，或仅提供只读核查和人工结算。


### 3.4 纠偏与阶段 1 的公共互斥

阶段 2 在会话锁内按会话、线程代次和原运行读取未决投递。将检查接入 FollowUpService 的 hardBlock/checkHard、guard、tick 及可能绕过 guard 的直接启动、交互应答、计划继续、GIS 恢复和历史变更入口。FollowUpGate 仍判断业务事实。不能仅靠调度摘要、批次 blockers 或前端按钮互斥。

| 事实 | 已有和新增 Follow-up | 创建下一次运行及变更历史 |
| --- | --- | --- |
| R1 活动，目标明确，纠偏等待投递、等待应用或撤回中 | 保留原批次。符合阶段 1 条件可排队，不能取首 | 禁止另起运行、移动、归档、删除、复制及重新生成 |
| 投递归属不明、证据冲突，或 R1 已结束但应用事实未明 | 保留已有项，拒绝新提交，显示核查原因 | 阻止普通提问、指定应答、独立问题、drain、计划继续与 GIS 恢复。原交互和业务事实仍可读取 |
| 已确认未应用，或已应用且线程上下文一致，仅回答关联未明 | 解除本项投递阻塞，重新判断所有其他事实 | 回到阶段 1 的运行、交互、控制、GIS 及业务检查。分支仍按 4.3 限制 |

所有行都允许原 2A 停止、取消核查和授权内的撤回。原运行停止不代表纠偏已撤回。onAbort 只影响对应批次的 Follow-up。清队、撤回最后一项、独立成功或人工放行都不能清除未决投递。GIS 的通知或抑制仍按原逻辑处理，禁止绕开保护创建恢复运行。

T1 终态与领取按同一会话和运行锁排序。未发项在锁内条件结算，可能已发项仅登记核查。投递结算事务写回证据、投影版本、inbox_revision 和 wake_at，撤销不再匹配的队首授权，提交后唤醒原调度器。无队列也扫描未决投递。禁止依赖第二次 run.done。R1 自身失败仍按原规则 held。

## 4. Steering 的开放条件和一致性

### 4.1 授权边界

阶段 0B 要在真实 internal 身份下证明创建原运行、写入输入、读取单项、撤回、确认检查点都可用。建议上游增加仅限交互运行输入的受限适配层，创建运行时显式启用同一输入存储和控制器。逐请求校验服务身份、实际用户、线程所有权、运行归属、允许的动作和原始工具范围。禁止访问其他线程、worker 任务分支、queue、retry 和通用代理管理能力。只改 Gateway 的依赖注入无法保证原 worker 已安装输入控制器。

首版仅允许普通只读交互运行。创建时由服务端按实际可用工具、项目权限、技能、代理、运行来源和执行入口冻结 executionProfile、policyVersion 与权限上限。须证明不能新建或绑定计划、写入业务、委派、控制运行或启动子任务，且无活动子任务。原范围与当前授权取交集。重新生成、系统恢复、计划、交互应答、混合工具及 SQL 子代理运行均不开放。已排队的输入不能改变原运行能力。

AiV2Controller 对普通问题按用户授权装配工具，仅重新生成路径专门筛选 read。DeerFlowSessionClient 在启用 SQL 分析时设置 subagent_enabled，[prepare.py](../deploy/deerflow/prepare.py) 还可扩大 SQL 子代理工具组。无计划、未调用写工具或尚未委派都不能证明只读。0B 必须检查实际工具注册、动态装配与执行拦截。若没有自然符合条件的运行，停止开放，另行评审用户显式选择的只读分析模式，禁止静默削减原运行能力。

准入同时要求 R1 为会话当前 running，正式派发为 attached 且 wave=0，ai_run 和派发记录绑定同一非空 upstream_run_id，原 Worker 已安装受限控制器，检查点及输入存储可用，能力有效、输入窗口开放、无停止或待答交互。ready、sending、verifying 一律不暂存。派发的 interaction_state 初始为 unknown，活动期须向原运行核实实时交互、审批及收尾事实，不能把默认值当作已确认，也不能要求先等终态写 clear。缺少实时证明则关闭该运行的入口。

**审批轮次隔离**　RunDispatchService.prepareResume 会沿用本地 run_id，递增 wave 和 generation，替换准入键、快照并清空旧 upstream_run_id。已有派发行可能保留原 origin。首版排除 wave>0、approval_resume、存在审批请求或可触发工具审批的运行，不能单凭 origin、approvalMode=auto 或 runId 判断。提交时冻结 wave、准入键指纹、上游运行和线程代次，投递前逐项复核。旧投递行保留不可变的原绑定，核查不从已被覆盖的派发行取新目标。旧波次的证据只能更新原输入，禁止归给新波次的回答。

**交互竞争**　出现 run.waiting_approval、pending_approval、澄清或审批事实不明时，立即关闭入口、冻结未发项并核对已发项。waiting_approval 不结算原正式输入，不释放队列。原审批卡片仍可查阅、处理及停止，任何将推进图执行的审批恢复或澄清应答都须先确认无未决应用，冲突时在消费一次性授权或写入恢复派发之前拒绝并提示核查。应用核实必须能独立于审批恢复完成。原先待领取且尚未被应用的输入要能原子封闭，不能互相等待。

后续开放计划内纠偏前，必须在图内应用边界及工具执行处校验原计划和版本，绑定改变则拒绝旧输入或拦截受影响动作并重新确认。沿用 PlanService.cancelFromTool 对原依据消息的核验。纠偏不能改写 basis_message_id、转让计划、批准写入、放大工具范围或充当取消命令。无法提供这些保证时保持关闭。

### 4.2 投递、撤回与对账

1. Java 在事务外读取原运行能力。会话锁内重新核对原目标、快照版本、权限、条数和字节数。原子写入收件箱 pending_delivery、独立投递行和会话版本。每个目标最多一条未决纠偏，包含撤回中与 unknown。已应用且投影完成后，即使尚无回答也可重新判断下一条。多条输入可能共享一次推理。
2. 工作器独立短事务领取到期任务，递增 generation。按 3.2 锁序重新检查，投递行排在正式派发之后。条件更新为 forwarding 并在发包前持久化 ever_sent=true，提交后才允许网络调用。固定原线程代次、原上游运行、request_id=entry_id、mode=steer、source=user 和原文。不得跟随 activeRun。无法确定发包与否时按可能已发处理。
3. 同键查询优先。只有明确未受理、旧请求不可能晚到且原运行仍有效时才允许同键原文重试。租约过期只转交核查权。每次写回检查 entry_id、lease_owner、generation、租约有效期、当前阶段和 receipt_revision。同版同事实幂等，旧版丢弃，同版矛盾或高版非法倒退隔离核查。旧工作器只唤醒当前核查者，不直接写事实。上游独立校验授权代次，Java 租约不能阻止已经出网的请求。
4. 本地撤回与领取竞争同一条件更新。尚未发出则 unanswered/aborted，可能已发则冻结新 POST，写 cancel_requested，按 4.6.4 查原项再撤回。终态、关闭开关或失权后停止新投递，已发项继续按独立核查权限对账。运行停止与纠偏撤回分别结算。

| 上游证据 | 本地处理 |
| --- | --- |
| 单项证据为 pending | 展示“等待应用”，保留 forwarding 或 cancel_requested。POST 的 HTTP 状态本身不证明进度 |
| applying 或 DELETE 报已领取 | 展示“正在应用，无法保证撤回”，等待检查点。不能标记撤回成功 |
| applied 且检查点证据匹配 | 原子投影一次并置 placed。若已请求撤回，明确提示“已应用，未能撤回” |
| 确认 cancelled 且无迟到应用可能 | unanswered / aborted。已开始的独立业务仍由 2A 管理 |
| 原运行关闭、写入已封闭、检查点和终态回执证明未注入 | unanswered / run_ended，允许用户另行选择去向 |
| 409、503、超时、空列表、推算状态、主体不匹配或证据冲突 | 区分明确拒绝和结果不明。确定未受理才可结算或在原目标有效时重试。其他情况置 unknown 并查单项。鉴权失败熔断新增投递 |
| 已应用且确证无后续答复，或运行失败、停止 | 保留已应用事实，按 4.3 结算。回答归属不明不能推为 no_answer |

**单项证据契约属于上游新增要求**。按主体、thread_id、upstream_run_id、input_id 精确查询，返回持久状态、状态版本、source、mode、message_id、内容摘要、输入窗口状态、撤回屏障是否生效、检查点标识及应用顺序。由上游在确认时持久记录对应检查点中的 applied_run_inputs.run_id、ids 与 HumanMessage 的 message_id、run_input_id 的关联，不能只读后来被覆盖的最新检查点。证据留存期覆盖最长恢复期。现有 SSE、线程列表、相同文本和运行成功均不能单独代替单项证据。无法实现时不开放 Steering。

### 4.3 消息投影与分支

首版采用原运行下的独立关联记录。原提问 M1 保持 basis_message_id，原助手消息、partialBody、lastSeq 和 SQL、GIS、产物、用量保持整轮语义。按 entry_id 唯一写入关联，按 application_seq 展示已确认顺序，不把纠偏插入 ai_message 或重拼 A1、A2。终态迟到证据只更新关联和会话快照版本，不在 run.done 后追加事件。切换会话、刷新、分页和断流均从授权快照恢复。

| 应用与回答证据 | 本地处理 | 用户提示 |
| --- | --- | --- |
| 已有匹配检查点，运行尚未形成最终回答 | placed，application=applied，answer_status=pending | 已应用 |
| 已确认最终主模型调用使用该输入且回答唯一对应本地成功运行的有效最终消息 | done，answer_status=confirmed，记录 answer_message_id | 已应用，本轮已有后续回答 |
| 运行失败或取消，或已证明没有后续有效回答 | unanswered，保留应用证据及 run_failed、run_cancelled 或 no_answer | 已应用，注明失败、停止或未产生后续回答 |
| 线程上下文一致，只有回答关联证据不足 | placed，answer_status=unknown，不填回答 ID，独立核查，不占未决投递名额 | 已应用，回答关联待核实 |

回答证据须将原运行、主模型调用、该次调用实际读取的输入集合或检查点、最终助手消息 ID 和本地最终消息唯一对应。允许多条纠偏关联同一回答，不能复制消息或重复计费。仅有非空 assistantBuf、工具之后的文本、运行成功、时间戳或排序后的输入 ID 均不足以证明。先验证原生检查点及 journal 能否提供证据，不能证明则仅展示已知事实。缺失回答证据不等于缺失应用证据。过期仍不明时保留标记并按留存策略清理，禁止自动重发。

**分支和导出**　ConversationService.branch 依赖相邻序号，DeerFlowSessionClient.branchThread 收集运行的 AI 响应 ID。上游 app/gateway/routers/threads.py 会查找目标前的可见 HumanMessage，默认分支排除列表未显式排除 applied_run_inputs。重新规划还可能产生修正响应。对未核实或无法唯一定位最终消息、检查点及历史范围的轮次，前后端均禁用分支和重新生成。若复制范围包含早先的纠偏，也必须检查全段历史。只有能重映射展示 ID、清除原运行输入状态和执行引用、验证无队列、授权、子任务及原线程在途上下文时，才允许分支。导出仅包含有权查看的已确认历史，标明应用和回答归属。普通历史保持原行为。

### 4.4 DeerFlow 侧改造边界

以下路径以本地 `deer-flow-main/backend/` 为根，简称 Gateway 为 `app/gateway/`，Harness 为 `packages/harness/deerflow/`。本节的内部路由、授权对象和扩展字段均为拟议契约。先在部署版本核对等价能力，已有实现直接复用。

| 范围 | 采用方式 | 不满足时的处理 |
| --- | --- | --- |
| Follow-up | Java 独占队列、策略、前序核查、调度与 2A 控制。只把已准入的一轮发送给原 runs/stream | 沿用 4.5 已验证的只读恢复路径，不发送 mode=queue |
| Gateway 接入 | 项目侧适配包注册独立内部路由，复用原认证中间件、线程归属校验、RunManager 和 RunInputs | 若现有装配点不足，仅增加显式注册入口。保持浏览器原路由、通用 bind 和权限白名单不变 |
| Worker 注入 | 复用原 RunInputControl、图中间件、输入存储和检查点。在运行上下文单独传递只读纠偏授权 | 无法安全传递或无法限制控制动作时禁用该运行的纠偏 |
| 单项证据 | 优先扩展原 run_inputs 项的可选字段，复用原子更新与运行所有者校验 | 只有存储不能保留扩展字段或证据寿命不足时才增加独立证据表及迁移 |
| 撤回与顺序 | 首版在 Java 串行处理同一输入的提交与撤回，未决时持续核查。展示采用关联记录 | 串行方案无法保障撤回或需提前确认时才加上游屏障。仅需实时分段时增加可靠输出水位 |

**项目侧的首选装配方式**　[compose.ai.yml](../deploy/compose.ai.yml) 已挂载 [omnifusion_ai](../deploy/deerflow/omnifusion_ai) 和 [prepare.py](../deploy/deerflow/prepare.py)，后者当前启动 `app.gateway.app:app`。建议在项目适配包增加 ASGI 入口，加载原 app 并在启动前通过 include_router 注册一次受限路由，沿用原生命周期和认证。先验证路由注册顺序、权限装饰器、代理路径、健康检查及实际部署入口。直接启动原 app 的环境应报告能力缺失。不能另外启动一套持有独立 RunManager 的服务。

项目逻辑保留在项目仓库。上游确需修改的部分拆成可独立评审的通用小改动，优先向上游提交。发布时固定基线与镜像摘要，用构建期可复现补丁或已合入版本，校验上下文及契约后构建。禁止启动时替换私有方法、复制整个 Worker、修改已安装包或直接从 Java 读写 DeerFlow 数据库。无需改模型提供方、Agent Loop、MCP 协议、原生 queue 和 Pi 源码。

### 4.5 阶段 0A 和阶段 1 已验证的恢复边界

原版 Gateway 下，Java 使用固定准入键、Content-Location 和原线程运行元数据核对本地运行 ID、主体、线程、键和摘要。跨节点、重启或流桥丢失后，只有唯一匹配才绑定，缺流时只读原运行消息。0A 的键丢失反例产生过第二条运行，因此 sending 之后不重发创建请求。终态交互还要检查 human_input_request，不能仅看 success、idle 或空 interrupts。迟到停止按原上游终态核销，不能把自然完成误作已取消。阶段 2 不改变这些路径，也不把正式运行的只读核查能力当成恢复图执行的证明。

### 4.6 阶段 2 的内部授权与运行时接入

#### 4.6.1 运行创建和控制权限

1. Gateway 在原运行创建链路完成内部服务认证和实际用户授权之后，按服务端策略判断是否允许只读纠偏。运行 ID 分配后绑定实际主体、线程及其代次、运行 ID、授权范围、有效期和策略版本。只传服务端生成的受限授权引用。客户端 metadata、context、用户头或模型文本单独均不能签发授权。幂等复用不能给原运行补授更大权限。
2. 在 Gateway 的 `deps.py`、`services.py` 与 Harness 的运行上下文定义中选取最窄的传递点，增加缺省为空的输入授权。跨进程时由执行方根据可信引用复核主体、运行及有效期。原通用 `execution_context.agent_runs` 保持原值，不能为内部运行伪造 session。否则还可能触发 services.py 中的 dispatch_queued_inputs。保留 `extension_agent_runs.py:bind` 的原有限制。
3. 在 `runtime/runs/worker.py` 创建 RunInputControl 的位置增加仅限受权主运行的分支。仍要求交互运行、持久输入存储、可确认的检查点和有效的 Worker 所有权。控制器安装后由所有者写入运行能力，转移所有权后重新核验。授权失效即停止新领取，已领取项继续核对。缺少任何条件均不能仅凭 Gateway 的 POST 成功宣称已启用。
4. `agents/middlewares/run_input_middleware.py` 的 manage_current_work 包含 stop、replace 和对子任务的 continue。受限运行不向模型暴露该工具，同时在实际调用入口拒绝控制动作。控制器只能获得明确拒绝 cancel 和 authorize_control 的受限实现，不能借此清空目标、停止子任务或重置沙箱。首版排除可委派、可写入、可绑定计划及带活动子任务的运行。原生 session 行为不变。
5. 工具发现、模型请求过滤、工具实际调用和恢复旧检查点中的工具调用都要验证权限。检查 lead_agent/agent.py 是否已按控制器自动加载中间件，优先复用。禁止通过动态技能、task、扩展或子代理继承控制能力。Java 保留计划版本、业务权限及 2A 操作。历史核查按当前权限独立授权，不持久化服务令牌。
6. 原生 run_input_middleware.py 的 _replan_pending_steer 可在推理后撤销尚未执行的工具调用，写修正响应并重新规划。runtime/journal.py 的 record_steered_response 会追加 adjusted_by_input 记录。仅计划的调用不能显示为已执行，已取消的规划不能永远显示为执行中。普通工具已经开始后不承诺中断，已提交业务继续按原账本核查。用户提示为“纠偏将在本轮可用的执行节点生效，已经开始的操作可能继续执行”。

#### 4.6.2 内部接口契约

下表为项目适配包的建议路径，B 代表 `/api/internal/threads/{thread_id}/runs/{run_id}`。仅允许受信服务调用。每次请求验证实际主体、线程所有权、运行归属、允许动作及原授权，按动作独立校验。公开代理阻断内部前缀，Gateway 自身仍须鉴权。禁止浏览器直连。若部署版本已有等价接口，Java 适配器直接映射，不重复建设。

| 动作 | 输入与实现 | 成功与拒绝 |
| --- | --- | --- |
| GET B/input-capabilities | 原 Worker 安装确认后提供运行级快照 | 返回协议版本、steer、receipt、cancel、ordered_output、额度、实时交互、窗口、thread_incarnation、worker_generation、policy_version、capability_version、expires_at 和拒绝原因 |
| POST B/inputs | 正文只接收 request_id、mode=steer、text。服务端固定 source=user，独立受限请求头携带不可伪造的授权引用，绑定主体、原目标、输入键、摘要、代次和失效时间 | 同一授权范围内先核实已有同键项，同参 200 返回当前事实。新项在存储原子更新内复核代次、授权、窗口、取消、交互和额度，成功 202。不同内容、失效能力或收尾拒绝，禁止额外上下文、queue、retry |
| GET B/inputs/{input_id} | 按主体和运行读原 RunInputs.read 的持久项并精确匹配 ID。不得从线程列表筛选 | 200 返回当前单项证据。404 只表示未找到或不可见，不能作为未应用证明 |
| DELETE B/inputs/{input_id} | 与领取使用同一输入存储的原子修改。只能撤回本授权下的用户纠偏 | 已确认取消返回 200，重复撤回返回同一事实。已领取或已应用返回 409 并提示查单项。缺记录默认不确认取消 |

新路由应显式校验运行类型、请求格式和权限，不能直接绕开原生检查调用存储。受限运行同时检查原生 POST、DELETE、retry 等其他入口不会绕开限制。未认证 401，禁止动作 403，跨主体对象 404，参数非法 400 或 422，容量冲突与状态冲突用稳定原因码区分，暂不可用 503。Java 按 4.2 映射，不能把上游 409 一律当作未投递。记录关联 ID 与错误码，禁止记录凭据、原文和完整检查点。

查询能力只用于预检。签发授权的服务端对提交、领取及应用分别复核。所有权、授权、工具范围或策略变化令旧能力失效，旧请求不能由新 Worker 自动续权。授权变化与存储无法原子比较时须以条件版本或可验证的执行栅栏保护，不能保证则关闭。核查已受理项不要求原提交令牌仍有效。
单项查询示例（字段值仅示意，应用顺序在本运行内有效）。

```json
{
  "thread_id": "thread-01",
  "run_id": "run-01",
  "id": "81baa9da-f666-4fa2-87db-43c841652c32",
  "mode": "steer",
  "source": "user",
  "message_id": "message-01",
  "content_digest": "sha256:<digest>",
  "status": "applied",
  "revision": 3,
  "checkpoint_id": "checkpoint-07",
  "application_seq": 1,
  "applied_at": "2026-12-28T10:00:00Z",
  "ever_claimed": true,
  "claim_generation": 3,
  "verification_required": false,
  "thread_incarnation": "inc-01",
  "answer_evidence": {
    "status": "unknown",
    "model_invocation_id": null,
    "assistant_message_id": null,
    "input_checkpoint_id": null
  },
  "closed": false,
  "cancel_fenced": false,
  "terminal_reason": null,
  "output_boundary": null
}
```

#### 4.6.3 持久化、检查点和迟到回执

- 以运行内 input_id=request_id 为唯一输入身份。Java 用上游正式 ID 关联本地运行。内容摘要使用双方约定的实际提交文本 UTF-8 字节序列，不对原文再次去空格或换行。revision 随单项状态或证据变化单调递增。closed 单独反映当时的运行输入窗口，原生 reopen 可能重新打开窗口，不能单凭 closed 判定永远未应用。
- 优先在 `runtime/runs/inputs.py` 的现有项附加可选字段，借助 mutate_run_inputs 原子比较和更新，确认存储序列化、清理和跨节点都保留这些字段。领取和确认仍使用 owner_worker_id 校验。旧记录缺失字段按未知处理，不能补造证据。若必须独立建表，按主体、线程代次、运行及输入唯一，同库同事务保存状态和回执，提供前向迁移与过期清理。
- 在 `runtime/runs/input_control.py` 的 deliver 阶段记录实际 HumanMessage 关联及批内顺序，confirm_checkpoint 核对检查点的运行 ID 和输入 ID 集合，再将检查点标识与应用信息传给 acknowledge，一次写入 applied 和证据。可从已持久的注入映射验证已被摘要移除的消息。不能将排序过的 ID 集合当作应用顺序，也不能用应用顺序切割输出。
- 持久化 ever_claimed、claim_generation、claimed_at、verification_required 及实际注入映射。原生 pending() 会返回 applying，claim_steer 也可能返回旧 applying，self.delivered 仅在内存中。接管时先冻结新增和领取，隔离旧所有者，按原线程代次、原运行、检查点命名空间、输入与消息 ID 查历史，不能先进入原生 deliver。已注入则幂等补证，已领取而未确认的项不得仅因换节点重新投递。相同消息 ID 不能证明模型或工具只执行一次。
- 区分只恢复证据与继续原图执行。首版默认只补证，不复活失败或停止的运行。即使确证未注入，也只有在另行验证原图可安全恢复、原授权有效且无旧执行者后才允许继续原图。否则等待最终封闭后按未应用结算。历史不足则 unknown，核查人员按原键查证，禁止清库、改投或手工猜测成功。
- 原生 pause 可能把 applying 改成 not_applied，reopen 能重新开放。原生 cancel 接受 not_applied，受限接口必须在同一原子修改内验证曾领取标记及证据。不得以一次读后再调用无条件的原生取消代替。SQL RunStore 的 mutate_run_inputs 已支持行锁、主体及可选 Worker 租约校验，优先复用 run_inputs_json。输入变化不推进运行列表游标，须独立扫描核查。
- 证据保留覆盖原请求重试、最长对账和检查点清理周期。运行清理前先核销未决项或转存最小必要证据。若部署不能满足留存期，先关闭新增纠偏。只保存校验所需摘要、标识、时间和状态，遵守删除及权限失效策略。

#### 4.6.4 撤回与分段的最小实现

首版采用串行撤回。Java 冻结所有新 POST 和重试，核实在途副本。仅 pending 且原子证明从未领取时可以撤回，已确认 cancelled 幂等返回原事实。applying、applied 返回冲突。曾领取或领取史不明的 not_applied 先核实检查点，禁止直接取消。撤回时若应用先成功，显示“已应用，未能撤回”。

每次投递授予可验证的最晚受理时间，存储提交点拒绝过期请求，撤回后停止签发。丢响应且查无原项时，必须证明所有可能副本均已失效或被永久封闭，已进入的写事务均已完成，再由权威存储确认无应用、无在途领取才可核销。普通 404、closed、超时、租约过期、固定等待均不充分。超出核查时限告警并保留 cancel_requested。0B 无法证明迟到请求必被拒绝时，屏障和 T66 升为基础门槛，仍无法保证则不发布。

封闭证据优先复用原子输入状态。对经过授权且可校验原提交意图的键，单项 GET 可返回 200 和独立的 absence_proof，包含原目标、键、有效期上界、封闭代次、最后写入版本、未领取且无应用的证明。要求保护期内记录无清理缺口，且在同一串行化点之后拒绝所有旧请求。缺少任何条件仅返回未确认，不能根据 404 或清理后的空集合补造证明。撤回授权与新投递权限分离，停止签发后旧 Java 工作器不得重新取得同键提交授权。

**运行收尾**　原生 RunInputControl.finish_graph 发现 pending 会跳回模型，RunInputs.close 也检查未交付项。授权过期、审批出现、停用或换主时，须在受限路径原子封闭不可再领且从未领取的 pending，保存原因。曾领取项交恢复核查，不得通过返回空列表掩盖未决事实。若不能安全继续则走原错误或停止路径并保留核查，禁止循环跳回模型或等待下一轮才能解锁。

撤回屏障在同一运行的原子输入状态内登记按主体、运行和 input_id 限定的取消标记。提交先查标记，撤回先查是否已领取。只能为可验证的原提交意图登记，限制数量与有效期，禁止任意占用输入 ID。标记覆盖全部允许的迟到请求，超过保护期的请求由授权有效期拒绝。已 applying 或 applied 时不得创建虚假取消记录。

首版输出采用 4.3 的关联记录。可选有序展示需同一持久事件流为输出和应用边界分配可比较、可重放的游标，单项证据返回 output_boundary。事件只触发查询。缺口、重排或跨节点重连无法验证时，整轮采用关联展示，不重写已展示历史。

## 5. 持久化结构与迁移

### 5.1 逻辑表与约束

以 [V34](../backend-core/src/main/resources/db/migration/V34__ai_follow_up.sql)、[V35](../backend-core/src/main/resources/db/migration/V35__ai_run_dispatch.sql) 和 [V36](../backend-core/src/main/resources/db/migration/V36__ai_hitl.sql) 为准。下表为增量设计，新增列和表需在阶段 2 迁移中实现。保留 UUID 本地 ID、bigint 主体和版本、text 上游 ID、jsonb 载荷与 timestamptz 数据库时间。

| 对象 | 实际基线 | 阶段 2 增量与不变量 |
| --- | --- | --- |
| ai_conversation_inbox | direct、follow_up 共用会话内唯一 client_message_id、seq。dispatched_run_id 唯一 | 扩展 CHECK 接受 mode=steer、admission=steering、pending_delivery、forwarding、cancel_requested，增加 resolution、digest_version。queued 仅限 follow_up，三个新阶段仅限 steer。保留已有 done 必须有回答、unanswered 必须有原因等约束 |
| Steering 行 | V34 的 on_abort、scopes、model_id、thread_id 非空 | target_run_id 必填，batch_id、wait_for_run_id、dispatched_run_id、user_message_id 均为空。on_abort 在库内固定 keep 占位，禁止客户端传入或执行该策略。模型和范围从原运行派生，不为纠偏另行签发工具令牌。原始摘要不可变 |
| ai_inbox_schedule | latest_run_id、next_seq、inbox_revision、state、blockers、grant_entry、grant_revision、grant_until、grant_blockers、wake_at、move_until | 沿用会话锁分配 seq，允许队列序号有间隔。取首只看 follow_up。纠偏不创建批次、不推进 latest_run_id、不修改 wait_for_run_id。业务依赖仍由原账本和 FollowUpGate 重查，不另建依赖表 |
| ai_inbox_command | 主体和 request_id 唯一，保存 action、digest、result | 增加受限撤回动作。命令和状态同事务，重放附当前进度，不复用 2A 控制台账 |
| ai_run_dispatch | 正式运行独占任务，保存 generation、interaction_state、快照和上游绑定 | 仅为新正式运行增加可选的受限类型、权限上限和策略版本，纳入新请求摘要。旧快照缺失时禁用纠偏，保留旧版反序列化和摘要。不得因纠偏创建任务、修改原键或重发正式请求 |
| ai_steer_delivery（新增） | 每条纠偏独立投递与证据 | entry_id 主键，conversation_id、owner_id、target_run_id、thread_id、thread_incarnation、dispatch_wave、admission_key_digest、upstream_run_id、input_id、message_id、content_digest、policy_version、worker_generation、capability_version、授权截止时间。input_id 固定为 entry_id 的 UUID 文本 |
| 投递与恢复字段 | 与正式派发分开 | phase、ever_sent、ever_claimed、generation、lease_owner、lease_until、attempt、next_at、cancel_requested_at、receipt_revision、verification_reason、application、checkpoint_ref、application_seq、applied_at、answer_status、answer_evidence、updated_at。按到期及过租索引扫描。phase 记录投递进度，inbox.status 记录用户状态，两者同事务更新 |
| ai_run、ai_message、ai_event | V34 已增加 ai_run.answer_message_id | 首版以输入和投递行作关联投影，不新增消息段、事件段或分段表。V36 更新后的 ai_followup_run_change 跳过 waiting_approval，仅按 dispatched_run_id 结算正式输入。多条纠偏可关联同一回答，不能写原运行的 dispatched_run_id |

新增约束按会话、主体、原运行验证关联，必要时用复合外键或约束触发器防止跨会话绑定。投递唯一键覆盖主体、线程代次、上游运行和输入。对 steer 的 target_run_id 建未决部分唯一索引，条件覆盖 pending_delivery、forwarding、cancel_requested 和 resolution=unknown。应用和投影确认后同时解除未决标志。仅 answer_status=unknown 不占该索引。终态写 settled_at。

逐处检查 FollowUpService 的 managed、queue、summary、容量、批次、历史、编辑、clear、drain、poll、tick、过期清理及索引。所有 FIFO 和批次操作明确限定 mode='follow_up' AND status='queued'，管理和保护未决项另查投递表。原每会话 20 条、256 KiB 预算不含纠偏。纠偏按上游运行计算单条 16 KiB、累计 16 条和 64 KiB，包含其他来源及已撤回记录，使用实际 UTF-8 字节，原子预留并以上游最终校验为准。

### 5.2 身份、数据寿命与升级

1. 快照保存提交者、会话、项目、线程、agent、模型、原授权上限、记忆选项、技能、页面摘要、附件和资源版本、绑定及构造请求所需的稳定标识。只保存当前协议支持的字段，服务端派生值不得从客户端透传。严禁保存 Cookie、访问令牌、签名 URL 和未筛选的页面数据。
2. 入队、取首和实际发出前分别校验当前账号、归属、项目、资源、文件期限、模型与工具授权。以原权限上限和当前权限交集签发短期令牌，原需求不再满足则拒绝，禁止静默换模型、丢附件或切换页面。已可能发出时只对账，不能用撤权限推断未执行。后台不能继承调度线程的管理员身份。
3. 归档、删除、移项目和清空历史前检查活动运行、待办及未决交付。待办需先明确按版本撤回，未决项须完成核查。继续执行既有 2A 限制。外部删除触发禁止新派发、未发项结算和在途核查。清理前保留必要的脱敏关联。默认导出和长期记忆不包含待办及未应用纠偏。
4. 终态载荷按会话数据保留策略清理，防重摘要和关联在该会话可重试期间保留。已清理内容不再提供复制。日志只记脱敏对象 ID、版本、状态、耗时及原因码。权限变化后旧回执也要重新裁剪。
5. 从 V36 向前迁移，合并时分配下一空闲版本（无冲突时 V37）。不改写已执行脚本。先验证 V34 约束名称、存量行和触发器，再扩列、调整约束并建索引，默认关闭写入。旧摘要、待办、授权、租约、终态及无派发任务的历史运行保持原义，不反推纠偏。过期清理独立检查投递与回答核查，不能只依赖 dispatched_run_id。回答长期未知也要按保留期清理原文，保留最小防重和核查标记。未决证据过期前告警、停止新增并转存必要证据。
## 6. 接口与界面契约

### 6.1 受理与查询

以下相对路径以 `/api/ai/v2` 为根，C 表示 `/conversations/{id}`。沿用 Result 的整数 code、message、data、timestamp。业务原因码放在 data.reasonCode，需为新接口补充结构化错误映射，不能依赖现有 Result.fail 自动包含 data。

| 方法与路径 | 请求 | 响应要点 |
| --- | --- | --- |
| GET /panel-capabilities | 当前用户 | 保留 guardedStop、planCancel、instanceStop 和 panelItemsVersion=0。独立增加 inboxVersion、followUp、followUpIdleStart（支持核验前驱并自动衔接）、steering、limits 和可用动作，不借用 2B 版本 |
| POST C/runs | 原字段与第 2 节策略 | 202。admission 为 started、queued 或 steering。原 started 返回 runId、eventsUrl、reused。新增 entryId、status、inboxRevision、revision。Follow-up 另返 targetRunId、可见的 dispatchedRunId、消费状态、reasonCode 和允许动作。尚未启动时不返回新运行地址 |
| GET C/submissions?clientMessageId=… | 原键 | 返回原 admission、当前状态、可见的 dispatchedRunId、answerMessageId、resolution、reasonCode 和可执行动作。404 只表示本次读取未找到 |
| GET C/inbox | 可选游标、页长和 If-None-Match | 同一快照的版本、待办总数、未决项、阻塞、队首、运行摘要和分页记录。ETag 绑定用户权限版本、会话和查询范围 |
| PATCH C/inbox/{entryId} | requestId、expectedRevision、同模式完整替换载荷 | 仅可编辑未领取的 Follow-up。拒绝修改模式、目标和纠偏正文。重新选择见 2.1 |
| POST C/inbox/{entryId}/withdraw | requestId、expectedRevision | 本地完成 200，在途撤回 202。placed 后返回 409 ALREADY_PLACED，提供受保护停止或业务核查入口 |
| POST C/inbox/clear | requestId、expectedInboxRevision、明确的 entryIds | 只清空确认时的 queued Follow-up 集合。版本变化、混入其他模式或已领取则整体 409。纠偏单独撤回 |
| POST C/inbox/drain | requestId、expectedInboxRevision、headId、expectedRevision、acknowledgedBlockerIds | 202，写一次性取首授权和占位。仅消费指定版本指定条目。变更、撤回、新阻塞或过期使授权失效并提示重新确认 |
| GET C/inbox/commands/{requestId} | 当前用户和会话 | 返回命令受理结果、关联条目和最新进度。未查到时只按原键同参重试 |
| GET C/messages | 原分页参数 | 增加 inboxRevision、未决摘要、可用动作与原因、段标识和活动运行能力。保留 activeRun.lastSeq、partialBody 及既有 2A 字段。无运行也要返回待办状态 |

**示例一，完成后继续**。发送时记录 R1。请求到达前若 R1 已结束，服务端根据 2.1.2 决定立即启动、排队或拒绝。

```json
{
  "clientMessageId": "7d336600-73d8-4fe5-a7d7-175d2446cc57",
  "text": "导入完成后检查空值分布",
  "whenBusy": "followUp",
  "whenIdle": "start",
  "expectedRunId": "b98afdf4-02f1-4f04-b0c2-4cac3de06779",
  "onAbort": "keep"
}
```

**示例二，针对无绑定的本轮纠偏**。以下六个字段为完整白名单，两个预期计划字段必须显式为 null。单独构造请求，不展开普通 sendV2Message 的 payload。不得透传模型、page、技能、附件、资源、记忆、onAbort、replyToRunId、humanInputResponse、approvalMode、resumeResponses、appendToQueue、regenerate 或授权字段，额外字段即使为空也拒绝。继承原运行已获授权的上下文。

```json
{
  "clientMessageId": "87544531-7ad1-4a8e-9091-f2f93665b102",
  "text": "按月份分组，保留空值",
  "whenBusy": "steer",
  "whenIdle": "reject",
  "expectedRunId": "b98afdf4-02f1-4f04-b0c2-4cac3de06779",
  "expectedPlanId": null,
  "expectedPlanRevision": null
}
```

阶段 1 的 inboxVersion=1、followUp 和 followUpIdleStart 保持原义。阶段 2 在 panel-capabilities 独立协商 steering 和 steeringVersion，GET C/inbox 在当前运行摘要中返回 targetRunId、eligible、reasonCode、expiresAt、剩余额度和动作。部署支持不等于原运行可用。失效时关闭该动作，服务端再校验。POST 返回 202、admission=steering、entryId、targetRunId、status、revision、inboxRevision、allowedActions，不返回新运行地址。GET C/submissions 与 inbox 附 application、answerStatus、resolution、可见回答 ID 和原因。待办集合和总数不含纠偏，纠偏按原运行独立返回。历史消息页按关联运行读取已授权记录，不向浏览器暴露上游控制引用或检查点。

空闲有占位或 held（含独立问题运行期间）仍要追加到原队列时显式传 whenBusy=followUp、whenIdle=reject、appendToQueue=true 和 expectedInboxRevision，不传旧运行目标。该分支在普通忙闲判断之前判定，仍需检查硬性阻塞，队列消失或已换代返回 409。摘要纳入追加标志和预期队列版本。禁止仅凭目标缺失自动追加。

| HTTP | 代表原因 | 客户端动作 |
| --- | --- | --- |
| 400 / 413 | 非法组合、空输入、超过单条限制 | 就地提示并保留草稿 |
| 403 / 404 | 无权、目标不可见或不存在 | 停止投递，清理失权视图，不泄露其他用户的记录 |
| 409 | KEY_CONFLICT、RUN_CHANGED、RUN_CLOSING、CONVERSATION_IDLE、QUEUE_CHANGED、PREDECESSOR_CANCELLED、PLAN_CHANGED、REVISION_CHANGED、DISPATCH_PENDING、INTERACTION_REQUIRED、OUTCOME_UNKNOWN 等 | 读取最新快照，展示变化。不得自动改策略、换键或转为直接启动 |
| 429 | 会话容量或本轮累计额度耗尽 | 展示限制及可行操作，不能无限重试 |
| 503 或网络中断 | 能力不可用或受理结果不明 | 按原键查询。确认未受理时允许保留为草稿。已受理后异步失败通过条目状态反馈 |

### 6.2 会话交接和交互

发送时冻结策略、原运行 ID、提交键和草稿版本。即使随后收到 run.done，也不改写已发请求。已选定目标的纠偏草稿在本轮结束后保留提示，不能让下一次 Enter 无提示地变成普通提问。用户在空闲状态新输入的普通问题继续使用原发送流程。

| 返回或变化 | 前端动作 |
| --- | --- |
| steering | 原运行旁显示等待投递、等待应用、正在应用、撤回核查或 4.3 的结果。不启动新订阅、不新建正式气泡、不修改已有待办。已有待办时提示“纠偏仅影响本轮，已有待办保持不变”，提供查看入口 |
| started | 显示“已开始下一轮”，以返回的新 runId 和 eventsUrl 接续。若已收到更新快照，先核对活动运行，不能回退到旧连接 |
| queued | 展示队列位置、等待对象、核查或确认入口。允许按服务端动作编辑、撤回。不要为 R1 新建订阅或重复提交 |
| 请求重放或状态查询 | admission 只说明首次受理方式。优先按最新 status、dispatchedRunId 和会话快照恢复。已经启动或结算的 queued 项不再显示为待领取 |
| 目标已换、前序取消不保留或严格纠偏被拒 | 保留草稿，明确说明未受理，刷新后由用户选定新目标或重新提问。不得自动改发 |
| 缺少 followUpIdleStart | 不发送 followUp + start。若明确支持仅限运行期间受理的排队协议，仅提供标明“本轮结束后需重新发送”的严格排队，否则关闭该入口。能力缺失不能降级成普通发送 |

服务端必须独立校验能力，未启用 followUpIdleStart 时对该组合返回 409 FOLLOW_UP_IDLE_START_DISABLED，禁用期间已受理请求仍按原键回放。网关和旧节点的兼容要求见下文。

**交互优先级**　等待应答走原 reply 和结构化澄清卡片，审批只开放原审批卡片与授权入口，未知时禁发。空闲且无占位时默认普通提问，运行中默认 Follow-up。明确选择纠偏时冻结草稿所属 R1，停止、换轮、能力丢失或页面选择变化时保留草稿并提示重新选择，禁用隐式降级。新附件、引用、模型或技能变更须由用户明确取舍。模式菜单按实际原因解释启动中、收尾中、权限、计划、子任务或前一项核查中。独立协商重试能力，不能沿用 useInbox 按 followUp 可用性判断所有 whenBusy 的分支。

1. Composer 保留停止按钮，增加“完成后继续”和可用时的“中途纠偏”。运行时 Enter 使用当前显式模式，初始为“完成后继续”。Shift+Enter 换行，Ctrl/Cmd+Enter 选择“完成后继续”，Alt+Enter 严格纠偏。Alt+↑ 只打开最新可编辑项，存在草稿时先确认。输入法组合、长按重复、弹层选择及不支持的修饰键不得触发错误发送。所有动作有可聚焦按钮、文字状态和读屏提示。
2. aiV2Store 按账号、会话、草稿代次和提交键隔离请求。只在确认受理且草稿未改变时清理对应文本和引用。切换会话、退出登录或晚到响应不能覆盖其他草稿。失联显示“核实中”，不把本地离线草稿标为服务端排队。新协议受理前不新增正式气泡，按服务端消息 ID 合并正式记录。
3. 输入框上方展示顺序、等待对象、撤回进度、失败原因和下一步。右侧“任务与上下文”只补摘要和定位，不改变文档 31 的运行、计划和实例动作。停止回答时说明剩余待办处理策略。管理队列不能触发计划取消、实例停止或批量执行业务。
4. 收到 run.done、run.failed、取消或 SSE 410 后，只关闭对应 runId 的连接，取最新 messages 和 inbox。若 R2 已启动，按 R2 自己的 lastSeq 订阅。若还没有 R2 但有待办、占位或核查，持续条件查询。禁止在 run.done 后依赖 run.handoff。重连以快照覆盖旧增量，再接收更大序号。旧 R1 的回调不得关闭 R2。
5. 所有影响队列、调度和可用动作的变更递增 inboxRevision。文本增量只推进运行游标。多标签页用按用户和会话隔离的 BroadcastChannel 仅发布失效提示，跨节点依赖服务端版本。可见且有待办时建议每 2 秒复核，空闲时 15 秒，后台降频，恢复焦点、上线或收到提示立即刷新。消息页和队列版本不同则重读较旧侧，拒收过时响应。退出登录销毁订阅和缓存。
6. 新前端遇到老后端、超时或缺能力字段时关闭未获确认的动作，运行中保持原停止交互，绝不把纠偏请求交给忽略新字段的旧接口。网关开启新协议前须保证全部可路由实例识别策略，降级先在入口拒绝带新字段的请求。老前端读到排队占位仍受后端互斥保护。

## 7. 分阶段实施与发布门槛

以下为实施顺序，未勾选表示尚未验收。每阶段先跑上一阶段回归。涉及上游适配的工作须单独排期和交付，不能用本地模拟通过替代真实环境门槛。

### 7.1 阶段 0A · 正式运行可恢复性验证

- [x] 记录 Java、Gateway、worker、数据库、检查点和流存储版本。用现有令牌签发链建立两个用户、两条线程，验证请求主体、元数据和派发键隔离。
- [x] 在 DeerFlowSessionClient 到 Gateway 间模拟受理前断线、受理后丢响应、跨进程连接、重启、流过期、重复准入以及同键不同载荷。记录真实返回头和上游运行数。
- [x] 证明可查询原运行、识别等待人工输入、获取终态与业务关联。列出各类工具可核对的完成信号和不能自动衔接的名单。
- [x] 交付准入防重有效期、恢复路径、只读核查流程和缺失能力列表。不能阻止重复运行或无法隔离未知状态时禁止开启自动派发。仅能安全核查的故障窗口必须向运维明确标注。
- [x] 先用不含新增补丁的基线跑 T15、T29、T30、T54、T55。记录按键恢复可否复用、是否需要只读接口、缺流时能否取得完整结果及人工核查路径。若新增接口，用相同故障脚本复测两版并附上差异。

### 7.2 阶段 0B · 纠偏可行性验证

在隔离环境按下表串行推进。基线保留原版镜像，原型只用于证明缺口，不能接管阶段 1 服务。先记录内存预算、容器上限和停止条件，复用数据库与网关，双节点仅在接管场景同时运行。记录峰值、OOM、连接池和积压，资源不足时停止扩容并标记阻塞。

| 步骤 | 操作与产物 | 放行条件 |
| --- | --- | --- |
| 0B-1 原版基线 | 固定实际启动命令、镜像摘要、工具配置、线程代次、检查点和 run_inputs 存储。用两位用户、两条线程，对照 session 与 internal，分别启动普通、只读候选、计划、GIS 和 SQL 子代理运行，列出可用工具和拒绝原因 | T09、T31、T56 的原版负例和 B01–B02 有证据。无可强制执行的只读候选时停在此处，记录产品决策 |
| 0B-2 最小原型 | 先在项目适配包注册路由和策略。逐项验证原运行授权、Worker 安装、中间件装配、状态原子更新、受限投递和撤回。每次只为已复现缺口增加一个通用扩展点，记录可移除条件 | T09、T31、T56、T57 和 B03–B05。必须观察到原运行 HumanMessage、检查点与单项回执三者对应，原生 session 仍正常 |
| 0B-3 故障与恢复 | 对同一输入在受理、领取、图提交、确认、撤回各边界断网或停止进程。切换 Worker，截断列表，执行一次真实清理。分开记录原图能否继续与仅核查证据能否完成 | T17、B06–B10 及 T61–T64、S35 的上游场景。串行撤回不成立则原型先过 T66。无充分回答证据可选关联待核实，缺应用证据不放行 |

- [ ] 每个场景保存脱敏请求键、运行链、上下游状态时间线、版本、领取与注入次数、模型和工具调用、检查点标识及清理前后对照。原版失败、适配成功分列，不能用模拟接口代替真实 internal 正例。
- [ ] 形成逐项决策表，列明运行白名单、拒绝原因、实际授权传递点、需要修改的上游符号、回退办法、证据保留期限、迟到请求最长有效期、是否必须启用屏障、回答证据与分支能力。任一安全门槛未证实则保持关闭，阶段 1 继续独立运行。

### 7.3 阶段 1 · 单条 Follow-up 端到端交付

| 顺序 | 修改范围与实施工作 | 可验收产物 |
| --- | --- | --- |
| 1.0 | 采用 4.5 原版镜像与只读核查路径。关闭纠偏授权 | 原版启动、幂等、状态和取消证据见阶段 0A |
| 1.1 | 数据库扩展、提交台账、命令防重、会话调度和依赖记录。先接入旧请求查重，再迁移新路径 | 历史样本回放、唯一约束和并发迁移报告 |
| 1.2 | 拆分 ConversationService 的事务启动与外部派发。DeerFlowSessionClient 实现固定准入键、查询、接管和取消衔接。覆盖全部正式入口 | 每个新运行恰有一个派发任务，工作器退出可恢复或明确进入核查 |
| 1.3 | 接入 finish、ExecutionControlService、计划转换、OperationLedger、GIS、实时批次和超时处理。实现 T1、T2、依赖唤醒与对账 | 终态路径清单、锁顺序测试、无回答丢失及越序执行 |
| 1.4 | AiV2Controller、授权服务和前端请求层按 2.1 区分原目标结束和换代，复用 T2，完成受理、查键、编辑、撤回、清空及单条恢复。命令授权一次有效 | 新旧协议契约、权限回收和并发测试 |
| 1.5 | Composer、aiV2Store、AiAssistantSidebar 按能力发送策略，区分立即启动、已排队和未受理，接入状态、阻塞说明、草稿保护、快照交接和多页刷新 | 浏览器录屏、刷新断线回归、2A 控制回归 |
| 1.6 | 仅观察调度判定，再按账号灰度受理和自动消费。保留受理、消费、派发恢复三个独立开关 | 故障演练、监控及回滚报告 |

- [x] 0A 门槛、8.2 全部用例（含 T46–T53 跨终态衔接）和 T43 通过。真实运行至少覆盖普通问答、异步业务、GIS 和计划继续。禁止只有内存唤醒的过渡版本上线。
- [x] Steering 和批量模式保持关闭。灰度停止新增后，已有项仍能查询、撤回及安全结算。

### 7.4 阶段 2 · 严格 Steering

以下步骤均未实施。0B 通过后按依赖顺序交付，任何单步合并都不自动启用服务。

| 步骤 | 实施范围 | 合并与验收条件 |
| --- | --- | --- |
| 2.1 存储与兼容 | 先部署兼容读取、显式模式过滤和公共互斥，再执行 5.1 增量迁移。拆分正式输入和纠偏查询，升级清理、命令防重、版本及监控 | S01–S03、S07–S08、S28–S29。无新写入时双向兼容，不重算旧摘要、不重放历史 |
| 2.2 受限运行 | 接入运行类型、受限授权、能力协商及原 Worker 控制器。禁用危险工具和控制动作，完成持久化注入映射、单项证据与恢复所有权 | 全量复跑 0B。T10、T59–T63、S11–S17、S19。每处上游改动有原生对照及禁用测试 |
| 2.3 Java 投递和对账 | 统一入口分流，建立独立投递、核查和撤回服务。接入 3.4 全入口互斥、终态通知、租约、旧代次拒写和唤醒 | T02、T03、T08、T16、T27、T39、T40、T64，必要时 T66。S04–S06、S18、S20–S25、S33–S35。丢响应不重复执行 |
| 2.4 交互与历史 | 独立请求构造器、运行能力、原键恢复、关联卡片、应答优先级、导出裁剪、分支与重新生成限制。先部署只读展示，再启用输入 | T22、T23、T41，S09–S10、S26–S27、S31–S32。无可靠水位验 T67 保守路径 |
| 2.5 隔离发布回归 | 走真实网关及前端生产构建，串行执行单节点、双节点、升级、代理故障、降级、恢复和资源稳定性测试 | 8.1 全部、8.2 全部、T43、8.3 全部基础与条件用例、T65、T69、S01–S35 和文档 31 的 2A 回归全部通过。T44、T45 验关闭路径。更换基线时加 T68 |

**最小改动顺序**　优先复用 Gateway 生命周期、RunManager、RunInputs、现有检查点和 SQL 原子更新。内部路由、策略、证据 DTO 与开关放在 omnifusion_ai。授权无法传递才改 deps/services 和执行上下文。确需补齐的通用行为集中于 worker.py 的受限控制器、inputs.py 的原子条件、input_control.py 的恢复与确认、run_input_middleware.py 的工具限制。先证明原装配或 JSON 存储不满足再动 agent.py 或存储层。首版不为排序、回答归属或分支强改 journal、线程路由或模型循环，证据不足时按 4.3 降级。

- [ ] 使用阶段 1 同等代理矩阵覆盖发包前丢弃、受理后丢响应、延迟、重复、乱序、断流、409、503 和恢复时流缺口。逐场景比对正式运行数、输入行数、真实注入次数、工具副作用、关联投影及最终待办顺序。
- [ ] 灰度前记录资源预算、观察时长和核查时限。先单账号再扩大范围。任何越权、重复注入、目标漂移、错误撤回、误消费、原回答丢失、不可追溯未知项或 OOM 均停止放量，修复后从失败步骤及相关回归重验。

- [ ] 复用 DeerFlow 的 `tests/test_extension_agent_runs.py`、`test_run_inputs.py`、`test_run_input_graph.py` 和 `test_sse_observer_disconnect.py` 覆盖原生行为。项目补内部身份、适配路由、跨服务及浏览器用例。现有测试通过不能代替实际内部身份验证。
- [ ] 输出原版与适配版镜像摘要、实际改动文件和原因、依赖版本、迁移及回退步骤。上游新增等价能力时优先移除对应补丁，逐项复跑兼容测试。

### 7.5 阶段 3 · 扩展评估与运行保障

- [ ] 先以真实队列长度、等待时间和用户需求评估是否需要批量。默认 one-at-a-time。只做性能调优和监控可独立交付。
- [ ] 如需 all，先另行评审多输入到同一运行的关联表、逐项回答归属、批次摘要与限制、事务内冻结成员、整批撤回边界和部分失败展示。仅允许用户明确选中的同会话、同权限、同模型、同记忆及上下文且无前后依赖的只读项。禁止拼串冒充多条输入。
- [ ] 计划内纠偏需独立通过 4.1 的应用时和工具执行时验证。无法证明安全时保持关闭。批量或计划内能力未启用不能标记为已验收。
- [ ] 对照上游新版本复核每处改动的必要性。按 T68、T69 验证无补丁基线和适配版本。计划内纠偏或批量试点不得复用普通文本授权扩大范围。

### 7.6 监控与回滚

新增指标按部署和运行类型统计可纠偏比例及拒绝原因、待投递时长、检查点滞后、最老未决与撤回时长、迟到回执、重投尝试、重复应用、被重新规划的工具调用、回答待核实数和阻塞 Follow-up 时长。不得以用户 ID、输入原文或令牌作为指标标签。超时只告警，不改变应用事实。

按阶段记录入队到领取耗时、等待原因分布、最老队首、租约接管、重复准入、未知结果时长、取消未决、终态后仍未结算的条目和跨节点投影冲突。出现同一派发键多个上游运行、跨用户关联、旧代次成功写入或绕过阻塞时立即停止新增与自动消费，保留只读核查、取消和既有运行恢复。告警按脱敏关联 ID 定位，不附用户内容。

回滚先在网关隔离新协议，再停新增和新领取，保留已受理查询、撤回及在途对账。确认无活跃新任务和待恢复租约后才能回退不认识新表的程序。未结算记录仍存在时保留兼容工作器与互斥检查，不能把新任务交给旧 afterCommit。数据库只做向前兼容迁移，禁止删除台账来解除阻塞。

**混合版本与降级**　原版 Java 不认识新模式和未决互斥。写入前必须升级或隔离所有能访问这些会话的 HTTP 节点、定时消费者、计划与 GIS 工作器，单靠入口灰度不足。旧节点仅在隔离副本做兼容验证。降级先关新增和领取，保留兼容核查、撤回及线程保护。未决清零后仍须证明旧版能安全处理存量新状态，否则保留兼容版本。不得清表或回滚 V34–V36。

**DeerFlow 发布顺序**　先发布兼容读取与存储，再部署全部 Worker，最后开放受限 POST 和 Java 入口。新增受理、原单项查询与撤回、运行时注入、有序展示分别控制。混合版本期间仅实际能力已证实且不会被旧 Worker 接管的运行可以灰度，否则保持关闭。记录受限控制器安装失败、回执滞后、检查点缺口、撤回未决、重复应用和能力不匹配次数。

**DeerFlow 回退顺序**　先停 Java 新投递及上游新提交，保留单项读取、撤回、恢复所有者和已受理项的处理能力。发现授权异常时立即禁止新领取和危险动作，在途项按证据核查。核实所有旧请求均已结算或已隔离且有兼容核查路径，再退 Worker 和适配入口。仅有序展示故障时先退回关联展示。除正式运行的共享依赖故障外，关闭 Steering 不停止 Follow-up。

## 8. 逐项验收清单

用例按首次必须通过的阶段分组，编号用于跟踪回归。每项记录环境版本、测试账号角色、前置数据、提交键与运行链、实际结果、数据库和上游脱敏证据、前端截图或自动化报告。失败项附修复版本和复测记录。表内 ☑ 表示已在隔离环境验收通过，□ 表示未验收。单元测试覆盖状态转换，集成测试使用真实 PostgreSQL，鉴权、恢复及交互验收需接真实 Gateway、worker 和浏览器。

### 8.1 阶段 0A 与 0B

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| □ T09 · 0B | 用实际内部身份建运行并提交、查询、撤回。换用户、线程、worker 类型再试 | 未适配环境如实关闭。开放环境原运行安装控制器且全链可用，越权请求无数据和副作用 |
| ☑ T15 · 0A | 上游受理后丢响应，换节点重复同键，模拟 store_only、桥丢失和键过期 | 可核对同一上游 ID，或保持 verifying 并阻止重发。同一键上游运行总数不超过一 |
| □ T17 · 0B | 同线程多轮累计超过 32 条，查早期输入，再覆盖最新检查点并重启 | 原输入仍有单项证据。截断或推算未应用不能触发重发 |
| ☑ T29 · 0A | 同一主体两会话及不同主体复用客户端键，注入不匹配的运行位置和元数据 | 合法作用域互不影响，错误回执不能绑定 |
| ☑ T30 · 0A | 进入 waiting_for_input、审批、交互查询不可用，再完成指定应答 | 普通待办不充当应答。解除后只判定一次，未知时不自动启动 |
| □ T31 · 0B | 关闭输入存储、检查点、受限授权或单项查询中任一项 | 能力判定失败，不能只凭 features 开启入口，既有未知项可持续核查 |
| ☑ T54 · 0A | 基线镜像在单进程和双节点分别重放同键请求，再断开创建流与复用流，比较实际取消行为 | 记录准入键作用域、有效期、Content-Location、store_only 和 gap。能确定原运行或保守核查，无重复启动 |
| ☑ T55 · 0A | 模拟响应丢失且无运行 ID，验证选定恢复路径，换主体、线程和摘要，重复只读查询 | 只关联同一原运行。可选查询无创建副作用，不可确认时停在 verifying。无专用查询时附等效恢复或核查证据 |
| □ T56 · 0B | 对照原生 session、原版 internal、受限 internal，分别测试真实启动入口、绕过适配入口和缺失 Worker 授权 | 仅符合策略且控制器已安装的运行报告能力。通用 bind 不放宽，原生会话行为不变 |
| □ T57 · 0B | 使用实际输入存储写入可选字段，跨节点读取、重启并执行一次清理，核查旧记录 | 证据在保护期内完整，旧数据不冒充已确认。无法满足时给出迁移方案或保持关闭 |

#### 8.1.1 阶段 0B 原型专项

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| □ B01 | 对照实际镜像、原版源码、ASGI 入口、原生 session 和 internal | 能定位授权拒绝与 Worker 未安装的实际位置。裸启动不误报能力 |
| □ B02 | 枚举真实工具注册、动态技能、计划绑定、SQL 子代理和执行入口 | 至少有一类可强制执行的只读正例。混合、委派、系统和可写运行全部拒绝 |
| □ B03 | 同用户双线程、双用户、同名重建线程、授权过期和伪造上下文 | 仅原主体、原代次、原运行可提交，不授通用 AgentRuns |
| □ B04 | 真实提交并在模型前、推理后、工具执行中和收尾时观察 | 记录准确注入边界、重新规划和工具执行事实，不能伪造中断 |
| □ B05 | 对照原生与受限运行的工具列表和实际调用，尝试 queue、retry、控制和委派 | 原生行为保留，受限调用无副作用，原 2A 控制可用 |
| □ B06 | 检查点前后、确认前后终止进程，原节点和另一节点分别核查 | 区分恢复证据和恢复执行，确认最多一次，无重复注入或工具调用 |
| □ B07 | 延迟 POST，撤回先到，响应丢失，授权过期前后重复投递 | 有明确最终封闭证据，不能证明则先通过 T66，超时不误报撤回 |
| □ B08 | pause、reopen、摘要移除、列表截断、检查点滚动、重启及清理 | 曾领取标记与原映射可核实，证据不足保持未知 |
| □ B09 | 比较原回答、纠偏后无新推理、多条纠偏共用推理和模型失败 | 能分别证明应用与回答。缺归属证据时按 4.3 展示，不把旧回答当新回答 |
| □ B10 | 切换 Worker、过租、撤权、进入审批、关闭新提交，再重放旧响应 | 旧所有者不能领取或覆盖证据。保留独立核查和撤回路径，未决项可追踪 |

### 8.2 阶段 1

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| ☑ T01 | 同键并发提交，分别改变文本、附件顺序、策略或目标，编辑后重放原请求 | 同意图一个条目，异参 409。编辑不回滚，直接发送与入队不能各成功一次 |
| ☑ T04 | 撤回与取首竞争，随后对 placed 再撤回 | 仅一个胜者。已启动项指向原运行控制，撤回不触发隐式停止 |
| ☑ T05 | R1 已回复“已提交”，后台操作随后失败 | 提问可为 done，队列先 waiting 后 held，失败业务不触发下一步 |
| ☑ T06 | GIS 完成、人工发送、计划继续和队首同时竞争空闲会话 | 已落库的优先交付先处理，恢复运行权限不扩大，无双活动运行 |
| ☑ T07 | 两节点并发停止、独立取消、计划绑定、GIS 领取、删除和取首 | 无锁顺序反转，版本变化重判。控制目标不漂移，终态只写一次 |
| ☑ T11 | 空闲分别提交普通提问、绑定已结束 R1 的 followUp + reject、缺目标的 followUp + start 和旧版本追加 | 依次为正常启动（无阻塞）、409 CONVERSATION_IDLE、400 和 409 REVISION_CHANGED。各场景独立重置，旧客户端忙时仍为 409 |
| ☑ T12 | 入队响应丢失，等到空闲、已取首或已撤回再按原键重放 | 返回原受理与当前进度，不产生第二次提交或新运行 |
| ☑ T13 | R1 终态后令 R2 附件过期、模型禁用或事务故障 | R1 回答、产物、事件完好，无新增 run.failed。永久错误阻止队尾越过，瞬时错误可恢复 |
| ☑ T14 | 所有正式启动入口分别在提交后、唤醒前杀进程，模拟线程池拒绝 | 每个运行仅一个派发任务。重启沿用原 ID、授权范围、记忆选项和请求摘要 |
| ☑ T18 | 节点 A 领取后失联，B 接管，A 恢复并返回旧结果 | 旧代次不能更新状态或重复投影，迟到取消关联得到处理 |
| ☑ T19 | 停止 R1，分别验证 keep 和 withdraw，再发送独立问题并完成 | 仅匹配取消策略的未领取项撤回，保留项仍 held，独立回答不恢复旧队列 |
| ☑ T20 | 来源 A 的计划在 B 继续，操作经历执行中、结果不明、失败及成功分支 | 按真实依赖重查。A 的待办不被 B 领取，未知不可强行解锁，失败需确认 |
| ☑ T21 | GIS 只写通知、抑制交付、服务暂不可用各一次 | 无运行终态也能重判，既不丢唤醒也不把抑制视为成功 |
| ☑ T24 | 提交途中切换会话、登录账号、修改草稿、断网和刷新 | 晚到响应不污染新会话或清空新草稿，失联按原键核查 |
| ☑ T25 | 入队后和派发前分别撤销用户、工具、项目或附件权限 | 不以系统身份执行，不暴露旧载荷，已可能受理的任务单独核查 |
| ☑ T26 | 两标签页同时编辑、清空、追加、撤回和执行下一条，重放命令 | 旧版本冲突，新条目不被误删。相同命令只生效一次，新阻塞使原授权失效 |
| ☑ T28 | 新旧前后端交叉部署、关闭能力、灰度回滚、带待办重启 | 老请求兼容，新策略不落入旧接口。已受理项可查、可安全处理，无双启动器 |
| ☑ T32 | F1、F2 在 R1 排队，F1 启动 R2 后加入 F3，R2 失败 | F1 绑定 R2，F2 和 F3 都被阻止。人工只放行已确认的队首 |
| ☑ T33 | T1 与 T2 间断开 SSE，分别在 R2 启动前后刷新，模拟 410 和 R1 迟到事件 | 无需 handoff 即发现 R2，按 R2 游标订阅，旧回调不能关闭新连接 |
| ☑ T34 | 分别在 ready、sending、attached 停止，延迟返回上游 ID 和取消回执 | 未发项不发出，未知项封锁线程，晚到 ID 交给原取消请求，业务状态独立 |
| ☑ T35 | 旧库升级，回放旧运行，归档、移项目、删除有待办或未决任务的会话 | 不派发历史运行。明确处理待办后才可变更，未决核查不丢失 |
| ☑ T36 | 并发达到条数和字节上限，再编辑扩容、清空、重试及重新上传 | 不超配额，不绕过原附件验证，错误后原草稿可恢复 |
| ☑ T37 | 在停止与取消之外触发超时、空答、流缺口、工具成功但终态事件丢失 | 已知无答不误报成功。缺证据保留核查，补齐后按同一运行结算一次 |
| ☑ T38 | 复测 2A 受保护停止、独立取消、实时批次、上游取消、计划继续及旧面板 | 原版本校验、授权及对象范围保持，未引入暂停或 2B 接口依赖 |
| ☑ T46 | 同一前置场景分别让 Follow-up 请求先于 R1 终态提交、晚于终态提交。R1 有最终回答且无关联业务 | 前者 202 queued 后由 T2 启动，后者 202 started。每次试验只有一条提交、一个 R2、一条派发任务，R1 与 R2 关联正确，无需二次发送 |
| ☑ T47 | R1 已回答且当时无待办，随后提交 Follow-up。关联导入分别处于执行中、未知、成功和失败 | 执行中 waiting，结果未知 held 且不能放行，成功且无阻塞才启动，失败 held。核对晚入队依赖记录和定时唤醒，无需再收一次 run.done |
| ☑ T48 | R1 已停止，分别以 keep、withdraw 提交。另测先入队再停止、取消未确认和普通失败 | 已确认停止时 keep 保留待办，withdraw 在首次受理前返回 409 并保留草稿，已受理项按策略结算。未确认不提前撤回，普通失败不触发 withdraw |
| ☑ T49 | 将绑定 R1 的新请求延迟至 R2 开始、R2 结束后分别送达，再对已经受理的原键重放 | 两个新请求均 409 RUN_CHANGED，不绑定 R2，不创建 R3。原键返回既有结果。跨用户、跨会话不可见，无信息泄露 |
| ☑ T50 | 同链已有队首、派发占位、GIS 待交付和无关 held 队列分别出现时提交，另测会话等待人工输入 | 同链只追加，GIS 先交付，无关队列返回 QUEUE_CHANGED，待答交互返回 INTERACTION_REQUIRED。无插队、无误应答 |
| ☑ T51 | 两节点同时收到同键跨终态请求，丢失首次响应后刷新。另用两个不同键并发竞争立即启动 | 同键只启动一次，查询可恢复原受理和最新进度。不同键按锁内事实重判，已有 R2 时后到的 R1 请求拒绝。无重复消息、任务或订阅 |
| ☑ T52 | 浏览器发送后先收到 run.done，再分别收到 started、queued、409 或超时，切换账号后再返回 | 请求策略与目标不变。仅订阅实际新运行，等待项显示原因。拒绝保留草稿，超时按原键核查，晚到响应不覆盖其他草稿 |
| ☑ T53 | 分别撤掉自动衔接能力、停止自动消费、关闭新增受理，再恢复服务 | 缺能力不发新版组合，服务端拒绝不支持的组合。停消费时无立即启动，已入队项仍可查。恢复后逐条重判，旧请求重放不重复执行 |
| ☑ T58 | 无 Steering 适配时跑普通发送、Follow-up、GIS 恢复、计划继续和停止。追踪两端调用 | 每轮只有一个正式运行，DeerFlow queue 和输入 retry 调用均为 0。whenIdle 等策略由 Java 判定，保留原工具范围 |

### 8.3 阶段 2

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| □ T02 | 本地运行已创建但上游 ID 延迟，随后分别取得 ID、停止或启动失败 | attached 且运行能力确认前不受理、不暂存。保留草稿，不自动补发 |
| □ T03 | 在收尾、空闲和目标刚结束时提交严格纠偏，包括非法 start 组合 | 收尾和已结束分别返回 409 RUN_CLOSING、CONVERSATION_IDLE，非法组合 400。保留草稿，已受理项按证据结算。无新运行、无自动转队 |
| □ T08 | 在 forwarding 提交后、上游接收后、检查点确认后分别杀进程 | 只核对原输入，最多一次注入和一次投影，不凭超时结算 |
| □ T10 | R1 换成 R2，同一运行从无计划变为有计划，或计划版本变化 | 旧目标不改投。无法约束投递后绑定变化的运行不开放 |
| □ T16 | 无输入 SSE 但检查点已确认，或仅有 SSE 而检查点未确认 | 前者据单项证明恢复，后者不标已应用，结果不明不能改发 |
| □ T22 | 在原回答、纠偏注入、后续回答各边界刷新、重放、乱序，终态回执迟到 | 首版按原运行关联，partialBody 仍为本轮增量，纠偏和产物不重复，终态后无新运行事件。实时分段另验 T67 |
| □ T23 | 对含纠偏历史创建分支、导出和重新生成，对旧数据制造相邻歧义 | 原依据不变。未能完整核实或清除执行引用时禁用相关操作。导出只含授权历史，普通轮次不退化 |
| □ T27 | pending、applying、applied 分别撤回，模拟 DELETE 早于 POST | 已应用不能撤回，未核实不能报成功。确认撤回后迟到请求不再注入 |
| □ T39 | 使用多字节文本测试 16 KiB、16 条、64 KiB 边界和取消后累计，夹带文件、技能或页面 | 本地和上游限制均生效，超限和不支持的上下文不静默丢弃 |
| □ T40 | 连续两条纠偏、已应用后立即停、无后续答复、按原文尝试取消计划 | 未决项互斥，已应用事实保留，不能误认获得新回答或改变原取消依据 |
| □ T41 | 输入法选词、快捷键、弹层、键盘导航和读屏操作，运行间切换 | 无隐式提交、焦点丢失和模式误用，严格模式不可用时不代发 |
| □ T59 | 访问内部路径时分别使用浏览器会话、无授权、过期授权、不同用户或同名重建线程，尝试伪造上下文字段 | 服务端按动作重新授权，拒绝不匹配身份及线程代次，不泄露输入。原生路由不能绕过受限策略 |
| □ T60 | 在受限纠偏后检查工具清单，并测试 manage_current_work 的 stop、replace、continue 以及 queue、retry 请求 | 控制动作不对模型开放，执行入口同样拒绝。无取消、清目标、委派或沙箱重置。2A 原入口仍可用 |
| □ T61 | 运行中换 Worker、撤销权限、授权到期或移除检查点，再发送或领取纠偏 | 旧所有者无法确认，能力失效后无新领取。经独立授权仍能核查在途项 |
| □ T62 | 在图检查点已提交但 acknowledge 前终止进程，再执行恢复和重复确认 | 依据原历史检查点幂等补证，不重复注入。历史不足时保持 unknown，禁止猜测或自动改发 |
| □ T63 | 先后模拟原生 pause、reopen、摘要移除消息、同批多输入和迟到状态回包 | 不把暂时关闭或推算状态当终局，保留输入映射和真实应用顺序，旧版本不覆盖新证据 |
| □ T64 | 在串行撤回时延迟 POST、丢响应、返回 404、重复 DELETE，并让同键重试晚到 | 未证明结束时保持 cancel_requested。确认取消后不可再次注入。已应用时保留事实并提示撤回失败 |
| □ T65 | 同时运行原生用户和受限用户，切换版本并关闭新增投递，再完成存量对账 | 原生 queue、控制工具和幂等流程不受影响。未就绪节点不受理，关闭纠偏后仍可查询和安全处理，Follow-up 保持可用 |
| □ T66 · 条件必验 | 先 DELETE 后 POST，再模拟重复取消、不同主体、标记过期和已领取冲突 | 仅原授权范围生效，确认取消后不再注入，已领取不能伪造取消。串行方案无法证明最终封闭时必须启用并通过，否则验证 T64 保守路径 |
| □ T67 · 可选 | 开启顺序水位后跨节点重放应用事件及输出，注入缺口、乱序和重复游标 | 仅有可靠边界才分段，输出与产物不重复。未启用或缺证据时验证关联展示 |

#### 8.3.1 阶段 2 与阶段 1 联合验收

每项至少保留请求结果、原运行及派发数量、收件箱前后状态和实际执行证据。涉及用户体验时追加浏览器证据。先记录无纠偏对照组，再启用受限路径。

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| □ S01 | 双节点同时扫描混合收件箱，R1 结束与领取竞争 | 只有 Follow-up 能启动 R2，纠偏从未进入正式派发 |
| □ S02 | 填满 20 条或 256 KiB 待办后提交合法纠偏，反向再测 | 数量、字节和剩余额度独立，队列位置不受 seq 间隔影响 |
| □ S03 | 清空待办、混入纠偏 ID、PATCH 改模式 | 正常清空只影响指定待办，混合请求整体拒绝，原记录不变 |
| □ S04 | pending_delivery 尚未领取时 R1 结束 | run_ended，零上游投递，零新运行 |
| □ S05 | 丢失纠偏响应并结束 R1，再尝试普通、应答、自动和系统启动 | 线程核查阻塞不可绕过，已入队项保留，允许停止 |
| □ S06 | 原运行已结束，迟到证据解除最后一项投递阻塞 | 无新运行事件也能唤醒，重查原业务后最多启动一次 |
| □ S07 | 对同一 R1 连续提交三条已确认纠偏 | 均绑定 R1，各有独立输入键，dispatched_run_id 均空 |
| □ S08 | 运行终态触发器先后遇到正式输入、已应用和未决纠偏 | 只结算正式输入，不能将纠偏批量置 done |
| □ S09 | 已有前段正文，注入后无新模型输出 | 原正文不归给纠偏。确证无回答与证据不足分别展示 |
| □ S10 | 多条已应用输入共用一次有效推理，重复回执 | 各自关联可证的同一回答，正文、产物、用量只计一次 |
| □ S11 | 图写入后、确认前终止 Worker，再启动恢复 | 按原检查点补证，不重复投递、推理或执行业务 |
| □ S12 | applying 经 pause 变为 not_applied 再撤回 | 曾领取记录保留，未核实前不得确认撤回 |
| □ S13 | 查询能力后先换 Worker 或线程代次再 POST | 旧引用失效，不进入新目标 |
| □ S14 | Java 和上游分别接管后让旧工作器回写 | 旧代次拒写，低版本不覆盖，同版本矛盾升级核查 |
| □ S15 | 打开 SQL 子代理配置并枚举实际工具 | 具备委派能力的运行不能通过只读校验 |
| □ S16 | 受理后尝试动态绑定计划、扩大工具和变更授权 | 领取、应用和执行处均受限，原依据和权限不变 |
| □ S17 | 模型生成工具调用后、执行前到达纠偏 | 已丢弃调用无执行回执，界面不误报成功或长期运行中 |
| □ S18 | 工具已经开始时提交纠偏 | 原操作及回执可追踪，不误报中断，不重复执行 |
| □ S19 | 通过模型、历史恢复及扩展路径调用 manage_current_work | 发现和执行均受限，不改变目标、沙箱或子任务 |
| □ S20 | 纠偏与 reply、审批并发，混合字段再提交 | 非法组合 400，待答时仅允许原授权交互，待办不能代答 |
| □ S21 | ready、sending、verifying、attached 缺控制器时提交 | 均不创建输入或投递行，草稿保留 |
| □ S22 | 投递中停止原运行，随后到达应用或自然成功证据 | 停止独立有效，保留真实应用及取消结果，不覆盖原终态 |
| □ S23 | 同时排 keep、withdraw 待办并停止，分别制造真实取消与迟到自然完成 | 仅确认取消时撤回匹配链的 withdraw 待办，不推断纠偏已撤回 |
| □ S24 | GIS pending_resume 与纠偏未决竞争，另测通知及抑制 | 恢复运行等待核销，原交付去重和优先级不变 |
| □ S25 | held 队列申请 drain，随后出现未决投递，再重放授权 | 旧授权不能越过阻塞，重新判定不清除其他业务失败 |
| □ S26 | 应用证据明确，只有回答关联无法证明 | 展示待核实，不标未应用或 no_answer，不单独阻塞健康后继 |
| □ S27 | 对含纠偏的本轮及后续轮次执行分支、重新生成和导出 | 不带执行引用、权限或未决状态，无法证明时禁用，普通历史可用 |
| □ S28 | 在隔离副本上用旧节点读取新状态，演练新旧混合路由 | 旧 FIFO 不误取纠偏。不能识别互斥的节点与后台任务均隔离，未隔离禁止启用 |
| □ S29 | 分别从 V35 经 V36、从已有审批的 V36 升级，保留已编辑队列、授权、派发租约和旧摘要 | 同键回放一致，租约与触发器有效，历史运行零重发 |
| □ S30 | 停止新增、冻结领取、保留核查后恢复开关 | 原待办仍可用，未决线程仍受保护，旧原型不接管 |
| □ S31 | 页面默认附带模型、技能、附件、上下文，另测空格、换行及多字节正文 | 仅发送白名单字段，显式新增上下文不静默丢弃，实际字节摘要一致 |
| □ S32 | 双标签页编辑纠偏草稿，R1 结束、R2 启动后按 Enter 和快捷键 | 原稿保留且不漂移，无自动改发、重复提交或误清新草稿 |
| □ S33 | 同一 run_id 进入 waiting_approval，处理审批并恢复到 wave>0，旧能力和回执迟到 | 原正式输入不提前结算，恢复轮不可纠偏，旧键不投新目标，旧证据不关联新回答 |
| □ S34 | 交互卡片提交与纠偏并发，伪造 humanInputResponse、approvalMode 或授权字段 | 纠偏白名单拒绝混用，核查未决时不消费一次性授权，不替代审批、澄清或业务授权 |
| □ S35 | pending 时撤权或出现审批，随后触发 finish_graph、close 和重启 | 从未领取的输入可安全封闭，曾领取项独立核查，无额外模型循环、应用丢失或等待审批恢复的死锁 |

### 8.4 阶段 3 与发布回归

| 编号 | 操作 | 通过标准 |
| --- | --- | --- |
| □ T42 | 两节点、100 个会话各排 10 条，连续执行 30 分钟并注入节点切换 | 重复启动、漏结算、越权和越序均为 0。剔除业务等待后，健康窗口队首可用到 T2 提交的 P95 建议不超过 5 秒，记录数据库锁等待和积压曲线 |
| ☑ T43 | 停新增、停消费、恢复工作器并演练核查未知项 | 无既有任务丢失，能从告警追到原键、原运行和处置记录。阶段 1 首发前也须执行 |
| □ T44 | 若开放批量，混入不同模型、权限、记忆、依赖、撤回与超限项 | 不满足条件的批次整体拒绝。合格批次逐项关联、逐项可查。未开放时验证开关关闭且 API 拒绝 |
| □ T45 | 若开放计划内纠偏，在应用前后切换绑定并尝试越权写入 | 两道校验有效，原计划依据与审批不变。未开放时验证 UI 与后端均拒绝 |
| □ T68 | 升级上游基线，逐项移除已有等价实现的补丁，对照运行原生测试与受限契约 | 差异有记录，缺少授权或回执能力时关闭纠偏。补丁无法验证时不发布该适配镜像 |
| □ T69 | 按实际部署顺序演练原版、混合版本、灰度和逆序回退，检查保留期与日志 | 不丢失未决输入，不持久化凭据，不出现双控制器。留存镜像摘要和回退证据。阶段 2 首发前也须执行 |

**交付判定**。每阶段分别列出已通过、失败、阻塞和不适用的用例。未启用能力只能记录拒绝或保守路径通过。没有真实环境证据的功能不得标记已联调。任何重复执行、错误目标、越权、丢失原回答或无法追溯的未知状态均阻止对应阶段发布。
