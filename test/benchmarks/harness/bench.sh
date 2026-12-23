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
# The harness of the end-to-end benchmark (decision D224; test/benchmarks/README.md). Each run starts from empty
# stores: it starts the stores and the bus (compose.yml), starts the servers in their topology (one node or a cluster),
# seeds the accounts, checks every scenario once, runs the load generator, then stops the servers and removes the
# containers with their volumes, whatever happens. Runs on macOS's bash 3.2.
#
#   bench.sh build
#   bench.sh run      [--backend=mongo|postgres] [--nodes=1|3] --scenario=E1 --rate=50 [options]
#   bench.sh saturate [--backend=...] [--nodes=...] --scenario=E1 [--max-concurrency=256] [options]
#   bench.sh component --backend=mongo|postgres --scenario=E1|E3|E1-large|E1-key [--ops=20000] [--warm-up-ops=2000]
#                      [--concurrency=64] [options]   (L1: the V10 domain on the kernel and one store, in one JVM)
#   bench.sh measure  [--backend=postgres] [--runs=200] [--warm-up-runs=20] [options]   (the access scale check: one
#                      node's dataset queries on ClickHouse, each timed; the arm's access mode in SPRING_APPLICATION_JSON)
#   bench.sh measure  --program=walk --backend=mongo|postgres [--name=value ...]   (the access walk's scale check in
#                      one JVM against one store, AccessWalkBench: the walk of --aggregates accounts of --streams streams
#                      under --rate deposits a second; its other options passed through)
#   bench.sh up       [--backend=...] [--nodes=...] [--accounts=...] [--prime] [--jfr] [options]
#   bench.sh inspect  --reuse [the session's options] [--sql=<file>]   (the servers' RSS and the store, after a session's runs)
#   bench.sh idle     [--backend=...] [--nodes=...] [--window=60] [--report] [options]   (what idle nodes cost their store; idle.sh)
#   bench.sh down
#   bench.sh abba     --arm='<name>|<install>|<server args>' (twice or more) --concurrencies=<list> [--sweeps=2]
#                      (the arms in turn, ABBA, each a fresh sweep with the bench-pipeline line; abba.sh)
#   bench.sh lock     --owner=<name> [--wait[=<s>]] / unlock --owner=<name>   (a batch's hold on the harness; lock.sh)
#   bench.sh compare <root>   (an ABAB's tables: sessions <root>/<round>-<arm>-<backend>/<phase>, by arm and round,
#                              each arm's ratio to the first; .github/scripts/bench-compare.mjs)
#
# A session: `up` starts the stores, the servers, seeds and primes as a run would, and leaves them up; a `run` or
# `saturate` with --reuse then measures on them (after waiting until the nodes are quiet), and leaves them up too;
# `down` stops them. A reused run must name the session's backend, nodes, accounts, heap and install. With
# `up --jfr`, each reused run dumps the servers' recordings over its warm-up and measured phase.
#
# Options: --warm-up=30 --measure=60 --distribution=uniform|zipf|hot|single --accounts=1000 --label=run --out=<dir>
#          --heap=1g --jfr (a flight recording per server) --settle=<s> (after the nodes are up), --install=<dir> (the
#          server's installed distribution, by default this tree's server/build/install/benchmark-server: another
#          build, such as a baseline's, or test/benchmarks/axon-server/build/install/axon-server for the Axon
#          comparison), --server-args="<args>" (more arguments for every server, such as --wow.transport=none),
#          --server-java=<JDK home> (the servers' JDK, 21 at least, for a runtime calibration; by default JAVA_HOME's),
#          --gateway=round-robin|affinity (a Spring Cloud Gateway before the nodes, the load sent through it alone; the
#          second routes a command to its partition's owner once wow-gateway-affinity has learnt it, for nodes with
#          --server-args="--wow.http.route-hint.enabled=true"; its CPU is reported as the process `gateway`),
#          --no-bus (no Kafka: for servers that use none, such as a Wow node with --wow.transport=none, and Axon's),
#          --seed-concurrency=32 (accounts opened at once), --seed-unnamed (up only: the accounts are opened without
#          their ids, each under a request id of its own, and the servers draw the ids; what a creation that names no id
#          costs, to measure: no scenario can address such accounts, so the session is checked, primed and run no more),
#          --load-cpus=<list> and --server-cpus=<list> (Linux, taskset lists: the load generator on its own CPUs, the
#          servers and the containers on the others), --store-cpus=<list> and --bus-cpus=<list> (the store's and
#          Kafka's containers on CPUs of their own, else on the --server-cpus; the stores' sampling sessions' containers
#          on the --load-cpus, else on Docker's CPUs none of these name), --prime (an untimed pass over every account before the run,
#          then a wait until the nodes and the store are quiet again; the bus's CPU is recorded, not waited for),
#          --jfr-settings=<.jfc> (with --jfr; on PostgreSQL --jfr also dumps pg_stat_statements and checkpoints),
#          --mode=clean|diagnostic (#8669: clean, the default, reads nothing beside the measurement in the warm-up
#          and the measured phase but its edges, and refuses --jfr, --dump-every and the servers' bench.pipeline line;
#          diagnostic runs the load generator's samplers each second and allows them),
#          --dump-every=<s> (saturate, a diagnostic: every <s> seconds of the sweep, each server's threads and the store's
#          sessions into $OUT/dumps), --tmpfs (the stores' data in memory, compose.tmpfs.yml: no disk-image fsync stalls, for comparing two arms;
#          a baseline keeps the disk), --store-write-iops=<n> (a diagnostic: the store's disk writes capped at <n> a second,
#          compose.write-iops.yml, Linux), --mongo-cache-gb=2 (MongoDB's WiredTiger cache),
#          and any other --name=value of the load generator's run or saturate, passed through (`saturate --growth=4`
#          steps the concurrency 1, 4, 16, 64, 256, 1024: six steps for a sweep to 1,024 instead of eleven).

