#!/usr/bin/env bash
# The whole SIS #4 measurement after scripts/k8s-up.sh and k8s-load.sh: stages K0..K4, then the fault experiments
# with and without the resilience patterns, then results/sis4/results.md. ~1.5 h; every step logs to
# results/sis4/run.log.
#   scripts/k8s-all.sh
source "$(dirname "$0")/k8s-lib.sh"

log="$RESULTS/run.log"
step() {
    echo "### $(date '+%H:%M:%S') $*" | tee -a "$log"
    "$@" 2>&1 | tee -a "$log"
}

for stage in K0 K1 K2 K3 K4; do
    step scripts/k8s-stage.sh "$stage"
done
step scripts/k8s-faults.sh
step python3 scripts/k8s-report.py "$RESULTS"
echo "### $(date '+%H:%M:%S') all done" | tee -a "$log"
