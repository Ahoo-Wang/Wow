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
# bench.sh's ABBA comparison on one machine (`abba`), sourced by bench.sh: its helpers and settings are in scope.
#
#   bench.sh abba --backend=postgres --scenario=E1 --concurrencies=1024,4096 [--sweeps=2] [--step=30] [--warm-up=10]
#                 [--wait[=<seconds>]] (behind another batch's lock, lock.sh)
#                 --arm='main|<install>|<server args>' --arm='branch|<install>|<server args>' [--out=<root>]
#                 [--profile=constrained] [options]
#
# Each arm is its name, the server's install (empty: this tree's) and its servers' arguments, `|` between them. For
# each sweep the arms run in turn, the order reversed every other sweep (A B, B A, ...), each a fresh `bench.sh
# saturate` (empty stores, seeded and checked) at the given steps, its servers with the `bench-pipeline` line on (--mode=diagnostic, the default; --mode=clean leaves it off), into
# <root>/<sweep>-<arm>-<backend>/sweep with its output stamped (each line's epoch seconds), so each step's window
# can be read from the line. Every other option goes to each sweep, the harness's own (--prime, --seed-concurrency,
# --nodes, --heap, ...) and the load generator's alike; one a sweep cannot take from abba is refused, named: --install
# and --server-args (each --arm names its own), --reuse (each sweep starts fresh), and with --profile the --store-cpus
# and --bus-cpus it sets. Then bench-abba.mjs, run with node (bench_node), writes the table, <root>/abba.md: whether
# each sweep was primed, each step a sweep, the arms' ratio to the first, each arm's own spread, the refused share,
# and the line's calls, clock and windows over each step. --profile=constrained puts the store and Kafka each on one
# CPU of the containers' VM (`--store-cpus=1 --bus-cpus=2`), as the paired suites lay them out on a runner of four, so
# what a store with no core to spare does is measured here; the node, a host JVM, is not pinned (macOS has no CPU
# affinity), and the table gives each step's store and Kafka cores from their cgroups. It refuses to start while the
# harness's containers are up (another run measuring on them, which a sweep's start would take down), unless --force.
abba() {
  parse "$@"
  BACKEND=$(opt backend postgres)
  local scenario sweeps root arms=() argument
  scenario=$(opt scenario E1)
  sweeps=$(opt sweeps 2)
  root=$(opt out "$REPO/test/benchmarks/results/e2e/$(date +%Y%m%d-%H%M%S)-abba-$BACKEND")
  for argument in "$@"; do
    case "$argument" in --arm=*) arms+=("${argument#--arm=}") ;; esac
  done
  if [ ${#arms[@]} -lt 2 ]; then log "abba needs two --arm='name|install|server args' at least"; exit 2; fi
  if [ -z "$(opt concurrencies "")" ]; then log "abba needs --concurrencies"; exit 2; fi
  # What goes to each sweep: every option given but the ones abba reads or passes itself, from the arguments, not from
  # PASS, which holds the load generator's alone. One a sweep cannot take from abba is refused, never dropped.
  local rest=()
  for argument in "$@"; do
    case "$argument" in
      --arm=* | --sweeps=* | --scenario=* | --concurrencies=* | --step=* | --warm-up=* | --accounts=*) ;;
      --backend=* | --out=* | --force | --force=* | --wait | --wait=* | --profile=* | --mode=*) ;;
      --install=* | --server-args=*)
        log "abba does not take ${argument%%=*}: each --arm='name|install|server args' names its own"; exit 2 ;;
      --reuse | --reuse=*) log "abba does not take --reuse: each sweep is a fresh saturate"; exit 2 ;;
      --store-cpus=* | --bus-cpus=*)
        if [ -n "$(opt profile "")" ]; then
          log "abba does not take ${argument%%=*} with --profile: the profile sets the store's and Kafka's CPUs"; exit 2
        fi
        rest+=("$argument") ;;
      *) rest+=("$argument") ;;
    esac
  done
  # The measurement mode (#8669): diagnostic by default, since the table reads the servers' bench-pipeline line; with
  # --mode=clean the servers run without it, and the table has the throughput, the latencies and the cores alone.
  local mode; mode=$(opt mode diagnostic)
  local pipeline=""
  case "$mode" in
    diagnostic) pipeline="--bench.pipeline.enabled=true" ;;
    clean) ;;
    *) log "--mode is clean or diagnostic, not $mode"; exit 2 ;;
  esac
  # The batch lock first, held for the whole batch (lock.sh); --wait queues behind another batch.
  local owner="abba-$$"
  lock_take "$owner" "$$" "$(lock_wait_option)" || exit 2
  export WOW_BENCH_OWNER=$owner
  # However abba ends, its host sampler (below) ends with it.
  ABBA_SAMPLER=""
  trap 'if [ -n "$ABBA_SAMPLER" ]; then kill "$ABBA_SAMPLER" 2>/dev/null || true; fi; lock_release "$WOW_BENCH_OWNER"' EXIT
  # Under the lock, a second guard: every sweep starts by taking the harness down, and with its containers up another
  # run is measuring on them.
  local running
  running=$(docker ps --format '{{.Names}}' --filter name=wow-e2e-bench- | paste -sd, - || true)
  if [ -n "$running" ] && [ "$(opt force false)" != true ]; then
    log "the harness is in use ($running): another run is measuring; abba starts once it is down (--force takes it down)"
    exit 2
  fi
  # The constrained profile: the store and Kafka each on one CPU of the containers' VM, as the paired suites lay them
  # out on a runner of four (the node is a host JVM, which macOS cannot pin: it stays on the host's cores).
  local pinned=()
  case "$(opt profile "")" in
    "") ;;
    constrained) pinned=(--store-cpus=1 --bus-cpus=2) ;;
    *) log "abba knows the profile constrained alone"; exit 2 ;;
  esac
  mkdir -p "$root"
  # The arms' names in the order given, the first the base of the table's ratios.
  for argument in "${arms[@]}"; do echo "${argument%%|*}"; done >"$root/arms.txt"
  echo "$(opt profile "")" >"$root/profile.txt"
  # The host's foreign CPU each second, beside the sweeps (abba_host): a step it disturbed is flagged in the table.
  abba_host "$root/host.tsv" "${arms[@]}" &
  ABBA_SAMPLER=$!
  local sweep index order arm name install args out status
  for sweep in $(seq 1 "$sweeps"); do
    order=()
    for index in "${!arms[@]}"; do order+=("$index"); done
    if [ $((sweep % 2)) = 0 ]; then
      local reversed=()
      for index in "${order[@]}"; do reversed=("$index" ${reversed[@]+"${reversed[@]}"}); done
      order=("${reversed[@]}")
    fi
    for index in "${order[@]}"; do
      arm=${arms[$index]}
      name=${arm%%|*}
      install=$(echo "$arm" | cut -d'|' -f2)
      args=$(echo "$arm" | cut -d'|' -f3-)
      out="$root/$sweep-$name-$BACKEND/sweep"
      mkdir -p "$out"
      log "abba sweep $sweep: $name"
      # A failed sweep is logged and the others run: bench.sh's errexit is off around it.
      set +e
      "$HARNESS/bench.sh" saturate --backend="$BACKEND" --scenario="$scenario" \
        --concurrencies="$(opt concurrencies "")" --step="$(opt step 30)" --warm-up="$(opt warm-up 10)" \
        --accounts="$(opt accounts 100000)" ${install:+--install="$install"} \
        --server-args="$args${pipeline:+ $pipeline}" --mode="$mode" --out="$out" ${pinned[@]+"${pinned[@]}"} \
        ${rest[@]+"${rest[@]}"} 2>&1 |
        while IFS= read -r line; do printf '%s %s\n' "$(date +%s)" "$line"; done >"$out/saturate.log"
      status=${PIPESTATUS[0]}
      set -e
      if [ "$status" != 0 ]; then log "abba sweep $sweep, $name: bench.sh saturate failed ($status); see $out/saturate.log"; fi
    done
  done
  kill "$ABBA_SAMPLER" 2>/dev/null || true
  ABBA_SAMPLER=""
  bench_node bench-abba.mjs "$root" | tee "$root/abba.md"
  log "table in $root/abba.md"
}

