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

# The wow-service chart's checks (deploy/helm/wow-service), driven by ci.yml with Helm on the path (azure/setup-helm):
#
#   chart.sh tools       helm-unittest and kubeconform, each checked against its SHA-256
#   chart.sh check       helm lint --strict of every CI value set (ci/*.yaml), the unit tests (tests/), the schema's
#                        refusals, the gateway-only statement and the platform's members of the deploy values
#                        (deploy/*/values*.yaml), and every
#                        rendered set validated by kubeconform, the CRDs' schemas included
#   chart.sh umbrella    the chart twice in an umbrella chart (.github/helm/umbrella), with the umbrella's global values
#   chart.sh smoke       an install on the kind cluster helm/kind-action created, with the eShop catalog's image built
#                        from the commit (wow-eshop-catalog-server:local): the rollout, the SRV records of the internal
#                        port, the disruption budget and a rolling restart
#
# GitHub Actions only, as .github/ga-e2e/cluster.sh: it installs tools and creates objects on the machine it runs on.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
chart="$root/deploy/helm/wow-service"
bin="${RUNNER_TEMP:-/tmp}/helm-tools"

# The helm-unittest plugin: the release's archive for Linux on amd64, as its helm-unittest-checksum.sha lists it.
UNITTEST_VERSION=1.2.1
UNITTEST_SHA256=48e86ecc1467b009630e5954375e5d8494139f73b466df5fe8c04fa45b634939
KUBECONFORM_VERSION=0.8.0
KUBECONFORM_SHA256=9bc2bffbf71f261128533edaf912153948b7ff238f9a531ae6d34466ec287883
# The schemas the rendered objects are held to: Kubernetes' oldest version the chart supports (Chart.yaml's
# kubeVersion) and kind's node, and the CRDs' (ServiceMonitor, PodMonitor, ScaledObject) at a pinned commit.
KUBERNETES_VERSIONS="1.27.16 1.37.0"
CRDS_CATALOG=63669a570e231d4f1f8396d229a1de512bcf0a34

log() { echo "[chart] $*"; }

tools() {
  local archive="$bin/helm-unittest.tgz" plugin
  plugin="$(helm env HELM_PLUGINS)/unittest"
  mkdir -p "$bin" "$plugin"
  curl -fsSL --retry 3 --retry-delay 2 -o "$archive" \
    "https://github.com/helm-unittest/helm-unittest/releases/download/v$UNITTEST_VERSION/helm-unittest-linux-amd64-$UNITTEST_VERSION.tgz"
  echo "$UNITTEST_SHA256  $archive" | sha256sum --check --strict
  # The archive holds the plugin whole (its plugin.yaml and binary): unpacked into Helm's plugin directory, not through
  # `helm plugin install`, whose install hook would download the binary again, unchecked.
  tar -xzf "$archive" -C "$plugin"
  curl -fsSL --retry 3 --retry-delay 2 -o "$bin/kubeconform.tar.gz" \
    "https://github.com/yannh/kubeconform/releases/download/v$KUBECONFORM_VERSION/kubeconform-linux-amd64.tar.gz"
  echo "$KUBECONFORM_SHA256  $bin/kubeconform.tar.gz" | sha256sum --check --strict
  tar -xzf "$bin/kubeconform.tar.gz" -C "$bin" kubeconform
  helm version --short
  helm unittest --help >/dev/null
  "$bin/kubeconform" -v
}

