#!/usr/bin/env bash
# The fault experiments of SIS #4: Redis and then Kafka stopped for 60 s under 200 req/s, once with the settings of K3
# (no resilience patterns) and once with K4 (circuit breakers, rate limiter, bulkhead). Both on 2 fixed API pods
# without the HPA, so the only difference between the two runs is the resilience patterns (with the HPA, the start
# of a new pod on the saturated laptop node disturbed the runs more than the fault itself, see REPORT.md).
#   scripts/k8s-faults.sh
# Output: results/sis4/K3_fault_*, K4_fault_* (see scripts/k8s-fault.sh)
source "$(dirname "$0")/k8s-lib.sh"

for stage in K3 K4; do
    echo "== faults with the settings of $stage, 2 API pods, no HPA"
    apply_config "$stage"
    k delete hpa blog-api --ignore-not-found
    k scale deployment/blog-api --replicas=2
    k scale deployment/blog-worker --replicas=1
    k rollout restart deployment/blog-api deployment/blog-worker
    wait_rollout deployment/blog-api
    wait_rollout deployment/blog-worker
    k exec deploy/redis -- redis-cli FLUSHALL >/dev/null
    ramp -Dramp.stage="${stage}_faults_warmup" -Dramp.steps=200 -Dramp.stepSeconds=60 >/dev/null
    rm -f "${RESULTS:?}/${stage:?}_faults_warmup_ramp.csv"
    "$ROOT/scripts/k8s-fault.sh" redis
    "$ROOT/scripts/k8s-fault.sh" kafka
done
