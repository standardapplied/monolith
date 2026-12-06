#!/usr/bin/env bash
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
image="docker.io/library/rust:1-bookworm"
target="${SPIKE_TARGET:-x86_64-unknown-linux-gnu}"
binary="$here/target/$target/release/bench"
cache="${SPIKE_CARGO_CACHE:-$here/../.cargo-cache}"
jobs="${SPIKE_BUILD_JOBS:-2}"

in_container() {
  mkdir -p "$cache"
  podman run --rm --network host -v "$here:/w" -v "$cache:/usr/local/cargo/registry" -w /w "$image" "$@"
}

stale() {
  [[ ! -x "$binary" ]] || [[ -n "$(find "$here/src" "$here/Cargo.toml" -newer "$binary" -print -quit)" ]]
}

if stale; then
  in_container sh -c "rustup target add $target >&2 && cargo build --release --locked -j $jobs --target $target >&2"
fi

if "$binary" --version >/dev/null 2>&1; then
  exec "$binary" "$@"
fi
echo "run.sh: $binary does not run on this host; running it in $image" >&2
in_container "/w/target/$target/release/bench" "$@"
