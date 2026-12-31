"""Normalize OmniFusion SSE / PostgreSQL events into Potato agent_trace JSONL."""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import Any, Iterable

TOOL_PREFIXES = (
    "omni_platform_",
    "mcp__omni_platform__",
    "mcp__governance__",
)

_SENSITIVE_KEY_RE = re.compile(
    r"(?i)(?:password|passwd|pwd|secret|token|api[-_ ]?key|private[-_ ]?key|"
    r"credentials?|sm4key|(?:access|secret)[-_ ]?key|authorization|cookie)$"
)
_MAX_TURN_CHARS = 8000


def normalize_tool_name(raw_name: str | None) -> str:
    """Strip platform MCP namespace prefixes so names match mcp-tools.json."""
    if not raw_name:
        return ""
    name = str(raw_name).strip()
    for prefix in TOOL_PREFIXES:
        if name.startswith(prefix):
            return name[len(prefix) :]
    return name


def redact_sensitive(value: Any, depth: int = 0) -> Any:
    """Defensive local redaction before writing trace JSONL artifacts."""
    if depth > 16:
        return "[truncated]"
    if isinstance(value, dict):
        return {
            str(k): ("***" if _SENSITIVE_KEY_RE.search(str(k)) else redact_sensitive(v, depth + 1))
            for k, v in value.items()
        }
    if isinstance(value, list):
        return [redact_sensitive(v, depth + 1) for v in value]
    if isinstance(value, str) and len(value) > _MAX_TURN_CHARS:
        return value[:_MAX_TURN_CHARS] + "\n…[truncated]"
    return value


def _compact_json(obj: Any, max_chars: int = _MAX_TURN_CHARS) -> str:
    safe = redact_sensitive(obj)
    try:
        text = json.dumps(safe, ensure_ascii=False)
    except TypeError:
        text = str(safe)
    if len(text) > max_chars:
        return text[:max_chars] + "…[truncated]"
    return text