# The rendered objects on stdin, held to the schemas of every version of KUBERNETES_VERSIONS.
# Schemas are cached per Kubernetes version across all ci/*.yaml and umbrella renders so the job does not re-fetch the
# same JSON files from raw.githubusercontent.com on every render. Runs that fail with a transient schema download error
# (e.g. Varnish 503 bursts outlasting kubeconform's built-in 3-attempt retry) and zero Invalid resources are retried
# against the warm cache; schema rejections (Invalid > 0) and purely non-download errors fail immediately (a mixed
# Invalid: 0 run with both a download error and another error still fails once retries finish).
validate() {
  local rendered version cache attempt out status delay
  rendered=$(cat)
  for version in $KUBERNETES_VERSIONS; do
    cache="$bin/schemas/$version"
    mkdir -p "$cache"
    for attempt in 1 2 3 4 5; do
      status=0
      out=$("$bin/kubeconform" -strict -summary -cache "$cache" -kubernetes-version "$version" \
        -schema-location default \
        -schema-location "https://raw.githubusercontent.com/datreeio/CRDs-catalog/$CRDS_CATALOG/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json" \
        <<<"$rendered" 2>&1) || status=$?
      if [ "$status" -eq 0 ]; then
        printf '%s\n' "$out"
        break
      fi
      if [ "$attempt" -lt 5 ] && grep -q 'failed downloading schema' <<<"$out" && ! grep -qE 'Invalid: [1-9]' <<<"$out"; then
        delay=$((attempt * ${KUBECONFORM_RETRY_SECONDS:-2}))
        log "kubeconform $version schema download failed (attempt $attempt/5); retrying in ${delay}s"
        sleep "$delay"
        continue
      fi
      printf '%s\n' "$out" >&2
      return "$status"
    done
  done
}

# Fails unless rendering the chart with [arguments] fails with a message matching [pattern].
refused() {
  local pattern=$1 out
  shift
  if out=$(helm template refused "$chart" -f "$chart/ci/minimal-values.yaml" "$@" 2>&1); then
    log "::error::helm template $* rendered, but should have been refused ($pattern)"
    return 1
  fi
  grep -qE "$pattern" <<<"$out" || {
    log "::error::helm template $* was refused, but not for $pattern: $out"
    return 1
  }
  log "refused as expected: $*"
}

check() {
  local values
  for values in "$chart"/ci/*.yaml; do
    log "lint and render $(basename "$values")"
    helm lint --strict "$chart" -f "$values"
    helm template "$(basename "$values" -values.yaml)" "$chart" --namespace shop -f "$values" | validate
  done
  helm unittest --strict "$chart"
  # The schema refuses a key the chart does not know, at any depth, and a value of the wrong type.
  refused "replicaz" --set replicaz=3
  refused "pullPolicy" --set image.pullPolicy=Sometimes
  refused "shutdwn|additional" --set shutdwn.marginSeconds=5
  refused "maxSkew" --set topologySpread.maxSkew=zero
  refused "[Aa]dditional propert.*gatewayNamespace" --set networkPolicy.public.gatewayNamespace=gateway
  refused "[Aa]dditional propert.*sameNamespace" --set networkPolicy.public.sameNamespace=true
  # While the chart states that only the gateway reaches the public port, its Service is ClusterIP (#8456).
  refused "publicService.type is LoadBalancer" --set networkPolicy.public.onlyGateway=true \
    --set publicService.type=LoadBalancer
  refused "both true" --set autoscaling.hpa.enabled=true --set autoscaling.keda.enabled=true \
    --set autoscaling.keda.prometheus.serverAddress=http://prometheus:9090
  # A pod label the pods are selected by is the chart's: one in podLabels would leave every selector without its pods.
  refused "podLabels.app.kubernetes.io/name is a label the chart sets itself" \
    --set 'podLabels.app\.kubernetes\.io/name=custom-label'
  stated
  members
}

# The gateway-only statement is the operator's (#8456): off by default, where the rendered ConfigMap says what a service
# in CoSec's gateway mode needs, since `helm template` prints no notes; and every deploy values file of a service in that
# mode (its profiles name cosec) makes it, or the service would not start.
stated() {
  local deployed count=0
  helm template stated "$chart" -f "$chart/ci/minimal-values.yaml" | grep -q '# No statement to CoSec' || {
    log "::error::the chart's default render does not say it makes no gateway-only statement"
    return 1
  }
  for deployed in "$root"/deploy/*/values.yaml; do
    grep -qE 'SPRING_PROFILES_ACTIVE:.*(:|,| )cosec( |,|$)' "$deployed" || continue
    count=$((count + 1))
    helm template stated "$chart" -f "$deployed" --set service.name=stated --set image.repository=stated |
      grep -q 'COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH: "true"' || {
      log "::error::${deployed#"$root"/} runs CoSec's gateway mode, but makes no statement that only the gateway reaches it"
      return 1
    }
  done
  [ "$count" -gt 0 ] || {
    log "::error::no deploy values file runs CoSec's gateway mode"
    return 1
  }
  log "every deploy values file of a service in gateway mode states the boundary ($count)"
}

