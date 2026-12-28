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

# Keeps a CI job's Gradle build outputs (caches/build-cache-1) to what its last build used.
#   mark   after the restore, before the first build: records the entries and the time.
#   stage  after the last build: prunes, and writes `changed=true|false` to $GITHUB_OUTPUT.
# Neither fails a build: on any trouble it warns and keeps more, or saves nothing.
# The setup-gradle steps that save this build's Gradle home in ci.yml exclude caches/build-cache-1, so the
# gradle-build-v1 caches alone hold its entries.
set -uo pipefail

home="${GRADLE_USER_HOME:-$HOME/.gradle}"
cache="$home/caches/build-cache-1"
work="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/gradle-build-outputs"
prune="$(cd "$(dirname "${BASH_SOURCE[0]}")/../gradle" && pwd)/prune-build-cache.init.gradle"

warn() { echo "::warning title=Gradle build outputs::$*"; }

entries() {
  find "$cache" -maxdepth 1 -type f 2>/dev/null | sed 's|.*/||' | { grep -E '^[0-9a-f]{32}$' || true; } | LC_ALL=C sort
}

# An empty project of its own: the repository's build would configure every module and use its remote cache.
empty_build() {
  mkdir -p "$work/project" || return
  printf "rootProject.name = 'gradle-build-outputs'\n" >"$work/project/settings.gradle" || return
  printf "tasks.register('noop')\n" >"$work/project/build.gradle" || return
  ./gradlew -p "$work/project" "$@" --no-daemon --no-scan --build-cache \
    -DGRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE=true noop
}

mark() {
  mkdir -p "$work" || return
  # Gradle dates a file it has no record of by its journal's creation, so the journal must be older than the mark.
  if [ ! -f "$home/caches/journal-1/file-access.properties" ]; then
    empty_build || warn "the journal was not created, so unused outputs will be kept."
  fi
  entries >"$work/before"
  # Whole seconds: after the sleep, the truncated time is still later than the journal.
  sleep 1
  echo "$(date +%s)000" >"$work/since"
}

stage() {
  local changed=false stopped=true since found
  since="$(cat "$work/since" 2>/dev/null)"
  if [ -z "$since" ]; then
    warn "the build's start was not marked, so nothing is saved."
  else
    # Stopping the daemon writes its record of used entries; without it, used entries would look unused.
    ./gradlew --stop >/dev/null 2>&1 || stopped=false
    found="$(entries)"
    if [ "$stopped" = false ]; then
      warn "the Gradle daemon did not stop, so unused outputs are kept."
    elif [ "${JOB_STATUS:-}" = success ] && [ -n "$found" ]; then
      # A failed job did not reach every entry it needs, so only a successful one prunes.
      empty_build -I "$prune" "-Dwow.build-cache.since=$since" || warn "pruning failed, so unused outputs are kept."
      ./gradlew --stop >/dev/null 2>&1 || true
    fi
    if [ "$stopped" = true ]; then rm -f "$cache"/*.lock; fi
    entries >"$work/after"
    if [ -s "$work/after" ]; then
      if [ -z "${RESTORED_KEY:-}" ] || ! cmp -s "$work/before" "$work/after"; then changed=true; fi
    elif [ -n "$found" ]; then
      warn "pruning left no outputs, so nothing is saved."
    fi
  fi
  echo "changed=$changed" >>"${GITHUB_OUTPUT:-/dev/stdout}"
}

case "${1:-}" in
  mark) mark || warn "the build's start could not be marked." ;;
  stage) stage ;;
  *) echo "usage: gradle-build-outputs.sh mark|stage" >&2; exit 2 ;;
esac
exit 0
