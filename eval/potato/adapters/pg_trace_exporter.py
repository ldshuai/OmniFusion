"""Export historical OmniFusion runs from PostgreSQL (ai_run/ai_event/ai_operation) to Potato JSONL."""

from __future__ import annotations

import argparse
import os
from collections import defaultdict
from pathlib import Path
from typing import Any

import psycopg
from dotenv import load_dotenv
from psycopg.rows import dict_row

from adapters.trace_normalizer import build_potato_trace, write_jsonl

_EXPORT_SQL = """
WITH target_runs AS (
    SELECT
        r.id AS run_id,
        r.conversation_id,
        r.state AS run_state,
        r.created_at,
        r.updated_at,
        c.agent,
        c.model,
        c.title,
        (
            SELECT m.body
            FROM ai_message m
            WHERE m.conversation_id = r.conversation_id
              AND m.role = 'user'
              AND m.created_at <= r.created_at + INTERVAL '5 seconds'
            ORDER BY m.ordinal DESC
            LIMIT 1
        ) AS user_prompt
    FROM ai_run r
    JOIN ai_conversation c ON c.id = r.conversation_id
    WHERE (%(run_id)s::uuid IS NULL OR r.id = %(run_id)s::uuid)
      AND (%(conversation_id)s::uuid IS NULL OR r.conversation_id = %(conversation_id)s::uuid)
      AND (%(days)s::int IS NULL OR r.created_at >= NOW() - (%(days)s::int || ' days')::interval)
      AND (NOT %(failed_only)s::bool OR r.state = 'failed')
    ORDER BY r.created_at DESC
    LIMIT %(limit)s
)
SELECT
    tr.run_id,
    tr.conversation_id,
    tr.run_state,
    tr.created_at,
    tr.updated_at,
    tr.agent,
    tr.model,
    tr.title,
    tr.user_prompt,
    e.seq,
    e.kind,
    e.payload
FROM target_runs tr
LEFT JOIN ai_event e ON e.run_id = tr.run_id
ORDER BY tr.created_at DESC, tr.run_id, e.seq ASC;
"""


def export_traces_from_pg(
    dsn: str,
    *,
    run_id: str | None = None,
    conversation_id: str | None = None,
    days: int | None = 7,
    failed_only: bool = False,
    limit: int = 50,
) -> list[dict[str, Any]]:
    """Query PostgreSQL in a read-only transaction and convert runs into Potato agent_trace dicts."""
    grouped: dict[str, dict[str, Any]] = {}
    events_by_run: dict[str, list[dict[str, Any]]] = defaultdict(list)

    with psycopg.connect(dsn, row_factory=dict_row) as conn:
        with conn.transaction():
            conn.execute("SET TRANSACTION READ ONLY")
            rows = conn.execute(
                _EXPORT_SQL,
                {
                    "run_id": run_id,
                    "conversation_id": conversation_id,
                    "days": days,
                    "failed_only": failed_only,
                    "limit": limit,
                },
            ).fetchall()

    for row in rows:
        rid = str(row["run_id"])
        if rid not in grouped:
            grouped[rid] = row
        if row["kind"] is not None:
            events_by_run[rid].append(
                {
                    "seq": row["seq"],
                    "kind": row["kind"],
                    "payload": row["payload"] or {},
                }
            )

    traces: list[dict[str, Any]] = []
    for rid, meta in grouped.items():
        created = meta.get("created_at")
        updated = meta.get("updated_at")
        dur = (updated - created).total_seconds() if created and updated else None
        prompt = (meta.get("user_prompt") or meta.get("title") or f"(run {rid})").strip()
        traces.append(
            build_potato_trace(
                case_id=f"pg_{rid[:12]}",
                prompt=prompt,
                events=events_by_run.get(rid, []),
                run_id=rid,
                conversation_id=str(meta.get("conversation_id") or ""),
                case_group="pg_export",
                agent_name=str(meta.get("agent") or "data-governance"),
                model_id=str(meta.get("model") or "default"),
                duration_sec=dur,
                extra_metadata={
                    "dbRunState": str(meta.get("run_state") or ""),
                    "createdAt": str(created or ""),
                },
            )
        )
    return traces


def main() -> None:
    load_dotenv(Path(__file__).resolve().parent.parent / ".env")
    parser = argparse.ArgumentParser(description="Export OmniFusion PostgreSQL AI runs to Potato JSONL.")
    parser.add_argument("--dsn", default=os.getenv("PG_DSN"), help="PostgreSQL DSN (read-only).")
    parser.add_argument("--run-id", default=None, help="Export a single ai_run UUID.")
    parser.add_argument("--conversation-id", default=None, help="Export runs of a specific conversation UUID.")
    parser.add_argument("--days", type=int, default=7, help="Lookback window in days (ignored if --all-time).")
    parser.add_argument("--all-time", action="store_true", help="Disable lookback window filter.")
    parser.add_argument("--failed-only", action="store_true", help="Only export failed runs.")
    parser.add_argument("--limit", type=int, default=50, help="Max runs to export.")
    parser.add_argument("--out", default="eval/potato/artifacts/pg_exported_traces.jsonl", help="Output JSONL path.")
    args = parser.parse_args()

    if not args.dsn:
        raise SystemExit("PG_DSN is required (pass --dsn or set PG_DSN in eval/potato/.env).")

    traces = export_traces_from_pg(
        args.dsn,
        run_id=args.run_id,
        conversation_id=args.conversation_id,
        days=None if args.all_time else args.days,
        failed_only=args.failed_only,
        limit=args.limit,
    )
    out = write_jsonl(args.out, traces)
    print(f"Exported {len(traces)} traces from PostgreSQL to {out}")


if __name__ == "__main__":
    main()
