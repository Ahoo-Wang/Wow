/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  decided,
  forwarded,
  readRun,
  verdict,
} from '../../test/benchmarks/harness/ingress-affinity.mjs';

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

test('two rounds settle a suite only when each saving is clear of the threshold on one side', () => {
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
