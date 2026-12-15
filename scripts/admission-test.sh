#!/usr/bin/env bash
set -euo pipefail
: "${KUBE_CONTEXT:?Set explicit intended cluster context}"
: "${SIGNED_IMAGE:?An approved signed image by digest}"
: "${ROLLBACK_IMAGE:?An earlier approved signed image by digest}"
: "${UNSIGNED_IMAGE:?An existing unsigned image in an approved repository by digest}"
: "${WRONG_SIGNER_IMAGE:?An existing image signed by a different identity in an approved repository by digest}"
: "${MUTABLE_IMAGE:?A tag reference in an approved repository}"
: "${UNAVAILABLE_IMAGE:?An unavailable digest in an approved repository}"
evidence=${EVIDENCE_DIR:-evidence/admission}
mkdir -p "$evidence"

expect() {
  local label=$1 image=$2 result=$3 reason=${4:-}
  local status=0
  kubectl --context "$KUBE_CONTEXT" -n release-system run "admission-$label" \
    --restart=Never --image="$image" --dry-run=server -o json > "$evidence/$label.json" 2> "$evidence/$label.stderr" || status=$?
  if [[ "$result" = allow ]]; then
    test "$status" -eq 0
  else
    test "$status" -ne 0
    grep -Eiq "$reason" "$evidence/$label.stderr"
  fi
  printf '%s %s %s\n' "$label" "$result" "$image"
}

expect trusted "$SIGNED_IMAGE" allow
expect rollback "$ROLLBACK_IMAGE" allow
expect unsigned "$UNSIGNED_IMAGE" deny 'verify-release-images|Release image signature'
expect wrong-identity "$WRONG_SIGNER_IMAGE" deny 'verify-release-images|Release image signature'
expect mutable "$MUTABLE_IMAGE" deny 'release-image-digests|immutable sha256'
expect unavailable "$UNAVAILABLE_IMAGE" deny 'verify-release-images|Release image signature'