set -euo pipefail

HARNESS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HARNESS/../../.." && pwd)"
# The benchmark's JVMs run on JDK 25 (D393): the servers and the load generator; the build's bytecode stays Java 21.
# On macOS: JAVA_HOME=$(/usr/libexec/java_home -v 25).
JAVA_HOME="${JAVA_HOME:?Set JAVA_HOME to a JDK 25.}"
export JAVA_HOME
# The servers' JDK: JAVA_HOME's, or --server-java's (check_java).
SERVER_JAVA=$JAVA_HOME
LOAD="$REPO/test/benchmarks/load/build/install/benchmark-load/bin/benchmark-load"
PUBLIC_PORT=18080
# MongoDB's port on the host and in its container: WOW_BENCH_MONGO_PORT, 27017 unless set. compose.yml publishes it,
# the nodes get it in their connection string, and the load generator and idle.sh reach mongod on it in the container.
MONGO_PORT="${WOW_BENCH_MONGO_PORT:-27017}"
export WOW_BENCH_MONGO_PORT="$MONGO_PORT"
INTERNAL_PORT=19090
# The gateway's port (--gateway), above the span of the nodes' ports a session refuses while busy.
GATEWAY_PORT=18099
SERVER_PIDS=()
TARGETS=()
# Each node's launch (ms since the epoch), and what it was like once it answered: startup.json's entries.
STARTED_AT=()
READY=()
# The session `up` leaves for runs with --reuse: its settings, servers and targets.
SESSION="$REPO/test/benchmarks/results/e2e/.session"
UP=false
# The access scale check's ClickHouse (bench.sh measure): the image the tests run, on a port of its own.
CLICKHOUSE=wow-e2e-bench-clickhouse
# renovate: datasource=docker
CLICKHOUSE_IMAGE=clickhouse/clickhouse-server:25.3.14.14-alpine@sha256:a4e8cf46e526a06f4f52d22f7fa8d07472b55d3c896d7ca3f159e249be38ae62
CLICKHOUSE_URL=http://127.0.0.1:18123

usage() {
  sed -n '14,65p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
  exit 2
}

log() { echo "[bench] $*" >&2; }

# Runs the harness's Node script $1 (bench-abba.mjs, bench-compare.mjs, bench-idle.mjs) with node, the rest its
# arguments. A bench.yml runner has Node, not pnpm, and checks out the measured tree's test/benchmarks alone, so a suite
# names its own scripts in WOW_BENCH_SCRIPTS; else this tree's .github/scripts. A script not there is named.
bench_node() {
  local script="${WOW_BENCH_SCRIPTS:-$REPO/.github/scripts}/$1"
  shift
  if [ ! -f "$script" ]; then
    log "no $script: WOW_BENCH_SCRIPTS names the directory of the harness's scripts where this checkout has none"
    return 2
  fi
  node "$script" "$@"
}

compose() { docker compose -f "$HARNESS/compose.yml" "$@"; }

# The major version of the JDK at $1, from its release file; empty when it has none.
java_major() { sed -n 's/^JAVA_VERSION="\([0-9]*\).*/\1/p' "$1/release" 2>/dev/null; }

# Before any JVM starts: the load generator's JDK, JAVA_HOME, must be 25 or later (D393), and the servers' 21 or later
# (the bytecode's): JAVA_HOME's, or --server-java's for a runtime calibration, which only the servers' JDK changes.
check_java() {
  local major
  major=$(java_major "$JAVA_HOME")
  if [ "${major:-0}" -lt 25 ]; then
    log "JAVA_HOME ($JAVA_HOME) is JDK ${major:-unknown}: the benchmark runs on JDK 25 (D393)"; exit 2
  fi
  SERVER_JAVA=$(opt server-java "$JAVA_HOME")
  major=$(java_major "$SERVER_JAVA")
  if [ "${major:-0}" -lt 21 ]; then
    log "--server-java ($SERVER_JAVA) is JDK ${major:-unknown}: the servers need 21 or later"; exit 2
  fi
}

# Whether the servers use Kafka: unless --no-bus.
uses_bus() { [ "$(opt no-bus false)" != true ]; }

# Starts the store $1, and Kafka unless --no-bus: with --tmpfs their data in memory (compose.tmpfs.yml), MongoDB's cache
# --mongo-cache-gb.
stores_up() {
  local files=(-f "$HARNESS/compose.yml")
  if [ "$(opt tmpfs false)" = true ]; then files+=(-f "$HARNESS/compose.tmpfs.yml"); fi
  local iops; iops=$(opt store-write-iops "")
  if [ -n "$iops" ]; then
    files+=(-f "$HARNESS/compose.write-iops.yml")
    export WOW_BENCH_STORE_WRITE_IOPS="$iops" WOW_BENCH_STORE_DEVICE
    WOW_BENCH_STORE_DEVICE=$(volume_disk) || exit 2
    log "the store's writes capped at $iops a second on $WOW_BENCH_STORE_DEVICE"
  fi
  local services=("$1")
  if uses_bus; then services=(kafka "$1"); fi
  WOW_BENCH_MONGO_CACHE_GB=$(opt mongo-cache-gb 2) docker compose "${files[@]}" up -d --wait "${services[@]}" >/dev/null
  store_preflight "$1"
}

