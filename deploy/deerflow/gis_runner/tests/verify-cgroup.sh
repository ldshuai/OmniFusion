#!/usr/bin/env bash
# Scaled fault injection, no host-wide pressure. The soak test separately checks the full limits.
set -euo pipefail
name=gis7-limits-$(openssl rand -hex 6)
image=${GIS_SANDBOX_IMAGE:-omnifusion/gis-aio-sandbox:1.1.0}
cleanup() { docker container rm "$name" >/dev/null 2>&1 || true; }
trap cleanup EXIT
status=0
docker run -i --name "$name" --network none --memory 128m --memory-swap 128m --cpus 0.25 \
  --entrypoint /opt/gis/bin/python "$image" - <<'PY' || status=$?
import time
from pathlib import Path
def throttled():
    return int(dict(row.split() for row in Path("/sys/fs/cgroup/cpu.stat").read_text().splitlines())["nr_throttled"])
start = throttled()
end = time.monotonic() + 2
while time.monotonic() < end:
    pass
count = throttled()-start
print("CPU throttle intervals", count, flush=True)
assert count > 0
bytearray(192*1024**2)
PY
test "$status" = 137
test "$(docker inspect -f '{{.State.OOMKilled}}' "$name")" = true
echo "128 MiB isolated cgroup OOM verified"
