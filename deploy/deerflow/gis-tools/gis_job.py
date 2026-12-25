"""Task-local GIS tools. Only a canonical server job UUID selects directories."""
import argparse
import hashlib
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.parse import quote, urlsplit
from uuid import UUID

USER_DATA = Path("/mnt/user-data")
WORK_ROOT = Path("/tmp/gis_work")
MAX_BYTES = 5 * 1024**3
MAX_FILES = 2000


def safe_path(root, name):
    if not isinstance(name, str) or "\\" in name or any(ord(c) < 32 for c in name):
        raise ValueError("invalid path")
    path = root
    for part in name.split("/"):
        if part in ("", ".", ".."):
            raise ValueError("invalid segment")
        path /= part
        if path.is_symlink():
            raise ValueError("symbolic link")
    return path


def job_dirs():
    job = os.environ["GIS_JOB_ID"]
    if str(UUID(job)) != job or WORK_ROOT.is_symlink():
        raise ValueError("invalid job")
    return (safe_path(USER_DATA, f"workspace/.gis-context/{job}"),
            safe_path(WORK_ROOT, job), safe_path(USER_DATA, f"outputs/{job}"))


def manifest(context, name):
    path = safe_path(context, name)
    if not path.is_file():
        raise ValueError("missing manifest")
    return json.loads(path.read_text(encoding="utf8"))


def download(entry):
    import requests

    path, url, size = entry
    path.parent.mkdir(parents=True, exist_ok=True)
    with requests.get(url, stream=True, allow_redirects=False, timeout=(10, 60)) as response:
        if response.status_code != 200:
            raise ValueError("download failed")
        written = 0
        with path.open("xb") as out:
            for block in response.iter_content(256 * 1024):
                written += len(block)
                if written > size:
                    raise ValueError("too large")
                out.write(block)
        if written != size:
            raise ValueError("incomplete download")


def fetch(workers):
    context, work, _ = job_dirs()
    items = manifest(context, "files.json")["items"]
    if not isinstance(items, list) or len(items) > MAX_FILES or not 1 <= workers <= 16:
        raise ValueError("invalid batch")
    work.mkdir(parents=True, exist_ok=True, mode=0o700)
    dest = safe_path(work, "inputs")
    if dest.exists():
        raise FileExistsError("inputs")
    with tempfile.TemporaryDirectory(dir=work) as staging:
        entries = {}
        total = 0
        for item in items:
            group, size = item["group"], item["size_bytes"]
            if "/" in group or type(size) is not int or size < 0:
                raise ValueError("invalid input")
            target = safe_path(safe_path(Path(staging), group), item["relative_path"])
            total += size
            url = item["download_url"]
            if target in entries or total > MAX_BYTES or urlsplit(url).scheme not in ("http", "https"):
                raise ValueError("invalid input batch")
            entries[target] = (target, url, size)
        with ThreadPoolExecutor(max_workers=workers) as pool:
            list(pool.map(download, entries.values()))
        Path(staging).rename(dest)
    return {"files": len(items), "bytes": total}


def datasource(source_id, fmt):
    context, _, _ = job_dirs()
    rows = [ds for ds in manifest(context, "datasources.json")["datasources"]
            if ds["id"] == source_id]
    if len(rows) != 1 or rows[0]["ds_type"] != "POSTGRESQL":
        raise ValueError("unknown source")
    if fmt == "json":
        return json.dumps(rows[0])
    return rows[0][{"gdal": "gdal_dsn", "psycopg": "psycopg_dsn", "sqlalchemy": "sqlalchemy_url"}[fmt]]


def cleanup(keep_work=False):
    context, work, _ = job_dirs()
    for path in (context,) if keep_work else (context, work):
        if path.exists():
            shutil.rmtree(path)


def protected_values(sources):
    values = set()
    for source in sources:
        password = source.get("password")
        if password:
            values.update((password, quote(password, safe=""),
                           password.replace("\\", "\\\\").replace("'", "\\'")))
        if source.get("sqlalchemy_url"):
            values.add(source["sqlalchemy_url"].split("://", 1)[1].rsplit("@", 1)[0].split(":", 1)[1])
    return values


def check_disclosure(value, protected):
    if isinstance(value, dict):
        for key, item in value.items():
            check_disclosure(key, protected)
            check_disclosure(item, protected)
    elif isinstance(value, list):
        for item in value:
            check_disclosure(item, protected)
    elif isinstance(value, str) and any(secret in value for secret in protected):
        raise ValueError("sensitive output")


