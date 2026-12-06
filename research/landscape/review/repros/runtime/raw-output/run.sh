#!/bin/bash
export MONOLITH_TEST_CONNINFO="host=localhost port=5441 dbname=monolith_test user=postgres"
exec java --enable-native-access=ALL-UNNAMED -cp "/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-out/test:/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-out/main:/tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-runtime/monolith-api/target/classes:$(cat /tmp/claude-1000/-home-dev-workspace/4aeae526-3b99-4092-be1e-8a91ce730241/scratchpad/rv-run/cp.txt)" RunOne "$1"
