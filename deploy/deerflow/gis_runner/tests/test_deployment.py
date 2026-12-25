"""Deployment checks use generated test credentials, never the working .env."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

DEPLOY = Path(__file__).resolve().parents[3]


class Deployment(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.env = self.root / ".env"
        for name in (".env.example", "init-env.py", "upgrade-env.py"):
            shutil.copy(DEPLOY / name, self.root)
        subprocess.run([sys.executable, self.root / "init-env.py", "--ip", "192.168.50.1"], check=True)

    def config(self, filename, profile="ai"):
        result = subprocess.check_output(
            ["docker", "compose", "--env-file", str(self.env), "-p", "gischeck",
             "-f", filename, "config", "--format", "json"],
            cwd=DEPLOY, env={"PATH": os.environ["PATH"], "COMPOSE_PROFILES": profile},
        )
        return json.loads(result)["services"]

    def test_upgrade_preserves_secrets(self):
        old = self.env.read_text().splitlines()
        self.env.write_text("\n".join(line for line in old if not line.startswith(
            ("GIS_RUNNER_TOKEN=", "DEER_FLOW_HOST_BASE_DIR="))) + "\n")
        cmd = [sys.executable, self.root / "upgrade-env.py"]
        subprocess.run(cmd, check=True)
        upgraded = self.env.read_text()
        self.assertIn("DEER_FLOW_HOST_BASE_DIR=/", upgraded)
        self.assertRegex(upgraded, r"GIS_RUNNER_TOKEN=[0-9a-f]{64}")
        subprocess.run(cmd, check=True)
        self.assertTrue(self.env.read_text() == upgraded)

    def test_gis_opt_in(self):
        for profile in ("ai", "full"):
            services = self.config("docker-compose.gis.yml", profile)
            for name in ("core-service", "deerflow-gateway", "gis-runner"):
                mounts = services[name]["volumes"]
                home = [v for v in mounts if v["target"] in
                        ("/app/deerflow-home", "/app/backend/.deer-flow")]
                self.assertEqual(len(home), 1)
                self.assertEqual(home[0]["source"], "/opt/omnifusion/runtime/deerflow-home")
                self.assertFalse(home[0]["bind"]["create_host_path"])
                self.assertEqual(any(v["target"] == "/var/run/docker.sock" for v in mounts),
                                 name == "gis-runner")
            self.assertEqual(services["core-service"]["environment"]["GIS_DB_ENDPOINTS"],
                             "postgres:5432=192.168.50.1:15432")
            runner = services["gis-runner"]
            self.assertFalse(runner.get("ports"))
            self.assertEqual(services["core-service"]["environment"]["GIS_READ_ONLY_DATASOURCE_IDS"], "")
            self.assertEqual(runner["environment"]["GIS_WORK_HOST_ROOT"], "")
            self.assertEqual(runner["environment"]["GIS_REQUIRE_WORK_QUOTA"], "true")
            self.assertEqual(runner["environment"]["GIS_JOB_HEARTBEAT_SECONDS"], "30")
            self.assertEqual(runner["environment"]["GIS_PROVIDER_KEEPALIVE_SECONDS"], "60")
            self.assertEqual(runner["environment"]["GIS_CALLBACK_RETRY_MAX"], "5")
            self.assertEqual(services["core-service"]["environment"]["GIS_INLINE_WAIT_SECONDS"], "20")
            self.assertEqual(services["core-service"]["environment"]["GIS_RECONCILE_INTERVAL_SECONDS"], "60")
            self.assertEqual(runner["environment"]["GIS_CONTAINER_PREFIX"], "gischeck-gis-sandbox")
            self.assertTrue(runner["environment"]["GIS_RUNNER_TOKEN"] ==
                            services["core-service"]["environment"]["GIS_RUNNER_TOKEN"])

    def test_explicit_work_mount_only_in_runner(self):
        self.env.write_text(self.env.read_text().replace("GIS_WORK_HOST_ROOT=\n","GIS_WORK_HOST_ROOT=/mnt/gis-work\n"))
        services = self.config("docker-compose.gis.yml")
        self.assertEqual([key for key, service in services.items()
                          if any(v.get("source")=="/mnt/gis-work" for v in service.get("volumes", []))], ["gis-runner"])
        work, = [v for v in services["gis-runner"]["volumes"] if v["target"] == "/app/gis-work"]
        self.assertFalse(work["bind"]["create_host_path"])

    def test_default_install_needs_no_gis_settings(self):
        self.env.write_text("\n".join(line for line in self.env.read_text().splitlines()
                                      if not line.startswith(("GIS_", "DEER_FLOW_HOST_BASE_DIR="))))
        for profile in ("", "ai"):
            services = self.config("docker-compose.yml", profile)
            self.assertNotIn("gis-runner", services)
            self.assertNotIn("GIS_RUNNER_TOKEN", services["core-service"]["environment"])
            if profile:
                self.assertIn("df_home", [v["source"] for v in services["deerflow-gateway"]["volumes"]])
