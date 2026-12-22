#!/usr/bin/env bash
# Gets xray-rust v0.12.0 into core-rs/engine and applies our changes to it.
set -euo pipefail
cd "$(dirname "$0")"
COMMIT=c3a5886d3c0d0d00009e9765e77b6dc188bca233
[[ ! -e engine ]] || exit 0
trap 'rm -rf engine.new' EXIT
git init --quiet engine.new
git -C engine.new fetch --quiet --depth 1 "${XRAY_RUST_URL:-https://github.com/aimalygin/xray-rust.git}" "$COMMIT"
git -C engine.new -c advice.detachedHead=false checkout --quiet FETCH_HEAD
git -C engine.new apply ../xray-rust.patch
mv engine.new engine