# The whole disk under Docker's volumes, as /dev/<disk>: cgroup v2 caps a disk, not a partition (--store-write-iops).
volume_disk() {
  local source disk
  source=$(findmnt -no SOURCE --target "$(docker info --format '{{.DockerRootDir}}')" 2>/dev/null) || true
  disk=$(lsblk -no PKNAME "$source" 2>/dev/null | head -1)
  if [ -z "$disk" ]; then disk=$(basename "$source"); fi
  if [ ! -b "/dev/$disk" ]; then log "--store-write-iops: no disk found under Docker's volumes ($source)"; exit 2; fi
  echo "/dev/$disk"
}

# What the load generator samples of the containers beside the servers (its --containers, --kafka and --published):
# the store's $1, and unless --no-bus Kafka's and the account's published stream, the transport sink's lag behind the
# log (Resources.kt, Published.kt). The store's sessions (its counters', the published stream's) run in containers of
# their own, wow-e2e-bench-<store>-counters and -published, outside CONTAINERS, on the CPUs sampler_cpus gives.
containers() {
  CONTAINERS="wow-e2e-bench-$1"
  SAMPLE_OPTIONS=()
  if uses_bus; then
    CONTAINERS="wow-e2e-bench-kafka,$CONTAINERS"
    SAMPLE_OPTIONS=(--kafka=wow-e2e-bench-kafka --published=transfer.account)
  fi
  local cpus; cpus=$(sampler_cpus)
  if [ -n "$cpus" ]; then SAMPLE_OPTIONS+=("--sampler-cpus=$cpus"); fi
}

# The CPUs of the stores' sessions' containers: the --load-cpus when set (their reads are the load generator's work),
# else, when any of --store-cpus, --bus-cpus or --server-cpus is set, Docker's CPUs outside all of them, so they take
# none of the store's; else none, wherever Docker puts them. Empty too when nothing is left over.
sampler_cpus() {
  local load; load=$(opt load-cpus "")
  if [ -n "$load" ]; then echo "$load"; return; fi
  local server; server=$(opt server-cpus "")
  local taken; taken="$(opt store-cpus "$server"),$(opt bus-cpus "$server"),$server"
  if [ "$taken" = ",," ]; then return; fi
  local total; total=$(docker info --format '{{.NCPU}}' 2>/dev/null) || return 0
  local used=" " range low high cpu left=""
  local IFS=,
  for range in $taken; do
    [ -n "$range" ] || continue
    low=${range%-*}; high=${range#*-}
    cpu=$low
    while [ "$cpu" -le "$high" ]; do used="$used$cpu "; cpu=$((cpu + 1)); done
  done
  cpu=0
  while [ "$cpu" -lt "$total" ]; do
    case "$used" in *" $cpu "*) ;; *) left="$left,$cpu" ;; esac
    cpu=$((cpu + 1))
  done
  echo "${left#,}"
}

build() {
  log "building the servers and the load generator"
  (cd "$REPO" && ./gradlew --console=plain -q :benchmark-server:installDist :benchmark-load:installDist \
    :gateway-affinity:installBenchGateway)
}

down() {
  local pid
  if [ -f "$SESSION" ]; then
    # A session of a harness before S_NODES has the pids alone: nothing tells whose they are now, so none is signalled.
    # shellcheck disable=SC1090
    SERVER_PIDS=($({ . "$SESSION"; echo "${S_NODES:-$(echo "$S_PIDS" | tr ' ' '\n')}"; } | same_nodes))
    rm -f "$SESSION"
  fi
  # Every node goes before its stores, a hand-over's restarted one too (nodes.sh): a node left running past this
  # writes into the next session's stores.
  local adopted
  adopted=$(adopted_pids)
  # shellcheck disable=SC2086 # the adopted pids, one a word
  stop_nodes ${SERVER_PIDS[@]+"${SERVER_PIDS[@]}"} $adopted
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  docker rm -f "$CLICKHOUSE" "$ELASTICSEARCH" >/dev/null 2>&1 || true
  # The stores' sampling sessions' containers, should a load generator that ended unasked have left them (Resources.kt).
  local reader
  for reader in mongo-usage mongo-counters mongo-published mongo-edge postgres-usage postgres-counters postgres-published postgres-edge kafka-offsets; do
    docker rm -f "wow-e2e-bench-$reader" >/dev/null 2>&1 || true
  done
}

# The --name=value options, one name=value per line in OPTIONS (bash 3.2 has no associative arrays); the ones the
# harness does not know go to the load generator in PASS.
OPTIONS=""
PASS=()
parse() {
  local argument key
  for argument in "$@"; do
    case "$argument" in
      --*=*) key=${argument%%=*} ;;
      --*) key=$argument; argument="$argument=true" ;;
      *) log "not an option: $argument"; usage ;;
    esac
    OPTIONS="$OPTIONS${argument#--}
