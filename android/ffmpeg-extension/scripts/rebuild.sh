#!/usr/bin/env bash
set -euo pipefail
SCRIPT_ROOT="$(cd "$(dirname "$0")" && pwd)"
bash "$SCRIPT_ROOT/prepare-environment.sh"
bash "$SCRIPT_ROOT/build-native.sh"
