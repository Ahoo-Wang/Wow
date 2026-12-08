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
# node action step's environment) and end with the command: the container stops when it ends, and `--rm` removes it.
# (On a cancel or a timeout the runner kills the docker client, and the container may run on until the job's VM goes
# away with the job; its own PID namespace still hides every step of the runner's, and nothing reads its copies.) It
# runs as the runner's user, with every capability dropped, no new privileges and a home of its own on a tmpfs. It gets
# no environment of the runner's but the variables it allows by name (ALLOWED_ENV), no docker socket, and no directory
# a later step reads as code: a mount is a directory strictly under RUNNER_TEMP, never one of the runner's own there
# (_runner_file_commands, which holds $GITHUB_ENV, $GITHUB_PATH and $GITHUB_OUTPUT, _github_workflow, _github_home), and
# never one holding a .git directory or a socket. Its verdict is its exit code; what it writes goes to its --rw copies,
# which nothing on the runner runs afterwards, and the runner reads no workflow command from its output.
set -euo pipefail

fail() {
  echo "run-unpinned.sh: $*" >&2
  exit 2
}

# The only variables the container may be given by name.
ALLOWED_ENV=(NPM_TARBALL_SHA256)

# A directory, physically resolved, that the container may have: strictly under RUNNER_TEMP, and none of the runner's
# own there, so nothing a later step or post step runs (an action's code, git's configuration, the command files) is in
# its reach.
checked_dir() {
  local dir temp
  [ -n "${RUNNER_TEMP:-}" ] && [ -d "$RUNNER_TEMP" ] || fail "RUNNER_TEMP is not a directory"
  temp=$(cd "$RUNNER_TEMP" && pwd -P)
  [ -d "$1" ] || fail "$1 is not a directory"
  dir=$(cd "$1" && pwd -P)
  case "$dir" in
  "$temp"/_* | "$temp"/_*/*) fail "$1 is the runner's own ($dir), which it reads after the step" ;;
  "$temp"/?*) ;;
  *) fail "$1 is not strictly under RUNNER_TEMP ($dir)" ;;
  esac
  if [ -n "$(find "$dir" -name .git -print -quit 2>/dev/null)" ]; then
    fail "$1 holds a .git directory, whose configuration and hooks a later git command on the runner would run"
  fi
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
    # docker's --mount is a list of key=value pairs split on commas: none of these may reach it as another key.
    [[ $spec =~ [,\"=] || $spec == *$'\n'* ]] && fail "$1 takes a path without a comma, a quote, = or a newline"
    dir=$(checked_dir "${spec%%:/*}") || exit 2
    mount="type=bind,source=$dir,destination=/${spec#*:/}"
    [ "$1" = --ro ] && mount="$mount,readonly"
    mounts+=(--mount "$mount")
    shift 2
    ;;
  --env)
    name=${2:?--env takes a variable name}
    allowed=false
    for known in "${ALLOWED_ENV[@]}"; do [ "$name" = "$known" ] && allowed=true; done
    $allowed || fail "--env $name: only ${ALLOWED_ENV[*]} reaches the container; the runner's own and its secrets stay outside"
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
[[ $image =~ ^[a-z0-9][a-z0-9./-]*:[A-Za-z0-9_.-]+@sha256:[0-9a-f]{64}$ ]] ||
  fail "--image names the image by its tag and digest, <name>:<version>@sha256:<digest>"
[ $# -gt 0 ] || fail "no command after --"

# The runner reads no workflow command (::set-output::, ::add-matcher:: and the like) from the container's output.
echo "::stop-commands::run-unpinned-$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"

exec docker run --rm --init \
  --user "$(id -u):$(id -g)" \
  --cap-drop ALL --security-opt no-new-privileges \
  --mount type=tmpfs,destination=/home/unpinned,tmpfs-mode=1777 \
  -e HOME=/home/unpinned -e CI=true -e COREPACK_ENABLE_DOWNLOAD_PROMPT=0 \
  ${envs[@]+"${envs[@]}"} ${mounts[@]+"${mounts[@]}"} \
  --workdir "$workdir" \
  "$image" "$@"
