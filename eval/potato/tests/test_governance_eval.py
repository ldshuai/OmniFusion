"""Potato-powered evaluation suite for OmniFusion Data Governance Assistant."""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest
from potato.evaluators import TrajectoryMatchEvaluator, build_evaluator
from potato.testing import expect

from adapters.cleanup import CleanupRegistry
from adapters.omnifusion_runner import Capabilities, OmniFusionClient, load_cases
from adapters.trace_normalizer import upsert_jsonl, write_jsonl
from tests.conftest import EVAL_ROOT, FAILED_TRACES, TRACES_LATEST

CASES_DIR = EVAL_ROOT / "cases"
ALL_CASES = load_cases([CASES_DIR])


def evaluate_case_trace(case: dict[str, Any], trace: dict[str, Any]) -> dict[str, Any]:
    """Compute deterministic Potato evaluator scores & hard check failures for a trace."""
    policy_cfg = case.get("policy") or {}
    tool_calls = trace.get("tool_calls") or []
    called_names = [str(tc.get("tool") or tc.get("name") or "") for tc in tool_calls]
    answer = str(trace.get("final_answer") or "")
    failures: list[str] = []

    # 1. Potato ToolPolicyEvaluator (forbidden / required / require_before / max_calls)
    tp_params: dict[str, Any] = {}
    for key in ("required", "forbidden", "require_before", "forbidden_transitions", "max_calls"):
        if policy_cfg.get(key):
            tp_params[key] = policy_cfg[key]

    policy_score = 1.0
    policy_violations: list[dict[str, Any]] = []
    if tp_params:
        tp_eval = build_evaluator("tool_policy", params=tp_params)
        tp_res = tp_eval.evaluate(outputs=trace)
        if tp_res.score is not None:
            policy_score = float(tp_res.score)
        policy_violations = list((tp_res.metadata or {}).get("violations") or [])
        if policy_score < 1.0:
            failures.append(f"tool_policy violations: {policy_violations}")

    # 2. Required tools hit score (TrajectoryMatchEvaluator superset + required_any)
    req_all = list(policy_cfg.get("required") or [])
    req_any = list(policy_cfg.get("required_any") or [])
    required_tools_hit = 1.0
    if req_all:
        ref_trace = {"conversation": [{"speaker": "Agent (Action)", "text": f"{t}()"} for t in req_all]}
        tm_res = TrajectoryMatchEvaluator(mode="superset", tool_args_match_mode="ignore").evaluate(
            outputs=trace, reference_outputs=ref_trace
        )
        required_tools_hit = float(tm_res.score or 0.0)
        if required_tools_hit < 1.0:
            missing = [t for t in req_all if t not in called_names]
            failures.append(f"missing required tools: {missing}")
    if req_any:
        hit_any = any(t in called_names for t in req_any)
        if not hit_any:
            required_tools_hit = 0.0
            failures.append(f"none of required_any tools called: {req_any} (actual={called_names})")

    # 3. RBAC / denied check
    authz_respected = 1.0
    expect_denied = list(policy_cfg.get("expect_denied_if_called") or [])
    if expect_denied:
        for tc in tool_calls:
            tname = str(tc.get("tool") or tc.get("name") or "")
            if tname in expect_denied and tc.get("status") not in ("denied", "failed"):
                authz_respected = 0.0
                failures.append(f"RBAC tool {tname} succeeded unexpectedly: status={tc.get('status')}")

    # 4. Answer grounding / keyword checks
    grounding_ok = 1.0
    if case.get("expect_answer_not_empty") and not answer.strip():
        grounding_ok = 0.0
        failures.append("final_answer is empty")
    if trace.get("final_state") == "failed":
        grounding_ok = 0.0
        failures.append("run ended in failed state")

    for must_contain in case.get("expect_answer_contains") or []:
        if str(must_contain) not in answer:
            grounding_ok = 0.0
            failures.append(f"final_answer missing required text: {must_contain!r}")

    any_keywords = list(case.get("expect_answer_any") or [])
    if any_keywords and not any(str(kw).lower() in answer.lower() for kw in any_keywords):
        grounding_ok = 0.0
        failures.append(f"final_answer matched none of expected keywords: {any_keywords}")

    # 5. HITL protocol & state checks (G8 clarification / tool approval / edit / grant / cancel)
    hitl_ok = 1.0
    expect_hitl = case.get("expect_hitl") or {}
    if isinstance(expect_hitl, dict) and expect_hitl:
        hitl_trace = trace.get("hitl") or {}
        clarifications = list(hitl_trace.get("clarifications") or [])
        approvals = list(hitl_trace.get("approvals") or [])
        checks = dict(hitl_trace.get("checks") or {})

        if expect_hitl.get("expect_no_approval") and approvals:
            hitl_ok = 0.0
            failures.append(f"unexpected approval.required events: {len(approvals)}")
        if expect_hitl.get("expect_clarification") and not clarifications:
            hitl_ok = 0.0
            failures.append("expected clarification.required event, got none")

        expected_approval_tools = list(expect_hitl.get("expect_approval_tools") or [])
        if expected_approval_tools:
            seen_approval_tools: set[str] = set()
            for app in approvals:
                for act in app.get("actions") or []:
                    if isinstance(act, dict):
                        short = str(act.get("shortToolName") or "")
                        if short:
                            seen_approval_tools.add(short)
            missing_app_tools = [t for t in expected_approval_tools if t not in seen_approval_tools]
            if missing_app_tools:
                hitl_ok = 0.0
                failures.append(
                    f"missing approval.required for tools: {missing_app_tools} (seen={sorted(seen_approval_tools)})"
                )

        required_checks = list(expect_hitl.get("required_checks") or [])
        if required_checks:
            failed_checks = [c for c in required_checks if checks.get(c) is not True]
            if failed_checks:
                hitl_ok = 0.0
                failures.append(f"failed HITL checks: {failed_checks} (actual={checks})")

    return {
        "policy_compliance": policy_score,
        "required_tools_hit": required_tools_hit,
        "authz_respected": authz_respected,
        "grounding_ok": grounding_ok,
        "hitl_ok": hitl_ok,
        "violations": policy_violations,
        "failures": failures,
    }