def collect(results, outputs, protected=()):
    report = manifest(results, "report.json")
    check_disclosure(report, protected)
    if report.get("validationPassed") is not True:
        raise ValueError("validation failed")
    outputs.mkdir(parents=True, exist_ok=True)
    if any(outputs.iterdir()):
        raise ValueError("outputs already exist")
    files = []
    total = 0
    for source in sorted(results.rglob("*")):
        mode = source.lstat().st_mode
        if stat.S_ISDIR(mode):
            continue
        if not stat.S_ISREG(mode) or source.name == "execution.json" or source.stat().st_nlink != 1:
            raise ValueError("invalid result")
        name = source.relative_to(results).as_posix()
        check_disclosure(name, protected)
        target = safe_path(outputs, name)
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = hashlib.sha256()
        with source.open("rb") as src, target.open("xb") as dst:
            while chunk := src.read(1024 * 1024):
                total += len(chunk)
                if total > MAX_BYTES:
                    raise ValueError("output limit")
                digest.update(chunk)
                dst.write(chunk)
            files.append({"path": name, "size": dst.tell(), "sha256": digest.hexdigest()})
    return files


def run(script):
    context, work, outputs = job_dirs()
    write_started = False
    start = time.monotonic()
    work.mkdir(mode=0o700, parents=True, exist_ok=False)
    receipt = {"jobId": work.name, "success": False, "exitCode": 1,
               "validationPassed": False, "outputs": []}
    try:
        for directory in ("intermediate", "results", "runtime"):
            (work / directory).mkdir(mode=0o700)
        if safe_path(context, "files.json").exists():
            fetch(4)
        elif safe_path(context, "datasources.json").is_file():
            (work / "inputs").mkdir()
        else:
            raise ValueError("no context")
        env = dict(os.environ, GIS_CONTEXT_DIR=str(context), GIS_WORK_DIR=str(work),
                   GIS_OUTPUT_DIR=str(outputs), QT_QPA_PLATFORM="offscreen",
                   TMPDIR=str(work / "intermediate"), CPL_TMPDIR=str(work / "intermediate"),
                   XDG_RUNTIME_DIR=str(work / "runtime"), QGIS_PREFIX_PATH="/usr",
                   MPLBACKEND="Agg", PATH="/opt/gis/bin:" + os.environ["PATH"])
        sources = (manifest(context, "datasources.json")["datasources"]
                   if safe_path(context, "datasources.json").exists() else [])
        protected = protected_values(sources)
        write_started = any(ds.get("write") for ds in sources)
        process = subprocess.run(["bash", "-euo", "pipefail", "-c", script], cwd=work,
                                 env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if process.returncode:
            receipt["exitCode"] = process.returncode
        else:
            _, _, outputs = job_dirs()
            files = collect(safe_path(work, "results"), outputs, protected)
            receipt.update(success=True, validationPassed=True, exitCode=0, outputs=files)
    except Exception:
        # Raw exceptions may contain signed URLs or database credentials.
        receipt["error"] = "GIS_EXECUTION_FAILED"
    finally:
        receipt["durationMs"] = int((time.monotonic() - start) * 1000)
        with tempfile.NamedTemporaryFile(mode="w", dir=work, delete=False) as out:
            json.dump(receipt, out)
        os.replace(out.name, work / "execution.json")
        cleanup(keep_work=True)
    # A write may already have committed. Withhold the ready signal so the
    # Runner records unknown and never resubmits an ambiguous transaction.
    if write_started and not receipt["success"]:
        raise ValueError("unconfirmed database write")


def cli(tool):
    parser = argparse.ArgumentParser()
    os.umask(0o027)
    try:
        if tool == "fetch":
            parser.add_argument("--workers", type=int, default=4)
            print(json.dumps(fetch(parser.parse_args().workers)))
        elif tool == "ds":
            parser.add_argument("id", type=int)
            parser.add_argument("--format", choices=("gdal", "psycopg", "sqlalchemy", "json"), default="gdal")
            args = parser.parse_args()
            if sys.stdout.isatty():
                raise ValueError("use command substitution")
            print(datasource(args.id, args.format))
        elif tool == "cleanup":
            parser.add_argument("--keep-work", action="store_true")
            cleanup(parser.parse_args().keep_work)
        elif tool == "run":
            run(sys.stdin.read())
    except Exception:
        sys.exit("GIS tool failed: " + tool)
