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
# The rehearsal's hostile rows on this checkout's code, without 9.x: builds the V10 hosts and migrate-data, then runs
# rehearse.sh MODE=hostile in a directory of its own. Needs what rehearse.sh does: Docker, Python 3 and JAVA_HOME.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../../.."
./gradlew -q :migration-rehearsal:installDist :view-store-server:installDist :migrate-data:installDist
WORK="$(mktemp -d)"
export WORK MODE=hostile
exec test/migration-rehearsal/rehearsal/rehearse.sh
