#!/usr/bin/env bash
set -euo pipefail
if [[ -n "${KIND_DRIVER_CLASSES:-}" ]]; then
  jvm=(-XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xms24m -Xmx64m)
  if [[ -n "${KIND_COMPACT_ROUTER:-}" ]]; then
    # Expose just compiled classes and an empty directory for the stop signal to the client.
    args=()
    mounts=()
    output=/dev/stdout
    while (( $# )); do
      case "$1" in
        --stop-file)
          mounts+=(-v "${2%/*}:/signal:ro")
          args+=(--stop-file /signal/stop)
          shift 2 ;;
        --output) output="$2"; shift 2 ;;
        *) args+=("$1"); shift ;;
      esac
    done
    exec docker run --rm --network "container:$KIND_NAME-control-plane" --entrypoint java \
      -v "$KIND_DRIVER_CLASSES:/driver:ro" ${mounts[@]+"${mounts[@]}"} release-controller/orders:compact \
      "${jvm[@]}" -cp /driver OpenLoop "${args[@]}" > "$output"
  fi
  exec java "${jvm[@]}" -cp "$KIND_DRIVER_CLASSES" OpenLoop "$@"
fi
exec java "$(dirname "$0")/OpenLoop.java" "$@"
