#!/usr/bin/env bash
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
#
# VPC-internal benchmark runner installed at /opt/wow-bench/remote-bench.sh on wow-bench-load.
# Speaks the same core CLI contract as test/benchmarks/harness/bench.sh (run, saturate, settle,
# inspect, idle, handover, pause-store, unpause-store, env-info) directly across VPC VMs over
# <0.2ms SSH ControlMaster, passing exact remote JMX & telemetry flags to benchmark-load.
set -euo pipefail
umask 0022

BENCH_ROOT="${WOW_BENCH_ROOT:-/opt/wow-bench}"
TOPOLOGY="${WOW_BENCH_TOPOLOGY:-${BENCH_ROOT}/topology.json}"
LOAD_BIN="${WOW_BENCH_LOAD_BIN:-${BENCH_ROOT}/load/bin/benchmark-load}"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/temurin-25}"
export JAVA_HOME
export PATH="${JAVA_HOME}/bin:${PATH}"

DEFAULT_HTTP_CLIENTS="${WOW_BENCH_HTTP_CLIENTS:-4}"
DEFAULT_IN_FLIGHT_PER_TARGET="${WOW_BENCH_IN_FLIGHT_PER_TARGET:-8192}"
DEFAULT_LOAD_JAVA_OPTS="${WOW_LOAD_JAVA_OPTS:--Xms4g -Xmx4g -XX:+UseG1GC}"
SAMPLE_SECONDS="${WOW_BENCH_SAMPLE_SECONDS:-10}"

log() { echo "[remote-bench] $*" >&2; }

require_topology() {
  if [ ! -f "$TOPOLOGY" ]; then
    log "Missing topology file: $TOPOLOGY"
    exit 2
  fi
}

load_topology() {
  require_topology
  CLUSTER_NAME="$(jq -r '.clusterName // "wow-bench"' "$TOPOLOGY")"
  PROJECT_ID="$(jq -r '.project // ""' "$TOPOLOGY")"
  ZONE="$(jq -r '.zone // "us-central1-c"' "$TOPOLOGY")"
  PHASE="$(jq -r '.phase // "adhoc"' "$TOPOLOGY")"
  SERVER_KIND="$(jq -r '.server // "wow"' "$TOPOLOGY")"
  BACKEND="$(jq -r '.backend // "postgres"' "$TOPOLOGY")"
  STORE_DISK_MODE="$(jq -r '.storeDiskMode // "lssd"' "$TOPOLOGY")"
  HEAP="$(jq -r '.heap // "4g"' "$TOPOLOGY")"
  POOL="$(jq -r '.pool // "10"' "$TOPOLOGY")"
  STATE_CACHE_CAP="$(jq -r '.stateCacheCapacity // ""' "$TOPOLOGY")"
  COMMIT_SHA="$(jq -r '.commit // "unknown"' "$TOPOLOGY")"
  COMMIT_DIRTY="$(jq -r '.dirty // "no"' "$TOPOLOGY")"
  SERVER_STAMP="$(jq -r '.serverStamp // "unstamped"' "$TOPOLOGY")"
  LOAD_STAMP="$(jq -r '.loadStamp // "unstamped"' "$TOPOLOGY")"
  SSH_USER="$(jq -r '.sshUser // "wowbench"' "$TOPOLOGY")"
  SSH_KEY="$(jq -r '.sshKey // "/home/wowbench/.ssh/id_ed25519"' "$TOPOLOGY")"
  JMX_PORT="$(jq -r '.jmxPort // 19999' "$TOPOLOGY")"
  PUBLIC_PORT="$(jq -r '.publicPort // 18080' "$TOPOLOGY")"
  LOAD_NAME="$(jq -r '.load.name // ""' "$TOPOLOGY")"
  LOAD_IP="$(jq -r '.load.ip // ""' "$TOPOLOGY")"
  LOAD_MACHINE="$(jq -r '.load.machineType // ""' "$TOPOLOGY")"
  AUX_KIND="$(jq -r '.aux.kind // "none"' "$TOPOLOGY")"
  AUX_NAME="$(jq -r '.aux.name // ""' "$TOPOLOGY")"
  AUX_IP="$(jq -r '.aux.ip // ""' "$TOPOLOGY")"
  AUX_MACHINE="$(jq -r '.aux.machineType // ""' "$TOPOLOGY")"
  AUX_CONTAINER="$(jq -r '.aux.container // "wow-bench-aux"' "$TOPOLOGY")"

  APP_IDS=()
  APP_NAMES=()
  APP_IPS=()
  APP_MACHINES=()
  local line
  while IFS=$'\t' read -r id name ip mt; do
    [ -n "$ip" ] || continue
    APP_IDS+=("$id")
    APP_NAMES+=("$name")
    APP_IPS+=("$ip")
    APP_MACHINES+=("$mt")
  done < <(jq -r '.apps[]? | [.id, .name, .ip, (.machineType // "")] | @tsv' "$TOPOLOGY")

  STORE_IDS=()
  STORE_NAMES=()
  STORE_IPS=()
  STORE_MACHINES=()
  STORE_CONTAINERS=()
  while IFS=$'\t' read -r id name ip mt container; do
    [ -n "$ip" ] || continue
    STORE_IDS+=("$id")
    STORE_NAMES+=("$name")
    STORE_IPS+=("$ip")
    STORE_MACHINES+=("$mt")
    STORE_CONTAINERS+=("${container:-wow-bench-store}")
  done < <(jq -r '.stores[]? | [.id, .name, .ip, (.machineType // ""), (.container // "wow-bench-store")] | @tsv' "$TOPOLOGY")

  BUS_IDS=()
  BUS_NAMES=()
  BUS_IPS=()
  BUS_MACHINES=()
  BUS_CONTAINERS=()
  while IFS=$'\t' read -r id name ip mt container; do
    [ -n "$ip" ] || continue
    BUS_IDS+=("$id")
    BUS_NAMES+=("$name")
    BUS_IPS+=("$ip")
    BUS_MACHINES+=("$mt")
    BUS_CONTAINERS+=("${container:-wow-bench-bus}")
  done < <(jq -r '.buses[]? | [.id, .name, .ip, (.machineType // ""), (.container // "wow-bench-bus")] | @tsv' "$TOPOLOGY")

  SSH_OPTS=(
    -i "$SSH_KEY"
    -o BatchMode=yes
    -o StrictHostKeyChecking=no
    -o UserKnownHostsFile=/dev/null
    -o LogLevel=ERROR
    -o ControlMaster=auto
    -o ControlPath=/tmp/wow-ssh-%C
    -o ControlPersist=60
  )
  SSH_OPTS_STR="-i ${SSH_KEY} -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR -o ControlMaster=auto -o ControlPath=/tmp/wow-ssh-%C -o ControlPersist=60"
}

