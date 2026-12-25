"""Run in verify-soak.sh only. Test a real GDAL workload through the HTTP queue."""
import json
import os
from pathlib import Path
import subprocess
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from uuid import uuid4

import httpx

job = str(uuid4())
token = "Bearer " + os.environ["GIS_RUNNER_TOKEN"]
home = Path(os.environ["DEER_FLOW_HOME"])
events = {}
end = Event()
start = time.monotonic()


def containers():
    return subprocess.check_output(["docker", "ps", "-aq", "--filter",
        "name=^/" + os.environ["GIS_CONTAINER_PREFIX"] + "-"], text=True).split()


class Callback(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.headers["Authorization"] == token
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/prepare"):
            base = home / "users" / job / "threads" / ("omni-" + job) / "user-data"
            context = base / "workspace/.gis-context" / job
            output = base / "outputs" / job
            for path in (context.parent, context, output):
                path.mkdir(parents=True, exist_ok=True)
                os.chown(path, -1, 1000)
                path.chmod(0o2770)
            (context / "files.json").write_text('{"items":[]}')
        else:
            events[body["sequence"]] = body
            print(round(time.monotonic()-start, 1), body["sequence"], body["state"], flush=True)
            if body["state"] in ("succeeded", "failed", "unknown"):
                end.set()
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass


server = ThreadingHTTPServer(("127.0.0.1", 18090), Callback)
Thread(target=server.serve_forever, daemon=True).start()
script = """python - <<'PY'
from osgeo import gdal
import json, time
gdal.UseExceptions()
source=gdal.GetDriverByName("MEM").Create("",256,256,1,gdal.GDT_Byte)
source.GetRasterBand(1).Fill(7)
source.SetGeoTransform((100,0.001,0,35,0,-0.001))
source.SetProjection("EPSG:4326")
start=time.monotonic()
count=0
while time.monotonic()-start < 900:
    out=gdal.Warp("",source,format="MEM",dstSRS="EPSG:3857",resampleAlg="near")
    assert out.GetRasterBand(1).Checksum()>0
    count+=1
    time.sleep(1)
json.dump(dict(validationPassed=True,warps=count,seconds=time.monotonic()-start),open("results/report.json","w"))
PY"""
duration = 5 if os.getenv("GIS_SOAK_SMOKE") == "true" else 900
script = script.replace(" < 900:", f" < {duration}:")
with httpx.Client(base_url="http://127.0.0.1:8090", trust_env=False, timeout=10) as client:
    for _ in range(90):
        try:
            if client.get("/health/ready").status_code == 200:
                break
        except httpx.ConnectError:
            pass
        time.sleep(1)
    client.headers["Authorization"] = token
    data = dict(jobId=job, userId=job, ownerId=1, threadId="omni-"+job, timeoutSeconds=1800, script=script)
    assert client.post("/jobs", json=data).status_code == 202
    assert client.post("/jobs", json=data).status_code == 202
    for _ in range(90):
        if containers() or end.wait(1):
            break
    sandbox, = containers()
    cfg = json.loads(subprocess.check_output(["docker", "inspect", "-f", "{{json .HostConfig}}", sandbox]))
    print("NanoCpus", cfg.get("NanoCpus",0), "Memory", cfg.get("Memory",0), "StorageOpt", cfg.get("StorageOpt"), flush=True)
    assert end.wait(1080)
    snapshot = client.get("/jobs/"+job).json()
    state = snapshot["state"]
    if state != "succeeded":
        print(snapshot, list(home.rglob("report.json")), flush=True)
    assert state == "succeeded", state
    report = json.loads((home / "users" / job / "threads" / ("omni-"+job) / "user-data/outputs" / job / "report.json").read_text())
    print("GDAL", report, flush=True)
    assert report["seconds"] >= duration and report["warps"] > 0
    if duration < 900:
        print("Smoke test only")
        raise SystemExit(0)
    assert sum(e["state"] == "running" for e in events.values()) >= 30
    assert sum(e["state"] == "succeeded" for e in events.values()) == 1
    assert containers() == [sandbox]
    released = time.monotonic()
    while containers() and time.monotonic()-released < 750:
        time.sleep(5)
    assert not containers()
    print("GIS-06 idle recycle seconds", round(time.monotonic()-released, 1), flush=True)
    assert cfg.get("NanoCpus",0) == 4_000_000_000 and cfg.get("Memory",0) == 8*1024**3
