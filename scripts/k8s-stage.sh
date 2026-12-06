#!/usr/bin/env bash
# One stage of the SIS #4 load test in the kind cluster (scripts/k8s-up.sh and k8s-load.sh first):
#   1. settings of the stage (k8s/stages/K<n>.env → ConfigMap), 2 API pods (the HPA of K3/K4 comes after step 2),
#      the worker (Kafka consumers) from K2 on; restart, wait until ready; empty Redis (every stage starts cold);
#   2. 60 s warm-up at 200 req/s (below the capacity of every stage, so the ramp starts without a backlog) (JIT, caches; not kept);
#   3. the ramp (LoadRamp, open model) while the pods, the HPA and the CPU are sampled every 5 s;
#   4. what Postgres saw (pg_stat_statements) and the Prometheus series of the run (scripts/k8s-metrics.sh).
#
#   scripts/k8s-stage.sh K0|K1|K2|K3|K4
#   RAMP_OPTS="-Dramp.steps=200,400 -Dramp.stepSeconds=20" scripts/k8s-stage.sh K0       quick try
# Output: results/sis4/K<n>_ramp.csv, K<n>_pods.csv, K<n>_db.txt, K<n>_metrics/*.csv
source "$(dirname "$0")/k8s-lib.sh"

stage=${1:?usage: scripts/k8s-stage.sh K0|K1|K2|K3|K4}
[ -f "k8s/stages/$stage.env" ] || die "no k8s/stages/$stage.env"
case "$stage" in
    K0|K1) workers=0 hpa=0 ;;
    K2) workers=1 hpa=0 ;;
    K3|K4) workers=1 hpa=1 ;;
    *) die "stage must be K0..K4" ;;
esac
posts=$(sql_k8s "SELECT coalesce(max(id), 0) FROM posts")
[ "$posts" -gt 0 ] || die "no data: scripts/k8s-load.sh"
echo "== $stage: $(grep -m1 '^#' "k8s/stages/$stage.env" | sed 's/^# //')"

# 1. settings and pods
apply_config "$stage"
# every stage starts with 2 API pods; the HPA of K3/K4 is applied after the warm-up, so the ramp shows it scaling
# out (applied before, it already scaled out on the warm-up load)
k delete hpa blog-api --ignore-not-found
k scale deployment/blog-api --replicas=2
k scale deployment/blog-worker --replicas="$workers"
k rollout restart deployment/blog-api
wait_rollout deployment/blog-api
if [ "$workers" -gt 0 ]; then
    k rollout restart deployment/blog-worker
    wait_rollout deployment/blog-worker
fi
k exec deploy/redis -- redis-cli FLUSHALL >/dev/null
k get pods

# 2. warm-up, its CSV is not kept
ramp -Dramp.stage="${stage}_warmup" -Dramp.steps=200 -Dramp.stepSeconds=60 >/dev/null
rm -f "${RESULTS:?}/${stage:?}_warmup_ramp.csv"
if [ "$hpa" = 1 ]; then
    k apply -f k8s/hpa.yaml
fi

# 3. the ramp with a sampler: ready API pods, HPA (current/desired), CPU of the API pods (metrics-server, millicores),
#    and the pages the node swapped in + out since the start (/proc/vmstat of the kind node): a run is only valid if
#    this stays ~0, a swapping node turns every GC into seconds of page faults (seen with a 4 GB Docker VM)
sql_k8s "SELECT pg_stat_statements_reset()" >/dev/null
pods_csv="$RESULTS/${stage}_pods.csv"
echo "epoch_s,api_ready,hpa_current,hpa_desired,worker_ready,api_cpu_m,node_swapped_pages" > "$pods_csv"
swapped() { docker exec "$CLUSTER-control-plane" awk '/^pswp(in|out) /{s+=$2} END {print s}' /proc/vmstat; }
swap0=$(swapped)
(
    while true; do
        ready=$(k get deployment blog-api -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)
        wready=$(k get deployment blog-worker -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)
        hcur=$(k get hpa blog-api -o jsonpath='{.status.currentReplicas}' 2>/dev/null || true)
        hdes=$(k get hpa blog-api -o jsonpath='{.status.desiredReplicas}' 2>/dev/null || true)
        cpu=$(k top pods -l app=blog-api --no-headers 2>/dev/null | awk '{gsub("m","",$2); s+=$2} END {print s+0}')
        echo "$(date +%s),${ready:-0},${hcur:-},${hdes:-},${wready:-0},$cpu,$(( $(swapped) - swap0 ))" >> "$pods_csv"
        sleep 5
    done
) &
sampler=$!
trap 'kill $sampler 2>/dev/null || true' EXIT
start=$(date +%s)
# shellcheck disable=SC2086 # RAMP_OPTS is a list of arguments
ramp -Dramp.stage="$stage" ${RAMP_OPTS:-}
end=$(date +%s)
kill "$sampler" 2>/dev/null || true
wait "$sampler" 2>/dev/null || true

# 4. database and Prometheus
{
    echo "$stage, Postgres during the ramp (pg_stat_statements, top 15 by total time):"
    psql_k8s -c "SELECT calls, round(total_exec_time::numeric, 1) AS total_ms, round(mean_exec_time::numeric, 3) AS mean_ms,
                        round(max_exec_time::numeric, 1) AS max_ms, rows,
                        left(regexp_replace(query, '\s+', ' ', 'g'), 110) AS query
                 FROM pg_stat_statements
                 WHERE dbid = (SELECT oid FROM pg_database WHERE datname = 'blog') AND query NOT LIKE '%pg_stat%'
                 ORDER BY total_exec_time DESC LIMIT 15"
    echo "outbox backlog now: $(sql_k8s "SELECT count(*) FROM outbox")"
} > "$RESULTS/${stage}_db.txt"
"$ROOT/scripts/k8s-metrics.sh" "$stage" "$start" "$end"
echo "== $stage done: $RESULTS/${stage}_ramp.csv, ${stage}_pods.csv, ${stage}_db.txt, ${stage}_metrics/"
