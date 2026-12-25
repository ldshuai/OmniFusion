"""Opt-in real 5 GiB transfer and write boundaries. Uses only loopback and a temp directory."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
from threading import Thread
import time
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "gis-tools"))
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import gis_job as gis
from gis_runner.execution import check_receipt

LIMIT = 5 * 1024**3
BLOCK = bytes(1024**2)


class Stream(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        if self.path == "/one":
            self.send_header("Content-Length", "1")
            self.end_headers()
            self.wfile.write(b"x")
            return
        extra = int(self.path == "/overflow")
        self.send_header("Content-Length", str(LIMIT + extra))
        self.end_headers()
        for _ in range(LIMIT // len(BLOCK)):
            self.wfile.write(BLOCK)
        if extra:
            self.wfile.write(b"x")

    def log_message(self, *args):
        pass


def reject(fn, reason):
    try:
        fn()
    except ValueError as exc:
        assert str(exc) == reason, exc
    else:
        raise AssertionError(reason)


def verify(root):
    assert gis.MAX_BYTES == LIMIT and gis.MAX_FILES == 2000
    if shutil.disk_usage(root).free < 3 * LIMIT:
        raise RuntimeError("Need 15 GiB free on the selected test filesystem")
    gis.USER_DATA, gis.WORK_ROOT = root / "data", root / "work"
    job = os.environ["GIS_JOB_ID"] = str(uuid4())
    context, work, outputs = gis.job_dirs()
    context.mkdir(parents=True)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Stream)
    Thread(target=server.serve_forever, daemon=True).start()
    item = dict(relative_path="boundary.bin", group="g", size_bytes=LIMIT,
                download_url=f"http://127.0.0.1:{server.server_port}/stream")
    manifest = context / "files.json"
    try:
        url = f"http://127.0.0.1:{server.server_port}"
        batch = [dict(item, relative_path=str(i), size_bytes=1, download_url=url+"/one")
                 for i in range(2001)]
        manifest.write_text(json.dumps({"items": batch}))
        reject(lambda: gis.fetch(4), "invalid batch")
        manifest.write_text(json.dumps({"items": batch[:2000]}))
        assert gis.fetch(4) == {"files": 2000, "bytes": 2000}
        assert len(list((work / "inputs/g").iterdir())) == 2000
        shutil.rmtree(work / "inputs")
        print("2000 files downloaded, 2001 rejected", flush=True)
        start = time.monotonic()
        manifest.write_text(json.dumps({"items": [dict(item, size_bytes=LIMIT+1)]}))
        reject(lambda: gis.fetch(1), "invalid input batch")
        manifest.write_text(json.dumps({"items": [dict(item, download_url=url+"/overflow")]}))
        reject(lambda: gis.fetch(1), "too large")
        assert not (work / "inputs").exists()
        manifest.write_text(json.dumps({"items": [item]}))
        assert gis.fetch(1) == {"files": 1, "bytes": LIMIT}
        print("downloaded", LIMIT, "oversized metadata and actual rejected", round(time.monotonic()-start, 2), flush=True)
    finally:
        server.shutdown()
        server.server_close()

    start = time.monotonic()
    results = work / "results"
    results.mkdir()
    report = results / "report.json"
    report.write_text('{"validationPassed":true}')
    data = results / "boundary.bin"
    (work / "inputs/g/boundary.bin").rename(data)
    with data.open("r+b") as file:
        file.truncate(LIMIT - report.stat().st_size)
    entries = gis.collect(results, outputs)
    assert sum(f["size"] for f in entries) == LIMIT
    receipt = json.dumps(dict(success=True, validationPassed=True, exitCode=0,
                              durationMs=1, jobId=job, outputs=entries))
    assert check_receipt(job, receipt, outputs)["execution_state"] == "succeeded"
    print("validated", LIMIT, entries[0]["sha256"], round(time.monotonic()-start, 2), flush=True)
    shutil.rmtree(outputs)
    (results / "z.extra").write_bytes(b"x")
    reject(lambda: gis.collect(results, outputs), "output limit")
    assert not (outputs / "z.extra").stat().st_size
    print("rejected 5 GiB + 1 byte", flush=True)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir=os.getenv("GIS_LIMIT_TEST_PARENT", ".")) as folder:
        verify(Path(folder).resolve())
