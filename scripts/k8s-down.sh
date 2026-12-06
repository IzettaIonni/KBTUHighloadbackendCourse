#!/usr/bin/env bash
# Deletes the kind cluster with everything in it (data included).
source "$(dirname "$0")/k8s-lib.sh"
kind delete cluster --name "$CLUSTER"
