#!/usr/bin/env bash
source "$(dirname "$0")/kind-common.sh"
require_tools
cd "$ROOT"
scenario="${1:-bad}"
[[ "${KIND_STAGE5_WAIT_SECONDS:-800}" =~ ^[1-9][0-9]{0,4}$ ]] || { echo "Invalid stage wait" >&2; exit 2; }
case "$scenario" in
  good|bad|held) ;;
  *) echo "Usage: $0 [good|bad|held]" >&2; exit 2 ;;
esac

if [[ ! -f "$KIND_STATE/baseline-ready" ]]; then
  scripts/kind-up.sh
fi
source "$KIND_STATE/runtime.env"
fixture="$KIND_STATE/git-worktree"
previous_sha="$(git -C "$fixture" rev-parse HEAD)"
previous_digest="$(cell get rollout orders -o json | jq -er '.spec.template.spec.containers[0].env[] | select(.name=="APP_REVISION").value')"
if ! cell get rollout orders -o json | jq -e '.status.phase=="Healthy"' >/dev/null; then
  echo "The preceding scenario must converge before beginning another release" >&2
  exit 2
fi

release_id="$(uuidgen | tr '[:upper:]' '[:lower:]')"
evidence="${KIND_EVIDENCE:-$KIND_STATE/evidence}/$scenario-$release_id"
mkdir -p "$evidence"
declare -a forwards=()
router_pid=''
load_pid=''
load_stop=''
stop_load() {
  if [[ -n "$load_pid" ]]; then
    touch "$load_stop"
    local pid="$load_pid"
    load_pid=''
    wait "$pid"
  fi
}
cleanup() {
  stop_load || true
  local -a route_args=()
  if [[ -n "$router_pid" ]]; then
    kill "$router_pid" 2>/dev/null || true
    wait "$router_pid" 2>/dev/null || true
    wait "$filter_pid" || true
    rm -f "$evidence/traffic.pipe"
    if [[ -s "$evidence/traffic.jsonl" ]]; then route_args=(--router "$evidence/traffic.jsonl"); fi
  fi
  if [[ -n "${control_url:-}" && -f "$evidence/created.json" ]] && declare -F audit >/dev/null; then
    # Keep the last committed window on a hold or an early abort as well as a promotion.
    audit > "$evidence/final-audit.json" || true
    for label in load load-5 load-25 load-100; do
      [[ -s "$evidence/$label.json" ]] || continue
      local stage="${label#load-}"
      [[ "$stage" == load ]] && stage=5
      # Inspect committed effects even when the HTTP client timed out.
      local prefix
      prefix="$(jq -er '.prefix' "$evidence/$label.json")" || continue
      if [[ "$prefix" =~ ^bench-[0-9a-f-]{36}-$ ]]; then
        cell --request-timeout=12s exec postgres-0 -- psql -XqAt -U release_demo -d release_orders \
          -v ON_ERROR_STOP=1 -c "SELECT json_build_object('accepted',count(*),'completed',count(a.order_id),
            'within_deadline',count(*) FILTER (WHERE a.completed_at<=o.accepted_at+interval '15 seconds'),
            'observed_at',clock_timestamp()) FROM orders.orders o LEFT JOIN fulfillment.artifact a USING(order_id)
            WHERE o.order_id LIKE '$prefix%'" > "$evidence/$label-effects.json" || true
      fi
      if [[ -s "$evidence/final-audit.json" ]]; then
        python3 bench/diagnose.py --stage "$stage" --audit "$evidence/final-audit.json" \
          ${route_args[@]+"${route_args[@]}"} "$evidence/$label.json" > "$evidence/$label-diagnostic.json" || true
      fi
    done
  fi
  for pid in "${forwards[@]}"; do kill "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT

