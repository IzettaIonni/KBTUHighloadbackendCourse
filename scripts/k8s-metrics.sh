#!/usr/bin/env bash
# Prometheus series of one run (every 5 s), one CSV per question of the bottleneck analysis.
#   scripts/k8s-metrics.sh <name> <start epoch s> <end epoch s>
source "$(dirname "$0")/k8s-lib.sh"

name=${1:?usage: scripts/k8s-metrics.sh <name> <start> <end>}
start=${2:?start}
end=${3:?end}
out="$RESULTS/${name}_metrics"
mkdir -p "$out"
PROM=http://localhost:9090

query() {
    local file=$1 promql=$2
    curl -s --get "$PROM/api/v1/query_range" --data-urlencode "query=$promql" \
        --data-urlencode "start=$start" --data-urlencode "end=$end" --data-urlencode "step=5" |
        python3 -I -c '
import json, sys
data = json.load(sys.stdin)
if data.get("status") != "success":
    print("error," + json.dumps(data)); sys.exit(0)
series = data["data"]["result"]
names = [";".join(f"{k}={v}" for k, v in sorted(s["metric"].items()) if k != "__name__") or "value" for s in series]
rows = {}
for i, s in enumerate(series):
    for t, v in s["values"]:
        rows.setdefault(int(t), {})[i] = v
print("epoch_s," + ",".join(names))
for t in sorted(rows):
    print(str(t) + "," + ",".join(rows[t].get(i, "") for i in range(len(series))))
' > "$out/$file.csv"
}

api='app="blog-api",uri!~"/actuator.*"'
# latency seen by the server over all API pods (the client side, incl. ingress and queueing, is the ramp CSV)
query server_p99_ms "1000 * histogram_quantile(0.99, sum by (le) (rate(http_server_requests_seconds_bucket{$api}[30s])))"
query server_rps "sum(rate(http_server_requests_seconds_count{$api}[30s]))"
query status_rps "sum by (status) (rate(http_server_requests_seconds_count{$api}[30s]))"
# CPU and throttling per container: is a pod CPU-bound, does the limit cut it?
query cpu_cores "sum by (pod, container) (rate(container_cpu_usage_seconds_total{container!=\"\",container!=\"POD\"}[30s]))"
query throttled_ratio "sum by (pod) (rate(container_cpu_cfs_throttled_periods_total{container=\"app\"}[30s])) / sum by (pod) (rate(container_cpu_cfs_periods_total{container=\"app\"}[30s]))"
# the connection pool: requests waiting for a connection, and for how long
query hikari_pending "sum by (pod) (hikaricp_connections_pending{app=\"blog-api\"})"
query hikari_acquire_ms "1000 * sum by (pod) (rate(hikaricp_connections_acquire_seconds_sum{app=\"blog-api\"}[30s])) / sum by (pod) (rate(hikaricp_connections_acquire_seconds_count{app=\"blog-api\"}[30s]))"
# cache: hit ratio per level, loads that reached Postgres
query cache_hit_ratio "sum by (level) (rate(blog_cache_requests_total{result=\"hit\"}[30s])) / sum by (level) (rate(blog_cache_requests_total[30s]))"
query cache_loads_rps "sum(rate(blog_cache_loads_total[30s]))"
# Kafka: events not applied yet, outbox rows not sent yet, likes that fell back to the synchronous path
query kafka_lag "max by (topic) (kafka_consumer_fetch_manager_records_lag_max)"
query outbox_backlog "max(blog_outbox_backlog)"
query likes_path_rps "sum by (path) (rate(blog_likes_total[30s]))"
# resilience: circuit breaker states and the calls they skipped while open; free rate limiter permits and bulkhead
# slots (Resilience4j exports these two only as gauges; their rejections are the 429 / 503 of status_rps)
query circuit_state "max by (name, state) (resilience4j_circuitbreaker_state)"
query breaker_not_permitted_rps "sum by (name) (rate(resilience4j_circuitbreaker_not_permitted_calls_total[30s]))"
query ratelimiter_free_permits "min(resilience4j_ratelimiter_available_permissions)"
query bulkhead_free_slots "min(resilience4j_bulkhead_available_concurrent_calls)"
# JVM: GC pause time per second per pod
query gc_pause_ms_per_s "1000 * sum by (pod) (rate(jvm_gc_pause_seconds_sum{app=\"blog-api\"}[30s]))"
echo "metrics: $out"
