"""Fetch only the exact package files listed in the signed-index-derived lock."""
import hashlib
import os
import subprocess
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

mirror = os.environ.get("UBUNTU_MIRROR", "https://archive.ubuntu.com/ubuntu")
sources = [mirror, "https://mirrors.aliyun.com/ubuntu", "https://snapshot.ubuntu.com/ubuntu/20261224T000000Z"]


def fetch(line):
    digest, path = line.split()
    target = Path(path).name
    for source in dict.fromkeys(sources):
        if Path(target).exists() and hashlib.sha256(Path(target).read_bytes()).hexdigest() == digest:
            return
        url = source.rstrip("/") + "/" + path
        if subprocess.call(["curl", "-fsSL", "--connect-timeout", "15", "--max-time", "240",
                            "--retry", "2", "-o", target, url]) == 0:
            if hashlib.sha256(Path(target).read_bytes()).hexdigest() == digest:
                return
        print("Failed mirror:", url, flush=True)
    raise RuntimeError(path)


if __name__ == "__main__":
    entries = Path(__file__).with_name("ubuntu.lock").read_text().splitlines()
    with ThreadPoolExecutor(max_workers=12) as pool:
        list(pool.map(fetch, entries))
