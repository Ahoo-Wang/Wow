#!/usr/bin/env bash
# The harness A/B for the clean snapshot's PostgreSQL E1 (A B B A, one lock hold): A = 10959ce1cf's harness and load
# generator (the 2026-12-08 snapshot's), B = main 5617e69f50's, MODE=clean; the same d64fb61ad0 server in both.
# THP guard: the three THP values are read (read-only, from a container) before and after each round; the batch starts
# only once they read madvise / madvise / 511, and a round that does not read them at both ends is moved aside as
# <n>-<arm>.void-thp-<k> and runs again (at most twice).
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
A="${ARM_A:?the checkout at 10959ce1cf}"
B="${ARM_B:?the checkout at 5617e69f50}"
root="$B/test/benchmarks/results/e2e/harness-ab-20261209"
PINNED='mongo:8.0.38@sha256:9441accde1ef1963cd2c03f8b375d0e68fd0eec1ee087fb5735a4a688023e4f4'
export WOW_BENCH_OWNER=harness-ab-pg-e1 MODE=clean ALLOW_JVM_PIDS="${ALLOW_JVM_PIDS:?}"
lockb="$B/test/benchmarks/harness/bench.sh"
thp() {
  local f v out=""
  for f in enabled defrag khugepaged/max_ptes_none; do
    v=$(docker run --rm --cpuset-cpus=15 "$PINNED" cat "/sys/kernel/mm/transparent_hugepage/$f" 2>/dev/null)
    v=$(echo "$v" | awk '{ if (match($0, /\[[^]]*\]/)) print substr($0, RSTART + 1, RLENGTH - 2); else print $1 }')
    out="$out${out:+ }$(basename "$f")=$v"
  done
  echo "$out"
}
defaults() { [ "$1" = "enabled=madvise defrag=madvise max_ptes_none=511" ]; }
wait_defaults() {
  local v deadline=$(( $(date +%s) + 3600 ))
  while v=$(thp); ! defaults "$v"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ab] THP never read the defaults in 60 min ($v)"; exit 2; }
    sleep 10
  done
}
mkdir -p "$root"
echo "[ab] waiting for THP defaults $(date -u +%FT%TZ): $(thp)"
wait_defaults
"$lockb" lock --owner="$WOW_BENCH_OWNER" --pid=$$ --wait --quiet-wait=0 || { echo "[ab] lock refused"; exit 1; }
trap '"$lockb" unlock --owner="$WOW_BENCH_OWNER" >/dev/null 2>&1; "$lockb" down >/dev/null 2>&1' EXIT
echo "[ab] lock held $(date -u +%FT%TZ)"
i=0
for arm in A B B A; do
  i=$((i + 1))
  if [ "$arm" = A ]; then checkout=$A; else checkout=$B; fi
  for attempt in 1 2 3; do
    wait_defaults
    before=$(thp)
    echo "[ab] round $i arm $arm attempt $attempt start $(date -u +%FT%TZ) THP $before"
    "$here/arm.sh" "$checkout" "$root/$i-$arm"; status=$?
    after=$(thp)
    printf 'before %s\nafter %s\n' "$before" "$after" >"$root/$i-$arm/thp.txt"
    echo "[ab] round $i arm $arm exit=$status $(date -u +%FT%TZ) THP $after"
    if defaults "$before" && defaults "$after"; then break; fi
    echo "[ab] round $i arm $arm void: THP not the defaults at both ends; again"
    mv "$root/$i-$arm" "$root/$i-$arm.void-thp-$attempt"
  done
done
echo "[ab] done $(date -u +%FT%TZ)"
