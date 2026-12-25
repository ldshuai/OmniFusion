"""Linux-only isolated test: own temporary sparse file, no existing devices or sudo."""
from pathlib import Path
import os
import re
import subprocess
import sys
import tempfile


def command(*args):
    return subprocess.check_output(args, text=True, env=dict(os.environ, LC_ALL="C")).strip()


def verify():
    # Only format our newly created ordinary file. Never format a block device.
    with tempfile.TemporaryDirectory(dir=os.getenv("GIS_LIMIT_TEST_PARENT", ".")) as temp:
        image = Path(temp).resolve() / "gis.ext4"
        with image.open("xb") as file:
            file.truncate(30 * 1024**3)
        command("mkfs.ext4", "-q", "-m", "0", "-E", f"root_owner={os.getuid()}:{os.getgid()}", str(image))
        result = command("udisksctl", "loop-setup", "--no-user-interaction", "--file", str(image))
        loop = re.search(r"/dev/loop[0-9]+", result).group()
        try:
            command("udisksctl", "mount", "--no-user-interaction", "--block-device", loop)
            mount = command("findmnt", "-n", "-o", "TARGET", "--source", loop)
            assert Path(mount).is_mount()
            info = os.statvfs(mount)
            print("ext4 raw bytes", image.stat().st_size, "data bytes", info.f_blocks * info.f_frsize, flush=True)
            env = dict(os.environ, GIS_WORK_HOST_ROOT=mount, GIS_TEST_QUEUE="true", GIS_TEST_QUOTA="true",
                       GIS_TEST_POSTGIS="false")
            subprocess.run(["bash", str(Path(__file__).with_name("verify-delivery.sh")), *sys.argv[1:]],
                           env=env, check=True)
            folders = [p for p in Path(mount).iterdir() if re.fullmatch("[0-9a-f]{64}", p.name)]
            assert len(folders) == 4
            print("GIS private thread work directories", len(folders))
        finally:
            if subprocess.run(["findmnt", "-n", "--source", loop], stdout=subprocess.DEVNULL).returncode == 0:
                command("udisksctl", "unmount", "--no-user-interaction", "--block-device", loop)
            command("udisksctl", "loop-delete", "--no-user-interaction", "--block-device", loop)


if __name__ == "__main__":
    verify()
