#!/usr/bin/env bash
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
#
# Ephemeral GCP Multi-VM Production VPC Benchmark Cluster orchestrator (Track B).
# Provisions single-zone COLLOCATED Load / 1..N App / 1..3 Store (Local NVMe RAID-0 or
# Hyperdisk Balanced) / 0..3 KRaft Kafka / Optional Aux (Elasticsearch or ClickHouse) VMs
# inside wow-ci-vpc with a hard GCP max_run_duration (<=4h) auto-delete backstop, and
# installs remote-bench.sh on wow-bench-load for <0.2ms VPC-internal orchestration.
#
# Runs on macOS bash 3.2+.
#
# Usage:
#   cluster-bench.sh up [--nodes=3] [--backend=postgres|mongo] [--server=wow|axon|search|subscriptions]
#                       [--store-nodes=1|2|3] [--bus-nodes=0|1|3] [--no-bus] [--aux=none|es|clickhouse]
#                       [--store-disk=lssd|hyperdisk] [--pool=10|32] [--heap=4g]
#                       [--state-cache-capacity=<N>] [--phase=<name>] [--zone=<zone>]
#                       [--load-machine=c3-highcpu-22] [--app-machine=c3-standard-8]
#                       [--store-machine=c3-standard-8-lssd] [--bus-machine=c3-standard-8-lssd]
#                       [--aux-machine=c3-standard-8-lssd] [--max-run-seconds=10800]
#                       [--pg-preload=pg_stat_statements] [--mongo-rseq=1|0] [--mongo-cache-gb=16]
#                       [--jfr] [--jfr-settings=profile] [--server-dist=<dir>] [--server-args="..."]
#   cluster-bench.sh run --scenario=E1 --accounts=100000 --rate=3000 --warm-up=30 --measure=60 [options]
#   cluster-bench.sh saturate --scenario=E1 --accounts=100000 --max-concurrency=4096 [--sweep] [options]
#   cluster-bench.sh settle [options]
#   cluster-bench.sh inspect [--sql=<file>] [options]
#   cluster-bench.sh idle [--quiet=45] [--window=60] [--profile=20] [options]
#   cluster-bench.sh handover [--node=1] [--stop-after=20] [--down=15] [--signal=TERM|KILL]
#   cluster-bench.sh pause-store [--store=1|all]
#   cluster-bench.sh unpause-store [--store=1|all]
#   cluster-bench.sh env-info [--out=<dir>]
#   cluster-bench.sh status
#   cluster-bench.sh down
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
COMPOSE_FILE="$ROOT/test/benchmarks/harness/compose.yml"
BENCH_SH="$ROOT/test/benchmarks/harness/bench.sh"
MEASURE_SH="$ROOT/test/benchmarks/harness/measure.sh"
RESULTS_ROOT="$ROOT/test/benchmarks/results/e2e/gcp-cluster"
INTRA_KEY_DIR="$SCRIPT_DIR/.terraform"
INTRA_KEY_FILE="$INTRA_KEY_DIR/intra_ed25519"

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

pinned_var_image() {
  local file="$1" var_name="$2"
  sed -n "s/^${var_name}=//p" "$file" | head -n 1
}

install_stamp() {
  local dir="$1"
  local file="$dir/wow-build-stamp"
  if [ ! -f "$file" ]; then
    echo "unstamped"
    return
  fi
  local commit dirty
  commit="$(sed -n 's/^commit=//p' "$file" 2>/dev/null || true)"
  dirty="$(sed -n 's/^dirty=//p' "$file" 2>/dev/null || true)"
  echo "commit=${commit:-unknown} dirty=${dirty:-yes}"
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
  for _ in $(seq 1 120); do
    if ssh_vm "$project" "$zone" "$vm" "test -f /opt/wow-bench/.ready" >/dev/null 2>&1; then
      return 0
    fi
    sleep 3
  done
  log "Timed out waiting for ${vm} to become ready."
  return 1
}

ensure_intra_ssh_key() {
  mkdir -p "$INTRA_KEY_DIR"
  if [ ! -f "$INTRA_KEY_FILE" ] || [ ! -f "${INTRA_KEY_FILE}.pub" ]; then
    rm -f "$INTRA_KEY_FILE" "${INTRA_KEY_FILE}.pub"
    ssh-keygen -t ed25519 -N "" -C "wowbench@gcp-cluster" -f "$INTRA_KEY_FILE" >/dev/null
    chmod 0600 "$INTRA_KEY_FILE"
  fi
}

# Tells what an `up` that did not finish leaves behind: it is billed, and only the machines have a time limit.
report_left_running() {
  local left
  # Without a state file (errored.tfstate: the one that could not be saved) nothing was created, and the list fails.
  [ -f "$SCRIPT_DIR/terraform.tfstate" ] || [ -f "$SCRIPT_DIR/errored.tfstate" ] || return 0
  left="$(cd "$SCRIPT_DIR" && terraform state list | awk '/^google_compute_(instance|disk)\./')" ||
    left="unknown: Terraform could not list its state"
  [ -n "$left" ] || return 0
  log "up did not finish. Still in Terraform's state, and billed for as long as they exist:"
  printf '%s\n' "$left" | sed 's/^/  /' >&2
  log "Remove them now: $0 down"
  log "Else the time limit (--max-run-seconds, 3 h by default) deletes the machines; a data disk can outlive it."
}

