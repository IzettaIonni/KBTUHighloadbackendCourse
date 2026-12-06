#!/usr/bin/env bash
# Creates the kind cluster of SIS #4 and deploys everything (stage K0 settings, no data yet: scripts/k8s-load.sh).
#   scripts/k8s-up.sh                 cluster + addons + build + deploy
#   SKIP_BUILD=1 scripts/k8s-up.sh    redeploy without rebuilding the jar
# Needs: Docker Desktop running with >= 6 CPUs and 6 GB for its VM, kind, kubectl (brew install kind kubectl).
source "$(dirname "$0")/k8s-lib.sh"

need docker docker
need kind kind
need kubectl kubectl
docker info >/dev/null 2>&1 || die "Docker is not running"
echo "Docker VM: $(docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes')"

if ! kind get clusters 2>/dev/null | grep -qx "$CLUSTER"; then
    kind create cluster --config k8s/kind-config.yaml
fi
kubectl config use-context "kind-$CLUSTER" >/dev/null

# metrics-server: CPU of the pods for the HPA and kubectl top. kind's kubelet has a self-signed certificate.
if ! kubectl -n kube-system get deployment metrics-server >/dev/null 2>&1; then
    kubectl apply -f https://github.com/kubernetes-sigs/metrics-server/releases/download/v0.9.1/components.yaml
    kubectl -n kube-system patch deployment metrics-server --type=json \
        -p '[{"op":"add","path":"/spec/template/spec/containers/0/args/-","value":"--kubelet-insecure-tls"}]'
fi
# ingress-nginx, the kind variant (listens on port 80 of the node, mapped to localhost:8088)
if ! kubectl get namespace ingress-nginx >/dev/null 2>&1; then
    kubectl apply -f https://kind.sigs.k8s.io/examples/ingress/deploy-ingress-nginx.yaml
fi
kubectl -n ingress-nginx rollout status deployment/ingress-nginx-controller --timeout=300s
kubectl -n kube-system rollout status deployment/metrics-server --timeout=300s

if [ "${SKIP_BUILD:-0}" != 1 ]; then
    ./mvnw -q package -DskipTests
    docker build -t blogplatform:sis4 .
fi
kind load docker-image blogplatform:sis4 --name "$CLUSTER"

kubectl apply -f k8s/namespace.yaml
k create configmap pg-init --from-file=1-schema.sql=db/schema.sql --from-file=2-indexes.sql=db/indexes.sql \
    --from-file=3-async.sql=db/async.sql --dry-run=client -o yaml | k apply -f -
kubectl apply -k k8s
for s in statefulset/postgres statefulset/kafka deployment/redis deployment/prometheus deployment/blog-api; do
    wait_rollout "$s"
done
k get pods -o wide
echo "API: $URL/posts   Prometheus: http://localhost:9090   next: scripts/k8s-load.sh"