start_forward() {
  local namespace="$1" resource="$2" remote="$3" label="$4" i
  kubectl --context "kind-$KIND_NAME" -n "$namespace" port-forward "$resource" ":${remote}" --address 127.0.0.1 \
    > "$evidence/$label-forward.log" 2>&1 &
  forwards+=("$!")
  for ((i=0; i<60; i++)); do
    forward_port="$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9][0-9]*\).*$/\1/p' "$evidence/$label-forward.log" | head -n 1)"
    [[ -z "$forward_port" ]] || return 0
    sleep 1
  done
  cat "$evidence/$label-forward.log" >&2
  return 1
}

start_forward "$WORKLOAD_NAMESPACE" service/control-plane 8080 control
control_url="http://127.0.0.1:$forward_port"
start_forward traefik service/traefik 8080 router-api
router_api="http://127.0.0.1:$forward_port"

tag="$scenario"
if [[ "$scenario" == held ]]; then tag=good; fi
if [[ "${KIND_COMPACT:-false}" == true && "$tag" == good ]]; then tag=compact-good; fi
candidate_digest="$(docker image inspect "release-controller/orders:$tag" --format '{{.Id}}')"
candidate_history="$(git -C "$fixture" log --all --format=%H -S "$candidate_digest" -- gitops/envs/kind/orders.yaml)"
if [[ "$candidate_digest" == "$previous_digest" || -n "$candidate_history" ]]; then
  temp="$(mktemp -d "$KIND_STATE/candidate.XXXXXXXX")"
  printf 'FROM release-controller/orders:%s\nLABEL io.releasecontroller.local-release="%s"\n' "$tag" "$release_id" > "$temp/Dockerfile"
  tag="candidate-$release_id"
  docker build -t "release-controller/orders:$tag" "$temp"
  rm -r "$temp"
  load_local_images "release-controller/orders:$tag"
  candidate_digest="$(docker image inspect "release-controller/orders:$tag" --format '{{.Id}}')"
fi

values="$fixture/gitops/envs/kind/orders.yaml"
# Render a revised environment overlay while retaining the prior stable commit for rollback.
python3 - "$values" "$tag" "$candidate_digest" "$release_id" "${KIND_LOW_DEADLINE_SECONDS:-660}" "$scenario" <<'PYTHON'
from pathlib import Path
import re
import sys

path, tag, revision, release, deadline, scenario = sys.argv[1:]
values = Path(path).read_text()
values = re.sub(r"(?m)^  tag: .*$", f"  tag: {tag}", values, count=1)
values = re.sub(r"(?m)^  revision: .*$", f'  revision: "{revision}"', values, count=1)
values = re.sub(r"(?m)^  deadlineSeconds: .*\n", "", values)
if scenario == "held":
    values = values.replace("gate:\n", f"gate:\n  deadlineSeconds: {int(deadline)}\n", 1)
values = re.sub(r"(?m)^release:\n  id: .*\n", "", values)
Path(path).write_text(values + f"release:\n  id: {release}\n")
PYTHON
sha="$(commit_git "Run $scenario candidate $release_id")"
publish_git

jq -nc --arg id "$release_id" --arg candidate "$candidate_digest" --arg previous "$previous_digest" \
  --arg git "$sha" --arg oldgit "$previous_sha" \
  '{releaseId:$id,environment:"kind",cellId:"cell-01",application:"orders",candidateDigest:$candidate,previousDigest:$previous,rollbackDigest:$previous,gitopsSha:$git,previousGitopsSha:$oldgit,schemaMin:1,schemaMax:2,policyVersion:"standard-v1",correlationId:$id}' \
  > "$evidence/intent.json"
curl -fsS -H "Authorization: Bearer $RELEASE_TOKEN" -H 'Content-Type: application/json' \
  --data-binary "@$evidence/intent.json" "$control_url/v1/releases" > "$evidence/created.json"
force_sync orders "$sha"

route_has_weight() {
  jq -e --argjson weight "$1" '
      any(.[]; .name=="release-system-orders-traffic@kubernetescrd" and
        .status=="enabled"
        and any(.weighted.services[]; (.name|contains("-orders-canary")) and .weight==$weight)
        and any(.weighted.services[]; (.name|contains("-orders-stable")) and .weight==(100-$weight)))' >/dev/null
}