"
    case " --backend --nodes --label --out --heap --jfr --jfr-settings --settle --accounts --install --server-args --server-java --no-bus --seed-concurrency --seed-unnamed --load-cpus --server-cpus --store-cpus --bus-cpus --prime --reuse --tmpfs --store-write-iops --mongo-cache-gb --sql --dump-every --mode --gateway " in
      *" $key "*) ;;
      *) PASS+=("$argument") ;;
    esac
  done
}

# The value of option $1, or $2.
opt() {
  local line value="$2"
  while IFS= read -r line; do
    if [ "${line%%=*}" = "$1" ]; then value=${line#*=}; fi
  done <<EOF
$OPTIONS
EOF
  echo "$value"
}

# PREFIX: the words that run a command on the CPUs of option $1 (--load-cpus, --server-cpus), `taskset -c <list>`
# when the option names some and taskset is there (Linux), else none. taskset execs the command, so a pid recorded for
# a pinned server is still the server's.
PREFIX=()
pin() {
  local cpus; cpus=$(opt "$1" "")
  PREFIX=()
  if [ -n "$cpus" ] && command -v taskset >/dev/null 2>&1; then PREFIX=(taskset -c "$cpus"); fi
}

# Pins the containers of store $1 and of Kafka: each on its --store-cpus or --bus-cpus, else on the --server-cpus,
# else nowhere.
pin_containers() {
  local server; server=$(opt server-cpus "")
  local store; store=$(opt store-cpus "$server")
  local bus; bus=$(opt bus-cpus "$server")
  if [ -n "$store" ]; then docker update --cpuset-cpus "$store" "wow-e2e-bench-$1" >/dev/null; fi
  if [ -n "$bus" ] && uses_bus; then docker update --cpuset-cpus "$bus" wow-e2e-bench-kafka >/dev/null; fi
}

# The load generator, on the --load-cpus.
load() {
  pin load-cpus
  ${PREFIX[@]+"${PREFIX[@]}"} "$LOAD" "$@"
}

# The launcher of the server distribution $1: benchmark-server, the search or the subscriptions server, a baseline's from
# before test/benchmarks/ (e2e-bench-v10), or the industry comparison's Axon Framework server (axon-server).
server_launcher() {
  local name
  for name in benchmark-server benchmark-search-server benchmark-subscriptions-server e2e-bench-v10 axon-server; do
    if [ -x "$1/bin/$name" ]; then echo "$1/bin/$name"; return; fi
  done
  echo "$1/bin/benchmark-server"
}

# Milliseconds since the epoch: GNU date has %N, BSD date (macOS) has not, and gives whole seconds there.
now_ms() {
  local ns; ns=$(date +%s%N)
  case "$ns" in
    *N) echo $(( $(date +%s) * 1000 )) ;;
    *) echo $(( ns / 1000000 )) ;;
  esac
}

# Starts node $1 (1-based); its output goes to $OUT/node-$1.log. The launcher execs java, so the pid it
# records is the server JVM's.
start_node() {
  local n=$1
  local port=$((PUBLIC_PORT + n - 1)) internal=$((INTERNAL_PORT + n - 1))
  local args=("--server.port=$port" "--spring.profiles.active=$BACKEND" "--wow.internal.port=$internal" "--wow.node.id=node-$n")
  # The connection string on the command line, so a build whose configuration predates WOW_BENCH_MONGO_PORT (a
  # baseline's) reaches the session's MongoDB too.
  if [ "$BACKEND" = mongo ]; then args+=("--spring.mongodb.uri=mongodb://localhost:$MONGO_PORT/?replicaSet=rs0"); fi
  local jvm="-Xms$HEAP -Xmx$HEAP -XX:+UseG1GC"
  if [ "$(opt jfr false)" = true ]; then
    jvm="$jvm -XX:StartFlightRecording=filename=$OUT/node-$n.jfr,settings=$(opt jfr-settings profile)"
  fi
  # --install names the build; else the one in this tree.
  local install
  install=$(opt install "$REPO/test/benchmarks/server/build/install/benchmark-server")
  local launcher
  launcher=$(server_launcher "$install")
  # --server-args: more arguments for every server, separated by spaces (--wow.transport=none: the servers run in
  # production profiles, which refuse topics in memory).
  local extra
  read -r -a extra <<<"$(opt server-args "")"
  pin server-cpus
  STARTED_AT+=("$(now_ms)")
  JAVA_HOME="$SERVER_JAVA" JAVA_OPTS="$jvm" ${PREFIX[@]+"${PREFIX[@]}"} "$launcher" \
    "${args[@]}" ${extra[@]+"${extra[@]}"} >"$OUT/node-$n.log" 2>&1 &
  SERVER_PIDS+=($!)
  NODE_STARTS="$NODE_STARTS$! $(node_start $!)
"
  TARGETS+=("http://127.0.0.1:$port")
}

# Waits until node $1 answers on its public port, probing five times a second, at most 120 s; fails when it exits
# first. Any HTTP answer counts, a 404 too: the port answers once the server has started, and the public port serves
# the Manifest only where wow.http.manifest.enabled turns it on. Once it answers, READY gets how long it took from its
# launch and its RSS then.
await_node() {
  local n=$1
  local url=${TARGETS[$((n - 1))]} pid=${SERVER_PIDS[$((n - 1))]} probe=/wow/manifest
  local attempt
  for attempt in $(seq 1 600); do
    if ! kill -0 "$pid" 2>/dev/null; then
      log "node $n exited:"; tail -40 "$OUT/node-$n.log" >&2; return 1
    fi
    if [ "$(curl -s -o /dev/null -w '%{http_code}' "$url$probe")" != 000 ]; then
      READY+=("{\"node\":$n,\"readyMs\":$(( $(now_ms) - ${STARTED_AT[$((n - 1))]} )),\"rssKb\":$(ps -o rss= -p "$pid" | tr -d ' ')}")
      return 0
    fi
    sleep 0.2
  done
  log "node $n did not start in 120s"; tail -40 "$OUT/node-$n.log" >&2; return 1
}

