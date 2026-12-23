#!/usr/bin/env bash
#
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#      http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# What the gateway's partition affinity (D654) saves: three nodes behind one Spring Cloud Gateway, `roundrobin` (the
# gateway chooses nodes in turn) against `affinity` (the same gateway, its route marked for wow-gateway-affinity, the
# nodes sending Wow-Route-Hint).
#
#   gateway-affinity.sh quick|full [<out>]
#
# Deposits (E1) at a fixed rate, on PostgreSQL with its data in memory (--tmpfs: the arms differ in CPU, not in the
# disk), the arms in turn and the order reversed every other round. `quick` checks that the arms take the paths they
# name and which way the difference points: two rounds, on any machine, and no figure of it is quoted anywhere.
# `full` is the run that decides, on the Apple M5 Max alone: 50 s of load a run and at most three rounds, about 10
# minutes, or 7 when each of the first two savings lies at least 5 points from the threshold on one side of it: a third
# round is then not expected to change the answer. Its rate leaves the machine cores to spare (three nodes behind a
# gateway cost about 2 ms of CPU a command): a saturated machine's CPU says nothing of a command.
#
# The threshold stands here, set before the first run (gateway-affinity.mjs applies it): affinity earns its place when
# it saves at least 10% of the CPU a command costs the nodes and the gateway in the median of the rounds, saves some in
# every round, and leaves at most 5% of the commands to forward.
#
# What it does not say: neither arm pays for CoSec's pipeline in the gateway, everything runs on one host, and every
# command names an existing account, the shape affinity covers, while a creation without an id still goes round robin.
set -euo pipefail

HARNESS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HARNESS/../../.." && pwd)"
profile=${1:-}
root=${2:-$REPO/test/benchmarks/results/e2e/$(date +%Y%m%d-%H%M%S)-gateway-affinity}
case "$profile" in
  quick) rounds=2; warm_up=10; measure=20; accounts=2000; rate=1500 ;;
  full) rounds=3; warm_up=20; measure=30; accounts=10000; rate=3000 ;;
  *) sed -n '14,33p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
log() { echo "[gateway-affinity] $*" >&2; }
# The machine for the whole run (lock.sh): other sessions' heavy work waits, and what already runs is waited for.
"$HARNESS/bench.sh" lock --owner="gateway-affinity-$$" --pid="$$" --wait
export WOW_BENCH_OWNER="gateway-affinity-$$"
trap '"$HARNESS/bench.sh" unlock --owner="$WOW_BENCH_OWNER"' EXIT

# The arm $2 in round $1.
arm() {
  local round=$1 name=$2 gateway="round-robin" args=""
  if [ "$name" = affinity ]; then gateway="affinity"; args="--wow.http.route-hint.enabled=true"; fi
  local out="$root/$round-$name-postgres/fixed"
  mkdir -p "$out"
  log "round $round: $name"
  "$HARNESS/bench.sh" run --backend=postgres --tmpfs --scenario=E1 --nodes=3 --rate="$rate" --accounts="$accounts" \
    --warm-up="$warm_up" --measure="$measure" --gateway="$gateway" --server-args="$args" --label="$name" \
    --out="$out" >"$out/bench.log" 2>&1 ||
    { log "$name failed; see $out/bench.log"; tail -5 "$out/bench.log" >&2; exit 1; }
}

for round in $(seq 1 "$rounds"); do
  if [ $((round % 2)) = 1 ]; then arm "$round" roundrobin; arm "$round" affinity
  else arm "$round" affinity; arm "$round" roundrobin; fi
  if [ "$round" = 2 ] && [ "$rounds" -gt 2 ] && node "$HARNESS/gateway-affinity.mjs" --decided "$root"; then
    log "decided after two rounds"
    break
  fi
done
node "$HARNESS/gateway-affinity.mjs" "$root" | tee "$root/gateway-affinity.md"
log "results in $root"
