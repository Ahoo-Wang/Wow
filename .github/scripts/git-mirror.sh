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

# Mirrors a repository's branches and tags to another, as gitee-sync.yml's mirror (#8474):
#
#   git-mirror.sh <source repository> <destination repository>
#
# What wearerequired/git-mirror-action did at 6bbc55f (v1.3.1), on the runner's own git and ssh instead of an image
# built FROM alpine's floating tag: a mirror clone of the source, every ref but refs/heads and refs/tags deleted from it
# (GitHub's refs/pull and the like, which a destination may refuse), then `push --mirror`, which also deletes on the
# destination a branch or tag the source no longer has.
#
# Over SSH it takes the key from SSH_PRIVATE_KEY, into a 0600 file in a directory of its own under RUNNER_TEMP that is
# removed on exit, and checks the host keys against git-mirror.known_hosts (StrictHostKeyChecking yes): an unknown or
# changed host key fails the mirror, where the action accepted any.
set -euo pipefail

source_repo=${1:?usage: git-mirror.sh <source repository> <destination repository>}
destination_repo=${2:?usage: git-mirror.sh <source repository> <destination repository>}
here=$(cd "$(dirname "$0")" && pwd)

work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/git-mirror.XXXXXX")
# Removed however the script ends: bash runs its EXIT trap on the interrupt or termination a cancelled or timed-out
# step sends too (git-mirror.test.mjs holds it).
trap 'rm -rf "$work"' EXIT

# A repository over SSH is reached with the key alone: without one, ssh would fall back to whatever the runner has.
for repo in "$source_repo" "$destination_repo"; do
  case $repo in
  git@* | ssh://*)
    if [ -z "${SSH_PRIVATE_KEY:-}" ]; then
      echo "git-mirror.sh: $repo is reached over SSH, and SSH_PRIVATE_KEY is empty" >&2
      exit 1
    fi
    ;;
  esac
done

if [ -n "${SSH_PRIVATE_KEY:-}" ]; then
  (umask 077 && printf '%s\n' "$SSH_PRIVATE_KEY" >"$work/key")
  # git and ssh read the key from the file alone, not from their environment.
  unset SSH_PRIVATE_KEY
  # -F /dev/null: no ssh configuration on the runner can change the host, the key or the checking.
  export GIT_SSH_COMMAND="ssh -F /dev/null -i '$work/key' -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes \
-o UserKnownHostsFile='$here/git-mirror.known_hosts' -o GlobalKnownHostsFile=/dev/null"
fi

git clone --mirror -- "$source_repo" "$work/mirror"
cd "$work/mirror"
git remote set-url --push origin "$destination_repo"
git fetch -p origin
git for-each-ref --format 'delete %(refname)' --exclude refs/heads --exclude refs/tags refs |
  git update-ref --stdin
git push --mirror
