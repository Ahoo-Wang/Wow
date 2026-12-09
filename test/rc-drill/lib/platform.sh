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
# drill.sh's cluster and platform (step 1), sourced by drill.sh: its settings and helpers are in scope.

cluster() {
  if kind get clusters | grep -qx "$cluster"; then
    log "cluster $cluster exists"
  else
    # kind passes the shell's proxy variables into its nodes, where a proxy on the host's loopback is the node's own
    # loopback and refuses every image pull. Such a proxy is left out of the cluster: the nodes reach the registries
    # directly. A proxy at another address is kept.
    local unset=() var
    for var in HTTP_PROXY HTTPS_PROXY ALL_PROXY http_proxy https_proxy all_proxy; do
      case "${!var:-}" in
        *://127.* | *://localhost* | *://\[::1\]*)
          log "kind: leaving out $var=${!var}, the host's loopback, which the nodes cannot reach"
          unset+=(-u "$var")
          ;;
      esac
    done
    env ${unset[@]+"${unset[@]}"} kind create cluster --config "$here/kind.yaml" --wait 0s
  fi
  curl -fsSLo "$evidence/calico.yaml" "https://raw.githubusercontent.com/projectcalico/calico/$CALICO_VERSION/manifests/calico.yaml"
  echo "$CALICO_SHA256  $evidence/calico.yaml" | shasum -a 256 -c -
  "$kubectl" --context "kind-$cluster" apply -f "$evidence/calico.yaml" >/dev/null
  "$kubectl" --context "kind-$cluster" -n kube-system rollout status daemonset/calico-node --timeout=600s
  "$kubectl" --context "kind-$cluster" wait --for=condition=Ready nodes --all --timeout=600s
  # The cluster's DNS in every zone: kind's CoreDNS spreads its two replicas only as a preference, and losing the worker
  # that held both (step 5's node loss) left every service unable to resolve another for as long as the zone was down.
  "$kubectl" --context "kind-$cluster" -n kube-system patch deployment coredns --type merge -p '{"spec":{"replicas":3,
    "template":{"spec":{"topologySpreadConstraints":[{"maxSkew":1,"topologyKey":"topology.kubernetes.io/zone",
    "whenUnsatisfiable":"DoNotSchedule","labelSelector":{"matchLabels":{"k8s-app":"kube-dns"}},
    "matchLabelKeys":["pod-template-hash"]}]}}}}' >/dev/null
  "$kubectl" --context "kind-$cluster" -n kube-system rollout status deployment/coredns --timeout=300s
  "$kubectl" --context "kind-$cluster" create namespace "$namespace" --dry-run=client -o yaml |
    "$kubectl" --context "kind-$cluster" apply -f -
  # The cluster test runs kubectl in the context's namespace.
  "$kubectl" config set-context "kind-$cluster" --namespace "$namespace" >/dev/null
  "$kubectl" --context "kind-$cluster" get nodes -L topology.kubernetes.io/zone
}

# Without a trailing newline: a secret takes the file whole, and a password ending in one breaks the consumers that
# put it in a URI or an Authorization header (mongodb-init, Elasticsearch's probe) while others strip it.
random() { openssl rand -hex "${1:-24}" | tr -d '\n'; }

