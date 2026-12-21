#!/usr/bin/env bash
# Usage: deploy/with-test-services.sh kafka elasticsearch -- command args...
set -euo pipefail
project_dir=$(cd "$(dirname "$0")" && pwd)
services=()
while (($#)) && [[ $1 != -- ]]; do
  case "$1" in
    kafka|elasticsearch) services+=("$1"); shift ;;
    *) echo 'Expected kafka or elasticsearch' >&2; exit 2 ;;
  esac
done
(("${#services[@]}" && $# >= 2)) || { echo 'Usage: with-test-services.sh kafka [elasticsearch] -- command ...' >&2; exit 2; }
shift
exec 9<"$project_dir/with-test-services.sh"
flock -x 9
started=()
cleanup() {
  if (("${#started[@]}")); then docker stop "${started[@]}" >/dev/null; fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
for svc in "${services[@]}"; do
  container="dc-$svc"
  if ! docker container inspect "$container" >/dev/null 2>&1; then
    docker compose --env-file /dev/null -p deploy -f "$project_dir/compose.local.yml" create --no-build --pull never "$svc"
  fi
  if [[ $(docker inspect -f '{{.State.Running}}' "$container") != true ]]; then
    started+=("$container")
    docker start "$container" >/dev/null
  fi
  deadline=$((SECONDS+180))
  until [[ $(docker inspect -f '{{.State.Health.Status}}' "$container") == healthy ]]; do
    if ((SECONDS >= deadline)); then echo "$container startup timeout" >&2; exit 1; fi
    sleep 2
  done
done
"$@"
