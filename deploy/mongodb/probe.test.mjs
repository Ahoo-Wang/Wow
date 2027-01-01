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
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const DIR = dirname(fileURLToPath(import.meta.url));
const STATEFULSET = readFileSync(join(DIR, 'statefulset.yaml'), 'utf8');
const SERVICE = readFileSync(join(DIR, 'service.yaml'), 'utf8');
const PDB = readFileSync(join(DIR, 'pdb.yaml'), 'utf8');

function extractProbeEval(manifest, probeName) {
  const start = manifest.indexOf(`${probeName}:`);
  assert.notEqual(start, -1, `${probeName} missing from statefulset.yaml`);
  const section = manifest.slice(start, start + 500);
  const inline = /command:\s*\[\s*"mongosh"\s*,\s*"--quiet"\s*,\s*"--eval"\s*,\s*"((?:\\.|[^"])*)"\s*\]/.exec(
    section,
  );
  if (inline) {
    return JSON.parse(`"${inline[1]}"`);
  }
  const block = /-\s*--eval\s*\n\s*-\s*"((?:\\.|[^"])*)"/.exec(section);
  assert.ok(block, `could not extract --eval expression for ${probeName}`);
  return JSON.parse(`"${block[1]}"`);
}

function runMongoshEval(script, responses) {
  let exitCode = 0;
  let quitCalled = false;
  const quitSignal = Symbol('quit');
  const context = vm.createContext({
    db: {
      adminCommand(cmd) {
        const key = typeof cmd === 'string' ? cmd : Object.keys(cmd)[0];
        if (!(key in responses)) {
          throw new Error(`unexpected adminCommand: ${JSON.stringify(cmd)}`);
        }
        const value = responses[key];
        if (value instanceof Error) throw value;
        return value;
      },
      hello() {
        return this.adminCommand({ hello: 1 });
      },
    },
    quit(code = 0) {
      exitCode = code;
      quitCalled = true;
      throw quitSignal;
    },
  });
  try {
    vm.runInContext(script, context);
  } catch (err) {
    if (err === quitSignal) return exitCode;
    return 1;
  }
  return quitCalled ? exitCode : 0;
}

const READINESS = extractProbeEval(STATEFULSET, 'readinessProbe');
const LIVENESS = extractProbeEval(STATEFULSET, 'livenessProbe');

test('StatefulSet and headless Service allow first-time replica-set initiation before readiness', () => {
  assert.match(STATEFULSET, /^\s*replicas:\s*3$/m);
  assert.match(STATEFULSET, /^\s*podManagementPolicy:\s*Parallel$/m);
  assert.match(SERVICE, /^\s*clusterIP:\s*None$/m);
  assert.match(SERVICE, /^\s*publishNotReadyAddresses:\s*true$/m);
  assert.match(PDB, /^\s*maxUnavailable:\s*1$/m);
});

test('readiness probe marks only PRIMARY and SECONDARY replica-set members ready', () => {
  const readyStates = [
    ['PRIMARY', { ok: 1, setName: 'rs0', isWritablePrimary: true, secondary: false }],
    ['SECONDARY', { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: true }],
  ];
  for (const [label, hello] of readyStates) {
    assert.equal(
      runMongoshEval(READINESS, { hello, ping: { ok: 1 } }),
      0,
      `${label} must be Ready`,
    );
  }

  const notReadyStates = [
    ['STARTUP2 (initial sync)', { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: false }],
    ['RECOVERING', { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: false }],
    ['ARBITER', { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: false, arbiterOnly: true }],
    ['NotYetInitialized', { ok: 1, isreplicaset: true, isWritablePrimary: false, secondary: false }],
    ['standalone entrypoint mongod (no setName)', { ok: 1, isWritablePrimary: true }],
    ['hello ok: 0', { ok: 0, setName: 'rs0', isWritablePrimary: true, secondary: false }],
    ['connection refused', new Error('ECONNREFUSED')],
  ];
  for (const [label, hello] of notReadyStates) {
    assert.notEqual(
      runMongoshEval(READINESS, { hello, ping: { ok: 1 } }),
      0,
      `${label} must NOT be Ready`,
    );
  }
});

test('liveness stays healthy during STARTUP2, RECOVERING, and initial startup while failing on ping failure', () => {
  assert.equal(runMongoshEval(LIVENESS, { ping: { ok: 1 } }), 0);
  assert.notEqual(runMongoshEval(LIVENESS, { ping: { ok: 0 } }), 0);
  assert.notEqual(runMongoshEval(LIVENESS, { ping: new Error('ECONNREFUSED') }), 0);
});

test('3-member replica set with one member in STARTUP2 leaves PDB disruptionsAllowed at 0', () => {
  const members = [
    { ok: 1, setName: 'rs0', isWritablePrimary: true, secondary: false },
    { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: true },
    { ok: 1, setName: 'rs0', isWritablePrimary: false, secondary: false },
  ];
  const readyCount = members.filter(
    hello => runMongoshEval(READINESS, { hello, ping: { ok: 1 } }) === 0,
  ).length;
  const maxUnavailable = 1;
  const disruptionsAllowed = Math.max(0, readyCount - (members.length - maxUnavailable));
  assert.equal(readyCount, 2);
  assert.equal(disruptionsAllowed, 0);
});
