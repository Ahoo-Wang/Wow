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

# ci.yml's fetcher-floor job, inside run-unpinned.sh's container on a copy of the sources (#8470): every fetcher
# overridden to the floor of the `peers` range, an install that cannot be frozen (the overrides change resolution), the
# published packages built, the tests of the packages with a fetcher peer, and the tarballs checked as a consumer on the
# floor. All of it runs code resolved from the registry with no lockfile, so none of it runs on the runner.
#
# Usage: fetcher-floor-check.sh [all|generator|others]
# - generator: builds @ahoo-wang/wow-generator and its dependencies, then tests @ahoo-wang/wow-generator serially.
# - others: builds every published package, tests the remaining fetcher-peer packages serially, and runs
#   `package-check.mjs --fetcher-floor`.
# - all (default when omitted): builds every published package, runs all five package suites serially, and runs
#   `package-check.mjs --fetcher-floor`.
#
# pnpm comes from corepack, at the version package.json's packageManager names (it carries no hash), which corepack
# fetches from the npm registry and checks against npm's registry signature with the keys corepack carries (in the
# digest-pinned image). A wrong signature aborts it; corepack 0.36.0 does not await that check, so a version with no
# signature at all is not refused. Every other package here is unpinned all the same, and this runs in the container.
set -euo pipefail

if [ $# -gt 1 ]; then
  echo "Usage: fetcher-floor-check.sh [all|generator|others]" >&2
  exit 2
fi
SUITE="${1-all}"
case "$SUITE" in
all | generator | others) ;;
*)
  echo "Usage: fetcher-floor-check.sh [all|generator|others] (got: $SUITE)" >&2
  exit 2
  ;;
esac

mkdir -p "$HOME/bin"
corepack enable --install-directory "$HOME/bin"
export PATH="$HOME/bin:$PATH"
pnpm --version

node .github/scripts/fetcher-floor.mjs pin
pnpm install --no-frozen-lockfile
node .github/scripts/fetcher-floor.mjs verify

GENERATOR_TESTS=(@ahoo-wang/wow-generator)
OTHER_TESTS=(
  @ahoo-wang/wow-client
  @ahoo-wang/wow-react
  @ahoo-wang/wow-view-store
  @ahoo-wang/wow-ai-tools
)

build_filters=()
if [ "$SUITE" = generator ]; then
  build_filters=(--filter @ahoo-wang/wow-generator...)
else
  published=$(node .github/scripts/publish-npm.mjs --list)
  for pkg in $published; do
    build_filters+=(--filter "$pkg...")
  done
fi
pnpm "${build_filters[@]}" build

test_packages=()
case "$SUITE" in
generator)
  test_packages=("${GENERATOR_TESTS[@]}")
  ;;
others)
  test_packages=("${OTHER_TESTS[@]}")
  ;;
all)
  test_packages=("${OTHER_TESTS[@]}" "${GENERATOR_TESTS[@]}")
  ;;
esac

test_filters=()
for pkg in "${test_packages[@]}"; do
  test_filters+=(--filter "$pkg")
done
pnpm --workspace-concurrency=1 "${test_filters[@]}" test

if [ "$SUITE" != generator ]; then
  node .github/scripts/package-check.mjs --fetcher-floor
fi