# Starts the --gateway before the nodes, on GATEWAY_PORT, its output in $OUT/gateway.log, and sends the load to it
# alone. The seeding, the check and the prime went to the nodes themselves, so an affinity gateway starts having learnt
# nothing: the warm-up teaches it. Stopped with the nodes (SERVER_PIDS); its CPU is sampled beside theirs.
start_gateway() {
  local mode; mode=$(opt gateway "")
  [ -n "$mode" ] || return 0
  case "$mode" in
    round-robin | affinity) ;;
    *) log "--gateway is round-robin or affinity, not $mode"; exit 2 ;;
  esac
  local install="$REPO/extensions/gateway-affinity/build/install/bench-gateway"
  if [ ! -d "$install" ]; then log "no $install: run bench.sh build"; exit 2; fi
  local n nodes=""
  for n in $(seq 1 "$NODES"); do nodes="${nodes}node-$n=${TARGETS[$((n - 1))]},"; done
  log "starting the $mode gateway"
  "$SERVER_JAVA/bin/java" -Xms"$HEAP" -Xmx"$HEAP" -XX:+UseG1GC -cp "$install/classes:$install/lib/*" \
    me.ahoo.wow.gateway.affinity.bench.BenchGatewayKt --port="$GATEWAY_PORT" --mode="$mode" --nodes="${nodes%,}" \
    >"$OUT/gateway.log" 2>&1 &
  local pid=$! attempt
  SERVER_PIDS+=("$pid")
  for attempt in $(seq 1 150); do
    if grep -q '^bench-gateway ready' "$OUT/gateway.log" 2>/dev/null; then
      TARGET_LIST="http://127.0.0.1:$GATEWAY_PORT"
      PIDS="$PIDS,gateway:$pid"
      return 0
    fi
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.2
  done
  log "the gateway did not start:"; tail -40 "$OUT/gateway.log" >&2; exit 1
}

# The measurement mode (#8669) in MODE: clean (the default) or diagnostic. Clean refuses what reads inside the measured
# phase: the flight recordings, the periodic dumps and the servers' bench.pipeline line.
mode_guard() {
  MODE=$(opt mode clean)
  case "$MODE" in
    clean | diagnostic) ;;
    *) log "--mode is clean or diagnostic, not $MODE"; exit 2 ;;
  esac
  [ "$MODE" = clean ] || return 0
  local refused=""
  if [ "$(opt jfr false)" = true ]; then refused="$refused --jfr"; fi
  if [ -n "$(opt dump-every "")" ]; then refused="$refused --dump-every"; fi
  case " $(opt server-args "") ${SPRING_APPLICATION_JSON:-} " in
    *bench.pipeline.enabled=true* | *'"bench.pipeline.enabled":true'*) refused="$refused bench.pipeline.enabled" ;;
  esac
  if [ -n "$refused" ]; then
    log "--mode=clean refuses${refused}: each reads inside the measured phase; give --mode=diagnostic for them"
    exit 2
  fi
}

