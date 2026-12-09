/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
// The M5 Max snapshot's hostload.py (test/benchmarks/results/reports/m5max-snapshot/scripts): a container's cores over
// a window come from its cumulative CPU at the times the usage reader read it, the stamp each row carries, not the
// host sampler's row epochs, whose loop is not in step with the reader's (#8669). A row without a stamp, from a
// session before them, keeps its epoch.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

const SCRIPTS = join(
  import.meta.dirname,
  '../../test/benchmarks/results/reports/m5max-snapshot/scripts',
);

const HEADER =
  'epoch\tload1\tload5\tload15\tforeignCpu\ttopForeign\tforeignContainers\thostCpu\tgeneratorThread\tallowedJvmCpu\tforeignJvms\tbenchContainersUsec';

/** hostload.container_cores over [start, end] of a host-load.tsv of [rows] (epoch, usage column). */
function cores(rows, start, end) {
  const dir = mkdtempSync(join(tmpdir(), 'hostload-'));
  writeFileSync(
    join(dir, 'host-load.tsv'),
    `${[HEADER, ...rows.map(([epoch, usage]) => `${epoch}\t1.0\t1.0\t1.0\t0\t\t\t100\t\t\t\t${usage}`)].join('\n')}\n`,
  );
  const result = spawnSync(
    'python3',
    [
      '-c',
      'import json, sys; sys.path.insert(0, sys.argv[1]); import hostload; ' +
        'print(json.dumps(hostload.container_cores(hostload.samples(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4]))))',
      SCRIPTS,
      dir,
      String(start),
      String(end),
    ],
    { encoding: 'utf8' },
  );
  assert.equal(result.status, 0, result.stderr);
  return JSON.parse(result.stdout);
}

test("a container's cores divide by its counters' own stamps, not the rows' epochs; a row without one keeps its epoch", () => {
  // One core busy: 36 s of CPU between reads at 95 s and 131 s, pasted into rows stamped 100 s and 130 s.
  const stamped = [
    [100, '@95000,wow-e2e-bench-mongo=0'],
    [130, '@131000,wow-e2e-bench-mongo=36000000'],
  ];
  const window = cores(stamped, 100, 130);
  assert.ok(Math.abs(window.mongo - 1) < 1e-9, JSON.stringify(window));
  // By the rows' epochs the same counters would say 1.2 cores; a session without stamps reads them so.
  const unstamped = [
    [100, 'wow-e2e-bench-mongo=0'],
    [130, 'wow-e2e-bench-mongo=36000000'],
  ];
  assert.ok(Math.abs(cores(unstamped, 100, 130).mongo - 1.2) < 1e-9);
});
