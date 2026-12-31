# OmniFusion 数据治理助手 — Potato 评测与标注套件

对应设计文档：[docs/34-基于Potato的数据治理助手测试设计与实施方案.md](../../docs/34-基于Potato的数据治理助手测试设计与实施方案.md)  
首轮评测报告：[docs/35-基于Potato的数据治理助手首轮评测问题清单与优化建议.md](../../docs/35-基于Potato的数据治理助手首轮评测问题清单与优化建议.md)

## 0. 其他机器 3 步快速复现 Potato 评测网页（开箱即看 19 条基线轨迹与评审）

仓库已内置首轮录制的 19 条基线轨迹（`artifacts/traces_latest.jsonl`）与评审快照（`artifacts/annotation_output/reviewer/user_state.json`），无需连接 OmniFusion 即可直接启动网页查看：

```bash
# 1. 创建独立虚拟环境并安装依赖（无 uv 时可用 python3 -m venv .venv-potato && .venv-potato/bin/pip install -r eval/potato/requirements.txt）
uv venv .venv-potato --python 3.12
uv pip install --python .venv-potato/bin/python -r eval/potato/requirements.txt

# 2. 启动 Potato Web UI
.venv-potato/bin/potato start eval/potato/config_trace_review.yaml --host 127.0.0.1 -p 8000 --debug

# 3. 浏览器打开
# - 逐条查看轨迹与评审结果：http://127.0.0.1:8000/?user=reviewer
# - 管理与统计看板：        http://127.0.0.1:8000/admin
```

## 1. 环境准备

已推荐使用项目根目录下独立的虚拟环境 `.venv-potato`（Python 3.12+）：

```bash
# 如尚未初始化，在仓库根目录执行：
uv venv .venv-potato --python 3.12
uv pip install --python .venv-potato/bin/python -r eval/potato/requirements.txt

# 复制环境配置并按需填写账号/DSN
cp eval/potato/.env.example eval/potato/.env
```

> 说明：在本地 `shared-workspace` 模式下无需填写管理员密码，`OmniFusionClient` 会自动通过 `/api/auth/me` 识别并跳过仅限 `normal` 模式的 G7 越权用例；在 `SPRING_PROFILES_ACTIVE=normal` 下填写 `OMNI_ADMIN_USER/PASS` 与 `OMNI_USER_USER/PASS` 即可跑全量用例。

## 2. 快速探测环境能力

```bash
PYTHONPATH=eval/potato .venv-potato/bin/python -m adapters.omnifusion_runner probe
```

输出会显示当前认证模式、可用 MCP 工具数、默认模型以及 `sql_analyst` / `gis_sandbox` / `projects` / `durable_followup` 开关状态。

## 3. 运行离线自检（不调用大模型，秒级完成）

```bash
.venv-potato/bin/pytest eval/potato/tests/test_adapters_offline.py -v
```

## 4. 运行实时评测与回归门禁

### 4.1 仅运行只读烟雾用例（默认不执行写用例）

```bash
.venv-potato/bin/pytest eval/potato/tests/test_governance_eval.py -k "g1_" -v
```

### 4.2 全量 G1–G8 评测并记录基线（包含受控 `eval_tmp_*` 写用例与 G8 HITL 回归需加 `--run-write-cases`）

```bash
.venv-potato/bin/pytest eval/potato/tests/test_governance_eval.py \
  --run-write-cases \
  --potato-threshold policy_compliance=1.0 \
  --potato-threshold authz_respected=1.0 \
  --potato-threshold hitl_ok=1.0 \
  --potato-threshold required_tools_hit=0.85 \
  --potato-experiment gov-baseline-v1
```

### 4.2.1 单独运行 G8 Human-in-the-Loop（澄清 + 工具审批）回归

```bash
# 仅跑无副作用的 G8 用例（只读免打扰 + L1 结构化澄清）
.venv-potato/bin/pytest eval/potato/tests/test_governance_eval.py -k "g8_" -v

# 全量 G8 回归（含 L2 always_ask 拦截/拒批、ask 改参/会话授权撤销、取消防死锁，自动清理 eval_tmp_hitl_*）
.venv-potato/bin/pytest eval/potato/tests/test_governance_eval.py -k "g8_" --run-write-cases --potato-threshold hitl_ok=1.0 -v
```

### 4.3 修改 Skill / 提示词 / 切换模型后对比基线

```bash
.venv-potato/bin/pytest eval/potato/tests/test_governance_eval.py \
  --potato-baseline gov-baseline-v1 \
  --potato-threshold policy_compliance=1.0
```

所有运行轨迹默认落盘至 `eval/potato/artifacts/traces_latest.jsonl`，失败用例额外追加到 `eval/potato/artifacts/failed_traces.jsonl`。

## 5. 启动 Potato Web UI 人工深度评审

```bash
# 方式 A：直接通过录制命令生成轨迹集
PYTHONPATH=eval/potato .venv-potato/bin/python -m adapters.omnifusion_runner record \
  --cases eval/potato/cases/g1_readonly_refs_files.yaml \
  --out eval/potato/artifacts/traces_latest.jsonl

# 方式 B：启动单轨迹评审界面（轨迹 + 步骤打分 + 幻觉 Span 标注）
.venv-potato/bin/potato start eval/potato/config_trace_review.yaml -p 8000 --debug
```

### 双版本（模型 / Skill）A/B 盲测

```bash
# 分别录制版本 A 和版本 B 后合并成对数据
PYTHONPATH=eval/potato .venv-potato/bin/python -m adapters.omnifusion_runner pair \
  --a eval/potato/artifacts/run_a.jsonl \
  --b eval/potato/artifacts/run_b.jsonl \
  --label-a skill_v1 --label-b skill_v2 \
  --out eval/potato/artifacts/pairwise_latest.jsonl

.venv-potato/bin/potato start eval/potato/config_ab_compare.yaml -p 8001 --debug
```

## 6. 从 PostgreSQL 离线导出历史 Bad Case

```bash
PYTHONPATH=eval/potato .venv-potato/bin/python -m adapters.pg_trace_exporter \
  --days 7 --failed-only --limit 30 \
  --out eval/potato/artifacts/traces_latest.jsonl
```
