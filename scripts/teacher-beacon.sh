#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ROOM="${1:-CS101}"
SECRET="${2:-room-secret}"
BIN="${ROOT_DIR}/target/release/beamsync"

if [[ ! -x "${BIN}" ]]; then
  cargo build --manifest-path "${ROOT_DIR}/Cargo.toml" -p beamsync-desktop --release
fi

exec "${BIN}" teacher --room "${ROOM}" --secret "${SECRET}"
