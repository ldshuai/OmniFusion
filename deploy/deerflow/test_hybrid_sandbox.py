"""Unit tests for HybridLocalAioSandboxProvider (zero-container reads + lazy AIO exec)."""

import os
import sys
import types
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

_DEPLOY_DEERFLOW = Path(__file__).resolve().parent
if str(_DEPLOY_DEERFLOW) not in sys.path:
    sys.path.insert(0, str(_DEPLOY_DEERFLOW))


def _ensure_deerflow_sandbox_bases():
    """Use real DeerFlow classes when available; provide minimal ABC stubs on bare host Python."""
    try:
        from deerflow.sandbox.sandbox import Sandbox  # noqa: F401
        from deerflow.sandbox.sandbox_provider import SandboxProvider  # noqa: F401
        from deerflow.sandbox.local.local_sandbox_provider import LocalSandboxProvider  # noqa: F401
        return
    except Exception:
        pass

    for mod_name in (
        "deerflow",
        "deerflow.sandbox",
        "deerflow.sandbox.sandbox",
        "deerflow.sandbox.sandbox_provider",
        "deerflow.sandbox.local",
        "deerflow.sandbox.local.local_sandbox_provider",
    ):
        sys.modules.setdefault(mod_name, types.ModuleType(mod_name))

    class _StubSandbox:
        def __init__(self, id: str):
            self._id = id

        def request_command_cancel(self, scope_id: str) -> None:
            pass

    class _StubSandboxProvider:
        pass

    class _StubLocalSandboxProvider(_StubSandboxProvider):
        pass

    sys.modules["deerflow.sandbox.sandbox"].Sandbox = _StubSandbox
    sys.modules["deerflow.sandbox.sandbox_provider"].SandboxProvider = _StubSandboxProvider
    sys.modules["deerflow.sandbox.local.local_sandbox_provider"].LocalSandboxProvider = _StubLocalSandboxProvider


_ensure_deerflow_sandbox_bases()
from omnifusion_ai.hybrid_sandbox import HybridLocalAioSandboxProvider  # noqa: E402