wait_weight() {
  local weight="$1" expiry=$((SECONDS + $2)) checks=0
  while (( SECONDS < expiry )); do
    if [[ -n "$load_pid" ]] && ! kill -0 "$load_pid" 2>/dev/null; then
      local completed="$load_pid"
      load_pid=''
      if ! wait "$completed"; then
        echo "Load generator stopped before the next stage. Inspect its manifest and log." >&2
        return 1
      fi
    fi
    if curl -fsS --max-time 5 "$router_api/api/http/services" | route_has_weight "$weight"; then
      return 0
    fi
    if [[ "$scenario" == good ]] && (( weight > 5 && checks % 5 == 0 )); then
      if cell --request-timeout=5s get rollout orders -o json | jq -e '.status.abort == true' >/dev/null; then
        snapshot runtime-abort
        echo "The rollout aborted while waiting for $weight% candidate weight" >&2
        return 1
      fi
    fi
    checks=$((checks + 1))
    sleep 2
  done
  echo "Traefik never applied the expected $weight% candidate weight" >&2
  return 1
}

router=''
if [[ "$scenario" != held && "${KIND_TRAFFIC:-true}" == true ]]; then
  if [[ -n "${KIND_COMPACT_ROUTER:-}" ]]; then
    router="$KIND_COMPACT_ROUTER"
  elif router_binding="$(docker port "$KIND_NAME-control-plane" 30800/tcp 2>/dev/null)" && [[ "$router_binding" =~ ^127\.0\.0\.1:[0-9]+$ ]]; then
    router="http://$router_binding"
  else
    start_forward traefik service/traefik 80 router
    router="http://127.0.0.1:$forward_port"
  fi
fi
start_load() {
  local label="$1" rate="$2" seconds="$3"
  if [[ -n "$router" ]]; then
    stop_load
    load_stop="$evidence/$label.stop"
    if [[ -n "${KIND_COMPACT_ROUTER:-}" ]]; then
      mkdir "$load_stop.d"
      load_stop="$load_stop.d/stop"
    fi
    local stage="${label#load-}"
    [[ "$stage" == load ]] && stage=5
    bench/load.sh --min-dispatch-pct "${KIND_MIN_DISPATCH_PCT:-0}" --lab-stage "$stage" --target "cell-01=$router" --rate "$rate" \
      --seconds "${KIND_LOAD_SECONDS:-$seconds}" --max-inflight "${KIND_MAX_INFLIGHT:-120}" \
      --stop-file "$load_stop" --output "$evidence/$label.json" > "$evidence/$label.log" 2>&1 &
    load_pid="$!"
  fi
}
if [[ -n "$router" ]]; then
  mkfifo "$evidence/traffic.pipe"
  python3 bench/route-log.py < "$evidence/traffic.pipe" > "$evidence/traffic.jsonl" &
  filter_pid="$!"
  kubectl --context "kind-$KIND_NAME" -n traefik logs -f deployment/traefik --since=1s \
    > "$evidence/traffic.pipe" 2>"$evidence/router-stream.log" &
  router_pid="$!"
fi
wait_weight 5 150
audit() {
  curl -fsS --max-time 8 -H "Authorization: Bearer $RELEASE_TOKEN" "$control_url/v1/releases/$release_id/audit"
}

release() {
  curl -fsS --max-time 8 -H "Authorization: Bearer $RELEASE_TOKEN" "$control_url/v1/releases/$release_id"
}

snapshot() {
  local attempt
  for attempt in 1 2 3; do
    capture_snapshot "$1" && return 0
    sleep 2
  done
  echo "Failed to snapshot $1" >&2
  return 1
}

