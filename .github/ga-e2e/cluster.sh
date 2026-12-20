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

# The GA end-to-end cluster (decision D317), driven by ga-e2e.yml, one command per step:
#
#   cluster.sh agent              the OpenTelemetry Java agent, checked against its SHA-256, where kind.yaml mounts it
#   cluster.sh images             build every service's image from its Gradle distribution (installDist done)
#   cluster.sh network            Calico on the kind cluster helm/kind-action created without a CNI (NetworkPolicy
#                                 enforced), and the images loaded into it
#   cluster.sh backends <arm>     PostgreSQL, Kafka and its topics, ClickHouse, the CoSec gateway, its Redis with its
#                                 documents published and the flaky upstream behind it, the probe pods, and on the mongo
#                                 arm the replica set and Elasticsearch
#   cluster.sh services <arm>     the services in waves, each a release of the wow-service chart (deploy/helm) with the
#                                 values its build generated and its arm's values files (services/), until ready; those
#                                 of KUSTOMIZED instead by kubectl apply -k of the base their build renders
#                                 (generateWowKubernetes) with the same values, and an overlay (overlays/)
#   cluster.sh dns <file>         what CoreDNS answers for the internal ports' headless Services (SRV and A), for D305
#   cluster.sh diagnostics <dir>  every pod's description and log (the previous container's too), the events, and
#                                 each JVM's threads
#
# GitHub Actions only: it creates a cluster on the machine it runs on (the repository runs no cluster locally).
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
cluster=wow-ga-e2e

CALICO_VERSION=v3.32.2
CALICO_SHA256=a8c828a06a87c629a282ebbc424895b77f3a030251993e41ea400a743675bb02

# The OpenTelemetry Java agent (F6): every node's Wow meters through its Prometheus endpoint (services/*), CI only.
OTEL_AGENT_VERSION=2.32.0
OTEL_AGENT_SHA256=f787eb6c7f3d18e69a431e108a15278d25ee37f83d68b678f621e063f3988f82
OTEL_AGENT_DIR=/tmp/ga-e2e-otel

# image | Gradle distribution directory | Dockerfile (empty: the context's own)
IMAGES=(
  "wow-eshop-catalog-server:local|examples/eshop/catalog/catalog-server|deploy/eshop-catalog/Dockerfile"
  "wow-eshop-basket-server:local|examples/eshop/basket/basket-server|deploy/eshop-basket/Dockerfile"
  "wow-eshop-ordering-server:local|examples/eshop/ordering/ordering-server|deploy/eshop-ordering/Dockerfile"
  "wow-eshop-inventory-server:local|examples/eshop/inventory/inventory-server|deploy/eshop-inventory/Dockerfile"
  "wow-eshop-payment-server:local|examples/eshop/payment/payment-server|deploy/eshop-payment/Dockerfile"
  "wow-ops-server:local|platform/ops/ops-server|"
  "wow-view-store-server:local|platform/view-store/view-store-server|"
  "wow-analytics-catalog-server:local|platform/analytics/catalog/server|"
)

# service | its Gradle server module's directory, where generateWowHelmValues wrote build/wow/helm/values.yaml
SERVICES=(
  "eshop-catalog|examples/eshop/catalog/catalog-server"
  "eshop-basket|examples/eshop/basket/basket-server"
  "eshop-ordering|examples/eshop/ordering/ordering-server"
  "eshop-inventory|examples/eshop/inventory/inventory-server"
  "eshop-payment|examples/eshop/payment/payment-server"
  "ops|platform/ops/ops-server"
  "view-store|platform/view-store/view-store-server"
  "analytics-catalog|platform/analytics/catalog/server"
)

# The waves of services: the platform first (ops records the ledgers), then the contexts others call or send to,
# then the ordering, and the basket, which calls the ordering, last.
WAVES=(
  "ops view-store analytics-catalog"
  "eshop-catalog eshop-inventory eshop-payment"
  "eshop-ordering"
  "eshop-basket"
)

# The services deployed by kubectl apply -k instead of Helm (#6662): the Kustomize base their build renders from the
# chart for this cluster, under an overlay of their own (overlays/<service>), applied with strict field validation. Their
# server builds take the namespace and the values files after the deployment's as properties (eshop.kubernetes.*).
KUSTOMIZED=(eshop-basket)

log() { echo "[ga-e2e] $*"; }