shell_quote() {
  printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

cmd_up() {
  local nodes=3 backend="postgres" server="wow"
  local store_nodes=1 bus_nodes="" no_bus=false aux="none"
  local store_disk="lssd" pool=10 heap="4g" state_cache_capacity="" phase="adhoc"
  local server_dist="" server_args="" zone_override=""
  local load_machine="c3-highcpu-22" app_machine="c3-standard-8"
  local store_machine="" bus_machine="c3-standard-8-lssd" aux_machine="c3-standard-8-lssd"
  local max_run_seconds=10800
  local pg_preload="" mongo_rseq="1" mongo_cache_gb="16"
  local jfr=false jfr_settings="profile"

  for arg in "$@"; do
    case "$arg" in
      --nodes=*) nodes="${arg#*=}" ;;
      --backend=*) backend="${arg#*=}" ;;
      --server=*) server="${arg#*=}" ;;
      --store-nodes=*) store_nodes="${arg#*=}" ;;
      --bus-nodes=*) bus_nodes="${arg#*=}" ;;
      --no-bus) no_bus=true ;;
      --aux=*) aux="${arg#*=}" ;;
      --store-disk=*) store_disk="${arg#*=}" ;;
      --pool=*) pool="${arg#*=}" ;;
      --heap=*) heap="${arg#*=}" ;;
      --state-cache-capacity=*) state_cache_capacity="${arg#*=}" ;;
      --phase=*) phase="${arg#*=}" ;;
      --zone=*) zone_override="${arg#*=}" ;;
      --server-dist=*) server_dist="${arg#*=}" ;;
      --server-args=*) server_args="${arg#*=}" ;;
      --load-machine=*) load_machine="${arg#*=}" ;;
      --app-machine=*) app_machine="${arg#*=}" ;;
      --store-machine=*) store_machine="${arg#*=}" ;;
      --bus-machine=*) bus_machine="${arg#*=}" ;;
      --aux-machine=*) aux_machine="${arg#*=}" ;;
      --max-run-seconds=*) max_run_seconds="${arg#*=}" ;;
      --pg-preload=*) pg_preload="${arg#*=}" ;;
      --mongo-rseq=*) mongo_rseq="${arg#*=}" ;;
      --mongo-cache-gb=*) mongo_cache_gb="${arg#*=}" ;;
      --jfr) jfr=true ;;
      --jfr-settings=*) jfr_settings="${arg#*=}" ;;
      *) log "Unknown option for up: $arg"; exit 1 ;;
    esac
  done

  if [ ! -f "$SCRIPT_DIR/terraform.tfvars" ]; then
    log "Missing $SCRIPT_DIR/terraform.tfvars (copy terraform.tfvars.example first)."
    exit 1
  fi

  case "$server" in
    wow | axon | search | subscriptions) ;;
    *) log "Unsupported --server=${server} (use wow|axon|search|subscriptions)"; exit 1 ;;
  esac
  case "$backend" in
    postgres | mongo) ;;
    *) log "Unsupported --backend=${backend} (use postgres|mongo)"; exit 1 ;;
  esac
  case "$store_nodes" in
    1 | 2 | 3) ;;
    *) log "Unsupported --store-nodes=${store_nodes} (use 1|2|3)"; exit 1 ;;
  esac
  if [ "$backend" = "postgres" ] && [ "$store_nodes" = "3" ]; then
    log "PostgreSQL supports --store-nodes=1 (single) or --store-nodes=2 (Primary + Sync Standby)."
    exit 1
  fi
  if [ "$backend" = "mongo" ] && [ "$store_nodes" = "2" ]; then
    log "MongoDB supports --store-nodes=1 (1-member RS) or --store-nodes=3 (3-member RS, no arbiter)."
    exit 1
  fi
  case "$store_disk" in
    lssd | hyperdisk) ;;
    *) log "Unsupported --store-disk=${store_disk} (use lssd|hyperdisk)"; exit 1 ;;
  esac
  case "$aux" in
    none | es | clickhouse) ;;
    *) log "Unsupported --aux=${aux} (use none|es|clickhouse)"; exit 1 ;;
  esac

  if [ -z "$bus_nodes" ]; then
    if [ "$no_bus" = true ] || [ "$server" = "axon" ]; then
      bus_nodes=0
    else
      bus_nodes=1
    fi
  elif [ "$no_bus" = true ]; then
    bus_nodes=0
  fi
  case "$bus_nodes" in
    0 | 1 | 3) ;;
    *) log "Unsupported --bus-nodes=${bus_nodes} (use 0|1|3)"; exit 1 ;;
  esac

  if [ -z "$store_machine" ]; then
    if [ "$store_disk" = "hyperdisk" ]; then
      store_machine="c3-standard-8"
    else
      store_machine="c3-standard-8-lssd"
    fi
  fi

  local enable_bus="true"
  if [ "$bus_nodes" -eq 0 ]; then enable_bus="false"; fi
  local enable_aux="false"
  if [ "$aux" != "none" ]; then enable_aux="true"; fi

  log "Building benchmark distributions locally (server=${server})..."
  if [ -z "$server_dist" ]; then
    case "$server" in
      wow)
        (cd "$ROOT" && ./gradlew :benchmark-server:installDist :benchmark-load:installDist --stacktrace)
        server_dist="$ROOT/test/benchmarks/server/build/install/benchmark-server"
        ;;
      search)
        (cd "$ROOT" && ./gradlew :benchmark-search-server:installDist :benchmark-load:installDist --stacktrace)
        server_dist="$ROOT/test/benchmarks/server/build/install/benchmark-search-server"
        ;;
      subscriptions)
        (cd "$ROOT" && ./gradlew :benchmark-subscriptions-server:installDist :benchmark-load:installDist --stacktrace)
        server_dist="$ROOT/test/benchmarks/server/build/install/benchmark-subscriptions-server"
        ;;
      axon)
        (cd "$ROOT" && ./gradlew -p test/benchmarks/axon-server installDist --stacktrace)
        (cd "$ROOT" && ./gradlew :benchmark-load:installDist --stacktrace)
        server_dist="$ROOT/test/benchmarks/axon-server/build/install/axon-server"
        ;;
    esac
  else
    (cd "$ROOT" && ./gradlew :benchmark-load:installDist --stacktrace)
  fi
  local load_dist="$ROOT/test/benchmarks/load/build/install/benchmark-load"
  local server_stamp load_stamp git_commit git_dirty
  server_stamp="$(install_stamp "$server_dist")"
  load_stamp="$(install_stamp "$load_dist")"
  git_commit="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  if [ -z "$(git -C "$ROOT" status --porcelain 2>/dev/null || true)" ]; then
    git_dirty="no"
  else
    git_dirty="yes"
  fi

  local tmpdir
  tmpdir="$(mktemp -d)"
  # Expand $tmpdir now so the EXIT trap still cleans up after local scope exits under set -u.
  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'" EXIT
  COPYFILE_DISABLE=1 tar -C "$server_dist" -czf "$tmpdir/server.tgz" .
  COPYFILE_DISABLE=1 tar -C "$load_dist" -czf "$tmpdir/load.tgz" .
  local server_sha
  server_sha="$(file_sha256 "$tmpdir/server.tgz")"

  ensure_intra_ssh_key
  local intra_pub_key
  intra_pub_key="$(cat "${INTRA_KEY_FILE}.pub")"

  log "Provisioning single-zone COLLOCATED GCP cluster (phase=${phase}, server=${server}, apps=${nodes}, stores=${store_nodes} [${store_disk}], buses=${bus_nodes}, aux=${aux})..."
  local tf_extra_vars=()
  if [ -n "$zone_override" ]; then
    tf_extra_vars+=("-var=zone=${zone_override}")
  fi
  (cd "$SCRIPT_DIR" && terraform init -input=false >/dev/null)
  # From here on, a step that fails (terraform apply too) can leave something that is billed.
  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'; report_left_running" EXIT
  (
    cd "$SCRIPT_DIR"
    terraform apply -auto-approve \
      -var="bench_phase=${phase}" \
      -var="app_node_count=${nodes}" \
      -var="store_node_count=${store_nodes}" \
      -var="store_disk_mode=${store_disk}" \
      -var="enable_bus=${enable_bus}" \
      -var="bus_node_count=${bus_nodes}" \
      -var="enable_aux=${enable_aux}" \
      -var="load_machine_type=${load_machine}" \
      -var="app_machine_type=${app_machine}" \
      -var="store_machine_type=${store_machine}" \
      -var="bus_machine_type=${bus_machine}" \
      -var="aux_machine_type=${aux_machine}" \
      -var="intra_ssh_public_key=${intra_pub_key}" \
      -var="max_run_seconds=${max_run_seconds}" \
      ${tf_extra_vars[@]+"${tf_extra_vars[@]}"}
  )

  local tf
  tf="$(tf_out)"
  local project zone load_name load_ip aux_name aux_ip
  project="$(echo "$tf" | jq -r '.project_id.value')"
  zone="$(echo "$tf" | jq -r '.zone.value')"
  load_name="$(echo "$tf" | jq -r '.load_name.value')"
  load_ip="$(echo "$tf" | jq -r '.load_ip.value')"
  aux_name="$(echo "$tf" | jq -r '.aux_name.value')"
  aux_ip="$(echo "$tf" | jq -r '.aux_ip.value')"

  local app_names=() app_ips=() store_names=() store_ips=() bus_names=() bus_ips=() line
  while IFS= read -r line; do [ -n "$line" ] && app_names+=("$line"); done < <(echo "$tf" | jq -r '.app_names.value[]')
  while IFS= read -r line; do [ -n "$line" ] && app_ips+=("$line"); done < <(echo "$tf" | jq -r '.app_ips.value[]')
  while IFS= read -r line; do [ -n "$line" ] && store_names+=("$line"); done < <(echo "$tf" | jq -r '.store_names.value[]')
  while IFS= read -r line; do [ -n "$line" ] && store_ips+=("$line"); done < <(echo "$tf" | jq -r '.store_ips.value[]')
  while IFS= read -r line; do [ -n "$line" ] && bus_names+=("$line"); done < <(echo "$tf" | jq -r '.bus_names.value[]')
  while IFS= read -r line; do [ -n "$line" ] && bus_ips+=("$line"); done < <(echo "$tf" | jq -r '.bus_ips.value[]')

  # From here on GCE deletes an attached Hyperdisk volume with its VM, at max_run_duration too. Before, only `down` does.
  if [ "$store_disk" = "hyperdisk" ]; then
    local svm
    for svm in "${store_names[@]}"; do
      gcloud compute instances set-disk-auto-delete "$svm" \
        --project="$project" \
        --zone="$zone" \
        --device-name=store-data \
        --auto-delete \
        --quiet >/dev/null
    done
  fi

  local vm
  for vm in "${store_names[@]}"; do wait_ready "$project" "$zone" "$vm"; done
  for vm in ${bus_names[@]+"${bus_names[@]}"}; do wait_ready "$project" "$zone" "$vm"; done
  if [ -n "$aux_name" ]; then wait_ready "$project" "$zone" "$aux_name"; fi
  wait_ready "$project" "$zone" "$load_name"
  for vm in "${app_names[@]}"; do wait_ready "$project" "$zone" "$vm"; done

  # --- Start Store(s) ---
  if [ "$backend" = "postgres" ]; then
    local pg_image pg_preload_arg=""
    pg_image="$(compose_image postgres)"
    if [ -n "$pg_preload" ]; then
      pg_preload_arg="-c shared_preload_libraries=${pg_preload}"
    fi
    if [ "${#store_names[@]}" -eq 1 ]; then
      log "Starting PostgreSQL 17 on ${store_names[0]} (${store_ips[0]}, ${store_disk})..."
      ssh_vm "$project" "$zone" "${store_names[0]}" "
        set -euo pipefail
        sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
        sudo docker run -d --name wow-bench-store --restart unless-stopped \
          -p 5432:5432 \
          -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=transfer \
          '${pg_image}' \
          postgres -c max_connections=500 -c shared_buffers=8GB -c effective_cache_size=24GB \
          -c track_wal_io_timing=on -c max_wal_size=16GB -c checkpoint_timeout=15min \
          -c wal_compression=lz4 -c synchronous_commit=on -c full_page_writes=on ${pg_preload_arg}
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
    else
      log "Starting PostgreSQL 17 Primary (${store_names[0]} ${store_ips[0]}) + Sync Standby (${store_names[1]} ${store_ips[1]})..."
      ssh_vm "$project" "$zone" "${store_names[0]}" "
        set -euo pipefail
        sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
        sudo rm -rf /mnt/disks/nvme0/data/pg-primary && sudo mkdir -p /mnt/disks/nvme0/data/pg-primary
        sudo docker run -d --name wow-bench-store --restart unless-stopped \
          -p 5432:5432 \
          -v /mnt/disks/nvme0/data/pg-primary:/var/lib/postgresql/data \
          -e POSTGRES_USER=postgres -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=transfer \
          '${pg_image}' \
          postgres -c max_connections=500 -c shared_buffers=8GB -c effective_cache_size=24GB \
          -c track_wal_io_timing=on -c max_wal_size=16GB -c checkpoint_timeout=15min \
          -c wal_compression=lz4 -c synchronous_commit=on -c full_page_writes=on \
          -c wal_level=replica -c max_wal_senders=10 -c max_replication_slots=10 ${pg_preload_arg}
        ready=false
        for _ in \$(seq 1 40); do
          if sudo docker exec wow-bench-store pg_isready -U postgres -d transfer; then
            ready=true
            break
          fi
          sleep 2
        done
        [ \"\$ready\" = 'true' ]
        sudo docker exec wow-bench-store sh -c \"echo 'host replication postgres 10.0.0.0/8 scram-sha-256' >> /var/lib/postgresql/data/pg_hba.conf\"
        sudo docker exec wow-bench-store psql -U postgres -d transfer -c 'SELECT pg_reload_conf();' >/dev/null
        sudo docker exec wow-bench-store psql -U postgres -d transfer -c \"SELECT pg_create_physical_replication_slot('standby1');\" >/dev/null
      "
      ssh_vm "$project" "$zone" "${store_names[1]}" "
        set -euo pipefail
        sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
        sudo rm -rf /mnt/disks/nvme0/data/pg-standby && sudo mkdir -p /mnt/disks/nvme0/data/pg-standby
        sudo docker run --rm \
          -e PGPASSWORD=postgres \
          -v /mnt/disks/nvme0/data/pg-standby:/var/lib/postgresql/data \
          '${pg_image}' \
          pg_basebackup -h '${store_ips[0]}' -p 5432 -U postgres -D /var/lib/postgresql/data -Fp -Xs -R -S standby1
        sudo sh -c \"printf \\\"primary_conninfo = 'host=${store_ips[0]} port=5432 user=postgres password=postgres application_name=standby1'\\\\n\\\" >> /mnt/disks/nvme0/data/pg-standby/postgresql.auto.conf\"
        sudo docker run -d --name wow-bench-store --restart unless-stopped \
          -p 5432:5432 \
          -v /mnt/disks/nvme0/data/pg-standby:/var/lib/postgresql/data \
          '${pg_image}' \
          postgres -c max_connections=500 -c shared_buffers=8GB -c effective_cache_size=24GB -c hot_standby=on
      "
      ssh_vm "$project" "$zone" "${store_names[0]}" "
        set -euo pipefail
        sudo docker exec wow-bench-store psql -U postgres -d transfer -c \"ALTER SYSTEM SET synchronous_standby_names = 'standby1';\" >/dev/null
        sudo docker exec wow-bench-store psql -U postgres -d transfer -c 'SELECT pg_reload_conf();' >/dev/null
        synced=false
        for _ in \$(seq 1 45); do
          state=\$(sudo docker exec wow-bench-store psql -U postgres -d transfer -XqtA -c \"SELECT sync_state FROM pg_stat_replication WHERE application_name = 'standby1'\" || true)
          if [ \"\$state\" = 'sync' ]; then
            synced=true
            break
          fi
          sleep 2
        done
        [ \"\$synced\" = 'true' ]
      "
    fi
  elif [ "$backend" = "mongo" ]; then
    local mongo_image
    mongo_image="$(compose_image mongo)"
    local idx
    for idx in "${!store_names[@]}"; do
      log "Starting MongoDB 8 container on ${store_names[$idx]} (${store_ips[$idx]}, rseq=${mongo_rseq}, cache=${mongo_cache_gb}GB)..."
      ssh_vm "$project" "$zone" "${store_names[$idx]}" "
        set -euo pipefail
        sudo docker rm -f wow-bench-store >/dev/null 2>&1 || true
        sudo docker run -d --name wow-bench-store --restart unless-stopped \
          -p 27017:27017 \
          -e GLIBC_TUNABLES=glibc.pthread.rseq=${mongo_rseq} \
          '${mongo_image}' \
          mongod --replSet rs0 --bind_ip_all --port 27017 --wiredTigerCacheSizeGB ${mongo_cache_gb}
        ready=false
        for _ in \$(seq 1 40); do
          if sudo docker exec wow-bench-store mongosh --quiet --port 27017 --eval 'db.runCommand({ping: 1}).ok' | grep -q 1; then
            ready=true
            break
          fi
          sleep 2
        done
        [ \"\$ready\" = 'true' ]
      "
    done
    local members_js
    if [ "${#store_ips[@]}" -eq 1 ]; then
      members_js="[{_id: 0, host: '${store_ips[0]}:27017'}]"
    else
      members_js="[{_id: 0, host: '${store_ips[0]}:27017', priority: 2}, {_id: 1, host: '${store_ips[1]}:27017', priority: 1}, {_id: 2, host: '${store_ips[2]}:27017', priority: 1}]"
    fi
    local want_members="${#store_ips[@]}"
    log "Initiating MongoDB replica set rs0 (${want_members} member(s)) and awaiting isWritablePrimary..."
    ssh_vm "$project" "$zone" "${store_names[0]}" "
      set -euo pipefail
      sudo docker exec wow-bench-store mongosh --quiet --port 27017 --eval \"
        try { rs.status().ok } catch (e) { rs.initiate({_id: 'rs0', members: ${members_js}}).ok }
      \" >/dev/null
      ready=false
      for _ in \$(seq 1 60); do
        ok=\$(sudo docker exec wow-bench-store mongosh --quiet --port 27017 --eval \"
          const h = db.hello();
          const st = rs.status();
          const healthy = (st.members || []).filter(m => m.stateStr === 'PRIMARY' || m.stateStr === 'SECONDARY').length;
          print(h.isWritablePrimary && healthy >= ${want_members} ? 'READY' : 'WAIT');
        \" 2>/dev/null | tail -n 1 || true)
        if [ \"\$ok\" = 'READY' ]; then
          ready=true
          break
        fi
        sleep 2
      done
      [ \"\$ready\" = 'true' ]
    "
  fi

  # --- Start Kafka Bus(es) ---
  if [ "${#bus_names[@]}" -gt 0 ]; then
    local kafka_image
    kafka_image="$(compose_image kafka)"
    if [ "${#bus_names[@]}" -eq 1 ]; then
      log "Starting 1-broker KRaft Kafka on ${bus_names[0]} (${bus_ips[0]})..."
      ssh_vm "$project" "$zone" "${bus_names[0]}" "
        set -euo pipefail
        sudo docker rm -f wow-bench-bus >/dev/null 2>&1 || true
        sudo docker run -d --name wow-bench-bus --restart unless-stopped \
          -p 9092:9092 \
          -e CLUSTER_ID=wow-gcp-bench-kafka-01 \
          -e KAFKA_NODE_ID=1 \
          -e KAFKA_PROCESS_ROLES=broker,controller \
          -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:29093 \
          -e KAFKA_LISTENERS=PLAINTEXT://0.0.0.0:9092,CONTROLLER://localhost:29093 \
          -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://${bus_ips[0]}:9092 \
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
    else
      local voters="1@${bus_ips[0]}:29093,2@${bus_ips[1]}:29093,3@${bus_ips[2]}:29093"
      local idx
      for idx in "${!bus_names[@]}"; do
        local bnode=$((idx + 1))
        local bip="${bus_ips[$idx]}"
        log "Starting KRaft Kafka broker ${bnode}/3 on ${bus_names[$idx]} (${bip}, RF=3, min.ISR=2)..."
        ssh_vm "$project" "$zone" "${bus_names[$idx]}" "
          set -euo pipefail
          sudo docker rm -f wow-bench-bus >/dev/null 2>&1 || true
          sudo docker run -d --name wow-bench-bus --restart unless-stopped \
            -p 9092:9092 -p 29093:29093 \
            -e CLUSTER_ID=wow-gcp-bench-kafka-03 \
            -e KAFKA_NODE_ID=${bnode} \
            -e KAFKA_PROCESS_ROLES=broker,controller \
            -e KAFKA_CONTROLLER_QUORUM_VOTERS='${voters}' \
            -e KAFKA_LISTENERS=PLAINTEXT://0.0.0.0:9092,CONTROLLER://0.0.0.0:29093 \
            -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://${bip}:9092 \
            -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT \
            -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
            -e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT \
            -e KAFKA_DEFAULT_REPLICATION_FACTOR=3 \
            -e KAFKA_MIN_INSYNC_REPLICAS=2 \
            -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=3 \
            -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=3 \
            -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=2 \
            -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
            -e KAFKA_NUM_PARTITIONS=24 \
            -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=true \
            -e KAFKA_LOG_RETENTION_HOURS=1 \
            -e KAFKA_HEAP_OPTS='-Xms4g -Xmx4g' \
            '${kafka_image}'
        "
      done
      log "Waiting for 3-broker KRaft Kafka cluster quorum..."
      ssh_vm "$project" "$zone" "${bus_names[0]}" "
        set -euo pipefail
        ready=false
        for _ in \$(seq 1 50); do
          brokers=\$(sudo docker exec wow-bench-bus kafka-broker-api-versions --bootstrap-server '${bus_ips[0]}:9092,${bus_ips[1]}:9092,${bus_ips[2]}:9092' 2>/dev/null | grep -c 'id:' || true)
          if [ \"\${brokers:-0}\" -ge 3 ]; then
            ready=true
            break
          fi
          sleep 3
        done
        [ \"\$ready\" = 'true' ]
      "
    fi
  fi

  # --- Start Aux VM (Elasticsearch 9.2.6 or ClickHouse 25.3) ---
  if [ "$aux" = "es" ] && [ -n "$aux_name" ]; then
    local es_image
    es_image="$(pinned_var_image "$MEASURE_SH" ELASTICSEARCH_IMAGE)"
    log "Starting Elasticsearch (${es_image}) on ${aux_name} (${aux_ip})..."
    ssh_vm "$project" "$zone" "$aux_name" "
      set -euo pipefail
      sudo docker rm -f wow-bench-aux >/dev/null 2>&1 || true
      sudo docker run -d --name wow-bench-aux --restart unless-stopped \
        -p 9200:9200 \
        -e discovery.type=single-node \
        -e xpack.security.enabled=false \
        -e ES_JAVA_OPTS='-Xms12g -Xmx12g' \
        '${es_image}'
      ready=false
      for _ in \$(seq 1 60); do
        if curl -sf 'http://127.0.0.1:9200/_cluster/health?wait_for_status=yellow&timeout=1s' >/dev/null 2>&1; then
          ready=true
          break
        fi
        sleep 2
      done
      [ \"\$ready\" = 'true' ]
    "
  elif [ "$aux" = "clickhouse" ] && [ -n "$aux_name" ]; then
    local ch_image
    ch_image="$(pinned_var_image "$BENCH_SH" CLICKHOUSE_IMAGE)"
    log "Starting ClickHouse (${ch_image}) on ${aux_name} (${aux_ip})..."
    ssh_vm "$project" "$zone" "$aux_name" "
      set -euo pipefail
      sudo docker rm -f wow-bench-aux >/dev/null 2>&1 || true
      sudo docker run -d --name wow-bench-aux --restart unless-stopped \
        -p 8123:8123 \
        --ulimit nofile=262144:262144 \
        -e CLICKHOUSE_USER=bench \
        -e CLICKHOUSE_PASSWORD=bench \
        '${ch_image}'
      ready=false
      for _ in \$(seq 1 60); do
        if curl -sf -u bench:bench 'http://127.0.0.1:8123/' --data-binary 'SELECT 1' >/dev/null 2>&1; then
          ready=true
          break
        fi
        sleep 1
      done
      [ \"\$ready\" = 'true' ]
    "
  fi

  # --- Start App Server(s) with JMX RMI (19999) + /opt/wow-bench/start-node.sh ---
  local store_args=""
  if [ "$backend" = "postgres" ]; then
    store_args="--spring.profiles.active=postgres --spring.datasource.url=jdbc:postgresql://${store_ips[0]}:5432/transfer --spring.datasource.username=postgres --spring.datasource.password=postgres --spring.datasource.hikari.maximum-pool-size=${pool}"
  else
    local mongo_hosts="" ip
    for ip in "${store_ips[@]}"; do
      mongo_hosts="${mongo_hosts:+${mongo_hosts},}${ip}:27017"
    done
    store_args="--spring.profiles.active=mongo --spring.mongodb.uri=mongodb://${mongo_hosts}/?replicaSet=rs0"
  fi

  local bus_args="--wow.transport=none"
  if [ "${#bus_ips[@]}" -eq 1 ]; then
    bus_args="--wow.kafka.bootstrap-servers=${bus_ips[0]}:9092"
  elif [ "${#bus_ips[@]}" -gt 1 ]; then
    local kafka_hosts="" ip
    for ip in "${bus_ips[@]}"; do
      kafka_hosts="${kafka_hosts:+${kafka_hosts},}${ip}:9092"
    done
    bus_args="--wow.kafka.bootstrap-servers=${kafka_hosts} --wow.kafka.topics.replication-factor=3 --wow.kafka.topics.min-insync-replicas=2 --wow.kafka.topics.allow-single-replica=false"
  fi

  local aux_args=""
  if [ "$aux" = "es" ] && [ -n "$aux_ip" ]; then
    aux_args="--spring.elasticsearch.uris=http://${aux_ip}:9200"
  elif [ "$aux" = "clickhouse" ] && [ -n "$aux_ip" ]; then
    aux_args="--wow.clickhouse.endpoint=http://${aux_ip}:8123 --wow.clickhouse.username=bench --wow.clickhouse.password=bench"
  fi

  local wow_extra_args=""
  if [ "$server" != "axon" ]; then
    wow_extra_args="--bench.signals.enabled=true"
    if [ -n "$state_cache_capacity" ]; then
      wow_extra_args="${wow_extra_args} --wow.state-cache.capacity=${state_cache_capacity}"
    fi
  fi

  local jfr_jvm_flag=""
  if [ "$jfr" = true ]; then
    jfr_jvm_flag="-XX:StartFlightRecording=filename=/opt/wow-bench/node.jfr,settings=${jfr_settings}"
  fi

  local startup_entries=() idx
  for idx in "${!app_names[@]}"; do
    local avm="${app_names[$idx]}"
    local aip="${app_ips[$idx]}"
    local node_num=$((idx + 1))
    local node_id="node-${node_num}"
    log "Uploading and starting ${node_id} (${server}) on ${avm} (${aip}, JMX :19999)..."
    local remote_sha
    remote_sha="$(ssh_vm "$project" "$zone" "$avm" "sha256sum /opt/wow-bench/server.tgz 2>/dev/null | awk '{print \$1}'" || true)"
    if [ "$remote_sha" != "$server_sha" ]; then
      scp_to_vm "$project" "$zone" "$tmpdir/server.tgz" "$avm" "/opt/wow-bench/server.tgz"
    else
      log "${avm}: server.tgz already up to date (${server_sha:0:12})"
    fi

    cat >"$tmpdir/start-node-${node_num}.sh" <<EOF
#!/usr/bin/env bash
set -euo pipefail
if [ -f /opt/wow-bench/node.pid ]; then
  old_pid=\$(cat /opt/wow-bench/node.pid || true)
  if [ -n "\$old_pid" ]; then
    kill "\$old_pid" >/dev/null 2>&1 || true
    for _ in \$(seq 1 50); do kill -0 "\$old_pid" 2>/dev/null || break; sleep 0.1; done
    kill -9 "\$old_pid" >/dev/null 2>&1 || true
  fi
  rm -f /opt/wow-bench/node.pid
fi
launcher=\$(find /opt/wow-bench/server/bin -maxdepth 1 -type f ! -name '*.bat' | head -n 1)
export JAVA_HOME=/usr/lib/jvm/temurin-25
export PATH="\$JAVA_HOME/bin:\$PATH"
export JAVA_OPTS="-Xms${heap} -Xmx${heap} -XX:+UseG1GC -Dcom.sun.management.jmxremote -Dcom.sun.management.jmxremote.port=19999 -Dcom.sun.management.jmxremote.rmi.port=19999 -Dcom.sun.management.jmxremote.local.only=false -Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false -Djava.rmi.server.hostname=${aip} ${jfr_jvm_flag}"
start_ms=\$(date +%s%3N)
nohup "\$launcher" \\
  --server.port=18080 \\
  --wow.node.id=${node_id} \\
  --wow.internal.host=${aip} \\
  --wow.internal.port=19090 \\
  ${store_args} ${bus_args} ${aux_args} ${wow_extra_args} ${server_args} \\
  >/opt/wow-bench/node.log 2>&1 </dev/null &
pid=\$!
echo "\$pid" > /opt/wow-bench/node.pid
ready=false
for _ in \$(seq 1 600); do
  if ! kill -0 "\$pid" 2>/dev/null; then
    echo "Node ${node_id} exited early:" >&2
    tail -40 /opt/wow-bench/node.log >&2
    exit 1
  fi
  if [ "\$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/wow/manifest)" != '000' ]; then
    ready=true
    break
  fi
  sleep 0.2
done
if [ "\$ready" != 'true' ]; then
  echo "Node ${node_id} did not become ready:" >&2
  tail -40 /opt/wow-bench/node.log >&2
  exit 1
fi
ready_ms=\$(( \$(date +%s%3N) - start_ms ))
rss_kb=\$(ps -o rss= -p "\$pid" | tr -d ' ')
printf '{"node":%s,"readyMs":%s,"rssKb":%s}\n' "${node_num}" "\$ready_ms" "\${rss_kb:-0}"
EOF
    scp_to_vm "$project" "$zone" "$tmpdir/start-node-${node_num}.sh" "$avm" "/opt/wow-bench/start-node.sh"
    local startup_line
    startup_line="$(ssh_vm "$project" "$zone" "$avm" "
      set -euo pipefail
      chmod 0755 /opt/wow-bench/start-node.sh
      rm -rf /opt/wow-bench/server && mkdir -p /opt/wow-bench/server
      tar --warning=no-unknown-keyword -xzf /opt/wow-bench/server.tgz -C /opt/wow-bench/server
      bash /opt/wow-bench/start-node.sh
    " | tail -n 1)"
    startup_entries+=("$startup_line")
    log "${node_id} ready on ${aip}:18080 (JMX ${aip}:19999): ${startup_line}"
  done

  # --- Generate startup.json & topology.json and upload everything to wow-bench-load ---
  local joined_startup
  joined_startup="$(IFS=,; echo "${startup_entries[*]}")"
  printf '{"nodes":[%s]}\n' "$joined_startup" >"$tmpdir/startup.json"

  jq -n \
    --arg clusterName "wow-bench" \
    --arg project "$project" \
    --arg zone "$zone" \
    --arg phase "$phase" \
    --arg server "$server" \
    --arg backend "$backend" \
    --arg storeDiskMode "$store_disk" \
    --arg heap "$heap" \
    --arg pool "$pool" \
    --arg stateCacheCapacity "$state_cache_capacity" \
    --arg commit "$git_commit" \
    --arg dirty "$git_dirty" \
    --arg serverStamp "$server_stamp" \
    --arg loadStamp "$load_stamp" \
    --arg loadName "$load_name" \
    --arg loadIp "$load_ip" \
    --arg loadMachine "$load_machine" \
    --arg appMachine "$app_machine" \
    --arg storeMachine "$store_machine" \
    --arg busMachine "$bus_machine" \
    --arg auxKind "$aux" \
    --arg auxName "$aux_name" \
    --arg auxIp "$aux_ip" \
    --arg auxMachine "$aux_machine" \
    --argjson tf "$tf" '
    {
      clusterName: $clusterName,
      project: $project,
      zone: $zone,
      phase: $phase,
      server: $server,
      backend: $backend,
      storeDiskMode: $storeDiskMode,
      heap: $heap,
      pool: $pool,
      stateCacheCapacity: $stateCacheCapacity,
      commit: $commit,
      dirty: $dirty,
      serverStamp: $serverStamp,
      loadStamp: $loadStamp,
      sshUser: "wowbench",
      sshKey: "/home/wowbench/.ssh/id_ed25519",
      jmxPort: 19999,
      publicPort: 18080,
      internalPort: 19090,
      load: { name: $loadName, ip: $loadIp, machineType: $loadMachine },
      apps: [range(0; ($tf.app_ips.value | length)) as $i | {
        id: ("node-" + (($i + 1) | tostring)),
        name: $tf.app_names.value[$i],
        ip: $tf.app_ips.value[$i],
        machineType: $appMachine
      }],
      stores: [range(0; ($tf.store_ips.value | length)) as $i | {
        id: ("store-" + (($i + 1) | tostring)),
        name: $tf.store_names.value[$i],
        ip: $tf.store_ips.value[$i],
        machineType: $storeMachine,
        container: "wow-bench-store"
      }],
      buses: [range(0; ($tf.bus_ips.value | length)) as $i | {
        id: ("bus-" + (($i + 1) | tostring)),
        name: $tf.bus_names.value[$i],
        ip: $tf.bus_ips.value[$i],
        machineType: $busMachine,
        container: "wow-bench-bus"
      }],
      aux: {
        kind: $auxKind,
        name: $auxName,
        ip: $auxIp,
        machineType: $auxMachine,
        container: (if $auxKind == "none" then "" else "wow-bench-aux" end)
      }
    }
  ' >"$tmpdir/topology.json"

  log "Uploading benchmark-load, remote-bench.sh, topology.json, and intra-VPC key to ${load_name}..."
  scp_to_vm "$project" "$zone" "$tmpdir/load.tgz" "$load_name" "/opt/wow-bench/load.tgz"
  scp_to_vm "$project" "$zone" "$SCRIPT_DIR/remote-bench.sh" "$load_name" "/opt/wow-bench/remote-bench.sh"
  scp_to_vm "$project" "$zone" "$tmpdir/topology.json" "$load_name" "/opt/wow-bench/topology.json"
  scp_to_vm "$project" "$zone" "$tmpdir/startup.json" "$load_name" "/opt/wow-bench/startup.json"
  scp_to_vm "$project" "$zone" "$INTRA_KEY_FILE" "$load_name" "/opt/wow-bench/.intra_ed25519"
  ssh_vm "$project" "$zone" "$load_name" "
    set -euo pipefail
    rm -rf /opt/wow-bench/load && mkdir -p /opt/wow-bench/load
    tar --warning=no-unknown-keyword -xzf /opt/wow-bench/load.tgz -C /opt/wow-bench/load
    chmod 0755 /opt/wow-bench/remote-bench.sh
    sudo install -d -m 0700 -o wowbench -g wowbench /home/wowbench/.ssh
    sudo mv /opt/wow-bench/.intra_ed25519 /home/wowbench/.ssh/id_ed25519
    sudo chown wowbench:wowbench /home/wowbench/.ssh/id_ed25519
    sudo chmod 0600 /home/wowbench/.ssh/id_ed25519
    sudo -u wowbench -H ssh -i /home/wowbench/.ssh/id_ed25519 -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null 'wowbench@${app_ips[0]}' true
  "

  # shellcheck disable=SC2064
  trap "rm -rf '${tmpdir}'" EXIT
  log "Cluster UP! Targets: $(printf 'http://%s:18080,' "${app_ips[@]}" | sed 's/,$//')"
}

cmd_remote_delegate() {
  local subcmd="$1"
  shift
  local tf
  tf="$(tf_out)"
  local project zone load_name
  project="$(echo "$tf" | jq -r '.project_id.value')"
  zone="$(echo "$tf" | jq -r '.zone.value')"
  load_name="$(echo "$tf" | jq -r '.load_name.value')"

  local label="$subcmd" out_override="" sql_local=""
  local forward_args=() arg
  for arg in "$@"; do
    case "$arg" in
      --label=*) label="${arg#*=}"; forward_args+=("$arg") ;;
      --out=*) out_override="${arg#*=}" ;;
      --sql=*) sql_local="${arg#*=}" ;;
      *) forward_args+=("$arg") ;;
    esac
  done

  local stamp
  stamp="$(date -u +%Y%m%d-%H%M%S)"
  local remote_out="/opt/wow-bench/out-${stamp}-${label}"
  local local_out="${out_override:-${RESULTS_ROOT}/${stamp}-${label}}"

  if [ -n "$sql_local" ]; then
    if [ ! -f "$sql_local" ]; then
      log "SQL file not found: $sql_local"
      exit 1
    fi
    scp_to_vm "$project" "$zone" "$sql_local" "$load_name" "/opt/wow-bench/inspect.sql"
    forward_args+=("--sql=/opt/wow-bench/inspect.sql")
  fi

  local needs_out=true
  case "$subcmd" in
    pause-store | unpause-store) needs_out=false ;;
  esac
  if [ "$needs_out" = true ]; then
    forward_args+=("--out=${remote_out}")
  fi

  local quoted_args=""
  for arg in ${forward_args[@]+"${forward_args[@]}"}; do
    quoted_args="${quoted_args} $(shell_quote "$arg")"
  done

  log "Executing remote-bench.sh ${subcmd} on ${load_name}..."
  ssh_vm "$project" "$zone" "$load_name" \
    "set -euo pipefail; sudo -u wowbench -H /opt/wow-bench/remote-bench.sh ${subcmd}${quoted_args}"

  if [ "$needs_out" = true ]; then
    mkdir -p "$local_out"
    log "Downloading results to ${local_out}..."
    scp_from_vm "$project" "$zone" "$load_name" "${remote_out}/." "$local_out/"
    if [ -f "$local_out/summary.md" ]; then
      cat "$local_out/summary.md"
    fi
    log "Saved cluster results in ${local_out}"
  fi
}

cmd_status() {
  (cd "$SCRIPT_DIR" && terraform output)
}

cmd_down() {
  log "Destroying GCP benchmark cluster..."
  (cd "$SCRIPT_DIR" && terraform destroy -auto-approve)
  rm -f "$INTRA_KEY_FILE" "${INTRA_KEY_FILE}.pub"
}

cmd="${1:-}"
shift || true
case "$cmd" in
  up) cmd_up "$@" ;;
  run | saturate | settle | inspect | idle | handover | pause-store | unpause-store | env-info)
    cmd_remote_delegate "$cmd" "$@"
    ;;
  status) cmd_status ;;
  down) cmd_down ;;
  *)
    log "Usage: $0 <up|run|saturate|settle|inspect|idle|handover|pause-store|unpause-store|env-info|status|down> [options]"
    exit 1
    ;;
esac
