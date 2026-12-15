#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source ./scripts/aws-common.sh
require_aws_cluster
mode=${1:?Usage: aws-rollout.sh good|fault|low-samples|converge}
: "${ENVIRONMENT:?Set sandbox or production}"
: "${CELL_ID:?Set the cell identifier}"
: "${RELEASE_ID:?Set the promotion UUID}"
: "${GITOPS_SHA:?Set the exact merged Git commit for this sync}"
: "${CONTROL_URL:?Port-forward the private control-plane Service and set CONTROL_URL}"
: "${RELEASE_TOKEN:?Supply CI bearer via an environment variable}"
: "${APP_PREFIX:=$ENVIRONMENT-$CELL_ID}"
[[ "$GITOPS_SHA" =~ ^[0-9a-f]{40}$ ]]
[[ "$RELEASE_ID" =~ ^[0-9a-f-]{36}$ ]]
[[ "$mode" = good || "$mode" = converge || "$ENVIRONMENT" = sandbox ]]
case "$mode" in good|fault|low-samples|converge) ;; *) exit 2 ;; esac
policy_version=${POLICY_VERSION:-standard-v1}
case "$policy_version" in standard-v1|benchmark-v1) ;; *) exit 2 ;; esac
default_timeout=1000
if [[ "$policy_version" == benchmark-v1 && "$mode" == good ]]; then default_timeout=20400; fi
run_timeout=${DEMO_TIMEOUT_SECONDS:-$default_timeout}
evidence=${EVIDENCE_DIR:-evidence/aws/$RELEASE_ID}
mkdir -p "$evidence"
app="$APP_PREFIX-orders"
kub=(kubectl --context "$KUBE_CONTEXT")
rollout=("${kub[@]}" -n release-system)
utc() { date -u '+%Y-%m-%dT%H:%M:%SZ'; }

control() {
  curl -fsS --max-time 10 --header "Authorization: Bearer $RELEASE_TOKEN" "$@"
}

sync_orders() {
  local current
  current=$("${kub[@]}" -n argocd get application "$app" -o json)
  jq -e '.spec.syncPolicy.automated == null and .operation == null' <<< "$current" > /dev/null
  "${kub[@]}" -n argocd patch application "$app" --type=merge -p \
    "$(jq -nc --arg sha "$GITOPS_SHA" '{operation:{sync:{revision:$sha,prune:false}}}')"
}

