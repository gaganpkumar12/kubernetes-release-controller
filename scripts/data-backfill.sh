#!/usr/bin/env bash
set -euo pipefail
batch=${BACKFILL_BATCH_SIZE:-1000}
if [[ ! "$batch" =~ ^[1-9][0-9]{0,4}$ ]]; then
    echo "BACKFILL_BATCH_SIZE must be between 1 and 99999" >&2
    exit 2
fi
exec psql "$@" -X -v ON_ERROR_STOP=1 -v batch="$batch" -f "$(dirname "$0")/data-backfill.sql"
