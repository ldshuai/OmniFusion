#!/usr/bin/env bash
# No network, Docker socket, credentials or state from the deployed Gateway.
set -euo pipefail
cd "$(dirname "$0")/../../../.."
since=$(date +%s)
docker run --rm --network none \
  -e DEER_FLOW_PROJECT_ROOT=/app -e DEER_FLOW_HOME=/app/backend/.deer-flow \
  -e DEER_FLOW_CONFIG_PATH=/app/backend/config.yaml \
  -e DEER_FLOW_EXTENSIONS_CONFIG_PATH=/app/backend/.deer-flow/config/extensions_config.json \
  -e SQL_SANDBOX_IMAGE=omnifusion/sql-aio-sandbox:1.0.0 -e SQL_CONTAINER_PREFIX=fixture-sql-sandbox \
  -v "$PWD/deploy/deerflow/omnifusion_ai:/opt/omnifusion_ai:ro" \
  -e GIS_ENABLED=true -e DEEPSEEK_API_KEY=fixture -e OMNI_AI_DISCOVERY_TOKEN=fixture \
  -e DEER_FLOW_INTERNAL_AUTH_TOKEN="$(openssl rand -hex 32)" \
  -e DEER_FLOW_CREDENTIALS_KEY="$(python3 -c 'import base64,secrets;print(base64.urlsafe_b64encode(secrets.token_bytes(32)).decode())')" \
  -v "$PWD/deploy/deerflow/config.yaml:/app/backend/config.yaml:ro" \
  -v "$PWD/deploy/deerflow/prepare.py:/opt/prepare.py:ro" \
  -v "$PWD/deploy/deerflow/initialize.py:/opt/initialize.py:ro" \
  -v "$PWD/deploy/deerflow/extensions_config.json:/opt/extensions.seed.json:ro" \
  -v "$PWD/integration/deerflow/agents/data-governance.deerflow-agent.json:/opt/agent.json:ro" \
  -v "$PWD/integration/deerflow/agents/skills:/opt/skills.seed:ro" \
  -v "$PWD/backend-core/src/main/resources/mcp/mcp-tools.json:/opt/mcp-tools.json:ro" \
  -v "$PWD/deploy/deerflow/gis_runner/tests/agent_catalog.py:/opt/agent_catalog.py:ro" \
  "${TEST_GATEWAY_IMAGE:-omnifusion/deerflow-gateway:local}" python /opt/agent_catalog.py
events=$(docker events --since "$since" --until "$(date +%s)" --filter type=container --filter event=create \
  --format '{{.Actor.Attributes.name}}')
count=$(grep -c 'gis-sandbox-' <<<"$events" || true)
echo "GIS containers created during agent checks: $count"
test "$count" = 0