setup() {
  mode_guard
  check_java
  BACKEND=$(opt backend mongo)
  NODES=$(opt nodes 1)
  HEAP=$(opt heap 1g)
  ACCOUNTS=$(opt accounts 1000)
  UNNAMED=$(opt seed-unnamed false)
  if [ "$UNNAMED" = true ] && [ "${UP:-false}" != true ]; then
    log "--seed-unnamed opens accounts no scenario can address: give it to up alone"
    exit 2
  fi
  LABEL=$(opt label run)
  local scenario; scenario=$(opt scenario saturation)
  OUT=$(opt out "$REPO/test/benchmarks/results/e2e/$(date +%Y%m%d-%H%M%S)-$LABEL-$BACKEND-n$NODES-$scenario")
  mkdir -p "$OUT"
  # A session's servers run the build `up` started (resume); a new run's installs are this tree's build (stamp.sh).
  if [ "$(opt reuse false)" != true ]; then fresh_installs; fi
  if [ ! -x "$LOAD" ]; then build; fi
  if [ "$(opt reuse false)" = true ]; then
    resume
    record_installs
    return
  fi
  record_installs
  # Everything started here stops when the script ends, also for `up` until its session is written, so an `up`
  # that fails leaves no server behind.
  trap down EXIT
  down
  refuse_busy_ports || exit 2
  local store=postgres
  if [ "$BACKEND" = mongo ]; then store=mongo; fi
  if uses_bus; then log "starting kafka and $store"; else log "starting $store (no bus)"; fi
  # A profiled PostgreSQL run loads pg_stat_statements, for the statements behind the tails (postgres_stats).
  if [ "$(opt jfr false)" = true ] && [ "$store" = postgres ]; then export WOW_BENCH_PG_PRELOAD=pg_stat_statements; fi
  stores_up "$store"
  pin_containers "$store"
  containers "$store"
  STORE_OPTION="--$store=wow-e2e-bench-$store"
  local n
  for n in $(seq 1 "$NODES"); do
    log "starting node $n on $BACKEND"
    start_node "$n"
    await_node "$n"
  done
  local settle=2
  if [ "$NODES" -gt 1 ]; then settle=15; fi
  settle=$(opt settle "$settle")
  printf '{"nodes":[%s]}\n' "$(IFS=,; echo "${READY[*]}")" >"$OUT/startup.json"
  log "nodes up; settling ${settle}s"
  sleep "$settle"
  TARGET_LIST=$(IFS=,; echo "${TARGETS[*]}")
  log "seeding $ACCOUNTS accounts"
  load seed --targets="$TARGET_LIST" --accounts="$ACCOUNTS" \
    --concurrency="$(opt seed-concurrency 32)" --unnamed="$UNNAMED" | tee "$OUT/seed.log" >&2
  local primed=false prime_seconds=0 settle_seconds=0
  if [ "$UNNAMED" = true ]; then
    log "seeded without ids: nothing checks, primes or runs on these accounts"
  else
    log "checking every scenario once"
    # Only the run's scenarios, so a baseline without a newer scenario (E1-large) still runs the ones it has.
    load check --targets="$TARGET_LIST" --accounts="$ACCOUNTS" --scenario="$(opt scenario "")" \
      --mix="$(opt mix "")" | tee "$OUT/check.log" >&2
  fi
  # --prime: an untimed pass over every seeded account (D224 note ⑤), so a large data set is measured warm.
  if [ "$UNNAMED" != true ] && [ "$(opt prime false)" = true ]; then
    log "priming $ACCOUNTS accounts"
    local prime_started=$SECONDS
    load prime --targets="$TARGET_LIST" --accounts="$ACCOUNTS" \
      --concurrency="$(opt seed-concurrency 256)" --out="$OUT" | tee "$OUT/prime.log" >&2
    primed=true
    prime_seconds=$((SECONDS - prime_started))
    # The prime leaves the nodes and the store a backlog: wait until they are quiet
    # again (the bus's CPU recorded, not waited for), so the warm-up starts from the steady state, not that backlog.
    local settle_pids="" settle_started=$SECONDS
    for n in $(seq 1 "$NODES"); do settle_pids="${settle_pids}node-$n:${SERVER_PIDS[$((n - 1))]},"; done
    load settle --targets="$TARGET_LIST" --pids="${settle_pids%,}" --out="$OUT" --containers="$CONTAINERS" "$STORE_OPTION" \
      ${SAMPLE_OPTIONS[@]+"${SAMPLE_OPTIONS[@]}"} \
      | tee "$OUT/settle.log" >&2
    settle_seconds=$((SECONDS - settle_started))
  fi
  # The statements counted from here on are the run's (warm-up and measured phase), not the seeding's.
  if [ -n "${WOW_BENCH_PG_PRELOAD:-}" ]; then postgres_sql "create extension if not exists pg_stat_statements; select pg_stat_statements_reset();" >/dev/null; fi
  PIDS=""
  for n in $(seq 1 "$NODES"); do PIDS="${PIDS}node-$n:${SERVER_PIDS[$((n - 1))]},"; done
  PIDS=${PIDS%,}
  start_gateway
  # The full versions of the servers' JDK and the load generator's.
  local jvm load_jvm
  jvm=$("$SERVER_JAVA/bin/java" -version 2>&1 | tr '\n' ' ' | sed 's/;/,/g')
  load_jvm=$("$JAVA_HOME/bin/java" -version 2>&1 | tr '\n' ' ' | sed 's/;/,/g')
  local stores=$store
  if uses_bus; then stores="kafka $store"; fi
  META="backend=$BACKEND;nodes=$NODES;heap=$HEAP;gc=G1;serverJvm=$jvm;loadJvm=$load_jvm;stores=$stores"
  META="$META;storeWriteIops=$(opt store-write-iops "");primed=$primed"
  META="$META;primeSeconds=$prime_seconds;settleSeconds=$settle_seconds;accounts=$ACCOUNTS"
  META="$META;tmpfs=$(opt tmpfs false);mongoCacheGb=$(opt mongo-cache-gb 2);mode=$MODE;gateway=$(opt gateway none)"
  if [ "$UP" = true ]; then
    # results/e2e is ignored by git: a fresh checkout has no such directory until a run's output makes one.
    mkdir -p "$(dirname "$SESSION")"
    local nodes=""
    for n in "${SERVER_PIDS[@]}"; do nodes="$nodes$(node_record "$n")
"; done
    {
      printf 'S_KEY=%q\n' "$(session_key)"
      printf 'S_PIDS=%q\n' "${SERVER_PIDS[*]}"
      printf 'S_NODES=%q\n' "$nodes"
      printf 'S_TARGETS=%q\n' "${TARGETS[*]}"
      printf 'S_STORE=%q\n' "$store"
      printf 'S_META=%q\n' "$META"
      printf 'S_JFR=%q\n' "$(opt jfr false)"
      session_builds
      printf 'S_OUT=%q\n' "$OUT"
    } >"$SESSION"
  fi
}

# What a reused run must match of the session: the backend, nodes, accounts, heap, install, server arguments, JDK and
# bus.
session_key() {
  echo "backend=$BACKEND;nodes=$NODES;accounts=$ACCOUNTS;heap=$HEAP;install=$(opt install "");args=$(opt server-args "");java=$(opt server-java "");bus=$(opt no-bus false);mode=$(opt mode clean)"
}

