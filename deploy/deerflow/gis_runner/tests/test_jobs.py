import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from gis_runner.store import Conflict, JobStore


class JobStoreTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "jobs.sqlite"
        self.store = JobStore(self.path)
        self.job = str(uuid4())
        self.payload = dict(jobId=self.job, ownerId=1, script="sensitive-test-script")

    def test_concurrent_claim_and_restart(self):
        with ThreadPoolExecutor(4) as pool:
            rows = list(pool.map(self.store.accept, [self.payload] * 8))
        self.assertEqual(sum(fresh for _, fresh in rows), 1)
        self.assertEqual(len({row["eventId"] for row, _ in rows}), 1)
        self.assertNotIn(self.payload["script"].encode(), self.path.read_bytes())
        with self.assertRaises(Conflict):
            self.store.accept(dict(self.payload, script="changed"))
        self.store.record(self.job, "running")
        restored = JobStore(self.path)
        snapshot, fresh = restored.accept(self.payload)
        self.assertFalse(fresh)
        self.assertEqual((snapshot["state"], snapshot["sequence"]), ("unknown", 3))
        restored.record(self.job, "running")
        self.assertEqual(restored.get(self.job), snapshot)

    def test_terminal_outbox_survives_restart(self):
        self.store.accept(self.payload)
        final = self.store.record(self.job, "failed", error="PREPARATION_FAILED")
        def offline(*args):
            raise OSError()
        self.store.send_pending(offline, 5)
        restored = JobStore(self.path)
        with restored.db() as db:
            db.execute("UPDATE outbox SET due=0")
        received = []
        for _ in range(2):
            restored.send_pending(lambda job, action, event: received.append(event), 5)
        self.assertEqual(received.count(final), 1)
        self.assertEqual(restored.get(self.job), final)

    def test_five_retries_then_recover_from_snapshot(self):
        self.store.accept(self.payload)
        final = self.store.record(self.job, "succeeded", outputs=[])
        attempts = []

        def reject(job, action, event):
            attempts.append(event["eventId"])
            raise OSError("offline")

        for _ in range(8):
            with self.store.db() as db:
                db.execute("UPDATE outbox SET due=0")
            self.store.send_pending(reject, 5)
        self.assertEqual(attempts.count(final["eventId"]), 6)  # original + five retries
        self.assertEqual(self.store.get(self.job), final)
        with self.store.db() as db:
            self.assertEqual(db.execute("SELECT count(*) FROM outbox").fetchone()[0], 0)