# Of `ps` lines on the standard input (pid, %cpu, arguments), the cores the host's foreign processes used and the busiest
# of them, two columns: every process but this tree's and those of the paths $1 (`|` between them, the arms' installs),
# OrbStack's VM, which runs the containers, and the JVMs in ALLOW_JVM_PIDS, idle shared daemons. The worktrees under
# this tree (the main checkout holds its sessions' in .claude/worktrees) are not this tree: $2, one path a line.
abba_foreign() {
  awk -v tree="$REPO" -v paths="$1" -v nested="$(echo "$2" | tr '\n' '|')" -v allowed=" ${ALLOW_JVM_PIDS:-} " '
    # Whether path is in text, whole: not as the start of a longer name.
    function holds(text, path,    at) {
      while (path != "" && (at = index(text, path))) {
        text = substr(text, at + length(path))
        if (text == "" || text ~ /^[^A-Za-z0-9._-]/) return 1
      }
      return 0
    }
    BEGIN { n = split(paths, own, "|"); m = split(nested, other, "|") }
    {
      pid = $1; cpu = $2; $1 = ""; $2 = ""; command = substr($0, 3)
      if (index(allowed, " " pid " ") || command ~ /OrbStack|com\.docker|vpnkit/) next
      for (i = 1; i <= n; i++) if (holds(command, own[i])) next
      sibling = 0
      for (i = 1; i <= m; i++) if (holds(command, other[i])) sibling = 1
      if (!sibling && holds(command, tree)) next
      total += cpu; if (cpu > 1) top = top sprintf("%s %.0f, ", substr(command, 1, 40), cpu)
    }
    END { printf "%.2f\t%s", total / 100, top }'
}