# Builds a reused run's META from the session's S_META (#9080): replaces settleSeconds in place so fields written after
# it (accounts, tmpfs, mongoCacheGb, mode) stay, and appends session.
reuse_meta() {
  local base=$1 settled=$2 session=$3
  if [[ "$base" == *";settleSeconds="* ]]; then
    local tail="${base#*;settleSeconds=}"
    if [[ "$tail" == *";"* ]]; then tail=";${tail#*;}"; else tail=""; fi
    printf '%s;settleSeconds=%s%s;session=%s\n' "${base%%;settleSeconds=*}" "$settled" "$tail" "$session"
  else
    printf '%s;settleSeconds=%s;accounts=%s;session=%s\n' "$base" "$settled" "$ACCOUNTS" "$session"
  fi
}

# Takes up the session `up` left (--reuse): its servers and targets, once the nodes are quiet again.
resume() {
  if [ ! -f "$SESSION" ]; then log "--reuse: no session; run bench.sh up first"; exit 2; fi
  # shellcheck disable=SC1090
  . "$SESSION"
  if [ "$S_KEY" != "$(session_key)" ]; then
    log "--reuse: the session is $S_KEY, not $(session_key)"; exit 2
  fi
  SERVER_PIDS=($(echo "${S_NODES:-}" | same_nodes))
  TARGETS=($S_TARGETS)
  if [ "${SERVER_PIDS[*]-}" != "$S_PIDS" ]; then
    log "--reuse: not every server of the session ($S_PIDS) still runs; run bench.sh up again"; exit 2
  fi
  TARGET_LIST=$(IFS=,; echo "${TARGETS[*]}")
  containers "$S_STORE"
  STORE_OPTION="--$S_STORE=wow-e2e-bench-$S_STORE"
  local n
  PIDS=""
  for n in $(seq 1 "$NODES"); do PIDS="${PIDS}node-$n:${SERVER_PIDS[$((n - 1))]},"; done
  PIDS=${PIDS%,}
  # The run before may have left the nodes and the store a backlog, as a prime does: wait until they are quiet.
  local settle_started=$SECONDS
  load settle --targets="$TARGET_LIST" --pids="$PIDS" --out="$OUT" --containers="$CONTAINERS" "$STORE_OPTION" \
    ${SAMPLE_OPTIONS[@]+"${SAMPLE_OPTIONS[@]}"} | tee "$OUT/settle.log" >&2
  if [ "$S_STORE" = postgres ] && [ "$S_JFR" = true ]; then
    postgres_sql "select pg_stat_statements_reset();" >/dev/null || true
  fi
  META="$(reuse_meta "$S_META" "$((SECONDS - settle_started))" "$S_OUT")"
}

# Starts a session (see the header): the stores and servers stay up for runs with --reuse until `down`.
up() {
  parse "$@"
  if [ -n "$(opt gateway "")" ]; then log "--gateway is for a run or a sweep of its own, not a session"; exit 2; fi
  UP=true
  setup
  trap - EXIT
  log "session up: $(session_key); measure with --reuse, stop with bench.sh down"
}

# Runs SQL on the benchmark's PostgreSQL container.
postgres_sql() { docker exec wow-e2e-bench-postgres psql -U postgres -d transfer -X -q -c "$1"; }

# A profiled PostgreSQL run's store side (D224 profile): the top statements by total time and the checkpoints, into
# $OUT/postgres-stats.txt.
postgres_stats() {
  {
    echo "# Top statements by total execution time (pg_stat_statements, since the run's warm-up began)"
    postgres_sql "select calls, round(total_exec_time::numeric, 1) as total_ms, round(mean_exec_time::numeric, 3) as mean_ms,
      round(max_exec_time::numeric, 1) as max_ms, rows, left(regexp_replace(query, '\s+', ' ', 'g'), 140) as query
      from pg_stat_statements order by total_exec_time desc limit 15"
    echo "# Checkpoints (pg_stat_checkpointer)"
    postgres_sql "select * from pg_stat_checkpointer"
    echo "# Waits now (pg_stat_activity)"
    postgres_sql "select wait_event_type, wait_event, count(*) from pg_stat_activity group by 1, 2 order by 3 desc"
  } >"$OUT/postgres-stats.txt" 2>&1 || true
}

# A session after its runs (`inspect --reuse`, with the session's options): once the nodes are quiet, each server's RSS
# and, with --sql, the one JSON value that SQL file selects from the session's PostgreSQL (its tables' sizes, the
# events it stored), into $OUT/inspect.json.
inspect() {
  parse "$@"
  # Without --reuse it starts a session of its own, which takes the harness down first.
  if [ "$(opt reuse false)" != true ]; then lock_guard; fi
  setup
  local rss="" pid
  for pid in ${SERVER_PIDS[@]+"${SERVER_PIDS[@]}"}; do rss="$rss$(ps -o rss= -p "$pid" | tr -d ' '),"; done
  local sql store=""
  sql=$(opt sql "")
  if [ -n "$sql" ] && [ "${S_STORE:-}" = postgres ]; then
    store=$(docker exec -i wow-e2e-bench-postgres psql -U postgres -d transfer -XqtA <"$sql")
  fi
  printf '{"rssKb":[%s],"store":%s}\n' "${rss%,}" "${store:-null}" >"$OUT/inspect.json"
  log "the session inspected: $OUT/inspect.json"
}

