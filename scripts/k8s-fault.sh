#!/usr/bin/env bash
# Fault experiment: constant load, a dependency is stopped for 60 s and started again.
# Run it once with the K3 settings (no resilience patterns) and once with K4 (circuit breakers etc.) and compare the
# latency and the errors per 5 s window while the dependency is down and while it recovers.
#   scripts/k8s-stage.sh K3 && scripts/k8s-fault.sh redis
#   scripts/k8s-stage.sh K4 && scripts/k8s-fault.sh redis
#   scripts/k8s-fault.sh redis|kafka [rate]        default rate 200 req/s (below the capacity of K3/K4, so the only disturbance is the fault)
# Output: results/sis4/<K3|K4>_fault_<target>_ramp.csv, ..._events.txt, ..._metrics/
source "$(dirname "$0")/k8s-lib.sh"

target=${1:?usage: scripts/k8s-fault.sh redis|kafka [rate]}
rate=${2:-200}
case "$target" in
    redis) kind=deployment ;;
    kafka) kind=statefulset ;;
    *) die "target must be redis or kafka" ;;
esac
resilience=$(k get configmap blog-config -o jsonpath='{.data.BLOG_RESILIENCE_ENABLED}')
stage=$([ "$resilience" = true ] && echo K4 || echo K3)
name="${stage}_fault_${target}"
events="$RESULTS/${name}_events.txt"
: > "$events"

echo "== $name: $rate req/s for 180 s, $target down from 40 s to 100 s"
(
    sleep 40
    echo "$(date +%s) $target down" | tee -a "$events"
    k scale "$kind/$target" --replicas=0
    sleep 60
    echo "$(date +%s) $target up" | tee -a "$events"
    k scale "$kind/$target" --replicas=1
) &
swapped() { docker exec "$CLUSTER-control-plane" awk '/^pswp(in|out) /{s+=$2} END {print s}' /proc/vmstat; }
swap0=$(swapped)
start=$(date +%s)
ramp -Dramp.stage="$name" -Dramp.steps="$rate" -Dramp.stepSeconds=180
end=$(date +%s)
wait
echo "node swapped pages during the run: $(( $(swapped) - swap0 ))" | tee -a "$events"
k rollout status "$kind/$target" --timeout=120s
"$ROOT/scripts/k8s-metrics.sh" "$name" "$start" "$end"
