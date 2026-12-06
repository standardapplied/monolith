#!/bin/bash
# usage: run.sh <case-dir>  (sources under <case-dir>/src)
W=$(cd "$(dirname "$0")/.." && pwd)
C="$1"; O="$C/out"; rm -rf "$O"; mkdir -p "$O/gen" "$O/classes"
CP="$W/monolith-api/target/classes:$W/monolith-runtime/target/classes"
javac -proc:full -processorpath "$W/monolith-codegen/target/classes:$W/monolith-api/target/classes" \
  -cp "$CP" -s "$O/gen" -d "$O/classes" \
  -Amonolith.sqlDir="$O/sql" -Amonolith.tsDir="$O/ts" -Amonolith.lockDir="$O/lock" \
  $(find "$C/src" -name '*.java') > "$O/javac.log" 2>&1
echo "== $C javac exit=$?"
