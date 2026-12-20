/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  chmodSync,
  cpSync,
  mkdirSync,
  mkdtempSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

import {
  cachedStates,
  median,
  readSessions,
  renderTables,
  runMetrics,
  sweepMetrics,
} from './bench-compare.mjs';

function result({
  ok = 1000,
  cpuSeconds = 0.5,
  allocatedBytes = 102_400_000,
  fetched = 3000,
} = {}) {
  return {
    results: {
      ok,
      failed: 0,
      throughput: ok / 60,
      latencyMs: { p50: 1.5, p99: 9 },
    },
    resources: {
      seconds: 60,
      processes: { 'node-1': { cpuSeconds, allocatedBytes } },
      containers: { 'wow-e2e-bench-postgres': { cpuPercentAverage: 50 } },
      stores: {
        postgres: {
          before: { tup_fetched: 0, xact_commit: 0 },
          after: { tup_fetched: fetched, xact_commit: ok },
        },
      },
    },
  };
}

test('a run gives its costs and its store counters per operation', () => {
  const metrics = runMetrics(result());
  assert.equal(metrics['node-1 CPU ms'], 0.5);
  assert.equal(metrics['node-1 KB allocated'], 100);
  assert.equal(metrics['postgres CPU ms'], 30);
  assert.equal(metrics['postgres tup_fetched'], 3);
  assert.equal(metrics['postgres xact_commit'], 1);
});

test("a clean run's costs are per operation of the seconds each was read over (#9871)", () => {
  // Read from 6 s before the 60 s phase: each delta holds 1,100 operations' work.
  const clean = result({ cpuSeconds: 0.55, fetched: 3300 });
  clean.load = { measureSeconds: 60 };
  const span = { fromSecond: -6, toSecond: 60.5 };
  Object.assign(clean.resources.processes['node-1'], span);
  Object.assign(clean.resources.stores.postgres, span);
  const metrics = runMetrics(clean);
  assert.equal(metrics['node-1 CPU ms'], 0.5);
  assert.equal(metrics['postgres tup_fetched'], 3);
});

test('a sweep whose peak is its top step is a lower bound', () => {
  const steps = [
    { concurrency: 1, throughput: 100 },
    { concurrency: 4, throughput: 300 },
  ];
  assert.deepEqual(
    sweepMetrics({
      saturationThroughput: 300,
      saturationConcurrency: 4,
      steps,
    }),
    {
      peak: 300,
      'peak at': 4,
      'peak is the top step': 1,
    },
  );
});

test('a heap histogram gives the cached states', () => {
  const histogram = [
    '   6:         95786        4597728  me.ahoo.wow.kernel.CachedState',
    '   8:         95786        3831440  me.ahoo.wow.kernel.RecentRequests',
  ].join('\n');
  assert.equal(cachedStates(histogram), 95786);
  assert.equal(cachedStates('nothing'), undefined);
});

test('the median of the rounds is the middle, or the mean of the two middles', () => {
  assert.equal(median([3, 1, 2]), 2);
  assert.equal(median([4, 1, 2, 3]), 2.5);
  assert.equal(median([]), undefined);
});

test('sessions measured in different modes are named and not compared; one mode keeps its ratios (#8669)', () => {
  const root = mkdtempSync(join(tmpdir(), 'bench-compare-'));
  const modes = { '1-A-postgres': 'clean', '2-B-postgres': undefined };
  for (const [name, mode] of Object.entries(modes)) {
    mkdirSync(join(root, name, 'e1'), { recursive: true });
    const run = result();
    if (mode) run.resources.mode = mode;
    writeFileSync(join(root, name, 'e1', 'result.json'), JSON.stringify(run));
  }
  const read = readSessions(root);
  assert.deepEqual(
    read.map(it => it.modes),
    [{ e1: 'clean' }, { e1: 'diagnostic' }],
  );
  const tables = renderTables(read);
  assert.match(
    tables,
    /\*\*Modes differ\*\* \(A \(1\) clean, B \(2\) diagnostic\): measured in different modes, so not compared; no ratios\./,
  );
  assert.doesNotMatch(tables, /B\/A/);
  read[1].modes.e1 = 'clean';
  assert.match(renderTables(read), /\| B\/A \|/);
});

