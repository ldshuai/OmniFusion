#!/usr/bin/env python3
"""Synchronize governance MCP tool HITL policies between mcp-tools.json and deploy/deerflow/config.yaml.

Usage:
  python3 scripts/sync_hitl_tool_policy.py          # apply updates
  python3 scripts/sync_hitl_tool_policy.py --check  # verify zero drift (exit 1 on mismatch)
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
MCP_TOOLS_PATH = ROOT / "backend-core/src/main/resources/mcp/mcp-tools.json"
DEERFLOW_CONFIG_PATHS = (
    ROOT / "deploy/deerflow/config.yaml",
    ROOT / "deploy/deerflow/config.local.yaml",
)

MCP_PREFIX = "omni_platform_"

# Read-only / non-mutating debug & status tools exempt from approval alongside read/page/draft/file kinds.
EXTRA_ALLOW_TOOLS = frozenset({
    "sandbox_job_status",
    "spider_debug",
    "service_debug_api",
    "realtime_simulate",
})

# Isolated sql-analyst sandbox builtins (lead agent only mounts file:read, so these only exist in sql-analyst).
SANDBOX_ALLOW_BUILTINS = ("bash", "str_replace", "write_file")

# High-risk / irreversible / production-impacting tools that always require explicit human approval
# and never permit persistent thread-level grants.
ALWAYS_ASK_TOOLS = frozenset({
    # Destructive deletes (17)
    "datasource_delete",
    "file_delete",
    "file_delete_folder",
    "etl_delete_pipeline",
    "quality_delete_model",
    "quality_delete_rule",
    "quality_delete_plan",
    "quality_delete_alert_channel",
    "realtime_delete",
    "service_delete_resource",
    "service_delete_api",
    "service_delete_alert_rule",
    "service_delete_app",
    "portal_delete_tag",
    "portal_delete_product",
    "portal_delete_push_job",
    "spider_delete",
    # Production service / runtime high-impact controls (8)
    "service_publish_api",
    "service_offline_api",
    "service_deprecate_api",
    "service_rollback_api_version",
    "service_clear_api_cache",
    "realtime_stop",
    "ops_rerun",
    "plan_cancel",
    # Audits, bulk data mutation, spatial write-back & external push (6)
    "form_audit",
    "portal_review_subscription",
    "quality_batch_fix_errors",
    "sandbox_publish_outputs",
    "portal_push_product",
    "portal_trigger_push_job",
})

ALLOW_KINDS = frozenset({"read", "page", "draft", "file"})


def classify_tool(tool: dict) -> str:
    name = str(tool.get("name", "")).strip()
    kind = str((tool.get("meta") or {}).get("kind", "read")).strip()
    if name in ALWAYS_ASK_TOOLS:
        return "always_ask"
    if kind in ALLOW_KINDS or name in EXTRA_ALLOW_TOOLS:
        return "allow"
    return "auto"


def build_hitl_section(tools: list[dict]) -> dict:
    allow_mcp = sorted(f"{MCP_PREFIX}{t['name']}" for t in tools if classify_tool(t) == "allow")
    always_ask_mcp = sorted(f"{MCP_PREFIX}{t['name']}" for t in tools if classify_tool(t) == "always_ask")
    allow_all = [*allow_mcp, *SANDBOX_ALLOW_BUILTINS]
    overlap = set(allow_all) & set(always_ask_mcp)
    if overlap:
        raise ValueError(f"Overlapping HITL tool rules: {sorted(overlap)}")
    return {
        "enabled": True,
        "tools": [],
        "default_mode": "auto",
        "allowed_modes": ["ask", "auto"],
        "review_unknown_tools": True,
        "allow_tools": allow_all,
        "deny_tools": [],
        "always_ask_tools": always_ask_mcp,
        "reviewer_model": None,
        "reviewer_timeout_seconds": 30,
        "reviewer_max_input_bytes": 65536,
        "max_payload_bytes": 524288,
        "child_approval_timeout_seconds": 300,
        "non_interactive": "deny",
        "max_actions": 16,
    }


def main(argv: list[str] | None = None) -> int:
    import yaml

    parser = argparse.ArgumentParser(description="Sync HITL tool policies.")
    parser.add_argument("--check", action="store_true", help="Fail if mcp-tools.json or config.yaml drifted.")
    args = parser.parse_args(argv)

    tools = json.loads(MCP_TOOLS_PATH.read_text(encoding="utf-8"))
    all_names = {t["name"] for t in tools}
    missing_always = ALWAYS_ASK_TOOLS - all_names
    missing_allow = EXTRA_ALLOW_TOOLS - all_names
    if missing_always or missing_allow:
        print(f"ERROR: unknown tools in policy sets: always_ask={sorted(missing_always)} allow={sorted(missing_allow)}", file=sys.stderr)
        return 1

    counts = {"allow": 0, "always_ask": 0, "auto": 0}
    tools_changed = False
    for tool in tools:
        policy = classify_tool(tool)
        counts[policy] += 1
        meta = tool.setdefault("meta", {})
        if meta.get("approvalPolicy") != policy:
            meta["approvalPolicy"] = policy
            tools_changed = True

    expected_hitl = build_hitl_section(tools)
    cfg_updates: list[tuple[Path, dict]] = []
    for cfg_path in DEERFLOW_CONFIG_PATHS:
        if not cfg_path.is_file():
            continue
        cfg = yaml.safe_load(cfg_path.read_text(encoding="utf-8"))
        if cfg.get("hitl_approval") != expected_hitl:
            cfg["hitl_approval"] = expected_hitl
            cfg_updates.append((cfg_path, cfg))

    if args.check:
        if tools_changed or cfg_updates:
            names = [p.name for p, _ in cfg_updates]
            print(f"DRIFT DETECTED: mcp-tools.json changed={tools_changed}, configs={names}", file=sys.stderr)
            return 1
        print(f"OK: {len(tools)} tools in sync ({counts})")
        return 0

    if tools_changed:
        MCP_TOOLS_PATH.write_text(json.dumps(tools, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    for cfg_path, cfg in cfg_updates:
        cfg_path.write_text(
            yaml.safe_dump(cfg, allow_unicode=True, sort_keys=False, width=120),
            encoding="utf-8",
        )
    print(f"Synced {len(tools)} tools: {counts} (tools_changed={tools_changed}, configs_updated={[p.name for p, _ in cfg_updates]})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
