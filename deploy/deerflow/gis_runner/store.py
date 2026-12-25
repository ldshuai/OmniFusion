"""Durable Runner receipts. Scripts and signed download URLs stay out of SQLite."""
import hashlib
import json
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path
from uuid import uuid4


class Conflict(Exception):
    pass


class JobStore:
    def __init__(self, path):
        self.path = path
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        with self.db() as db:
            db.executescript("""
                CREATE TABLE IF NOT EXISTS jobs(
                    id TEXT PRIMARY KEY, digest TEXT NOT NULL, owner INTEGER NOT NULL,
                    state TEXT NOT NULL, seq INTEGER NOT NULL, snapshot TEXT NOT NULL,
                    updated REAL NOT NULL);
                CREATE TABLE IF NOT EXISTS outbox(
                    id TEXT PRIMARY KEY, event TEXT NOT NULL, attempts INTEGER DEFAULT 0,
                    due REAL NOT NULL);
                CREATE INDEX IF NOT EXISTS pending_events ON outbox(due);
            """)
            # Never restore scripts or re-execute an uncertain transaction.
            for job, in db.execute("SELECT id FROM jobs WHERE state IN ('queued','running')").fetchall():
                self._record(db, job, "unknown", {"error": "RUNNER_RESTARTED"})

    @contextmanager
    def db(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            with db:
                db.execute("BEGIN IMMEDIATE")
                yield db
        finally:
            db.close()

    def accept(self, payload):
        job = payload["jobId"]
        digest = hashlib.sha256(json.dumps(payload, sort_keys=True).encode()).hexdigest()
        with self.db() as db:
            row = db.execute("SELECT digest,snapshot FROM jobs WHERE id=?", (job,)).fetchone()
            if row:
                if digest != row[0]:
                    raise Conflict()
                return json.loads(row[1]), False
            db.execute("INSERT INTO jobs VALUES(?,?,?,'queued',0,'{}',?)",
                       (job, digest, payload["ownerId"], time.time()))
            return self._record(db, job, "queued", {}), True

    def get(self, job):
        with self.db() as db:
            row = db.execute("SELECT snapshot FROM jobs WHERE id=?", (job,)).fetchone()
            return json.loads(row[0]) if row else None

    @staticmethod
    def _record(db, job, state, detail):
        previous, seq = db.execute("SELECT state,seq FROM jobs WHERE id=?", (job,)).fetchone()
        if previous not in ("queued", "running"):
            return
        event = dict(eventId=str(uuid4()), jobId=job, state=state, sequence=seq+1, **detail)
        raw = json.dumps(event)
        db.execute("UPDATE jobs SET state=?,seq=?,snapshot=?,updated=? WHERE id=?",
                   (state, seq+1, raw, time.time(), job))
        db.execute("INSERT INTO outbox(id,event,due) VALUES(?,?,?)", (event["eventId"], raw, time.time()))
        return event

    def record(self, job, state, **detail):
        with self.db() as db:
            return self._record(db, job, state, detail)

    def send_pending(self, send, retries):
        with self.db() as db:
            batch = db.execute("SELECT id,event,attempts FROM outbox WHERE due<=? ORDER BY due LIMIT 32",
                               (time.time(),)).fetchall()
        for key, raw, attempts in batch:
            try:
                event = json.loads(raw)
                send(event["jobId"], "events", event)
            except OSError:
                if attempts < retries:
                    with self.db() as db:
                        db.execute("UPDATE outbox SET attempts=attempts+1,due=? WHERE id=?",
                                   (time.time()+min(60, 2**attempts), key))
                    continue
                # The latest snapshot remains available for Core reconciliation.
            with self.db() as db:
                db.execute("DELETE FROM outbox WHERE id=?", (key,))