test('the tables give every session by arm and round, and each arm against the first', () => {
  const root = mkdtempSync(join(tmpdir(), 'bench-compare-'));
  const sessions = {
    '1-A-postgres': 0.6,
    '2-B-postgres': 0.45,
    '3-B-postgres': 0.55,
    '4-A-postgres': 0.4,
  };
  for (const [name, cpuSeconds] of Object.entries(sessions)) {
    mkdirSync(join(root, name, 'e1'), { recursive: true });
    writeFileSync(
      join(root, name, 'e1', 'result.json'),
      JSON.stringify(result({ cpuSeconds })),
    );
    writeFileSync(
      join(root, name, 'e1.hist'),
      ' 1: 100 4800 me.ahoo.wow.kernel.CachedState\n',
    );
  }
  mkdirSync(join(root, 'not-a-session'));
  const read = readSessions(root);
  assert.equal(read.length, 4);
  const tables = renderTables(read);
  assert.match(tables, /### postgres, e1/);
  assert.match(
    tables,
    /\| \| A \(1\) \| A \(4\) \| B \(2\) \| B \(3\) \| B\/A \|/,
  );
  // Medians: A 0.5 ms, B 0.5 ms.
  assert.match(
    tables,
    /\| node-1 CPU ms \| 0\.600 \| 0\.400 \| 0\.450 \| 0\.550 \| 1\.000 \|/,
  );
  assert.match(tables, /\| failed \| 0 \| 0 \| 0 \| 0 \| {2}\|/);
  assert.match(
    tables,
    /\| states cached \| 100 \| 100 \| 100 \| 100 \| 1\.000 \|/,
  );
});

// bench.sh compare on a runner's checkout: the harness copied alone (test/benchmarks, no .github/scripts), a `pnpm`
// first on the PATH that is not there (exit 127), the scripts from WOW_BENCH_SCRIPTS. Nothing else of bench.sh runs.
test('bench.sh compare writes its tables with node and the scripts WOW_BENCH_SCRIPTS names, with no pnpm and no .github/scripts', () => {
  const checkout = mkdtempSync(join(tmpdir(), 'compare-checkout-'));
  cpSync(
    join(import.meta.dirname, '../../test/benchmarks/harness'),
    join(checkout, 'test/benchmarks/harness'),
    { recursive: true },
  );
  const bin = join(checkout, 'bin');
  mkdirSync(bin);
  writeFileSync(
    join(bin, 'pnpm'),
    '#!/bin/sh\necho "pnpm: command not found" >&2\nexit 127\n',
  );
  chmodSync(join(bin, 'pnpm'), 0o755);
  const root = mkdtempSync(join(tmpdir(), 'compare-root-'));
  mkdirSync(join(root, '1-A-postgres', 'e1'), { recursive: true });
  writeFileSync(
    join(root, '1-A-postgres', 'e1', 'result.json'),
    JSON.stringify(result()),
  );
  const compare = scripts =>
    spawnSync(
      'bash',
      [join(checkout, 'test/benchmarks/harness/bench.sh'), 'compare', root],
      {
        encoding: 'utf8',
        env: {
          ...process.env,
          JAVA_HOME: process.env.JAVA_HOME ?? '/unused',
          PATH: `${bin}:${process.env.PATH}`,
          WOW_BENCH_SCRIPTS: scripts,
        },
      },
    );
  const ran = compare(import.meta.dirname);
  assert.equal(ran.status, 0, ran.stderr);
  assert.equal(ran.stdout, `${renderTables(readSessions(root))}\n`);
  const none = compare('');
  assert.equal(none.status, 2);
  assert.match(
    none.stderr,
    /no \/.*\/\.github\/scripts\/bench-compare\.mjs: WOW_BENCH_SCRIPTS names the directory/,
  );
});

test('missing server cpuSeconds is omitted rather than turned into 0 CPU ms (#9173)', () => {
  const m = runMetrics(result({ cpuSeconds: null }));
  assert.equal('node-1 CPU ms' in m, false);
});
