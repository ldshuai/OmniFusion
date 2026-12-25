#!/usr/bin/env bash
# Copy a stopped local Docker volume to a NEW bind directory. Never edit the source.
set -euo pipefail
if [[ $# != 2 || ! $1 =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ || $2 != /* || $2 == *,* ]]; then
  echo "Usage: $0 SOURCE_VOLUME /absolute/new-home" >&2
  exit 2
fi
volume=$1
dest=$2
docker volume inspect "$volume" >/dev/null
writers=$(docker ps -q --filter "volume=$volume")
if [[ -n $writers ]]; then
  echo "Stop containers using $volume before migration" >&2
  exit 1
fi
# mkdir without -p refuses existing directories and symlinks.
umask 077
mkdir -- "$dest"
docker run --rm --network none \
  --mount "type=volume,src=$volume,dst=/source,readonly" \
  --mount "type=bind,src=$dest,dst=/target" \
  alpine:latest sh -ec '
    cp -a /source/. /target/
    diff -qr /source /target
  '
echo "Copied $volume to $dest. Source retained. Check ownership and sessions before switching."