vpc_ssh() {
  local ip="$1"
  shift
  ssh "${SSH_OPTS[@]}" "${SSH_USER}@${ip}" "$@"
}

vpc_scp_from() {
  local ip="$1" remote_path="$2" local_path="$3"
  scp "${SSH_OPTS[@]}" "${SSH_USER}@${ip}:${remote_path}" "$local_path"
}

now_ms() {
  local ns
  ns="$(date +%s%N)"
  case "$ns" in
    *N) echo $(( $(date +%s) * 1000 )) ;;
    *) echo $(( ns / 1000000 )) ;;
  esac
}

# Builds TARGETS_CSV, NODE_IDS_CSV, JMX_TARGETS_CSV, REMOTE_PIDS_CSV, REMOTE_CONTAINERS_CSV,
# and TELEMETRY_FLAGS from topology.json and live app PIDs.
build_telemetry_flags() {
  TARGETS_CSV=""
  NODE_IDS_CSV=""
  JMX_TARGETS_CSV=""
  REMOTE_PIDS_CSV=""
  REMOTE_CONTAINERS_CSV=""
  TELEMETRY_FLAGS=()

  local i id ip pid
  for i in "${!APP_IPS[@]}"; do
    id="${APP_IDS[$i]}"
    ip="${APP_IPS[$i]}"
    TARGETS_CSV="${TARGETS_CSV:+${TARGETS_CSV},}http://${ip}:${PUBLIC_PORT}"
    NODE_IDS_CSV="${NODE_IDS_CSV:+${NODE_IDS_CSV},}${id}"
    JMX_TARGETS_CSV="${JMX_TARGETS_CSV:+${JMX_TARGETS_CSV},}${id}:${ip}:${JMX_PORT}"
    pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
    if [ -n "$pid" ]; then
      REMOTE_PIDS_CSV="${REMOTE_PIDS_CSV:+${REMOTE_PIDS_CSV},}${id}:${SSH_USER}@${ip}:${pid}"
    fi
  done

  local cid logical_name
  for i in "${!STORE_IPS[@]}"; do
    if [ "${#STORE_IPS[@]}" -eq 1 ]; then
      logical_name="${BACKEND}"
    else
      logical_name="${BACKEND}-$((i + 1))"
    fi
    ip="${STORE_IPS[$i]}"
    cid="${STORE_CONTAINERS[$i]}"
    REMOTE_CONTAINERS_CSV="${REMOTE_CONTAINERS_CSV:+${REMOTE_CONTAINERS_CSV},}${logical_name}:${SSH_USER}@${ip}:${cid}"
  done
  for i in "${!BUS_IPS[@]}"; do
    if [ "${#BUS_IPS[@]}" -eq 1 ]; then
      logical_name="kafka"
    else
      logical_name="kafka-$((i + 1))"
    fi
    ip="${BUS_IPS[$i]}"
    cid="${BUS_CONTAINERS[$i]}"
    REMOTE_CONTAINERS_CSV="${REMOTE_CONTAINERS_CSV:+${REMOTE_CONTAINERS_CSV},}${logical_name}:${SSH_USER}@${ip}:${cid}"
  done
  if [ -n "$AUX_IP" ] && [ "$AUX_KIND" != "none" ]; then
    REMOTE_CONTAINERS_CSV="${REMOTE_CONTAINERS_CSV:+${REMOTE_CONTAINERS_CSV},}${AUX_KIND}:${SSH_USER}@${AUX_IP}:${AUX_CONTAINER}"
  fi

  if [ -n "$JMX_TARGETS_CSV" ]; then
    TELEMETRY_FLAGS+=("--jmx-targets=${JMX_TARGETS_CSV}")
  fi
  if [ -n "$REMOTE_PIDS_CSV" ]; then
    TELEMETRY_FLAGS+=("--remote-pids=${REMOTE_PIDS_CSV}")
  fi
  if [ -n "$REMOTE_CONTAINERS_CSV" ]; then
    TELEMETRY_FLAGS+=("--remote-containers=${REMOTE_CONTAINERS_CSV}")
  fi
  if [ "${#STORE_IPS[@]}" -gt 0 ]; then
    if [ "$BACKEND" = "postgres" ]; then
      TELEMETRY_FLAGS+=("--remote-postgres=${SSH_USER}@${STORE_IPS[0]}:${STORE_CONTAINERS[0]}")
    elif [ "$BACKEND" = "mongo" ]; then
      TELEMETRY_FLAGS+=("--remote-mongo=${SSH_USER}@${STORE_IPS[0]}:${STORE_CONTAINERS[0]}")
    fi
  fi
  if [ "${#BUS_IPS[@]}" -gt 0 ]; then
    TELEMETRY_FLAGS+=("--remote-kafka=${SSH_USER}@${BUS_IPS[0]}:${BUS_CONTAINERS[0]}")
    if [ "$SERVER_KIND" != "axon" ]; then
      TELEMETRY_FLAGS+=("--published=transfer.account")
    fi
  fi
  TELEMETRY_FLAGS+=("--remote-ssh-opts=${SSH_OPTS_STR}")
}

