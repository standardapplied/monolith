#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mvn -q -o compile 2>/dev/null || mvn -q compile
exec java --enable-native-access=ALL-UNNAMED -cp target/classes spike.Bench "$@"