capture_snapshot() {
  local point="$1"
  cell get rollout orders -o json > "$evidence/$point-rollout.json" || return 1
  cell get analysisrun -o json > "$evidence/$point-analysisruns.json" || return 1
  cell get job -o json > "$evidence/$point-jobs.json" || return 1
  cell get traefikservice orders-traffic -o json > "$evidence/$point-route-resource.json" || return 1
  cell get endpointslice -o json > "$evidence/$point-endpointslices.json" || return 1
  curl -fsS "$router_api/api/http/services" > "$evidence/$point-routes.json" || return 1
  audit > "$evidence/$point-audit.json" || return 1
  release > "$evidence/$point-release.json" || return 1
}

wait_release() {
  local expected="$1" limit="$2" expiry=$((SECONDS + $2))
  while (( SECONDS < expiry )); do
    release > "$evidence/current-release.json" || true
    if [[ "$expected" == STABLE ]] && jq -e '.status=="ROLLED_BACK" or .status=="CONVERGED"' "$evidence/current-release.json" >/dev/null; then
      echo "Release rolled back before STABLE" >&2
      snapshot runtime-abort || true
      return 1
    fi
    if jq -e --arg status "$expected" '.status==$status' "$evidence/current-release.json" >/dev/null; then
      return 0
    fi
    sleep 3
  done
  printf 'Release did not reach %s within %ss\n' "$expected" "$limit" >&2
  cat "$evidence/current-release.json" >&2
  return 1
}

restart_controllers() {
  kube -n argo-rollouts rollout restart deployment/argo-rollouts
  cell rollout restart deployment/control-plane
  kube -n argo-rollouts rollout status deployment/argo-rollouts --timeout=120s
  cell rollout status deployment/control-plane --timeout=120s
  start_forward "$WORKLOAD_NAMESPACE" service/control-plane 8080 control-restart
  control_url="http://127.0.0.1:$forward_port"
}

active_stage() {
  jq -c '[.metadata.generation, .status.currentStepIndex, .status.canary.currentStepAnalysisRunStatus.name]' "$1"
}

# Keep the initial API snapshot out of the compact lab's traffic ramp.
if [[ "${KIND_COMPACT:-false}" == true ]]; then snapshot stage-5; fi
if [[ "$scenario" == bad ]]; then
  start_load load "${KIND_REQUESTS_PER_SECOND:-400}" 100
elif [[ "$scenario" == good ]]; then
  start_load load-5 "${KIND_REQUESTS_PER_SECOND:-400}" 540
fi
if [[ "${KIND_COMPACT:-false}" != true ]]; then snapshot stage-5; fi
if [[ "$scenario" == bad ]]; then
  for cohort in stable canary; do
    start_forward "$WORKLOAD_NAMESPACE" "service/orders-$cohort" 8080 "ack-$cohort"
    sample="kind-$cohort-$release_id"
    jq -nc --arg id "$sample" '{order_id:$id,contract_version:1,items:[{sku:"kind-smoke",quantity:1}]}' \
      > "$evidence/ack-$cohort-request.json"
    code="$(curl -fsS -w '%{http_code}' -o "$evidence/ack-$cohort-response.json" \
      -H 'Content-Type: application/json' --data-binary "@$evidence/ack-$cohort-request.json" \
      "http://127.0.0.1:$forward_port/orders")"
    printf '%s\n' "$code" > "$evidence/ack-$cohort-http.txt"
    [[ "$code" == 200 ]]
    jq -e '.status=="ACCEPTED"' "$evidence/ack-$cohort-response.json" >/dev/null
  done
