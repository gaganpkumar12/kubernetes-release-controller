#!/usr/bin/env bash
set -euo pipefail
exec java "$(dirname "$0")/OpenLoop.java" "$@"