snapshot() {
  local current ingress bindings aws_dns lb listener stable canary rules stable_health canary_health
  current=$("${rollout[@]}" get rollout orders -o json)
  ingress=$("${rollout[@]}" get ingress orders-public -o json)
  bindings=$("${rollout[@]}" get targetgroupbindings -o json)
  aws_dns=$(jq -r '.status.loadBalancer.ingress[0].hostname // empty' <<< "$ingress")
  [[ -n "$aws_dns" ]] || return 1
  lb=$(aws elbv2 describe-load-balancers --query "LoadBalancers[?DNSName=='$aws_dns'].LoadBalancerArn | [0]" --output text)
  [[ "$lb" = arn:* ]] || return 1
  listener=$(aws elbv2 describe-listeners --load-balancer-arn "$lb" --query 'Listeners[?Port==`443`].ListenerArn | [0]' --output text)
  [[ "$listener" = arn:* ]] || return 1
  stable=$(jq -r '.items[] | select(.spec.serviceRef.name == "orders-stable") | .spec.targetGroupARN' <<< "$bindings")
  canary=$(jq -r '.items[] | select(.spec.serviceRef.name == "orders-canary") | .spec.targetGroupARN' <<< "$bindings")
  [[ "$stable" = arn:* ]] || return 1
  rules=$(aws elbv2 describe-rules --listener-arn "$listener" --output json)
  stable_health=$(aws elbv2 describe-target-health --target-group-arn "$stable" --output json)
  canary_health='{"TargetHealthDescriptions":[]}'
  if [[ "$canary" = arn:* ]]; then
    canary_health=$(aws elbv2 describe-target-health --target-group-arn "$canary" --output json)
  fi
  jq -nc --arg now "$(utc)" --arg s "$stable" --arg c "$canary" \
    --argjson rollout "$current" --argjson rules "$rules" \
    --argjson sh "$stable_health" --argjson ch "$canary_health" \
    --argjson ingress "$ingress" '
      $rollout.status.currentStepIndex as $step
      | [$rules.Rules[].Actions[] | select(.Type=="forward") |
          (.ForwardConfig.TargetGroups // [{TargetGroupArn:.TargetGroupArn,Weight:100}])
          | select(any(.[]; .TargetGroupArn==$s) and all(.[]; .TargetGroupArn==$s or .TargetGroupArn==$c))] as $routes
      | ($routes | unique | if length == 1 then .[0] else [] end) as $groups
      | {
          observedAt:$now,phase:$rollout.status.phase,abort:($rollout.status.abort//false),
          step:$step,generation:$rollout.metadata.generation,resourceVersion:$rollout.metadata.resourceVersion,
          desiredWeight:(try ($ingress.metadata.annotations["alb.ingress.kubernetes.io/actions.orders-root"]
            | fromjson | (.forwardConfig // .ForwardConfig) | (.targetGroups // .TargetGroups)[]
            | select((.serviceName // .ServiceName)=="orders-canary") | (.weight // .Weight)) // 0),
          albCanaryWeight:(if $groups==[] then null else ([$groups[] | select(.TargetGroupArn==$c)|.Weight]|add//0) end),
          albStableWeight:(if $groups==[] then null else ([$groups[] | select(.TargetGroupArn==$s)|.Weight]|add//0) end),
          stableTargetGroupArn:$s,canaryTargetGroupArn:$c,
          healthyStable:([$sh.TargetHealthDescriptions[]|select(.TargetHealth.State=="healthy")]|length),
          healthyCanary:([$ch.TargetHealthDescriptions[]|select(.TargetHealth.State=="healthy")]|length),
          controllerWeight:$rollout.status.canary.weights
        }'
}

snapshot > "$evidence/pre-sync.json"
jq -e '(.albStableWeight==100 and .albCanaryWeight==0 and .healthyStable>0)' "$evidence/pre-sync.json" > /dev/null
armed=$(utc)
if [[ "$mode" == converge ]]; then
  : "${OPERATOR_TOKEN:?Supply the emergency operator bearer}"
  jq -nc --arg sha "$GITOPS_SHA" --arg reason 'GitOps rollback merged after ALB abort' \
    '{gitopsSha:$sha,reason:$reason}' | \
    curl -fsS --max-time 10 -H "Authorization: Bearer $OPERATOR_TOKEN" -H 'Content-Type: application/json' \
      --data-binary @- "$CONTROL_URL/v1/releases/$RELEASE_ID/git-convergence" > "$evidence/git-convergence.json"
else
  : "${ORDERS_URL:?Set the orders ALB base URL}"
  : "${ORDER_PROOF_DSN:?Supply a TLS read-only PostgreSQL DSN for the data cell}"
  : "${PREVIOUS_DIGEST:?Set the verified stable image digest}"
  : "${CANDIDATE_DIGEST:?Set the verified candidate image digest}"
  : "${PREVIOUS_GITOPS_SHA:?Set the GitOps SHA observed on the previous stable release}"
  jq -nc --arg id "$RELEASE_ID" --arg env "$ENVIRONMENT" --arg cell "$CELL_ID" \
    --arg c "$CANDIDATE_DIGEST" --arg p "$PREVIOUS_DIGEST" --arg git "$GITOPS_SHA" \
    --arg prior "$PREVIOUS_GITOPS_SHA" --arg policy "$policy_version" \
    '{releaseId:$id,environment:$env,cellId:$cell,application:"orders",
      candidateDigest:$c,previousDigest:$p,rollbackDigest:$p,gitopsSha:$git,previousGitopsSha:$prior,
      schemaMin:1,schemaMax:2,policyVersion:$policy,correlationId:$id}' > "$evidence/intent.json"
  control -H 'Content-Type: application/json' --data-binary "@$evidence/intent.json" "$CONTROL_URL/v1/releases" > "$evidence/intent-response.json"
fi
load_pid=
load_control=
if [[ "$mode" != converge ]]; then
  default_rate=400
  if [[ "$mode" == low-samples ]]; then default_rate=20; fi
  load_control=$(mktemp -d "$evidence/.load-control.XXXXXX")
  ./bench/load.sh --target "$ORDERS_URL" --rate "${AWS_DEMO_RATE:-$default_rate}" --seconds "$((run_timeout+60))" \
    --stop-file "$load_control/stop" --output "$evidence/traffic.json" > "$evidence/traffic.log" 2>&1 &
  load_pid=$!
fi
cleanup() {
  if [[ -n "$load_pid" ]]; then
    touch "$load_control/stop"
    wait "$load_pid" 2>/dev/null || true
    rm -f "$load_control/stop"
    rmdir "$load_control"
  fi
}
trap cleanup EXIT
if [[ "$mode" != converge ]]; then
  sleep 30
  kill -0 "$load_pid"
fi
sync_orders
printf '%s\n' "$(utc)" > "$evidence/sync-requested-at"
if [[ "$mode" == converge ]]; then
  # Keep original rollout timeline if the evidence directory is reused.
  telemetry="$evidence/git-convergence-timeline.jsonl"
  expected=CONVERGED
elif [[ "$mode" == good ]]; then
  telemetry="$evidence/rollout-timeline.jsonl"
  expected=STABLE
else
  telemetry="$evidence/rollout-timeline.jsonl"
  expected=ROLLED_BACK
fi
: > "$telemetry"
deadline=$((SECONDS+run_timeout))
status=
while (( SECONDS < deadline )); do
  snapshot >> "$telemetry" || echo "ALB snapshot unavailable; retrying" >&2
  control "$CONTROL_URL/v1/releases/$RELEASE_ID" > "$evidence/release.json"
  status=$(jq -r .status "$evidence/release.json")
  if [[ "$status" == "$expected" || "$status" == CONVERGED ]]; then
    break
  fi
  if [[ "$mode" == good && "$status" == ROLLED_BACK ]] || [[ "$expected" == ROLLED_BACK && "$status" == STABLE ]]; then
    break
  fi
  sleep 5
done
audit_after=0
: > "$evidence/audit.jsonl"
while :; do
  page=$(control "$CONTROL_URL/v1/releases/$RELEASE_ID/audit?limit=500&after=$audit_after")
  jq -c '.[]' <<< "$page" >> "$evidence/audit.jsonl"
  if [[ $(jq length <<< "$page") -lt 500 ]]; then break; fi
  audit_after=$(jq -er 'last | .eventId' <<< "$page")
done
jq -s . "$evidence/audit.jsonl" > "$evidence/audit.json"
"${rollout[@]}" get rollout orders -o json > "$evidence/rollout.json"
"${rollout[@]}" get analysisruns.argoproj.io -o json > "$evidence/analysis-runs.json"
"${kub[@]}" -n argocd get application "$app" -o json > "$evidence/gitops.json"
if [[ "$mode" != converge ]]; then
  psql "$ORDER_PROOF_DSN" -Xq -v ON_ERROR_STOP=1 -v revision="$CANDIDATE_DIGEST" -v start="$armed" --csv \
    -f scripts/aws-fault-orders.sql > "$evidence/candidate-orders.csv"
fi
if [[ "$status" != "$expected" ]]; then
  echo "Expected $expected, observed $status. Evidence in $evidence." >&2
  exit 1
fi
if [[ "$mode" == good ]]; then
  jq -e 'map(select(.eventType=="PASS")|.details.stage) | unique == [5,25,100]' "$evidence/audit.json"
  jq -se '[.[] | select(.desiredWeight==.albCanaryWeight and .healthyCanary>0 and .healthyStable>0)
    | .albCanaryWeight] | unique | contains([5,25,100])' "$telemetry"
elif [[ "$mode" == fault ]]; then
  python3 scripts/aws-release-timing.py "$evidence"
elif [[ "$mode" == low-samples ]]; then
  jq -e 'any(.[]; .eventType=="WAIT" and ((.details.decision.reasons // []) | index("INSUFFICIENT_SAMPLES") != null))
    and any(.[]; .eventType=="FAIL" and .details.stage==5
      and ((.details.decision.reasons // []) | index("TELEMETRY_TIMEOUT") != null))' "$evidence/audit.json"
else
  jq -e --arg sha "$GITOPS_SHA" '.status.sync.revision == $sha and .status.sync.status == "Synced"' "$evidence/gitops.json"
  jq -se 'last | (.albStableWeight==100 and .albCanaryWeight==0 and .healthyStable>0)' "$telemetry"
fi
printf 'Verified %s; evidence in %s\n' "$status" "$evidence"
