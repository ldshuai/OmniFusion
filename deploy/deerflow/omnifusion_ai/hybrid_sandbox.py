"""Hybrid Sandbox Provider: zero-container local reads + lazy AIO container for exec/write.

- Ordinary Lead Agent file Q&A (`ls`, `read_file`) runs directly via LocalSandboxProvider
  with zero Docker container startup overhead.
- Subagent code execution (`bash`, `write_file`, `update_file`) lazily acquires an isolated
  AioSandboxProvider container scoped to the same thread directory when SQL_ANALYST_ENABLED=true.
"""

from __future__ import annotations

import logging
import os
import threading
from typing import Any

from deerflow.sandbox.local.local_sandbox_provider import LocalSandboxProvider
from deerflow.sandbox.sandbox import Sandbox
from deerflow.sandbox.sandbox_provider import SandboxProvider

logger = logging.getLogger("omni.hybrid_sandbox")


def _sql_analyst_aio_enabled() -> bool:
    return os.getenv("SQL_ANALYST_ENABLED", "false").strip().lower() == "true"


def _base_thread_id(thread_id: str | None) -> str | None:
    if thread_id is None:
        return None
    return getattr(thread_id, "data_thread_id", str(thread_id))


def _to_container_path(path: str) -> str:
    """Translate host/gateway-resolved thread user-data paths back to AIO container virtual paths."""
    if not path:
        return path
    marker = "/user-data/"
    if not path.startswith("/mnt/user-data/") and marker in path:
        idx = path.rfind(marker)
        return "/mnt" + path[idx:]
    return path


class HybridSandbox(Sandbox):
    """Thread-scoped sandbox delegating read-only file ops to LocalSandbox and exec/write to AIO."""

    persistent_shell_sessions: bool | None = True
    marks_read_failures = True
    supports_command_cancellation = True

    def __init__(
        self,
        sandbox_id: str,
        *,
        local_sandbox: Sandbox,
        provider: "HybridLocalAioSandboxProvider",
        thread_id: str | None,
        user_id: str | None,
    ) -> None:
        super().__init__(sandbox_id)
        self._local = local_sandbox
        self._provider = provider
        self._thread_id = thread_id
        self._user_id = user_id
        self.artifact_root = getattr(local_sandbox, "artifact_root", None)

    def _ensure_aio(self) -> Sandbox:
        return self._provider._acquire_aio_sandbox(
            self._id,
            thread_id=self._thread_id,
            user_id=self._user_id,
        )

    # ---- Fast path: zero-container local reads ----
    def read_file(
        self,
        path: str,
        start_line: int | None = None,
        end_line: int | None = None,
    ) -> str:
        if start_line is None and end_line is None:
            return self._local.read_file(path)
        return self._local.read_file(path, start_line=start_line, end_line=end_line)

    def list_dir(self, path: str, max_depth: int = 2) -> list[str]:
        return self._local.list_dir(path, max_depth=max_depth)

    def download_file(self, path: str, *, max_bytes: int | None = None) -> bytes:
        if max_bytes is None:
            return self._local.download_file(path)
        return self._local.download_file(path, max_bytes=max_bytes)

    def glob(self, path: str, pattern: str, *args: Any, **kwargs: Any) -> Any:
        return self._local.glob(path, pattern, *args, **kwargs)

    def grep(self, path: str, pattern: str, *args: Any, **kwargs: Any) -> Any:
        return self._local.grep(path, pattern, *args, **kwargs)

    # ---- Isolated path: lazy AIO container for exec & writes ----
    def execute_command(self, command: str, *args: Any, **kwargs: Any) -> str:
        if not _sql_analyst_aio_enabled():
            return self._local.execute_command(command, *args, **kwargs)
        return self._ensure_aio().execute_command(command, *args, **kwargs)

    def write_file(self, path: str, content: str, append: bool = False) -> None:
        if not _sql_analyst_aio_enabled():
            self._local.write_file(path, content, append=append)
            return
        self._ensure_aio().write_file(_to_container_path(path), content, append=append)

    def update_file(self, path: str, content: bytes) -> None:
        if not _sql_analyst_aio_enabled():
            self._local.update_file(path, content)
            return
        self._ensure_aio().update_file(_to_container_path(path), content)

    def request_command_cancel(self, scope_id: str) -> None:
        super().request_command_cancel(scope_id)
        self._local.request_command_cancel(scope_id)
        aio = self._provider._get_existing_aio(self._id)
        if aio is not None:
            aio.request_command_cancel(scope_id)