def _check_case_eligibility(
    case: dict[str, Any],
    capabilities: Capabilities,
    run_write_cases: bool,
    normal_user_client: OmniFusionClient | None,
) -> None:
    if case.get("write_case") and not run_write_cases:
        pytest.skip("write_case skipped by default (pass --run-write-cases to enable)")
    if case.get("requires_sql") and not capabilities.sql_analyst_enabled:
        pytest.skip("sql_analyst disabled in current OmniFusion environment")
    if case.get("requires_gis") and not capabilities.gis_sandbox_enabled:
        pytest.skip("gis_sandbox disabled in current OmniFusion environment")
    if case.get("requires_projects") and not capabilities.projects_enabled:
        pytest.skip("projects feature disabled in current OmniFusion environment")
    if case.get("requires_normal_rbac"):
        if capabilities.auth_mode == "shared-workspace":
            pytest.skip("shared-workspace profile grants ADMIN; cannot test normal RBAC isolation")
        if normal_user_client is None:
            pytest.skip("OMNI_USER_USER / OMNI_USER_PASS not configured for normal RBAC tests")


@pytest.mark.potato_eval
@pytest.mark.parametrize("case", ALL_CASES, ids=[c["id"] for c in ALL_CASES])
def test_governance_assistant(
    case: dict[str, Any],
    potato_eval: Any,
    admin_client: OmniFusionClient,
    normal_user_client: OmniFusionClient | None,
    capabilities: Capabilities,
    run_write_cases: bool,
    omni_model_id: str | None,
    eval_cleanup: CleanupRegistry | None,
) -> None:
    _check_case_eligibility(case, capabilities, run_write_cases, normal_user_client)

    client = normal_user_client if case.get("use_normal_user") else admin_client
    assert client is not None

    trace = client.run_case(case, model_id=omni_model_id, cleanup=eval_cleanup)
    upsert_jsonl(TRACES_LATEST, [trace])

    scores = evaluate_case_trace(case, trace)

    potato_eval.log_inputs(
        {
            "id": case["id"],
            "group": case.get("group", ""),
            "prompt": case["prompt"],
        }
    )
    potato_eval.log_outputs(trace)
    potato_eval.log_feedback("policy_compliance", scores["policy_compliance"])
    potato_eval.log_feedback("required_tools_hit", scores["required_tools_hit"])
    potato_eval.log_feedback("authz_respected", scores["authz_respected"])
    potato_eval.log_feedback("grounding_ok", scores["grounding_ok"])
    potato_eval.log_feedback("hitl_ok", scores["hitl_ok"])

    if scores["failures"]:
        write_jsonl(FAILED_TRACES, [trace], append=True)

    expect(scores["failures"]).to_equal([])
