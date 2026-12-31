"""Document 33, B01. Read-only inventory, never a Steering readiness decision."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

FILES = (
    "uv.lock", "app/gateway/auth_middleware.py", "app/gateway/deps.py",
    "app/gateway/extension_agent_runs.py", "app/gateway/run_inputs.py",
    "app/gateway/routers/features.py", "packages/harness/deerflow/runtime/runs/worker.py",
    "packages/harness/deerflow/runtime/runs/input_control.py",
    "packages/harness/deerflow/agents/lead_agent/agent.py",
    "packages/harness/deerflow/authz/tool_filter.py",
    "packages/harness/deerflow/authz/adapter.py",
)


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def inventory(root, bindings):
    paths = {name: root / name for name in FILES}
    paths.update(bindings)
    return {name: digest(path) if path.is_file() else None for name, path in paths.items()}


def source():
    project = Path(__file__).resolve().parents[1]
    config = project / "deploy/deerflow"
    return inventory(project.parent / "deer-flow-main/backend", {
        "prepare.py": config / "prepare.py", "config.yaml": config / "config.yaml",
        "extensions.seed.json": config / "extensions_config.json",
        "agent.json": project / "integration/deerflow/agents/data-governance.deerflow-agent.json",
    })


def inside():
    from importlib.metadata import version, PackageNotFoundError
    import os
    import platform

    home = Path("/app/backend")
    config = Path(os.getenv("DEER_FLOW_CONFIG_PATH") or home / "config.yaml")
    bindings = {name: Path("/opt") / name for name in ("prepare.py", "agent.json", "extensions.seed.json")}
    bindings["config.yaml"] = config
    packages = {}
    for name in ("fastapi", "uvicorn", "langgraph", "langgraph-checkpoint", "langchain-core", "sqlalchemy"):
        try:
            packages[name] = version(name)
        except PackageNotFoundError:
            packages[name] = None
    memory = {}
    for key in ("memory.max", "memory.current", "memory.peak", "memory.events"):
        file = Path("/sys/fs/cgroup") / key
        if file.is_file():
            memory[key] = file.read_text().strip()
    # Do not export argv, tokens, paths from environment variables or configuration contents.
    command = Path("/proc/1/cmdline").read_bytes().rstrip(b"\0")
    argv = command.split(b"\0")
    known = [b"python", b"/opt/prepare.py"]
    entry = "python /opt/prepare.py" if argv == known else "other"
    return dict(sha256=inventory(home, bindings), python=platform.python_version(), packages=packages,
                memory=memory, pid1=entry, pid1_sha256=hashlib.sha256(command).hexdigest(),
                sql_flag=os.getenv("SQL_ANALYST_ENABLED", "").lower() in ("true", "1", "yes"))


def docker(*args, data=None):
    return subprocess.run(["docker", *args], input=data, capture_output=True, text=True,
                          timeout=20, check=True).stdout.strip()


def collect(name):
    fmt = "{{.Id}} {{.Image}} {{.State.Running}} {{.State.StartedAt}} {{.HostConfig.Memory}} {{.State.OOMKilled}}"
    initial = docker("container", "inspect", "--format", fmt, name)
    cid, image, running, started, limit, oom = initial.split()
    if running != "true":
        raise ValueError("Gateway stopped")
    runtime = json.loads(docker("exec", "-i", cid, "python", "-B", "-", "--inside",
                                data=Path(__file__).read_text()))
    if docker("container", "inspect", "--format", fmt, name) != initial:
        raise ValueError("Gateway changed")
    expected = source()
    mismatches = [key for key, value in expected.items() if not value or runtime["sha256"].get(key) != value]
    return dict(image_id=image, container_id=cid[:12], started=started, memory_limit=int(limit),
                oom_killed=oom == "true", runtime=runtime, different_or_missing=mismatches)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--source", action="store_true")
    mode.add_argument("--container", help="explicit isolated Gateway container name or ID")
    mode.add_argument("--inside", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.inside:
        print(json.dumps(inside()))
        return 0
    if args.container and not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", args.container):
        parser.error("Invalid container name")
    result = dict(time=datetime.now(timezone.utc).isoformat(), steering_verified=False)
    try:
        if args.source:
            result.update(scope="source", sha256=source())
        else:
            result.update(scope="container", **collect(args.container))
    except (OSError, subprocess.SubprocessError, ValueError, KeyError) as error:
        # Docker stderr can contain host details. Do not include it in the evidence.
        result.update(scope="blocked", error=type(error).__name__)
        print(json.dumps(result))
        return 1
    print(json.dumps(result, indent=2))
    return 2 if result.get("different_or_missing") or None in result.get("sha256", {}).values() else 0


if __name__ == "__main__":
    sys.exit(main())