build_meta() {
  local mode="$1" primed="$2" prime_s="$3" settle_s="$4" accounts="$5" routing="${6:-round-robin}"
  local load_jvm server_jvm=""
  load_jvm="$("$JAVA_HOME/bin/java" -version 2>&1 | tr '\n' ' ' | sed 's/;/,/g')"
  if [ "${#APP_IPS[@]}" -gt 0 ]; then
    server_jvm="$(vpc_ssh "${APP_IPS[0]}" "/usr/lib/jvm/temurin-25/bin/java -version 2>&1" | tr '\n' ' ' | sed 's/;/,/g' || true)"
  fi
  local stores="$BACKEND"
  if [ "${#BUS_IPS[@]}" -gt 0 ]; then stores="kafka ${BACKEND}"; fi
  if [ -n "$AUX_IP" ] && [ "$AUX_KIND" != "none" ]; then stores="${stores} ${AUX_KIND}"; fi
  printf 'topology=gcp-vpc-multi-vm;zone=%s;phase=%s;server=%s;backend=%s;nodes=%s;storeNodes=%s;busNodes=%s;aux=%s;storeDiskMode=%s;heap=%s;pool=%s;stateCacheCapacity=%s;gc=G1;serverJvm=%s;loadJvm=%s;stores=%s;primed=%s;primeSeconds=%s;settleSeconds=%s;accounts=%s;mode=%s;routing=%s' \
    "$ZONE" "$PHASE" "$SERVER_KIND" "$BACKEND" "${#APP_IPS[@]}" "${#STORE_IPS[@]}" "${#BUS_IPS[@]}" \
    "$AUX_KIND" "$STORE_DISK_MODE" "$HEAP" "$POOL" "$STATE_CACHE_CAP" \
    "$server_jvm" "$load_jvm" "$stores" "$primed" "$prime_s" "$settle_s" "$accounts" "$mode" "$routing"
}

write_install_txt() {
  local out="$1"
  printf 'server=%s\nload=%s\n' "$SERVER_STAMP" "$LOAD_STAMP" >"${out}/install.txt"
}

write_startup_json() {
  local out="$1"
  if [ -f "${BENCH_ROOT}/startup.json" ]; then
    cp "${BENCH_ROOT}/startup.json" "${out}/startup.json"
    return 0
  fi
  local entries=() i ip pid rss
  for i in "${!APP_IPS[@]}"; do
    ip="${APP_IPS[$i]}"
    pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
    rss="0"
    if [ -n "$pid" ]; then
      rss="$(vpc_ssh "$ip" "ps -o rss= -p ${pid} 2>/dev/null || echo 0" | tr -d '[:space:]')"
    fi
    entries+=("{\"node\":$((i + 1)),\"readyMs\":0,\"rssKb\":${rss:-0}}")
  done
  local joined
  joined="$(IFS=,; echo "${entries[*]}")"
  printf '{"nodes":[%s]}\n' "$joined" >"${out}/startup.json"
}

measure_rtt() {
  local from_label="$1" from_ip="$2" to_label="$3" to_ip="$4"
  local stats=""
  if [ "$from_ip" = "local" ]; then
    stats="$(ping -c 5 -i 0.2 -q "$to_ip" 2>/dev/null | awk -F' = ' '/rtt|round-trip/{print $2}' || true)"
  else
    stats="$(vpc_ssh "$from_ip" "ping -c 5 -i 0.2 -q '${to_ip}' 2>/dev/null | awk -F' = ' '/rtt|round-trip/{print \$2}'" || true)"
  fi
  echo "vpc_rtt ${from_label} -> ${to_label} (${to_ip}): ${stats:-unavailable}"
}

vm_spec_line() {
  local role="$1" name="$2" ip="$3" mt="$4"
  local cpu cores mem_gb kernel docker_ver=""
  if [ "$ip" = "local" ]; then
    cpu="$(sed -n 's/^model name[[:space:]]*:[[:space:]]*//p' /proc/cpuinfo | head -n 1)"
    cores="$(nproc)"
    mem_gb="$(( $(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo) / 1048576 ))"
    kernel="$(uname -sr)"
  else
    local info
    info="$(vpc_ssh "$ip" "
      cpu=\$(sed -n 's/^model name[[:space:]]*:[[:space:]]*//p' /proc/cpuinfo | head -n 1)
      cores=\$(nproc)
      mem_gb=\$(( \$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo) / 1048576 ))
      kernel=\$(uname -sr)
      dver=\$(docker version --format '{{.Server.Version}}' 2>/dev/null || true)
      printf '%s\t%s\t%s\t%s\t%s\n' \"\$cpu\" \"\$cores\" \"\$mem_gb\" \"\$kernel\" \"\$dver\"
    " || true)"
    IFS=$'\t' read -r cpu cores mem_gb kernel docker_ver <<<"$info"
  fi
  printf 'vm[%s]: name=%s ip=%s machine=%s cpu=%s cores=%s memGb=%s kernel=%s%s\n' \
    "$role" "$name" "$ip" "$mt" "${cpu:-unknown}" "${cores:-0}" "${mem_gb:-0}" "${kernel:-unknown}" \
    "${docker_ver:+ docker=${docker_ver}}"
}

