#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"

# 同一套部署同时双击或重试时，串行完成两个初始化阶段。
exec 9<"${BASH_SOURCE[0]##*/}"
flock -x 9
# 旧版服务独立于新版 omnifusion，禁止继承新版的项目名、凭据和配置。
export COMPOSE_PROJECT_NAME=deploy COMPOSE_DISABLE_ENV_FILE=1
case "${1:-}" in
  "") export COMPOSE_FILE="$PWD/compose.local.yml" ;;
  --offline) export COMPOSE_FILE="$PWD/compose.offline.local.yml" ;;
  *) echo "用法: bash start.sh [--offline]" >&2; exit 2 ;;
esac
docker info >/dev/null
docker compose version >/dev/null

platform=$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}')
if [[ "$platform" != "linux/amd64" ]]; then
  echo "此离线包适用于 linux/amd64，当前 Docker 服务端为 $platform。" >&2
  exit 1
fi

# 本机已部署的容器保留原有配置和匿名卷，离线包不会覆盖它们。
if [[ -z "${1:-}" ]]; then
  docker compose start --wait --wait-timeout 240
  docker compose ps
  exit
fi
if docker container inspect dc-core >/dev/null 2>&1 &&
   ! docker compose config --images | grep -Fx -- "$(docker inspect -f '{{.Config.Image}}' dc-core)" >/dev/null; then
  echo "已有不同版本的 dc-core，取消离线安装。使用 bash start.sh 启动本机服务。" >&2
  exit 1
fi
images=$(docker compose config --images)
for image in $images; do
  if ! docker image inspect "$image" >/dev/null 2>&1; then
    sha256sum -c images/SHA256SUMS
    docker load -i images/demo-linux-amd64.tar.gz
    break
  fi
done

start_services() {
  docker compose up --no-build --pull never --wait --wait-timeout 240 "$@"
}

query() {
  docker compose exec -T postgres sh -ec \
    'exec psql -XAtq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "$1"' sh "$1"
}

start_services postgres minio python-service
has_history=$(query "SELECT to_regclass('public.flyway_schema_history') IS NOT NULL")
if [[ "$has_history" == f && $(query "SELECT to_regclass('public.ds_datasource') IS NULL") == t ]]; then
  query "CREATE TABLE IF NOT EXISTS offline_demo_install (package text PRIMARY KEY, installed_at timestamptz);
         INSERT INTO offline_demo_install (package) VALUES ('showcase-v1') ON CONFLICT DO NOTHING;"
fi
has_v7=f
if [[ "$has_history" == t ]]; then
  has_v7=$(query "SELECT EXISTS (SELECT 1 FROM public.flyway_schema_history WHERE version='7' AND success)")
fi
if [[ "$has_v7" == f ]]; then
  echo "首次初始化：登记平台默认数据源。"
  COMPOSE_FILE="$COMPOSE_FILE:$PWD/compose.bootstrap.yml" start_services core-service
  # 健康检查与应用启动回调独立，等待种子记录提交后再继续。
  for ((attempt=1; attempt<=60; attempt++)); do
    registered=$(query "SELECT EXISTS (SELECT 1 FROM ds_datasource WHERE ds_type='POSTGRESQL')")
    [[ "$registered" == t ]] && break
    sleep 1
  done
  if [[ "$registered" != t ]]; then
    echo "默认数据源登记超时，请查看 docker compose logs core-service 后重试。" >&2
    exit 1
  fi
fi

has_state=$(query "SELECT to_regclass('public.offline_demo_install') IS NOT NULL")
if [[ "$has_state" == t ]]; then
  pending=$(query "SELECT EXISTS (SELECT 1 FROM offline_demo_install WHERE package='showcase-v1' AND installed_at IS NULL)")
  if [[ "$pending" == t ]]; then
    start_services core-service
    bash demo-data/install.sh
  fi
fi

start_services
docker compose ps
