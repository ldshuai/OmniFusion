"""Run only inside the isolated Runner with its Core callback pointed at loopback."""
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
import httpx

job = os.environ["GIS_TEST_ID"]
token = "Bearer " + os.environ["GIS_RUNNER_TOKEN"]
events = []
finished = Event()


class Core(BaseHTTPRequestHandler):
    def do_POST(self):
        assert self.headers["Authorization"] == token
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/events"):
            events.append(data)
            print(data["sequence"], data["state"], flush=True)
            if data["state"] in ("succeeded", "failed", "unknown"):
                finished.set()
        self.send_response(200)
        self.end_headers()

    def log_message(self, *args):
        pass


server = ThreadingHTTPServer(("127.0.0.1", 18090), Core)
Thread(target=server.serve_forever, daemon=True).start()
delay = int(os.environ.get("GIS_TEST_DELAY", "25"))
request = dict(jobId=job, ownerId=1, userId=job, threadId="omni-" + job, timeoutSeconds=1800,
               script=f"""sleep {delay}
ogr2ogr --version >/dev/null
printf gis-ok > results/probe.txt
echo '{{"validationPassed":true}}' > results/report.json""")
with httpx.Client(base_url="http://127.0.0.1:8090", trust_env=False) as client:
    assert client.get("/jobs/"+job).status_code == 401
    client.headers["Authorization"] = token
    assert client.post("/jobs",json=request).status_code == 202
    assert client.post("/jobs",json=request).status_code == 202
    assert client.post("/jobs",json=dict(request,script="exit 1")).status_code == 409
    assert finished.wait(delay+180)
    assert client.get("/jobs/"+job).json()["state"] == "succeeded"
    assert sum(e["state"] == "succeeded" for e in events) == 1
