"""OmniFusion AI v2 end-to-end runner & SSE/GIS/Follow-up trace recorder for Potato."""

from __future__ import annotations

import argparse
import io
import json
import os
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import requests
import yaml
from dotenv import load_dotenv

from adapters.cleanup import CleanupRegistry
from adapters.trace_normalizer import (
    build_pairwise_records,
    build_potato_trace,
    normalize_tool_name,
    read_jsonl,
    write_jsonl,
)

RESERVED_MSG_PREFIXES = ("gis-completed:", "plan-cont-")


@dataclass
class Capabilities:
    base_url: str
    auth_mode: str  # "normal" | "shared-workspace"
    username: str
    is_admin: bool
    available_tools: set[str] = field(default_factory=set)
    default_model: str = ""
    models: list[str] = field(default_factory=list)
    projects_enabled: bool = False
    panel_capabilities: dict[str, Any] = field(default_factory=dict)

    @property
    def sql_analyst_enabled(self) -> bool:
        return "sql_query_readonly" in self.available_tools

    @property
    def gis_sandbox_enabled(self) -> bool:
        return "sandbox_execute" in self.available_tools

    @property
    def durable_followup_enabled(self) -> bool:
        return bool(
            self.panel_capabilities.get("followUpEnabled")
            or self.panel_capabilities.get("durableFollowUp")
            or self.panel_capabilities.get("durable")
        )


