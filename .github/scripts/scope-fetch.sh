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
# Fetches only the commits and trees the `scope` job in ci.yml needs after a
# shallow checkout (`fetch-depth: 1`, `fetch-tags: false`, `persist-credentials: false`),
# avoiding full-history downloads (`fetch-depth: 0`, #11488).
#
# - Empty or all-zero BASE_SHA (workflow_dispatch, first push of a new branch): exits 0.
# - pull_request: fetches BASE_SHA at depth 1 with blobs (delta-negotiated against HEAD)
#   so `git worktree add "$RUNNER_TEMP/base" "$BASE_SHA"` runs completely offline later,
#   then progressively deepens BASE_SHA and HEAD_SHA with `--filter=blob:none --no-tags`
#   until `git merge-base "$BASE_SHA" "$HEAD_SHA"` is unshadowed by any shallow boundary
#   and both trees are local (falling back to full blobless history of those two commits).
# - push: progressively deepens BASE_SHA and HEAD_SHA with `--filter=blob:none --no-tags`
#   until `git merge-base "$BASE_SHA" "$HEAD_SHA"` is unshadowed and both trees are local.
set -euo pipefail

EVENT_NAME="${EVENT_NAME:-}"
BASE_SHA="${BASE_SHA:-}"
HEAD_SHA="${HEAD_SHA:-}"
REMOTE="${REMOTE:-origin}"
DEPTHS="${SCOPE_FETCH_DEPTHS:-100 500}"
FETCH_ATTEMPTS="${SCOPE_FETCH_ATTEMPTS:-3}"
FETCH_BACKOFF="${SCOPE_FETCH_BACKOFF_SECONDS:-2}"

if [ -z "$BASE_SHA" ] || [[ "$BASE_SHA" =~ ^0+$ ]] || [ -z "$HEAD_SHA" ]; then
  exit 0
fi

# Authenticate only against the configured GitHub server when a token is provided,
# passing the header via Git's env config (never written to .git/config or argv),
# and retry transient network failures with linear backoff.
git_fetch() {
  local server_url="${GITHUB_SERVER_URL:-https://github.com}"
  server_url="${server_url%/}"
  local remote_url
  remote_url="$(git remote get-url "$REMOTE")"
  local use_auth=false
  local auth=""
  if [ -n "${GITHUB_TOKEN:-}" ] && [[ "$remote_url" == "${server_url}/"* ]]; then
    auth="$(printf 'x-access-token:%s' "$GITHUB_TOKEN" | base64 | tr -d '\r\n')"
    if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
      printf '::add-mask::%s\n' "$auth"
    fi
    use_auth=true
  fi

  local attempt=1
  local rc=0
  while [ "$attempt" -le "$FETCH_ATTEMPTS" ]; do
    rc=0
    if [ "$use_auth" = "true" ]; then
      GIT_CONFIG_COUNT=1 \
        GIT_CONFIG_KEY_0="http.${server_url}/.extraheader" \
        GIT_CONFIG_VALUE_0="AUTHORIZATION: basic ${auth}" \
        git fetch --no-tags "$@" || rc=$?
    else
      git fetch --no-tags "$@" || rc=$?
    fi
    if [ "$rc" -eq 0 ]; then
      return 0
    fi
    if [ "$attempt" -lt "$FETCH_ATTEMPTS" ]; then
      local delay=$((FETCH_BACKOFF * attempt))
      echo "git fetch attempt ${attempt}/${FETCH_ATTEMPTS} failed (exit ${rc}); retrying in ${delay}s" >&2
      if [ "$delay" -gt 0 ]; then
        sleep "$delay"
      fi
    fi
    attempt=$((attempt + 1))
  done
  return "$rc"
}

# On pull_request, the next step checks out BASE_SHA into a detached worktree
# (`git worktree add --quiet --detach "$RUNNER_TEMP/base" "$BASE_SHA"`).
# Fetching BASE_SHA at depth 1 without a blob filter negotiates against HEAD
# (which already shares nearly all blobs with BASE_SHA) and transfers only the
# changed blobs so the worktree checkout runs completely offline.
if [ "$EVENT_NAME" = "pull_request" ]; then
  git_fetch --depth=1 "$REMOTE" "$BASE_SHA"
fi

# Check whether merge-base is resolved, both the merge-base and HEAD_SHA trees are local,
# and no shallow boundary in `BASE_SHA HEAD_SHA --not mb` can hide a newer common ancestor.
has_diff_inputs() {
  local mb shallow_file commits
  mb="$(git merge-base "$BASE_SHA" "$HEAD_SHA" 2>/dev/null)" || return 1
  git cat-file -e "${mb}^{tree}" 2>/dev/null && git cat-file -e "${HEAD_SHA}^{tree}" 2>/dev/null || return 1
  shallow_file="$(git rev-parse --git-path shallow)"
  if [ -s "$shallow_file" ]; then
    commits="$(git rev-list "$BASE_SHA" "$HEAD_SHA" --not "$mb")" || return 1
    if [ -n "$commits" ] && printf '%s\n' "$commits" | grep -Fxf "$shallow_file" >/dev/null; then
      return 1
    fi
  fi
}

if has_diff_inputs; then
  exit 0
fi

targets=("$BASE_SHA")
if [ "$HEAD_SHA" != "$BASE_SHA" ]; then
  targets+=("$HEAD_SHA")
fi

IFS=' ' read -r -a depth_list <<< "$DEPTHS"
for depth in "${depth_list[@]}"; do
  [ -n "$depth" ] || continue
  git_fetch --filter=blob:none --depth="$depth" "$REMOTE" "${targets[@]}"
  if has_diff_inputs; then
    exit 0
  fi
done

# Deep divergence beyond the shallow steps: deepen only the requested commits to full
# commit+tree history (still blobless and tagless; 2147483647 is Git's INFINITE_DEPTH).
git_fetch --filter=blob:none --depth=2147483647 "$REMOTE" "${targets[@]}"

if ! has_diff_inputs; then
  echo "Failed to resolve merge-base between ${BASE_SHA} and ${HEAD_SHA}" >&2
  exit 1
fi
