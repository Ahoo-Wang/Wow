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
# drill.sh's release: the artifacts a release published (step 0), the comparison of two (step 4's decision), their
# build, install and upgrade (steps 2 and 4), sourced by drill.sh: its settings and helpers are in scope.

# The partitions of every log the drill installs (WOW_LOG_PARTITIONS in deploy/), which topics gives every topic too. No
# setting: a variable of this name in the environment is overwritten here.
LOG_PARTITIONS=64

# A registry's manifest of an image, anonymously: the token each registry hands for a public pull, then the index.
manifest() {
  local registry=$1 repository=$2 tag=$3 token="" host auth
  local accept='application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json'
  case "$registry" in
    docker.io/*)
      host=registry-1.docker.io
      auth="https://auth.docker.io/token?service=registry.docker.io&scope=repository:${registry#docker.io/}/$repository:pull"
      ;;
    ghcr.io/*)
      host=ghcr.io
      auth="https://ghcr.io/token?scope=repository:${registry#ghcr.io/}/$repository:pull"
      ;;
    registry.cn-shanghai.aliyuncs.com/*)
      host=registry.cn-shanghai.aliyuncs.com
      auth="https://dockerauth.cn-hangzhou.aliyuncs.com/auth?service=registry.aliyuncs.com:cn-shanghai:26842&scope=repository:${registry#*/}/$repository:pull"
      ;;
  esac
  token=$(curl -fsS "$auth" | jq -r '.token // .access_token')
  curl -fsS -H "Authorization: Bearer $token" -H "Accept: $accept" -D "$evidence/artifacts/headers.tmp" \
    "https://$host/v2/${registry#*/}/$repository/manifests/$tag"
}

# The npm packages a release publishes, read from its tag's publish-npm.mjs (each directory's package.json name), so an
# upgrade drill checks the packages that release actually published.
npm_packages() {
  local version=$1 tag dirs dir name
  tag=$(ref "$version")
  git -C "$root" rev-parse --verify --quiet "refs/tags/$tag^{commit}" >/dev/null 2>&1 || fetch "$version"
  dirs=$(git -C "$root" show "$tag:.github/scripts/publish-npm.mjs" |
    sed -n -E "/^export const PUBLISHED = \[/,/^];/s/.*['\"](typescript\/[^'\"]+)['\"].*/\1/p")
  [ -n "$dirs" ] || fail "no PUBLISHED npm packages in $tag:.github/scripts/publish-npm.mjs" || exit 1
  for dir in $dirs; do
    name=$(git -C "$root" show "$tag:$dir/package.json" | jq -r '.name // empty')
    [ -n "$name" ] || fail "no package name in $tag:$dir/package.json" || exit 1
    printf '%s\n' "$name"
  done
}

# The server images a release publishes, read from its tag's release-published.mjs (IMAGES), so an upgrade drill checks
# the images that release actually published; PLATFORM_IMAGES for a release from before that script.
platform_images() {
  local version=$1 tag script=.github/scripts/release-published.mjs images
  tag=$(ref "$version")
  git -C "$root" rev-parse --verify --quiet "refs/tags/$tag^{commit}" >/dev/null 2>&1 || fetch "$version" ||
    fail "no tag $tag to read the images of $version from" || exit 1
  if ! git -C "$root" cat-file -e "$tag:$script" 2>/dev/null; then
    printf '%s\n' "${PLATFORM_IMAGES[@]}"
    return
  fi
  images=$(git -C "$root" show "$tag:$script" | tr '\n' ' ' |
    sed -n 's/.*export const IMAGES = \[\([^]]*\)\].*/\1/p' |
    tr ',' '\n' | tr -d " '\"" | grep .) || true
  [ -n "$images" ] || fail "no IMAGES in $tag:$script" || exit 1
  printf '%s\n' "$images"
}

# A header of the last manifest read, its single value in the final response; nothing when absent, and an explicit
# marker when repeated so duplicate headers never hide behind one value or get trimmed by command substitution.
manifest_header() {
  [ -f "$evidence/artifacts/headers.tmp" ] || return 0
  tr -d '\r' <"$evidence/artifacts/headers.tmp" |
    awk -v name="$1" '
      /^HTTP\// { count = 0; value = ""; next }
      {
        colon = index($0, ":")
        if (colon > 1 && tolower(substr($0, 1, colon - 1)) == name) {
          value = substr($0, colon + 1)
          sub(/^[ \t]+/, "", value)
          sub(/[ \t]+$/, "", value)
          count++
        }
      }
      END {
        if (count == 1) print value
        else if (count > 1) print "<ambiguous " count " " name " headers>"
      }'
}

