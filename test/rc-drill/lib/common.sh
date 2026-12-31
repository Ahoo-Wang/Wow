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
# drill.sh's settings, its helpers and its evidence keeping, sourced first by drill.sh: what every part uses.

cluster=wow-rc-drill
namespace=wow-rc-drill
gateway=${DRILL_GATEWAY:-http://127.0.0.1:30080}
evidence=${DRILL_EVIDENCE:-$root/build/rc-drill/run}
# The release's source, a worktree of its tag: the eShop's servers and every service's generated values come from it.
sources=${DRILL_SOURCES:-$root/build/rc-drill/sources}

# service | its Gradle server project | its module's directory, where generateWowHelmValues writes build/wow/helm/values.yaml
SERVICES=(
  "eshop-catalog|:eshop-catalog-server|examples/eshop/catalog/catalog-server"
  "eshop-basket|:eshop-basket-server|examples/eshop/basket/basket-server"
  "eshop-ordering|:eshop-ordering-server|examples/eshop/ordering/ordering-server"
  "eshop-inventory|:eshop-inventory-server|examples/eshop/inventory/inventory-server"
  "eshop-payment|:eshop-payment-server|examples/eshop/payment/payment-server"
  "ops|:ops-server|platform/ops/ops-server"
  "view-store|:view-store-server|platform/view-store/view-store-server"
  "analytics-catalog|:analytics-catalog-server|platform/analytics/catalog/server"
)
ESHOP=(eshop-catalog eshop-basket eshop-ordering eshop-inventory eshop-payment)
# The images a release publishes, for one whose own list cannot be read from its tag (release.sh, platform_images).
PLATFORM_IMAGES=(
  wow-ops-server wow-view-store-server wow-analytics-catalog-server wow-analytics-insights-server wow-migrate-data
)

# The waves, as the GA end-to-end run's: the platform first (ops records the ledgers), then the contexts others call
# or send to, then the ordering, and the basket, which calls the ordering, last. An upgrade goes in the same order.
WAVES=(
  "ops view-store analytics-catalog"
  "eshop-catalog eshop-inventory eshop-payment"
  "eshop-ordering"
  "eshop-basket"
)

# The registries a release publishes to (image-deploy.yml, chart-deploy.yml), as <images>|<charts>; no <charts> where
# the chart is not pushed (Aliyun's registry refuses an OCI chart).
REGISTRIES=(
  "docker.io/ahoowang|oci://registry-1.docker.io/ahoowang"
  "ghcr.io/ahoo-wang|oci://ghcr.io/ahoo-wang"
  "registry.cn-shanghai.aliyuncs.com/ahoo|"
)
CHART=oci://ghcr.io/ahoo-wang/wow-service

log() { echo "[rc-drill $(date -u +%H:%M:%S)] $*" >&2; }

fail() {
  log "FAILED: $*"
  return 1
}

# A version is a release (10.0.0-beta.21), whose artifacts are published and whose source is its tag v<version>, or a
# commit that nothing published, named by its full SHA: its source is that commit, and the drill builds every image
# and the chart from it (README.md, "A version nothing published").
is_local() { [[ $1 =~ ^[0-9a-f]{40}$ ]]; }

# The git ref of a version's source.
ref() { if is_local "$1"; then echo "$1"; else echo "v$1"; fi; }

# The name a version's images, chart and folders take: a release's own version; for a commit, the major, minor and
# patch its source builds, then main and the commit's first twelve digits (10.0.0-main.649086cf9eb9), a SemVer the
# chart takes as its version and a Docker tag. The source's own version (gradle.properties) still names its jars.
label() {
  local version=$1 built
  if is_local "$version"; then
    git -C "$root" cat-file -e "$version^{commit}" 2>/dev/null || git -C "$root" fetch -q origin "$version"
    built=$(git -C "$root" show "$version:gradle.properties" | sed -n 's/^version=//p')
    # exit, not only fail: label runs in a command substitution, where errexit is off and fail's return would go on.
    [ -n "$built" ] || fail "no version in gradle.properties at $version" || exit 1
    # SemVer refuses a numeric identifier with a leading zero, which twelve digits and no letter would be.
    [[ ! ${version:0:12} =~ ^0[0-9]*$ ]] || fail "$version: its first twelve digits are no SemVer identifier" || exit 1
    echo "${built%%-*}-main.${version:0:12}"
  else
    echo "$version"
  fi
}

# The kubectl the drill runs, resolved once: DRILL_KUBECTL, else the first on the path. A shell started before the path
# changed may find another first (OrbStack's own, older), so a run can name it (README.md, "Tools").
kubectl=${DRILL_KUBECTL:-$(command -v kubectl || true)}
k() { "$kubectl" --context "kind-$cluster" -n "$namespace" "$@"; }

# A port-forward is started as kubectl itself, never through k: a function run in the background is a subshell, whose
# pid ($!) a kill ends while its kubectl lives on and holds the step's output open. On any exit, every background job
# this process started still running is ended too (a port-forward a failed command left behind).
trap 'jobs -p | xargs kill 2>/dev/null || true' EXIT

# The JDK everything the drill launches runs on, 25 (DRILL_JAVA_HOME, else macOS's java_home for it): every Gradle it
# runs runs on it, and the cluster test's JVM is started on it (-Pwow.test.java). The build still compiles with its 21.
run_jdk=${DRILL_JAVA_HOME:-$(/usr/libexec/java_home -v "$RUN_JDK" 2>/dev/null || true)}
[ -z "$run_jdk" ] || export JAVA_HOME="$run_jdk" PATH="$run_jdk/bin:$PATH"

# Runs a step or an operation (a function of this script) in a process of its own, so that errexit holds inside it: a
# function called where its status is tested (cmd || ...) runs with errexit off, every command after a failing one
# included, and so does a subshell or a background job of it. The evidence folder goes with it.
checked() {
  DRILL_EVIDENCE="$evidence" DRILL_SOURCES="$sources" "$here/drill.sh" "$@"
}

# The machine's batch lock (test/benchmarks/harness/lock.sh), the drill's window.
# shellcheck source=../../benchmarks/harness/lock.sh
source "$root/test/benchmarks/harness/lock.sh"

# Whether this shell runs in the drill's window: the batch lock held by a live owner whose name is this shell's
# WOW_BENCH_OWNER (or that this process descends from). A step never waits for the lock, as quiet.sh would: outside the
# window, or from a shell that does not name the lock's holder, it stops at once and says which.
window() {
  local owner pid
  owner=$(lock_field owner)
  pid=$(lock_field pid)
  if [ -z "$owner" ] || ! lock_alive "$pid"; then
    fail "no one holds the batch lock: take it (bench.sh lock --owner=<name> --wait) and export WOW_BENCH_OWNER=<name>"
  elif [ "${WOW_BENCH_OWNER:-}" != "$owner" ] && ! lock_descends "$pid"; then
    fail "the batch lock is held by $(lock_holder), not this shell's (WOW_BENCH_OWNER=${WOW_BENCH_OWNER:-})"
  fi
}

# Times a step and keeps its output: evidence/steps/<name>.log, and one line per step in evidence/steps.tsv. In the
# drill's window only (window).
step() {
  local name=$1 started status=0
  shift
  window
  mkdir -p "$evidence/steps"
  started=$(date -u +%s)
  log "step $name: $*"
  checked "$@" > >(tee "$evidence/steps/$name.log") 2>&1 || status=$?
  printf '%s\t%s\t%s\t%s\n' "$name" "$started" "$(date -u +%s)" "$status" >>"$evidence/steps.tsv"
  keep_logs "$name" "$started"
  [ "$status" = 0 ] || fail "step $name ($status)"
}

# Every pod's logs of the step [name] that started at [started] (epoch seconds), its current and previous containers',
# from a minute before the step: kept before the next step starts, so a later reinstall, drain or restart cannot take
# them (the Wow pods, the stores, the gateways, the drill's tools). Nothing when there is no cluster.
keep_logs() {
  local name=$1 started=$2 out pod container since
  out="$evidence/logs/$name"
  since=$(date -u -r "$((started - 60))" +%Y-%m-%dT%H:%M:%SZ)
  for pod in $(k get pods -o name 2>/dev/null); do
    pod=${pod#pod/}
    mkdir -p "$out"
    for container in $(k get pod "$pod" -o jsonpath='{.spec.containers[*].name}' 2>/dev/null); do
      k logs "$pod" -c "$container" --since-time="$since" >"$out/$pod.$container.log" 2>&1 || true
      k logs "$pod" -c "$container" --previous --since-time="$since" >"$out/$pod.$container.previous.log" 2>/dev/null ||
        rm -f "$out/$pod.$container.previous.log"
    done
    case "$pod" in otel-collector-*) collector_files "$pod" "$out" "$since" ;; esac
  done
}

# The collector's own output holds every service's log lines, a deleted pod's too, and kubectl logs reads only its
# current file: the kubelet rotates it at 10Mi, so a long step's earlier lines are in the rotated files on the node. Each
# of the collector's log files on its node written since [since] goes to <out>/<pod>.node-logs/, as the kubelet wrote it.
collector_files() {
  local pod=$1 out=$2 since=$3 node uid dir file
  node=$(k get pod "$pod" -o jsonpath='{.spec.nodeName}' 2>/dev/null) || return 0
  uid=$(k get pod "$pod" -o jsonpath='{.metadata.uid}' 2>/dev/null) || return 0
  dir="/var/log/pods/${namespace}_${pod}_${uid}"
  mkdir -p "$out/$pod.node-logs"
  for file in $(docker exec "$node" find "$dir" -type f -newermt "$since" 2>/dev/null); do
    docker cp "$node:$file" "$out/$pod.node-logs/$(basename "$(dirname "$file")").$(basename "$file")" >/dev/null 2>&1 || true
  done
}

entry() {
  local name=$1 entry
  for entry in "${SERVICES[@]}"; do
    [ "${entry%%|*}" = "$name" ] && echo "$entry" && return 0
  done
  fail "no service $name"
}

is_eshop() {
  local name=$1 s
  for s in "${ESHOP[@]}"; do [ "$s" = "$name" ] && return 0; done
  return 1
}

# Step 0's first check, before any cluster exists: each tool's path and version into evidence/tools.txt, and a
# refusal of any that is not the version README.md names (helm, kind, kubectl within one minor of the nodes', both
# JDKs: the build's 21 and the 25 that runs). Docker is recorded, not checked: it is OrbStack's.
tools() {
  local out="$evidence/tools.txt" version minor ok=0
  : >"$out"
  record() { printf '%-8s %-40s %s\n' "$1" "$2" "$3" | tee -a "$out" >&2; }
  version=$(helm version --short 2>/dev/null | cut -d+ -f1)
  record helm "$(command -v helm || echo missing)" "$version"
  [ "$version" = "$HELM_VERSION" ] || { log "helm is ${version:-missing}, not $HELM_VERSION"; ok=1; }
  version=$(kind version 2>/dev/null | awk '{print $2}')
  record kind "$(command -v kind || echo missing)" "$version"
  [ "$version" = "$KIND_VERSION" ] || { log "kind is ${version:-missing}, not $KIND_VERSION"; ok=1; }
  version=$("$kubectl" version --client -o json 2>/dev/null | jq -r '.clientVersion.gitVersion // empty')
  record kubectl "${kubectl:-missing}" "$version"
  minor=$(cut -d. -f2 <<<"$version")
  case " $KUBECTL_MINORS " in
    *" $minor "*) ;;
    *) log "kubectl is ${version:-missing}, not 1.${KUBECTL_MINORS// /, 1.}: set DRILL_KUBECTL"; ok=1 ;;
  esac
  local jdk home
  for jdk in "$BUILD_JDK" "$RUN_JDK"; do
    home=$(/usr/libexec/java_home -v "$jdk" 2>/dev/null || true)
    [ "$jdk" != "$RUN_JDK" ] || home=${run_jdk:-$home}
    version=$([ -n "$home" ] && "$home/bin/java" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')
    record "jdk$jdk" "${home:-missing}" "${version:-} ($([ "$jdk" = "$RUN_JDK" ] && echo runs || echo builds))"
    [ "$version" = "$jdk" ] || { log "no JDK $jdk: the $([ "$jdk" = "$RUN_JDK" ] && echo one that runs || echo build\'s toolchain)"; ok=1; }
  done
  record docker "$(command -v docker || echo missing)" "$(docker version --format '{{.Server.Version}}' 2>/dev/null)"
  return "$ok"
}

