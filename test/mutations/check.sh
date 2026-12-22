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
# Shows that a suite notices the defect it is there for. Each <issue>.patch puts one fixed defect back at HEAD in a few
# lines; its first lines name
#   Suite:      the command that runs the suite, from the repository's root
#   Invariant:  the invariant the suite must find broken
#   Output:     what the suite prints as it does, word for word: one that fails without it, on a build that broke, say,
#               has shown nothing
# This script applies each patch in a temporary worktree of HEAD, runs its suite there and requires that failure.
#
#   test/mutations/check.sh [<issue>...]    every patch, or those named
#
# It is run by hand, never in CI: in the pull request that adds a suite, and before and after a refactor of code a patch
# touches. A patch that no longer applies is rewritten in that pull request, or deleted with its reason.
set -euo pipefail

MUTATIONS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$MUTATIONS/../.." && pwd)"
WORK="$(mktemp -d)"
TREE="$WORK/tree"
# The logs stay where a patch was missed.
finish() {
  local code=$?
  git -C "$ROOT" worktree remove --force "$TREE" || true
  [ "$code" != 0 ] || rm -rf "$WORK"
}
trap finish EXIT

log() { echo "[mutations] $*" >&2; }
# header PATCH NAME: the value of the header line NAME of PATCH.
header() {
  local value
  value="$(sed -n "/^diff /q; s/^$2: *//p" "$1")"
  [ -n "$value" ] || { log "$1 has no line $2:"; exit 2; }
  echo "$value"
}

if [ "$#" = 0 ]; then
  patches=("$MUTATIONS"/*.patch)
else
  patches=("${@/#/$MUTATIONS/}")
  patches=("${patches[@]/%/.patch}")
fi
git -C "$ROOT" worktree add --quiet --detach "$TREE" HEAD
missed=0
for patch in "${patches[@]}"; do
  name="$(basename "$patch" .patch)"
  suite="$(header "$patch" Suite)"
  invariant="$(header "$patch" Invariant)"
  output="$(header "$patch" Output)"
  if ! git -C "$TREE" apply "$patch"; then
    log "$name: does not apply to HEAD: rewrite it, or delete it with its reason"
    missed=$((missed + 1))
    continue
  fi
  log "$name: $suite"
  code=0
  (cd "$TREE" && bash -c "$suite") >"$WORK/$name.log" 2>&1 || code=$?
  if [ "$code" = 0 ]; then
    log "$name: NOT CAUGHT: the suite passes with the defect in place ($WORK/$name.log)"
    missed=$((missed + 1))
  elif ! grep -qF -- "$output" "$WORK/$name.log"; then
    log "$name: the suite fails (exit $code), but does not print \"$output\" ($WORK/$name.log)"
    missed=$((missed + 1))
  else
    log "$name: caught: $invariant"
    grep -F -- "$output" "$WORK/$name.log" | head -3 >&2
  fi
  git -C "$TREE" checkout --quiet -- .
done
log "$((${#patches[@]} - missed)) of ${#patches[@]} caught"
[ "$missed" = 0 ]
