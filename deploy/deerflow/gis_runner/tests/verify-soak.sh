#!/usr/bin/env bash
# GIS-06. Dedicated runner + home, no deployed services or credentials.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
root=$(mktemp -d)
runner=gis7-$(openssl rand -hex 6)
cleanup() {
  docker stop -t 120 "$runner" >/dev/null 2>&1 || true
  docker run --rm --network none -v "$root:/fixture" alpine:latest rm -rf /fixture/home
  rmdir "$root"
}
trap cleanup EXIT
mkdir "$root/home"
docker run --rm -d --name "$runner" --add-host host.docker.internal:host-gateway \
  -e DEER_FLOW_PROJECT_ROOT=/app -e DEER_FLOW_HOME=/app/backend/.deer-flow -e DEER_FLOW_HOST_BASE_DIR="$root/home" \
  -e DEER_FLOW_CONFIG_PATH=/app/backend/gis-config.yaml -e DEER_FLOW_SANDBOX_HOST=host.docker.internal \
  -e DEER_FLOW_SANDBOX_CPUS=4 -e DEER_FLOW_SANDBOX_MEMORY=8g \
  -e GIS_SANDBOX_IMAGE="${GIS_SANDBOX_IMAGE:-omnifusion/gis-aio-sandbox:1.1.0}" \
  -e GIS_CONTAINER_PREFIX="$runner-sandbox" -e GIS_ENABLED=true -e GIS_REQUIRE_WORK_QUOTA=false -e GIS_RUNNER_TOKEN="$(openssl rand -hex 32)" \
  -e OMNI_CORE_CALLBACK_URL=http://127.0.0.1:18090 -v "$root/home:/app/backend/.deer-flow" \
  -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD/deploy/deerflow/gis-config.yaml:/app/backend/gis-config.yaml:ro" \
  -v "$PWD/deploy/deerflow/gis_runner:/app/backend/gis_runner:ro" \
  "${GIS_RUNNER_IMAGE:-omnifusion/gis-runner:local}" >/dev/null
docker exec -i -e GIS_SOAK_SMOKE="${GIS_SOAK_SMOKE:-false}" "$runner" python - < deploy/deerflow/gis_runner/tests/soak.py