cmd_env_info() {
  load_topology
  local out="" mode="clean"
  for arg in "$@"; do
    case "$arg" in
      --out=*) out="${arg#*=}" ;;
      --mode=*) mode="${arg#*=}" ;;
      *) log "Unknown option for env-info: $arg"; exit 2 ;;
    esac
  done

  local report
  report="$(
    echo "## remote-bench.sh $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
    echo "topology: gcp-vpc-multi-vm"
    echo "project: ${PROJECT_ID}"
    echo "zone: ${ZONE}"
    echo "cluster: ${CLUSTER_NAME}"
    echo "phase: ${PHASE}"
    echo "commit: ${COMMIT_SHA}"
    echo "dirty: ${COMMIT_DIRTY}"
    echo "server build: ${SERVER_STAMP}"
    echo "load generator build: ${LOAD_STAMP}"
    echo "server kind: ${SERVER_KIND}"
    echo "backend: ${BACKEND}"
    echo "store nodes: ${#STORE_IPS[@]}"
    echo "store disk mode: ${STORE_DISK_MODE}"
    echo "app nodes: ${#APP_IPS[@]}"
    echo "bus nodes: ${#BUS_IPS[@]}"
    echo "aux: ${AUX_KIND}"
    echo "heap: ${HEAP}"
    echo "pool: ${POOL}"
    echo "state cache capacity: ${STATE_CACHE_CAP:-default}"
    echo "mode: ${mode}"
    echo "jdk: $("$JAVA_HOME/bin/java" -version 2>&1 | sed -n 2p)"
    vm_spec_line "load" "$LOAD_NAME" "local" "$LOAD_MACHINE"
    local i
    for i in "${!APP_IPS[@]}"; do
      vm_spec_line "${APP_IDS[$i]}" "${APP_NAMES[$i]}" "${APP_IPS[$i]}" "${APP_MACHINES[$i]}"
    done
    for i in "${!STORE_IPS[@]}"; do
      vm_spec_line "${STORE_IDS[$i]}" "${STORE_NAMES[$i]}" "${STORE_IPS[$i]}" "${STORE_MACHINES[$i]}"
    done
    for i in "${!BUS_IPS[@]}"; do
      vm_spec_line "${BUS_IDS[$i]}" "${BUS_NAMES[$i]}" "${BUS_IPS[$i]}" "${BUS_MACHINES[$i]}"
    done
    if [ -n "$AUX_IP" ] && [ "$AUX_KIND" != "none" ]; then
      vm_spec_line "aux-${AUX_KIND}" "$AUX_NAME" "$AUX_IP" "$AUX_MACHINE"
    fi
    if [ "${#APP_IPS[@]}" -gt 0 ]; then
      measure_rtt "load" "local" "app-1" "${APP_IPS[0]}"
      if [ "${#STORE_IPS[@]}" -gt 0 ]; then
        measure_rtt "app-1" "${APP_IPS[0]}" "store-1" "${STORE_IPS[0]}"
      fi
      if [ "${#BUS_IPS[@]}" -gt 0 ]; then
        measure_rtt "app-1" "${APP_IPS[0]}" "bus-1" "${BUS_IPS[0]}"
      fi
      if [ -n "$AUX_IP" ] && [ "$AUX_KIND" != "none" ]; then
        measure_rtt "app-1" "${APP_IPS[0]}" "aux" "$AUX_IP"
      fi
    fi
    if [ "${#STORE_IPS[@]}" -gt 1 ]; then
      measure_rtt "store-1" "${STORE_IPS[0]}" "store-2" "${STORE_IPS[1]}"
    fi
    if [ "${#BUS_IPS[@]}" -gt 1 ]; then
      measure_rtt "bus-1" "${BUS_IPS[0]}" "bus-2" "${BUS_IPS[1]}"
    fi
  )"

  if [ -n "$out" ]; then
    mkdir -p "$out"
    printf '%s\n' "$report" >"${out}/environment.txt"
  else
    printf '%s\n' "$report"
  fi
}

# Local host-load.tsv sampler on wow-bench-load (12 columns matching hostload.py).
# Runs purely locally on the load VM with zero SSH into app/store VMs during clean measurements.
HOST_SAMPLER_PID=""
start_host_sampler() {
  local file="$1"
  printf 'epoch\tload1\tload5\tload15\tforeignCpu\ttopForeign\tforeignContainers\thostCpu\tgeneratorThread\tallowedJvmCpu\tforeignJvms\tbenchContainersUsec\n' >"$file"
  (
    while :; do
      local epoch load1 load5 load15 load_pid foreign_lines foreign_cpu top_foreign host_cpu gen_thread foreign_jvms
      epoch="$(date +%s)"
      read -r load1 load5 load15 _ </proc/loadavg
      load_pid="$(pgrep -f 'benchmark-load/lib/' | head -n 1 || true)"
      foreign_lines="$(ps -eo %cpu=,pid=,comm= | awk -v lp="${load_pid:-0}" -v me="$$" '
        $2 != lp && $2 != me && $3 != "ps" && $3 != "awk" { print $1, $2, $3 }
      ' | sort -rn)"
      foreign_cpu="$(printf '%s\n' "$foreign_lines" | awk '{s += $1} END {printf "%.0f", s}')"
      top_foreign="$(printf '%s\n' "$foreign_lines" | head -n 3 | awk '{c=$1; $1=""; $2=""; sub(/^ +/,""); printf "%s%s %.0f", (NR>1?", ":""), $0, c}')"
      host_cpu="$(ps -eo %cpu= | awk '{s += $1} END {printf "%.0f", s}')"
      gen_thread=""
      if [ -n "$load_pid" ]; then
        gen_thread="$(ps -L -p "$load_pid" -o %cpu= 2>/dev/null | awk 'BEGIN{m=0} {if ($1+0 > m) m=$1+0} END{printf "%.0f", m}')"
      fi
      foreign_jvms="$(pgrep -x java 2>/dev/null | awk -v lp="${load_pid:-0}" '$1 != lp' | paste -sd, - || true)"
      printf '%s\t%s\t%s\t%s\t%s\t%s\t\t%s\t%s\t0\t%s\t\n' \
        "$epoch" "$load1" "$load5" "$load15" "${foreign_cpu:-0}" "$top_foreign" \
        "${host_cpu:-0}" "$gen_thread" "$foreign_jvms" >>"$file"
      sleep "$SAMPLE_SECONDS"
    done
  ) &
  HOST_SAMPLER_PID=$!
}

stop_host_sampler() {
  if [ -n "$HOST_SAMPLER_PID" ]; then
    kill "$HOST_SAMPLER_PID" >/dev/null 2>&1 || true
    wait "$HOST_SAMPLER_PID" >/dev/null 2>&1 || true
    HOST_SAMPLER_PID=""
  fi
}

run_load_bin() {
  JAVA_OPTS="${DEFAULT_LOAD_JAVA_OPTS}" "$LOAD_BIN" "$@"
}