run() {
  parse "$@"
  setup
  log "running $(opt scenario ?) at $(opt rate ?)/s"
  load run --targets="$TARGET_LIST" --accounts="$ACCOUNTS" --label="$LABEL" --out="$OUT" --mode="$MODE" \
    --pids="$PIDS" --containers="$CONTAINERS" ${SAMPLE_OPTIONS[@]+"${SAMPLE_OPTIONS[@]}"} "$STORE_OPTION" --repository="$REPO" \
    --meta="$META" ${PASS[@]+"${PASS[@]}"}
  dump_recordings "$(( $(opt warm-up 30) + $(opt measure 60) + 5 ))"
  if [ -n "${WOW_BENCH_PG_PRELOAD:-}" ] || { [ "${S_STORE:-}" = postgres ] && [ "${S_JFR:-false}" = true ]; }; then
    postgres_stats
  fi
  log "results in $OUT"
}

saturate() {
  parse "$@"
  setup
  start_dumps
  local status=0
  load saturate --targets="$TARGET_LIST" --accounts="$ACCOUNTS" --out="$OUT" \
    --meta="$META" ${PASS[@]+"${PASS[@]}"} || status=$?
  stop_dumps
  [ "$status" = 0 ] || exit "$status"
  log "results in $OUT"
}

# The L1 component run (D224's ladder): the V10 server's domain, kernel and one store in one JVM, no HTTP and no load
# generator, on fresh containers; ComponentBench in the server's own jar writes component.json to --out. A build that
# has no ComponentBench (one older than it) exits 3.
component() {
  parse "$@"
  check_java
  BACKEND=$(opt backend mongo)
  local scenario; scenario=$(opt scenario E1)
  OUT=$(opt out "$REPO/test/benchmarks/results/e2e/$(date +%Y%m%d-%H%M%S)-component-$BACKEND-$scenario")
  mkdir -p "$OUT"
  fresh_installs
  record_installs
  local install
  install=$(opt install "$REPO/test/benchmarks/server/build/install/benchmark-server")
  local jar
  for jar in "$install"/lib/benchmark-server*.jar "$install"/lib/e2e-bench-v10*.jar; do
    if "$SERVER_JAVA/bin/jar" tf "$jar" | grep -q 'ComponentBenchKt.class'; then break; fi
    jar=""
  done
  if [ -z "$jar" ]; then log "$install has no ComponentBench"; exit 3; fi
  trap down EXIT
  down
  refuse_busy_ports || exit 2
  local store=postgres
  if [ "$BACKEND" = mongo ]; then store=mongo; fi
  log "starting kafka and $store"
  stores_up "$store"
  pin_containers "$store"
  pin server-cpus
  log "component $scenario on $BACKEND"
  ${PREFIX[@]+"${PREFIX[@]}"} "$SERVER_JAVA/bin/java" -Xms"$(opt heap 1g)" -Xmx"$(opt heap 1g)" -XX:+UseG1GC \
    -cp "$install/lib/*" me.ahoo.wow.benchmark.transfer.ComponentBenchKt --backend="$BACKEND" --scenario="$scenario" \
    --accounts="$(opt accounts 1000)" --ops="$(opt ops 20000)" --warm-up-ops="$(opt warm-up-ops 2000)" \
    --concurrency="$(opt concurrency 64)" --out="$OUT" 2>&1 | tee "$OUT/component.log" >&2
  log "results in $OUT"
}

# The diagnostics of a run: its flight recordings and its periodic thread and session dumps.
# shellcheck source=diagnostics.sh
. "$HARNESS/diagnostics.sh"

# The measure command and its programs.
# shellcheck source=measure.sh
. "$HARNESS/measure.sh"

# The nodes' processes: stopped before their stores, and no session over a node an earlier one left.
# shellcheck source=nodes.sh
. "$HARNESS/nodes.sh"

# The store preflight: each address the nodes are given answers as this session's container.
# shellcheck source=preflight.sh
. "$HARNESS/preflight.sh"

# The batch lock: one batch at a time on this machine's harness.
# shellcheck source=lock.sh
. "$HARNESS/lock.sh"
# shellcheck source=stamp.sh
. "$HARNESS/stamp.sh"

# The ABBA comparison of arms (install, server arguments) on one machine; what idle nodes cost their store.
# shellcheck source=abba.sh
. "$HARNESS/abba.sh"
# shellcheck source=idle.sh
. "$HARNESS/idle.sh"

command=${1:-}
if [ -z "$command" ]; then usage; fi
shift
case "$command" in
  build) build ;;
  run) lock_guard; run "$@" ;;
  saturate) lock_guard; saturate "$@" ;;
  component) lock_guard; component "$@" ;;
  measure) lock_guard; measure "$@" ;;
  abba) abba "$@" ;;
  up) lock_guard; up "$@" ;;
  idle) lock_guard; idle "$@" ;;
  inspect) inspect "$@" ;;
  down) lock_guard; down ;;
  lock) bench_lock "$@" ;;
  unlock) bench_unlock "$@" ;;
  # The tables of an ABAB: a directory of sessions named <round>-<arm>-<backend>, a phase directory in each.
  compare)
    if [ -z "${1:-}" ] || [ ! -d "$1" ]; then usage; fi
    root=$(cd "$1" && pwd)
    bench_node bench-compare.mjs "$root" ;;
  *) usage ;;
esac
