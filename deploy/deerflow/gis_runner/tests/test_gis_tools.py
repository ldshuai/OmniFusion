import json
import os
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import sys
import tempfile
from threading import Thread
import unittest
from unittest.mock import patch
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "gis-tools"))
sys.path.insert(0, str(ROOT))
import gis_job as gis
from gis_runner.execution import check_receipt


class Fixture(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200 if self.path == "/file" else 403)
        self.end_headers()
        self.wfile.write(b"data")

    def log_message(self, *args):
        pass


class JobTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.job = str(uuid4())
        for change in (patch.object(gis, "USER_DATA", self.root / "user"),
                       patch.object(gis, "WORK_ROOT", self.root / "work"),
                       patch.dict(os.environ, GIS_JOB_ID=self.job)):
            change.start()
            self.addCleanup(change.stop)
        self.context, self.work, self.out = gis.job_dirs()
        self.context.mkdir(parents=True)
        self.files = self.context / "files.json"
        self.files.write_text('{"items":[]}')
        self.item = dict(group="北京.gdb", relative_path="子目录/a.gdbtable", size_bytes=4,
                         download_url="http://invalid.invalid/file")

    def test_download_and_size(self):
        server = ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
        self.addCleanup(server.server_close)
        Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_port}/file"
        for size in (3, 5, 4):
            self.files.write_text(json.dumps({"items": [dict(self.item, download_url=url, size_bytes=size)]}))
            if size != 4:
                with self.assertRaises(ValueError):
                    gis.fetch(2)
                self.assertFalse((self.work / "inputs").exists())
        self.assertEqual(gis.fetch(2), {"files": 1, "bytes": 4})
        self.assertEqual((self.work / "inputs/北京.gdb/子目录/a.gdbtable").read_bytes(), b"data")
        with self.assertRaises(FileExistsError):
            gis.fetch(2)

    def test_before_network(self):
        for items in ([self.item, self.item], [dict(self.item, group="..")],
                      [dict(self.item, relative_path="/outside")], [dict(self.item, relative_path="../escape")],
                      [dict(self.item, size_bytes=gis.MAX_BYTES+1)], [self.item]*2001):
            self.files.write_text(json.dumps({"items": items}))
            with self.assertRaises(ValueError):
                gis.fetch(1)

    def test_isolation(self):
        other = self.context.parent / str(uuid4())
        other.mkdir()
        gis.fetch(1)
        gis.cleanup(True)
        self.assertTrue(self.work.exists())
        gis.cleanup()
        self.assertTrue(other.exists())
        self.assertFalse(self.work.exists())
        self.context.symlink_to(other)
        with self.assertRaises(ValueError):
            gis.cleanup()
        self.assertTrue(other.exists())
        for name in ("", "..", "/tmp", self.job.upper()):
            with patch.dict(os.environ, GIS_JOB_ID=name), self.assertRaises(ValueError):
                gis.cleanup()

    def test_source(self):
        source = {"id": 8, "ds_type": "POSTGRESQL", "gdal_dsn": "PG:test",
                  "psycopg_dsn": "dbname=test", "sqlalchemy_url": "mock"}
        (self.context / "datasources.json").write_text(json.dumps({"datasources": [source]}))
        for fmt, key in (("gdal", "gdal_dsn"), ("psycopg", "psycopg_dsn"), ("sqlalchemy", "sqlalchemy_url")):
            self.assertEqual(gis.datasource(8, fmt), source[key])
        self.assertEqual(json.loads(gis.datasource(8, "json")), source)
        with self.assertRaises(ValueError):
            gis.datasource(1, "json")

    def test_collect_and_verify(self):
        gis.run("""echo '{"validationPassed":true}' > results/report.json
printf good > results/data.txt""")
        receipt = (self.work / "execution.json").read_text()
        def state():
            return check_receipt(self.job, receipt, self.out)["execution_state"]
        self.assertEqual(state(), "succeeded")
        self.assertFalse((self.out / "execution.json").exists())
        self.assertFalse(self.context.exists())
        (self.out / "data.txt").write_text("evil")
        self.assertEqual(state(), "unknown")
        (self.out / "data.txt").unlink()
        self.assertEqual(state(), "unknown")
        for malformed in ("", "Error: not found", "{}", receipt.replace(self.job, str(uuid4()))):
            self.assertEqual(check_receipt(self.job, malformed, self.out)["execution_state"], "unknown")

    def test_failed_exit(self):
        gis.run("exit 17")
        raw = (self.work / "execution.json").read_text()
        self.assertEqual(json.loads(raw)["exitCode"], 17)
        self.assertEqual(check_receipt(self.job, raw, self.out)["execution_state"], "failed")

    def test_reject_link(self):
        gis.run("""echo '{"validationPassed":true}' > results/report.json
ln -s /etc/hosts results/file""")
        self.assertFalse(json.loads((self.work / "execution.json").read_text())["success"])

    def test_db_only(self):
        self.files.unlink()
        (self.context / "datasources.json").write_text('{"datasources":[]}')
        gis.run("""test -d inputs
echo '{"validationPassed":true}' > results/report.json""")
        self.assertTrue(json.loads((self.work / "execution.json").read_text())["success"])

    def test_invalid_report(self):
        gis.run("""echo '{"validationPassed":false}' > results/report.json""")
        self.assertFalse(json.loads((self.work / "execution.json").read_text())["success"])
        self.assertFalse(self.out.exists())

    def test_protected_output(self):
        self.out.mkdir(parents=True)
        (self.out / "existing.txt").write_text("original")
        gis.run("""echo '{"validationPassed":true}' > results/report.json""")
        self.assertFalse(json.loads((self.work / "execution.json").read_text())["success"])
        self.assertEqual((self.out / "existing.txt").read_text(), "original")

    def test_database_receipt_does_not_publish_secrets(self):
        secret = str(uuid4()) + " @'\\"
        protected = gis.protected_values([{"password": secret}])
        for value in protected:
            with self.assertRaises(ValueError):
                gis.check_disclosure({"nested": ["password=" + value]}, protected)
        (self.context / "datasources.json").write_text(json.dumps({"datasources": [{"password": secret}]}))
        report = json.dumps({"validationPassed": True, "details": [secret]})
        import shlex
        gis.run("printf %s " + shlex.quote(report) + " > results/report.json")
        raw = (self.work / "execution.json").read_text()
        self.assertNotIn(secret[:16], raw)
        self.assertFalse(json.loads(raw)["success"])
        self.assertFalse((self.out / "report.json").exists())

    def test_write_without_verified_report_withholds_ready_signal(self):
        (self.context / "datasources.json").write_text('{"datasources":[{"write":true}]}')
        with self.assertRaisesRegex(ValueError, "unconfirmed"):
            gis.run("exit 9")
        self.assertFalse(self.context.exists())
