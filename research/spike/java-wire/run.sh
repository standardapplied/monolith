#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
(cd "$here" && mvn -q -DskipTests package 1>&2)
exec java -cp "$here/wire/target/wire-0.jar:$here/baseline/target/baseline-0.jar:$here/baseline/target/lib/*" \
  spike.bench.Bench "$@"
