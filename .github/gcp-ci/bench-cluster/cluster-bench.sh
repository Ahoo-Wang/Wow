#!/usr/bin/env bash
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
#
# Ephemeral GCP Multi-VM Production VPC Benchmark Cluster orchestrator (Track B).
# Provisions colocated Load / 1..N App / Dedicated Local-NVMe Store / Optional Kafka VMs
# inside the existing wow-ci VPC with a hard GCP maxRunDuration auto-delete backstop.
#
# Usage:
#   .github/gcp-ci/bench-cluster/cluster-bench.sh up [--nodes=3] [--backend=postgres|mongo] [--no-bus] [--heap=4g] [--server-dist=<dir>] [--server-args="..."]
#   .github/gcp-ci/bench-cluster/cluster-bench.sh run --scenario=E1 --accounts=100000 --rate=3000 --warm-up=30 --measure=60 [--distribution=uniform] [--prime] [--label=run]
#   .github/gcp-ci/bench-cluster/cluster-bench.sh saturate --scenario=E1 --accounts=100000 --max-concurrency=4096 [--distribution=uniform] [--sweep] [--prime] [--label=sat]
#   .github/gcp-ci/bench-cluster/cluster-bench.sh status
#   .github/gcp-ci/bench-cluster/cluster-bench.sh down
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
COMPOSE_FILE="$ROOT/test/benchmarks/harness/compose.yml"
RESULTS_ROOT="$ROOT/test/benchmarks/results/e2e/gcp-cluster"

file_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

log() { echo "[gcp-bench-cluster] $*" >&2; }

compose_image() {
  local service="$1"
  awk -v svc="$service" '
    $0 ~ "^  " svc ":" { in_svc = 1; next }
    in_svc && /^  [a-z]/ { in_svc = 0 }
    in_svc && /^    image:/ { print $2; exit }
  ' "$COMPOSE_FILE"
}

tf_out() {
  (cd "$SCRIPT_DIR" && terraform output -json)
}

ssh_vm() {
  local project="$1" zone="$2" vm="$3"
  shift 3
  gcloud compute ssh "$vm" \
    --project="$project" \
    --zone="$zone" \
    --tunnel-through-iap \
    --quiet \
    --command="$*"
}

scp_to_vm() {
  local project="$1" zone="$2" src="$3" vm="$4" dst="$5"
  gcloud compute scp "$src" "${vm}:${dst}" \
    --project="$project" \
    --zone="$zone" \
    --tunnel-through-iap \
    --quiet
}

scp_from_vm() {
  local project="$1" zone="$2" vm="$3" src="$4" dst="$5"
  gcloud compute scp --recurse "${vm}:${src}" "$dst" \
    --project="$project" \
    --zone="$zone" \
    --tunnel-through-iap \
    --quiet
}

wait_ready() {
  local project="$1" zone="$2" vm="$3"
  log "Waiting for ${vm} startup script (.ready)..."
  for _ in $(seq 1 90); do
    if ssh_vm "$project" "$zone" "$vm" "test -f /opt/wow-bench/.ready" >/dev/null 2>&1; then
      return 0
    fi
    sleep 3
  done
  log "Timed out waiting for ${vm} to become ready."
  return 1
}