cmd_settle() {
  load_topology
  local out="" quiet_cores="0.25" quiet_seconds="3" max_seconds="180"
  local extra=()
  for arg in "$@"; do
    case "$arg" in
      --out=*) out="${arg#*=}" ;;
      --quiet-cores=*) quiet_cores="${arg#*=}" ;;
      --quiet-seconds=*) quiet_seconds="${arg#*=}" ;;
      --max-seconds=*) max_seconds="${arg#*=}" ;;
      *) extra+=("$arg") ;;
    esac
  done
  if [ -z "$out" ]; then
    out="${BENCH_ROOT}/out-$(date -u +%Y%m%d-%H%M%S)-settle"
  fi
  mkdir -p "$out"
  build_telemetry_flags
  run_load_bin settle \
    --targets="${TARGETS_CSV}" \
    --quiet-cores="${quiet_cores}" \
    --quiet-seconds="${quiet_seconds}" \
    --max-seconds="${max_seconds}" \
    --out="${out}" \
    "${TELEMETRY_FLAGS[@]}" \
    ${extra[@]+"${extra[@]}"}
}

fetch_app_logs() {
  local out="$1" i
  for i in "${!APP_IPS[@]}"; do
    vpc_scp_from "${APP_IPS[$i]}" "${BENCH_ROOT}/node.log" "${out}/${APP_IDS[$i]}.log" >/dev/null 2>&1 || true
  done
}

dump_remote_jfr() {
  local out="$1" duration="$2" i ip pid
  for i in "${!APP_IPS[@]}"; do
    ip="${APP_IPS[$i]}"
    pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
    if [ -n "$pid" ]; then
      vpc_ssh "$ip" "/usr/lib/jvm/temurin-25/bin/jcmd ${pid} JFR.dump filename=${BENCH_ROOT}/node.jfr begin=-${duration}s >/dev/null 2>&1 || true"
      vpc_scp_from "$ip" "${BENCH_ROOT}/node.jfr" "${out}/${APP_IDS[$i]}.jfr" >/dev/null 2>&1 || true
    fi
  done
}

cmd_exec_load() {
  local subcmd="$1"
  shift
  load_topology

  local scenario="" mix="" accounts="100000" distribution="uniform"
  local rate="" warm_up="" measure="" max_concurrency="4096"
  local seed_concurrency="256" sweep=false prime=false skip_seed=false reuse=false
  local mode="clean" label="$subcmd" out="" jfr=false
  local routing="round-robin" partitions=""
  local http_clients="$DEFAULT_HTTP_CLIENTS" in_flight_per_target="$DEFAULT_IN_FLIGHT_PER_TARGET"
  local pass=()

  for arg in "$@"; do
    case "$arg" in
      --scenario=*) scenario="${arg#*=}" ;;
      --mix=*) mix="${arg#*=}" ;;
      --accounts=*) accounts="${arg#*=}" ;;
      --distribution=*) distribution="${arg#*=}" ;;
      --rate=*) rate="${arg#*=}" ;;
      --warm-up=*) warm_up="${arg#*=}" ;;
      --measure=*) measure="${arg#*=}" ;;
      --max-concurrency=*) max_concurrency="${arg#*=}" ;;
      --seed-concurrency=*) seed_concurrency="${arg#*=}" ;;
      --http-clients=*) http_clients="${arg#*=}" ;;
      --in-flight-per-target=*) in_flight_per_target="${arg#*=}" ;;
      --routing=*) routing="${arg#*=}" ;;
      --partitions=*) partitions="${arg#*=}" ;;
      --sweep) sweep=true ;;
      --prime) prime=true ;;
      --skip-seed) skip_seed=true ;;
      --reuse) reuse=true; skip_seed=true ;;
      --mode=*) mode="${arg#*=}" ;;
      --label=*) label="${arg#*=}" ;;
      --out=*) out="${arg#*=}" ;;
      --jfr) jfr=true ;;
      --backend=* | --nodes=* | --heap=* | --no-bus | --install=* | --server-args=*) ;;
      *) pass+=("$arg") ;;
    esac
  done

  if [ "$mode" != "clean" ] && [ "$mode" != "diagnostic" ]; then
    log "--mode must be clean or diagnostic, not $mode"
    exit 2
  fi
  if [ "$routing" != "round-robin" ] && [ "$routing" != "partition-aware" ]; then
    log "--routing must be round-robin or partition-aware, not $routing"
    exit 2
  fi
  if [ "$mode" = "clean" ] && [ "$jfr" = true ]; then
    log "--mode=clean refuses --jfr; pass --mode=diagnostic for flight recordings"
    exit 2
  fi

  if [ -z "$scenario" ] && [ -z "$mix" ]; then
    scenario="E1"
  fi
  if [ -z "$out" ]; then
    out="${BENCH_ROOT}/out-$(date -u +%Y%m%d-%H%M%S)-${label}"
  fi
  mkdir -p "$out"

  write_install_txt "$out"
  write_startup_json "$out"
  cmd_env_info --out="$out" --mode="$mode"

  build_telemetry_flags

  local routing_args=(--routing="${routing}")
  if [ -n "$NODE_IDS_CSV" ]; then
    routing_args+=(--node-ids="${NODE_IDS_CSV}")
  fi
  if [ -n "$partitions" ]; then
    routing_args+=(--partitions="${partitions}")
  fi

  if [ "$skip_seed" != true ]; then
    log "Seeding ${accounts} accounts -> ${TARGETS_CSV}"
    run_load_bin seed \
      --targets="${TARGETS_CSV}" \
      --accounts="${accounts}" \
      --concurrency="${seed_concurrency}" \
      --http-clients="${http_clients}" \
      "${routing_args[@]}" | tee "${out}/seed.log" >&2
    local check_args=(--targets="${TARGETS_CSV}" --accounts="${accounts}" --http-clients="${http_clients}" "${routing_args[@]}")
    if [ -n "$scenario" ]; then check_args+=("--scenario=${scenario}"); fi
    if [ -n "$mix" ]; then check_args+=("--mix=${mix}"); fi
    run_load_bin check "${check_args[@]}" | tee "${out}/check.log" >&2
  fi

  local primed="false" prime_s=0 settle_s=0
  if [ "$prime" = true ]; then
    log "Priming ${accounts} accounts..."
    local t0=$SECONDS
    run_load_bin prime \
      --targets="${TARGETS_CSV}" \
      --accounts="${accounts}" \
      --concurrency="${seed_concurrency}" \
      --http-clients="${http_clients}" \
      "${routing_args[@]}" \
      --out="${out}" | tee "${out}/prime.log" >&2
    primed="true"
    prime_s=$((SECONDS - t0))
    local ts=$SECONDS
    cmd_settle --out="${out}" | tee "${out}/settle.log" >&2
    settle_s=$((SECONDS - ts))
  elif [ "$reuse" = true ]; then
    local ts=$SECONDS
    cmd_settle --out="${out}" | tee "${out}/settle.log" >&2
    settle_s=$((SECONDS - ts))
  fi

  local meta
  meta="$(build_meta "$mode" "$primed" "$prime_s" "$settle_s" "$accounts" "$routing")"

  local load_args=(
    --targets="${TARGETS_CSV}"
    --accounts="${accounts}"
    --distribution="${distribution}"
    --http-clients="${http_clients}"
    "${routing_args[@]}"
    --out="${out}"
    --meta="${meta}"
  )
  if [ -n "$scenario" ]; then load_args+=("--scenario=${scenario}"); fi
  if [ -n "$mix" ]; then load_args+=("--mix=${mix}"); fi

  if [ "$subcmd" = "run" ]; then
    load_args+=(
      --rate="${rate:-3000}"
      --warm-up="${warm_up:-30}"
      --measure="${measure:-60}"
      --in-flight-per-target="${in_flight_per_target}"
      --label="${label}"
      --mode="${mode}"
      "${TELEMETRY_FLAGS[@]}"
    )
  else
    load_args+=(
      --max-concurrency="${max_concurrency}"
      --mode="${mode}"
      "${TELEMETRY_FLAGS[@]}"
    )
    if [ -n "$warm_up" ]; then load_args+=("--warm-up=${warm_up}"); fi
    if [ "$sweep" = true ]; then load_args+=(--sweep); fi
  fi

  trap stop_host_sampler EXIT
  start_host_sampler "${out}/host-load.tsv"
  local status=0
  run_load_bin "$subcmd" "${load_args[@]}" ${pass[@]+"${pass[@]}"} || status=$?
  stop_host_sampler
  trap - EXIT

  if [ "$jfr" = true ]; then
    dump_remote_jfr "$out" "$(( ${warm_up:-30} + ${measure:-60} + 5 ))"
  fi
  fetch_app_logs "$out"

  return "$status"
}