class HybridSandboxProviderTest(unittest.TestCase):
    def _make_providers(self):
        local_sb = MagicMock()
        local_sb.read_file.return_value = "local-content"
        local_sb.list_dir.return_value = ["/mnt/user-data/uploads/a.csv"]
        local_sb.execute_command.return_value = "local-bash"
        local_provider = MagicMock()
        local_provider.acquire.return_value = "local-t1"
        local_provider.get.return_value = local_sb
        local_provider.get_scoped.return_value = local_sb

        aio_sb = MagicMock()
        aio_sb.execute_command.return_value = "aio-bash-ok"
        aio_provider = MagicMock()
        aio_provider.acquire.return_value = "aio-c1"
        aio_provider.get.return_value = aio_sb

        factory = MagicMock(return_value=aio_provider)
        hybrid = HybridLocalAioSandboxProvider(local_provider=local_provider, aio_provider_factory=factory)
        return hybrid, local_provider, local_sb, factory, aio_provider, aio_sb

    def test_reads_never_acquire_aio_container(self):
        hybrid, local_provider, local_sb, factory, aio_provider, _ = self._make_providers()
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="true"):
            sid = hybrid.acquire("t1", user_id="u1")
            self.assertTrue(sid.startswith("hybrid:"))
            self.assertFalse(sid.startswith("local:"))
            sb = hybrid.get(sid)
            self.assertEqual(sb.read_file("/mnt/user-data/uploads/a.csv"), "local-content")
            self.assertEqual(sb.list_dir("/mnt/user-data/uploads"), ["/mnt/user-data/uploads/a.csv"])
            factory.assert_not_called()
            aio_provider.acquire.assert_not_called()
            hybrid.release(sid)
            local_provider.release.assert_called_once_with("local-t1")

    def test_exec_and_write_lazily_acquire_aio_when_enabled(self):
        hybrid, local_provider, local_sb, factory, aio_provider, aio_sb = self._make_providers()
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="true"):
            sid = hybrid.acquire("t1", user_id="u1")
            sb = hybrid.get(sid)
            self.assertEqual(sb.execute_command("python3 -c 'print(1)'"), "aio-bash-ok")
            sb.write_file("/mnt/user-data/workspace/run.py", "print(1)")
            factory.assert_called_once()
            aio_provider.acquire.assert_called_once_with("t1", user_id="u1")
            aio_sb.execute_command.assert_called_once()
            aio_sb.write_file.assert_called_once()
            local_sb.execute_command.assert_not_called()
            hybrid.release(sid)
            aio_provider.release.assert_called_once_with("aio-c1")
            local_provider.release.assert_called_once_with("local-t1")

    def test_disabled_flag_stays_fully_local(self):
        hybrid, _, local_sb, factory, aio_provider, _ = self._make_providers()
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="false"):
            sid = hybrid.acquire("t1", user_id="u1")
            sb = hybrid.get(sid)
            self.assertEqual(sb.execute_command("echo hi"), "local-bash")
            factory.assert_not_called()
            aio_provider.acquire.assert_not_called()
            local_sb.execute_command.assert_called_once()

    def test_skill_sandbox_scope_unwraps_data_thread_id_for_local_and_preserves_for_aio(self):
        class FakeSkillScope(str):
            def __new__(cls, base_id):
                obj = super().__new__(cls, "skill.abcdef123456")
                obj._data_thread_id = base_id
                return obj

            @property
            def data_thread_id(self):
                return self._data_thread_id

        hybrid, local_provider, _, factory, aio_provider, _ = self._make_providers()
        scope = FakeSkillScope("omni-thread-1")
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="true"):
            sid = hybrid.acquire(scope, user_id="u1")
            local_provider.acquire.assert_called_once_with("omni-thread-1", user_id="u1")
            sb = hybrid.get(sid)
            sb.execute_command("python3 -V")
            factory.assert_called_once()
            aio_provider.acquire.assert_called_once_with(scope, user_id="u1")

    def test_write_file_rewrites_gateway_host_path_to_container_virtual_path(self):
        hybrid, _, _, _, _, aio_sb = self._make_providers()
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="true"):
            sid = hybrid.acquire("t1", user_id="u1")
            sb = hybrid.get(sid)
            host_path = "/app/backend/.deer-flow/users/u1/threads/t1/user-data/workspace/plot.py"
            sb.write_file(host_path, "print(1)")
            aio_sb.write_file.assert_called_once_with("/mnt/user-data/workspace/plot.py", "print(1)", append=False)
            sb.update_file("/app/backend/.deer-flow/users/u1/threads/t1/user-data/outputs/a.png", b"png")
            aio_sb.update_file.assert_called_once_with("/mnt/user-data/outputs/a.png", b"png")

    def test_read_download_glob_grep_forward_base_sandbox_signatures(self):
        hybrid, _, local_sb, factory, aio_provider, _ = self._make_providers()
        local_sb.download_file.return_value = b"abc"
        local_sb.glob.return_value = (["/mnt/user-data/uploads/a.csv"], False)
        local_sb.grep.return_value = "match"
        with patch.dict(os.environ, SQL_ANALYST_ENABLED="true"):
            sid = hybrid.acquire("t1", user_id="u1")
            sb = hybrid.get(sid)
            self.assertEqual(
                sb.read_file("/mnt/user-data/outputs/big.json", start_line=10, end_line=40),
                "local-content",
            )
            local_sb.read_file.assert_called_once_with(
                "/mnt/user-data/outputs/big.json", start_line=10, end_line=40
            )
            self.assertEqual(sb.download_file("/mnt/user-data/outputs/a.bin", max_bytes=1024), b"abc")
            local_sb.download_file.assert_called_once_with("/mnt/user-data/outputs/a.bin", max_bytes=1024)
            sb.glob(path="/mnt/user-data/uploads", pattern="*.csv", max_results=50)
            local_sb.glob.assert_called_once_with("/mnt/user-data/uploads", "*.csv", max_results=50)
            sb.grep(path="/mnt/user-data/uploads", pattern="ST001", glob="*.csv")
            local_sb.grep.assert_called_once_with("/mnt/user-data/uploads", "ST001", glob="*.csv")
            factory.assert_not_called()
            aio_provider.acquire.assert_not_called()


if __name__ == "__main__":
    unittest.main()