fi
if [[ "$scenario" == good ]]; then
  if ! wait_weight 25 "${KIND_STAGE5_WAIT_SECONDS:-800}"; then
    snapshot last-observation || true
    exit 1
  fi
  start_load load-25 "${KIND_STAGE_25_REQUESTS_PER_SECOND:-${KIND_REQUESTS_PER_SECOND:-135}}" 540
  snapshot stage-25-before-sync
  force_sync orders "$sha"
  snapshot stage-25-after-sync
  route_has_weight 25 < "$evidence/stage-25-after-sync-routes.json"
  old_run="$(jq -r --arg release "$release_id" '.items[] | select(
    .status.phase=="Successful"
    and any(.spec.args[]; .name=="release-id" and .value==$release)
    and any(.spec.args[]; .name=="stage" and .value=="5")).metadata.uid' \
      "$evidence/stage-25-before-sync-analysisruns.json" | head -n 1)"
  old_job="$(jq -r --arg uid "$old_run" '.items[] | select(any(.metadata.ownerReferences[]?; .uid==$uid)).metadata.name' "$evidence/stage-25-before-sync-jobs.json" | head -n 1)"
  [[ -n "$old_job" ]] || { echo "The stage 5 Job was unavailable for stale replay testing" >&2; exit 1; }
  curl -fsS --get -H "Authorization: Bearer $GATE_TOKEN" \
    --data-urlencode "jobName=$old_job" --data-urlencode "namespace=$WORKLOAD_NAMESPACE" \
    "$control_url/internal/releases/$release_id/stages/5/decision" > "$evidence/stale-job-replay.json"
  jq -e '.status=="WAIT" and any(.reasons[]; .=="STALE_ANALYSIS_RUN")' "$evidence/stale-job-replay.json" >/dev/null
  restart_controllers
  snapshot stage-25-after-restart
  route_has_weight 25 < "$evidence/stage-25-after-restart-routes.json"
  wait_weight 100 900
  start_load load-100 "${KIND_STAGE_100_REQUESTS_PER_SECOND:-${KIND_REQUESTS_PER_SECOND:-100}}" 540
  snapshot stage-100
  wait_release STABLE 900
  snapshot promoted
  if [[ "${KIND_COMPACT:-false}" == true ]]; then
    python3 bench/promotion.py "$evidence" > "$evidence/verification.json"
    cat "$evidence/verification.json"
  fi
  jq -e '[.[] | select(.eventType=="PASS") | .details.stage] | unique | length==3' \
    "$evidence/promoted-audit.json" >/dev/null
  stop_load
