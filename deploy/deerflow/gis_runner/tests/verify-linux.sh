#!/usr/bin/env bash
# Integration test for prebuilt local images. No production credentials or ports.
set -euo pipefail
cd "$(dirname "$0")/../../.."
case "${1:-}" in
  "") phase=1; export GIS_SANDBOX_IMAGE=${GIS_SANDBOX_IMAGE:-enterprise-public-cn-beijing.cr.volces.com/vefaas-public/all-in-one-sandbox:1.11.0} ;;
  --gis) phase=2; export GIS_SANDBOX_IMAGE=${GIS_SANDBOX_IMAGE:-omnifusion/gis-aio-sandbox:1.1.0} ;;
  --jobs) phase=3; export GIS_ENABLED=true GIS_REQUIRE_WORK_QUOTA=false OMNI_CORE_CALLBACK_URL=http://127.0.0.1:18090
          export GIS_SANDBOX_IMAGE=${GIS_SANDBOX_IMAGE:-omnifusion/gis-aio-sandbox:1.1.0} ;;
  *) echo "Usage: $0 [--gis|--jobs]" >&2; exit 2 ;;
esac
root=$(mktemp -d)
id=$(cat /proc/sys/kernel/random/uuid)
project="gischeck-${id:0:8}"
volume="${project}-source"
export DEER_FLOW_HOST_BASE_DIR="$root/home"
export GIS_RUNNER_IMAGE=${GIS_RUNNER_IMAGE:-omnifusion/gis-runner:local}
gateway=${TEST_GATEWAY_IMAGE:-omnifusion/deerflow-gateway:local}
core=${TEST_CORE_IMAGE:-omnifusion/core-service:local}
compose() {
  docker compose --env-file "$root/.env" -p "$project" -f docker-compose.gis.yml --profile ai "$@"
}
cleanup() {
  compose down || true
  docker volume rm "$volume" >/dev/null || true
  # Only the temporary home created for this test contains container-owned files.
  if [[ -d $root/home ]]; then
    docker run --rm --network none -v "$root:/fixture" alpine:latest rm -rf /fixture/home
  fi
  rm -f "$root/.env" "$root/.env.example" "$root/init-env.py"
  rmdir "$root"
}
cp .env.example init-env.py "$root/"
python3 "$root/init-env.py" --ip 192.168.50.1
trap cleanup EXIT
docker volume create "$volume" >/dev/null
gateway_probe() {
  docker run --rm -i --network none -v "$1:/app/backend/.deer-flow$2" \
    -v "$PWD/deerflow/config.yaml:/app/backend/config.yaml:ro" \
    -e DEER_FLOW_HOME=/app/backend/.deer-flow -e DEER_FLOW_CONFIG_PATH=/app/backend/config.yaml \
    -v "$PWD/../integration/deerflow/agents/skills/omni-file/SKILL.md:/fixture/SKILL.md:ro" \
    -v "$PWD/deerflow/omnifusion_ai:/opt/omnifusion_ai:ro" -e PYTHONPATH=/opt:/app/backend \
    -e SQL_SANDBOX_IMAGE=fixture -e SQL_CONTAINER_PREFIX=fixture-sql -e SQL_ANALYST_ENABLED=false \
    -e GIS_TEST_ID="$id" -e DEEPSEEK_API_KEY=test-only "$gateway" python - "$3" <<'PY'
import os, sqlite3, sys
from pathlib import Path
from deerflow.config.app_config import get_app_config
from omnifusion_ai.hybrid_sandbox import HybridLocalAioSandboxProvider
assert get_app_config().sandbox.use.endswith("HybridLocalAioSandboxProvider")
home = Path("/app/backend/.deer-flow")
if sys.argv[1] == "seed":
    (home / ".marker").write_text("baseline")
    (home / "data").mkdir()
    with sqlite3.connect(home / "data/test.db") as db:
        db.execute("CREATE TABLE history (message TEXT)")
        db.execute("INSERT INTO history VALUES ('fixture')")
if sys.argv[1] == "verify":
    user = os.environ["GIS_TEST_ID"]
    thread = "omni-" + user
    skills = home / "users" / user / "skills/custom/omni-file"
    skills.mkdir(parents=True)
    skill = Path("/fixture/SKILL.md").read_text()
    (skills / "SKILL.md").write_text(skill)
    provider = HybridLocalAioSandboxProvider()
    key = provider.acquire(thread, user_id=user)
    try:
        sandbox = provider.get(key)
        assert "omni-file" in sandbox.read_file("/mnt/skills/custom/omni-file/SKILL.md")
        workspace = home / "users" / user / "threads" / thread / "user-data/workspace"
        (workspace / "sample.txt").write_text("phase1")
        assert sandbox.list_dir("/mnt/user-data/workspace")
        assert "phase1" in sandbox.read_file("/mnt/user-data/workspace/sample.txt")
    finally:
        provider.release(key)
        provider.shutdown()
assert (home / ".marker").read_text() == "baseline"
with sqlite3.connect(f"file:{home}/data/test.db?mode=ro", uri=True) as db:
    assert db.execute("SELECT message FROM history").fetchone() == ("fixture",)
PY
}
gateway_probe "$volume" "" seed
bash deerflow/migrate-gis-home.sh "$volume" "$root/home"
compose up --no-build --pull never --no-deps -d --wait --wait-timeout 90 gis-runner
gateway_probe "$root/home" "" verify
[[ -z $(docker ps -aq --filter "name=^/${project}-gis-sandbox-") ]]
core_probe() {
  docker run --rm --network none --entrypoint sh -v "$root/home:/app/deerflow-home" \
    -e phase="$phase" -e id="$id" -e gid="${GIS_TEST_GID:-1000}" "$core" -ec "$1"
}
core_probe '
  d=/app/deerflow-home/users/$id/threads/omni-$id/user-data
  mkdir -p "$d/workspace/.gis-context/$id" "$d/outputs/$id"
  cd "$d"
  umask 027
  printf "{\"test\":true}" >workspace/.gis-context/$id/files.json
  if test "$phase" -ge 2; then
    printf "{\"items\":[]}" >workspace/.gis-context/$id/files.json
    printf "{\"datasources\":[{\"id\":8,\"ds_type\":\"POSTGRESQL\",\"gdal_dsn\":\"PG:mock\"}]}" >workspace/.gis-context/$id/datasources.json
  fi
  chgrp -R "$gid" workspace/.gis-context outputs
  chmod 0770 workspace/.gis-context workspace/.gis-context/$id
  chmod 0640 workspace/.gis-context/$id/*.json
  chmod 2770 outputs outputs/$id
'
# Distinct prefix keeps the test process independent from the idle service.
if [[ $phase == 3 ]]; then
  compose exec -T -e GIS_TEST_ID="$id" -e GIS_TEST_DELAY="${GIS_TEST_DELAY:-25}" gis-runner python - < deerflow/gis_runner/tests/live_job.py
elif [[ $phase == 2 ]]; then
  compose exec -T -e GIS_CONTAINER_PREFIX="$project-probe" -e GIS_TEST_ID="$id" \
    gis-runner python -c '
import os, sys
from deerflow.community.aio_sandbox import AioSandboxProvider
from gis_runner.execution import execute
job = os.environ["GIS_TEST_ID"]
provider = AioSandboxProvider()
try:
    result = execute(provider, user_id=job, thread_id="omni-"+job, job_id=job,
                     script=sys.stdin.read(), timeout=180)
    print(result)
    assert result["execution_state"] == "succeeded"
    assert {entry["path"] for entry in result["outputs"]} == {
        "sites.gpkg", "classes.tif", "map.png", "map.pdf", "report.json", "probe.txt"}
finally:
    provider.shutdown()
' < deerflow/gis_runner/tests/fixture.sh
else
compose exec -T -e GIS_CONTAINER_PREFIX="$project-probe" -e GIS_TEST_ID="$id" \
  gis-runner python - < deerflow/gis_runner/tests/smoke.py
fi
core_probe '
  cd /app/deerflow-home/users/$id/threads/omni-$id/user-data
  test "$(cat outputs/$id/probe.txt)" = gis-ok
  test ! -e workspace/.gis-context/$id
'
[[ -z $(docker ps -aq --filter "name=^/${project}-probe-") ]]
gateway_probe "$volume" ":ro" rollback
echo "GIS phase $phase integration passed"
