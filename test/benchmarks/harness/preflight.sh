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

# The store preflight (bench.sh's `up`, sourced by bench.sh). Before any node starts: each address the nodes are
# given answers as this session's container, as a node resolves it (preflight/<Store>Preflight.java, on the server
# install's own drivers). Docker reports a container healthy while another tool holds its port on the host (kubefwd
# forwarding a cluster's MongoDB on 127.0.0.1:27017), and a node would meet that other server and fail only at its 30 s
# selection timeout. MongoDB: the replica set the healthcheck created (rs0) on the container's host name; PostgreSQL:
# the container's system identifier; Kafka: the cluster id its broker stored (meta.properties: compose.yml's
# CLUSTER_ID as Kafka normalises it, wow-e2e-bench-kafka-0w).
#
# One check a store the session uses, each a source file of its own: Java compiles a source file whole, so one file
# for all three needed every store's driver on the class path, and an install that carries only the drivers of the
# stores it uses (axon-server: PostgreSQL's, no MongoDB or Kafka client) refused every session at compile time.
# Refuses (exit 2) naming what answered, and so an install without the client of a store its session uses: a missing
# MongoDB or Kafka client fails the check's compilation (java exits 1, javac's errors are named), a missing PostgreSQL
# driver is DriverManager's "No suitable driver" (exit 3).
# Uses the caller's opt, uses_bus, log, REPO, HARNESS, MONGO_PORT and JAVA_HOME.
store_preflight() {
  local lib; lib="$(opt install "$REPO/test/benchmarks/server/build/install/benchmark-server")/lib"
  local checks=() line rc
  case "$1" in
    mongo) checks+=("MongoPreflight mongodb://localhost:$MONGO_PORT/?replicaSet=rs0 rs0 $(docker inspect -f '{{.Config.Hostname}}' wow-e2e-bench-mongo)") ;;
    postgres) checks+=("PostgresPreflight jdbc:postgresql://localhost:5432/transfer $(docker exec wow-e2e-bench-postgres psql -U postgres -d transfer -At -c 'select system_identifier from pg_control_system()')") ;;
  esac
  if uses_bus; then
    checks+=("KafkaPreflight localhost:9092 $(docker exec wow-e2e-bench-kafka sed -n 's/^cluster.id=//p' /var/lib/kafka/data/meta.properties)")
  fi
  for line in "${checks[@]}"; do
    # shellcheck disable=SC2086 # each check's words are its arguments
    rc=0; line=$("$JAVA_HOME/bin/java" -cp "$lib/*" "$HARNESS/preflight/${line%% *}.java" ${line#* } 2>&1) || rc=$?
    case $rc in
      0) ;;
      *) log "store preflight refused: $line"; exit 2 ;;
    esac
  done
}