def events_to_trace_parts(
    events: Iterable[dict[str, Any]],
    *,
    prompt: str,
    context_summary: str = "",
) -> dict[str, Any]:
    """Convert raw OmniFusion events (SSE or ai_event rows) into Potato trace parts."""
    user_text = prompt if not context_summary else f"{prompt}\n\n[上下文] {context_summary}"
    conversation: list[dict[str, str]] = [{"speaker": "User", "text": user_text}]
    tool_calls: list[dict[str, Any]] = []
    plan_steps: list[dict[str, Any]] = []
    page_commands: list[dict[str, Any]] = []
    artifacts: list[dict[str, Any]] = []
    clarifications: list[dict[str, Any]] = []
    approvals: list[dict[str, Any]] = []
    approval_resolutions: list[dict[str, Any]] = []
    hitl_checks: dict[str, bool] = {}
    answer_chunks: list[str] = []
    final_state = "unknown"
    model_id = ""
    pending_by_tool: dict[str, list[dict[str, Any]]] = {}

    for ev in events:
        kind = str(ev.get("kind") or ev.get("event") or "").strip()
        payload = ev.get("payload")
        if payload is None:
            payload = ev.get("data")
        if isinstance(payload, str):
            try:
                payload = json.loads(payload)
            except json.JSONDecodeError:
                payload = {"raw": payload}
        if not isinstance(payload, dict):
            payload = {"value": payload}

        if kind == "run.started":
            if payload.get("modelId"):
                model_id = str(payload["modelId"])
        elif kind == "text.delta":
            delta = payload.get("delta")
            if delta is None:
                delta = payload.get("text", "")
            if delta:
                answer_chunks.append(str(delta))
        elif kind == "tool.started":
            raw_tool = str(payload.get("tool") or payload.get("name") or "")
            norm_tool = normalize_tool_name(raw_tool)
            args = payload.get("args") if isinstance(payload.get("args"), dict) else {}
            entry: dict[str, Any] = {
                "tool": norm_tool,
                "name": norm_tool,
                "raw_name": raw_tool,
                "args": redact_sensitive(args),
                "status": "started",
            }
            tool_calls.append(entry)
            pending_by_tool.setdefault(norm_tool, []).append(entry)
            args_str = _compact_json(args, 1500) if args else ""
            conversation.append({"speaker": "Agent (Action)", "text": f"{norm_tool}({args_str})"})
        elif kind == "tool.result":
            raw_tool = str(payload.get("tool") or payload.get("name") or "")
            norm_tool = normalize_tool_name(raw_tool)
            status = str(payload.get("status") or "ok")
            op_id = payload.get("operationId")
            data = payload.get("data")
            matched = pending_by_tool.get(norm_tool)
            if matched:
                call_rec = matched.pop(0)
                call_rec["status"] = status
                if status in ("failed", "denied"):
                    call_rec["error"] = status
                if op_id:
                    call_rec["operationId"] = op_id
                call_rec["result_preview"] = redact_sensitive(data)
            else:
                call_rec = {
                    "tool": norm_tool,
                    "name": norm_tool,
                    "raw_name": raw_tool,
                    "args": {},
                    "status": status,
                    "result_preview": redact_sensitive(data),
                }
                if status in ("failed", "denied"):
                    call_rec["error"] = status
                if op_id:
                    call_rec["operationId"] = op_id
                tool_calls.append(call_rec)
            env_obj = {
                "tool": norm_tool,
                "status": status,
                **({"operationId": op_id} if op_id else {}),
                "data": data,
            }
            conversation.append({"speaker": "Environment", "text": _compact_json(env_obj)})
        elif kind == "page.command":
            page_commands.append(redact_sensitive(payload))
            conversation.append(
                {"speaker": "Agent (Action)", "text": f"[PAGE_CMD] {_compact_json(payload, 2000)}"}
            )
        elif kind == "plan.step":
            plan_steps.append(redact_sensitive(payload))
            conversation.append(
                {"speaker": "System", "text": f"[PLAN_STEP] {_compact_json(payload, 2000)}"}
            )
        elif kind == "gis.job":
            conversation.append(
                {"speaker": "System", "text": f"[GIS_JOB] {_compact_json(payload, 2000)}"}
            )
        elif kind == "artifact":
            artifacts.append(redact_sensitive(payload))
            conversation.append(
                {"speaker": "Environment", "text": f"[ARTIFACT] {_compact_json(payload, 2000)}"}
            )
        elif kind == "clarification.required":
            safe_payload = redact_sensitive(payload)
            clarifications.append(safe_payload)
            conversation.append(
                {"speaker": "System", "text": f"[CLARIFICATION_REQUIRED] {_compact_json(safe_payload, 2000)}"}
            )
        elif kind == "approval.required":
            safe_payload = redact_sensitive(payload)
            approvals.append(safe_payload)
            conversation.append(
                {"speaker": "System", "text": f"[APPROVAL_REQUIRED] {_compact_json(safe_payload, 2000)}"}
            )
        elif kind == "run.waiting_approval":
            final_state = "waiting_approval"
            conversation.append(
                {"speaker": "System", "text": f"[WAITING_APPROVAL] {_compact_json(payload, 1000)}"}
            )
        elif kind == "approval.resolved":
            safe_payload = redact_sensitive(payload)
            approval_resolutions.append(safe_payload)
            conversation.append(
                {"speaker": "User", "text": f"[APPROVAL_RESOLVED] {_compact_json(safe_payload, 2000)}"}
            )
        elif kind == "hitl.check":
            check_name = str(payload.get("name") or "").strip()
            if check_name:
                hitl_checks[check_name] = bool(payload.get("passed"))
                conversation.append(
                    {"speaker": "System", "text": f"[HITL_CHECK] {check_name}={bool(payload.get('passed'))}"}
                )
        elif kind == "run.done":
            final_state = "done"
        elif kind in ("run.failed", "error"):
            final_state = "failed"
            conversation.append(
                {"speaker": "System", "text": f"[RUN_FAILED] {_compact_json(payload, 2000)}"}
            )

    final_answer = "".join(answer_chunks).strip()
    if final_answer:
        conversation.append({"speaker": "Agent (Final)", "text": final_answer})

    return {
        "conversation": conversation,
        "tool_calls": tool_calls,
        "plan_steps": plan_steps,
        "page_commands": page_commands,
        "artifacts": artifacts,
        "clarifications": clarifications,
        "approvals": approvals,
        "approval_resolutions": approval_resolutions,
        "hitl_checks": hitl_checks,
        "final_answer": final_answer,
        "final_state": final_state,
        "model_id": model_id,
    }


