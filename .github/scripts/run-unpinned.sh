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

# Runs code installed without a lockfile (an install that is not frozen, a consumer project's `npm install` and the
# install scripts it runs) where it reaches nothing of the runner's (#8470):
#
#   run-unpinned.sh --image <name>:<version>@sha256:<digest> [--rw <dir>:<path>]... [--ro <dir>:<path>]...
#                   [--env <NAME>]... [--workdir <path>] -- <command> [<argument>]...
#
# A container of its own, so its processes cannot see the runner's steps (the run's ACTIONS_RUNTIME_TOKEN is in a later
# node action step's environment) and cannot outlive the command: the container stops when it ends, and `--rm` removes
# it. It runs as the runner's user, with every capability dropped, no new privileges and a home of its own on a tmpfs.
# It gets no environment of the runner's but the variables --env names, no docker socket, and no directory a later step
# reads as code: a mount may not be or hold the workspace, a .git directory, or the directory of the runner's command
# files ($GITHUB_ENV, $GITHUB_PATH, $GITHUB_OUTPUT, $GITHUB_STEP_SUMMARY, $GITHUB_STATE). Its verdict is its exit code;
# what it writes goes to its --rw copies, which nothing on the runner runs afterwards.
set -euo pipefail

fail() {
  echo "run-unpinned.sh: $*" >&2
  exit 2
}

# A directory, physically resolved, refused when a later step could read what the container writes into it as code.
checked_dir() {
  local dir
  [ -d "$1" ] || fail "$1 is not a directory"
  dir=$(cd "$1" && pwd -P)
  if [ -n "$(find "$dir" -name .git -print -quit 2>/dev/null)" ]; then
    fail "$1 holds a .git directory, whose configuration and hooks a later git command on the runner would run"
  fi
  local workspace=${GITHUB_WORKSPACE:-}
  if [ -n "$workspace" ] && [ -d "$workspace" ]; then
    workspace=$(cd "$workspace" && pwd -P)
    case "$dir/" in "$workspace"/* | "$workspace/") fail "$1 is in the workspace, which the runner's later steps use" ;; esac
    case "$workspace/" in "$dir"/*) fail "$1 holds the workspace, which the runner's later steps use" ;; esac
  fi
  local name file parent
  for name in GITHUB_ENV GITHUB_PATH GITHUB_OUTPUT GITHUB_STEP_SUMMARY GITHUB_STATE; do
    file=${!name:-}
    [ -n "$file" ] || continue
    parent=$(dirname "$file")
    [ -d "$parent" ] || continue
    parent=$(cd "$parent" && pwd -P)
    case "$parent/" in "$dir"/*) fail "$1 holds \$$name, a file the runner reads after the step" ;; esac
  done
  # The docker socket, wherever it is, or any other: a socket in a mount reaches a daemon outside the container.
  if [ -n "$(find "$dir" -type s -print -quit 2>/dev/null)" ]; then
    fail "$1 holds a socket, such as the docker socket"
  fi
  local socket
  for socket in /var/run/docker.sock /run/docker.sock; do
    [ -e "$socket" ] || continue
    socket=$(cd "$(dirname "$socket")" && pwd -P)
    case "$socket/" in "$dir"/*) fail "$1 holds the docker socket" ;; esac
  done
  echo "$dir"
}

image=''
workdir=/work
mounts=()
envs=()
while [ $# -gt 0 ]; do
  case $1 in
  --image)
    image=${2:?--image takes <name>:<version>@sha256:<digest>}
    shift 2
    ;;
  --rw | --ro)
    spec=${2:?$1 takes <dir>:<path>}
    [[ $spec == *:/* ]] || fail "$1 takes <dir>:<path>, an absolute path in the container"
    dir=$(checked_dir "${spec%%:/*}") || exit 2
    mount="type=bind,source=$dir,destination=/${spec#*:/}"
    [ "$1" = --ro ] && mount="$mount,readonly"
    mounts+=(--mount "$mount")
    shift 2
    ;;
  --env)
    name=${2:?--env takes a variable name}
    [[ $name =~ ^[A-Z][A-Z0-9_]*$ ]] || fail "--env takes a variable name, not $name"
    [[ $name =~ ^(GITHUB_|ACTIONS_|RUNNER_) ]] && fail "--env $name: the runner's own variables stay outside"
    envs+=(-e "$name")
    shift 2
    ;;
  --workdir)
    workdir=${2:?--workdir takes a path}
    shift 2
    ;;
  --)
    shift
    break
    ;;
  *) fail "unknown argument $1" ;;
  esac
done
[[ $image =~ ^[a-z0-9./-]+:[A-Za-z0-9_.-]+@sha256:[0-9a-f]{64}$ ]] ||
  fail "--image names the image by its tag and digest, <name>:<version>@sha256:<digest>"
[ $# -gt 0 ] || fail "no command after --"

exec docker run --rm --init \
  --user "$(id -u):$(id -g)" \
  --cap-drop ALL --security-opt no-new-privileges \
  --mount type=tmpfs,destination=/home/unpinned,tmpfs-mode=1777 \
  -e HOME=/home/unpinned -e CI=true -e COREPACK_ENABLE_DOWNLOAD_PROMPT=0 \
  ${envs[@]+"${envs[@]}"} ${mounts[@]+"${mounts[@]}"} \
  --workdir "$workdir" \
  "$image" "$@"