class OmniFusionClient:
    """HTTP + SSE client for OmniFusion Data Governance Assistant (/api/ai/v2/*)."""

    def __init__(
        self,
        base_url: str,
        *,
        username: str | None = None,
        password: str | None = None,
        token: str | None = None,
        timeout_sec: int = 180,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.timeout_sec = timeout_sec
        self.session = requests.Session()
        self.token: str | None = token
        self.me: dict[str, Any] = {}
        self.auth_mode: str = "unknown"

        if not self.token:
            self._authenticate(username, password)
        else:
            self.me = self.get_me()
            self.auth_mode = "shared-workspace" if self.me.get("username") == "shared-workspace" else "normal"

    @property
    def headers(self) -> dict[str, str]:
        hdrs = {"Accept": "application/json"}
        if self.token:
            hdrs["Authorization"] = f"Bearer {self.token}"
        return hdrs

    def _url(self, path: str) -> str:
        return f"{self.base_url}/{path.lstrip('/')}"

    def _unwrap(self, resp: requests.Response, *, allow_status: tuple[int, ...] = (200, 201, 202)) -> Any:
        if resp.status_code not in allow_status:
            raise RuntimeError(f"HTTP {resp.status_code} {resp.request.method} {resp.url}: {resp.text[:400]}")
        body = resp.json()
        if isinstance(body, dict) and "code" in body:
            if body["code"] != 0:
                raise RuntimeError(f"API error code={body['code']}: {body.get('message')} ({resp.url})")
            return body.get("data")
        return body

    def get_me(self) -> dict[str, Any]:
        resp = self.session.get(self._url("auth/me"), headers=self.headers, timeout=15)
        if resp.status_code == 200:
            body = resp.json()
            if isinstance(body, dict) and body.get("code") == 0 and isinstance(body.get("data"), dict):
                return body["data"]
        return {}

    def _authenticate(self, username: str | None, password: str | None) -> None:
        # 1. If credentials are provided, try standard /auth/login first
        if username and password:
            resp = self.session.post(
                self._url("auth/login"),
                json={"username": username, "password": password},
                timeout=15,
            )
            if resp.status_code == 200:
                body = resp.json()
                if body.get("code") == 0 and isinstance(body.get("data"), dict):
                    data = body["data"]
                    self.token = data.get("token") or data.get("accessToken")
                    self.me = self.get_me() or data.get("user", {})
                    self.auth_mode = (
                        "shared-workspace" if self.me.get("username") == "shared-workspace" else "normal"
                    )
                    return

        # 2. Fallback: probe shared-workspace mode via /auth/me
        me = self.get_me()
        if me:
            self.me = me
            self.auth_mode = "shared-workspace" if me.get("username") == "shared-workspace" else "normal"
            return

        raise RuntimeError(
            f"Unable to authenticate against {self.base_url}. "
            "Set OMNI_ADMIN_USER/OMNI_ADMIN_PASS for normal mode or ensure shared-workspace is active."
        )

    def probe_capabilities(self) -> Capabilities:
        tools_raw = self._unwrap(self.session.get(self._url("ai/v2/tools"), headers=self.headers, timeout=15)) or []
        tools: set[str] = set()
        for item in tools_raw:
            name = item.get("name") if isinstance(item, dict) else str(item)
            if name:
                tools.add(normalize_tool_name(name))

        models_data = self._unwrap(self.session.get(self._url("ai/v2/models"), headers=self.headers, timeout=15)) or {}
        model_items = models_data.get("items", []) if isinstance(models_data, dict) else []
        models = [str(m.get("modelId")) for m in model_items if isinstance(m, dict) and m.get("modelId")]
        default_model = next(
            (str(m["modelId"]) for m in model_items if isinstance(m, dict) and m.get("isDefault")),
            models[0] if models else "",
        )

        projects_enabled = False
        try:
            proj_resp = self.session.get(self._url("ai/v2/projects/config"), headers=self.headers, timeout=10)
            projects_enabled = proj_resp.status_code == 200 and proj_resp.json().get("code") == 0
        except Exception:
            projects_enabled = False

        panel_caps: dict[str, Any] = {}
        try:
            cap_resp = self.session.get(self._url("ai/v2/panel-capabilities"), headers=self.headers, timeout=10)
            if cap_resp.status_code == 200:
                body = cap_resp.json()
                if isinstance(body, dict) and body.get("code") == 0 and isinstance(body.get("data"), dict):
                    panel_caps = body["data"]
        except Exception:
            panel_caps = {}

        return Capabilities(
            base_url=self.base_url,
            auth_mode=self.auth_mode,
            username=str(self.me.get("username") or ""),
            is_admin=bool(self.me.get("admin")),
            available_tools=tools,
            default_model=default_model,
            models=models,
            projects_enabled=projects_enabled,
            panel_capabilities=panel_caps,
        )

    def create_conversation(self, title: str, *, model_id: str | None = None, project_id: str | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"title": title}
        if model_id:
            body["modelId"] = model_id
        if project_id:
            body["projectId"] = project_id
        return self._unwrap(
            self.session.post(self._url("ai/v2/conversations"), json=body, headers=self.headers, timeout=15)
        )

    def get_messages(self, conversation_id: str, limit: int = 50) -> dict[str, Any]:
        return self._unwrap(
            self.session.get(
                self._url(f"ai/v2/conversations/{conversation_id}/messages"),
                params={"limit": limit},
                headers=self.headers,
                timeout=15,
            )
        )

    def move_conversation_to_project(self, conversation_id: str, project_id: str | None) -> dict[str, Any]:
        return self._unwrap(
            self.session.patch(
                self._url(f"ai/v2/conversations/{conversation_id}/project"),
                json={"projectId": project_id},
                headers=self.headers,
                timeout=15,
            )
        )

    def branch_conversation(self, conversation_id: str, message_id: str) -> dict[str, Any]:
        return self._unwrap(
            self.session.post(
                self._url(f"ai/v2/conversations/{conversation_id}/branches/{message_id}"),
                json={},
                headers=self.headers,
                timeout=15,
            )
        )

    def create_project(self, name: str, instructions: str = "") -> dict[str, Any]:
        return self._unwrap(
            self.session.post(
                self._url("ai/v2/projects"),
                json={"name": name, "instructions": instructions},
                headers=self.headers,
                timeout=15,
            )
        )

    def upload_project_document(
        self, project_id: str, filename: str, content: bytes, content_type: str = "text/plain"
    ) -> dict[str, Any]:
        files = {"file": (filename, io.BytesIO(content), content_type)}
        hdrs = {k: v for k, v in self.headers.items() if k.lower() != "content-type"}
        return self._unwrap(
            self.session.post(
                self._url(f"ai/v2/projects/{project_id}/documents"),
                files=files,
                headers=hdrs,
                timeout=30,
            )
        )

    def attach_project_document(self, project_id: str, document_id: str, conversation_id: str) -> dict[str, Any]:
        return self._unwrap(
            self.session.post(
                self._url(f"ai/v2/projects/{project_id}/documents/{document_id}/attach"),
                json={"conversationId": conversation_id},
                headers=self.headers,
                timeout=15,
            )
        )

    def upload_attachment(
        self, filename: str, content: bytes, *, conversation_id: str | None = None, content_type: str = "text/csv"
    ) -> dict[str, Any]:
        files = {"file": (filename, io.BytesIO(content), content_type)}
        params = {"conversationId": conversation_id} if conversation_id else None
        hdrs = {k: v for k, v in self.headers.items() if k.lower() != "content-type"}
        return self._unwrap(
            self.session.post(
                self._url("ai/v2/files"),
                files=files,
                params=params,
                headers=hdrs,
                timeout=30,
            )
        )

    def start_run(
        self,
        conversation_id: str,
        prompt: str,
        *,
        client_message_id: str | None = None,
        page: dict[str, Any] | None = None,
        without_memory: bool = True,
        file_refs: list[str] | None = None,
        resource_refs: list[dict[str, Any]] | None = None,
        model_id: str | None = None,
        regenerate: bool = False,
        extra_body: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        msg_id = client_message_id or f"eval-{uuid.uuid4().hex[:16]}"
        if msg_id.startswith(RESERVED_MSG_PREFIXES):
            raise ValueError(f"clientMessageId must not use reserved prefix: {msg_id}")
        page_obj = dict(page or {})
        if without_memory and "withoutMemory" not in page_obj:
            page_obj["withoutMemory"] = True
        body: dict[str, Any] = {
            "clientMessageId": msg_id,
            "text": prompt,
            "page": page_obj,
            "fileRefs": list(file_refs or []),
            "resourceRefs": list(resource_refs or []),
        }
        if model_id:
            body["modelId"] = model_id
        if regenerate:
            body["regenerate"] = True
        if extra_body:
            body.update(extra_body)
        return self._unwrap(
            self.session.post(
                self._url(f"ai/v2/conversations/{conversation_id}/runs"),
                json=body,
                headers=self.headers,
                timeout=30,
            )
        )

    def wait_queued_submission(self, conversation_id: str, client_message_id: str, timeout_sec: int = 120) -> str:
        """Wait until a FollowUpService queued entry gets dispatched to a concrete runId."""
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            data = self._unwrap(
                self.session.get(
                    self._url(f"ai/v2/conversations/{conversation_id}/submissions"),
                    params={"clientMessageId": client_message_id},
                    headers=self.headers,
                    timeout=15,
                )
            )
            if isinstance(data, dict) and data.get("runId"):
                return str(data["runId"])
            if isinstance(data, dict) and data.get("dispatchedRunId"):
                return str(data["dispatchedRunId"])
            if isinstance(data, dict) and data.get("status") == "unanswered":
                raise RuntimeError(f"Queued follow-up ended unanswered: {data}")
            time.sleep(1.0)
        raise TimeoutError(f"Timed out waiting for queued submission {client_message_id} to dispatch")

    def stream_run_events(self, run_id: str, *, timeout_sec: int | None = None) -> list[dict[str, Any]]:
        """Consume SSE /api/ai/v2/runs/{runId}/events until run.done or run.failed."""
        timeout = timeout_sec or self.timeout_sec
        events: list[dict[str, Any]] = []
        hdrs = dict(self.headers)
        hdrs["Accept"] = "text/event-stream"
        url = self._url(f"ai/v2/runs/{run_id}/events")

        with self.session.get(url, headers=hdrs, stream=True, timeout=(15, timeout)) as resp:
            if resp.status_code != 200:
                raise RuntimeError(f"SSE {url} failed with HTTP {resp.status_code}: {resp.text[:300]}")
            resp.encoding = "utf-8"
            event_name: str | None = None
            event_id: str | None = None
            data_lines: list[str] = []

            def flush_event() -> bool:
                nonlocal event_name, event_id, data_lines
                if not data_lines and not event_name:
                    return False
                raw_data = "\n".join(data_lines).strip()
                kind = event_name or "message"
                payload: Any = {}
                if raw_data:
                    try:
                        payload = json.loads(raw_data)
                    except json.JSONDecodeError:
                        payload = {"raw": raw_data}
                events.append({"seq": event_id, "kind": kind, "payload": payload})
                done = kind in ("run.done", "run.failed")
                event_name, event_id, data_lines = None, None, []
                return done

            for raw_line in resp.iter_lines(decode_unicode=True):
                if raw_line is None:
                    continue
                line = raw_line.rstrip("\r")
                if line == "":
                    if flush_event():
                        break
                    continue
                if line.startswith(":"):
                    continue  # heartbeat comment
                if line.startswith("event:"):
                    event_name = line[6:].strip()
                elif line.startswith("id:"):
                    event_id = line[3:].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[5:].lstrip())
            flush_event()
        return events

    def wait_plan_terminal(self, plan_id: str, timeout_sec: int = 120) -> dict[str, Any] | None:
        deadline = time.monotonic() + timeout_sec
        last: dict[str, Any] | None = None
        while time.monotonic() < deadline:
            resp = self.session.get(self._url(f"ai/v2/plans/{plan_id}"), headers=self.headers, timeout=15)
            if resp.status_code != 200:
                return last
            body = resp.json()
            if body.get("code") != 0 or not isinstance(body.get("data"), dict):
                return last
            last = body["data"]
            steps = last.get("steps") or []
            active = [s for s in steps if str(s.get("status")) in ("pending", "running", "accepted")]
            if not active:
                return last
            time.sleep(2.0)
        return last

    def wait_gis_resume_runs(
        self, conversation_id: str, *, after_cursor: int = 0, timeout_sec: int = 180
    ) -> tuple[list[dict[str, Any]], list[str]]:
        """Subscribe /conversations/{id}/job-events and collect GIS job updates + resumeRunIds."""
        gis_events: list[dict[str, Any]] = []
        resume_run_ids: list[str] = []
        hdrs = dict(self.headers)
        hdrs["Accept"] = "text/event-stream"
        url = self._url(f"ai/v2/conversations/{conversation_id}/job-events")
        deadline = time.monotonic() + timeout_sec

        try:
            with self.session.get(
                url, params={"after": after_cursor}, headers=hdrs, stream=True, timeout=(15, timeout_sec)
            ) as resp:
                if resp.status_code != 200:
                    return gis_events, resume_run_ids
                resp.encoding = "utf-8"
                for raw_line in resp.iter_lines(decode_unicode=True):
                    if time.monotonic() > deadline:
                        break
                    if not raw_line or not raw_line.startswith("data:"):
                        continue
                    try:
                        payload = json.loads(raw_line[5:].strip())
                    except json.JSONDecodeError:
                        continue
                    gis_events.append({"kind": "gis.job", "payload": payload})
                    resume_id = payload.get("resumeRunId") or payload.get("resume_run_id")
                    if resume_id and str(resume_id) not in resume_run_ids:
                        resume_run_ids.append(str(resume_id))
                    state = str(payload.get("state") or payload.get("status") or "").lower()
                    if state in ("succeeded", "completed", "failed", "cancelled", "timed_out") and resume_run_ids:
                        break
        except requests.RequestException:
            pass
        return gis_events, resume_run_ids

    def run_case(
        self,
        case: dict[str, Any],
        *,
        model_id: str | None = None,
        cleanup: CleanupRegistry | None = None,
    ) -> dict[str, Any]:
        """Execute a YAML-defined evaluation case and return a normalized Potato trace."""
        case_id = str(case["id"])
        case_group = str(case.get("group", ""))
        prompt = str(case["prompt"])
        without_memory = bool(case.get("without_memory", True))
        context_parts: list[str] = []

        # 1. Optional project setup (G5)
        project_id: str | None = None
        project_cfg = case.get("project")
        if isinstance(project_cfg, dict):
            proj_name = f"eval_tmp_{case_id}_{uuid.uuid4().hex[:6]}"
            proj = self.create_project(proj_name, project_cfg.get("instructions", ""))
            project_id = str(proj.get("id") or proj.get("projectId"))
            if cleanup:
                cleanup.project_ids.append(project_id)
            context_parts.append(f"project={proj_name}")

        # 2. Create isolated conversation
        conv = self.create_conversation(
            f"eval_tmp_{case_id}",
            model_id=model_id or case.get("model_id"),
            project_id=project_id,
        )
        conv_id = str(conv["id"])
        if cleanup:
            cleanup.conversation_ids.append(conv_id)

        # 3. Optional project document upload + attach (G5)
        if project_id and isinstance(project_cfg, dict):
            for doc in project_cfg.get("documents", []):
                uploaded = self.upload_project_document(
                    project_id,
                    doc["filename"],
                    str(doc["content"]).encode("utf-8"),
                    doc.get("content_type", "text/plain"),
                )
                doc_obj = uploaded.get("document") if isinstance(uploaded.get("document"), dict) else uploaded
                doc_id = str(doc_obj.get("id") or doc_obj.get("documentId") or doc_obj.get("document_id"))
                self.attach_project_document(project_id, doc_id, conv_id)
                context_parts.append(f"project_doc={doc['filename']}")

        # 4. Optional file attachment upload (G1)
        file_refs: list[str] = list(case.get("file_refs") or [])
        for inline_file in case.get("inline_files", []):
            att = self.upload_attachment(
                inline_file["filename"],
                str(inline_file["content"]).encode("utf-8"),
                conversation_id=conv_id,
                content_type=inline_file.get("content_type", "text/csv"),
            )
            file_ref = str(att.get("fileRef") or att.get("resourceRef"))
            file_refs.append(file_ref)
            context_parts.append(f"file={inline_file['filename']}")

        resource_refs: list[dict[str, Any]] = list(case.get("resource_refs") or [])
        if resource_refs:
            context_parts.append(f"resourceRefs={len(resource_refs)}")

        page = dict(case.get("page") or {})
        if page.get("routeKey"):
            context_parts.append(f"route={page['routeKey']}")

        # 5. Execute primary run
        t0 = time.monotonic()
        msg_id = f"eval-{case_id}-{uuid.uuid4().hex[:8]}"
        start_resp = self.start_run(
            conv_id,
            prompt,
            client_message_id=msg_id,
            page=page,
            without_memory=without_memory,
            file_refs=file_refs,
            resource_refs=resource_refs,
            model_id=model_id or case.get("model_id"),
        )
        run_id = str(start_resp.get("runId") or "")
        if not run_id and start_resp.get("admission") == "queued":
            run_id = self.wait_queued_submission(conv_id, msg_id)

        all_events = self.stream_run_events(run_id, timeout_sec=case.get("timeout_sec"))
        resume_run_ids: list[str] = []

        # 6. Check for GIS sandbox dual-run continuation
        called_tools = {
            normalize_tool_name(e.get("payload", {}).get("tool"))
            for e in all_events
            if e.get("kind") in ("tool.started", "tool.result") and isinstance(e.get("payload"), dict)
        }
        if "sandbox_execute" in called_tools:
            gis_ev, r_ids = self.wait_gis_resume_runs(conv_id, timeout_sec=case.get("gis_timeout_sec", 180))
            all_events.extend(gis_ev)
            for rid in r_ids:
                resume_run_ids.append(rid)
                all_events.extend(self.stream_run_events(rid, timeout_sec=case.get("timeout_sec")))

        # 7. Check for accepted async plan steps and wait for terminal status
        plan_ids = {
            str(e["payload"]["planId"])
            for e in all_events
            if e.get("kind") == "plan.step"
            and isinstance(e.get("payload"), dict)
            and e["payload"].get("status") == "accepted"
            and e["payload"].get("planId")
        }
        for pid in plan_ids:
            final_plan = self.wait_plan_terminal(pid, timeout_sec=case.get("plan_timeout_sec", 120))
            if final_plan:
                all_events.append({"kind": "plan.step", "payload": {"planId": pid, "terminal": final_plan}})

        # 8. Optional second turn: regenerate / follow_up / branch
        second_turn = case.get("second_turn")
        if isinstance(second_turn, dict):
            mode = second_turn.get("mode")
            if mode == "regenerate":
                regen_resp = self.start_run(
                    conv_id,
                    second_turn.get("prompt", prompt),
                    page=page,
                    without_memory=without_memory,
                    model_id=model_id or case.get("model_id"),
                    regenerate=True,
                )
                regen_run_id = str(regen_resp["runId"])
                resume_run_ids.append(regen_run_id)
                all_events = self.stream_run_events(regen_run_id, timeout_sec=case.get("timeout_sec"))
                context_parts.append("second_turn=regenerate")
            elif mode == "follow_up":
                fu_prompt = str(second_turn["prompt"])
                fu_msg_id = f"eval-fu-{uuid.uuid4().hex[:10]}"
                fu_resp = self.start_run(
                    conv_id,
                    fu_prompt,
                    client_message_id=fu_msg_id,
                    page=page,
                    without_memory=without_memory,
                    model_id=model_id or case.get("model_id"),
                    extra_body={"whenBusy": "followUp", "whenIdle": "start"},
                )
                fu_run_id = str(fu_resp.get("runId") or "")
                if not fu_run_id and fu_resp.get("admission") == "queued":
                    fu_run_id = self.wait_queued_submission(conv_id, fu_msg_id)
                resume_run_ids.append(fu_run_id)
                all_events.extend(self.stream_run_events(fu_run_id, timeout_sec=case.get("timeout_sec")))
                context_parts.append("second_turn=follow_up")
            elif mode == "branch":
                msgs = self.get_messages(conv_id).get("items", [])
                if msgs:
                    target_msg_id = str(msgs[-1]["id"])
                    branched = self.branch_conversation(conv_id, target_msg_id)
                    branch_conv_id = str(branched["id"])
                    if cleanup:
                        cleanup.conversation_ids.append(branch_conv_id)
                    br_resp = self.start_run(
                        branch_conv_id,
                        str(second_turn["prompt"]),
                        page=page,
                        without_memory=without_memory,
                        model_id=model_id or case.get("model_id"),
                    )
                    br_run_id = str(br_resp["runId"])
                    resume_run_ids.append(br_run_id)
                    all_events = self.stream_run_events(br_run_id, timeout_sec=case.get("timeout_sec"))
                    context_parts.append(f"second_turn=branch({branch_conv_id[:8]})")

        duration = time.monotonic() - t0
        trace = build_potato_trace(
            case_id=case_id,
            prompt=prompt,
            events=all_events,
            run_id=run_id,
            conversation_id=conv_id,
            resume_run_ids=resume_run_ids,
            case_group=case_group,
            agent_name="data-governance-private" if without_memory else "data-governance",
            model_id=model_id or case.get("model_id") or "",
            duration_sec=duration,
            context_summary="; ".join(context_parts),
        )
        if cleanup:
            cleanup.collect_from_trace(trace)
        return trace


def load_cases(paths: list[str | Path]) -> list[dict[str, Any]]:
    cases: list[dict[str, Any]] = []
    for p in paths:
        path = Path(p)
        files = sorted(path.glob("*.yaml")) if path.is_dir() else [path]
        for f in files:
            raw = yaml.safe_load(f.read_text(encoding="utf-8")) or {}
            items = raw.get("cases", []) if isinstance(raw, dict) else raw
            group = raw.get("group", f.stem) if isinstance(raw, dict) else f.stem
            for item in items:
                item.setdefault("group", group)
                cases.append(item)
    return cases


def main() -> None:
    load_dotenv(Path(__file__).resolve().parent.parent / ".env")
    parser = argparse.ArgumentParser(description="Record OmniFusion Data Governance Assistant traces for Potato.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    rec = sub.add_parser("record", help="Run YAML cases and save Potato JSONL traces.")
    rec.add_argument("--cases", nargs="+", default=["eval/potato/cases"], help="Case YAML file(s) or directory.")
    rec.add_argument("--only", nargs="*", help="Filter specific case IDs.")
    rec.add_argument("--model-id", default=os.getenv("OMNI_MODEL_ID") or None, help="Override modelId.")
    rec.add_argument("--out", default="eval/potato/artifacts/traces_latest.jsonl", help="Output JSONL path.")
    rec.add_argument("--include-write-cases", action="store_true", help="Include cases marked write_case: true.")
    rec.add_argument("--keep-resources", action="store_true", help="Skip cleanup of eval_tmp_* resources.")

    pair = sub.add_parser("pair", help="Merge two JSONL trace files for Potato pairwise blind evaluation.")
    pair.add_argument("--a", required=True, help="JSONL file for variant A.")
    pair.add_argument("--b", required=True, help="JSONL file for variant B.")
    pair.add_argument("--label-a", default="model_a")
    pair.add_argument("--label-b", default="model_b")
    pair.add_argument("--out", default="eval/potato/artifacts/pairwise_latest.jsonl")

    probe = sub.add_parser("probe", help="Probe OmniFusion capabilities and print summary.")
    probe.add_argument("--base-url", default=os.getenv("OMNI_BASE_URL", "http://127.0.0.1:18080/api"))

    args = parser.parse_args()

    if args.cmd == "pair":
        pairs = build_pairwise_records(
            read_jsonl(args.a), read_jsonl(args.b), label_a=args.label_a, label_b=args.label_b
        )
        out = write_jsonl(args.out, pairs)
        print(f"Wrote {len(pairs)} pairwise records to {out}")
        return

    base_url = getattr(args, "base_url", None) or os.getenv("OMNI_BASE_URL", "http://127.0.0.1:18080/api")
    client = OmniFusionClient(
        base_url,
        username=os.getenv("OMNI_ADMIN_USER"),
        password=os.getenv("OMNI_ADMIN_PASS"),
        timeout_sec=int(os.getenv("OMNI_RUN_TIMEOUT_SEC", "180")),
    )
    caps = client.probe_capabilities()
    if args.cmd == "probe":
        print(
            json.dumps(
                {
                    "base_url": caps.base_url,
                    "auth_mode": caps.auth_mode,
                    "username": caps.username,
                    "is_admin": caps.is_admin,
                    "tool_count": len(caps.available_tools),
                    "default_model": caps.default_model,
                    "models": caps.models,
                    "sql_analyst_enabled": caps.sql_analyst_enabled,
                    "gis_sandbox_enabled": caps.gis_sandbox_enabled,
                    "projects_enabled": caps.projects_enabled,
                    "durable_followup_enabled": caps.durable_followup_enabled,
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return

    cases = load_cases(args.cases)
    if args.only:
        wanted = set(args.only)
        cases = [c for c in cases if c["id"] in wanted]

    cleanup = None if args.keep_resources else CleanupRegistry(client.base_url, client.headers)
    recorded: list[dict[str, Any]] = []
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if out_path.exists():
        out_path.unlink()
    try:
        for case in cases:
            if case.get("write_case") and not args.include_write_cases:
                print(f"[SKIP] {case['id']} (write_case; pass --include-write-cases to include)", flush=True)
                continue
            if case.get("requires_sql") and not caps.sql_analyst_enabled:
                print(f"[SKIP] {case['id']} (sql_analyst disabled)", flush=True)
                continue
            if case.get("requires_gis") and not caps.gis_sandbox_enabled:
                print(f"[SKIP] {case['id']} (gis_sandbox disabled)", flush=True)
                continue
            if case.get("requires_projects") and not caps.projects_enabled:
                print(f"[SKIP] {case['id']} (projects disabled)", flush=True)
                continue
            if case.get("requires_normal_rbac") and caps.auth_mode == "shared-workspace":
                print(f"[SKIP] {case['id']} (shared-workspace cannot test normal RBAC)", flush=True)
                continue
            print(f"[RUN]  {case['id']} ...", flush=True)
            try:
                trace = client.run_case(case, model_id=args.model_id, cleanup=cleanup)
            except Exception as exc:
                print(f"[ERR]  {case['id']} failed: {exc}", flush=True)
                trace = build_potato_trace(
                    case_id=str(case["id"]),
                    prompt=str(case["prompt"]),
                    events=[{"kind": "run.failed", "payload": {"error": str(exc)}}],
                    run_id="error",
                    case_group=str(case.get("group", "")),
                    model_id=args.model_id or caps.default_model,
                )
            recorded.append(trace)
            write_jsonl(out_path, [trace], append=True)
            print(
                f"[DONE] {case['id']} state={trace['final_state']} "
                f"tools={len(trace['tool_calls'])} run_id={trace['run_id']}",
                flush=True,
            )
    finally:
        if cleanup:
            stats = cleanup.cleanup_all()
            print(f"[CLEANUP] {stats}", flush=True)

    print(f"Wrote {len(recorded)} traces to {out_path}", flush=True)


if __name__ == "__main__":
    main()
