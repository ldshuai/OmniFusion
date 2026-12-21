#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")/.."
exec 8<demo-data/install.sh
flock -x 8
export COMPOSE_PROJECT_NAME=deploy COMPOSE_DISABLE_ENV_FILE=1
export COMPOSE_FILE="$PWD/compose.offline.local.yml"
if ! docker compose config --images | grep -Fx -- "$(docker inspect -f '{{.Config.Image}}' dc-core)" >/dev/null; then
  echo "当前服务与离线包版本不匹配，取消演示数据导入。" >&2
  exit 1
fi
db() {
  docker compose exec -T postgres sh -ec \
    'exec psql -XAtq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" "$@"' sh "$@"
}

state_table=$(db -c "SELECT to_regclass('public.offline_demo_install') IS NOT NULL")
if [[ "$state_table" == t ]]; then
  installed=$(db -c "SELECT EXISTS (SELECT 1 FROM offline_demo_install WHERE package='showcase-v1' AND installed_at IS NOT NULL)")
  if [[ "$installed" == t ]]; then
    echo "演示数据已安装。"
    exit 0
  fi
fi
ready=$(db -c "SELECT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='10' AND success)
  AND to_regclass('public.passage_20250423_timeline') IS NULL
  AND NOT EXISTS (SELECT 1 FROM data_product WHERE product_code LIKE 'passage_%' OR product_code LIKE 'topic_directory_%')
  AND NOT EXISTS (SELECT 1 FROM ds_file_resource WHERE name IN ('Avocado.glb','过航事件时间线.csv'))
  AND NOT EXISTS (SELECT 1 FROM ds_datasource WHERE extra_props->>'displayOnly'='true')")
if [[ "$ready" != t ]]; then
  echo "请在已完成迁移、尚未录入这些专题的演示库中导入。当前库已有同名内容或迁移尚未完成。" >&2
  exit 1
fi
sha256sum -c demo-data/SHA256SUMS
docker compose exec -T python-service python -c "$(cat demo-data/restore_objects.py)" \
  "$(cat demo-data/objects.json)" < demo-data/objects.tar.gz
{
  echo "SELECT pg_advisory_xact_lock(hashtext('dc-offline-showcase-v1'));"
  echo "CREATE TABLE IF NOT EXISTS offline_demo_install (package text PRIMARY KEY, installed_at timestamptz);"
  echo "SELECT EXISTS (SELECT 1 FROM offline_demo_install WHERE package='showcase-v1' AND installed_at IS NOT NULL) AS done \gset"
  echo '\if :done'
  echo '\else'
  cat demo-data/records.sql
  echo "INSERT INTO offline_demo_install VALUES ('showcase-v1', now()) ON CONFLICT (package) DO UPDATE SET installed_at=excluded.installed_at;"
  echo '\endif'
} | db --single-transaction -f - >/dev/null
echo "专题资料、文件索引、填报、质检和发布记录已就绪。"
