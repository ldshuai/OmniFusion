"""Test-only CLI. Run in a separate Runner container with an isolated test home."""
import os
from pathlib import Path
from uuid import UUID

from deerflow.community.aio_sandbox import AioSandboxProvider
from deerflow.config.paths import get_paths


def main():
    fixture = str(UUID(os.environ["GIS_TEST_ID"]))
    thread = "omni-" + fixture
    paths = get_paths()
    paths.ensure_thread_dirs(thread, user_id=fixture)
    data = paths.sandbox_user_data_dir(thread, user_id=fixture)
    context = data / "workspace/.gis-context" / fixture
    if (context / "files.json").read_text() != '{"test":true}':
        raise RuntimeError("Expected isolated test fixture")
    provider = AioSandboxProvider()
    try:
        sandbox_id = provider.acquire(thread, user_id=fixture)
        try:
            sandbox = provider.get_scoped(sandbox_id, thread_id=thread, user_id=fixture)
            if sandbox is None:
                raise RuntimeError("Sandbox unavailable")
            # Only the canonical UUID is substituted. Never accept command input.
            result = sandbox.execute_command(f"""(
                set -eu
                id
                cd /mnt/user-data
                test "$(cat workspace/.gis-context/{fixture}/files.json)" = '{{"test":true}}'
                umask 027
                mkdir -p outputs/{fixture}
                printf 'gis-ok' >outputs/{fixture}/probe.txt
                rm -f -- workspace/.gis-context/{fixture}/files.json
                rmdir workspace/.gis-context/{fixture}
                echo GIS_PROBE_OK
            )""", timeout=60)
            print(result)
            if ("GIS_PROBE_OK" not in result or context.exists()
                    or (data / "outputs" / fixture / "probe.txt").read_text() != "gis-ok"):
                raise RuntimeError("Sandbox did not complete shared directory probe")
        finally:
            provider.release(sandbox_id)
    finally:
        provider.shutdown()


if __name__ == "__main__":
    main()