# The run's secrets (README.md, "Secrets"): random values, a CA of the run's own, created in the namespace and kept
# in the evidence folder only.
secrets() {
  local dir="$evidence/secrets" name user service password uri hosts
  mkdir -p "$dir"
  chmod 700 "$dir"
  [ -f "$dir/ca.key" ] || {
    openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=wow-rc-drill CA" \
      -keyout "$dir/ca.key" -out "$dir/ca.crt" 2>/dev/null
    certificate elasticsearch "DNS:elasticsearch,DNS:*.elasticsearch-headless,DNS:elasticsearch-headless"
    certificate ingress "DNS:localhost,IP:127.0.0.1"
    random 512 >"$dir/mongodb.keyfile"
    for name in ROOT ESHOP_CATALOG ESHOP_BASKET ESHOP_ORDERING ESHOP_INVENTORY ESHOP_PAYMENT OPS VIEW_STORE \
      ANALYTICS_CATALOG DRILL_READER ELASTIC ES_CATALOG CLICKHOUSE JWT; do
      random >"$dir/$name"
    done
  }
  k create secret generic mongodb-auth --from-file=keyfile="$dir/mongodb.keyfile" --from-literal=username=root \
    --from-file=password="$dir/ROOT" --dry-run=client -o yaml | k apply -f - >/dev/null
  local users=()
  for name in ESHOP_CATALOG ESHOP_BASKET ESHOP_ORDERING ESHOP_INVENTORY ESHOP_PAYMENT OPS VIEW_STORE ANALYTICS_CATALOG \
    DRILL_READER; do
    users+=("--from-file=$name=$dir/$name")
  done
  k create secret generic mongodb-users "${users[@]}" --dry-run=client -o yaml | k apply -f - >/dev/null
  hosts=mongodb-0.mongodb:27017,mongodb-1.mongodb:27017,mongodb-2.mongodb:27017
  for service in eshop-catalog eshop-basket eshop-ordering eshop-inventory eshop-payment ops view-store \
    analytics-catalog; do
    user=$(tr '[:lower:]-' '[:upper:]_' <<<"$service")
    password=$(cat "$dir/$user")
    # No database in the path: the host would take it as wow.mongo.database (README.md, "Secrets").
    uri="mongodb://$service:$password@$hosts/?replicaSet=rs0&w=majority&authSource=admin"
    local extra=()
    case "$service" in
      eshop-catalog) extra+=("--from-file=SPRING_ELASTICSEARCH_PASSWORD=$dir/ES_CATALOG") ;;
      eshop-ordering | analytics-catalog) extra+=("--from-file=WOW_CLICKHOUSE_PASSWORD=$dir/CLICKHOUSE") ;;
    esac
    k create secret generic "$service-service-mongo" --from-literal=SPRING_MONGODB_URI="$uri" ${extra[@]+"${extra[@]}"} \
      --dry-run=client -o yaml | k apply -f - >/dev/null
  done
  k create secret generic elasticsearch-certs --from-file=ca.crt="$dir/ca.crt" \
    --from-file=tls.crt="$dir/elasticsearch.crt" --from-file=tls.key="$dir/elasticsearch.key" --dry-run=client -o yaml |
    k apply -f - >/dev/null
  k create secret generic elasticsearch-credentials --from-file=password="$dir/ELASTIC" \
    --from-file=eshop-catalog="$dir/ES_CATALOG" --dry-run=client -o yaml | k apply -f - >/dev/null
  k create secret generic clickhouse-credentials --from-file=password="$dir/CLICKHOUSE" --dry-run=client -o yaml |
    k apply -f - >/dev/null
  k create secret generic cosec-jwt --from-file=COSEC_JWT_SECRET="$dir/JWT" --dry-run=client -o yaml |
    k apply -f - >/dev/null
  k create secret tls drill-ingress-tls --cert="$dir/ingress.crt" --key="$dir/ingress.key" --dry-run=client -o yaml |
    k apply -f - >/dev/null
  log "secrets created; kept in $dir"
}

