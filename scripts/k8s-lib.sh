# Helpers of the SIS #4 scripts (sourced, not run). Works with the bash 3.2 of macOS.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
RESULTS="$ROOT/results/sis4"
mkdir -p "$RESULTS"
NS=blog
CLUSTER=blog
URL=http://localhost:8088          # ingress-nginx through the kind port mapping (curl from the Mac)
# The load generator runs in a container on the Docker network "kind" and sends to port 80 of the node, where the
# ingress listens. Not through localhost:8088: the port forwarding of Docker Desktop (a user-space proxy on the Mac)
# stops accepting connections at a few hundred concurrent ones (seen in the first K0 run: 1000 connections stuck in
# SYN_SENT on the Mac while the pods were idle), so it would measure the proxy instead of the cluster.
LOADGEN_URL=http://blog-control-plane
LOADGEN_CPUS=1.5                   # its share of the 6 CPUs of the Docker VM, the cluster has the rest
# Steps from well below to above the capacity of this laptop cluster (2 API pods of K0 still hold 1000 req/s at
# p99 < 20 ms once the Docker VM is not swapped by macOS; the knee is searched up to 3000).
# At most 1000 requests in flight: beyond the knee every further connection only adds kernel socket buffers, which
# count against the memory limit of the pod (pods were OOM-killed with 4000 open connections).
RAMP_STEPS=${RAMP_STEPS:-250,500,1000,1500,2000,2500,3000}
RAMP_MAX_IN_FLIGHT=${RAMP_MAX_IN_FLIGHT:-1000}

die() {
    echo "error: $*" >&2
    exit 1
}

need() {
    command -v "$1" >/dev/null 2>&1 || die "$1 is not installed (brew install $2)"
}

k() {
    kubectl --context "kind-$CLUSTER" -n "$NS" "$@"
}

# psql in the Postgres pod; stdin is passed through
psql_k8s() {
    k exec -i postgres-0 -- psql -X -U postgres -d blog -v ON_ERROR_STOP=1 "$@"
}

sql_k8s() {
    psql_k8s -At -c "$1"
}

wait_rollout() {
    k rollout status "$1" --timeout=300s
}

# LoadRamp (src/main/java/.../bench/LoadRamp.java) from the application image, which has it and Jackson in its jar
#   ramp -Dramp.stage=K0 [-Dramp.steps=...]       results go to results/sis4
ramp() {
    local posts
    posts=$(sql_k8s "SELECT coalesce(max(id), 0) FROM posts")
    docker run --rm --network kind --cpus "$LOADGEN_CPUS" -u 0 -v "$RESULTS:/results" --entrypoint java \
        blogplatform:sis4 -Xmx384m -Dramp.dir=/results -Dramp.url="$LOADGEN_URL" -Dramp.posts="$posts" \
        -Dramp.steps="$RAMP_STEPS" -Dramp.maxInFlight="$RAMP_MAX_IN_FLIGHT" "$@" \
        -Dloader.main=kz.insar.blogplatform.bench.LoadRamp -cp /app/app.jar \
        org.springframework.boot.loader.launch.PropertiesLauncher
}

# the stage settings: k8s/stages/K<n>.env becomes the ConfigMap blog-config
apply_config() {
    k create configmap blog-config --from-env-file="k8s/stages/$1.env" --dry-run=client -o yaml | k apply -f -
}
