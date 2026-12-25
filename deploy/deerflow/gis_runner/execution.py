"""Internal job executor. Only trusted, server-resolved IDs enter this module."""
import base64
import hashlib
import json
import logging
import os
from pathlib import Path
from threading import Event, Thread
from uuid import UUID

log = logging.getLogger(__name__)
MAX_BYTES = 5 * 1024**3
COMMAND = """set -o pipefail
payload="$GIS_PAYLOAD"
unset GIS_PAYLOAD
printf '%s' "$payload" | base64 -d | /usr/local/bin/gis-run && echo GIS_RECEIPT_READY
"""


def _result(job, state, outputs=None, error=None):
    result = {"jobId": job, "execution_state": state, "outputs": outputs or []}
    if error:
        result["error"] = error
    return result


def check_receipt(job, raw, output_dir):
    """Verify actual host-mounted files. Never relay raw tool output or exceptions."""
    unknown = _result(job, "unknown", error="UNVERIFIED_EXECUTION")
    try:
        receipt = json.loads(raw)
        if not isinstance(receipt, dict) or receipt["jobId"] != job:
            return unknown
        code = receipt["exitCode"]
        if type(code) is not int or type(receipt["durationMs"]) is not int or receipt["durationMs"] < 0:
            return unknown
        if code and receipt["success"] is False and receipt["validationPassed"] is False:
            return _result(job, "failed", error="GIS_EXECUTION_FAILED")
        if code or receipt["success"] is not True or receipt["validationPassed"] is not True:
            return unknown
        if output_dir.is_symlink() or not isinstance(receipt["outputs"], list):
            return unknown
        verified = {}
        total = 0
        for entry in receipt["outputs"]:
            name, size = entry["path"], entry["size"]
            if not isinstance(name, str) or name in verified or type(size) is not int or size < 0:
                return unknown
            total += size
            if total > MAX_BYTES or "\\" in name or any(ord(c) < 32 for c in name):
                return unknown
            path = output_dir
            for segment in name.split("/"):
                path /= segment
                if segment in ("", ".", "..", "execution.json") or path.is_symlink():
                    return unknown
            if not path.is_file() or path.stat().st_size != size or path.stat().st_nlink != 1:
                return unknown
            digest = hashlib.sha256()
            with path.open("rb") as src:
                while block := src.read(1024 * 1024):
                    digest.update(block)
            if digest.hexdigest() != entry["sha256"]:
                return unknown
            verified[name] = {"path": name, "size": size, "sha256": digest.hexdigest()}
        if "report.json" not in verified:
            return unknown
        report = json.loads((output_dir / "report.json").read_text(encoding="utf8"))
        if not isinstance(report, dict) or report.get("validationPassed") is not True:
            return unknown
        return _result(job, "succeeded", list(verified.values()))
    except (ValueError, KeyError, TypeError, OSError):
        return unknown


def execute(provider, *, user_id, thread_id, job_id, script, timeout=900, prepare=None):
    """Acquire once. A lost response is not permission to replay a script."""
    from deerflow.config.paths import get_paths

    if str(UUID(job_id)) != job_id or not 1 <= timeout <= 3600:
        raise ValueError("Invalid GIS job or timeout")
    if not script.strip() or len(script.encode()) > 90000:
        raise ValueError("Invalid GIS script length")
    paths = get_paths()
    paths.ensure_thread_dirs(thread_id, user_id=user_id)
    data = paths.sandbox_user_data_dir(thread_id, user_id=user_id)
    outputs = data / "outputs" / job_id
    if outputs.parent.is_symlink() or outputs.is_symlink():
        raise ValueError("Invalid output directory")
    sandbox_id = provider.acquire(thread_id, user_id=user_id)
    stop = Event()
    lost = Event()

    def scoped():
        return provider.get_scoped(sandbox_id, thread_id=thread_id, user_id=user_id)

    def refresh():
        while not stop.wait(max(1, min(300, int(os.getenv("GIS_PROVIDER_KEEPALIVE_SECONDS", "60"))))):
            try:
                if scoped() is not None:
                    continue
            except Exception:
                pass
            lost.set()
            break

    keeper = Thread(target=refresh, daemon=True)
    keeper.start()
    try:
        sandbox = scoped()
        if sandbox is None:
            return _result(job_id, "unknown", error="SANDBOX_UNAVAILABLE")
        # Cold starts can consume the entire signing window. Refresh after acquisition.
        if prepare is not None:
            try:
                prepare()
            except OSError:
                return _result(job_id, "failed", error="PREPARATION_FAILED")
        env = {"GIS_JOB_ID": job_id, "GIS_PAYLOAD": base64.b64encode(script.encode()).decode()}
        command = COMMAND
        if os.getenv("GIS_WORK_HOST_ROOT"):
            # A reused sandbox from a previous deployment may lack the quota mount.
            command = "mountpoint -q /tmp/gis_work && {\n" + COMMAND + "}\n"
        status = sandbox.execute_command(command, env=env, timeout=timeout)
        if lost.is_set() or status.strip() != "GIS_RECEIPT_READY":
            return _result(job_id, "unknown", error="EXECUTION_INTERRUPTED")
        raw = sandbox.read_file(f"/tmp/gis_work/{job_id}/execution.json")
        result = check_receipt(job_id, raw, outputs)
        if result["execution_state"] != "unknown":
            try:
                sandbox.execute_command("/usr/local/bin/gis-cleanup", env={"GIS_JOB_ID": job_id}, timeout=30)
            except Exception:
                log.warning("GIS temporary cleanup interrupted for %s", job_id)
        return result
    except Exception:
        return _result(job_id, "unknown", error="EXECUTION_INTERRUPTED")
    finally:
        stop.set()
        keeper.join()
        provider.release(sandbox_id)
