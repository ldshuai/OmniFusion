import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from gis_runner import work_volume as work


class VolumeTest(unittest.TestCase):
    def test_closed_when_enabled_without_mount(self):
        with patch.dict(os.environ, GIS_ENABLED="true", GIS_REQUIRE_WORK_QUOTA="true", GIS_WORK_HOST_ROOT=""):
            with self.assertRaises(RuntimeError):
                work.work_root()
            with patch.dict(os.environ, GIS_ENABLED="false"):
                self.assertIsNone(work.work_root())

    def test_mount_capacity_and_scope(self):
        with patch.dict(os.environ, DEER_FLOW_HOST_BASE_DIR="/data/home", GIS_WORK_HOST_ROOT="/workspace", GIS_MAX_CONCURRENT_JOBS="1"), \
                patch.object(work, "ROOT") as root, patch.object(work.os, "statvfs") as stat:
            root.is_mount.return_value = False
            with self.assertRaises(RuntimeError):
                work.work_root()
            root.is_mount.return_value = True
            root.is_symlink.return_value = False
            for size in (0, 26, 31, 1024):
                stat.return_value = SimpleNamespace(f_blocks=size, f_frsize=1024**3)
                with self.assertRaises(RuntimeError):
                    work.work_root()
            stat.return_value = SimpleNamespace(f_blocks=30, f_frsize=1024**3)
            self.assertEqual(work.work_root(), Path("/workspace"))
            for host in ("/data", "/data/home", "/data/home/work"):
                with patch.dict(os.environ, GIS_WORK_HOST_ROOT=host), self.assertRaises(RuntimeError):
                    work.work_root()
            with patch.dict(os.environ, GIS_MAX_CONCURRENT_JOBS="2"):
                with self.assertRaises(RuntimeError):
                    work.work_root()
