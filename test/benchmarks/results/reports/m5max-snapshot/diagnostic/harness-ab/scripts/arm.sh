#!/usr/bin/env bash
# One arm's sweep through that arm's own snapshot scripts: arm.sh <arm checkout> <out dir>. The d64fb61ad0 server
# install copied inside the arm's checkout; PostgreSQL, one node, E1 uniform, 100,000 accounts, primed, on disk,
# unpinned, closed loop at 256, 1,024 and 4,096 clients (10 s warm-up, 30 s a step), the host recorded.
set -uo pipefail
export WOW_REPO="$1" SERVER_INSTALL="$1/test/benchmarks/results/e2e/installs/d64fb61ad0/benchmark-server"
# shellcheck source=/dev/null
. "$1/test/benchmarks/results/reports/m5max-snapshot/scripts/lib.sh"
OUT_ROOT="$2"
mkdir -p "$OUT_ROOT"
preflight "$WOW_INSTALL" || exit 1
record_environment "$OUT_ROOT"
C=(--backend=postgres --accounts="$ACCOUNTS" --heap=1g "${INSTALL_ARGS[@]}")
session_up "$OUT_ROOT/1-S-postgres" "${C[@]}" || exit 1
measure_sweep "$OUT_ROOT/1-S-postgres/e1-sweep" "${C[@]}" --scenario=E1 --distribution=uniform \
  --sweep --growth=4 --start-concurrency=256 --max-concurrency=4096 --step=30 --warm-up=10
session_down "$OUT_ROOT/1-S-postgres"
python3 -I "$LIB_DIR/summarize.py" "$OUT_ROOT" --json="$OUT_ROOT/summary.json" >"$OUT_ROOT/SUMMARY.md"
say "arm done"
