"""Bind a private thread directory on the dedicated GIS scratch filesystem."""
import hashlib
import os
from pathlib import Path
import stat

ROOT = Path("/app/gis-work")
CAPACITY = 30 * 1024**3


def work_root():
    host = os.getenv("GIS_WORK_HOST_ROOT")
    if not host:
        if os.getenv("GIS_ENABLED", "false").lower() == "true" and os.getenv("GIS_REQUIRE_WORK_QUOTA", "true").lower() != "false":
            raise RuntimeError("A dedicated GIS work filesystem is required")
        return None
    path = Path(host)
    if not path.is_absolute() or ".." in path.parts or "," in host or path == Path("/"):
        raise RuntimeError("Invalid GIS work mount")
    home = Path(os.environ["DEER_FLOW_HOST_BASE_DIR"])
    if path.is_relative_to(home) or home.is_relative_to(path):
        raise RuntimeError("GIS work mount and DeerFlow home must be separate")
    if not ROOT.is_mount() or ROOT.is_symlink():
        raise RuntimeError("Missing GIS work mount")
    fs = os.statvfs(ROOT)
    capacity = fs.f_blocks * fs.f_frsize
    # Account for filesystem metadata on a 30 GiB block device.
    if not CAPACITY * 0.90 <= capacity <= CAPACITY:
        raise RuntimeError("GIS work filesystem must be a dedicated 30 GiB volume")
    if int(os.getenv("GIS_MAX_CONCURRENT_JOBS", "1")) != 1:
        raise RuntimeError("A single GIS work volume requires one global slot")
    return path


class WorkVolume:
    def _get_extra_mounts(self, thread_id, *, user_id=None):
        mounts = super()._get_extra_mounts(thread_id, user_id=user_id)
        host = work_root()
        if host is None:
            return mounts
        if not thread_id or not user_id or any(m[1] == "/tmp/gis_work" for m in mounts):
            raise RuntimeError("Invalid GIS thread mount")
        key = hashlib.sha256(f"{user_id}/{thread_id}".encode()).hexdigest()
        folder = ROOT / key
        folder.mkdir(mode=0o700, exist_ok=True)
        if not stat.S_ISDIR(folder.lstat().st_mode) or folder.stat().st_dev != ROOT.stat().st_dev:
            raise RuntimeError("Invalid GIS work directory")
        os.chown(folder, -1, int(os.getenv("GIS_SANDBOX_GID", "1000")), follow_symlinks=False)
        folder.chmod(0o2770)
        return [*mounts, (str(host / key), "/tmp/gis_work", False)]