cmd_inspect() {
  load_topology
  local out="" sql="" do_settle=true
  for arg in "$@"; do
    case "$arg" in
      --out=*) out="${arg#*=}" ;;
      --sql=*) sql="${arg#*=}" ;;
      --no-settle) do_settle=false ;;
      --reuse | --backend=* | --nodes=* | --accounts=* | --heap=* | --no-bus | --mode=*) ;;
      *) log "Unknown option for inspect: $arg"; exit 2 ;;
    esac
  done
  if [ -z "$out" ]; then
    out="${BENCH_ROOT}/out-$(date -u +%Y%m%d-%H%M%S)-inspect"
  fi
  mkdir -p "$out"

  if [ "$do_settle" = true ]; then
    cmd_settle --out="$out" | tee "${out}/settle.log" >&2
  fi

  local rss_csv="" i ip pid rss
  for i in "${!APP_IPS[@]}"; do
    ip="${APP_IPS[$i]}"
    pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
    rss="0"
    if [ -n "$pid" ]; then
      rss="$(vpc_ssh "$ip" "ps -o rss= -p ${pid} 2>/dev/null || echo 0" | tr -d '[:space:]')"
    fi
    rss_csv="${rss_csv:+${rss_csv},}${rss:-0}"
  done

  local store_json=""
  if [ -n "$sql" ] && [ -f "$sql" ] && [ "$BACKEND" = "postgres" ] && [ "${#STORE_IPS[@]}" -gt 0 ]; then
    store_json="$(vpc_ssh "${STORE_IPS[0]}" "sudo docker exec -i '${STORE_CONTAINERS[0]}' psql -U postgres -d transfer -XqtA" <"$sql")"
  fi

  printf '{"rssKb":[%s],"store":%s}\n' "$rss_csv" "${store_json:-null}" >"${out}/inspect.json"
  log "Wrote ${out}/inspect.json"
}

remote_idle_cpu() {
  local ip="$1" container="$2" window="$3" file="$4"
  local until=$((SECONDS + window))
  : >"$file"
  while [ "$SECONDS" -lt "$until" ]; do
    vpc_ssh "$ip" "sudo docker stats --no-stream --format '{{.CPUPerc}}' '${container}'" | tr -d '%\r ' >>"$file"
    sleep 2
  done
}

