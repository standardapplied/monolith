#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mvn -q -o compile 2>/dev/null || mvn -q compile
podman run --rm -v "$PWD":/work -w /work ghcr.io/graalvm/native-image-community:25 \
  --no-fallback --enable-native-access=ALL-UNNAMED --enable-monitoring=jfr \
  -cp target/classes -o target/bench-native spike.Bench
ls -l target/bench-native
