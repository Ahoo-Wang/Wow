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
# The one measurement that decides two mechanisms of the public command port (D650 and D654), each against its control:
#
#   ingress   one node:    webflux   (wow.http.direct-ingress.enabled=false)    against direct   (the default)
#   affinity  three nodes: roundrobin (a gateway choosing nodes in turn)        against affinity (the same gateway, its
#                          route marked for wow-gateway-affinity, the nodes sending Wow-Route-Hint)
#
#   ingress-affinity.sh quick|full [ingress|affinity] [<out>]
#
# Deposits (E1) at a fixed rate, on PostgreSQL with its data in memory (--tmpfs: the arms differ in CPU, not in the
# disk), the arms in turn and the order reversed every other round. `quick` checks that the arms take the paths they
# name and which way the difference points: two rounds, on any machine, and no figure of it is quoted anywhere.
# `full` is the run that decides, on the Apple M5 Max alone: 50 s of load a run and at most three rounds, about 18
# minutes for both suites. A suite stops after its second round, about 12 minutes for both, when each saving lies at
# least 5 points from the threshold on one side of it: a third round is then not expected to change the answer. Two
# rounds of one arm differed by at most 7% after 30 s of load, against a threshold of 10%, so longer runs buy little.
# Its rates leave the machine cores to spare (three nodes behind a gateway cost about 2 ms of CPU a command): a
# saturated machine's CPU says nothing of a command.
#
# The thresholds stand here, set before the first run (ingress-affinity.mjs applies them): a mechanism stays when it
# saves at least 10% of the CPU a command costs the processes Wow runs (the nodes, and the gateway where there is one)
# in the median of the rounds, and saves some in every round; affinity must also leave at most 5% of the commands to
# forward. A mechanism that misses its threshold is removed.
#
# What it does not say: nothing here runs CoSec, whose resolver turns the direct ingress off; and every command names
# an existing account, the shape affinity covers, while a creation without an id still goes round robin.
set -euo pipefail

HARNESS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HARNESS/../../.." && pwd)"
profile=${1:-}
suites=${2:-ingress affinity}
root=${3:-$REPO/test/benchmarks/results/e2e/$(date +%Y%m%d-%H%M%S)-ingress-affinity}
case "$profile" in
  quick) rounds=2; warm_up=10; measure=20; accounts=2000; ingress_rate=2000; affinity_rate=1500 ;;
  full) rounds=3; warm_up=20; measure=30; accounts=10000; ingress_rate=6650; affinity_rate=3000 ;;
  *) sed -n '14,38p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
log() { echo "[ingress-affinity] $*" >&2; }
# The machine for the whole run (lock.sh): other sessions' heavy work waits, and what already runs is waited for.
"$HARNESS/bench.sh" lock --owner="ingress-affinity-$$" --pid="$$" --wait
export WOW_BENCH_OWNER="ingress-affinity-$$"
trap '"$HARNESS/bench.sh" unlock --owner="$WOW_BENCH_OWNER"' EXIT
# The ingress says at info that it is off, and why.
SAY="--logging.level.me.ahoo.wow.spring.boot.http=info"

# One arm $3 of suite $1 in round $2.
arm() {
  local suite=$1 round=$2 name=$3 nodes=1 rate=$ingress_rate gateway="" args=$SAY
  case "$name" in
    webflux) args="$args --wow.http.direct-ingress.enabled=false" ;;
    direct) ;;
    roundrobin) nodes=3; rate=$affinity_rate; gateway="round-robin" ;;
    affinity) nodes=3; rate=$affinity_rate; gateway="affinity"; args="$args --wow.http.route-hint.enabled=true" ;;
  esac
  local out="$root/$suite/$round-$name-postgres/fixed"
  mkdir -p "$out"
  log "$suite, round $round: $name"
  "$HARNESS/bench.sh" run --backend=postgres --tmpfs --scenario=E1 --nodes="$nodes" --rate="$rate" \
    --accounts="$accounts" --warm-up="$warm_up" --measure="$measure" ${gateway:+--gateway="$gateway"} \
    --server-args="$args" --label="$suite-$name" --out="$out" >"$out/bench.log" 2>&1 ||
    { log "$name failed; see $out/bench.log"; tail -5 "$out/bench.log" >&2; exit 1; }
}

for suite in $suites; do
  case "$suite" in
    ingress) arms=(webflux direct) ;;
    affinity) arms=(roundrobin affinity) ;;
    *) log "no suite $suite: ingress or affinity"; exit 2 ;;
  esac
  for round in $(seq 1 "$rounds"); do
    if [ $((round % 2)) = 1 ]; then arm "$suite" "$round" "${arms[0]}"; arm "$suite" "$round" "${arms[1]}"
    else arm "$suite" "$round" "${arms[1]}"; arm "$suite" "$round" "${arms[0]}"; fi
    if [ "$round" = 2 ] && [ "$rounds" -gt 2 ] &&
      node "$HARNESS/ingress-affinity.mjs" --decided "$root/$suite" "${arms[0]}" "${arms[1]}"; then
      log "$suite: decided after two rounds"
      break
    fi
  done
  node "$HARNESS/ingress-affinity.mjs" "$root/$suite" "${arms[0]}" "${arms[1]}" | tee "$root/$suite.md"
done
log "results in $root"