cmd_up() {
  local nodes=3 backend="postgres" no_bus=false heap="4g" server_dist="" server_args="" zone_override=""
  local store_machine="c3-standard-8-lssd" app_machine="c3-standard-8" load_machine="c3-standard-8" bus_machine="c3-standard-8-lssd"
  local max_run_seconds=10800
  for arg in "$@"; do
    case "$arg" in
      --nodes=*) nodes="${arg#*=}" ;;
      --backend=*) backend="${arg#*=}" ;;
      --no-bus) no_bus=true ;;
      --heap=*) heap="${arg#*=}" ;;
      --zone=*) zone_override="${arg#*=}" ;;
      --server-dist=*) server_dist="${arg#*=}" ;;
      --server-args=*) server_args="${arg#*=}" ;;
      --store-machine=*) store_machine="${arg#*=}" ;;
      --app-machine=*) app_machine="${arg#*=}" ;;
      --load-machine=*) load_machine="${arg#*=}" ;;
      --bus-machine=*) bus_machine="${arg#*=}" ;;
      --max-run-seconds=*) max_run_seconds="${arg#*=}" ;;
      *) log "Unknown option for up: $arg"; exit 1 ;;
    esac
  done

  if [ ! -f "$SCRIPT_DIR/terraform.tfvars" ]; then
    log "Missing $SCRIPT_DIR/terraform.tfvars (copy terraform.tfvars.example first)."
    exit 1
  fi

  local enable_bus="true"
  if [ "$no_bus" = true ]; then enable_bus="false"; fi

  log "Building benchmark distributions locally..."
  if [ -z "$server_dist" ]; then
    (cd "$ROOT" && ./gradlew :benchmark-server:installDist :benchmark-load:installDist --stacktrace)
    server_dist="$ROOT/test/benchmarks/server/build/install/benchmark-server"
  else
    (cd "$ROOT" && ./gradlew :benchmark-load:installDist --stacktrace)
  fi
  local load_dist="$ROOT/test/benchmarks/load/build/install/benchmark-load"

  local tmpdir
  tmpdir="$(mktemp -d)"
  # Expand $tmpdir now so the EXIT trap still cleans up after local scope exits under set -u.
  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'" EXIT
  COPYFILE_DISABLE=1 tar -C "$server_dist" -czf "$tmpdir/server.tgz" .
  COPYFILE_DISABLE=1 tar -C "$load_dist" -czf "$tmpdir/load.tgz" .
  local server_sha
  server_sha="$(file_sha256 "$tmpdir/server.tgz")"

  log "Provisioning colocated GCP benchmark cluster (nodes=${nodes}, backend=${backend}, bus=${enable_bus})..."
  local tf_extra_vars=()
  if [ -n "$zone_override" ]; then
    tf_extra_vars+=("-var=zone=${zone_override}")
  fi
  (
    cd "$SCRIPT_DIR"
    terraform init -input=false >/dev/null
    terraform apply -auto-approve \
      -var="app_node_count=${nodes}" \
      -var="enable_bus=${enable_bus}" \
      -var="store_machine_type=${store_machine}" \
      -var="app_machine_type=${app_machine}" \
      -var="load_machine_type=${load_machine}" \
      -var="bus_machine_type=${bus_machine}" \
      -var="max_run_seconds=${max_run_seconds}" \
      ${tf_extra_vars[@]+"${tf_extra_vars[@]}"}
  )

  local tf
  tf="$(tf_out)"
  local project zone load_name store_name store_ip bus_name bus_ip
  project="$(echo "$tf" | jq -r '.project_id.value')"
  zone="$(echo "$tf" | jq -r '.zone.value')"
  load_name="$(echo "$tf" | jq -r '.load_name.value')"
  store_name="$(echo "$tf" | jq -r '.store_name.value')"
  store_ip="$(echo "$tf" | jq -r '.store_ip.value')"
  bus_name="$(echo "$tf" | jq -r '.bus_name.value')"
  bus_ip="$(echo "$tf" | jq -r '.bus_ip.value')"
  local app_names=() app_ips=() line
  while IFS= read -r line; do
    [ -n "$line" ] && app_names+=("$line")
  done < <(echo "$tf" | jq -r '.app_names.value[]')
  while IFS= read -r line; do
    [ -n "$line" ] && app_ips+=("$line")
  done < <(echo "$tf" | jq -r '.app_ips.value[]')

  wait_ready "$project" "$zone" "$store_name"
  if [ -n "$bus_name" ]; then wait_ready "$project" "$zone" "$bus_name"; fi
  wait_ready "$project" "$zone" "$load_name"
  for vm in "${app_names[@]}"; do wait_ready "$project" "$zone" "$vm"; done

  log "Starting dedicated ${backend} store on ${store_name} (${store_ip}, Local NVMe SSD)..."
  if [ "$backend" = "postgres" ]; then
    local pg_image
    pg_image="$(compose_image postgres)"
    ssh_vm "$project" "$zone" "$store_name" "
      set -euo pipefail
      sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
      sudo docker run -d --name wow-bench-store --restart unless-stopped \
        -p 5432:5432 \
        -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=transfer \
        '${pg_image}' \
        postgres -c max_connections=500 -c shared_buffers=8GB -c effective_cache_size=24GB \
        -c track_wal_io_timing=on -c max_wal_size=16GB -c checkpoint_timeout=15min \
        -c wal_compression=lz4 -c synchronous_commit=on -c full_page_writes=on
      ready=false
      for _ in \$(seq 1 40); do
        if sudo docker exec wow-bench-store pg_isready -U postgres -d transfer; then
          ready=true
          break
        fi
        sleep 2
      done
      [ \"\$ready\" = 'true' ]
    "
  elif [ "$backend" = "mongo" ]; then
    local mongo_image
    mongo_image="$(compose_image mongo)"
    ssh_vm "$project" "$zone" "$store_name" "
      set -euo pipefail
      sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
      sudo docker run -d --name wow-bench-store --restart unless-stopped \
        -p 27017:27017 \
        -e GLIBC_TUNABLES=glibc.pthread.rseq=1 \
        '${mongo_image}' \
        mongod --replSet rs0 --bind_ip_all --port 27017 --wiredTigerCacheSizeGB 16
      ready=false
      for _ in \$(seq 1 40); do
        if sudo docker exec wow-bench-store mongosh --quiet --port 27017 --eval \"try { rs.status().ok } catch (e) { rs.initiate({_id: 'rs0', members: [{_id: 0, host: '${store_ip}:27017'}]}).ok }\" | grep -q 1; then
          ready=true
          break
        fi
        sleep 2
      done
      [ \"\$ready\" = 'true' ]
    "
  else
    log "Unsupported backend: ${backend} (use postgres or mongo)"
    exit 1
  fi

  if [ -n "$bus_name" ]; then
    local kafka_image
    kafka_image="$(compose_image kafka)"
    log "Starting dedicated Kafka broker on ${bus_name} (${bus_ip}, Local NVMe SSD)..."
    ssh_vm "$project" "$zone" "$bus_name" "
      set -euo pipefail
      sudo docker rm -f wow-bench-bus >/dev/null 2>&1 || true
      sudo docker run -d --name wow-bench-bus --restart unless-stopped \
        -p 9092:9092 \
        -e CLUSTER_ID=wow-gcp-bench-kafka-01 \
        -e KAFKA_NODE_ID=1 \
        -e KAFKA_PROCESS_ROLES=broker,controller \
        -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:29093 \
        -e KAFKA_LISTENERS=PLAINTEXT://0.0.0.0:9092,CONTROLLER://localhost:29093 \
        -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://${bus_ip}:9092 \
        -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT \
        -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
        -e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT \
        -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
        -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
        -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 \
        -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
        -e KAFKA_NUM_PARTITIONS=24 \
        -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=true \
        -e KAFKA_LOG_RETENTION_HOURS=1 \
        -e KAFKA_HEAP_OPTS='-Xms4g -Xmx4g' \
        '${kafka_image}'
      ready=false
      for _ in \$(seq 1 40); do
        if sudo docker exec wow-bench-bus kafka-topics --bootstrap-server localhost:9092 --list >/dev/null 2>&1; then
          ready=true
          break
        fi
        sleep 3
      done
      [ \"\$ready\" = 'true' ]
    "
  fi

  log "Uploading load generator to ${load_name}..."
  scp_to_vm "$project" "$zone" "$tmpdir/load.tgz" "$load_name" "/opt/wow-bench/load.tgz"
  ssh_vm "$project" "$zone" "$load_name" "
    rm -rf /opt/wow-bench/load && mkdir -p /opt/wow-bench/load
    tar --warning=no-unknown-keyword -xzf /opt/wow-bench/load.tgz -C /opt/wow-bench/load
  "

  for idx in "${!app_names[@]}"; do
    local vm="${app_names[$idx]}"
    local ip="${app_ips[$idx]}"
    local node_id="node-$((idx + 1))"
    log "Uploading and starting ${node_id} on ${vm} (${ip})..."
    local remote_sha
    remote_sha="$(ssh_vm "$project" "$zone" "$vm" "sha256sum /opt/wow-bench/server.tgz 2>/dev/null | awk '{print \$1}'" || true)"
    if [ "$remote_sha" != "$server_sha" ]; then
      scp_to_vm "$project" "$zone" "$tmpdir/server.tgz" "$vm" "/opt/wow-bench/server.tgz"
    else
      log "${vm}: server.tgz already up to date (${server_sha:0:12})"
    fi

    local store_args=""
    if [ "$backend" = "postgres" ]; then
      store_args="--spring.profiles.active=postgres --spring.datasource.url=jdbc:postgresql://${store_ip}:5432/transfer --spring.datasource.username=postgres --spring.datasource.password=postgres"
    else
      store_args="--spring.profiles.active=mongo --spring.mongodb.uri=mongodb://${store_ip}:27017/?replicaSet=rs0"
    fi
    local bus_args="--wow.transport=none"
    if [ -n "$bus_ip" ]; then
      bus_args="--wow.kafka.bootstrap-servers=${bus_ip}:9092"
    fi

    ssh_vm "$project" "$zone" "$vm" "
      set -euo pipefail
      if [ -f /opt/wow-bench/node.pid ]; then
        old_pid=\$(cat /opt/wow-bench/node.pid || true)
        if [ -n \"\$old_pid\" ]; then
          kill \"\$old_pid\" >/dev/null 2>&1 || true
          sleep 1
          kill -9 \"\$old_pid\" >/dev/null 2>&1 || true
        fi
        rm -f /opt/wow-bench/node.pid
      fi
      rm -rf /opt/wow-bench/server && mkdir -p /opt/wow-bench/server
      tar --warning=no-unknown-keyword -xzf /opt/wow-bench/server.tgz -C /opt/wow-bench/server
      launcher=\$(find /opt/wow-bench/server/bin -maxdepth 1 -type f ! -name '*.bat' | head -n 1)
      export JAVA_HOME=/usr/lib/jvm/temurin-25
      export PATH=\"\$JAVA_HOME/bin:\$PATH\"
      export JAVA_OPTS=\"-Xms${heap} -Xmx${heap} -XX:+UseG1GC\"
      nohup \"\$launcher\" \
        --server.port=18080 \
        --wow.node.id=${node_id} \
        --wow.internal.host=${ip} \
        --wow.internal.port=19090 \
        ${store_args} ${bus_args} ${server_args} \
        >/opt/wow-bench/node.log 2>&1 </dev/null &
      pid=\$!
      echo \"\$pid\" > /opt/wow-bench/node.pid
      ready=false
      for _ in \$(seq 1 60); do
        if ! kill -0 \"\$pid\" 2>/dev/null; then
          echo \"Node ${node_id} exited early:\" >&2
          tail -40 /opt/wow-bench/node.log >&2
          exit 1
        fi
        if [ \"\$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/wow/manifest)\" != '000' ]; then
          ready=true
          break
        fi
        sleep 2
      done
      if [ \"\$ready\" != 'true' ]; then
        echo \"Node ${node_id} did not become ready:\" >&2
        tail -40 /opt/wow-bench/node.log >&2
        exit 1
      fi
      echo \"${node_id} ready on ${ip}:18080 (internal ${ip}:19090)\"
    "
  done

  log "Cluster UP! Targets: $(printf 'http://%s:18080,' "${app_ips[@]}" | sed 's/,$//')"
}

cmd_exec_load() {
  local mode="$1"
  shift
  local scenario="E1" accounts=100000 distribution="uniform" rate=3000 warm_up=30 measure=60
  local max_concurrency=4096 sweep=false prime=false skip_seed=false label="$mode" seed_concurrency=256
  for arg in "$@"; do
    case "$arg" in
      --scenario=*) scenario="${arg#*=}" ;;
      --accounts=*) accounts="${arg#*=}" ;;
      --distribution=*) distribution="${arg#*=}" ;;
      --rate=*) rate="${arg#*=}" ;;
      --warm-up=*) warm_up="${arg#*=}" ;;
      --measure=*) measure="${arg#*=}" ;;
      --max-concurrency=*) max_concurrency="${arg#*=}" ;;
      --seed-concurrency=*) seed_concurrency="${arg#*=}" ;;
      --sweep) sweep=true ;;
      --prime) prime=true ;;
      --skip-seed) skip_seed=true ;;
      --label=*) label="${arg#*=}" ;;
      *) log "Unknown option for ${mode}: $arg"; exit 1 ;;
    esac
  done

  local tf
  tf="$(tf_out)"
  local project zone load_name targets
  project="$(echo "$tf" | jq -r '.project_id.value')"
  zone="$(echo "$tf" | jq -r '.zone.value')"
  load_name="$(echo "$tf" | jq -r '.load_name.value')"
  targets="$(echo "$tf" | jq -r '[.app_ips.value[] | "http://\(.):18080"] | join(",")')"
  local app_names=() line
  while IFS= read -r line; do
    [ -n "$line" ] && app_names+=("$line")
  done < <(echo "$tf" | jq -r '.app_names.value[]')

  local stamp
  stamp="$(date -u +%Y%m%d-%H%M%S)"
  local remote_out="/opt/wow-bench/out-${stamp}-${label}"
  local local_out="${RESULTS_ROOT}/${stamp}-${label}"
  mkdir -p "$local_out"

  local extra_flags=""
  if [ "$mode" = "run" ]; then
    extra_flags="--rate=${rate} --warm-up=${warm_up} --measure=${measure}"
  else
    extra_flags="--max-concurrency=${max_concurrency}"
    if [ "$sweep" = true ]; then extra_flags="${extra_flags} --sweep"; fi
  fi

  log "Running ${mode} (${scenario}, accounts=${accounts}, dist=${distribution}) from ${load_name} -> ${targets}..."
  ssh_vm "$project" "$zone" "$load_name" "
    set -euo pipefail
    export JAVA_HOME=/usr/lib/jvm/temurin-25
    export PATH=\"\$JAVA_HOME/bin:\$PATH\"
    LOAD=/opt/wow-bench/load/bin/benchmark-load
    mkdir -p '${remote_out}'
    if [ '${skip_seed}' != 'true' ]; then
      \"\$LOAD\" seed --targets='${targets}' --accounts=${accounts} --concurrency=${seed_concurrency}
      \"\$LOAD\" check --targets='${targets}' --accounts=${accounts}
    fi
    if [ '${prime}' = 'true' ]; then
      \"\$LOAD\" prime --targets='${targets}' --accounts=${accounts} --concurrency=${seed_concurrency} --out='${remote_out}'
      sleep 5
    fi
    \"\$LOAD\" '${mode}' --targets='${targets}' --scenario='${scenario}' --accounts=${accounts} \
      --distribution='${distribution}' ${extra_flags} --out='${remote_out}' --label='${label}' \
      --meta='topology=gcp-vpc-multi-vm;nodes=${#app_names[@]}'
  "

  log "Downloading results to ${local_out}..."
  scp_from_vm "$project" "$zone" "$load_name" "${remote_out}/." "$local_out/"
  for vm in "${app_names[@]}"; do
    scp_from_vm "$project" "$zone" "$vm" "/opt/wow-bench/node.log" "$local_out/${vm}.log" || true
  done
  if [ -f "$local_out/summary.md" ]; then
    cat "$local_out/summary.md"
  fi
  log "Saved cluster results in ${local_out}"
}

cmd_status() {
  (cd "$SCRIPT_DIR" && terraform output)
}

cmd_down() {
  log "Destroying GCP benchmark cluster..."
  (cd "$SCRIPT_DIR" && terraform destroy -auto-approve)
}

cmd="${1:-}"
shift || true
case "$cmd" in
  up) cmd_up "$@" ;;
  run) cmd_exec_load run "$@" ;;
  saturate) cmd_exec_load saturate "$@" ;;
  status) cmd_status ;;
  down) cmd_down ;;
  *)
    log "Usage: $0 <up|run|saturate|status|down> [options]"
    exit 1
    ;;
esac