# Whether the manifest read into the file [json] is an index of linux/amd64 and linux/arm64, and of no other platform
# of linux, each an image's manifest named by its digest; else why not, in one line. The registry's content type, less
# the parameters only a header may have, has to name an index, or only say that it is JSON or bytes; a mediaType the
# manifest body itself declares has to name an index verbatim. A manifest neither names a type of is taken by what it
# holds: a single platform's holds no manifests.
index_problem() {
  local json=$1 type media_type
  type=$(manifest_header content-type)
  if [ -n "$type" ]; then
    media_type=${type%%;*}
    while [[ $media_type == *[[:blank:]] ]]; do media_type=${media_type%?}; done
    case "$media_type" in
      application/vnd.oci.image.index.v1+json | application/vnd.docker.distribution.manifest.list.v2+json) ;;
      application/json | application/octet-stream | text/plain) ;;
      *) echo "no index of several platforms, but $type" && return ;;
    esac
  fi
  # Slurped, so that an empty body, of which jq says nothing, is refused as well.
  jq -rs 'if length == 1 and (.[0] | type) == "object" then .[0] else error("no index") end
    | if has("mediaType")
        and (.mediaType != "application/vnd.oci.image.index.v1+json")
        and (.mediaType != "application/vnd.docker.distribution.manifest.list.v2+json")
      then "no index of several platforms, but "
        + (if (.mediaType | type) == "string" and (.mediaType | contains("\n") | not)
           then .mediaType else (.mediaType | tojson) end)
      elif (.manifests | type) != "array"
      then error("no manifests")
      else .manifests
        | map(select(.platform.os == "linux"))
        | (map(.platform.architecture) | sort) as $architectures
        | if $architectures != ["amd64", "arm64"]
          then "not of linux/amd64 and linux/arm64, but of [\($architectures | join(", "))]"
          else map(select(
            ((.digest | type) == "string" and (.digest | test("\\Asha256:[0-9a-f]{64}\\z"))
              and (.mediaType == "application/vnd.oci.image.manifest.v1+json"
                or .mediaType == "application/vnd.docker.distribution.manifest.v2+json")) | not))
            | .[:1][] | "its linux/\(.platform.architecture) is no image manifest with a digest: \(del(.platform) | tojson)"
          end
      end' "$json" 2>/dev/null || echo "no index: it lists no manifests"
}