diagnostics() {
  local out="$evidence/diagnostics" pod container
  mkdir -p "$out/logs" "$out/threads"
  k get all,networkpolicy,poddisruptionbudget,configmap,pvc -o wide >"$out/resources.txt" 2>&1 || true
  helm --kube-context "kind-$cluster" -n "$namespace" list -a >"$out/releases.txt" 2>&1 || true
  k get events --sort-by=.lastTimestamp >"$out/events.txt" 2>&1 || true
  k describe pods >"$out/pods.txt" 2>&1 || true
  "$kubectl" --context "kind-$cluster" get nodes -o wide -L topology.kubernetes.io/zone >"$out/nodes.txt" 2>&1 || true
  for pod in $(k get pods -o name 2>/dev/null); do
    pod=${pod#pod/}
    for container in $(k get pod "$pod" -o jsonpath='{.spec.containers[*].name}'); do
      k logs "$pod" -c "$container" >"$out/logs/$pod.$container.log" 2>&1 || true
      k logs "$pod" -c "$container" --previous >"$out/logs/$pod.$container.previous.log" 2>/dev/null ||
        rm -f "$out/logs/$pod.$container.previous.log"
    done
    k exec "$pod" -- jcmd 1 Thread.dump_to_file -overwrite -format=json /tmp/wow-threads.json >/dev/null 2>&1 &&
      k exec "$pod" -- cat /tmp/wow-threads.json >"$out/threads/$pod.json" 2>/dev/null ||
      rm -f "$out/threads/$pod.json"
  done
}
