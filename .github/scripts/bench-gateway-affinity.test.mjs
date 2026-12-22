/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  chmodSync,
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import {
  decided,
  forwarded,
  readRun,
  verdict,
} from '../../test/benchmarks/harness/gateway-affinity.mjs';

const run = (cpuMs, more = {}) => ({
  cpuMs,
  failed: 0,
  forwarded: null,
  ...more,
});
const rounds = (...pairs) =>
  pairs.map(([control, candidate]) => ({
    control: run(control),
    candidate: run(candidate),
  }));

test('a candidate stays on a tenth less CPU in the median and some in every round', () => {
  assert.equal(verdict(rounds([1, 0.85], [1, 0.9])).stays, true);
  assert.equal(verdict(rounds([1, 0.95], [1, 0.94])).stays, false);
  assert.equal(verdict(rounds([1, 0.5], [1, 0.5], [1, 1.01])).stays, false);
});

test('two rounds settle the question only when each saving is clear of the threshold on one side', () => {
  assert.equal(decided(rounds([1, 0.8], [1, 0.8])), true);
  assert.equal(decided(rounds([1, 0.97], [1, 1.03])), true);
  assert.equal(decided(rounds([1, 0.8], [1, 0.87])), false);
  assert.equal(decided(rounds([1, 0.8], [1, 0.97])), false);
});

test('a failed command or too many forwards refuse a candidate that saves enough', () => {
  const [round] = rounds([1, 0.5]);
  assert.equal(
    verdict([{ ...round, control: run(1, { failed: 1 }) }]).stays,
    false,
  );
  assert.equal(
    verdict([{ ...round, candidate: run(0.5, { forwarded: 0.06 }) }]).stays,
    false,
  );
  assert.equal(
    verdict([{ ...round, candidate: run(0.5, { forwarded: 0.05 }) }]).stays,
    true,
  );
});

test("a run's CPU is every process's, the gateway's among them, over the commands that passed", () => {
  const result = {
    results: { ok: 1000, failed: 0, latencyMs: { p50: 1, p99: 2 } },
    resources: {
      processes: {
        'node-1': { cpuSeconds: 0.3 },
        gateway: { cpuSeconds: 0.2 },
      },
    },
  };
  assert.equal(readRun(result, null).cpuMs, 0.5);
  assert.throws(() =>
    readRun({ ...result, resources: { processes: {} } }, null),
  );
});

test("the forwarded share is the gateway's last count, none before a command", () => {
  const line = (commands, hints) =>
    `bench-gateway commands=${commands} forwarded=${hints}`;
  assert.equal(
    forwarded([line(0, 0), line(10, 5), line(100, 5)].join('\n')),
    0.05,
  );
  assert.equal(forwarded(line(0, 0)), null);
});

/** The script run over a fake bench.sh that answers each arm the CPU seconds [cpu] gives it: its calls, its table. */
function runScript(cpu) {
  const harness = join(
    mkdtempSync(join(tmpdir(), 'gateway-affinity-')),
    'test/benchmarks/harness',
  );
  mkdirSync(harness, { recursive: true });
  const source = join(import.meta.dirname, '../../test/benchmarks/harness');
  for (const file of ['gateway-affinity.sh', 'gateway-affinity.mjs'])
    copyFileSync(join(source, file), join(harness, file));
  writeFileSync(
    join(harness, 'bench.sh'),
    `#!/usr/bin/env bash
echo "$*" >>"${harness}/calls"
[ "$1" = run ] || exit 0
for argument in "$@"; do case "$argument" in --out=*) out=\${argument#--out=} ;; --label=*) label=\${argument#--label=} ;; esac; done
if [ "$label" = affinity ]; then cpu=${cpu.affinity}; else cpu=${cpu.roundrobin}; fi
echo '{"results":{"ok":1000,"failed":0,"latencyMs":{"p50":1,"p99":2}},"resources":{"processes":{"node-1":{"cpuSeconds":'$cpu'}}}}' >"$out/result.json"
echo 'bench-gateway commands=1000 forwarded=3' >"$out/gateway.log"
`,
  );
  chmodSync(join(harness, 'bench.sh'), 0o755);
  const root = join(harness, 'out');
  const { status, stderr } = spawnSync(
    'bash',
    [join(harness, 'gateway-affinity.sh'), 'full', root],
    { encoding: 'utf8' },
  );
  assert.equal(status, 0, stderr);
  const calls = readFileSync(join(harness, 'calls'), 'utf8').trim().split('\n');
  return {
    calls,
    runs: calls.filter(it => it.startsWith('run ')),
    table: readFileSync(join(root, 'gateway-affinity.md'), 'utf8'),
  };
}

test('the arms run in turn before three nodes, reversed every other round, under the lock, and stop once it is clear', () => {
  const { calls, runs, table } = runScript({ roundrobin: 1, affinity: 0.8 });
  assert.deepEqual(
    runs.map(it => /--label=(\S+)/.exec(it)[1]),
    ['roundrobin', 'affinity', 'affinity', 'roundrobin'],
  );
  for (const run of runs) {
    const affinity = run.includes('--label=affinity');
    assert.match(run, /--nodes=3 /);
    assert.match(
      run,
      affinity ? /--gateway=affinity / : /--gateway=round-robin /,
    );
    assert.equal(
      run.includes('--wow.http.route-hint.enabled=true'),
      affinity,
      'the control sends no hint',
    );
  }
  assert.match(
    calls[0],
    /^lock --owner=gateway-affinity-\d+ --pid=\d+ --wait$/,
  );
  assert.match(calls.at(-1), /^unlock --owner=gateway-affinity-\d+$/);
  assert.match(
    table,
    /Median saving 20\.0%: affinity meets the threshold\.\n$/,
  );
});

test('an answer near the threshold takes the third round', () => {
  const { runs, table } = runScript({ roundrobin: 1, affinity: 0.88 });
  assert.equal(runs.length, 6);
  assert.match(table, /Median saving 12\.0%: affinity meets/);
});