class HybridLocalAioSandboxProvider(SandboxProvider):
    """SandboxProvider combining LocalSandboxProvider (reads) with lazy AioSandboxProvider (exec)."""

    uses_thread_data_mounts = True
    needs_upload_permission_adjustment = False
    supports_lazy_agent_skill_isolation = True

    def __init__(
        self,
        *,
        local_provider: SandboxProvider | None = None,
        aio_provider_factory: Any = None,
    ) -> None:
        self._lock = threading.RLock()
        self._local = local_provider if local_provider is not None else LocalSandboxProvider()
        self._aio_factory = aio_provider_factory
        self._aio: SandboxProvider | None = None
        self._wrappers: dict[str, HybridSandbox] = {}
        self._aio_ids: dict[str, str] = {}

    @property
    def supports_agent_skill_isolation(self) -> bool:
        if _sql_analyst_aio_enabled():
            return True
        return self._local.supports_agent_skill_isolation

    def _get_or_create_aio_provider(self) -> SandboxProvider:
        with self._lock:
            if self._aio is None:
                if self._aio_factory is not None:
                    self._aio = self._aio_factory()
                else:
                    from deerflow.community.aio_sandbox import AioSandboxProvider

                    self._aio = AioSandboxProvider()
                logger.info("Lazily initialized AioSandboxProvider for SQL analyst execution")
            return self._aio

    def _get_existing_aio(self, local_sandbox_id: str) -> Sandbox | None:
        with self._lock:
            aio_id = self._aio_ids.get(local_sandbox_id)
            if aio_id is None or self._aio is None:
                return None
            return self._aio.get(aio_id)

    def _acquire_aio_sandbox(
        self,
        local_sandbox_id: str,
        *,
        thread_id: str | None,
        user_id: str | None,
    ) -> Sandbox:
        aio_provider = self._get_or_create_aio_provider()
        with self._lock:
            existing_id = self._aio_ids.get(local_sandbox_id)
            if existing_id is not None:
                existing = aio_provider.get(existing_id)
                if existing is not None:
                    return existing
        aio_id = aio_provider.acquire(thread_id, user_id=user_id)
        sandbox = aio_provider.get(aio_id)
        if sandbox is None:
            raise RuntimeError(f"AioSandboxProvider returned no sandbox for acquired id {aio_id}")
        with self._lock:
            self._aio_ids[local_sandbox_id] = aio_id
        return sandbox

    def _to_local_id(self, sandbox_id: str) -> str:
        return sandbox_id.removeprefix("hybrid:")

    def acquire(self, thread_id: str | None = None, *, user_id: str | None = None) -> str:
        local_thread_id = _base_thread_id(thread_id)
        local_id = self._local.acquire(local_thread_id, user_id=user_id)
        local_sb = self._local.get(local_id)
        if local_sb is None:
            raise RuntimeError(f"LocalSandboxProvider returned no sandbox for acquired id {local_id}")
        hybrid_id = f"hybrid:{local_id}" if _sql_analyst_aio_enabled() else local_id
        with self._lock:
            self._wrappers[hybrid_id] = HybridSandbox(
                hybrid_id,
                local_sandbox=local_sb,
                provider=self,
                thread_id=thread_id,
                user_id=user_id,
            )
        return hybrid_id

    def get(self, sandbox_id: str) -> Sandbox | None:
        with self._lock:
            wrapper = self._wrappers.get(sandbox_id)
            if wrapper is not None:
                return wrapper
        local_sb = self._local.get(self._to_local_id(sandbox_id))
        if local_sb is None:
            return None
        with self._lock:
            wrapper = HybridSandbox(
                sandbox_id,
                local_sandbox=local_sb,
                provider=self,
                thread_id=None,
                user_id=None,
            )
            self._wrappers[sandbox_id] = wrapper
            return wrapper

    def get_scoped(self, sandbox_id: str, *, thread_id: str, user_id: str | None = None) -> Sandbox | None:
        local_thread_id = _base_thread_id(thread_id)
        local_sb = self._local.get_scoped(self._to_local_id(sandbox_id), thread_id=local_thread_id, user_id=user_id)
        if local_sb is None:
            return None
        with self._lock:
            wrapper = self._wrappers.get(sandbox_id)
            if wrapper is not None:
                wrapper._local = local_sb
                wrapper._thread_id = thread_id
                wrapper._user_id = user_id
                return wrapper
            wrapper = HybridSandbox(
                sandbox_id,
                local_sandbox=local_sb,
                provider=self,
                thread_id=thread_id,
                user_id=user_id,
            )
            self._wrappers[sandbox_id] = wrapper
            return wrapper

    def release(self, sandbox_id: str) -> None:
        with self._lock:
            self._wrappers.pop(sandbox_id, None)
            aio_id = self._aio_ids.pop(sandbox_id, None)
            aio_provider = self._aio
        try:
            self._local.release(self._to_local_id(sandbox_id))
        finally:
            if aio_id is not None and aio_provider is not None:
                aio_provider.release(aio_id)

    def shutdown(self) -> None:
        with self._lock:
            self._wrappers.clear()
            self._aio_ids.clear()
            aio_provider = self._aio
            self._aio = None
        try:
            self._local.shutdown()
        finally:
            if aio_provider is not None:
                aio_provider.shutdown()
