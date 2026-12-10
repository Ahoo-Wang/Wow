/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  CAPACITY,
  clusterBlock,
  coldBlock,
  costsBlock,
  lightBlock,
  quotable,
  sustainableBlock,
} from './docs-capacity.mjs';

const where = {
  commit: 'ae85af0c93',
  cpu: 'Apple M5 Max, 18 cores, 64 GB',
  jdk: '25.0.5+8',
};
const reading = (name, verdict, failed = 0, nodeMs = 0.5) => ({
  reading: name,
  verdict,
  failed,
  nodeMs,
  storeMs: 0.25,
  kafkaMs: 0.1,
  cpuMsPerOp: 0.85,
  commits: 1.17,
  walBytes: 1266.2,
});
const cost = (store, scenario, rate, readings) => ({
  id: `cost.${store}.${scenario.toLowerCase()}.${rate}`,
  kind: 'cost',
  store,
  scenario,
  rate,
  readings,
  ...where,
});
const headlines = figures => [
  { report: CAPACITY, environment: 'm5max', figures },
];

test("a measurement is quoted only when its window was ok and it lost nothing but a few commands to the generator's cap", () => {
  assert.equal(quotable({ verdict: 'ok', failed: 0 }), true);
  assert.equal(
    quotable({ verdict: 'ok', ok: 482800, failed: 183, lost: 183 }),
    true,
  );
  assert.equal(
    quotable({ verdict: 'ok', ok: 240000, failed: 1357, lost: 1357 }),
    false,
  );
  assert.equal(
    quotable({ verdict: 'ok', ok: 482800, failed: 12, lost: 0 }),
    false,
  );
  assert.equal(
    quotable({ verdict: 'other JVMs ran (pids 1)', failed: 0 }),
    false,
  );
});

test('a cost row gives the range of its quoted readings and their count, says which lost commands, and names a row with none', () => {
  const block = costsBlock(
    'en',
    headlines([
      cost('mongo', 'E1', 2770, [
        reading('cost', 'ok'),
        reading('cost-2', 'ok', 0, 0.52),
      ]),
      cost('postgres', 'E1', 4020, [
        reading('cost', 'ok'),
        reading('cost-2', 'ok', 0, 0.48),
      ]),
      cost('postgres', 'E1', 12070, [
        { ...reading('cost', 'ok', 183), ok: 482600, lost: 183 },
        { ...reading('cost-2', 'ok', 12), ok: 482788, lost: 0 },
      ]),
      cost('postgres', 'Mixed', 12070, [
        reading('cost', 'other JVMs ran (pids 2)'),
        reading('cost-2', 'ok'),
      ]),
      cost('postgres', 'E1-large', 6040, [
        { ...reading('cost', 'ok', 2393), ok: 239200, lost: 2393 },
        { ...reading('cost-2', 'ok', 1357), ok: 240300, lost: 1357 },
      ]),
      cost('postgres', 'E3', 890, [
        reading('cost', 'disturbed'),
        reading('cost-2', 'void'),
      ]),
    ]),
  );
  const lines = block.split('\n');
  assert.ok(
    lines.includes(
      '| PostgreSQL | E1 write | 4,020/s | 2 | 0.48–0.5 | 0.25 | 0.1 | 0.85 | 1.17 | 1,266 |',
    ),
    block,
  );
  assert.ok(
    lines.includes(
      '| PostgreSQL | Mixed | 12,070/s | 1 | 0.5 | 0.25 | 0.1 | 0.85 | 1.17 | 1,266 |',
    ),
    block,
  );
  assert.ok(
    lines.findIndex(l => l.startsWith('| PostgreSQL')) <
      lines.findIndex(l => l.startsWith('| MongoDB')),
  );
  assert.match(
    block,
    /did not send \(its in-flight cap full\), in a quoted reading: PostgreSQL E1 write 12,070\/s \(183 of 482,783\)\./,
  );
  assert.match(
    block,
    /Readings left out \(a row without a quoted reading is not in the table\): PostgreSQL E1 write 12,070\/s, second: the node refused 12 commands \(its admission\); PostgreSQL E3 saga step 890\/s, first: its window was void, second: its window was void; PostgreSQL E1, large payload 6,040\/s, first: the load generator did not send 2,393 of 241,593, more than 0\.1%, second: the load generator did not send 1,357 of 241,657, more than 0\.1%; PostgreSQL Mixed 12,070\/s, first: its window was void\./,
  );
  assert.ok(
    !lines.some(l => l.startsWith('| PostgreSQL | E3 saga step')),
    block,
  );
  assert.match(block, /No latency is quoted from these runs/);
  assert.match(block, /no CPU pinning/);
  assert.match(block, /build `ae85af0c93`/);
  assert.match(
    costsBlock(
      'zh',
      headlines([cost('postgres', 'E1', 4020, [reading('cost', 'ok')])]),
    ),
    /\| 读数 \|/,
  );
});