else
  if [[ "$scenario" == held ]]; then
    wait_release WAITING_FOR_SAMPLES 180
    wait_weight 5 10
    snapshot held
    jq -e 'any(.[]; .eventType=="WAIT")' "$evidence/held-audit.json" >/dev/null
    if [[ "${KIND_CHECK_ROUTE_OWNERSHIP:-false}" == true ]]; then
      force_sync orders "$sha"
      snapshot held-after-sync
      route_has_weight 5 < "$evidence/held-after-sync-routes.json"
      restart_controllers
      snapshot held-after-restart
      route_has_weight 5 < "$evidence/held-after-restart-routes.json"
      [[ "$(active_stage "$evidence/held-rollout.json")" == "$(active_stage "$evidence/held-after-restart-rollout.json")" ]]
    fi
  fi
  wait_release ROLLED_BACK "$((${KIND_LOW_DEADLINE_SECONDS:-660} + 150))"
  wait_weight 0 60
  snapshot runtime-abort
  if [[ "$scenario" == bad ]]; then
    jq -e 'any(.[]; .eventType=="FAIL" and any(.details.decision.reasons[]; .=="BUSINESS_COMPLETION_BREACH"))' \
      "$evidence/runtime-abort-audit.json" >/dev/null
    cell exec postgres-0 -- psql -qAt -U release_demo -d release_orders \
      -v revision="$candidate_digest" -c "SELECT count(*) FROM orders.orders WHERE lane = 'live' AND acceptance_revision = '$candidate_digest'" \
      > "$evidence/candidate-accepted-count.txt"
    cell exec postgres-0 -- psql -qAt -U release_demo -d release_orders \
      -c "SELECT count(*) FROM fulfillment.artifact a JOIN orders.orders o USING(order_id) WHERE o.lane = 'live' AND o.acceptance_revision = '$candidate_digest'" \
      > "$evidence/candidate-fulfilled-count.txt"
    [[ "$(cat "$evidence/candidate-fulfilled-count.txt")" == 0 ]]
    cell exec postgres-0 -- psql -qAt -U release_demo -d release_orders \
      -c "SELECT o.order_id, o.acceptance_revision, o.accepted_at, a.completed_at FROM orders.orders o LEFT JOIN fulfillment.artifact a USING(order_id) WHERE o.order_id IN ('kind-stable-$release_id','kind-canary-$release_id') ORDER BY o.order_id" \
      > "$evidence/independent-effect-query.txt"
    start_forward "$WORKLOAD_NAMESPACE" service/orders-stable 8080 stable-status
    for cohort in stable canary; do
      curl -fsS "http://127.0.0.1:$forward_port/orders/kind-$cohort-$release_id" \
        > "$evidence/status-$cohort.json"
    done
    jq -e '.status=="COMPLETED"' "$evidence/status-stable.json" >/dev/null
    jq -e '.status=="ACCEPTED"' "$evidence/status-canary.json" >/dev/null
  fi
  git -C "$fixture" -c user.name='Release controller kind' -c user.email='release-controller@example.invalid' revert --no-edit "$sha" >&2
  revert_sha="$(git -C "$fixture" rev-parse HEAD)"
  publish_git
  jq -nc --arg sha "$revert_sha" '{gitopsSha:$sha,reason:"Revert rejected local candidate"}' \
    | curl -fsS -H "Authorization: Bearer $OPERATOR_TOKEN" -H 'Content-Type: application/json' \
      --data-binary @- "$control_url/v1/releases/$release_id/git-convergence" > "$evidence/revert-recorded.json"
  force_sync orders "$revert_sha"
  force_sync orders "$revert_sha"
  wait_release CONVERGED 180
  wait_weight 0 10
  snapshot git-converged
  if [[ "$scenario" == bad && -n "${REPAIR_TOKEN:-}" ]] &&
      jq -e 'any(.spec.template.spec.containers[].env[]; .name=="REPAIR_TOKEN")' "$evidence/git-converged-rollout.json" >/dev/null; then
    start_forward "$WORKLOAD_NAMESPACE" service/orders-stable 8080 repair
    repair_url="http://127.0.0.1:$forward_port"
    repair_id="$(uuidgen | tr '[:upper:]' '[:lower:]')"
    jq -nc --arg id "$repair_id" '{repair_id:$id,reason:"Complete the order stranded by the fault drill"}' > "$evidence/repair-request.json"
    for attempt in first retry; do
      curl -fsS --max-time 8 -H "X-Repair-Token: $REPAIR_TOKEN" -H 'Content-Type: application/json' \
        --data-binary "@$evidence/repair-request.json" "$repair_url/internal/repairs/orders/kind-canary-$release_id" \
        > "$evidence/repair-$attempt.json"
    done
    cmp "$evidence/repair-first.json" "$evidence/repair-retry.json"
    for ((i=0; i<30; i++)); do
      curl -fsS --max-time 5 "$repair_url/orders/kind-canary-$release_id" > "$evidence/repair-status.json" || true
      if jq -e '.status=="COMPLETED"' "$evidence/repair-status.json" >/dev/null; then break; fi
      sleep 1
    done
    jq -e '.status=="COMPLETED"' "$evidence/repair-status.json" >/dev/null
    cell exec postgres-0 -- psql -XqAt -U release_demo -d release_orders -v ON_ERROR_STOP=1 \
      -c "SELECT r.repair_id,a.work_id,a.completed_at FROM orders.repair_event r JOIN fulfillment.artifact a ON a.order_id = r.order_id AND a.work_id = r.new_work_id WHERE r.repair_id = '$repair_id'" \
      > "$evidence/repair-durable-effect.txt"
    [[ "$(wc -l < "$evidence/repair-durable-effect.txt")" -eq 1 ]]
  fi
fi
if [[ -n "$load_pid" ]]; then
  wait "$load_pid"
  load_pid=''
  jq -e '.http_codes["200"] > 0' "$evidence/load.json" >/dev/null
fi
printf '%s scenario verified. Artifacts in %s\n' "$scenario" "$evidence"
