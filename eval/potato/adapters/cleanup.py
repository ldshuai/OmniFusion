"""Cleanup registry for temporary evaluation resources (eval_tmp_*)."""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from typing import Any

import requests

logger = logging.getLogger(__name__)


@dataclass
class CleanupRegistry:
    """Tracks temporary objects created during Potato evaluation and deletes them on teardown."""

    base_url: str
    headers: dict[str, str]
    conversation_ids: list[str] = field(default_factory=list)
    project_ids: list[str] = field(default_factory=list)
    etl_pipeline_ids: list[Any] = field(default_factory=list)
    quality_plan_ids: list[Any] = field(default_factory=list)
    quality_rule_ids: list[Any] = field(default_factory=list)
    quality_model_ids: list[Any] = field(default_factory=list)
    form_template_ids: list[Any] = field(default_factory=list)
    datasource_ids: list[Any] = field(default_factory=list)

    def _delete(self, path: str, timeout: int = 15) -> bool:
        url = f"{self.base_url.rstrip('/')}/{path.lstrip('/')}"
        try:
            resp = requests.delete(url, headers=self.headers, timeout=timeout)
            if resp.status_code in (200, 202, 204, 404):
                return True
            logger.warning("Cleanup DELETE %s returned %s: %s", url, resp.status_code, resp.text[:200])
            return False
        except Exception as exc:  # pragma: no cover - best-effort teardown
            logger.warning("Cleanup DELETE %s failed: %s", url, exc)
            return False

    def collect_from_trace(self, trace: dict[str, Any], *, eval_prefix: str = "eval_tmp_") -> None:
        """Inspect tool results for newly created eval_tmp_* resources and schedule cleanup."""
        for call in trace.get("tool_calls", []):
            name = call.get("name", "")
            if call.get("status") not in ("ok", "accepted"):
                continue
            data = call.get("result_preview")
            if not isinstance(data, dict):
                continue
            obj_id = data.get("id")
            obj_name = str(data.get("name") or data.get("title") or "")
            if obj_id is None:
                continue
            # Only auto-delete resources created with the eval prefix or without a name when clearly newly created
            if obj_name and not obj_name.startswith(eval_prefix):
                continue
            if name == "etl_create_pipeline" and obj_id not in self.etl_pipeline_ids:
                self.etl_pipeline_ids.append(obj_id)
            elif name == "quality_create_plan" and obj_id not in self.quality_plan_ids:
                self.quality_plan_ids.append(obj_id)
            elif name == "quality_create_rule" and obj_id not in self.quality_rule_ids:
                self.quality_rule_ids.append(obj_id)
            elif name == "quality_create_model" and obj_id not in self.quality_model_ids:
                self.quality_model_ids.append(obj_id)
            elif name in ("form_create_template", "form_from_datasource") and obj_id not in self.form_template_ids:
                self.form_template_ids.append(obj_id)
            elif name == "datasource_create" and obj_id not in self.datasource_ids:
                self.datasource_ids.append(obj_id)

    def _cancel_active_run_if_any(self, conv_id: str) -> None:
        base = self.base_url.rstrip("/")
        try:
            resp = requests.get(
                f"{base}/ai/v2/conversations/{conv_id}/messages",
                params={"limit": 5},
                headers=self.headers,
                timeout=10,
            )
            if resp.status_code != 200:
                return
            data = (resp.json() or {}).get("data") or {}
            active = data.get("activeRun")
            if isinstance(active, dict) and active.get("runId"):
                requests.post(
                    f"{base}/ai/v2/runs/{active['runId']}/cancel",
                    json={"reason": "potato_eval_cleanup"},
                    headers=self.headers,
                    timeout=20,
                )
        except Exception as exc:  # pragma: no cover - best-effort teardown
            logger.warning("Cleanup cancel active run for conv %s failed: %s", conv_id, exc)

    def cleanup_all(self) -> dict[str, int]:
        """Delete all registered temporary resources in dependency-safe order."""
        stats = {"deleted": 0, "failed": 0}
        plan: list[tuple[str, list[Any]]] = [
            ("quality/plans/{id}", self.quality_plan_ids),
            ("quality/rules/{id}", self.quality_rule_ids),
            ("quality/models/{id}", self.quality_model_ids),
            ("etl/pipelines/{id}", self.etl_pipeline_ids),
            ("form/templates/{id}", self.form_template_ids),
            ("datasources/{id}", self.datasource_ids),
            ("ai/v2/conversations/{id}", self.conversation_ids),
            ("ai/v2/projects/{id}", self.project_ids),
        ]
        for tmpl, ids in plan:
            while ids:
                rid = ids.pop()
                if tmpl == "ai/v2/conversations/{id}":
                    self._cancel_active_run_if_any(str(rid))
                ok = self._delete(tmpl.format(id=rid))
                stats["deleted" if ok else "failed"] += 1
        return stats
