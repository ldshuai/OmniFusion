#!/usr/bin/env bash
# Run on Linux Docker, using only disposable state and synthetic data.
set -euo pipefail
# Each invocation creates a complete database, object store, runner and JVM stack.
# Keep the lock through cleanup, even when different suites are launched together.
exec 9<"$0"
flock -n 9 || { echo "Another GIS delivery test is running" >&2; exit 75; }
cd "$(dirname "$0")/../../../.."
db_limits=()
store_limits=()
runner_limits=()
sandbox_memory=8g
sandbox_cpus=4
if [[ ${GIS_TEST_LOW_MEMORY:-false} == true ]]; then
  db_limits=(--memory=320m --memory-swap=320m --cpus=1)
  store_limits=(--memory=384m --memory-swap=384m --cpus=1)
  runner_limits=(--memory=448m --memory-swap=448m --cpus=1)
  sandbox_memory=1200m
  sandbox_cpus=2
  export MAVEN_OPTS="${MAVEN_OPTS:-} -Xmx448m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC"
  export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Xmx384m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC"
  set -- "$@" -DforkCount=1 -DreuseForks=true
fi
root=$(mktemp -d)
prefix="gis4-$(openssl rand -hex 5)"
bridge=$(docker network inspect bridge --format '{{(index .IPAM.Config 0).Gateway}}')
port() { docker port "$prefix-$1" "$2" | cut -d: -f2; }
cleanup() {
  docker stop -t 120 "$prefix-runner" >/dev/null 2>&1 || true
  # Only collect containers created by this isolated test instance.
  local ids
  mapfile -t ids < <(docker ps -q --filter "name=^/${prefix}-sandbox-")
  if (( ${#ids[@]} )); then
    docker stop -t 15 "${ids[@]}" >/dev/null
    echo 'Runner shutdown left sandbox containers' >&2
  fi
  docker stop "$prefix-spatial" >/dev/null 2>&1 || true
  docker stop "$prefix-db" "$prefix-minio" >/dev/null 2>&1 || true
  # The Runner owns its SQLite directory. Limit cleanup to the generated test home.
  docker run --rm --network none -v "$root/home:/fixture" alpine:latest sh -ec 'find /fixture -mindepth 1 -delete'
  python3 -c 'import shutil,sys; shutil.rmtree(sys.argv[1])' "$root"
  if (( ${#ids[@]} )); then exit 1; fi
}
mkdir -p "$root"/{home,shape,backend-core}
trap cleanup EXIT
runner_config="$PWD/deploy/deerflow/gis-config.yaml"
if [[ ${GIS_TEST_LOW_MEMORY:-false} == true ]]; then
  # Evict the previous thread's idle sandbox before creating another one.
  # Do not modify the deployment config or change the Runner's job queue.
  sed '/^sandbox:$/a\  replicas: 1' "$runner_config" > "$root/gis-config.yaml"
  runner_config="$root/gis-config.yaml"
fi
cp -r backend-core/{pom.xml,src} "$root/backend-core/"
ln -s "$PWD/shared-spatial" "$root/shared-spatial"
cat >"$root/fixture.geojson" <<'JSON'
{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"label":"A"},"geometry":{"type":"Point","coordinates":[116.4,39.9]}},{"type":"Feature","properties":{"label":"B"},"geometry":{"type":"Point","coordinates":[117,40]}}]}
JSON
ogr2ogr -f 'ESRI Shapefile' "$root/shape/sites.shp" "$root/fixture.geojson" -a_srs EPSG:4326
export GIS_TEST_ROOT="$root" GIS_TEST_WAIT_RECYCLE=true
GIS_TEST_PASSWORD=$(openssl rand -hex 24)
GIS_TEST_TOKEN=$(openssl rand -hex 32)
export GIS_TEST_PASSWORD GIS_TEST_TOKEN
docker run --rm -d "${db_limits[@]}" --name "$prefix-db" -e POSTGRES_PASSWORD="$GIS_TEST_PASSWORD" \
  -p 127.0.0.1::5432 postgis/postgis:17-3.5
docker run --rm -d "${store_limits[@]}" --name "$prefix-minio" -e MINIO_ROOT_USER=gischeck -e MINIO_ROOT_PASSWORD="$GIS_TEST_PASSWORD" \
  -p "$bridge"::9000 "${GIS_TEST_MINIO_IMAGE:-minio/minio:latest}" server /data
if [[ ${GIS_TEST_POSTGIS:-false} == true ]]; then
  GIS_TEST_DB_MARKER=$(openssl rand -hex 16)
  export GIS_TEST_DB_MARKER
  export GIS_TEST_DB_SECRET="${GIS_TEST_DB_MARKER} @:/?#%+=&'\\中文"
  docker run --rm -d "${db_limits[@]}" --name "$prefix-spatial" -e POSTGRES_PASSWORD="$GIS_TEST_PASSWORD" \
    -e GIS_TEST_DB_SECRET -e POSTGRES_DB=spatial -p "$bridge"::5432 postgis/postgis:17-3.5
  export GIS_TEST_DB_ENDPOINT="$bridge:$(port spatial 5432)"
  for ((i=0;i<60;i++)); do
    if docker exec "$prefix-spatial" pg_isready -h 127.0.0.1 -d spatial -U postgres >/dev/null; then break; fi
    sleep 1
  done
  docker exec -i "$prefix-spatial" psql -Xq -U postgres -d spatial -v ON_ERROR_STOP=1 <<'SQL'
\getenv secret GIS_TEST_DB_SECRET
CREATE ROLE reader LOGIN PASSWORD :'secret';
CREATE ROLE writer LOGIN PASSWORD :'secret';
CREATE SCHEMA sample;
CREATE SCHEMA analysis AUTHORIZATION writer;
CREATE TABLE sample.sites(id integer PRIMARY KEY, geom geometry(Point,3857) NOT NULL);
INSERT INTO sample.sites SELECT i,ST_SetSRID(ST_Point(i*100,i*100),3857) FROM generate_series(1,3) i;
GRANT USAGE ON SCHEMA sample TO reader,writer;
GRANT SELECT ON sample.sites TO reader,writer;
SQL
fi
callback=$(python3 -c 'import socket,sys; s=socket.socket(); s.bind((sys.argv[1],0)); print(s.getsockname()[1])' "$bridge")
export GIS_TEST_CALLBACK="http://$bridge:$callback"
work_mount=(-e GIS_REQUIRE_WORK_QUOTA=false)
if [[ -n ${GIS_WORK_HOST_ROOT:-} ]]; then
  work_mount=(-e GIS_WORK_HOST_ROOT -e GIS_REQUIRE_WORK_QUOTA=true --mount "type=bind,src=$GIS_WORK_HOST_ROOT,dst=/app/gis-work")
fi
docker run --rm -d "${runner_limits[@]}" "${work_mount[@]}" --name "$prefix-runner" --add-host host.docker.internal:host-gateway -p 127.0.0.1::8090 \
  -e DEER_FLOW_PROJECT_ROOT=/app -e DEER_FLOW_HOME=/app/backend/.deer-flow -e DEER_FLOW_HOST_BASE_DIR="$root/home" \
  -e DEER_FLOW_CONFIG_PATH=/app/backend/gis-config.yaml -e DEER_FLOW_SANDBOX_HOST=host.docker.internal \
  -e DEER_FLOW_SANDBOX_CPUS="$sandbox_cpus" -e DEER_FLOW_SANDBOX_MEMORY="$sandbox_memory" -e GIS_SANDBOX_IMAGE="${GIS_SANDBOX_IMAGE:-omnifusion/gis-aio-sandbox:1.1.0}" \
  -e GIS_CONTAINER_PREFIX="$prefix-sandbox" -e GIS_ENABLED=true -e GIS_RUNNER_TOKEN="$GIS_TEST_TOKEN" \
  -e OMNI_CORE_CALLBACK_URL="$GIS_TEST_CALLBACK" -v "$root/home:/app/backend/.deer-flow" \
  -v /var/run/docker.sock:/var/run/docker.sock -v "$runner_config:/app/backend/gis-config.yaml:ro" \
  "${GIS_RUNNER_IMAGE:-omnifusion/gis-runner:local}"
export GIS_TEST_RUNNER="http://127.0.0.1:$(port runner 8090)"
export GIS_TEST_JDBC_URL="jdbc:postgresql://127.0.0.1:$(port db 5432)/postgres"
export GIS_TEST_MINIO="http://$bridge:$(port minio 9000)"
for ((i=0;i<90;i++)); do
  if curl --noproxy '*' -fs "$GIS_TEST_RUNNER/health/ready" >/dev/null; then break; fi
  sleep 1
done
curl --noproxy '*' -fsS "$GIS_TEST_RUNNER/health/ready"
if [[ ${GIS_TEST_QUEUE:-false} == true ]]; then
  "${MVN:-mvn}" -f "$root/backend-core/pom.xml" test -Dtest='GisPostgresTest#realQueueAndFailure+realLostWait' "$@"
  echo "GIS phase 7 queue passed"
  exit 0
fi
if [[ ${GIS_TEST_POSTGIS:-false} == true ]]; then
  status=0
  "${MVN:-mvn}" -f "$root/backend-core/pom.xml" test -Dtest='GisPostgresTest#realPostgis' "$@" >"$root/test.log" 2>&1 || status=$?
  docker logs "$prefix-runner" >"$root/runner.log" 2>&1
  docker logs "$prefix-spatial" >"$root/spatial.log" 2>&1
  for container in $(docker ps -q --filter "name=^/${prefix}-sandbox-"); do
    docker logs "$container" >"$root/sandbox-$container.log" 2>&1
  done
  if grep -qF "$GIS_TEST_DB_MARKER" "$root"/*.log; then echo "Credential marker in logs" >&2; exit 1; fi
  tail -35 "$root/test.log"
  if [[ $status == 0 ]]; then echo "GIS phase 6 PostGIS passed"; fi
  exit "$status"
fi
(
  while [[ -d "$root" && ! -e "$root/published" ]]; do sleep 0.25; done
  [[ -e "$root/published" ]] || exit 1
  docker stop -t 30 "$prefix-runner" >/dev/null
  [[ -z $(docker ps -aq --filter "name=^/${prefix}-sandbox-") ]]
  # The fixture is now quiescent. Restore into a separate DB and an isolated home.
  schema=$(docker exec "$prefix-db" psql -U postgres -Atc "SELECT nspname FROM pg_namespace WHERE nspname ~ '^gis_[0-9a-f]{32}$'")
  [[ $schema =~ ^gis_[0-9a-f]{32}$ ]]
  docker exec "$prefix-db" pg_dump -U postgres -Fc -n "$schema" postgres > "$root/fixture.dump"
  docker exec "$prefix-db" createdb -U postgres recovered
  docker exec -i "$prefix-db" pg_restore --exit-on-error -U postgres -d recovered < "$root/fixture.dump"
  restored=$(docker exec "$prefix-db" psql -U postgres -d recovered -Atc "
    SELECT count(DISTINCT j.job_id),count(DISTINCT p.artifact_id),count(DISTINCT m.id),max(jsonb_array_length(m.artifacts))
    FROM $schema.ai_gis_job j JOIN $schema.ai_message m ON m.id=j.message_id
    JOIN $schema.ai_gis_artifact a ON a.job_id=j.job_id JOIN $schema.ai_gis_publication p USING(artifact_id)
    WHERE j.delivery_state='delivered'")
  [[ $restored == '1|2|1|2' ]]
  docker run --rm --network none -v "$root/home:/source:ro" --tmpfs /restore:size=128m alpine:latest sh -ec '
    cd /source
    tar cf - . | tar xf - -C /restore
    test -s /restore/gis-runner/jobs.sqlite
    diff -qr /source /restore
  '
  echo "Temporary database and home restore verified ($restored)"
  touch "$root/recycled"
) &
monitor=$!
"${MVN:-mvn}" -f "$root/backend-core/pom.xml" test -Dtest='Gis*Test,GovernanceMcpControllerTest,ConversationStreamParserTest' "$@"
[[ -f "$root/recycled" ]]
wait "$monitor"
ogrinfo -ro -al "$root/sites.gpkg" >"$root/verify.txt"
grep -F 'Feature Count: 2' "$root/verify.txt"
grep -F 'ID["EPSG",3857]' "$root/verify.txt"
python3 - "$root/verify.txt" <<'PY'
import re, sys
points = re.findall(r'POINT \(([\d.]+) ([\d.]+)\)',open(sys.argv[1]).read())
assert len(points)==2
x,y=map(float,points[0])
assert abs(x-12957588.728337)<0.01 and abs(y-4851421.175183)<0.01
PY
sha256sum "$root"/{shape/sites.shp,sites.gpkg,report.json}
echo "GIS phase 4 delivery passed"
