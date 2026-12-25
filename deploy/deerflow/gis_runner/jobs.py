"""Single-process AIO queue with persistent receipts and callback outbox."""
import os
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Event, Thread

import httpx

from .execution import execute
from .store import JobStore


class Queue:
    def __init__(self, provider):
        self.provider = provider
        self.store = JobStore(Path(os.environ["DEER_FLOW_HOME"]) / "gis-runner/jobs.sqlite")
        self.base = os.environ["OMNI_CORE_CALLBACK_URL"].rstrip("/") + "/internal/gis/jobs/"
        self.client = httpx.Client(headers={"Authorization": "Bearer " + os.environ["GIS_RUNNER_TOKEN"]},
                                   timeout=10, trust_env=False)
        self.retries = int(os.getenv("GIS_CALLBACK_RETRY_MAX", "5"))
        self.heartbeat = max(1, int(os.getenv("GIS_JOB_HEARTBEAT_SECONDS", "30")))
        self.stop = Event()
        self.pool = ThreadPoolExecutor(max_workers=int(os.getenv("GIS_MAX_CONCURRENT_JOBS", "1")))
        self.sender = Thread(target=self._deliver, daemon=True)
        self.sender.start()

    def close(self):
        self.pool.shutdown(wait=True, cancel_futures=True)
        self.stop.set()
        self.sender.join()
        self.client.close()

    def _post(self, job, action, body):
        try:
            self.client.post(self.base + job + "/" + action, json=body).raise_for_status()
        except httpx.HTTPError:
            raise OSError("Core callback failed") from None

    def _deliver(self):
        while not self.stop.wait(0.25):
            self.store.send_pending(self._post, self.retries)

    def submit(self, payload):
        snapshot, fresh = self.store.accept(payload)
        if fresh:
            self.pool.submit(self._run, payload)
        return snapshot

    def _run(self, payload):
        job = payload["jobId"]
        active = Event()

        def beat():
            while not active.wait(self.heartbeat):
                self.store.record(job, "running", stage="computing")

        def prepare():
            self._post(job, "prepare", {})
            self.store.record(job, "running", stage="starting")
            ticker.start()

        ticker = Thread(target=beat, daemon=True)
        try:
            result = execute(self.provider, job_id=job, user_id=payload["userId"],
                             thread_id=payload["threadId"], script=payload["script"],
                             timeout=payload["timeoutSeconds"], prepare=prepare)
            self.store.record(job, result["execution_state"], outputs=result["outputs"],
                              error=result.get("error"))
        except Exception:
            self.store.record(job, "unknown", error="EXECUTION_INTERRUPTED")
        finally:
            active.set()
            if ticker.ident is not None:
                ticker.join()
