#!/usr/bin/env bash
# Document 33, 0B-1. Offline evidence only. Exit 2 means B02 has a counterexample.
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/backend-core"
cp -R backend-core/{pom.xml,src} "$work/backend-core/"
cp -R shared-spatial "$work/"
cp scripts/SteeringBaselineProbeTest.java "$work/backend-core/src/test/java/com/datacollect/ai/conversation/"
/usr/bin/time -f 'Python maxRSS_KiB=%M' python3 -B -m unittest discover -s deploy/deerflow -p test_prepare.py
cd "$work/backend-core"
export MAVEN_OPTS='-Xmx288m -XX:MaxMetaspaceSize=160m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:ReservedCodeCacheSize=48m'
tests='SteeringBaselineProbeTest,FollowUpInteractionTest,ConversationStreamParserTest'
tests+=',DeerFlowSessionClientTest#incompleteCheckpointAndUnfinishedToolsCannotClearAnInteraction+rejectsDisallowedModelExplicitly+keepsToolTokenOutOfPromptAndUsesUnifiedKey+failsExplicitlyWhenDisabled+gisDiscoveryFollowsTheIssuedTurnAndNotPageFields'
/usr/bin/time -f 'Maven maxRSS_KiB=%M' mvn -o -DforkCount=0 "-Dtest=$tests" test | tee "$work/results"
for actor in minimal admin; do
    for sql in false true; do
        grep -q "^B02 $actor plans=.* sql=$sql " "$work/results" || {
            echo "Missing B02 output for $actor sql=$sql" >&2
            exit 1
        }
    done
done
if grep -q '^B02 .*readOnly=REJECT' "$work/results"; then
    echo 'B02 blocked by plan control or output tools. Keep Steering disabled.' >&2
    exit 2
fi
echo 'Offline probe complete. Read-only enforcement and real 0B acceptance remain unverified.'