# The platform's internal ports and its MongoDB admit the pods of wow-platform (partOf), with no token or password:
# a service's deploy values (values.yaml with every values-*.yaml beside it, rendered as the chart renders them) join
# it only for a service the platform's own services call there, listed here.
members() {
  local dir files values rendered joined=()
  for dir in "$root"/deploy/*/; do
    files=()
    for values in "$dir"values.yaml "$dir"values-*.yaml; do
      [ -f "$values" ] && files+=(-f "$values")
    done
    [ "${#files[@]}" -gt 0 ] || continue
    # A render that fails stops the check: it is never read as a service outside the platform.
    rendered=$(helm template members "$chart" "${files[@]}" --set service.name=members --set image.repository=members)
    if grep -qE '^ *wow\.ahoo\.me/platform: "?wow-platform"?$' <<<"$rendered"; then
      joined+=("$(basename "$dir")")
    fi
  done
  [ "${joined[*]}" = "analytics-catalog ops view-store" ] || {
    log "::error::the deploy values that join wow-platform are '${joined[*]}', not 'analytics-catalog ops view-store'"
    return 1
  }
  log "the deploy values that join wow-platform: ${joined[*]}"
}

umbrella() {
  local dir="$here/umbrella" rendered
  helm dependency build "$dir"
  helm lint --strict "$dir"
  rendered=$(helm template shop "$dir" --namespace shop)
  validate <<<"$rendered"
  # Each alias renders its service's objects, named after the service, never after the release or the alias.
  for name in eshop-ordering-service eshop-basket-service; do
    grep -q "^  name: $name$" <<<"$rendered" || {
      log "::error::the umbrella rendered no object named $name"
      return 1
    }
  done
}

smoke() {
  local name=eshop-catalog-service forward records
  kind load docker-image --name wow-chart wow-eshop-catalog-server:local
  helm install catalog "$chart" -f "$chart/ci/kind-values.yaml" --wait --timeout 10m
  kubectl get deployment,service,networkpolicy,poddisruptionbudget,configmap,serviceaccount -o wide
  # The headless Service lists both nodes as the peers find them: SRV records of the internal port, by the
  # namespace-qualified name the nodes' default template gives.
  kubectl -n kube-system port-forward service/kube-dns 5353:53 >/dev/null 2>&1 &
  forward=$!
  sleep 3
  records=$(dig +tcp -p 5353 @127.0.0.1 +short "_internal._tcp.$name-cluster.default.svc.cluster.local" SRV || true)
  kill "$forward" 2>/dev/null || true
  log "SRV records: $records"
  [ "$(grep -c " 9091 " <<<"$records")" = 2 ] || {
    log "::error::expected two SRV records of port 9091 for $name-cluster, got: $records"
    return 1
  }
  kubectl get poddisruptionbudget "$name" -o jsonpath='{.status.disruptionsAllowed}' | grep -qx 1
  # A rolling restart replaces the nodes one at a time and settles, every new node ready before an old one goes.
  kubectl rollout restart "deployment/$name"
  kubectl rollout status "deployment/$name" --timeout=10m
  helm uninstall catalog --wait
}

command=${1:?usage: chart.sh tools|check|umbrella|smoke}
shift
"$command" "$@"