cmd_idle() {
  load_topology
  local quiet=45 window=60 profile=20 accounts=100 skip_seed=false out=""
  for arg in "$@"; do
    case "$arg" in
      --quiet=*) quiet="${arg#*=}" ;;
      --window=*) window="${arg#*=}" ;;
      --profile=*) profile="${arg#*=}" ;;
      --accounts=*) accounts="${arg#*=}" ;;
      --skip-seed) skip_seed=true ;;
      --out=*) out="${arg#*=}" ;;
      --backend=* | --nodes=* | --no-bus | --mode=*) ;;
      *) log "Unknown option for idle: $arg"; exit 2 ;;
    esac
  done
  if [ -z "$out" ]; then
    out="${BENCH_ROOT}/out-$(date -u +%Y%m%d-%H%M%S)-idle-${BACKEND}-n${#APP_IPS[@]}"
  fi
  mkdir -p "$out"
  write_install_txt "$out"
  cmd_env_info --out="$out" --mode="clean"
  build_telemetry_flags

  if [ "$skip_seed" != true ]; then
    run_load_bin seed --targets="${TARGETS_CSV}" --accounts="${accounts}" --concurrency=32 --http-clients="${DEFAULT_HTTP_CLIENTS}" | tee "${out}/seed.log" >&2
    run_load_bin check --targets="${TARGETS_CSV}" --accounts="${accounts}" --http-clients="${DEFAULT_HTTP_CLIENTS}" | tee "${out}/check.log" >&2
  fi

  local store_ip="${STORE_IPS[0]}"
  local store_container="${STORE_CONTAINERS[0]}"

  log "Idle quiet period: ${quiet}s, then measuring ${store_container} on ${store_ip} for ${window}s..."
  sleep "$quiet"

  if [ "$BACKEND" = "mongo" ]; then
    local before after started
    before="$(vpc_ssh "$store_ip" "sudo docker exec '${store_container}' mongosh --quiet --port 27017 transfer --eval 'JSON.stringify(db.serverStatus().opcounters)'")"
    started="$(now_ms)"
    remote_idle_cpu "$store_ip" "$store_container" "$window" "${out}/cpu-with-nodes.txt"
    after="$(vpc_ssh "$store_ip" "sudo docker exec '${store_container}' mongosh --quiet --port 27017 transfer --eval 'JSON.stringify(db.serverStatus().opcounters)'")"
    printf '{"millis":%s,"before":%s,"after":%s}\n' "$(( $(now_ms) - started ))" "$before" "$after" >"${out}/opcounters.json"
    vpc_ssh "$store_ip" "sudo docker exec '${store_container}' mongosh --quiet --port 27017 transfer --eval 'db.setProfilingLevel(0); db.system.profile.drop(); db.createCollection(\"system.profile\", {capped: true, size: 256 * 1024 * 1024}); db.setProfilingLevel(2)' >/dev/null"
    sleep "$profile"
    vpc_ssh "$store_ip" "sudo docker exec '${store_container}' mongosh --quiet --port 27017 transfer --eval '
      db.setProfilingLevel(0);
      const ops = db.system.profile.aggregate([
        {\$project: {op: 1, ns: 1, command: {\$arrayElemAt: [{\$map: {input: {\$objectToArray: {\$ifNull: [\"\$command\", {}]}}, in: \"\$\$this.k\"}}, 0]}}},
        {\$group: {_id: {op: \"\$op\", ns: \"\$ns\", command: \"\$command\"}, count: {\$sum: 1}}}, {\$sort: {count: -1}}
      ]).toArray();
      const first = db.system.profile.find().sort({ts: 1}).limit(1).toArray()[0];
      const last = db.system.profile.find().sort({ts: -1}).limit(1).toArray()[0];
      print(JSON.stringify({millis: first && last ? last.ts - first.ts : 0, operations: ops.map(o => ({op: o._id.op, ns: o._id.ns, command: o._id.command || null, count: o.count}))}));
    '" >"${out}/profile.json"
  else
    local started
    vpc_ssh "$store_ip" "sudo docker exec '${store_container}' psql -U postgres -d transfer -X -q -c 'create extension if not exists pg_stat_statements; select pg_stat_statements_reset();' >/dev/null 2>&1 || true"
    started="$(now_ms)"
    remote_idle_cpu "$store_ip" "$store_container" "$window" "${out}/cpu-with-nodes.txt"
    vpc_ssh "$store_ip" "sudo docker exec '${store_container}' psql -U postgres -d transfer -X -q -At -F \$'\t' -c \"select calls, regexp_replace(query, '\\\\s+', ' ', 'g') from pg_stat_statements where dbid = (select oid from pg_database where datname = 'transfer') order by calls desc\"" >"${out}/statements.tsv" 2>/dev/null || : >"${out}/statements.tsv"
    printf '{"millis":%s}\n' "$(( $(now_ms) - started ))" >"${out}/statements.json"
  fi

  log "Stopping remote app nodes to measure store baseline CPU for ${window}s..."
  local ip
  for ip in "${APP_IPS[@]}"; do
    vpc_ssh "$ip" "
      if [ -f ${BENCH_ROOT}/node.pid ]; then
        pid=\$(cat ${BENCH_ROOT}/node.pid || true)
        if [ -n \"\$pid\" ]; then
          kill \"\$pid\" >/dev/null 2>&1 || true
          for _ in \$(seq 1 150); do kill -0 \"\$pid\" 2>/dev/null || break; sleep 0.2; done
          kill -9 \"\$pid\" >/dev/null 2>&1 || true
        fi
        rm -f ${BENCH_ROOT}/node.pid
      fi
    "
  done
  sleep 15
  remote_idle_cpu "$store_ip" "$store_container" "$window" "${out}/cpu-without-nodes.txt"

  local store_chip store_cores store_mem store_os store_dcpu store_dmem
  store_chip="$(vpc_ssh "$store_ip" "sed -n 's/^model name[[:space:]]*:[[:space:]]*//p' /proc/cpuinfo | head -n 1")"
  store_cores="$(vpc_ssh "$store_ip" "nproc")"
  store_mem="$(vpc_ssh "$store_ip" "echo \$(( \$(sed -n 's/^MemTotal:[[:space:]]*\([0-9]*\).*/\1/p' /proc/meminfo) * 1024 ))")"
  store_os="$(vpc_ssh "$store_ip" "uname -sr")"
  store_dcpu="$(vpc_ssh "$store_ip" "sudo docker info --format '{{.NCPU}}' 2>/dev/null || true")"
  store_dmem="$(vpc_ssh "$store_ip" "sudo docker info --format '{{.MemTotal}}' 2>/dev/null || true")"
  {
    echo "backend=${BACKEND}"
    echo "nodes=${#APP_IPS[@]}"
    echo "accounts=${accounts}"
    echo "quietSeconds=${quiet}"
    echo "windowSeconds=${window}"
    echo "commit=${COMMIT_SHA}"
    echo "machine.chip=${store_chip}"
    echo "machine.cores=${store_cores}"
    echo "machine.memoryBytes=${store_mem}"
    echo "machine.os=${store_os}"
    echo "machine.dockerCpus=${store_dcpu}"
    echo "machine.dockerMemoryBytes=${store_dmem}"
    echo "machine.actions=false"
    echo "meta=$(build_meta clean false 0 0 "$accounts")"
  } >"${out}/session.txt"
  log "Idle measurement saved in ${out}"
}

cmd_handover() {
  load_topology
  local node_index=1 stop_after=20 down_s=15 sig="TERM" out="" log_file=""
  for arg in "$@"; do
    case "$arg" in
      --node=*) node_index="${arg#*=}" ;;
      --stop-after=*) stop_after="${arg#*=}" ;;
      --down=*) down_s="${arg#*=}" ;;
      --signal=*) sig="${arg#*=}" ;;
      --out=*) out="${arg#*=}" ;;
      --log=*) log_file="${arg#*=}" ;;
      *) log "Unknown option for handover: $arg"; exit 2 ;;
    esac
  done

  local idx=$((node_index - 1))
  if [ "$idx" -lt 0 ] || [ "$idx" -ge "${#APP_IPS[@]}" ]; then
    log "Invalid --node=${node_index}; cluster has ${#APP_IPS[@]} app node(s)"
    exit 2
  fi
  local ip="${APP_IPS[$idx]}"
  local id="${APP_IDS[$idx]}"
  if [ -z "$out" ]; then
    out="${BENCH_ROOT}/out-$(date -u +%Y%m%d-%H%M%S)-handover"
  fi
  mkdir -p "$out"

  if [ -n "$log_file" ]; then
    log "Waiting for ': measure' in ${log_file}..."
    for _ in $(seq 1 900); do
      if [ -f "$log_file" ] && grep -q ': measure$' "$log_file"; then
        break
      fi
      sleep 1
    done
    if [ ! -f "$log_file" ] || ! grep -q ': measure$' "$log_file"; then
      log "Timed out waiting for ': measure' in ${log_file}"
      return 1
    fi
  fi

  sleep "$stop_after"
  local old_pid stop_ts stopped_ts restart_ts new_pid
  old_pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
  if [ -z "$old_pid" ]; then
    log "No running PID on ${id} (${ip})"
    return 1
  fi
  stop_ts="$(date +%s.%N)"
  echo "[handover] ${stop_ts} stopping ${id} (${ip}, pid ${old_pid}) with SIG${sig}" | tee -a "${out}/handover.log" >&2
  vpc_ssh "$ip" "
    kill -s '${sig}' '${old_pid}' 2>/dev/null || true
    for _ in \$(seq 1 300); do kill -0 '${old_pid}' 2>/dev/null || break; sleep 0.1; done
    if kill -0 '${old_pid}' 2>/dev/null; then
      kill -9 '${old_pid}' 2>/dev/null || true
    fi
  "
  stopped_ts="$(date +%s.%N)"
  echo "[handover] ${stopped_ts} stopped ${id}; down for ${down_s}s" | tee -a "${out}/handover.log" >&2

  sleep "$down_s"
  vpc_ssh "$ip" "bash ${BENCH_ROOT}/start-node.sh"
  new_pid="$(vpc_ssh "$ip" "cat ${BENCH_ROOT}/node.pid 2>/dev/null || true" | tr -d '[:space:]')"
  restart_ts="$(date +%s.%N)"
  echo "[handover] ${restart_ts} restarted ${id} (${ip}, pid ${new_pid})" | tee -a "${out}/handover.log" >&2
  printf '{"node":"%s","ip":"%s","signal":"%s","oldPid":%s,"newPid":%s,"stopAt":%s,"stoppedAt":%s,"restartedAt":%s,"downSeconds":%s}\n' \
    "$id" "$ip" "$sig" "${old_pid:-0}" "${new_pid:-0}" "$stop_ts" "$stopped_ts" "$restart_ts" "$down_s" >"${out}/handover.json"
}

cmd_store_pause() {
  local action="$1"
  shift
  load_topology
  local target="1" out=""
  for arg in "$@"; do
    case "$arg" in
      --store=*) target="${arg#*=}" ;;
      --out=*) out="${arg#*=}" ;;
      *) log "Unknown option for ${action}-store: $arg"; exit 2 ;;
    esac
  done

  local indices=() i
  if [ "$target" = "all" ]; then
    for i in "${!STORE_IPS[@]}"; do indices+=("$i"); done
  else
    local idx=$((target - 1))
    if [ "$idx" -lt 0 ] || [ "$idx" -ge "${#STORE_IPS[@]}" ]; then
      log "Invalid --store=${target}; cluster has ${#STORE_IPS[@]} store node(s)"
      exit 2
    fi
    indices=("$idx")
  fi

  local ts
  ts="$(date +%s.%N)"
  for i in "${indices[@]}"; do
    vpc_ssh "${STORE_IPS[$i]}" "sudo docker '${action}' '${STORE_CONTAINERS[$i]}'" >/dev/null
    log "${ts} ${action}d ${STORE_CONTAINERS[$i]} on ${STORE_IDS[$i]} (${STORE_IPS[$i]})"
    if [ -n "$out" ]; then
      mkdir -p "$out"
      echo "${ts} ${action} ${STORE_IDS[$i]} ${STORE_IPS[$i]} ${STORE_CONTAINERS[$i]}" >>"${out}/store-pause.log"
    fi
  done
}

usage() {
  cat >&2 <<'EOF'
Usage: remote-bench.sh <command> [options]
  run           Run open-loop benchmark from wow-bench-load with VPC JMX & remote telemetry
  saturate      Run closed-loop saturation sweep from wow-bench-load
  settle        Wait for remote app nodes & store containers to go quiet
  inspect       Capture remote app RSS and optional PostgreSQL --sql=<file> inspection JSON
  idle          Measure idle store CPU & query/opcounter cost with and without app nodes
  handover      Gracefully stop (or SIGKILL) and restart one app node during a measured run
  pause-store   Pause store container(s) on store VM(s) (lost-leases recovery)
  unpause-store Unpause store container(s) on store VM(s)
  env-info      Emit environment.txt with VM specs and measured VPC ping RTT matrix
EOF
  exit 2
}

cmd="${1:-}"
[ -n "$cmd" ] || usage
shift
case "$cmd" in
  run) cmd_exec_load run "$@" ;;
  saturate) cmd_exec_load saturate "$@" ;;
  settle) cmd_settle "$@" ;;
  inspect) cmd_inspect "$@" ;;
  idle) cmd_idle "$@" ;;
  handover) cmd_handover "$@" ;;
  pause-store) cmd_store_pause pause "$@" ;;
  unpause-store) cmd_store_pause unpause "$@" ;;
  env-info) cmd_env_info "$@" ;;
  *) usage ;;
esac
