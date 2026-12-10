#!/usr/bin/env bash
#
# One item of the M5 Max sizing measurements (#8744) in one go: it waits until the machine is quiet (the snapshot's
# quiet rule), checks it (the snapshot's preflight: no other JVM but those in ALLOW_JVM_PIDS), samples the host for the
# whole item, runs run.mjs's suites of the item, and judges each measurement by the samples around it (the Axon
# comparison's window.py).
#
#   ALLOW_JVM_PIDS="<pid>..." run-all.sh <light|cold|sustainable|cost>
#
# WOW_REPO names the checkout measured (by default the one this script is in), with the builds of `bench.sh build`,
# and BENCH_OUT the item's raw output (by default results/e2e/m5max-capacity/<item>). The helpers are the snapshot's
# (m5max-snapshot/scripts/lib.sh, summarize.py).
set -uo pipefail

item="${1:?usage: run-all.sh <light|cold|sustainable|cost>}"
here="$(cd "$(dirname "$0")" && pwd)"
export WOW_REPO="${WOW_REPO:-$(git -C "$here" rev-parse --show-toplevel)}"
JAVA_HOME="$(/usr/libexec/java_home -v 25)"
export JAVA_HOME
SNAPSHOT="$WOW_REPO/test/benchmarks/results/reports/m5max-snapshot/scripts"
# shellcheck source=../../m5max-snapshot/scripts/lib.sh
. "$SNAPSHOT/lib.sh"
OUT_ROOT="${BENCH_OUT:-$REPO/test/benchmarks/results/e2e/m5max-capacity/$item}"

mkdir -p "$OUT_ROOT"
say "waiting for a quiet host"
if ! wait_quiet; then say "the host stayed busy for $QUIET_MAX_SECONDS s; not started"; exit 3; fi
preflight "$WOW_INSTALL" || exit 1
record_environment "$OUT_ROOT"
host_record "$OUT_ROOT/host.txt" begin
sampler_start "$OUT_ROOT/host-load.tsv"
say "$item into $OUT_ROOT"
node "$here/run.mjs" "$item" "$OUT_ROOT" 2>&1 | stamp >"$OUT_ROOT/run.log"
status=${PIPESTATUS[0]}
sampler_stop
host_record "$OUT_ROOT/host.txt" end
"$B" down >/dev/null 2>&1 || true
python3 -I "$WOW_REPO/test/benchmarks/results/reports/m5max-axon/scripts/window.py" "$SNAPSHOT/summarize.py" "$OUT_ROOT" >"$OUT_ROOT/window.md"
verdict=$?
say "done: run.mjs $status, window.py $verdict (window.md), the report in $OUT_ROOT/report.md"
exit "$status"
