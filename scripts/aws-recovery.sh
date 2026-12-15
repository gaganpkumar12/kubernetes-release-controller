#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source ./scripts/aws-common.sh
require_aws_cluster
: "${RECOVERY_MODE:=compare}"
: "${EVIDENCE_DIR:=evidence/recovery}"
mkdir -p "$EVIDENCE_DIR"
case "$RECOVERY_MODE" in
  snapshot)
    : "${ORDER_DB_ID:?Set the source orders instance identifier}"
    : "${AUDIT_DB_ID:?Set the source audit instance identifier}"
    : "${RECOVERY_SUBNET_GROUP:?Set an isolated recovery subnet group}"
    : "${RECOVERY_SG:?Set an isolated recovery security group ID}"
    : "${RECOVERY_TIME:?Set a UTC time at or before both latest restorable times}"
    : "${RECOVERY_PREFIX:?Set a unique test instance prefix beginning with release-recovery-}"
    [[ "$RECOVERY_PREFIX" =~ ^release-recovery-[a-z0-9-]{1,30}$ ]]
    [[ "$ORDER_DB_ID" != "$AUDIT_DB_ID" ]]
    [[ "$AWS_CLUSTER" = release-sandbox-* ]]
    purpose=$(aws ec2 describe-security-groups --group-ids "$RECOVERY_SG" \
      --query 'SecurityGroups[0].Tags[?Key==`Purpose`].Value | [0]' --output text)
    [[ "$purpose" = release-recovery ]]
    date -u '+%Y-%m-%dT%H:%M:%SZ' > "$EVIDENCE_DIR/restore-requested-at"
    for role in order audit; do
      source_id=$ORDER_DB_ID
      if [[ "$role" == audit ]]; then source_id=$AUDIT_DB_ID; fi
      aws rds describe-db-instances --db-instance-identifier "$source_id" > "$EVIDENCE_DIR/$role-source.json"
      aws rds restore-db-instance-to-point-in-time \
        --source-db-instance-identifier "$source_id" --target-db-instance-identifier "$RECOVERY_PREFIX-$role" \
        --restore-time "$RECOVERY_TIME" --db-subnet-group-name "$RECOVERY_SUBNET_GROUP" \
        --vpc-security-group-ids "$RECOVERY_SG" --no-publicly-accessible --no-deletion-protection \
        --tags Key=Purpose,Value=release-recovery > "$EVIDENCE_DIR/$role-restore.json"
    done
    for role in order audit; do
      aws rds wait db-instance-available --db-instance-identifier "$RECOVERY_PREFIX-$role"
      date -u '+%Y-%m-%dT%H:%M:%SZ' > "$EVIDENCE_DIR/$role-restored-instance-available-at"
      aws rds describe-db-instances --db-instance-identifier "$RECOVERY_PREFIX-$role" > "$EVIDENCE_DIR/$role-restored.json"
    done
    ;;
  compare)
    : "${SOURCE_ORDER_DSN:?Supply a read-only source-order PostgreSQL DSN}"
    : "${RECOVERY_ORDER_DSN:?Supply a read-only restored-order PostgreSQL DSN}"
    : "${SOURCE_AUDIT_DSN:?Supply a read-only source-audit PostgreSQL DSN}"
    : "${RECOVERY_AUDIT_DSN:?Supply a read-only restored-audit PostgreSQL DSN}"
    : "${RECOVERY_COMPARE_SINCE:?Set the start of the affected interval, in UTC}"
    : "${RECOVERY_COMPARE_UNTIL:?Set a common exclusive cutoff after writes are quiescent, in UTC}"
    [[ "$SOURCE_ORDER_DSN" != "$RECOVERY_ORDER_DSN" && "$SOURCE_AUDIT_DSN" != "$RECOVERY_AUDIT_DSN" ]]
    export PGOPTIONS="-c default_transaction_read_only=on"
    for side in source recovered; do
      order_dsn=$SOURCE_ORDER_DSN
      audit_dsn=$SOURCE_AUDIT_DSN
      if [[ "$side" == recovered ]]; then
        order_dsn=$RECOVERY_ORDER_DSN
        audit_dsn=$RECOVERY_AUDIT_DSN
      fi
      psql "$order_dsn" -Xq --csv -v ON_ERROR_STOP=1 -v since="$RECOVERY_COMPARE_SINCE" -v until="$RECOVERY_COMPARE_UNTIL" \
        -f scripts/aws-recovery-orders.sql > "$EVIDENCE_DIR/$side-orders.csv"
      psql "$audit_dsn" -Xq --csv -v ON_ERROR_STOP=1 -v since="$RECOVERY_COMPARE_SINCE" -v until="$RECOVERY_COMPARE_UNTIL" \
        -f scripts/aws-recovery-audit.sql > "$EVIDENCE_DIR/$side-audit.csv"
    done
    kubectl --context "$KUBE_CONTEXT" -n release-system get rollouts,analysisruns -o json > "$EVIDENCE_DIR/live-rollouts.json"
    python3 scripts/aws-recovery-compare.py "$EVIDENCE_DIR"
    ;;
  *) echo "RECOVERY_MODE must be snapshot or compare" >&2; exit 2 ;;
esac
