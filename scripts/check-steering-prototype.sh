#!/usr/bin/env bash
# Document 33 0B. No network, service credentials, persistent volume or checkout edits.
set -euo pipefail
cd "$(dirname "$0")/.."
image=sha256:2ea2f4e8f30a5a6d242c1b1bb7144f719260e1beed9a03e598ed1911642b2e73
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
files=(app/gateway/{services,run_inputs}.py packages/harness/deerflow/runtime/runs/{worker,inputs}.py)
args=()
for file in "${files[@]}"; do
    mkdir -p "$work/${file%/*}"
    cp "../deer-flow-main/backend/$file" "$work/$file"
    args+=(-v "$work/$file:/app/backend/$file:ro")
done
docker run --pull never --rm --network none --memory=64m --memory-swap=64m "$image" \
    sha256sum "${files[@]}" | (cd "$work" && sha256sum --check)
patch --batch --fuzz=0 -d "$work" -p1 <scripts/steering-0b.patch
docker run --pull never --rm --network none --memory=360m --memory-swap=360m \
    "${args[@]}" -v "$PWD/deploy/deerflow:/repo/deploy/deerflow:ro" \
    -v "$PWD/integration/deerflow/agents/skills:/repo/integration/deerflow/agents/skills:ro" \
    -v "$PWD/scripts/sync_hitl_tool_policy.py:/repo/scripts/sync_hitl_tool_policy.py:ro" \
    -v "$PWD/backend-core/src/main/resources/mcp:/repo/backend-core/src/main/resources/mcp:ro" \
    -e PYTHONPATH=/repo/deploy/deerflow "$image" \
    python -B -m unittest test_prepare test_readonly_profile test_steering_inputs
