/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { test } from 'node:test';

const BENCH = join(
  import.meta.dirname,
  '../../test/benchmarks/harness/bench.sh',
);

function runReuseMeta(base, settled, session, accounts = '100000') {
  const script = `
    set -euo pipefail
    ACCOUNTS=${JSON.stringify(accounts)}
    eval "$(awk '/^reuse_meta\\(\\) \\{/,/^\\}/' ${JSON.stringify(BENCH)})"
    reuse_meta ${JSON.stringify(base)} ${JSON.stringify(String(settled))} ${JSON.stringify(session)}
  `;
  const res = spawnSync('bash', ['-c', script], { encoding: 'utf8' });
  assert.equal(res.status, 0, res.stderr);
  return res.stdout.trim();
}

test('reuse_meta replaces settleSeconds in place and keeps tmpfs, mongoCacheGb and mode (#9080)', () => {
  const sessionMeta =
    'backend=postgres;nodes=1;heap=1g;gc=G1;stores=kafka postgres;primed=true;primeSeconds=5;settleSeconds=12;accounts=100000;tmpfs=true;mongoCacheGb=4;mode=diagnostic';
  const meta = runReuseMeta(sessionMeta, 7, '/results/e2e/session');
  assert.equal(
    meta,
    'backend=postgres;nodes=1;heap=1g;gc=G1;stores=kafka postgres;primed=true;primeSeconds=5;settleSeconds=7;accounts=100000;tmpfs=true;mongoCacheGb=4;mode=diagnostic;session=/results/e2e/session',
  );
});

test('reuse_meta handles settleSeconds at the end or absent from S_META', () => {
  assert.equal(
    runReuseMeta('backend=mongo;settleSeconds=12', 3, '/s'),
    'backend=mongo;settleSeconds=3;session=/s',
  );
  assert.equal(
    runReuseMeta('backend=mongo;tmpfs=true', 4, '/s', '1000'),
    'backend=mongo;tmpfs=true;settleSeconds=4;accounts=1000;session=/s',
  );
});
