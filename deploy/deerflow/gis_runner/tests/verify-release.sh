#!/usr/bin/env bash
# Repository checks by default. --full also runs isolated Docker and large I/O tests.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
case "${1:-}" in ""|--full) ;; *) echo "Usage: $0 [--full]" >&2; exit 2 ;; esac
suite=deploy/deerflow/gis_runner/tests
tmp=$(mktemp -d)
cleanup() {
  python3 -c 'import shutil,sys;shutil.rmtree(sys.argv[1])' "$tmp"
}
trap cleanup EXIT
# Never point a fixture at a deployed work volume, bucket or database.
unset GIS_SOAK_SMOKE GIS_WORK_HOST_ROOT GIS_TEST_POSTGIS GIS_TEST_QUEUE GIS_TEST_QUOTA GIS_TEST_JDBC_URL GIS_TEST_RUNNER
cp deploy/{.env.example,init-env.py} "$tmp/"
python3 "$tmp/init-env.py" --ip 192.168.50.1
for file in docker-compose.yml docker-compose.gis.yml; do
  for profile in ai full; do
    docker compose --env-file "$tmp/.env" --project-directory deploy -f "deploy/$file" --profile "$profile" config --quiet
  done
done
python3 -m unittest discover -s deploy/deerflow -p test_prepare.py
python3 -m unittest discover -s "$suite"
mkdir "$tmp/backend-core"
cp -r backend-core/{pom.xml,src} "$tmp/backend-core/"
ln -s "$PWD/shared-spatial" "$tmp/shared-spatial"
opts=()
if [[ ${GIS_TEST_OFFLINE:-false} == true ]]; then opts+=(-o); fi
"${MVN:-mvn}" "${opts[@]}" -f "$tmp/backend-core/pom.xml" test
export GIS_WEB_DIST="$tmp/web"
npm --prefix frontend-web run build -- --outDir "$GIS_WEB_DIST"
node frontend-web/tests/gis-chat.cjs
if [[ ${1:-} != --full ]]; then
  echo "Repository checks complete. Container acceptance requires --full."
  exit 0
fi
for conf in frontend-web/nginx.conf deploy/nginx/default.conf; do
  docker run --rm --network none --add-host core-service:127.0.0.1 --add-host python-service:127.0.0.1 \
    -v "$PWD/$conf:/etc/nginx/conf.d/default.conf:ro" nginx:stable-alpine nginx -t
done
bash "$suite/verify-agents.sh"
docker run --rm --network none -i "${TEST_GATEWAY_IMAGE:-omnifusion/deerflow-gateway:local}" python - < "$suite/mcp_window.py"
bash "$suite/verify-linux.sh" --gis
bash "$suite/verify-delivery.sh" "${opts[@]}" -Dtest='Gis*Test,GovernanceMcpControllerTest,ConversationStreamParserTest,WorkspaceToolAccessTest,DeerFlowSessionClientTest'
GIS_TEST_POSTGIS=true bash "$suite/verify-delivery.sh" "${opts[@]}"
python3 "$suite/verify-limits.py"
bash "$suite/verify-cgroup.sh"
python3 "$suite/verify-quota.py" "${opts[@]}"
bash "$suite/verify-soak.sh"
echo "Isolated GIS acceptance passed. No running installation was upgraded."
