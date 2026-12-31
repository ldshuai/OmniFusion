"""Opt-in 0B adapter for zero-tool internal runs. No session delegation.

Install only in the isolated prototype, before creating runs. The caller must
also enforce the read-only profile at the model and tool execution boundaries.
"""
from dataclasses import dataclass, field
from datetime import UTC, datetime
import hashlib
import re
import time
import weakref

from fastapi import HTTPException, Request
from langchain_core.messages import HumanMessage
from pydantic import BaseModel, ConfigDict, ValidationError

from app.gateway.auth_disabled import AUTH_SOURCE_INTERNAL
from app.gateway.deps import get_local_provider, get_run_manager, get_thread_store
from app.gateway.internal_auth import (
    INTERNAL_AUTH_HEADER_NAME, INTERNAL_OWNER_USER_ID_HEADER_NAME,
    is_valid_internal_auth_token,
)
from deerflow.mcp_scope import is_valid_thread_incarnation
from deerflow.persistence.coordination.workers import THREAD_PREFIX
from deerflow.persistence.run.sql import RunRepository
from deerflow.runtime.runs.inputs import InputConflict, MAX_INPUTS, RunInputs
from deerflow.utils.time import now_iso

_KEY = re.compile(r"[A-Za-z0-9_-]{1,96}")
_SCOPE = "omni_readonly_v1"
_PATH = "/api/omni/threads/{thread_id}/runs/{run_id}/steering/{input_id}"
_PROFILE = "readonly-v1"


@dataclass(frozen=True, slots=True)
class _Binding:
    owner: str
    actor: str
    thread_id: str
    incarnation: str
    version: int
    app_ref: object = field(default=None, repr=False, compare=False)

    @property
    def agent_factory(self):
        from .readonly_profile import readonly_agent_factory
        return readonly_agent_factory

    def bind_inputs(self, inputs, thread_id, incarnation, checkpointer):
        if (thread_id != self.thread_id or inputs.user_id != self.owner
                or incarnation != self.incarnation or checkpointer is None):
            raise InputConflict("Controller authority mismatch")
        return _ScopedInputs(inputs.store, inputs.run_id, self,
                             worker_id=inputs.worker_id, checkpointer=checkpointer)

    def frozen(self):
        # Never serialize application state or credentials into the run.
        return dict(owner=self.owner, actor=self.actor, thread_id=self.thread_id,
                    incarnation=self.incarnation, version=self.version)


def _available(app, store):
    return (app is not None and not getattr(app.state, "omni_steering_paused", False)
            and getattr(app.state, "checkpointer", None) is not None
            and getattr(getattr(app.state, "run_manager", None), "input_store", None) is store
            and any(getattr(route, "endpoint", None) is _action
                    and {"GET", "POST", "DELETE"} <= route.methods for route in app.routes))


async def binding(request: Request, thread_id: str, *, verify_only=False):
    """An opaque marker with no agent management or task capabilities."""
    owner = request.headers.get(INTERNAL_OWNER_USER_ID_HEADER_NAME, "")
    actor = request.headers.get("X-Omni-Actor", "")
    if (getattr(request.state, "auth_source", None) != AUTH_SOURCE_INTERNAL
            or not is_valid_internal_auth_token(request.headers.get(INTERNAL_AUTH_HEADER_NAME))
            or request.headers.get("X-Omni-Profile") != _PROFILE
            or not _KEY.fullmatch(actor) or not owner or str(request.state.user.id) != owner
            or thread_id.startswith(THREAD_PREFIX) or getattr(request.state, "coordination_execution_id", None)):
        raise HTTPException(403, "Restricted internal profile required")
    account = await get_local_provider().get_user(owner)
    if account is None or account.disabled or account.needs_setup:
        raise HTTPException(403, "Unavailable owner")
    record = await get_thread_store(request).get(thread_id, user_id=owner)
    if (not record or record.get("user_id") != owner or not record.get("incarnation")
            or not is_valid_thread_incarnation(record["incarnation"])):
        raise HTTPException(404, "Thread not found")
    if not isinstance(get_run_manager(request).input_store, RunRepository):
        raise HTTPException(503, "Persistent input store required")
    if not verify_only and not _available(request.app, get_run_manager(request).input_store):
        raise HTTPException(503, "Restricted input capability unavailable")
    return _Binding(owner, actor, thread_id, record["incarnation"], account.token_version, weakref.ref(request.app))


def _find(state, key):
    return next((item for item in state["items"] if item["id"] == key), None)


def _check(state, row, grant):
    if (row["thread_id"] != grant.thread_id or row["user_id"] != grant.owner
            or row["operation_kind"] != "run" or state.get(_SCOPE) != grant.frozen()):
        raise InputConflict("Run not bound to this profile")


def _running(row):
    return row["status"] == "running" and not row.get("cancel_action") and not row.get("stop_reason")


def _producer(state, row):
    lease = row.get("lease_expires_at")
    return (row["status"] == "running" and state["worker"] == row["owner_worker_id"]
            and row["producer_state"] == "open" and row["producer_epoch"]
            and row["producer_epoch"] == state["epoch"]
            and (not lease or datetime.fromisoformat(lease).replace(tzinfo=UTC) > datetime.now(UTC)))