# A top-level field of a Chart.yaml as it is written, less the quotes around it; fails unless the file has it once.
chart_field() {
  local file=$1 field=$2 value
  value=$(tr -d '\r' <"$file" | awk -v key="$field:" '
    index($0, key) == 1 { count++; value = substr($0, length(key) + 1) }
    END { gsub(/^[ \t]+|[ \t]+$/, "", value); print value; exit count != 1 }') || return 1
  case "$value" in
    \"*\") value=${value#\"}; value=${value%\"} ;;
    \'*\') value=${value#\'}; value=${value%\'} ;;
  esac
  printf '%s\n' "$value"
}

artifacts() {
  local version=$1 entry image registries charts digest digests problem chart field value pom package encoded ok=0
  local packages=() images=()
  is_local "$version" && fail "nothing is published for $version: build builds its images and packages its chart"
  mkdir -p "$evidence/artifacts"
  lines images platform_images "$version" || return 1
  for image in "${images[@]}"; do
    digests=()
    for entry in "${REGISTRIES[@]}"; do
      registries=${entry%%|*}
      # The headers are this read's, not the one's before.
      rm -f "$evidence/artifacts/headers.tmp"
      if ! manifest "$registries" "$image" "$version" >"$evidence/artifacts/$image.json"; then
        log "missing: $registries/$image:$version"
        ok=1
        continue
      fi
      digest=$(manifest_header docker-content-digest)
      problem=$(index_problem "$evidence/artifacts/$image.json")
      log "$registries/$image:$version ${digest:-without a digest}${problem:+: $problem}"
      [ -z "$problem" ] || ok=1
      if [[ $digest =~ ^sha256:[0-9a-f]{64}$ ]]; then
        digests+=("$digest")
      else
        log "no digest to compare: '$digest'"
        ok=1
      fi
    done
    # Bash 3.2 (macOS's) takes an empty array for an unset one: ${a[@]+...} expands it only when it has elements.
    [ "$(printf '%s\n' ${digests[@]+"${digests[@]}"} | sort -u | grep -c .)" = 1 ] ||
      { log "the registries differ for $image: ${digests[*]-none}"; ok=1; }
  done
  mkdir -p "$evidence/artifacts/charts"
  for entry in "${REGISTRIES[@]}"; do
    charts=${entry#*|}
    [ -n "$charts" ] || continue
    # A folder per version too: the run checks the previous release's chart into the same evidence after the new one's.
    chart="$evidence/artifacts/charts/${charts//[^a-z0-9]/_}/$version"
    # Pulled again into an empty folder: helm refuses to untar over a chart a run before pulled there.
    rm -rf "$chart"
    mkdir -p "$chart"
    if helm pull "$charts/wow-service" --version "$version" --untar --untardir "$chart" >/dev/null; then
      for field in version appVersion; do
        value=$(chart_field "$chart/wow-service/Chart.yaml" "$field") || value="given not once"
        log "chart $charts/wow-service $version: $field $value"
        [ "$value" = "$version" ] || { log "the chart's $field is not $version"; ok=1; }
      done
    else
      log "missing: $charts/wow-service $version"
      ok=1
    fi
  done
  for pom in wow-bom wow-api wow-runtime wow-spring-boot wow-mongo wow-elasticsearch wow-kafka; do
    if curl -fsS --retry 5 --retry-delay 2 -o /dev/null "https://repo1.maven.org/maven2/me/ahoo/wow/$pom/$version/$pom-$version.pom"; then
      log "Maven Central me.ahoo.wow:$pom:$version"
    else
      log "missing: me.ahoo.wow:$pom:$version on Maven Central"
      ok=1
    fi
  done
  lines packages npm_packages "$version" || return 1
  for package in "${packages[@]}"; do
    encoded=${package/\//%2f}
    if curl -fsS --retry 5 --retry-delay 2 -o /dev/null "https://registry.npmjs.org/$encoded/$version"; then
      log "npm $package@$version"
    else
      log "missing: $package@$version on npm"
      ok=1
    fi
  done
  rm -f "$evidence/artifacts/headers.tmp"
  return "$ok"
}

# What changed between two releases that a running deployment cannot cross, for the session that decides step 4: the
# stored formats (the stores' schemas and documents), the cluster channel and the internal port's protocol, and the
# configuration (the keys a node reads, which the metadata lists). The list is the evidence; the decision, rolling or
# restart, is the drill's to state in its report.
compare() {
  local from=$1 to=$2 out a b
  out="$evidence/compare-$(label "$from")-$(label "$to")"
  mkdir -p "$out"
  fetch "$from"
  fetch "$to"
  a=$(ref "$from")
  b=$(ref "$to")
  git -C "$root" diff --stat "$a" "$b" -- \
    ':(glob)backends/*/src/main/**' ':(glob)core/spi/src/main/**' >"$out/stores.txt"
  git -C "$root" diff --stat "$a" "$b" -- \
    ':(glob)core/runtime/src/main/kotlin/me/ahoo/wow/runtime/cluster/**' ':(glob)edge/http/src/main/**/internal/**' \
    >"$out/channel.txt"
  git -C "$root" diff "$a" "$b" -- \
    'host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json' \
    'host/spring-boot/src/main/resources/META-INF/additional-spring-configuration-metadata.json' >"$out/configuration.diff"
  # What a deployment of the two runs on: the chart, deploy/'s values and images, the drill's platform of the GA run.
  git -C "$root" diff "$a" "$b" -- deploy .github/ga-e2e/gateway .github/ga-e2e/backends >"$out/deployment.diff"
  git -C "$root" log --oneline "$a..$b" >"$out/commits.txt"
  log "compare $from..$to: $(wc -l <"$out/commits.txt" | tr -d ' ') commits; stores, channel, configuration and deployment in $out"
}

# A version's source in this repository: a release's tag, or a commit (fetched by its SHA when it is not here yet).
fetch() {
  local version=$1
  if is_local "$version"; then
    git -C "$root" cat-file -e "$version^{commit}" 2>/dev/null || git -C "$root" fetch -q origin "$version"
  else
    git -C "$root" fetch -q origin "refs/tags/v$version:refs/tags/v$version"
  fi
}

# The version's source, in a worktree of its own, never this checkout: a release's at its tag, a commit's at it.
checkout() {
  local version=$1 dir
  dir="$sources/$(label "$version")"
  if [ ! -d "$dir/.git" ] && [ ! -f "$dir/.git" ]; then
    fetch "$version"
    git -C "$root" worktree add --detach "$dir" "$(ref "$version")" >/dev/null
  fi
  echo "$dir"
}

# The chart a version installs, unpacked: a release's as step 0 pulled and checked it from the chart's registry
# (artifacts), a commit's as build packaged it from its source (local_chart).
chart_dir() {
  local version=$1 registry=${CHART%/wow-service}
  if is_local "$version"; then
    echo "$evidence/artifacts/charts/local/$(label "$version")/wow-service"
  else
    echo "$evidence/artifacts/charts/${registry//[^a-z0-9]/_}/$version/wow-service"
  fi
}

# A commit's chart, deploy/helm/wow-service of its source packaged with its label as the version and the appVersion,
# as chart-deploy.yml packages a release's with the release's version; unpacked beside the package, as a release's.
local_chart() {
  local version=$1 src=$2 name dir
  name=$(label "$version")
  dir="$evidence/artifacts/charts/local/$name"
  rm -rf "$dir"
  mkdir -p "$dir"
  helm package "$src/deploy/helm/wow-service" --version "$name" --app-version "$name" -d "$dir" >/dev/null
  tar -xzf "$dir/wow-service-$name.tgz" -C "$dir"
  log "chart wow-service $name packaged from ${src#"$root"/} at $version"
}

# The eShop's five servers built from the release's source against the Wow its version published on Maven Central
# (eshop-build.sh), their images built with deploy/'s Dockerfiles and loaded into every node; and the values every
# service's build generates (generateWowHelmValues), the platform's three from the release's source as it is.
build() {
  local version=$1 src name entry project module tag tasks=()
  src=$(checkout "$version")
  tag=$(label "$version")
  [ -x "$here/eshop-build.sh" ] || fail "eshop-build.sh is missing: the eShop's build against the published Wow"
  "$here/eshop-build.sh" "$src" "$version"
  for name in "${ESHOP[@]}"; do
    entry=$(entry "$name")
    module=${entry##*|}
    docker build -q -f "$src/deploy/$name/Dockerfile" -t "wow-$name-server:$tag" "$src/$module"
  done
  for name in ops view-store analytics-catalog; do
    entry=$(entry "$name")
    project=$(cut -d'|' -f2 <<<"$entry")
    tasks+=("$project:generateWowHelmValues")
  done
  "$src/gradlew" -p "$src" --quiet "${tasks[@]}"
  if is_local "$version"; then
    local_images "$version" "$src"
    local_chart "$version" "$src"
  fi
  load "$version"
}

# A commit's images of the platform's three, as image-deploy.yml builds a release's: the console a server serves from
# its distribution's ui/, the server's installDist, then the image from its folder, for this machine's platform alone.
local_images() {
  local version=$1 src=$2 tag name entry project module
  tag=$(label "$version")
  (cd "$src" && pnpm install --frozen-lockfile --silent &&
    pnpm --filter "wow-ops-console..." --filter "wow-analytics-catalog-console..." build >/dev/null)
  for name in ops view-store analytics-catalog; do
    entry=$(entry "$name")
    project=$(cut -d'|' -f2 <<<"$entry")
    module=${entry##*|}
    "$src/gradlew" -p "$src" --quiet "$project:installDist"
    docker build -q -t "wow-$name-server:$tag" "$src/$module"
  done
}

# A version's images the drill built, into every node of the cluster (a cluster made again needs them again): the
# eShop's five, and for a commit the platform's three too.
load() {
  local version=$1 tag name
  tag=$(label "$version")
  for name in "${ESHOP[@]}"; do
    kind load docker-image --name "$cluster" "wow-$name-server:$tag"
  done
  if is_local "$version"; then
    for name in ops view-store analytics-catalog; do
      kind load docker-image --name "$cluster" "wow-$name-server:$tag"
    done
  fi
}

# One service: a release of the published chart with, in order, the values its build generated, deploy/'s, and the
# drill's (values/<service>.yaml); an eShop service takes the image the drill built for the version.
service() {
  local name=$1 version=$2 args=()
  shift 2
  lines args service_args "$name" "$version"
  # Any further argument is helm's, after the drill's values (--set replicas=0, say).
  helm --kube-context "kind-$cluster" -n "$namespace" upgrade --install "$name" "${args[@]}" "$@"
}

# The lines a command prints, into the array named [into], one element each (Bash 3.2 has no mapfile). The command runs
# in a command substitution, where errexit is off: it stops the caller only by exiting non-zero (a fail there is
# followed by `|| exit 1`), and then this one's status does.
lines() {
  local into=$1 out line
  shift
  out=$("$@") || return
  eval "$into=()"
  while IFS= read -r line; do eval "$into+=(\"\$line\")"; done <<<"$out"
}

# A service's chart and values, in order, as `helm upgrade --install <name>` and `helm template <name>` take them, one
# per line: the values its build generated, deploy/'s, the workaround where the chart needs it, the drill's
# (values/<service>.yaml), and the image a version the drill built runs.
service_args() {
  local name=$1 version=$2 src entry module tag chart values=()
  src="$sources/$(label "$version")"
  tag=$(label "$version")
  entry=$(entry "$name")
  module=${entry##*|}
  values+=(-f "$src/$module/build/wow/helm/values.yaml" -f "$src/deploy/$name/values.yaml")
  # The drill's workaround for the OpenTelemetry agent's init container (values/pod-security-workaround.yaml), only for a
  # chart that names no user: a chart setting podSecurityContext.runAsUser is proved by its own default. Read from the
  # chart installed: a release's as step 0 checked it (artifacts), a commit's as build packaged it. This runs in a
  # command substitution (lines), so the guard exits.
  local chart_values
  chart_values="$(chart_dir "$version")/values.yaml"
  [ -f "$chart_values" ] || fail "no chart of $version at $chart_values: run \`artifacts $version\` (a release) or \`build $version\` (a commit) first" ||
    exit 1
  if awk '/^podSecurityContext:/ { inside = 1; next } /^[^[:space:]#]/ { inside = 0 }
    inside && /^[[:space:]]+runAsUser:/ { found = 1 } END { exit !found }' "$chart_values"; then
    log "$name $version: the chart sets podSecurityContext.runAsUser; no workaround"
  else
    log "$name $version: the chart sets no podSecurityContext.runAsUser; the install takes values/pod-security-workaround.yaml"
    values+=(-f "$here/values/pod-security-workaround.yaml")
  fi
  [ ! -f "$here/values/$name.yaml" ] || values+=(-f "$here/values/$name.yaml")
  if is_eshop "$name"; then
    values+=(--set "image.tag=$tag")
  elif is_local "$version"; then
    # The platform's three of a commit run the images build built and loaded, not a registry's.
    values+=(--set "image.repository=wow-$name-server" --set "image.tag=$tag")
  fi
  if is_local "$version"; then
    chart="$evidence/artifacts/charts/local/$tag/wow-service-$tag.tgz"
    printf '%s\n' "$chart"
  else
    printf '%s\n' "$CHART" --version "$version"
  fi
  printf '%s\n' "${values[@]}"
}

# Every service's release as the drill installs it, rendered (helm template, the schema's checks included) into
# evidence/render/<version>/<service>.yaml, and the platform's base (kubectl kustomize): what can be proven of an install
# without a cluster. The values must have been generated (build).
render() {
  local version=$1 out name entry
  out="$evidence/render/$(label "$version")"
  mkdir -p "$out"
  local args=()
  for entry in "${SERVICES[@]}"; do
    name=${entry%%|*}
    lines args service_args "$name" "$version"
    helm template "$name" "${args[@]}" -n "$namespace" >"$out/$name.yaml" ||
      fail "the release of $name at $version does not render"
    log "$name $version: $(grep -c '^kind:' "$out/$name.yaml") objects rendered"
  done
  "$kubectl" kustomize "$here/platform" >"$out/platform.yaml"
  log "platform: $(grep -c '^kind:' "$out/platform.yaml") objects rendered"
}

install() {
  local version=$1 wave name
  for wave in "${WAVES[@]}"; do
    for name in $wave; do service "$name" "$version" >/dev/null; done
    for name in $wave; do k rollout status "deployment/$name-service" --timeout=900s; done
  done
  k get pods -o wide
}

upgrade() {
  local from=$1 to=$2 mode=$3
  case "$mode" in
    rolling) under_load upgrade PT60S roll "$from" "$to" ;;
    restart) under_load restart PT60S roll_restart ;;
    *) fail "upgrade mode: rolling or restart" ;;
  esac
  log "step 4 was a $mode (from $from to $to): $evidence/compare-$(label "$from")-$(label "$to") holds why"
}

# The upgrade by the documented quiesce steps, not under load, as the rehearsal against main ran it from beta.21:
# Operate › Upgrades, "Published streams on Kafka", for every service at once, since every eShop service publishes and
# consumes, and the CoSec order of "From a 10.0.0 pre-release". Then the services in their waves, and the gateway last:
#   1. the commands stopped: the gateway scaled to none, so no caller reaches a service (the services' own schedules
#      and timers still fire: step 2 waits for what they send too);
#   2. every subscription caught up with nothing parked, read from the metrics the page names (caught_up);
#   3. every state topic with fewer partitions than the log's given that many (topics);
#   4. CoSec's stored patterns checked with the new version's cosec-migrate while the old gateway still runs
#      (patterns);
#   5. the catalog's Elasticsearch indices that the old version created deleted, as Operate › Elasticsearch says of an
#      index an earlier pre-release created, with the catalog's nodes stopped by its release (search_indices);
#   6. the services upgraded, wave by wave, each until its rollout is done; then the gateway, on the new version's
#      image, and every subscription caught up again; what the catalog's search then holds is logged.
quiesce() {
  local from=$1 to=$2 wave name
  log "quiesce $from -> $to: 1. the commands stopped, the gateway scaled to none"
  k scale deployment/cosec-gateway --replicas=0
  k wait --for=delete pod -l app.kubernetes.io/name=cosec-gateway --timeout=300s
  log "quiesce: 2. every subscription caught up, nothing parked"
  caught_up 900 "${CAUGHT_UP_TOPIC_PARTITIONS:-$LOG_PARTITIONS}"
  log "quiesce: 3. the state topics given the log's partitions"
  topics
  log "quiesce: 4. CoSec's stored patterns checked with $to's cosec-migrate"
  patterns "$to"
  log "quiesce: 5. the catalog's Elasticsearch indices of $from deleted, its nodes stopped"
  # Through its release, which owns the replicas (the chart is applied server-side): a kubectl scale would take them over,
  # and the upgrade that follows would conflict with it.
  service eshop-catalog "$from" --set replicas=0 >/dev/null
  k wait --for=delete pod -l app.kubernetes.io/name=eshop-catalog-service --timeout=600s
  search_indices
  log "quiesce: 6. the services upgraded to $to, wave by wave, then the gateway"
  for wave in "${WAVES[@]}"; do
    for name in $wave; do
      # The catalog, stopped for step 5, starts again at the new version with its values' nodes.
      service "$name" "$to" >/dev/null
      k rollout status "deployment/$name-service" --timeout=900s
    done
  done
  documents_upgrade "$from" "$to"
  gateway "$to"
  # Every topic has the log's partitions by now, whatever step 2 asked of them.
  caught_up 900
  # What the catalog's search holds after the delete. In the rehearsal the snapshot copy was back behind its alias by
  # itself, and the events index was not created again (#7097); the functional suite that follows lists every product
  # and its events from Elasticsearch. The cluster test's search-rebuild (the snapshot rebuild through the gateway) is
  # not run here: the GA run's gateway documents grant no policy for it, and answer it 403.
  search_layout
  log "quiesce done: $from -> $to; the commands may come again"
}

# Every subscription of every service (SERVICES) caught up, as Operate › Upgrades' step 2 reads it: for each partition
# wow.subscription.backlog 0 and wow.subscription.progress 1, and wow.subscription.parked.aggregates 0, over the last
# minute, from Prometheus. What is not reported has not caught up (not_caught_up). Waits at most [bound] seconds; each
# read is logged. A subscription of another context's topic must report [topic_partitions] partitions, the log's number
# (LOG_PARTITIONS) unless given: only quiesce's step 2, before topics gives every topic the log's, asks for fewer. Its
# settings:
#   CAUGHT_UP_SUBSCRIPTIONS  the subscriptions that must report, as <service>/<subscription>, besides each service's own
#                            wow.snapshot and those any metric names
#   CAUGHT_UP_TOPIC_PARTITIONS  the partitions of the topics before quiesce's step 3: LOG_PARTITIONS
#   CAUGHT_UP_COLLECTOR_INSTANCE  the collector's target in Prometheus: otel-collector:8889
#   CAUGHT_UP_CONNECT_WAIT, CAUGHT_UP_POLL_INTERVAL  the seconds before the first read (3) and between two (15)
caught_up() {
  local bound=$1 topic_partitions=${2:-$LOG_PARTITIONS}
  local forward deadline services="" entry behind="nothing was read" status=1
  [[ $topic_partitions =~ ^[1-9][0-9]{0,8}$ ]] ||
    fail "CAUGHT_UP_TOPIC_PARTITIONS must be a positive integer, got '$topic_partitions'" || return 1
  [[ $LOG_PARTITIONS =~ ^[1-9][0-9]{0,8}$ ]] ||
    fail "LOG_PARTITIONS must be a positive integer, got '$LOG_PARTITIONS'" || return 1
  for entry in "${SERVICES[@]}"; do services="$services ${entry%%|*}-service"; done
  "$kubectl" --context "kind-$cluster" -n "$namespace" port-forward service/prometheus 19090:9090 >/dev/null 2>&1 &
  forward=$!
  sleep "${CAUGHT_UP_CONNECT_WAIT:-3}"
  deadline=$(($(date +%s) + bound))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    behind=$(not_caught_up "$services" "$topic_partitions" 2>&1) || behind="Prometheus gave no answer to go by: $behind"
    if [ -z "$behind" ]; then
      status=0
      break
    fi
    log "not caught up, $(grep -c . <<<"$behind") missing or behind: $(head -5 <<<"$behind" | paste -s -d ';' -)"
    sleep "${CAUGHT_UP_POLL_INTERVAL:-15}"
  done
  kill "$forward" 2>/dev/null || true
  [ "$status" = 0 ] || fail "the subscriptions did not catch up within ${bound}s:"$'\n'"$behind" || return 1
  log "caught up: every partition of every subscription at backlog 0 and progress 1, nothing parked, of ${services# }"
}

# What is missing or behind, a line each; nothing once all has caught up. Fails when an answer of Prometheus is not one.
# A series counts when it was there in the last minute, with its worst value in it. The collector Prometheus reads
# every node's meters from must have been up. A running subscription is one name in one group (a context's log, a topic,
# a command intake) at one incarnation of the topic it reads, of one service: each that reports one of the three metrics
# must report all of them, backlog and progress in every partition, and none stands in for another. wow.snapshot of each
# of [services] and each of CAUGHT_UP_SUBSCRIPTIONS must be among them. A log's group reads no topic: its incarnation is
# empty, which Prometheus gives back as no label. What only a ledger holds (the lost accepted commands, the timers'
# sends, the skips of the access walk and of the snapshots' rewrites) runs in no partition, so it reports parked alone,
# which must be 0 all the same. A topic's group must report [topic_partitions] partitions, any other the log's.
not_caught_up() {
  local services=$1 topic_partitions=${2:-$LOG_PARTITIONS} up backlog progress parked
  [[ $topic_partitions =~ ^[1-9][0-9]{0,8}$ ]] || { echo "invalid topic_partitions: '$topic_partitions'" >&2; return 1; }
  [[ $LOG_PARTITIONS =~ ^[1-9][0-9]{0,8}$ ]] || { echo "invalid LOG_PARTITIONS: '$LOG_PARTITIONS'" >&2; return 1; }
  up=$(prom_query 'min_over_time(up{job="otel-collector"}[1m])') || return 1
  backlog=$(prom_query 'max_over_time({__name__=~"wow_subscription_backlog(_ratio)?"}[1m])') || return 1
  progress=$(prom_query 'min_over_time({__name__=~"wow_subscription_progress(_ratio)?"}[1m])') || return 1
  parked=$(prom_query 'max_over_time({__name__=~"wow_subscription_parked_aggregates(_ratio)?"}[1m])') || return 1
  printf '%s\n' "$up" "$backlog" "$progress" "$parked" |
    jq -rs --arg services "$services" --arg subscriptions "${CAUGHT_UP_SUBSCRIPTIONS:-}" \
      --arg collector "${CAUGHT_UP_COLLECTOR_INSTANCE:-otel-collector:8889}" \
      --argjson partitions "$LOG_PARTITIONS" --argjson topic_partitions "$topic_partitions" '
      ["backlog", "progress", "parked"] as $metrics
      | {backlog: 0, progress: 1, parked: 0} as $wanted
      | def words: [splits("\\s+") | select(. != "")];
        def series: if .status == "success" and (.data.result | type) == "array" then .data.result[]
          else error("no result in \(tojson[:200])") end
          | .value[1] = (.value[1] | tonumber);
        def running: {service: (.service_name // ""), subscription: (.wow_subscription // ""),
          group: (.wow_group // ""), incarnation: (.wow_incarnation // "")};
        def named: .service != "" and .subscription != "" and .group != ""
          and (.incarnation != "" or (.group | test("^(topic|intake):") | not));
        def shown: "\(.service)/\(.subscription) (\(.group)\(if .incarnation == "" then "" else "#" + .incarnation end))";
        def reports: if test("^wow\\.(commands\\.accepted|timers\\.sends|access\\.walk|snapshot\\.rewrite(:.+)?)$")
          then ["parked"] else $metrics end;
      if length != 4 then error("\(length) answers to 4 queries") else . end
      | [.[0] | series] as $up
      | [range(3) as $n | .[$n + 1] | series | {of: $metrics[$n], metric, value: .value[1], by: (.metric | running)}]
        as $all
      | ($all | map(select(.by | named))) as $reported
      | if any($up[]; .metric.instance == $collector) then empty
          else "up of the otel-collector target \($collector) is missing" end,
        ($up[] | select(.value[1] != 1) | "the otel-collector target \(.metric.instance // "") was down"),
        ($all[] | select(.by | named | not)
          | "a series of \(.of) names no service, subscription, group or incarnation: \(.metric | tojson)"),
        ((($services | words | map("\(.)/wow.snapshot")) + ($subscriptions | words)
            - ($reported | map("\(.by.service)/\(.by.subscription)")) | unique)[] as $missing
          | $missing | sub("^[^/]*/"; "") | reports[] | "\(.) of \($missing) is missing"),
        ($reported | group_by(.by)[] | .[0].by as $by | . as $of | $by.subscription | reports[] as $metric
          | [$of[] | select(.of == $metric) | .metric.wow_partition] as $in
          | if $in == [] then "\($metric) of \($by | shown) is missing"
            elif $metric == "parked" then empty
            else (if $by.group | startswith("topic:") then $topic_partitions else $partitions end) as $count
              | [range($count) | tostring] - $in
              | select(. != [])
              | "\($metric) of \($by | shown) is missing in \(length) of \($count) partitions, \(.[:5] | join(", "))"
            end),
        ($reported | map(select(.value != $wanted[.of])) | group_by([.of, .by])[]
          | "\(.[0].of) of \(.[0].by | shown) is not \($wanted[.[0].of]) in \(length) series, "
            + "\(map(.value) | "\(min) to \(max)")")'
}

# The answer of Prometheus to an instant query, through caught_up's port-forward, as it gives it.
prom_query() {
  curl -fsS "http://127.0.0.1:19090/api/v1/query" --data-urlencode "query=$1"
}

# Operate › Upgrades' step 3: every state and receipts topic with fewer partitions than the log's (LOG_PARTITIONS) given
# that many, nothing being published. Each topic's count is logged as Kafka describes it, after an alter once more: a
# topic nobody could list, count or alter stops the upgrade.
topics() {
  local listed owned topic count
  listed=$(kafka_topics --list) || fail "Kafka did not list its topics" || return 1
  owned=$(grep -E '^wow\..*\.(state|receipts)$' <<<"$listed") ||
    fail "no state or receipts topic among Kafka's: $(paste -s -d ' ' - <<<"$listed")" || return 1
  for topic in $owned; do
    count=$(topic_partitions "$topic") || return 1
    log "topic $topic: $count partitions"
    [ "$count" -lt "$LOG_PARTITIONS" ] || continue
    kafka_topics --alter --topic "$topic" --partitions "$LOG_PARTITIONS" ||
      fail "topic $topic was not altered to $LOG_PARTITIONS partitions" || return 1
    count=$(topic_partitions "$topic") || return 1
    [ "$count" -ge "$LOG_PARTITIONS" ] ||
      fail "topic $topic was altered to $LOG_PARTITIONS partitions, and has $count" || return 1
    log "topic $topic: altered to $count partitions"
  done
}

# How many partitions Kafka describes [topic] with; fails when it does not say so exactly once, in a number that a shell
# can compare.
topic_partitions() {
  local topic=$1 described count
  described=$(kafka_topics --describe --topic "$topic") || fail "Kafka did not describe the topic $topic" || return 1
  # The topic's own line: --topic takes a pattern, whose dots match any character.
  count=$(awk -v topic="$topic" '$1 == "Topic:" && $2 == topic {
    for (field = 3; field < NF; field++) if ($field == "PartitionCount:") print $(field + 1) }' <<<"$described")
  [[ $count =~ ^[1-9][0-9]{0,8}$ ]] ||
    fail "Kafka describes the topic $topic without one partition count: $described" || return 1
  echo "$count"
}

# kafka-topics.sh on the first broker.
kafka_topics() {
  k exec kafka-0 -- /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 "$@"
}

# CoSec's own step before an upgrade onto 8.0.0-beta.9 ("Check the stored patterns first"): the new version's
# cosec-migrate check-patterns over the gateway's Redis, which only reads. Its report goes to evidence/patterns.txt; a
# pattern it names stops the upgrade.
patterns() {
  local version=$1 src forward status=0
  src=$(checkout "$version")
  "$kubectl" --context "kind-$cluster" -n "$namespace" port-forward service/redis 16379:6379 >/dev/null 2>&1 &
  forward=$!
  for _ in $(seq 1 30); do
    if (exec 3<>/dev/tcp/127.0.0.1/16379) 2>/dev/null; then break; fi
    sleep 1
  done
  "$src/gradlew" -p "$src" --quiet :eshop-e2e:cosecMigrate --args="check-patterns --to-redis redis://127.0.0.1:16379" \
    >"$evidence/patterns.txt" 2>&1 || status=$?
  kill "$forward" 2>/dev/null || true
  cat "$evidence/patterns.txt" >&2
  [ "$status" = 0 ] || fail "cosec-migrate check-patterns ($status): $evidence/patterns.txt"
}

# The catalog's indices on Elasticsearch that are not an alias's (an earlier pre-release created each under the name
# the store now reads through an alias), deleted: Operate › Elasticsearch, "An index an earlier pre-release created",
# says the store refuses one and to delete and rebuild it. The catalog's nodes are stopped first. What each held is
# listed before, for the evidence.
search_indices() {
  local indices aliased index
  search_layout
  indices=$(es 'http://localhost:9200/_cat/indices/eshop*?h=index' | sort)
  aliased=$(es 'http://localhost:9200/_cat/aliases/eshop*?h=index' | sort -u)
  for index in $indices; do
    if grep -qx "$index" <<<"$aliased"; then
      log "index $index is behind an alias: kept"
    else
      log "index $index is no alias's: deleted"
      es -X DELETE "http://localhost:9200/$index" >/dev/null
    fi
  done
}

# curl on Elasticsearch as its elastic user, from inside its first node, whose environment holds the password.
es() {
  # shellcheck disable=SC2016 # expanded by the shell in the pod
  k exec elasticsearch-0 -c elasticsearch -- sh -c 'curl -fsS -u "elastic:$ELASTIC_PASSWORD" "$@"' _ "$@"
}

# The catalog's indices, their documents and their aliases, for the evidence; each index's documents as a search counts
# them (_count, not _cat's last refresh); and the checkpoints of the catalog's Elasticsearch sinks, where the events
# index would be filled from (#7097: an events index cannot be filled again from the log).
search_layout() {
  local index
  es 'http://localhost:9200/_cat/indices/eshop*?v&s=index&h=index,docs.count,store.size' >&2
  es 'http://localhost:9200/_cat/aliases/eshop*?v&s=alias&h=alias,index,is_write_index' >&2
  for index in eshop_wow_snapshot__eshop_catalog__product eshop_wow_events__eshop_catalog__product; do
    log "$index: $(es "http://localhost:9200/$index/_count" 2>&1)"
  done
  mongo 'db.getSiblingDB("eshop_catalog").wow_checkpoint.find().toArray()
    .filter(c => JSON.stringify(c).includes("elasticsearch-sink") || JSON.stringify(c).includes("wow.snapshot:search"))
    .forEach(c => print(EJSON.stringify(c)))' >&2 || log "the catalog's sink checkpoints could not be read"
}

# The rolling upgrade itself: each wave's services upgraded to the release's chart and images, one service at a time,
# each until its rollout is done (maxSurge 1, maxUnavailable 0: the old pods end once the new are ready), then any
# added or changed gateway documents and the gateway at the new version.
roll() {
  local from=$1 to=$2 wave name
  for wave in "${WAVES[@]}"; do
    for name in $wave; do
      service "$name" "$to" >/dev/null
      k rollout status "deployment/$name-service" --timeout=900s
    done
  done
  documents_upgrade "$from" "$to"
  gateway "$to"
}

# The same version, rolled: a fresh install of the new release cannot take its rolling upgrade, so the rolling
# mechanics are exercised by a restart of every service, wave by wave.
roll_restart() {
  local wave name
  for wave in "${WAVES[@]}"; do
    for name in $wave; do
      k rollout restart "deployment/$name-service"
      k rollout status "deployment/$name-service" --timeout=900s
    done
  done
}

# A fresh install of a release on empty stores, when the upgrade cannot cross from the one before (step 4, restart): the
# cluster made again, with its stores' volumes, the run's secrets, the platform, the version's images and the release.
fresh() {
  local version=$1
  teardown
  cluster
  secrets
  platform "$version"
  load "$version"
  install "$version"
}