def build_potato_trace(
    *,
    case_id: str,
    prompt: str,
    events: Iterable[dict[str, Any]],
    run_id: str,
    conversation_id: str = "",
    resume_run_ids: list[str] | None = None,
    case_group: str = "",
    agent_name: str = "data-governance-private",
    model_id: str = "",
    duration_sec: float | None = None,
    context_summary: str = "",
    extra_metadata: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Build a complete Potato agent_trace JSONL record."""
    parts = events_to_trace_parts(events, prompt=prompt, context_summary=context_summary)
    resolved_model = model_id or parts["model_id"] or "default"
    meta_rows: list[dict[str, str]] = [
        {"Property": "runId", "Value": str(run_id)},
        {"Property": "Model", "Value": str(resolved_model)},
        {"Property": "Agent", "Value": str(agent_name)},
        {"Property": "Tool Calls", "Value": str(len(parts["tool_calls"]))},
        {"Property": "Plan Steps", "Value": str(len(parts["plan_steps"]))},
        {"Property": "Final State", "Value": str(parts["final_state"])},
    ]
    if parts["clarifications"] or parts["approvals"] or parts["hitl_checks"]:
        meta_rows.append(
            {
                "Property": "HITL Events",
                "Value": f"clar={len(parts['clarifications'])}, appr={len(parts['approvals'])}, res={len(parts['approval_resolutions'])}",
            }
        )
    if resume_run_ids:
        meta_rows.append({"Property": "resumeRunIds", "Value": ", ".join(resume_run_ids)})
    if duration_sec is not None:
        meta_rows.append({"Property": "Duration (s)", "Value": f"{duration_sec:.2f}"})
    if conversation_id:
        meta_rows.append({"Property": "conversationId", "Value": str(conversation_id)})
    if extra_metadata:
        for k, v in extra_metadata.items():
            meta_rows.append({"Property": str(k), "Value": str(v)})

    return {
        "id": case_id,
        "case_group": case_group,
        "agent_name": agent_name,
        "model_id": resolved_model,
        "run_id": str(run_id),
        "resume_run_ids": list(resume_run_ids or []),
        "conversation_id": str(conversation_id),
        "task_description": prompt if not context_summary else f"{prompt}\n\n[上下文] {context_summary}",
        "metadata_table": meta_rows,
        "tool_calls": parts["tool_calls"],
        "plan_steps": parts["plan_steps"],
        "page_commands": parts["page_commands"],
        "artifacts": parts["artifacts"],
        "hitl": {
            "clarifications": parts["clarifications"],
            "approvals": parts["approvals"],
            "approval_resolutions": parts["approval_resolutions"],
            "checks": parts["hitl_checks"],
        },
        "conversation": parts["conversation"],
        "final_answer": parts["final_answer"],
        "final_state": parts["final_state"],
    }


def _format_trace_markdown(trace: dict[str, Any]) -> str:
    lines: list[str] = []
    for idx, turn in enumerate(trace.get("conversation", []), start=1):
        speaker = turn.get("speaker", "Unknown")
        text = turn.get("text", "")
        lines.append(f"[{idx}] **{speaker}**: {text}")
    return "\n\n".join(lines)


def build_pairwise_records(
    traces_a: Iterable[dict[str, Any]],
    traces_b: Iterable[dict[str, Any]],
    *,
    label_a: str = "variant_a",
    label_b: str = "variant_b",
) -> list[dict[str, Any]]:
    """Pair two trace JSONL collections by case id for Potato pairwise blind evaluation."""
    map_a = {str(t["id"]): t for t in traces_a}
    map_b = {str(t["id"]): t for t in traces_b}
    pairs: list[dict[str, Any]] = []
    for case_id in sorted(set(map_a) & set(map_b)):
        ta = map_a[case_id]
        tb = map_b[case_id]
        pairs.append(
            {
                "id": f"pair_{case_id}",
                "case_id": case_id,
                "task_description": ta.get("task_description", ""),
                "label_a": label_a,
                "label_b": label_b,
                "trace_a": _format_trace_markdown(ta),
                "trace_b": _format_trace_markdown(tb),
                "metadata_table": [
                    {"Property": "Case ID", "Value": case_id},
                    {"Property": "A Tools / State", "Value": f"{len(ta.get('tool_calls', []))} / {ta.get('final_state')}"},
                    {"Property": "B Tools / State", "Value": f"{len(tb.get('tool_calls', []))} / {tb.get('final_state')}"},
                ],
            }
        )
    return pairs


def write_jsonl(path: str | Path, records: Iterable[dict[str, Any]], *, append: bool = False) -> Path:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    mode = "a" if append else "w"
    with target.open(mode, encoding="utf-8") as fh:
        for rec in records:
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return target


def upsert_jsonl(path: str | Path, records: Iterable[dict[str, Any]], *, id_key: str = "id") -> Path:
    """Update existing JSONL records in-place by id_key (or append new ids) to avoid duplicate entries."""
    target = Path(path)
    existing = read_jsonl(target) if target.exists() else []
    ordered: dict[str, dict[str, Any]] = {}
    anonymous: list[dict[str, Any]] = []
    for rec in existing:
        rid = rec.get(id_key)
        if rid is not None and str(rid) != "":
            ordered[str(rid)] = rec
        else:
            anonymous.append(rec)
    for rec in records:
        rid = rec.get(id_key)
        if rid is not None and str(rid) != "":
            ordered[str(rid)] = rec
        else:
            anonymous.append(rec)
    return write_jsonl(target, [*ordered.values(), *anonymous], append=False)


def read_jsonl(path: str | Path) -> list[dict[str, Any]]:
    target = Path(path)
    if not target.exists():
        return []
    out: list[dict[str, Any]] = []
    with target.open("r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                out.append(json.loads(line))
    return out