def _seal(state):
    state["closed"] = True
    for item in state["items"]:
        if item["status"] == "pending":
            item.update(status="not_applied", barrier=True)


def _evidence(snapshot, run_id, item):
    if not snapshot or not snapshot.checkpoint.get("id"):
        return None
    channels = snapshot.checkpoint.get("channel_values", {})
    progress = channels.get("applied_run_inputs") or {}
    if progress.get("run_id") != run_id or item["id"] not in progress.get("ids", []):
        return None
    for message in channels.get("messages", []):
        if not isinstance(message, HumanMessage) or message.id != item["message_id"]:
            continue
        meta = message.additional_kwargs
        if (meta.get("run_input_id") == item["id"] and meta.get("run_id") == run_id
                and meta.get("run_input_source") == "user" and message.content == item["text"]):
            return snapshot.checkpoint["id"]
    return None


class _ScopedInputs(RunInputs):
    def __init__(self, store, run_id, grant, *, worker_id=None, checkpointer=None, expires=0):
        super().__init__(store, run_id, grant.owner, worker_id)
        self.grant = grant
        self.checkpointer = checkpointer
        self.expires = expires

    async def _change(self, change, *, owned=False, initialize=False):
        if owned and not self.worker_id:
            raise InputConflict("Missing worker")

        def guarded(state, row):
            if initialize and _SCOPE not in state:
                if row.get("run_inputs") is not None or not _running(row):
                    raise InputConflict("Run already initialized or no longer running")
                state[_SCOPE] = self.grant.frozen()
                state["restricted"] = True
                state["revision"] = 0
                state["worker"] = self.worker_id
                state["epoch"] = row["producer_epoch"]
            _check(state, row, self.grant)
            if owned and (state["worker"] != self.worker_id or not _producer(state, row)):
                raise InputConflict("Controller changed")
            change(state, row)
            if state != row.get("run_inputs"):
                state["revision"] += 1

        return await self.store.mutate_run_inputs(
            self.run_id, guarded, user_id=self.user_id,
            owner_worker_id=self.worker_id if owned else None,
        )

    async def reopen(self):
        # Only the first stream can admit input. No second turn or goal resume.
        def open_once(state, row):
            if state["revision"] or not self.checkpointer or not self._available():
                raise InputConflict("Cannot reopen a restricted run")
            state["closed"] = False
        await self._change(open_once, owned=True, initialize=True)

    async def pause(self):
        await self._change(lambda state, row: _seal(state), owned=True)

    def _available(self):
        return self.grant.app_ref is not None and _available(self.grant.app_ref(), self.store)

    async def _authorized(self):
        if not self._available():
            return False
        thread = await self.grant.app_ref().state.thread_store.get(self.grant.thread_id, user_id=self.user_id)
        if (not thread or thread.get("user_id") != self.user_id
                or thread.get("incarnation") != self.grant.incarnation):
            return False
        account = await get_local_provider().get_user(self.user_id)
        return (account is not None and not account.disabled and not account.needs_setup
                and account.token_version == self.grant.version)

    async def read(self):
        state = await super().read()
        if not any(item["status"] == "pending" for item in state["items"]):
            return state
        # finish_graph checks pending before jumping to the model. Seal invalid
        # work now so a denied input cannot itself trigger another inference.
        valid = await self._authorized()
        if not valid or any(x["expires"] <= time.time() for x in state["items"] if x["status"] == "pending"):
            def prune(current, row):
                if not valid or not self._available() or not _running(row):
                    _seal(current)
                    return
                for item in current["items"]:
                    if item["status"] == "pending" and item["expires"] <= time.time():
                        item.update(status="not_applied", barrier=True)
            return await self._change(prune, owned=True)
        return state

    async def claim_steer(self, ids):
        valid = await self._authorized()
        claimed = []

        def claim(state, row):
            if not valid or not self._available() or not _running(row) or state["closed"]:
                _seal(state)
                return
            for item in state["items"]:
                if item["id"] not in ids:
                    continue
                if item["status"] == "applying":
                    raise InputConflict("Previously claimed input requires reconciliation")
                if item["status"] != "pending":
                    continue
                if item["expires"] <= time.time():
                    item.update(status="not_applied", barrier=True)
                    continue
                state["sequence"] = state.get("sequence", 0) + 1
                item.update(status="applying", claimed=True, claimed_at=now_iso(),
                            claim_generation=state["epoch"], application_seq=state["sequence"])
                claimed.append(item["id"])

        state = await self._change(claim, owned=True)
        return [item for item in state["items"] if item["id"] in claimed]

    async def acknowledge(self, ids):
        snapshot = await self.checkpointer.aget_tuple(self._config())

        def confirm(state, row):
            for item in state["items"]:
                if item["id"] in ids and item["status"] == "applying":
                    proof = _evidence(snapshot, self.run_id, item)
                    if proof:
                        item.update(status="applied", checkpoint_id=proof)
        await self._change(confirm, owned=True)

    def _config(self):
        return {"configurable": {"thread_id": self.grant.thread_id, "checkpoint_ns": ""}}

    async def reconcile(self, item):
        # Bounded evidence repair only, never claim ownership or resume execution.
        if self.checkpointer is None or item["status"] != "applying":
            return
        async for snapshot in self.checkpointer.alist(self._config(), limit=16):
            proof = _evidence(snapshot, self.run_id, item)
            if proof:
                def repair(state, row):
                    current = _find(state, item["id"])
                    if current == item and row["status"] in ("error", "success", "timeout", "interrupted"):
                        current.update(status="applied", checkpoint_id=proof)
                await self._change(repair)
                return

    async def withdraw(self, key, intent=None):
        def cancel(state, row):
            item = _find(state, key)
            if item is None:
                if not intent or not re.fullmatch("[0-9a-f]{64}", intent):
                    raise InputConflict("Original input digest required")
                if len(state["items"]) >= MAX_INPUTS:
                    raise InputConflict("No room for cancellation barrier")
                item = dict(id=key, mode="steer", source="user", text="", claimed=False,
                            created_at=now_iso(), message_id=None, sha256=intent)
                state["items"].append(item)
            if intent and intent != item["sha256"]:
                raise InputConflict("Input digest mismatch")
            if item["claimed"]:
                raise InputConflict("Already claimed")
            item.update(status="cancelled", barrier=True)
        return await self._change(cancel)

    async def accept(self, key, text):
        # Keep native bounds, deterministic message ID and same-key content checks.
        if not await self._authorized():
            raise InputConflict("Authority unavailable")
        await _Submission(self, key, text).submit(key, text, "steer")


