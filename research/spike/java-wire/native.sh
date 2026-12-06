#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
(cd "$here" && mvn -q -DskipTests -pl wire package 1>&2)
mkdir -p "$here/native"
podman run --rm -v "$here:/work" -w /work/native ghcr.io/graalvm/native-image-community:25 \
  -cp /work/wire/target/wire-0.jar ${NATIVE_FLAGS:---static-nolibc} \
  --no-fallback -march=compatibility -o bench-native spike.bench.Bench
ls -l "$here/native/bench-native"