# A certificate signed by the run's CA, for the subject alternative names given.
certificate() {
  local name=$1 names=$2 dir="$evidence/secrets"
  openssl req -newkey rsa:2048 -nodes -subj "/CN=$name" -keyout "$dir/$name.key" -out "$dir/$name.csr" 2>/dev/null
  openssl x509 -req -in "$dir/$name.csr" -CA "$dir/ca.crt" -CAkey "$dir/ca.key" -CAcreateserial -days 30 \
    -extfile <(printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth,clientAuth\n' "$names") -out "$dir/$name.crt" \
    2>/dev/null
}

platform() {
  local version=$1 src topics
  src=$(checkout "$version")
  k apply -k "$here/platform"
  for set in mongodb kafka elasticsearch clickhouse redis prometheus; do
    k rollout status "statefulset/$set" --timeout=900s
  done
  k wait --for=condition=complete job/mongodb-init --timeout=600s
  k logs job/mongodb-init | tail -12
  k delete job kafka-topics elasticsearch-users --ignore-not-found >/dev/null
  # The topics as the installed version's own drill created them: a version before #6862 made its state topics with
  # fewer partitions than the log's, which the quiesce upgrade's step 3 gives them (release.sh, topics).
  topics="$src/test/rc-drill/platform/kafka/kafka-topics.yaml"
  [ -f "$topics" ] || topics="$here/platform/kafka/kafka-topics.yaml"
  log "the topics of ${topics#"$root"/}"
  k apply -f "$topics" -f "$here/platform/elasticsearch/elasticsearch-users.yaml"
  k wait --for=condition=complete job/kafka-topics job/elasticsearch-users --timeout=600s
  k logs job/kafka-topics | grep -E 'Topic: wow\.' | grep -v 'Partition:' || true
  # The telemetry: the operator, then the Instrumentation its CRDs define.
  helm repo add open-telemetry https://open-telemetry.github.io/opentelemetry-helm-charts >/dev/null 2>&1 || true
  helm repo add traefik https://traefik.github.io/charts >/dev/null 2>&1 || true
  helm repo update open-telemetry traefik >/dev/null
  helm --kube-context "kind-$cluster" upgrade --install opentelemetry-operator open-telemetry/opentelemetry-operator \
    --version "$OTEL_OPERATOR_CHART_VERSION" -n opentelemetry --create-namespace \
    -f "$here/platform/observability/otel-operator-values.yaml" --wait --timeout 10m
  # The operator's admission webhook validates the Instrumentation. helm's --wait returns once the operator's pod is
  # ready, which can be before its webhook answers: the apply then fails with "connection refused" (the rc.2 preflight
  # met it). It is applied again until the webhook takes it, three minutes at most.
  local attempt
  for attempt in $(seq 1 36); do
    k apply -f "$here/platform/observability/instrumentation.yaml" && break
    [ "$attempt" -lt 36 ] || fail "the OpenTelemetry Operator's webhook did not take the Instrumentation in 3 minutes"
    log "the OpenTelemetry Operator's webhook does not answer yet ($attempt): applying the Instrumentation again in 5 s"
    sleep 5
  done
  k rollout status deployment/otel-collector --timeout=300s
  k rollout status deployment/kube-state-metrics --timeout=300s
  # The gateway does not start without its Redis, and refuses traffic until its documents are there.
  documents "$version"
  gateway "$version"
  helm --kube-context "kind-$cluster" upgrade --install traefik traefik/traefik --version "$TRAEFIK_CHART_VERSION" \
    -n traefik --create-namespace -f "$here/platform/ingress/traefik-values.yaml" --wait --timeout 10m
  k apply -f "$here/platform/ingress/ingress.yaml"
  sed "s/DRILL_VERSION/$(label "$version")/" "$here/platform/probes.yaml" | k apply -f -
  k get pods -o wide
}

# The gateway at a version: the CoSec gateway's image and prewarm-tenants list the version's own GA end-to-end run
# deploys (.github/ga-e2e/gateway/gateway.yaml of its source, pinned by digest there), in the drill's shape
# (gateway.yaml), two replicas, rolled out. CoSec names the order: the services in gateway mode first, then the gateway.
gateway() {
  local version=$1 src image prewarm prewarm_sha
  src=$(checkout "$version")
  image=$(sed -n 's|^ *image: *\(ghcr.io/ahoo-wang/cosec-gateway:[^ ]*\).*|\1|p' "$src/.github/ga-e2e/gateway/gateway.yaml")
  [ -n "$image" ] || fail "no CoSec gateway image in $version's .github/ga-e2e/gateway/gateway.yaml"
  prewarm=$(sed -n 's|^ *prewarm-tenants: *\([^#]*[^ #]\).*|\1|p' "$src/.github/ga-e2e/gateway/gateway.yaml" | head -1)
  [ -n "$prewarm" ] || fail "no prewarm-tenants in $version's .github/ga-e2e/gateway/gateway.yaml"
  prewarm_sha=$(printf '%s' "$prewarm" | shasum -a 256 | cut -d' ' -f1)
  log "gateway $version: $image (prewarm-tenants: $prewarm)"
  sed -e "s|DRILL_GATEWAY_IMAGE|$image|" \
    -e "s|prewarm-tenants: .*|prewarm-tenants: $prewarm|" \
    -e "s|DRILL_GATEWAY_PREWARM_SHA|$prewarm_sha|" \
    "$here/platform/gateway/gateway.yaml" | k apply -f -
  # Its two replicas, whatever scaled it before (the quiesce upgrade scales it to none).
  k scale deployment/cosec-gateway --replicas=2
  k rollout status deployment/cosec-gateway --timeout=600s
}

# A gateway document path under .github/ga-e2e/gateway/documents (platform.json, apps/<encoded>.json,
# tenants/<encoded>.json) mapped to cosec-migrate's --document key (platform, app:<id>, tenant:<id>).
document_key() {
  local rel=$1 base decoded
  case "$rel" in
    platform.json) echo "platform" ;;
    apps/*.json)
      base=${rel#apps/}
      base=${base%.json}
      decoded=$(printf '%b' "${base//%/\\x}")
      echo "app:$decoded"
      ;;
    tenants/*.json)
      base=${rel#tenants/}
      base=${base%.json}
      decoded=$(printf '%b' "${base//%/\\x}")
      echo "tenant:$decoded"
      ;;
    *) fail "unexpected gateway document path: $rel" || return 1 ;;
  esac
}

# The gateway's documents (.github/ga-e2e/gateway/documents of the version's source) published into its Redis by
# `cosec-migrate publish` of the CoSec the version names, through a port-forward, as the GA end-to-end run publishes
# them (.github/ga-e2e/cluster.sh documents).
documents() {
  local version=$1 src dir forward file sums='{}' status=0
  src=$(checkout "$version")
  dir=$(mktemp -d)
  cp -R "$src/.github/ga-e2e/gateway/documents/." "$dir/"
  while IFS= read -r file; do
    sums=$(jq --arg file "$file" --arg sha "$(shasum -a 256 "$dir/$file" | cut -d' ' -f1)" '. + {($file): $sha}' <<<"$sums")
  done < <(cd "$dir" && find . -type f -name '*.json' | sed 's|^\./||' | sort)
  jq -n --argjson sums "$sums" '{accepted: true, outputSha256: $sums}' >"$dir/report.json"
  "$kubectl" --context "kind-$cluster" -n "$namespace" port-forward service/redis 16379:6379 >/dev/null 2>&1 &
  forward=$!
  for _ in $(seq 1 30); do
    if (exec 3<>/dev/tcp/127.0.0.1/16379) 2>/dev/null; then break; fi
    sleep 1
  done
  "$src/gradlew" -p "$src" --quiet :eshop-e2e:cosecMigrate \
    --args="publish --to-redis redis://127.0.0.1:16379 --in $dir" || status=$?
  kill "$forward" 2>/dev/null || true
  rm -rf "$dir"
  return "$status"
}

# Publishes any gateway documents added or changed between [from] and [to] into the existing Redis (#7824): each
# document in publish order (platform, apps, tenants). A document already in Redis is written as a new revision via
# `cosec-migrate restore --file ... --confirm <head>`; one not yet in Redis is published as revision 1 via
# `cosec-migrate publish --file ... --document ...`. No-op when the two versions' documents are identical.
documents_upgrade() {
  local from=$1 to=$2 from_src to_src from_dir to_dir dir forward rel doc plan head status=0
  local ordered=() todo=()
  from_src=$(checkout "$from")
  to_src=$(checkout "$to")
  from_dir="$from_src/.github/ga-e2e/gateway/documents"
  to_dir="$to_src/.github/ga-e2e/gateway/documents"
  [ -f "$to_dir/platform.json" ] && ordered+=("platform.json")
  while IFS= read -r rel; do
    [ -n "$rel" ] && ordered+=("$rel")
  done < <(cd "$to_dir" && for sub in apps tenants; do [ -d "$sub" ] && find "$sub" -type f -name '*.json'; done | sort)
  for rel in ${ordered[@]+"${ordered[@]}"}; do
    if [ ! -f "$from_dir/$rel" ] || ! cmp -s "$from_dir/$rel" "$to_dir/$rel"; then
      todo+=("$rel")
    fi
  done
  if [ "${#todo[@]}" -eq 0 ]; then
    log "gateway documents $from -> $to: unchanged"
    return 0
  fi
  dir=$(mktemp -d)
  cp -R "$to_dir/." "$dir/"
  "$kubectl" --context "kind-$cluster" -n "$namespace" port-forward service/redis 16379:6379 >/dev/null 2>&1 &
  forward=$!
  for _ in $(seq 1 30); do
    if (exec 3<>/dev/tcp/127.0.0.1/16379) 2>/dev/null; then break; fi
    sleep 1
  done
  for rel in "${todo[@]}"; do
    doc=$(document_key "$rel") || { status=1; break; }
    if plan=$("$to_src/gradlew" -p "$to_src" --quiet :eshop-e2e:cosecMigrate \
      --args="restore --to-redis redis://127.0.0.1:16379 --document $doc --file $dir/$rel" 2>/dev/null); then
      head=$(sed -n 's/.*--confirm \([0-9][0-9]*\).*/\1/p' <<<"$plan" | tail -1)
      if [ -z "$head" ]; then
        log "gateway document $doc: could not read head revision from restore plan"
        status=1
        break
      fi
      log "gateway document $doc: publishing new revision from $to (head was $head)"
      "$to_src/gradlew" -p "$to_src" --quiet :eshop-e2e:cosecMigrate \
        --args="restore --to-redis redis://127.0.0.1:16379 --document $doc --file $dir/$rel --confirm $head" || {
        status=$?
        break
      }
    else
      log "gateway document $doc: publishing first revision from $to"
      "$to_src/gradlew" -p "$to_src" --quiet :eshop-e2e:cosecMigrate \
        --args="publish --to-redis redis://127.0.0.1:16379 --file $dir/$rel --document $doc" || {
        status=$?
        break
      }
    fi
  done
  kill "$forward" 2>/dev/null || true
  rm -rf "$dir"
  return "$status"
}

teardown() {
  kind delete cluster --name "$cluster"
}