class _Submission(RunInputs):
    def __init__(self, client, key, text):
        super().__init__(client.store, client.run_id, client.user_id)
        self.client, self.key, self.text = client, key, text

    async def _change(self, native_change, *, owned=False):
        key, text = self.key, self.text

        def accept(state, row):
            if (not self.client._available() or self.client.expires <= time.time()
                    or not _running(row) or state["closed"] or not _producer(state, row)):
                raise InputConflict("Closed or expired")
            if (_find(state, key) or {}).get("barrier"):
                raise InputConflict("Input sealed")
            native_change(state, row)
            item = _find(state, key)
            if "expires" not in item:
                item.update(expires=self.client.expires, claimed=False, barrier=False,
                            sha256=hashlib.sha256(text.encode()).hexdigest())
        return await self.client._change(accept)


class _Body(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str


async def _action(request: Request, thread_id: str, run_id: str, input_id: str):
    posting = request.method == "POST"
    grant = await binding(request, thread_id, verify_only=not posting)
    if not _KEY.fullmatch(input_id):
        raise HTTPException(422, "Invalid input key")
    store = get_run_manager(request).input_store
    inputs = _ScopedInputs(store, run_id, grant, checkpointer=getattr(request.app.state, "checkpointer", None))

    async def read():
        row = await store.get(run_id, user_id=grant.owner)
        if row is None or row["thread_id"] != thread_id:
            raise HTTPException(404, "Run not found")
        state = row.get("run_inputs") or {}
        original = state.get(_SCOPE, {})
        if not posting:
            # An owner credential rotation revokes new writes but allows audit.
            inputs.grant = _Binding(grant.owner, grant.actor, thread_id, grant.incarnation, original.get("version"))
        _check(state, row, inputs.grant)
        return state, row

    try:
        state, row = await read()
        if posting:
            expires = request.headers.get("X-Omni-Expires", "")
            if not expires.isascii() or not expires.isdecimal() or len(expires) > 12 or int(expires) > time.time() + 30:
                raise HTTPException(422, "Invalid expiration")
            inputs.expires = int(expires)
            raw = bytearray()
            async for part in request.stream():
                if len(raw) + len(part) > 100 * 1024:
                    raise HTTPException(413, "Request too large")
                raw.extend(part)
            try:
                body = _Body.model_validate_json(raw)
            except ValidationError:
                raise HTTPException(422, "Expected only text") from None
            await inputs.accept(input_id, body.text)
        elif request.method == "DELETE":
            await inputs.withdraw(input_id, request.headers.get("X-Omni-Intent"))
        elif not _running(row) and (entry := _find(state, input_id)):
            await inputs.reconcile(entry)
        state, row = await read()
        item = _find(state, input_id)
        if item is None:
            raise HTTPException(404, "Input not found")
        return {**{key: value for key, value in item.items() if key not in ("text", "context")},
                "target_run_id": run_id, "incarnation": grant.incarnation, "revision": state["revision"],
                "closed": state["closed"], "run_status": row["status"]}
    except InputConflict as exc:
        raise HTTPException(409, str(exc)) from exc


def install(app):
    """Register only when the prototype's read-only worker is installed."""
    if getattr(app.state, "omni_steering_installed", False):
        return
    app.add_api_route(_PATH, _action, methods=["POST", "GET", "DELETE"], include_in_schema=False)
    app.state.omni_steering_installed = True