test('the bisection, cold and light tables quote their ok figures alone, and say their method', () => {
  const figures = [
    {
      id: 'bisection.mongo.e2',
      kind: 'bisection',
      store: 'mongo',
      scenario: 'E2',
      value: 9354.7,
      p50Ms: 19.46,
      p99Ms: 89.6,
      cpuMsPerOp: 0.749,
      verdict: 'ok',
      ...where,
    },
    {
      id: 'bisection.postgres.e4-state',
      kind: 'bisection',
      store: 'postgres',
      scenario: 'E4-state',
      value: 1,
      p50Ms: 1,
      p99Ms: 1,
      cpuMsPerOp: 1,
      verdict: 'disturbed',
      ...where,
    },
    {
      id: 'cold.postgres.e1',
      kind: 'cold',
      store: 'postgres',
      scenario: 'E1',
      rate: 200,
      accounts: 1000000,
      p50Ms: 3.68,
      p99Ms: 6.98,
      cpuMsPerOp: 1.2,
      failed: 0,
      verdict: 'ok',
      ...where,
    },
    {
      id: 'light.postgres.50',
      kind: 'light',
      store: 'postgres',
      rate: 50,
      p50Ms: 8.9,
      p99Ms: 16.06,
      verdict: 'ok',
      ...where,
    },
  ];
  const sustainable = sustainableBlock('en', headlines(figures));
  assert.match(
    sustainable,
    /Open loop, by bisection: the highest offered rate with at most 1% errors and p99 within 200 ms/,
  );
  assert.match(
    sustainable,
    /\| MongoDB \| E2 write, then read \| 9,354\.7\/s \| 19\.46 ms \| 89\.6 ms \| 0\.749 ms \|/,
  );
  assert.doesNotMatch(sustainable, /PostgreSQL/);
  assert.match(
    coldBlock('en', headlines(figures)),
    /1,000,000 accounts[\s\S]*\| PostgreSQL \| E1 write \| 200\/s \| 3\.68 ms \| 6\.98 ms \| 1\.2 ms \|/,
  );
  assert.match(
    lightBlock('en', headlines(figures)),
    /\| PostgreSQL \| 50\/s \| 8\.9 ms \| 16\.06 ms \|/,
  );
  // Without the report, each block is its generated line alone.
  assert.equal(lightBlock('en', []).split('\n').length, 1);
});

test('the three-node table gives each run, steady first, with the range of its ok readings', () => {
  const run = (verdict, p99, worst) => ({
    verdict,
    failed: 0,
    p50Ms: 5,
    p99Ms: p99,
    worstSecondP99Ms: worst,
    weakSeconds: 0,
  });
  const cluster = (scenario, handover, readings) => ({
    id: `cluster.postgres.${scenario.toLowerCase()}.${handover ? 'handover' : 'steady'}`,
    kind: 'cluster',
    store: 'postgres',
    scenario,
    rate: 150,
    handover,
    readings,
    ...where,
  });
  const block = clusterBlock(
    'en',
    headlines([
      cluster('E1', true, [run('ok', 9.3, 137.2), run('ok', 9.28, 148.48)]),
      cluster('E1', false, [run('ok', 7.52, 40.96), run('disturbed', 1, 1)]),
    ]),
  );
  const lines = block
    .split('\n')
    .filter(line => line.startsWith('| PostgreSQL'));
  assert.deepEqual(lines, [
    '| PostgreSQL | E1 write | 150/s | steady | 1 | 5 ms | 7.52 ms | 40.96 ms | 0 | 0 |',
    '| PostgreSQL | E1 write | 150/s | node 2 stopped and restarted | 2 | 5 ms | 9.28–9.3 ms | 137.2–148.48 ms | 0 | 0 |',
  ]);
  assert.match(block, /not what a cluster on separate machines gains/);
  assert.match(
    clusterBlock(
      'zh',
      headlines([cluster('E1', true, [run('ok', 9.3, 137.2)])]),
    ),
    /停止并重启节点 2/,
  );
});