agent() {
  local jar="$OTEL_AGENT_DIR/opentelemetry-javaagent.jar"
  local path="io/opentelemetry/javaagent/opentelemetry-javaagent/$OTEL_AGENT_VERSION/opentelemetry-javaagent-$OTEL_AGENT_VERSION.jar"
  mkdir -p "$OTEL_AGENT_DIR"
  # The mirror this workflow's Gradle builds resolve through (.github/gradle/ci-mirror.init.gradle.kts) first:
  # Central answers a plain download with 429 at times (#8792). Central behind it, for a release the mirror does not
  # hold yet. The digest below decides either way.
  curl -fsSL --retry 3 --retry-delay 2 -o "$jar" "https://maven-central.storage-download.googleapis.com/maven2/$path" ||
    curl -fsSL --retry 3 --retry-delay 2 -o "$jar" "https://repo1.maven.org/maven2/$path"
  echo "$OTEL_AGENT_SHA256  $jar" | sha256sum -c -
}

# The base images a Dockerfile builds from, pulled first with a few tries: a registry that resets one connection
# failed the whole night's build (#10071), where the jars above are fetched with retries. A reference made of a
# global ARG (one declared before the first FROM) is read as its default, which is what the build uses: no
# --build-arg is passed here. A stage name, a reference it cannot resolve that way (an ARG with no default, or
# declared again without one; `${NAME:-x}`; a default made of another ARG) and `scratch` are left to the build.
pull_bases() {
  local file=$1 base attempt bases refs
  # shellcheck disable=SC2016 # an awk program: its $ are awk's
  bases='
    toupper($1) == "ARG" && !from {
      for (i = 2; i <= NF; i++) if ((eq = index($i, "=")) > 0) {
        value = substr($i, eq + 1)
        gsub(/^["\047]|["\047]$/, "", value)
        arg[substr($i, 1, eq - 1)] = value
      } else delete arg[$i]
    }
    toupper($1) == "FROM" {
      from = 1
      ref = ""
      for (i = 2; i <= NF; i++) if ($i !~ /^--/) { ref = $i; break }
      out = ""
      while (match(ref, /\$\{[A-Za-z_][A-Za-z0-9_]*\}|\$[A-Za-z_][A-Za-z0-9_]*/)) {
        name = substr(ref, RSTART, RLENGTH)
        gsub(/[${}]/, "", name)
        if (!(name in arg)) break
        out = out substr(ref, 1, RSTART - 1) arg[name]
        ref = substr(ref, RSTART + RLENGTH)
      }
      print out ref
    }
  '
  # Read first: under set -e an awk that fails inside a for list would only leave it empty.
  refs=$(awk "$bases" "$file")
  for base in $refs; do
    case "$base" in
    *'$'* | scratch) continue ;;
    */* | *:* | *@*) ;;
    *) continue ;;
    esac
    # Once a run: the images share their base, and a pull of a local image still asks the registry.
    case " ${PULLED_BASES:-} " in
    *" $base "*) continue ;;
    esac
    for attempt in 1 2 3; do
      if docker pull -q "$base" >/dev/null; then
        PULLED_BASES="${PULLED_BASES:-} $base"
        break
      fi
      if [ "$attempt" = 3 ]; then
        log "pull $base failed 3 times"
        return 1
      fi
      log "pull $base failed (attempt $attempt); trying again"
      sleep $((attempt * ${PULL_RETRY_SECONDS:-5}))
    done
  done
}

images() {
  local entry image context dockerfile
  for entry in "${IMAGES[@]}"; do
    IFS='|' read -r image context dockerfile <<<"$entry"
    log "image $image from $context"
    pull_bases "$root/${dockerfile:-$context/Dockerfile}"
    if [ -z "$dockerfile" ]; then
      docker build -q -t "$image" "$root/$context"
    else
      docker build -q -f "$root/$dockerfile" -t "$image" "$root/$context"
    fi
  done
}

# The third-party images are not loaded: the node pulls each by its digest, as the manifests pin them, but for
# Calico's: its manifest, checked against CALICO_SHA256, names its images by tag (#8514).
network() {
  local entry image
  curl -fsSLo /tmp/calico.yaml "https://raw.githubusercontent.com/projectcalico/calico/$CALICO_VERSION/manifests/calico.yaml"
  echo "$CALICO_SHA256  /tmp/calico.yaml" | sha256sum -c -
  kubectl apply -f /tmp/calico.yaml >/dev/null
  for entry in "${IMAGES[@]}"; do
    image=${entry%%|*}
    kind load docker-image --name "$cluster" "$image"
  done
  kubectl -n kube-system rollout status daemonset/calico-node --timeout=300s
  kubectl -n kube-system rollout status deployment/calico-kube-controllers --timeout=300s
  kubectl wait --for=condition=Ready node --all --timeout=300s
}

backends() {
  local arm=$1
  kubectl apply -f "$here/backends/postgres.yaml" -f "$here/backends/kafka.yaml" -f "$here/backends/clickhouse.yaml" \
    -f "$here/gateway/redis.yaml" -f "$here/backends/probes.yaml"
  if [ "$arm" = mongo ]; then
    kubectl apply -k "$here/backends/mongodb"
    kubectl apply -f "$here/backends/elasticsearch.yaml"
  fi
  kubectl rollout status statefulset/postgres --timeout=300s
  kubectl rollout status statefulset/kafka --timeout=300s
  kubectl rollout status statefulset/clickhouse --timeout=300s
  kubectl rollout status deployment/redis --timeout=300s
  kubectl apply -f "$here/backends/kafka-topics.yaml"
  kubectl wait --for=condition=complete job/kafka-topics --timeout=300s
  kubectl logs job/kafka-topics | tail -20
  if [ "$arm" = mongo ]; then
    kubectl rollout status statefulset/mongodb --timeout=300s
    kubectl wait --for=condition=complete job/mongodb-init --timeout=300s
    kubectl logs job/mongodb-init | tail -5
    kubectl wait --for=condition=Ready pod/mongo-shell --timeout=120s
    kubectl rollout status statefulset/elasticsearch --timeout=300s
  fi
  # The gateway does not start without its Redis, and refuses traffic until its documents are there.
  documents
  kubectl apply -f "$here/gateway/gateway.yaml" -f "$here/gateway/flaky.yaml"
  kubectl rollout status deployment/cosec-gateway --timeout=420s
  kubectl rollout status deployment/flaky --timeout=120s
  kubectl wait --for=condition=Ready pod/outsider pod/insider --timeout=120s
}

# The gateway's documents (gateway/documents) published into its Redis by `cosec-migrate publish` (CoSec's command line,
# run by the e2e project on its class path), through a port-forward: first revisions only, never overwritten. publish
# reads the SHA-256 of each document from a report.json, which `cosec-migrate convert` writes for converted 7.x data
# and this step writes for the documents written by hand.
documents() {
  local dir forward file sums='{}'
  dir=$(mktemp -d)
  cp -R "$here/gateway/documents/." "$dir/"
  while IFS= read -r file; do
    sums=$(jq --arg file "$file" --arg sha "$(sha256sum "$dir/$file" | cut -d' ' -f1)" '. + {($file): $sha}' <<<"$sums")
  done < <(cd "$dir" && find . -type f -name '*.json' | sed 's|^\./||' | sort)
  jq -n --argjson sums "$sums" '{accepted: true, outputSha256: $sums}' >"$dir/report.json"
  kubectl port-forward service/redis 16379:6379 >/dev/null 2>&1 &
  forward=$!
  for _ in $(seq 1 30); do
    if (exec 3<>/dev/tcp/127.0.0.1/16379) 2>/dev/null; then break; fi
    sleep 1
  done
  "$root/gradlew" -p "$root" --quiet :eshop-e2e:cosecMigrate \
    --args="publish --to-redis redis://127.0.0.1:16379 --in $dir" || { kill "$forward"; return 1; }
  kill "$forward" 2>/dev/null || true
}

# One service on the arm: its secret, then a release of the chart with, in order, the values its build generated, its
# deploy/<service>/values.yaml (and values-postgres.yaml on the postgres arm), the run's values (services/values.yaml)
# and the service's own for the run (services/<service>.yaml, services/<arm>/<service>.yaml), each over the one before.
service() {
  local name=$1 arm=$2 entry module="" file
  local after=() values=()
  for entry in "${SERVICES[@]}"; do
    [ "${entry%%|*}" = "$name" ] && module=${entry#*|}
  done
  [ -n "$module" ] || { log "::error::no server module for $name"; return 1; }
  if [ "$arm" = postgres ]; then
    kubectl apply -f "$root/deploy/$name/postgres-secret.yaml"
    after+=("deploy/$name/values-postgres.yaml")
  else
    kubectl apply -f "$root/deploy/$name/secret.yaml"
  fi
  # The values files after the two every service's release takes first, each over the one before, from the root.
  after+=(".github/ga-e2e/services/values.yaml")
  [ ! -f "$here/services/$name.yaml" ] || after+=(".github/ga-e2e/services/$name.yaml")
  [ ! -f "$here/services/$arm/$name.yaml" ] || after+=(".github/ga-e2e/services/$arm/$name.yaml")
  if [[ " ${KUSTOMIZED[*]} " == *" $name "* ]]; then
    kustomized "$name" "${after[@]}"
    return
  fi
  values+=(-f "$root/$module/build/wow/helm/values.yaml" -f "$root/deploy/$name/values.yaml")
  for file in "${after[@]}"; do values+=(-f "$root/$file"); done
  helm upgrade --install "$name" "$root/deploy/helm/wow-service" "${values[@]}"
}

# A KUSTOMIZED service (its server project :<service>-server): its build renders the chart with the values its build
# names (the generated values and deploy/<service>/values.yaml) and the run's after them, the same list its release
# would take, for this cluster's namespace; then kubectl applies its overlay over that base. A field the API server does
# not know is refused.
kustomized() {
  local name=$1 namespace
  shift
  namespace=$(kubectl config view --minify -o jsonpath='{..namespace}')
  "$root/gradlew" -p "$root" --quiet ":$name-server:generateWowKubernetes" \
    -Peshop.kubernetes.namespace="${namespace:-default}" -Peshop.kubernetes.values="$(IFS=,; echo "$*")"
  kubectl apply --validate=strict -k "$here/overlays/$name"
}

services() {
  local arm=$1 wave name failed=0
  for wave in "${WAVES[@]}"; do
    # GA_EXCLUDED: services a run leaves out, for a reason its report states (the runner reads the same list).
    for name in ${GA_EXCLUDED:-}; do wave=${wave//$name/}; done
    for name in $wave; do service "$name" "$arm"; done
    for name in $wave; do
      # Every object is named after the service, its spring.application.name (the chart's service.name).
      if ! kubectl rollout status "deployment/$name-service" --timeout=600s; then
        log "::error::$name did not become ready on the $arm arm"
        failed=1
      fi
    done
    [ "$failed" = 0 ] || return 1
  done
  kubectl get pods -o wide
}

# The headless Services' records as a peer discovering a service's nodes reads them (D305's DNS SRV seed,
# _internal._tcp.<spring.application.name>-cluster): through a port-forward to CoreDNS, over TCP.
dns() {
  local out=$1 forward name target
  mkdir -p "$(dirname "$out")"
  kubectl -n kube-system port-forward service/kube-dns 5353:53 >/dev/null 2>&1 &
  forward=$!
  sleep 3
  {
    for name in eshop-catalog eshop-basket eshop-ordering eshop-inventory eshop-payment ops view-store analytics-catalog; do
      echo "## $name-service-cluster"
      dig +tcp -p 5353 @127.0.0.1 +noall +answer "_internal._tcp.$name-service-cluster.default.svc.cluster.local" SRV
      dig +tcp -p 5353 @127.0.0.1 +noall +answer "$name-service-cluster.default.svc.cluster.local" A
      for target in $(dig +tcp -p 5353 @127.0.0.1 +short "_internal._tcp.$name-service-cluster.default.svc.cluster.local" SRV |
        awk '{print $4}'); do
        dig +tcp -p 5353 @127.0.0.1 +noall +answer "$target" A
      done
    done
  } >"$out" 2>&1 || true
  kill "$forward" 2>/dev/null || true
}

diagnostics() {
  local out=$1 pod container
  mkdir -p "$out/logs"
  kubectl get all,networkpolicy,poddisruptionbudget,configmap,pvc -o wide >"$out/resources.txt" 2>&1 || true
  helm list -a >"$out/releases.txt" 2>&1 || true
  for name in "${KUSTOMIZED[@]}"; do
    kubectl kustomize "$here/overlays/$name" >"$out/kustomized-$name.yaml" 2>&1 || true
  done
  kubectl get events --sort-by=.lastTimestamp >"$out/events.txt" 2>&1 || true
  kubectl describe pods >"$out/pods.txt" 2>&1 || true
  kubectl -n kube-system get pods -o wide >"$out/kube-system.txt" 2>&1 || true
  for pod in $(kubectl get pods -o name 2>/dev/null); do
    pod=${pod#pod/}
    for container in $(kubectl get pod "$pod" -o jsonpath='{.spec.containers[*].name}'); do
      kubectl logs "$pod" -c "$container" >"$out/logs/$pod.log" 2>&1 || true
      kubectl logs "$pod" -c "$container" --previous >"$out/logs/$pod.previous.log" 2>/dev/null ||
        rm -f "$out/logs/$pod.previous.log"
    done
  done
  # The threads of every service's JVM at the end, virtual ones included: a node wedged since some scenario still shows
  # what it waits on. The runner dumped those that looked stuck while the scenarios ran (threads/ beside this).
  mkdir -p "$out/threads"
  for pod in $(kubectl get pods -o name 2>/dev/null); do
    pod=${pod#pod/}
    kubectl exec "$pod" -- jcmd 1 Thread.dump_to_file -overwrite -format=json /tmp/wow-threads.json >/dev/null 2>&1 &&
      kubectl exec "$pod" -- cat /tmp/wow-threads.json >"$out/threads/$pod.json" 2>/dev/null ||
      rm -f "$out/threads/$pod.json"
  done
}

command=${1:?usage: cluster.sh agent|images|network|backends <arm>|services <arm>|dns <file>|diagnostics <dir>}
shift
"$command" "$@"