# The git worktrees under this tree, one path a line; none without git.
abba_nested_worktrees() {
  git -C "$REPO" worktree list --porcelain 2>/dev/null | sed -n 's/^worktree //p' |
    awk -v tree="$REPO/" 'index($0, tree) == 1' || true
}

# Each second until killed, into $1: the epoch, the cores the host's foreign processes used and the busiest of them
# (abba_foreign, the arms after $1), and each of the harness's containers' CPU so far in
# microseconds (its cgroup's, from the daemon's stats API), so the table gives the store's cores over each step.
abba_host() {
  local file=$1 arm paths="" nested
  shift
  for arm in "$@"; do
    arm=$(echo "$arm" | cut -d'|' -f2)
    if [ -n "$arm" ]; then paths="$paths|$arm"; fi
  done
  nested=$(abba_nested_worktrees)
  local socket
  socket=$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null || true)
  socket=${socket#unix://}
  printf 'epoch\tforeignCores\ttop\tcontainers\n' >"$file"
  while true; do
    printf '%s\t%s\t' "$(date +%s)" "$(ps -A -o pid=,%cpu=,args= | abba_foreign "$paths" "$nested")" >>"$file"
    # Read through the daemon's stats API, not `docker exec`: a process in the container would run on its pinned CPU
    # and count in the usage it reads (about one percent of a core a second, idle, against none measurable this way).
    local container usage containers=""
    for container in $(docker ps --format '{{.Names}}' --filter name=wow-e2e-bench-); do
      usage=$(curl -s --unix-socket "$socket" \
        "http://localhost/containers/$container/stats?stream=false&one-shot=true" |
        grep -o '"total_usage":[0-9]*' | head -1 | awk -F: '{ printf "%.0f", $2 / 1000 }' || true)
      if [ -n "$usage" ]; then containers="$containers$container=$usage,"; fi
    done
    echo "$containers" >>"$file"
    sleep 1
  done
}
